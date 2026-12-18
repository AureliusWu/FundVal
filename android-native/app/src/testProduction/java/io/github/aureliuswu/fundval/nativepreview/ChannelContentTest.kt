package io.github.aureliuswu.fundval.nativepreview

import org.junit.Assert.*
import org.junit.Test

class ChannelContentTest {
    @Test fun productionDefaultsToNoDemoNoFixedFundsAndNoQuote() {
        assertFalse(hasPreviewContent)
        assertTrue(PreviewState().funds.isEmpty())
        assertTrue(PreviewState(live = true).funds.isEmpty())
        assertTrue(demoQuotes.isEmpty())
        assertTrue(publicFunds.isEmpty())
        assertNull(PreviewState().quoteFor(Fund("000001", "Fixture")).quote)
        assertEquals("返回首页", watchlistReturnLabel)
    }
}
