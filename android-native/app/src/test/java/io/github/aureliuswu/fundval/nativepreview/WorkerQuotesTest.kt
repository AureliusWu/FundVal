package io.github.aureliuswu.fundval.nativepreview

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class WorkerQuotesTest {
    private val received = Instant.parse("2026-09-30T06:00:00Z")
    private val codes = setOf("000001", "000051")
    private fun official() = JSONObject("""{
        "code":"000001","kind":"official_nav","status":"latest_official","source":"eastmoney_official_nav",
        "nav_date":"2026-09-29","source_time":"2026-09-29","value_date":"2026-09-29","value_nav":1.033,
        "base_nav":1.042,"base_nav_date":"2026-09-28","value_change":0,"estimate_change":9
    }""")
    private fun estimate() = JSONObject("""{
        "code":"000051","kind":"intraday_estimate","status":"fresh","source":"fixture_intraday",
        "value_date":"2026-09-30","source_time":"2026-09-30T13:59:00+08:00",
        "base_nav_date":"2026-09-29","base_nav":1.01,"estimate_nav":1.02,"estimate_change":-0.42
    }""")
    private fun parse(vararg rows: JSONObject, schema: String = ""): Map<String, QuoteRecord> =
        parseWorker(rows.joinToString(",", "{${schema}\"status\":\"degraded\",\"items\":[", "]}"),
            codes, received)

    @Test fun legacyOfficialPreservesZeroAndOfficialDate() {
        val quote = parse(official()).getValue("000001").quote
        assertEquals(QuoteType.OFFICIAL, quote.type)
        assertEquals(LocalDate.parse("2026-09-29"), quote.asOf)
        assertEquals("0.00%", formatChange(quote.change))
        assertEquals("1.0330", formatNav(quote.nav))
        assertEquals("2026-09-29", quote.observed)
    }

    @Test fun estimatePreservesNegativeAndNormalizesBeijingTime() {
        val quote = parse(estimate(), schema = "\"schema_version\":2,").getValue("000051").quote
        assertEquals(QuoteType.INTRADAY, quote.type)
        assertEquals("2026-09-30 13:59:00", quote.observed)
        assertEquals("−0.42%", formatChange(quote.change))
    }

    @Test fun unavailableAndMissingValuesNeverBecomeZero() {
        assertTrue(parse(official().put("kind", "unavailable")).isEmpty())
        val quote = parse(official().put("value_change", JSONObject.NULL)).getValue("000001").quote
        assertNull(quote.change)
        assertEquals("—", formatChange(quote.change))
        assertTrue(parse(official().put("value_change", "NaN").put("value_nav", 0)).isEmpty())
        assertEquals("−<0.01%", formatChange("-0.001".toBigDecimal()))
    }

    @Test fun missingOrIncoherentBaseDateDoesNotYieldAChange() {
        val quote = parse(official().put("base_nav_date", "2026-09-30")).getValue("000001").quote
        assertNull(quote.change)
        assertNull(quote.baseNav)
    }

    @Test fun futureAndMismatchedQuotesRejected() {
        assertTrue(parse(estimate().put("source_time", "2026-10-01T00:00:00Z")).isEmpty())
        assertTrue(parse(official().put("value_date", "2026-09-30")).isEmpty())
        assertTrue(parse(estimate().put("source_time", "2026-09-29 14:00")).isEmpty())
        assertTrue(parse(estimate().put("value_date", "2026-09-31")).isEmpty())
    }

    @Test fun unauditedLiveModelsAreNotUsedAsObservedQuotes() {
        assertTrue(parse(estimate().put("kind", "holdings_model")).isEmpty())
        val qdii = estimate().put("kind", "qdii_next_nav_estimate").put("target_nav_date", "2026-10-01")
        assertTrue(parse(qdii).isEmpty())
        assertEquals(QuoteType.QDII, PreviewState().quoteFor(demoFunds[2]).quote?.type)
    }

    @Test fun identicalRetryCannotResetAcquisitionOrDropAnExistingValue() {
        val previous = parse(official())
        val retry = parseWorker(
            """{"status":"ok","items":[${official()}]}""", codes, received.plusSeconds(120)
        )
        val (same, confirmed) = reconcile(previous, retry)
        assertEquals(setOf("000001"), confirmed)
        assertEquals(received, same.getValue("000001").received)
        val partial = parse(official().put("value_change", JSONObject.NULL))
        val (retained, changed) = reconcile(previous, partial)
        assertTrue(changed.isEmpty())
        assertEquals(previous, retained)
    }

    @Test fun badEnvelopeDuplicateAndUnexpectedCodesRejected() {
        assertThrows(JSONException::class.java) { parse(official(), official()) }
        assertThrows(JSONException::class.java) { parse(official().put("code", "187766")) }
        assertThrows(JSONException::class.java) { parse(official(), schema = "\"schema_version\":3,") }
        assertThrows(JSONException::class.java) { parseWorker("""{"status":"ok","items":[]} extra""", codes, received) }
    }

    @Test fun partialRefreshKeepsPerFundReceiptAndMarksOnlyOldRowCached() {
        val before = parse(official(), estimate())
        val next = parse(official().put("value_change", 1.2))
        val (merged, changed) = reconcile(before, next)
        assertEquals(setOf("000001"), changed)
        assertEquals(before["000051"], merged["000051"])
        val state = PreviewState(live = true, records = merged, updatedCodes = changed)
        assertFalse(state.quoteFor(publicFunds[0]).cached)
        assertTrue(state.quoteFor(publicFunds[1]).cached)
        assertNull(state.quoteFor(publicFunds[2]).quote)
        assertEquals(before["000051"]?.received, state.quoteFor(publicFunds[1]).received)
    }

    @Test fun datedOrObservedRegressionCannotReplaceCache() {
        val current = parse(official(), estimate())
        val older = parse(
            official().put("value_date", "2026-09-28").put("nav_date", "2026-09-28"),
            estimate().put("source_time", "2026-09-30T12:00:00+08:00")
        )
        val (merged, changed) = reconcile(current, older)
        assertTrue(changed.isEmpty())
        assertEquals(current, merged)
    }

    @Test fun cachedRowCannotBeReassignedToAnotherFund() {
        val row = parse(official()).getValue("000001")
        assertEquals(row, parseCachedRow(row.raw, "000001", received))
        assertNull(parseCachedRow(row.raw, "000051", received))
        assertNull(parseCachedRow("<html>", "000001", received))
    }
}
