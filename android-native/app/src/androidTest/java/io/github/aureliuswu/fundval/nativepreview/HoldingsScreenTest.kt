package io.github.aureliuswu.fundval.nativepreview

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.math.BigDecimal
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HoldingsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sendsNothingUntilOneTimeConsentIsConfirmed() {
        var count = 0
        val row = LegacySafHolding("fund:000088", "000088", "测试", BigDecimal.ONE, null, Instant.EPOCH,
            Instant.EPOCH, null, 1, "synthetic", null)
        compose.setContent {
            FundValTheme {
                HoldingsScreen(HoldingsUi(shown = true, writable = true, rows = listOf(row)),
                    HoldingsActions({}, {}, { _, _ -> }, {}, {}, {}, { count++ }))
            }
        }
        compose.onNodeWithText("查询持仓净值").performClick()
        compose.runOnIdle { assertEquals(0, count) }
        compose.onNodeWithText("允许本次查询").performClick()
        compose.runOnIdle { assertEquals(1, count) }
    }
}
