package io.github.aureliuswu.fundval.nativepreview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.LocalDate

internal const val hasPreviewContent = true
internal const val watchlistReturnLabel = "返回离线演示"
internal fun previewModeLabel(live: Boolean) = if (live) "公开行情 · 只读预览" else "离线演示 · 非真实行情"
internal fun syntheticSourceLabel(source: String) = source.takeIf { it == "合成样本" }

internal val publicFunds = listOf(
    Fund("000001", "华夏成长混合"),
    Fund("000051", "华夏沪深300ETF联接A"),
    Fund("005844", "东方人工智能主题混合A"),
    Fund("012920", "易方达全球成长精选混合(QDII)人民币A")
)
internal val demoFunds = listOf(
    Fund("DEMO01", "演示 · 国内指数"),
    Fund("DEMO02", "演示 · 平盘基金"),
    Fund("DEMO03", "演示 · 海外基金"),
    Fund("DEMO04", "演示 · 暂无行情")
)

internal val demoQuotes = mapOf(
    "DEMO01" to Quote(QuoteType.INTRADAY, BigDecimal("1.236"), BigDecimal("0.86"),
        LocalDate.parse("2026-09-30"), LocalDate.parse("2026-09-29"), BigDecimal("1.2255"),
        "2026-09-30 14:30", "合成样本"),
    "DEMO02" to Quote(QuoteType.OFFICIAL, BigDecimal("1.23"), BigDecimal.ZERO,
        LocalDate.parse("2026-09-29"), LocalDate.parse("2026-09-28"), BigDecimal("1.23"),
        null, "合成样本"),
    "DEMO03" to Quote(QuoteType.QDII, null, BigDecimal("-0.42"),
        LocalDate.parse("2026-09-30"), LocalDate.parse("2026-09-28"), BigDecimal("1.82"),
        "2026-09-30 08:00", "合成样本")
)

@Composable
internal fun PreviewChannelHeader(state: PreviewState, selectMode: (Boolean) -> Unit, refresh: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("FundVal  /  0.2.0", color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        Text("蜉蝣基金预览", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Caption("观察列表 · 示例基金")
        if (!state.live) {
            InfoPanel("离线演示 · 非真实行情", "以下为固定合成样本，不会发起网络请求。")
            OutlinedButton(onClick = { selectMode(true) }, modifier = Modifier.fillMaxWidth()) {
                Text("启用公开行情")
            }
            Caption("启用后仅向司南公开接口请求 4 个固定示例基金代码。")
        } else {
            InfoPanel("公开行情 · 只读预览", statusText(state.refresh, state.failure))
            if (state.refresh == RefreshState.LOADING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Button(onClick = refresh, enabled = state.refresh != RefreshState.LOADING,
                modifier = Modifier.fillMaxWidth()) { Text("刷新公开行情") }
            TextButton(onClick = { selectMode(false) }) { Text("返回离线演示") }
        }
    }
}
