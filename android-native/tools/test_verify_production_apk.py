from pathlib import Path
import struct
import tempfile
import unittest
import zipfile

from verify_production_apk import (
    DEMO_MARKERS, ID, LABEL, SIGNER_SHA256, VerificationError,
    archive_gate, metadata_gate, signer_gate, version_gate,
)

BADGING = (
    f"package: name='{ID}' versionCode='17000000' versionName='17.0.0'\\n"
    f"application-label:'{LABEL}'\\n"
    "sdkVersion:'26'\\n"
    "targetSdkVersion:'35'\\n"
).replace(chr(92) + "n", chr(10))

class ProductionVerificationTest(unittest.TestCase):
    def test_stable_monotonic_version(self):
        version_gate("17.0.0", 17000000, 0)
        for name in ("0.0.0", "17.0.0-preview", "017.0.0", "17.0"):
            with self.assertRaises(VerificationError):
                version_gate(name, 17000000, 0)
        with self.assertRaises(VerificationError):
            version_gate("17.0.0", 17000000, 17000000)

    def test_expected_package_label_and_debugging(self):
        metadata_gate(BADGING, "A: android:debuggable(0x101000f)=(type 0x12)0x0", "17.0.0", 17000000)
        for bad in (BADGING.replace(ID, ID + "preview"), BADGING.replace(LABEL, "预览")):
            with self.assertRaises(VerificationError):
                metadata_gate(bad, "", "17.0.0", 17000000)
        for manifest in ("A: android:debuggable(0x101000f)=(type 0x12)0xffffffff",
                         "A: android:testOnly(0x1010272)=true"):
            with self.assertRaises(VerificationError):
                metadata_gate(BADGING, manifest, "17.0.0", 17000000)

    def test_unsigned_archive_and_preview_markers(self):
        with tempfile.TemporaryDirectory() as temp:
            apk = Path(temp) / "synthetic.apk"
            for content, signature, passes in (
                (b"ordinary bytes", False, True), (DEMO_MARKERS[0], False, False),
                (b"ordinary bytes", True, False),
            ):
                with zipfile.ZipFile(apk, "w") as archive:
                    archive.writestr("classes.dex", content)
                    archive.writestr("assets/fund-catalog.json", "[]")
                    if signature:
                        archive.writestr("META-INF/CERT.RSA", b"synthetic")
                if passes:
                    archive_gate(apk, unsigned=True)
                else:
                    with self.assertRaises(VerificationError):
                        archive_gate(apk, unsigned=True)

    def test_unsigned_archive_rejects_a_signing_block_or_v4_artifact(self):
        with tempfile.TemporaryDirectory() as temp:
            apk = Path(temp) / "synthetic.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("classes.dex", b"ordinary bytes")
                archive.writestr("assets/fund-catalog.json", "[]")
            base = apk.read_bytes()
            with zipfile.ZipFile(apk) as archive:
                start = archive.start_dir
            eocd = base.rindex(bytes((80, 75, 5, 6)))
            footer = bytearray(base[eocd:])
            marker = struct.pack("<Q", 24) + struct.pack("<Q", 24) + b"APK Sig Block 42"
            struct.pack_into("<I", footer, 16, start + len(marker))
            apk.write_bytes(base[:start] + marker + base[start:eocd] + footer)
            with self.assertRaisesRegex(VerificationError, "signing block"):
                archive_gate(apk, unsigned=True)
            apk.write_bytes(base)
            apk.with_name(apk.name + ".idsig").write_bytes(b"synthetic test only")
            with self.assertRaisesRegex(VerificationError, "v4 sidecar"):
                archive_gate(apk, unsigned=True)

    def test_expected_single_signing_certificate_and_v2(self):
        report = chr(10).join(("Verified using v2 scheme (APK Signature Scheme v2): true",
                              f"Signer #1 certificate SHA-256 digest: {SIGNER_SHA256}", ""))
        signer_gate(report)
        for wrong in (report.replace(SIGNER_SHA256, "0" * 64), report.replace("true", "false"),
                      report + f"Signer #2 certificate SHA-256 digest: {SIGNER_SHA256}" + chr(10)):
            with self.assertRaises(VerificationError):
                signer_gate(wrong)

if __name__ == "__main__":
    unittest.main()
