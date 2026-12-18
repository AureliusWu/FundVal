package io.github.aureliuswu.fundval.nativepreview

import java.io.StringReader
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class WatchlistTest {
    @Test fun noPersonalRequestUntilOptedInAndNonempty() {
        assertFalse(canUsePersonalQuotes(true, false, listOf("161725")))
        assertFalse(canUsePersonalQuotes(false, true, listOf("161725")))
        assertFalse(canUsePersonalQuotes(true, true, emptyList()))
        assertFalse(canUsePersonalQuotes(true, true, listOf("161725", "161725")))
        assertFalse(canUsePersonalQuotes(true, true, listOf("161725,000001")))
        assertTrue(canUsePersonalQuotes(true, true, listOf("161725")))
    }

    @Test fun watchlistRoundTripRetainsLeadingZerosOrderAndEmptyList() {
        val list = listOf("161725", "000088", "005844")
        assertEquals(list, decodeWatchlist(encodeWatchlist(list)))
        assertEquals(emptyList<String>(), decodeWatchlist(null))
        assertEquals(emptyList<String>(), decodeWatchlist(encodeWatchlist(emptyList())))
    }

    @Test fun badStoredListFailsClosedAndBatchMatchesWorkerBound() {
        assertNull(decodeWatchlist("000001,000001"))
        assertNull(decodeWatchlist("000001,"))
        assertNull(decodeWatchlist("１２３４５６"))
        assertNull(decodeWatchlist("000001\n"))
        val fifty = (0..49).map { it.toString().padStart(6, '0') }
        assertEquals(fifty, decodeWatchlist(encodeWatchlist(fifty)))
        assertFalse(requestableCodes(fifty + "000050"))
        assertNull(decodeWatchlist((fifty + "000050").joinToString(",")))
    }

    @Test fun catalogSearchesLocallyByCodeNameOrPinyinAndPreservesFullClassName() {
        val catalog = readFundCatalog(StringReader("""
            [{"code":"161725","name":"招商中证白酒指数A","pinyin":"ZHAOSHANGBAIJIUA"},
             {"code":"012414","name":"招商中证白酒指数C","pinyin":"ZHAOSHANGBAIJIUC"}]
        """.trimIndent()))
        assertEquals(listOf("161725"), catalog.search("161725").map { it.code })
        assertEquals(listOf("161725", "012414"), catalog.search("白酒").map { it.code })
        assertEquals("招商中证白酒指数C", catalog.search("baijiuc").single().name)
        assertEquals("基金 999999", catalog.fund("999999").name)
        assertTrue(catalog.search("").isEmpty())
    }

    @Test fun responseIsValidatedAgainstTheRequestedPersonalCodesNotFourExamples() {
        val payload = """{"schema_version":2,"status":"ok","items":[{"code":"161725","kind":"official_nav",
            "status":"fresh","source":"eastmoney_official_nav","value_date":"2026-12-16","value_nav":1.23}]}"""
        val stamp = Instant.parse("2026-12-18T00:00:00Z")
        val record = parsePublicResponse(200, "application/json", setOf("161725"), { payload }) { stamp }
        assertEquals("161725", record.getValue("161725").fundCode)
        try {
            parsePublicResponse(200, "application/json", setOf("000001"), { payload }) { stamp }
            fail("Unrequested fund must never be accepted")
        } catch (error: QuoteFetchException) {
            assertEquals(FailureKind.RESPONSE, error.failure.kind)
        }
    }
}
