package io.github.aureliuswu.fundval.nativepreview

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BackupPreviewScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mergeWaitsForSecondConfirmationAndSummarizesRemoval() {
        var confirmations = 0
        compose.setContent {
            FundValTheme {
                BackupPreviewScreen(BackupPreviewState.Summary(1, 1, "2026-12-17", false,
                    ImportReviewUi.Eligible(PortfolioImportCounts(1, 1, 1, 0, 1, 0), listOf("000010"))),
                    choose = {}, close = {}, confirmImport = { confirmations++ })
            }
        }
        compose.onNodeWithText("检查并确认导入").performClick()
        compose.runOnIdle { assertEquals(0, confirmations) }
        compose.onNodeWithText("确认合并").performClick()
        compose.runOnIdle { assertEquals(1, confirmations) }
    }

    @Test fun successfulReadShowsOnlySummaryAndDoesNotOfferImport() {
        var pickCount = 0
        compose.setContent {
            FundValTheme {
                BackupPreviewScreen(BackupPreviewState.Summary(1, 2, "2026-12-17", true),
                    choose = { pickCount++ }, close = {})
            }
        }
        compose.onNodeWithText("有效持仓：1 条").assertIsDisplayed()
        compose.onNodeWithText("历史删除记录：2 条").assertIsDisplayed()
        compose.onNodeWithText("仅预览，未写入持仓。").assertIsDisplayed()
        compose.onNodeWithText("确认导入").assertDoesNotExist()
        compose.onNodeWithText("选择备份 JSON").performClick()
        compose.runOnIdle { assertEquals(1, pickCount) }
    }
}
