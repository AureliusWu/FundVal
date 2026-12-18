#!/usr/bin/env python3
"""Verify an unsigned FundVal input or the separately signed Windows artifact. Never signs."""
import argparse
import re
import subprocess
import sys
import zipfile
from pathlib import Path

ID = "io.github.aureliuswu.fundval.native"
LABEL = "蜉蝣基金（原生）"
SIGNER_SHA256 = "9016e314d040d8002d028ab1a6ad65f43c71eb8b8ee05ae7129d1bac16d48fe1"
STABLE = re.compile(r"(?:0|[1-9][0-9]{0,5})[.](?:0|[1-9][0-9]{0,5})[.](?:0|[1-9][0-9]{0,5})")
DEMO_MARKERS = (
    b"DEMO01", b"DEMO02", b"DEMO03", b"DEMO04",
    "离线演示 · 非真实行情".encode(), "观察列表 · 示例基金".encode(), "返回离线演示".encode(),
)

class VerificationError(Exception):
    pass

def require(ok, detail):
    if not ok:
        raise VerificationError(detail)

def version_gate(name, code, previous):
    require(STABLE.fullmatch(name) is not None and name != "0.0.0", "Expected stable, non-placeholder X.Y.Z")
    require(0 <= previous < code <= 2_100_000_000, "Version code must exceed the recorded previous .native code")

def metadata_gate(badging, manifest_tree, name, code):
    package = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", badging, re.M)
    require(package is not None and (package[1], int(package[2]), package[3]) == (ID, code, name),
            "APK application ID, version code or version name mismatch")
    require("application-label:'" + LABEL + "'" in badging, "APK public label mismatch")
    require("sdkVersion:'26'" in badging and "targetSdkVersion:'35'" in badging, "APK SDK contract mismatch")
    require(not re.search(r"^application-debuggable(?:\s|$)", badging, re.M), "APK is debuggable")
    for flag in ("debuggable", "testOnly"):
        values = re.findall(r"^\s*A:\s+android:" + flag + r"(?:\([^)]*\))?=(.+)$", manifest_tree, re.M)
        require(all(re.fullmatch(r"\(type 0x12\)0x0|false", value.strip()) for value in values),
                f"APK manifest enables or has an unexpected {flag} value")

def archive_gate(apk, unsigned):
    with zipfile.ZipFile(apk) as archive:
        dex_files = [entry for entry in archive.infolist() if re.fullmatch(r"classes[0-9]*[.]dex", entry.filename)]
        require(bool(dex_files), "APK has no application DEX")
        require("assets/fund-catalog.json" in archive.namelist(), "APK is missing public fund catalog")
        for dex in dex_files:
            require(dex.file_size <= 64 * 1024 * 1024, "Unexpected DEX size")
            content = archive.read(dex)
            require(all(marker not in content for marker in DEMO_MARKERS), "APK includes preview-only demonstration code")
        if unsigned:
            require(not any(re.fullmatch(r"META-INF/[^/]+[.](SF|RSA|DSA|EC)|META-INF/SIG-[^/]+", entry.filename,
                                         re.I) for entry in archive.infolist()), "Unsigned APK contains a v1 signature")
            if archive.start_dir >= 16:
                with apk.open("rb") as raw:
                    raw.seek(archive.start_dir - 16)
                    require(raw.read(16) != b"APK Sig Block 42", "Unsigned APK contains an APK signing block")
            require(not apk.with_name(apk.name + ".idsig").exists(), "Unsigned APK has an unexpected v4 sidecar")

def signer_gate(report):
    fingerprints = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest:\s*([0-9a-f:]+)\s*$", report, re.I | re.M)
    identities = [value.lower().replace(":", "") for value in fingerprints]
    require(identities == [SIGNER_SHA256], "APK must have exactly one approved Windows production signer")
    require(re.search(r"^Verified using v2 scheme .*:\s*true\s*$", report, re.M) is not None,
            "APK does not verify with v2 signatures on supported Android versions")

def sdk_tool(directory, name):
    for suffix in ("", ".exe", ".bat"):
        target = directory / (name + suffix)
        if target.is_file():
            return target.resolve()
    raise VerificationError(f"Missing Android build-tools executable: {name}")

def invoke(tool, *options):
    result = subprocess.run([str(tool), *map(str, options)], check=False, capture_output=True,
                            text=True, encoding="utf-8", errors="replace", timeout=45)
    require(result.returncode == 0, f"{tool.name} failed this verification")
    return result.stdout

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--previous-version-code", type=int, required=True)
    parser.add_argument("--signature", choices=("unsigned", "windows-signed"), default="unsigned")
    args = parser.parse_args(argv)
    try:
        version_gate(args.version_name, args.version_code, args.previous_version_code)
        aapt = sdk_tool(args.build_tools, "aapt")
        metadata_gate(invoke(aapt, "dump", "badging", args.apk),
                      invoke(aapt, "dump", "xmltree", args.apk, "AndroidManifest.xml"),
                      args.version_name, args.version_code)
        archive_gate(args.apk, args.signature == "unsigned")
        if args.signature == "windows-signed":
            signer_gate(invoke(sdk_tool(args.build_tools, "apksigner"), "verify", "--verbose", "--print-certs", args.apk))
    except (OSError, subprocess.SubprocessError, zipfile.BadZipFile, VerificationError) as error:
        print(f"Production APK check failed: {error}", file=sys.stderr)
        return 1
    print(f"Verified {args.signature}: {ID} {args.version_name} ({args.version_code})")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
