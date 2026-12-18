package io.github.aureliuswu.fundval.nativepreview

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PortfolioTransferTest {
    @get:Rule val temporary = TemporaryFolder()

    private val local = "native-01234567-89ab-4cde-8f01-123456789abc"
    private val another = "native-abcdef20-ffff-4000-9000-abcdef012345"
    private val time = Instant.parse("2026-12-18T07:30:00Z")
    private val older = "2026-12-16T01:00:00.000Z"
    private val later = "2026-12-18T03:00:00.000Z"

    private class Slot(private val file: File, var blocked: Boolean = false) : PortfolioSlot {
        override fun read(): ByteArray? = if (file.exists()) file.readBytes() else null
        override fun write(bytes: ByteArray) {
            if (blocked) throw IOException("synthetic checkpoint failure")
            val staging = File(file.parentFile, file.name + ".tmp")
            staging.writeBytes(bytes)
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private class Vault(dir: File, val deviceId: String) {
        val main = Slot(File(dir, "main"))
        val previous = Slot(File(dir, "previous"))
        val checkpoint = Slot(File(dir, "pre-import"))
        fun reopen(): LocalPortfolioRepository = LocalPortfolioRepository(main, previous, checkpoint) { deviceId }
    }

    private fun document(vararg rows: String, history: Boolean = false): String =
        """{"schema":3,"updatedAt":"$later","deviceId":"old-native-export","holdings":[${rows.joinToString(",")}]""" +
            (if (history) ""","overseasAccuracy":[{"code":"000123","samples":[1,2]}]}""" else "}")

    private fun row(
        code: String, revision: Int = 1, shares: String = "2.125", cost: String = "null",
        deleted: Boolean = false, device: String = "old-origin",
    ): String = """{"id":"fund:$code","fundCode":"$code","fundName":"合成条目","shares":$shares,"costNav":$cost,"createdAt":"$older",
        "updatedAt":"$later","deletedAt":${if (deleted) 34.toChar().toString() + later + 34.toChar() else "null"},"revision":$revision,"deviceId":"$device","note":null}"""

    private fun read(bytes: ByteArray) =
        (LegacySafBackupReader.read(bytes.inputStream()) as LegacySafReadResult.Ready).preview
    private fun read(text: String) = read(text.toByteArray())
    private fun prepared(repo: LocalPortfolioRepository, input: LegacySafBackupPreview) =
        (preparePortfolioImport(repo, input, time) as PortfolioReview.Ready).prepared

    private fun add(repo: LocalPortfolioRepository, code: String, shares: String = "2", cost: String = "") {
        val before = requireNotNull(repo.open())
        val edit = changeHolding(before.portfolio, HoldingCommand.ADD, code, "合成持仓", shares, cost, time) as HoldingEdit.Updated
        assertNotNull(repo.save(before, edit.portfolio))
    }

    @Test fun goldenSelectedBackupExportReimportWithPersistentIdentityAndTombstone() {
        val vault = Vault(temporary.newFolder(), local)
        val first = vault.reopen()
        add(first, "000010")
        add(first, "000011", cost = "0")
        val baseline = requireNotNull(first.exportBytes(PortfolioExportKind.CURRENT))
        val sameFundOlder = row("000011", shares = "888", cost = "9")
        val exactDecimal = "0.000000000000000000125"
        val old = read(document(row("000010", revision = 2, deleted = true), row("000012", shares = exactDecimal),
            sameFundOlder, history = true))
        assertTrue(old.excludedAccuracyHistory)
        val pending = prepared(first, old)
        assertEquals(PortfolioImportCounts(1, 1, 1, 0, 1, 1), pending.counts)
        assertEquals(listOf("000010"), pending.removedCodes)
        assertArrayEquals(baseline, first.exportBytes(PortfolioExportKind.CURRENT))
        assertNull(first.exportBytes(PortfolioExportKind.PRE_IMPORT))
        assertEquals(PortfolioImportWrite.SAVED, first.applyImport(pending))

        val restart = vault.reopen()
        val after = requireNotNull(restart.open()).portfolio
        assertEquals(local, after.deviceId)
        assertEquals(listOf("000011", "000012"), after.active.map { it.fundCode })
        assertEquals(BigDecimal.ZERO, after.active[0].costNav)
        assertEquals(BigDecimal(exactDecimal), after.active[1].shares)
        assertNull(after.active[1].costNav)
        assertEquals("old-origin", after.active[1].originDeviceId)
        assertNotNull(after.rows.first().deletedAt)
        assertArrayEquals(baseline, restart.exportBytes(PortfolioExportKind.PRE_IMPORT))

        val portable = requireNotNull(restart.exportBytes(PortfolioExportKind.CURRENT))
        val selected = ByteArrayOutputStream()
        assertEquals(PortableExportWrite.VERIFIED, writeVerifiedPortfolioExport(portable, { selected },
            { selected.toByteArray().inputStream() }))
        assertArrayEquals(portable, selected.toByteArray())
        val otherDevice = Vault(temporary.newFolder(), another).reopen()
        assertEquals(PortfolioImportWrite.SAVED, otherDevice.applyImport(prepared(otherDevice, read(selected.toByteArray()))))
        val second = requireNotNull(otherDevice.open()).portfolio
        assertEquals(another, second.deviceId)
        assertEquals(BigDecimal(exactDecimal), second.active[1].shares)
        assertEquals("old-origin", second.active[1].originDeviceId)
        assertEquals(2L, second.rows.first().revision)
        assertNotNull(second.rows.first().deletedAt)
        val empty = requireNotNull(otherDevice.exportBytes(PortfolioExportKind.PRE_IMPORT))
        assertTrue(read(empty).isEmpty)
        assertEquals(another, requireNotNull(decodeLocalPortfolio(empty)).deviceId)
    }

    @Test fun stalePlanLeavesNewerLocalAndAnyPinnedBackupUntouched() {
        val vault = Vault(temporary.newFolder(), local)
        val repo = vault.reopen()
        add(repo, "000011")
        val pending = prepared(repo, read(document(row("000012"))))
        val otherActivity = vault.reopen()
        add(otherActivity, "000013")
        val after = otherActivity.exportBytes(PortfolioExportKind.CURRENT)
        assertEquals(PortfolioImportWrite.STALE, repo.applyImport(pending))
        assertArrayEquals(after, repo.exportBytes(PortfolioExportKind.CURRENT))
        assertNull(repo.exportBytes(PortfolioExportKind.PRE_IMPORT))
    }

    @Test fun preImportCheckpointFailurePreventsMutationAndOrdinaryEditsDoNotReplacePinnedSnapshot() {
        val vault = Vault(temporary.newFolder(), local)
        val repo = vault.reopen()
        add(repo, "000011")
        val baseline = repo.exportBytes(PortfolioExportKind.CURRENT)
        vault.checkpoint.blocked = true
        val incoming = read(document(row("000012")))
        assertEquals(PortfolioImportWrite.UNVERIFIED, repo.applyImport(prepared(repo, incoming)))
        assertArrayEquals(baseline, repo.exportBytes(PortfolioExportKind.CURRENT))
        vault.checkpoint.blocked = false
        assertEquals(PortfolioImportWrite.SAVED, repo.applyImport(prepared(repo, incoming)))
        add(repo, "000013")
        assertArrayEquals(baseline, repo.exportBytes(PortfolioExportKind.PRE_IMPORT))
    }

    @Test fun repeatEmptyAndDivergentTieDoNotCreateWritablePlan() {
        val repo = Vault(temporary.newFolder(), local).reopen()
        val incoming = read(document(row("000012")))
        assertEquals(PortfolioImportWrite.SAVED, repo.applyImport(prepared(repo, incoming)))
        val baseline = repo.exportBytes(PortfolioExportKind.CURRENT)
        assertEquals(PortfolioReview.Blocked(PortfolioReviewError.NO_CHANGE),
            preparePortfolioImport(repo, incoming, time))
        assertEquals(PortfolioReview.Blocked(PortfolioReviewError.NO_CHANGE),
            preparePortfolioImport(repo, read(document()), time))
        val conflict = read(document(row("000012", shares = "9"), row("000013")))
        assertEquals(PortfolioReview.Blocked(PortfolioReviewError.DIVERGENT_TIE), preparePortfolioImport(repo, conflict, time))
        assertArrayEquals(baseline, repo.exportBytes(PortfolioExportKind.CURRENT))
    }

    @Test fun legacyArrayV2AndFutureSchemasNeverBecomeWritable() {
        assertEquals(LegacySafReadResult.Rejected(LegacySafBackupError.INVALID_SHAPE),
            LegacySafBackupReader.read("[]".byteInputStream()))
        for (text in listOf("""{"schema":2,"holdings":[]}""", """{"schema":4,"holdings":[]}""")) {
            assertEquals(LegacySafReadResult.Rejected(LegacySafBackupError.UNSUPPORTED_SCHEMA),
                LegacySafBackupReader.read(text.byteInputStream()))
        }
    }

    @Test fun unknownOrMissingOutputAndTamperedReadbackNeverPass() {
        val valid = encodeLocalPortfolio(LocalPortfolio(local, time, emptyList()))
        var calls = 0
        assertEquals(PortableExportWrite.UNVERIFIED, writeVerifiedPortfolioExport("damaged".toByteArray(),
            { calls++; ByteArrayOutputStream() }, { valid.inputStream() }))
        assertEquals(0, calls)
        assertEquals(PortableExportWrite.UNVERIFIED, writeVerifiedPortfolioExport(valid,
            { ByteArrayOutputStream() }, { (valid + byteArrayOf(3)).inputStream() }))
        assertEquals(PortableExportWrite.UNVERIFIED, writeVerifiedPortfolioExport(valid,
            { ByteArrayOutputStream() }, { null }))
    }

    @Test fun expandedUtcYearIsCanonicalAcrossRestartAndPortableReader() {
        val expanded = Instant.parse("+10000-01-01T00:00:00Z")
        val file = encodeLocalPortfolio(LocalPortfolio(local, expanded, emptyList()))
        assertTrue(file.toString(Charsets.UTF_8).contains("+010000-01-01T00:00:00.000Z"))
        assertEquals(expanded, read(file).updatedAt)
        assertEquals(expanded, requireNotNull(decodeLocalPortfolio(file)).updatedAt)
    }
}
