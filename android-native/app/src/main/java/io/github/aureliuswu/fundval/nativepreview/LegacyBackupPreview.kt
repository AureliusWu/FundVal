package io.github.aureliuswu.fundval.nativepreview

import android.app.Application
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface BackupPreviewState {
    data object Closed : BackupPreviewState
    data object Idle : BackupPreviewState
    data object Reading : BackupPreviewState
    data object PreparingExport : BackupPreviewState
    data object Importing : BackupPreviewState
    data object Exporting : BackupPreviewState
    data class Notice(val message: String) : BackupPreviewState
    data class Summary(
        val active: Int,
        val deleted: Int,
        val updatedDate: String,
        val includesAccuracyHistory: Boolean,
        val review: ImportReviewUi? = null,
    ) : BackupPreviewState
    data class Error(val reason: LegacySafBackupError) : BackupPreviewState
}

internal sealed interface ImportReviewUi {
    data class Eligible(val counts: PortfolioImportCounts, private val removedCodes: List<String>) : ImportReviewUi {
        val removedPreview: String get() = removedCodes.take(10).joinToString("、")
        override fun toString() = "ImportReviewUi.Eligible([redacted])"
    }
    data class Blocked(val reason: PortfolioReviewError) : ImportReviewUi
}

private fun BackupPreviewState.committing() =
    this == BackupPreviewState.Importing || this == BackupPreviewState.Exporting || this == BackupPreviewState.PreparingExport

private val backupDate = DateTimeFormatter.ISO_LOCAL_DATE.withZone(chinaZone)

internal fun summarizeBackup(result: LegacySafReadResult): BackupPreviewState = when (result) {
    is LegacySafReadResult.Ready -> BackupPreviewState.Summary(
        result.preview.activeCount,
        result.preview.tombstoneCount,
        backupDate.format(result.preview.updatedAt),
        result.preview.excludedAccuracyHistory,
    )
    is LegacySafReadResult.Rejected -> BackupPreviewState.Error(result.error)
}

internal class LegacyBackupPreviewModel(app: Application) : AndroidViewModel(app) {
    private val mutable = MutableStateFlow<BackupPreviewState>(BackupPreviewState.Closed)
    private val repository = localPortfolioRepository(app)
    val state = mutable.asStateFlow()
    private var readJob: Job? = null
    private var readGeneration = 0L
    private var prepared: PreparedPortfolioImport? = null
    private var pendingExportBytes: ByteArray? = null
    private val exportRequests = MutableStateFlow<PortfolioExportKind?>(null)
    val exportRequest = exportRequests.asStateFlow()

    fun show() {
        if (mutable.value == BackupPreviewState.Closed) mutable.value = BackupPreviewState.Idle
    }

    fun close() {
        if (mutable.value.committing()) return
        readGeneration++
        readJob?.cancel()
        readJob = null
        prepared = null
        pendingExportBytes = null
        exportRequests.value = null
        mutable.value = BackupPreviewState.Closed
    }

    fun pickerUnavailable() {
        if (mutable.value != BackupPreviewState.Closed && !mutable.value.committing()) {
            prepared = null
            pendingExportBytes = null
            exportRequests.value = null
            mutable.value = BackupPreviewState.Error(LegacySafBackupError.SOURCE_UNREADABLE)
        }
    }

    fun pick(uri: Uri?) {
        if (mutable.value == BackupPreviewState.Closed || mutable.value.committing()) return
        val generation = ++readGeneration
        readJob?.cancel()
        readJob = null
        prepared = null
        if (uri == null) {
            mutable.value = BackupPreviewState.Idle
            return
        }
        if (uri.scheme != "content") {
            mutable.value = BackupPreviewState.Error(LegacySafBackupError.SOURCE_UNREADABLE)
            return
        }
        mutable.value = BackupPreviewState.Reading
        readJob = viewModelScope.launch {
            val inspected = withContext(Dispatchers.IO) { inspectSelectedFile(uri) }
            if (generation == readGeneration && mutable.value == BackupPreviewState.Reading) {
                prepared = inspected.second
                mutable.value = inspected.first
            }
        }
    }

    private fun inspectSelectedFile(uri: Uri): Pair<BackupPreviewState, PreparedPortfolioImport?> {
        // Use only the URI the person selects via SAF; no persisted permission or private legacy storage.
        val result = try {
            getApplication<Application>().contentResolver.openInputStream(uri)?.use(LegacySafBackupReader::read)
        } catch (_: SecurityException) { null }
        catch (_: IOException) { null }
        if (result == null) return BackupPreviewState.Error(LegacySafBackupError.SOURCE_UNREADABLE) to null
        val summary = summarizeBackup(result)
        if (summary !is BackupPreviewState.Summary || result !is LegacySafReadResult.Ready) return summary to null
        return when (val review = preparePortfolioImport(repository, result.preview, Instant.now())) {
            is PortfolioReview.Blocked -> summary.copy(review = ImportReviewUi.Blocked(review.reason)) to null
            is PortfolioReview.Ready -> summary.copy(review = ImportReviewUi.Eligible(review.prepared.counts,
                review.prepared.removedCodes)) to review.prepared
        }
    }

    fun confirmImport() {
        if ((mutable.value as? BackupPreviewState.Summary)?.review !is ImportReviewUi.Eligible) return
        val confirmed = prepared ?: return
        prepared = null // even a failed attempt requires a fresh preview and another confirmation
        mutable.value = BackupPreviewState.Importing
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { repository.applyImport(confirmed) }
            mutable.value = BackupPreviewState.Notice(when (result) {
                PortfolioImportWrite.SAVED -> "已合并到本机持仓，并保留导入前副本。"
                PortfolioImportWrite.STALE -> "预览后本机持仓已变动，未导入。请重新选择文件并核对。"
                PortfolioImportWrite.UNVERIFIED -> "未能确认导入成功。请重新打开持仓核对，切勿直接重复导入。"
            })
        }
    }

    fun beginExport(kind: PortfolioExportKind) {
        val current = mutable.value
        if (current.committing() || current == BackupPreviewState.Closed ||
            current == BackupPreviewState.Reading || pendingExportBytes != null) return
        mutable.value = BackupPreviewState.PreparingExport
        viewModelScope.launch {
            val bytes = withContext(Dispatchers.IO) { repository.exportBytes(kind) }
            if (bytes == null) {
                // No create picker yet; don't leave an empty document at the selected location.
                prepared = null
                mutable.value = BackupPreviewState.Notice(if (kind == PortfolioExportKind.CURRENT)
                    "没有已保存且可校验的当前持仓。" else "没有可校验的导入前副本。")
            } else {
                pendingExportBytes = bytes
                mutable.value = current
                exportRequests.value = kind
            }
        }
    }

    fun takeExportPicker(kind: PortfolioExportKind): Boolean {
        if (exportRequests.value != kind || pendingExportBytes == null || mutable.value == BackupPreviewState.Closed) return false
        exportRequests.value = null
        return true
    }

    fun exportTo(uri: Uri?) {
        val bytes = pendingExportBytes ?: return
        pendingExportBytes = null
        exportRequests.value = null
        if (uri == null || mutable.value == BackupPreviewState.Closed || mutable.value.committing()) return
        if (uri.scheme != "content") {
            mutable.value = BackupPreviewState.Notice("无法写入所选位置。")
            return
        }
        prepared = null
        mutable.value = BackupPreviewState.Exporting
        viewModelScope.launch {
            val notice = withContext(Dispatchers.IO) {
                val resolver = getApplication<Application>().contentResolver
                when (writeVerifiedPortfolioExport(bytes,
                    openOutput = { resolver.openOutputStream(uri, "wt") },
                    openReadback = { resolver.openInputStream(uri) })) {
                    PortableExportWrite.VERIFIED -> "已导出并读回核对 JSON 备份。请妥善保存。"
                    PortableExportWrite.UNVERIFIED -> "未能核对导出的文件。文件可能已创建，请重新打开检查；不会自动删除或重试。"
                }
            }
            mutable.value = BackupPreviewState.Notice(notice)
        }
    }
}

@Composable
internal fun BackupPreviewScreen(
    state: BackupPreviewState, choose: () -> Unit, close: () -> Unit,
    confirmImport: (() -> Unit)? = null, export: ((PortfolioExportKind) -> Unit)? = null,
) {
    var confirmDialog by remember { mutableStateOf(false) }
    BackHandler { if (!state.committing()) close() }
    val busy = state.committing() || state == BackupPreviewState.Reading
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { safePadding ->
        Column(Modifier.fillMaxSize().padding(safePadding).verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp).testTag("legacy-backup-preview"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TextButton(onClick = close, enabled = !state.committing()) { Text("返回") }
            Text("持仓备份与迁移", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("可读取旧版或本应用的 Schema 3 JSON。先预览再确认；选择文件不会直接写入持仓。")
            Button(onClick = choose, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("选择备份 JSON") }
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    BackupPreviewState.Closed -> Unit
                    BackupPreviewState.Idle -> Text("请选择通过“导出持仓”生成的文件。")
                    BackupPreviewState.Reading, BackupPreviewState.Importing, BackupPreviewState.Exporting,
                    BackupPreviewState.PreparingExport -> {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(when (state) {
                            BackupPreviewState.Reading -> "正在本机检查备份…"
                            BackupPreviewState.Importing -> "正在保留旧副本并核对保存…"
                            BackupPreviewState.PreparingExport -> "正在核对可导出的本机资料…"
                            else -> "正在写出并核对文件…"
                        })
                    }
                    is BackupPreviewState.Notice -> Text(state.message)
                    is BackupPreviewState.Error -> Text(backupErrorText(state.reason))
                    is BackupPreviewState.Summary -> {
                        Text(if (state.active == 0 && state.deleted == 0) "备份为空" else "备份格式有效",
                            style = MaterialTheme.typography.titleLarge)
                        Text("有效持仓：${state.active} 条")
                        Text("历史删除记录：${state.deleted} 条")
                        Text("备份更新日期（北京）：${state.updatedDate}")
                        if (state.includesAccuracyHistory) Text("此文件含估算准确率历史；本次不导入历史。")
                        Text("仅预览，未写入持仓。")
                        when (val review = state.review) {
                            null -> Unit
                            is ImportReviewUi.Blocked -> Text(reviewBlockText(review.reason))
                            is ImportReviewUi.Eligible -> {
                                Text("合并影响", style = MaterialTheme.typography.titleMedium)
                                ReviewSummary(review)
                                if (confirmImport != null) {
                                    OutlinedButton(onClick = { confirmDialog = true }) { Text("检查并确认导入") }
                                }
                            }
                        }
                    }
                }
            }
            if (export != null) {
                Text("导出包含份额、成本和备份身份信息。请自行选择安全位置；云盘由文件提供方处理。")
                OutlinedButton(onClick = { export(PortfolioExportKind.CURRENT) }, enabled = !busy) { Text("导出当前持仓") }
                OutlinedButton(onClick = { export(PortfolioExportKind.PRE_IMPORT) }, enabled = !busy) { Text("导出最近导入前副本") }
            }
        }
    }
    val ready = (state as? BackupPreviewState.Summary)?.review as? ImportReviewUi.Eligible
    if (confirmDialog && ready != null && confirmImport != null) {
        AlertDialog(onDismissRequest = { confirmDialog = false },
            title = { Text("合并到本机持仓？") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ReviewSummary(ready)
                Text("保留本机设备身份及导入前副本。只合并已核对的记录，不因缺少条目删除本机数据。")
            }},
            dismissButton = { TextButton(onClick = { confirmDialog = false }) { Text("取消") } },
            confirmButton = { TextButton(onClick = { confirmDialog = false; confirmImport() }) { Text("确认合并") } },
        )
    }
}

@Composable
private fun ReviewSummary(review: ImportReviewUi.Eligible) {
    val counts = review.counts
    Text("新增 ${counts.addedActive} 条，替换原记录 ${counts.replaced} 条，跳过同样或较旧记录 ${counts.unchangedOrOlder} 条。")
    if (counts.readded > 0) Text("其中重新加入已删除持仓 ${counts.readded} 条。")
    if (counts.tombstones > 0) Text("保留备份删除标记 ${counts.tombstones} 条。")
    if (counts.removedActive > 0) {
        Text("将从本机有效持仓移除 ${counts.removedActive} 条：${review.removedPreview}" +
            if (counts.removedActive > 10) " 等。" else "。", color = MaterialTheme.colorScheme.error)
    }
}

private fun reviewBlockText(reason: PortfolioReviewError): String = when (reason) {
    PortfolioReviewError.NO_CHANGE -> "没有需要写入的记录；空文件或较旧备份不会覆盖本机持仓。"
    PortfolioReviewError.LOCAL_UNAVAILABLE -> "本机持仓无法校验，已禁止导入。"
    PortfolioReviewError.DIVERGENT_TIE -> "同一持仓记录的版本相同但内容不一致。为避免错误覆盖，本次不合并任何记录。"
    PortfolioReviewError.LIMIT -> "合并结果超过 2000 条持仓与删除标记限制，未导入。"
    PortfolioReviewError.INVALID_COMBINATION -> "组合后的备份数据未通过安全检查，未导入。"
}

private fun backupErrorText(reason: LegacySafBackupError): String = when (reason) {
    LegacySafBackupError.EMPTY_FILE -> "文件没有内容。"
    LegacySafBackupError.TOO_LARGE -> "文件超过旧版备份的 4 MiB 限制。"
    LegacySafBackupError.SOURCE_UNREADABLE -> "无法打开或读取备份，请检查系统文件选择器或重新选择。"
    LegacySafBackupError.UNSUPPORTED_SCHEMA -> "不支持此备份版本。请用旧版或本应用重新导出 Schema 3 持仓文件。"
    LegacySafBackupError.INVALID_JSON, LegacySafBackupError.INVALID_UTF8 -> "文件不是有效的 UTF-8 JSON。"
    LegacySafBackupError.DUPLICATE_MEMBER, LegacySafBackupError.DUPLICATE_IDENTITY,
    LegacySafBackupError.INVALID_SHAPE, LegacySafBackupError.INVALID_HOLDING ->
        "无法识别此备份结构或数据。仅支持 Schema 3；原文件未更改。"
}
