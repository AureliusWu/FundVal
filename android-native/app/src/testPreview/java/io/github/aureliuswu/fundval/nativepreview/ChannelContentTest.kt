package io.github.aureliuswu.fundval.nativepreview

import org.junit.Assert.*
import org.junit.Test

class ChannelContentTest {
    @Test fun previewHasExplicitSyntheticFixturesAndKeepsAllFourPublicExamples() {
        assertTrue(hasPreviewContent)
        assertEquals(4, publicFunds.size)
        assertEquals(4, PreviewState().funds.size)
        assertEquals(QuoteType.QDII, PreviewState().quoteFor(demoFunds[2]).quote?.type)
        assertTrue(previewModeLabel(false).contains("非真实行情"))
    }
}
