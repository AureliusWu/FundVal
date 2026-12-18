package io.github.aureliuswu.fundval.nativepreview

import com.google.gson.JsonParseException
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import javax.net.ssl.SSLHandshakeException
import java.time.LocalDate

class WorkerQuotesTest {
    private val received = Instant.parse("2026-09-30T06:00:00Z")
    private val codes = setOf("000001", "000051")
    private fun official() = JsonParser.parseString("""{
        "code":"000001","kind":"official_nav","status":"latest_official","source":"eastmoney_official_nav",
        "nav_date":"2026-09-29","source_time":"2026-09-29","value_date":"2026-09-29","value_nav":1.033,
        "base_nav":1.042,"base_nav_date":"2026-09-28","value_change":0,"estimate_change":9
    }""").asJsonObject
    private fun estimate() = JsonParser.parseString("""{
        "code":"000051","kind":"intraday_estimate","status":"fresh","source":"fixture_intraday",
        "value_date":"2026-09-30","source_time":"2026-09-30T13:59:00+08:00",
        "base_nav_date":"2026-09-29","base_nav":1.01,"estimate_nav":1.02,"estimate_change":-0.42
    }""").asJsonObject
    private fun parse(vararg rows: JsonObject, schema: String = ""): Map<String, QuoteRecord> =
        parseWorker(rows.joinToString(",", "{${schema}\"status\":\"degraded\",\"items\":[", "]}"),
            codes, received)

    private fun JsonObject.with(key: String, value: String) = apply { addProperty(key, value) }
    private fun JsonObject.with(key: String, value: Number) = apply { addProperty(key, value) }

    @Test fun legacyOfficialPreservesZeroAndOfficialDate() {
        val quote = parse(official()).getValue("000001").quote
        assertEquals(QuoteType.OFFICIAL, quote.type)
        assertEquals(LocalDate.parse("2026-09-29"), quote.asOf)
        assertEquals("0.00%", formatChange(quote.change))
        assertEquals("1.033", formatNav(quote.nav))
        assertEquals("2026-09-29", quote.observed)
    }

    @Test fun estimatePreservesNegativeAndNormalizesBeijingTime() {
        val quote = parse(estimate(), schema = "\"schema_version\":2,").getValue("000051").quote
        assertEquals(QuoteType.INTRADAY, quote.type)
        assertEquals("2026-09-30 13:59:00", quote.observed)
        assertEquals("−0.42%", formatChange(quote.change))
    }

    @Test fun unavailableAndMissingValuesNeverBecomeZero() {
        assertTrue(parse(official().with("kind", "unavailable")).isEmpty())
        val quote = parse(official().apply { remove("value_change") }).getValue("000001").quote
        assertNull(quote.change)
        assertEquals("—", formatChange(quote.change))
        assertTrue(parse(official().with("value_change", "NaN").with("value_nav", 0)).isEmpty())
        assertEquals("−<0.01%", formatChange("-0.001".toBigDecimal()))
    }

    @Test fun missingOrIncoherentBaseDateDoesNotYieldAChange() {
        val quote = parse(official().with("base_nav_date", "2026-09-30")).getValue("000001").quote
        assertNull(quote.change)
        assertNull(quote.baseNav)
    }

    @Test fun futureAndMismatchedQuotesRejected() {
        assertTrue(parse(estimate().with("source_time", "2026-10-01T00:00:00Z")).isEmpty())
        assertTrue(parse(official().with("value_date", "2026-09-30")).isEmpty())
        assertTrue(parse(estimate().with("source_time", "2026-09-29 14:00")).isEmpty())
        assertTrue(parse(estimate().with("value_date", "2026-09-31")).isEmpty())
    }

    @Test fun unauditedLiveModelsAreNotUsedAsObservedQuotes() {
        assertTrue(parse(estimate().with("kind", "holdings_model")).isEmpty())
        val qdii = estimate().with("kind", "qdii_next_nav_estimate").with("target_nav_date", "2026-10-01")
        assertTrue(parse(qdii).isEmpty())
    }

    @Test fun identicalRetryCannotResetAcquisitionOrDropAnExistingValue() {
        val previous = parse(official())
        val retry = parseWorker(
            """{"status":"ok","items":[${official()}]}""", codes, received.plusSeconds(120)
        )
        val (same, confirmed) = reconcile(previous, retry)
        assertEquals(setOf("000001"), confirmed)
        assertEquals(received, same.getValue("000001").received)
        val partial = parse(official().apply { remove("value_change") })
        val (retained, changed) = reconcile(previous, partial)
        assertTrue(changed.isEmpty())
        assertEquals(previous, retained)
    }

    @Test fun badEnvelopeDuplicateAndUnexpectedCodesRejected() {
        assertThrows(JsonParseException::class.java) { parse(official(), official()) }
        assertThrows(JsonParseException::class.java) { parse(official().with("code", "187766")) }
        assertThrows(JsonParseException::class.java) { parse(official(), schema = "\"schema_version\":3,") }
        assertThrows(JsonParseException::class.java) { parseWorker("""{"status":"ok","items":[]} extra""", codes, received) }
    }

    @Test fun partialRefreshKeepsPerFundReceiptAndMarksOnlyOldRowCached() {
        val before = parse(official(), estimate())
        val next = parse(official().with("value_change", 1.2))
        val (merged, changed) = reconcile(before, next)
        assertEquals(setOf("000001"), changed)
        assertEquals(before["000051"], merged["000051"])
        val selected = listOf(Fund("000001", "Fixture A"), Fund("000051", "Fixture B"), Fund("005844", "Fixture C"))
        val state = PreviewState(live = true, records = merged, updatedCodes = changed, personal = true, personalFunds = selected)
        assertFalse(state.quoteFor(selected[0]).cached)
        assertTrue(state.quoteFor(selected[1]).cached)
        assertNull(state.quoteFor(selected[2]).quote)
        assertEquals(before["000051"]?.received, state.quoteFor(selected[1]).received)
    }

    @Test fun datedOrObservedRegressionCannotReplaceCache() {
        val current = parse(official(), estimate())
        val older = parse(
            official().with("value_date", "2026-09-28").with("nav_date", "2026-09-28"),
            estimate().with("source_time", "2026-09-30T12:00:00+08:00")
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
    @Test fun numericLexemeKeepsTrailingZerosAndScaleOnlyRetryDoesNotBumpReceipt() {
        val body = """{"schema_version":2,"status":"ok","items":[
          {"code":"000001","kind":"official_nav","status":"latest_official","source":"eastmoney_official_nav",
           "value_date":"2026-09-29","value_nav":1.230,"base_nav":1.23,"base_nav_date":"2026-09-28","value_change":0.00}
        ]}"""
        val records = parseWorker(body, codes, received)
        val record = records.getValue("000001")
        assertEquals("1.230", formatNav(record.quote.nav))
        assertEquals("1.23", formatNav(record.quote.baseNav))
        assertEquals(record, parseCachedRow(record.raw, "000001", received))
        val retry = parseWorker(body.replace("1.230", "1.23").replace("0.00", "0"), codes, received.plusSeconds(60))
        assertEquals(records to setOf("000001"), reconcile(records, retry))
    }

    @Test fun unchangedMarketObservationUpdatesSourceHealthWithoutResettingReceipt() {
        val original = parse(official()).getValue("000001")
        val newerStatus = official().with("status", "stale")
        val fresh = parseWorker("""{"status":"ok","items":[PLACEHOLDER]}""".replace("PLACEHOLDER", newerStatus.toString()),
            codes, received.plusSeconds(120))
        val (merged, confirmed) = reconcile(mapOf("000001" to original), fresh)
        val updated = merged.getValue("000001")
        assertEquals(setOf("000001"), confirmed)
        assertEquals("stale", updated.quote.sourceStatus)
        assertEquals(received, updated.received)
        assertEquals(updated, parseCachedRow(updated.raw, "000001", received))
        assertTrue(sameQuoteObservation(original.quote, updated.quote))
    }

    @Test fun strictParserRejectsUnquotedNamesTrailingContentAndSingleQuotes() {
        for (bad in listOf("{status:'ok',items:[]}", "{'status':'ok','items':[]}", """{"status":"ok","items":[]} {}""")) {
            assertThrows(JsonParseException::class.java) { parseWorker(bad, codes, received) }
        }
    }

    @Test fun mixedOldAndDelayedFlagsAndOfficialDateIsNotIntradayStaleness() {
        val estimate = parse(estimate().with("status", "delayed")).getValue("000051").quote
        val tags = quoteTags(QuoteUi(estimate, true, received), estimate, true, LocalDate.parse("2026-10-01"))
        assertEquals(listOf("旧缓存", "源行情有延迟", "历史估算"), tags)
        val official = parse(official()).getValue("000001").quote
        assertTrue(quoteTags(QuoteUi(official, false, received), official, true, LocalDate.parse("2026-10-01")).isEmpty())
    }

    @Test fun diagnosticsClassifyResponseAndNeverReadHttpErrorBody() {
        val body = """{"status":"degraded","items":[PLACEHOLDER]}""".replace("PLACEHOLDER", official().toString())
        val result = parsePublicResponse(200, "Application/JSON; charset=utf-8", codes, { body }) { received }
        assertEquals(QuoteType.OFFICIAL, result.getValue("000001").quote.type)
        fun failure(status: Int, mime: String?, response: () -> String) =
            assertThrows(QuoteFetchException::class.java) { parsePublicResponse(status, mime, codes, response) { received } }.failure
        assertEquals("HTTP 403", failure(403, null) { error("Response must not be read") }.code)
        assertEquals(FailureKind.CONTENT, failure(200, "text/html") { error("Response must not be read") }.kind)
        assertEquals(FailureKind.RESPONSE, failure(200, "application/json") { "{bad" }.kind)
        assertEquals(FailureKind.EMPTY, failure(200, "application/json") { """{"status":"unavailable","items":[]}""" }.kind)
    }

    @Test fun transportDiagnosticsDoNotExposeExceptionMessages() {
        assertEquals("DNS", classifyNetworkFailure(UnknownHostException("private detail")).code)
        assertEquals("TLS", classifyNetworkFailure(SSLHandshakeException("private detail")).code)
        assertEquals("CONNECT", classifyNetworkFailure(ConnectException("private detail")).code)
        assertEquals("TIMEOUT", classifyNetworkFailure(SocketTimeoutException("private detail")).code)
    }
}
