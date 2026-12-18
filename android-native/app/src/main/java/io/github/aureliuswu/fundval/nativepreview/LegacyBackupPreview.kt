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
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
    data class Summary(
        val active: Int,
        val deleted: Int,
        val updatedDate: String,
        val includesAccuracyHistory: Boolean,
    ) : BackupPreviewState
    data class Error(val reason: LegacySafBackupError) : BackupPreviewState
}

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
    val state = mutable.asStateFlow()
    private var readJob: Job? = null
    private var readGeneration = 0L

    fun show() {
        if (mutable.value == BackupPreviewState.Closed) mutable.value = BackupPreviewState.Idle
    }

    fun close() {
        readGeneration++
        readJob?.cancel()
        readJob = null
        mutable.value = BackupPreviewState.Closed
    }

    fun pickerUnavailable() {
        if (mutable.value != BackupPreviewState.Closed) {
            mutable.value = BackupPreviewState.Error(LegacySafBackupError.SOURCE_UNREADABLE)
        }
    }

    fun pick(uri: Uri?) {
        if (mutable.value == BackupPreviewState.Closed) return
        val generation = ++readGeneration
        readJob?.cancel()
        readJob = null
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
            val summary = withContext(Dispatchers.IO) {
                // User-selected SAF URI. Do not persist its grant, use it again, or materialize it as a copy.
                val result = try {
                    getApplication<Application>().contentResolver.openInputStream(uri)
                        ?.use(LegacySafBackupReader::read)
                } catch (_: SecurityException) { null }
                catch (_: IOException) { null }
                result?.let(::summarizeBackup) ?: BackupPreviewState.Error(LegacySafBackupError.SOURCE_UNREADABLE)
            }
            // Never deliver a result that lost its selection while the provider was still reading.
            if (generation == readGeneration && mutable.value != BackupPreviewState.Closed) mutable.value = summary
        }
    }
}

@Composable
internal fun BackupPreviewScreen(state: BackupPreviewState, choose: () -> Unit, close: () -> Unit) {
    BackHandler(onBack = close)
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { safePadding ->
        Column(Modifier.fillMaxSize().padding(safePadding).verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp).testTag("legacy-backup-preview"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TextButton(onClick = close) { Text("返回") }
            Text("查看旧版持仓备份", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("仅检查旧版导出的 JSON 备份。不会导入或改写持仓，不保存文件或文件访问权限，也不会上传内容。")
            Button(onClick = choose, enabled = state != BackupPreviewState.Reading, modifier = Modifier.fillMaxWidth()) {
                Text("选择备份 JSON")
            }
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    BackupPreviewState.Closed -> Unit
                    BackupPreviewState.Idle -> Text("请选择旧版通过“导出持仓”生成的文件。")
                    BackupPreviewState.Reading -> {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("正在本机检查备份…")
                    }
                    is BackupPreviewState.Summary -> {
                        Text(if (state.active == 0 && state.deleted == 0) "备份为空" else "备份格式有效",
                            style = MaterialTheme.typography.titleLarge)
                        Text("有效持仓：${state.active} 条")
                        Text("历史删除记录：${state.deleted} 条")
                        Text("备份更新日期（北京）：${state.updatedDate}")
                        if (state.includesAccuracyHistory) Text("文件含估算准确率历史，本页不展示或保留历史。")
                        Text("仅预览，未写入持仓。")
                    }
                    is BackupPreviewState.Error -> Text(backupErrorText(state.reason))
                }
            }
        }
    }
}

private fun backupErrorText(reason: LegacySafBackupError): String = when (reason) {
    LegacySafBackupError.EMPTY_FILE -> "文件没有内容。"
    LegacySafBackupError.TOO_LARGE -> "文件超过旧版备份的 4 MiB 限制。"
    LegacySafBackupError.SOURCE_UNREADABLE -> "无法打开或读取备份，请检查系统文件选择器或重新选择。"
    LegacySafBackupError.UNSUPPORTED_SCHEMA -> "不支持此备份版本。请选择旧版导出的 Schema 3 持仓文件。"
    LegacySafBackupError.INVALID_JSON, LegacySafBackupError.INVALID_UTF8 -> "文件不是有效的 UTF-8 JSON。"
    LegacySafBackupError.DUPLICATE_MEMBER, LegacySafBackupError.DUPLICATE_IDENTITY,
    LegacySafBackupError.INVALID_SHAPE, LegacySafBackupError.INVALID_HOLDING ->
        "备份结构或持仓数据未通过检查。原文件未更改。"
}
