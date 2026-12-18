package io.github.aureliuswu.fundval.nativepreview

import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class LocalPortfolioTest {
    private val identity = "native-01234567-89ab-4cde-8f01-123456789abc"
    private val now = Instant.parse("2026-12-18T07:00:00Z")
    private fun empty() = LocalPortfolio(identity, Instant.EPOCH, emptyList())
    private fun add(base: LocalPortfolio = empty(), code: String = "000088", shares: String = "0.123456789012", cost: String = "") =
        updated(changeHolding(base, HoldingCommand.ADD, code, "合成份额测试", shares, cost, now))
    private fun updated(edit: HoldingEdit) = (edit as HoldingEdit.Updated).portfolio

    @Test fun exactSharesAndUnknownCostSurviveDurableSchemaRoundTrip() {
        val input = add()
        val bytes = encodeLocalPortfolio(input)
        val output = requireNotNull(decodeLocalPortfolio(bytes))
        val row = output.active.single()
        assertEquals(identity, output.deviceId)
        assertEquals(identity, row.originDeviceId)
        assertEquals("fund:000088", row.id)
        assertEquals(BigDecimal("0.123456789012"), row.shares)
        assertNull(row.costNav)
        assertArrayEquals(bytes, encodeLocalPortfolio(output))
        assertTrue(LegacySafBackupReader.read(bytes.inputStream()) is LegacySafReadResult.Ready)
    }

    @Test fun editRemoveAndReAddKeepIdentityClockAndMonotonicRevisions() {
        val born = add()
        val edit = updated(changeHolding(born, HoldingCommand.EDIT, "000088", "合成", "3.500", "0", now.minusSeconds(2)))
        assertEquals(BigDecimal.ZERO, edit.active.single().costNav)
        assertEquals(now, edit.updatedAt)
        val removed = updated(changeHolding(edit, HoldingCommand.REMOVE, "000088", "", "", "", now.plusSeconds(1)))
        assertTrue(removed.active.isEmpty())
        assertEquals(3L, removed.rows.single().revision)
        assertEquals(removed.rows.single().updatedAt, removed.rows.single().deletedAt)
        val readded = add(removed)
        assertEquals("fund:000088", readded.active.single().id)
        assertEquals(4L, readded.active.single().revision)
        assertEquals(now, readded.active.single().createdAt)
        assertNull(readded.active.single().deletedAt)
    }

    @Test fun invalidInputsAndDuplicateCannotChangeDocument() {
        assertEquals(HoldingEdit.Rejected(HoldingError.CODE), changeHolding(empty(), HoldingCommand.ADD, "abc123", "", "1", "", now))
        assertEquals(HoldingEdit.Rejected(HoldingError.SHARES), changeHolding(empty(), HoldingCommand.ADD, "000086", "", "0", "", now))
        assertEquals(HoldingEdit.Rejected(HoldingError.SHARES), changeHolding(empty(), HoldingCommand.ADD, "000086", "", "1e-2", "", now))
        assertEquals(HoldingEdit.Rejected(HoldingError.COST), changeHolding(empty(), HoldingCommand.ADD, "000086", "", "1", "-3", now))
        val base = add()
        assertEquals(HoldingEdit.Rejected(HoldingError.EXISTS), changeHolding(base, HoldingCommand.ADD, "000088", "", "1", "0", now))
        assertEquals(1, base.active.size)
    }

    private class Slot(var data: ByteArray? = null, var failWrite: Boolean = false) : PortfolioSlot {
        override fun read(): ByteArray? = data?.copyOf()
        override fun write(bytes: ByteArray) {
            if (failWrite) throw IOException("synthetic_failure")
            data = bytes.copyOf()
        }
    }

    @Test fun repositoryReopensWithSameDeviceAndRetainsPreviousBeforeCommit() {
        val main = Slot()
        val backup = Slot()
        val repo = LocalPortfolioRepository(main, backup) { identity }
        val fresh = requireNotNull(repo.open())
        val saved = requireNotNull(repo.save(fresh, add(fresh.portfolio)))
        val old = requireNotNull(main.read())
        assertNull(backup.read())
        val next = add(saved.portfolio, code = "000077", shares = "1", cost = "0")
        assertNotNull(repo.save(saved, next))
        assertArrayEquals(old, backup.read())
        val reopened = requireNotNull(LocalPortfolioRepository(main, backup) { error("must not remint") }.open())
        assertEquals(identity, reopened.portfolio.deviceId)
        assertEquals(2, reopened.portfolio.active.size)
        assertEquals(BigDecimal.ZERO, reopened.portfolio.active.first { it.fundCode == "000077" }.costNav)
    }

    @Test fun conflictCorruptionAndBackupFailureDoNotOverwriteCurrentBytes() {
        val initial = encodeLocalPortfolio(add())
        val main = Slot(initial)
        val previous = Slot(failWrite = true)
        val repo = LocalPortfolioRepository(main, previous) { identity }
        val base = requireNotNull(repo.open())
        val next = add(base.portfolio, code = "000077")
        assertNull(repo.save(base, next))
        assertArrayEquals(initial, main.read())
        previous.failWrite = false
        assertNotNull(repo.save(base, next))
        val updated = main.read()
        assertNull(repo.save(base, add(base.portfolio, code = "000066")))
        assertArrayEquals(updated, main.read())
        main.data = "damaged".toByteArray()
        assertNull(repo.open())
        assertNull(repo.save(base, next))
        assertArrayEquals("damaged".toByteArray(), main.read())
    }

    @Test fun foreignTopLevelIdentityCannotReplaceOwnDevice() {
        val main = Slot(encodeLocalPortfolio(add()))
        val repo = LocalPortfolioRepository(main, Slot()) { identity }
        val original = requireNotNull(repo.open())
        val before = main.read()
        val foreign = LocalPortfolio("native-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", now, emptyList())
        assertNull(repo.save(original, foreign))
        assertArrayEquals(before, main.read())
    }

    private fun quote(code: String, date: String = "2026-12-17", official: Boolean = true, status: String = "official") =
        QuoteRecord(code, Quote(if (official) QuoteType.OFFICIAL else QuoteType.INTRADAY,
            BigDecimal("1.250"), null, LocalDate.parse(date), LocalDate.parse("2026-12-15"), BigDecimal("1.180"),
            null, "eastmoney_official_nav", status), now, "")

    @Test fun officialValuationUsesExactDecimalAndCostNeverGuessed() {
        val unknown = add(shares = "2.125").active.single()
        val valued = requireNotNull(holdingValuation(unknown, quote("000088")))
        assertEquals(BigDecimal("2.656250"), valued.value)
        assertNull(valued.costProfit)
        assertEquals(LocalDate.parse("2026-12-15"), valued.intervalStart)
        assertEquals(BigDecimal("1.180"), valued.intervalBase)
        val free = add(shares = "2.125", cost = "0").active.single()
        assertEquals(valued.value, holdingValuation(free, quote("000088"))?.costProfit)
        assertNull(holdingValuation(free, quote("000088", official = false)))
        assertNull(holdingValuation(free, quote("000077")))
        assertEquals("<0.01", formatPortfolioMoney(BigDecimal("0.0001")))
    }

    @Test fun coverageRejectsStaleMissingAndMixedDates() {
        val doc = add(add(), code = "000077")
        val first = quote("000088")
        val second = quote("000077", "2026-12-16")
        val mixed = portfolioValuation(doc.active, mapOf(first.fundCode to first, second.fundCode to second))
        assertEquals(PortfolioValuation(2, 2, null), mixed)
        val stale = portfolioValuation(doc.active, mapOf("000088" to first, "000077" to quote("000077", status = "stale")))
        assertEquals(PortfolioValuation(1, 2, null), stale)
        val complete = portfolioValuation(doc.active, mapOf("000088" to first, "000077" to quote("000077")))
        assertEquals(PortfolioValuation(2, 2, LocalDate.parse("2026-12-17")), complete)
        assertEquals(PortfolioValuation(0, 2, null), portfolioValuation(doc.active, emptyMap()))
    }
}
