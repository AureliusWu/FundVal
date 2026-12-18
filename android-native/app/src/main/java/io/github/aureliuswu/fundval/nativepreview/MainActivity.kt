package io.github.aureliuswu.fundval.nativepreview

import android.content.ActivityNotFoundException
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private val model by viewModels<PreviewViewModel>()
    private val backupModel by viewModels<LegacyBackupPreviewModel>()
    private val holdingsModel by viewModels<HoldingsModel>()
    private val chooseBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> backupModel.pick(uri) }
    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        backupModel.exportTo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val backupState by backupModel.state.collectAsStateWithLifecycle()
            val holdingsState by holdingsModel.state.collectAsStateWithLifecycle()
            val exportRequest by backupModel.exportRequest.collectAsStateWithLifecycle()
            LaunchedEffect(exportRequest) {
                val kind = exportRequest ?: return@LaunchedEffect
                if (backupModel.takeExportPicker(kind)) {
                    try {
                        createBackup.launch(if (kind == PortfolioExportKind.CURRENT)
                            "fuyu-holdings.json" else "fuyu-holdings-before-import.json")
                    } catch (_: ActivityNotFoundException) {
                        backupModel.pickerUnavailable()
                    }
                }
            }
            FundValTheme {
                if (holdingsState.shown) {
                    HoldingsScreen(holdingsState, HoldingsActions(
                        holdingsModel::close, holdingsModel::openEditor, holdingsModel::type, holdingsModel::cancelEditor,
                        holdingsModel::saveEditor, holdingsModel::remove, holdingsModel::refreshAfterConsent))
                } else if (backupState == BackupPreviewState.Closed) {
                    PreviewScreen(state, model::selectMode, model::refresh,
                        WatchlistActions(model::openWatchlist, model::searchCatalog, model::updateWatchlist, model::setPersonalOptIn),
                        viewBackup = backupModel::show, viewHoldings = holdingsModel::open)
                } else {
                    BackupPreviewScreen(backupState, choose = {
                        try {
                            chooseBackup.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                        } catch (_: ActivityNotFoundException) {
                            backupModel.pickerUnavailable()
                        }
                    }, close = backupModel::close, confirmImport = backupModel::confirmImport,
                        export = backupModel::beginExport)
                }
            }
        }
    }
}

private val Day = lightColorScheme(
    primary = Color(0xFF215646),
    onPrimary = Color.White,
    background = Color(0xFFF6F5EF),
    onBackground = Color(0xFF1A2924),
    surface = Color(0xFFFCFCF7),
    onSurface = Color(0xFF1A2924),
    surfaceVariant = Color(0xFFE6EBE1),
    onSurfaceVariant = Color(0xFF414E47),
    primaryContainer = Color(0xFFD8ECDD),
    onPrimaryContainer = Color(0xFF143A30)
)
private val Night = darkColorScheme(
    primary = Color(0xFFA3D7BC),
    onPrimary = Color(0xFF15372C),
    background = Color(0xFF14221D),
    onBackground = Color(0xFFDDEAE0),
    surface = Color(0xFF1A2923),
    onSurface = Color(0xFFDDEAE0),
    surfaceVariant = Color(0xFF33463C),
    onSurfaceVariant = Color(0xFFC0CEC3),
    primaryContainer = Color(0xFF2D594B),
    onPrimaryContainer = Color(0xFFDCEEDD)
)

@Composable
internal fun FundValTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Night else Day, content = content)
}

internal data class WatchlistActions(
    val open: () -> Unit,
    val search: (String) -> Unit,
    val edit: (String, Boolean) -> Unit,
    val optIn: (Boolean) -> Unit,
)

@Composable
internal fun PreviewScreen(
    state: PreviewState, selectMode: (Boolean) -> Unit, refresh: () -> Unit, watch: WatchlistActions? = null,
    viewBackup: (() -> Unit)? = null,
    viewHoldings: (() -> Unit)? = null,
) {
    var selectedCode by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val selected = state.funds.firstOrNull { it.code == selectedCode }
    val listState = rememberLazyListState()
    BackHandler(enabled = selected != null || (state.personal && !state.savingWatchlist)) {
        if (selected != null) selectedCode = null else {
            query = ""
            selectMode(false)
        }
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { safePadding ->
        val page = Modifier.fillMaxSize().padding(safePadding)
        val inset = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 28.dp)
        if (selected == null) {
            LazyColumn(page.testTag("preview-watchlist"), state = listState, contentPadding = inset,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    if (state.personal && watch != null) {
                        WatchlistHeader(state, watch, query, onQuery = { query = it; watch.search(it) },
                            leave = { query = ""; selectMode(false) }, refresh = refresh)
                    } else {
                        WatchHeader(state, selectMode, refresh)
                        if (watch != null) TextButton(onClick = watch.open) { Text("我的自选") }
                    }
                }
                if (viewHoldings != null) item {
                    Button(onClick = viewHoldings, modifier = Modifier.testTag("open-local-holdings")) { Text("我的持仓") }
                }
                if (viewBackup != null) item {
                    TextButton(onClick = viewBackup, modifier = Modifier.testTag("open-legacy-backup")) {
                        Text("持仓备份与迁移")
                    }
                }
                items(state.funds, key = { it.code }) { fund ->
                    FundCard(fund, state.quoteFor(fund), state.live) { selectedCode = fund.code }
                }
                item {
                    if (state.personal && state.personalFunds.isEmpty() && state.watchlistWritable) {
                        Caption("暂无自选。可按基金名称、拼音或 6 位代码添加。")
                    }
                    Caption("公开行情仅供参考。此候选不支持账户交易、OCR 或同步。")
                }
            }
        } else {
            val shown = state.quoteFor(selected)
            LazyColumn(page.testTag("preview-detail"), contentPadding = inset,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { selectedCode = null }) {
                            Text(if (state.personal) "返回我的自选" else "返回观察列表")
                        }
                        Caption(when {
                            state.personal -> "我的自选 · 公开行情"
                            state.live -> "公开行情 · 只读预览"
                            else -> "离线演示 · 非真实行情"
                        })
                        Text(selected.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Caption(selected.code)
                    }
                }
                item {
                    val selectedQuote = shown.quote
                    DetailBlock("正式净值", selectedQuote?.takeIf { it.type == QuoteType.OFFICIAL }, shown, state.live)
                }
                item {
                    val estimate = shown.quote?.takeUnless { it.type == QuoteType.OFFICIAL }
                    DetailBlock(estimate?.type?.label ?: "估算", estimate, shown, state.live)
                }
                item {
                    Caption("净值基期、数据日期与获取时刻分别显示。估算不等同于正式净值。")
                    if (state.personal && watch != null) {
                        TextButton(onClick = { watch.edit(selected.code, false); selectedCode = null },
                            enabled = state.watchlistWritable && !state.savingWatchlist) { Text("移除自选") }
                    }
                }
            }
        }
    }
}

@Composable
private fun WatchlistHeader(
    state: PreviewState, watch: WatchlistActions, query: String, onQuery: (String) -> Unit,
    leave: () -> Unit, refresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = leave, enabled = !state.savingWatchlist) { Text("返回离线演示") }
        Text("我的自选", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Caption("仅保存在此设备。自选不等于持仓；搜索词不上传。")
        if (state.catalogLoading) Caption("正在读取本地基金目录…")
        if (state.catalogFailed) Caption("本地目录不可用，仍可用 6 位代码添加。")
        val canEdit = state.watchlistWritable && !state.savingWatchlist
        OutlinedTextField(
            value = query,
            onValueChange = { onQuery(it.take(48)) },
            enabled = canEdit, singleLine = true,
            label = { Text("名称、拼音或基金代码") },
            modifier = Modifier.fillMaxWidth().testTag("watchlist-search"),
        )
        val code = query.trim()
        val matches = state.catalogMatches
        if (isPublicFundCode(code) && matches.none { it.code == code } && code !in state.personalFunds.map { it.code }) {
            OutlinedButton(onClick = { watch.edit(code, true); onQuery("") }, enabled = canEdit) {
                Text("添加代码 $code")
            }
        }
        for (match in matches) {
            val added = state.personalFunds.any { it.code == match.code }
            TextButton(
                onClick = { watch.edit(match.code, true); onQuery("") }, enabled = canEdit && !added,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (added) match.name + " · " + match.code + " · 已添加"
                else "添加 " + match.name + " · " + match.code) }
        }
        state.watchlistMessage?.let {
            Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium)
        }
        if (!state.personalOptIn) {
            Caption("允许后，仅在手动刷新时向司南公开接口发送自选基金代码。不发送金额、持仓或账户；可随时关闭。")
            OutlinedButton(onClick = { watch.optIn(true) }, enabled = canEdit && !state.catalogLoading) {
                Text("允许发送自选代码")
            }
        } else {
            InfoPanel("自选公开行情", statusText(state.refresh, state.failure))
            if (state.refresh == RefreshState.LOADING) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Button(onClick = refresh, enabled = canEdit && state.personalFunds.isNotEmpty() &&
                state.refresh != RefreshState.LOADING, modifier = Modifier.fillMaxWidth()) { Text("刷新我的自选") }
            TextButton(onClick = { watch.optIn(false) }, enabled = !state.savingWatchlist) { Text("关闭自选联机") }
        }
    }
}

@Composable
private fun WatchHeader(state: PreviewState, selectMode: (Boolean) -> Unit, refresh: () -> Unit) {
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

private fun statusText(refresh: RefreshState, failure: QuoteFailure?): String = when (refresh) {
    RefreshState.IDLE -> "点刷新获取最新可用数据。"
    RefreshState.LOADING -> "正在请求司南公开接口…"
    RefreshState.READY -> "已取得公开行情；具体日期见每只基金。"
    RefreshState.UNCHANGED -> "已核对公开行情，没有新报价；保留原获取时刻。"
    RefreshState.PARTIAL -> "部分行情未更新；旧缓存和不可用项已分开标注。"
    RefreshState.OFFLINE -> "设备离线；如有数据，仅显示旧缓存。"
    RefreshState.ERROR -> failure?.let {
        "${it.kind.explanation}\n如有数据，仅显示旧缓存。诊断：${it.code}"
    } ?: "公开行情刷新失败。如有数据，仅显示旧缓存，可重试。"
}

@Composable
private fun InfoPanel(title: String, content: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.SemiBold)
            Text(content, color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun FundCard(fund: Fund, shown: QuoteUi, live: Boolean, onOpen: () -> Unit) {
    val quote = shown.quote
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth().testTag("fund-${fund.code}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(fund.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Caption(fund.code)
            if (quote == null) {
                Caption("行情不可用 · 暂无可展示数据")
            } else {
                val dateLabel = if (quote.type == QuoteType.QDII) "目标净值日" else "数据日期"
                Caption(quote.type.label + " · " + dateLabel + " " + quote.asOf)
                Text(formatChange(quote.change), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("change-" + fund.code))
                val valueLabel = if (quote.type == QuoteType.OFFICIAL) "净值" else "估算净值"
                Caption(valueLabel + " " + formatNav(quote.nav) + " · " + sourceLabel(quote.source))
                val tags = quoteTags(shown, quote, live, LocalDate.now(chinaZone))
                if (tags.isNotEmpty()) Caption(tags.joinToString(" · "))
            }
        }
    }
}

private val receivedTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(chinaZone)

@Composable
private fun DetailBlock(title: String, quote: Quote?, shown: QuoteUi, live: Boolean) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (quote == null) {
                Caption("暂无此类行情")
                return@Column
            }
            val tags = quoteTags(shown, quote, live, LocalDate.now(chinaZone))
            if (tags.isNotEmpty()) Caption(tags.joinToString(" · "))
            Text(formatChange(quote.change), style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Caption("${if (quote.type == QuoteType.OFFICIAL) "净值" else "估算净值"} ${formatNav(quote.nav)}")
            HorizontalDivider()
            Caption("${if (quote.type == QuoteType.QDII) "目标净值日" else "数据日期"}：${quote.asOf}")
            Caption("净值基期：${quote.baseDate ?: "—"} · ${formatNav(quote.baseNav)}")
            Caption("源报价时间（北京）：${quote.observed ?: "—"}")
            Caption("该条数据首次获取（北京）：${shown.received?.let(receivedTime::format) ?: "—"}")
            Caption("来源：${sourceLabel(quote.source)}")
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}
