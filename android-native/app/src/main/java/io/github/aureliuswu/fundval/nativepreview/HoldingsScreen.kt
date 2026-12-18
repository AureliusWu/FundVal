package io.github.aureliuswu.fundval.nativepreview

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

internal data class HoldingsActions(
    val close: () -> Unit, val edit: (String?) -> Unit, val type: (HoldingField, String) -> Unit,
    val cancelEdit: () -> Unit, val saveEdit: () -> Unit, val remove: (String) -> Unit, val confirmedRefresh: () -> Unit,
)

@Composable
internal fun HoldingsScreen(state: HoldingsUi, actions: HoldingsActions) {
    var removeCode by remember { mutableStateOf<String?>(null) }
    var consent by remember { mutableStateOf(false) }
    BackHandler { if (!state.saving) actions.close() }
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { safe ->
        LazyColumn(Modifier.fillMaxSize().padding(safe).testTag("local-holdings"),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = actions.close, enabled = !state.saving) { Text("返回首页") }
                    Text("我的持仓", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("手工记账，仅保存在本机。持仓与自选分开。")
                    if (state.loading || state.saving || state.refreshing) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                        state.error?.let { Text(it.messageZh, color = MaterialTheme.colorScheme.error) }
                        state.savedMessage?.let { Text(it) }
                        state.quoteMessage?.let { Text(it) }
                    }
                    Button(onClick = { actions.edit(null) },
                        enabled = state.writable && !state.saving && state.rows.size < MAX_ACTIVE_HOLDINGS) {
                        Text("新增持仓")
                    }
                    if (state.rows.isNotEmpty()) {
                        OutlinedButton(onClick = { consent = true },
                            enabled = state.writable && !state.saving && !state.refreshing) {
                            Text("查询持仓净值")
                        }
                        if (state.rows.size > MAX_ACTIVE_HOLDINGS) Text("本次只查询按代码排列的前 50 只；其他持仓仍在本机。")
                        val fresh = state.quotes.filterKeys { it in state.confirmedCodes }
                        val coverage = portfolioValuation(state.rows, fresh)
                        Text("本轮有效正式净值：${coverage.covered}/${coverage.total} 只",
                            style = MaterialTheme.typography.titleSmall)
                        if (coverage.commonDate != null) {
                            Text("净值日期均为 ${coverage.commonDate}。币种未核验，不合计持仓值。")
                        } else {
                            Text("覆盖不足或净值日期不一致，不合计持仓值。")
                        }
                    } else if (state.writable) {
                        Text("暂无持仓，可手工添加基金代码、真实份额和成本净值。")
                    }
                }
            }
            items(state.rows, key = { it.fundCode }) { row ->
                HoldingCard(row, state.quotes[row.fundCode],
                    row.fundCode in state.confirmedCodes, state.writable && !state.saving,
                    edit = { actions.edit(row.fundCode) }, remove = { removeCode = row.fundCode })
            }
        }
    }
    state.draft?.let { HoldingEditor(it, state, actions) }
    val delete = state.rows.firstOrNull { it.fundCode == removeCode }
    if (delete != null) {
        AlertDialog(onDismissRequest = { removeCode = null }, title = { Text("移除此持仓？") },
            text = { Text("将从本机持仓移除 ${delete.fundName}（${delete.fundCode}）。不影响真实账户，不会发生交易。") },
            confirmButton = { TextButton(onClick = { removeCode = null; actions.remove(delete.fundCode) }) { Text("移除持仓") } },
            dismissButton = { TextButton(onClick = { removeCode = null }) { Text("取消") } })
    }
    if (consent) {
        AlertDialog(onDismissRequest = { consent = false }, title = { Text("允许本次查询持仓净值？") },
            text = { Text("本次仅向司南公开接口发送本次查询的持仓基金代码。服务可见连接 IP；不发送份额、成本、金额、设备标识或账户。") },
            confirmButton = { TextButton(onClick = { consent = false; actions.confirmedRefresh() }) { Text("允许本次查询") } },
            dismissButton = { TextButton(onClick = { consent = false }) { Text("取消") } })
    }
}

@Composable
private fun HoldingEditor(draft: HoldingDraft, state: HoldingsUi, actions: HoldingsActions) {
    fun input(field: HoldingField): (String) -> Unit = { actions.type(field, it) }
    AlertDialog(
        onDismissRequest = actions.cancelEdit,
        title = { Text(if (draft.editing) "编辑持仓" else "新增持仓") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(draft.code, input(HoldingField.CODE), label = { Text("基金代码（6 位）") },
                    singleLine = true, enabled = !draft.editing && !state.saving,
                    modifier = Modifier.fillMaxWidth().testTag("holding-code"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(draft.name, input(HoldingField.NAME), label = { Text("基金名称（可空）") },
                    singleLine = true, enabled = !state.saving, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.shares, input(HoldingField.SHARES), label = { Text("真实份额") },
                    singleLine = true, enabled = !state.saving, modifier = Modifier.fillMaxWidth().testTag("holding-shares"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                OutlinedTextField(draft.cost, input(HoldingField.COST), label = { Text("成本净值（可空）") },
                    singleLine = true, enabled = !state.saving, modifier = Modifier.fillMaxWidth().testTag("holding-cost"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                Text("空白表示未知成本。输入 0 表示成本确为 0。")
                draft.error?.let { Text(it.messageZh, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        },
        confirmButton = { TextButton(onClick = actions.saveEdit, enabled = state.writable && !state.saving) { Text("保存持仓") } },
        dismissButton = { TextButton(onClick = actions.cancelEdit, enabled = !state.saving) { Text("取消") } },
    )
}

@Composable
private fun HoldingCard(
    row: LegacySafHolding, quote: QuoteRecord?, confirmed: Boolean, canEdit: Boolean,
    edit: () -> Unit, remove: () -> Unit,
) {
    val valuation = holdingValuation(row, quote)
    Card(modifier = Modifier.fillMaxWidth().testTag("holding-" + row.fundCode)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(row.fundName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(row.fundCode, style = MaterialTheme.typography.labelMedium)
            Text("份额 ${row.shares.toPlainString()} · 成本净值 ${row.costNav?.toPlainString() ?: "未知"}")
            if (valuation == null) {
                Text("暂无可用正式净值；不显示持仓值或盈亏。")
            } else {
                Text("正式净值 ${formatNav(valuation.nav)} · ${valuation.asOf} · 东方财富")
                if (!confirmed || valuation.stale) Text("旧结果或源行情过期，未计入本轮覆盖。")
                val base = valuation.intervalBase
                val interval = valuation.intervalStart
                if (base != null && interval != null) Text("净值区间：$interval ${formatNav(base)} → ${valuation.asOf} ${formatNav(valuation.nav)}")
                Text("按该日净值计的持仓值 ${formatPortfolioMoney(valuation.value)}（净值原币种）")
                Text(valuation.costProfit?.let { "相对成本盈亏 ${formatPortfolioMoney(it)}（假设成本同币种）" }
                    ?: "成本未知，不计算相对成本盈亏。")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = edit, enabled = canEdit) { Text("编辑") }
                TextButton(onClick = remove, enabled = canEdit) { Text("移除") }
            }
        }
    }
}
