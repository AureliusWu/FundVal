package io.github.aureliuswu.fundval.nativepreview

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import org.junit.Rule
import org.junit.Test

class PreviewScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun demoShowsExplicitLabelAndZeroAndOpensOfficialDetail() {
        compose.setContent { FundValTheme { PreviewScreen(PreviewState(), {}, {}) } }
        compose.onNodeWithText("离线演示 · 非真实行情").assertIsDisplayed()
        compose.onNodeWithTag("preview-watchlist").performScrollToNode(hasTestTag("fund-DEMO02"))
        compose.onNodeWithText("0.00%").assertIsDisplayed()
        compose.onNodeWithTag("fund-DEMO02").performClick()
        compose.onNodeWithTag("preview-detail").assertIsDisplayed()
        compose.onNodeWithText("正式净值").assertIsDisplayed()
        compose.onNodeWithText("返回观察列表").performClick()
        compose.onNodeWithTag("preview-watchlist").assertIsDisplayed()
    }

    @Test fun offlineWithoutCacheShowsUnavailableAndNeverZero() {
        compose.setContent {
            FundValTheme { PreviewScreen(PreviewState(live = true, refresh = RefreshState.OFFLINE), {}, {}) }
        }
        compose.onNodeWithText("设备离线；如有数据，仅显示旧缓存。").assertIsDisplayed()
        compose.onNodeWithTag("preview-watchlist").performScrollToNode(hasTestTag("fund-000001"))
        compose.onNodeWithTag("fund-000001").assertIsDisplayed()
        compose.onNodeWithText("0.00%").assertDoesNotExist()
    }
}
