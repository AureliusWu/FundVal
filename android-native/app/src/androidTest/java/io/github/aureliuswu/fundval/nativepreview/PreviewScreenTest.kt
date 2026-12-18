package io.github.aureliuswu.fundval.nativepreview

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import java.time.Instant
import org.junit.Rule
import org.junit.Test

class PreviewScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun personalEntryRequiresConsentAndAddsSixDigitCodeWithoutRequest() {
        var action = ""
        compose.setContent {
            FundValTheme {
                PreviewScreen(PreviewState(live = true, personal = true), {}, { action = "fetch" },
                    WatchlistActions({}, {}, { code, add -> action = if (add) code else "remove" },
                        { enabled -> action = if (enabled) "allow" else "deny" }))
            }
        }
        compose.onNodeWithText("刷新我的自选").assertDoesNotExist()
        compose.onNodeWithTag("watchlist-search").performTextInput("161725")
        compose.onNodeWithText("添加代码 161725").performClick()
        compose.runOnIdle { check(action == "161725") }
        compose.onNodeWithTag("preview-watchlist").performScrollToNode(androidx.compose.ui.test.hasText("允许发送自选代码"))
        compose.onNodeWithText("允许发送自选代码").performClick()
        compose.runOnIdle { check(action == "allow") }
    }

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
    @Test fun actualAndroidParserAndListShowOfficialDateSourcePrecisionAndOldCache() {
        val response = """{"schema_version":2,"status":"degraded","items":[
           {"code":"000001","kind":"official_nav","status":"stale","source":"eastmoney_official_nav",
            "value_date":"2026-09-29","value_nav":1.230,"base_nav_date":"2026-09-28","value_change":0}
        ]}"""
        val records = parsePublicResponse(200, "application/json", setOf("000001"), { response }) {
            Instant.parse("2026-09-30T06:00:00Z")
        }
        compose.setContent {
            FundValTheme { PreviewScreen(PreviewState(live = true, records = records, refresh = RefreshState.ERROR,
                failure = QuoteFailure(FailureKind.TIMEOUT)), {}, {}) }
        }
        compose.onNodeWithText("诊断：TIMEOUT", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("preview-watchlist").performScrollToNode(hasTestTag("fund-000001"))
        compose.onNodeWithText("正式净值 · 数据日期 2026-09-29").assertIsDisplayed()
        compose.onNodeWithText("净值 1.230 · 东方财富 · 司南公开接口").assertIsDisplayed()
        compose.onNodeWithText("旧缓存 · 源行情过期").assertIsDisplayed()
    }
}
