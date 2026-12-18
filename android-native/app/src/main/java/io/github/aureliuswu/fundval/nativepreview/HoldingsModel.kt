package io.github.aureliuswu.fundval.nativepreview

import android.app.Application
import android.util.AtomicFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AtomicPortfolioSlot(private val path: File) : PortfolioSlot {
    private val file = AtomicFile(path)
    override fun read(): ByteArray? = try {
        file.openRead().use { input ->
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            val limit = LegacySafBackupReader.MAX_BACKUP_BYTES
            while (true) {
                val size = input.read(chunk, 0, minOf(chunk.size, limit - output.size() + 1))
                if (size < 0) break
                if (size == 0) {
                    val next = input.read()
                    if (next < 0) break
                    if (output.size() >= limit) throw IOException("portfolio_size")
                    output.write(next)
                } else {
                    if (output.size() + size > limit) throw IOException("portfolio_size")
                    output.write(chunk, 0, size)
                }
            }
            output.toByteArray()
        }
    } catch (failure: FileNotFoundException) {
        if (path.exists() || File(path.path + ".bak").exists()) throw failure
        null
    }
    override fun write(bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
    }
}

internal data class HoldingDraft(
    val code: String = "", val name: String = "", val shares: String = "", val cost: String = "",
    val editing: Boolean = false, val error: HoldingError? = null,
) {
    override fun toString() = "HoldingDraft([redacted])"
}
internal enum class HoldingField { CODE, NAME, SHARES, COST }

internal data class HoldingsUi(
    val shown: Boolean = false, val loading: Boolean = false, val saving: Boolean = false,
    val rows: List<LegacySafHolding> = emptyList(), val draft: HoldingDraft? = null,
    val error: HoldingError? = null, val savedMessage: String? = null, val writable: Boolean = false,
    val quotes: Map<String, QuoteRecord> = emptyMap(), val confirmedCodes: Set<String> = emptySet(),
    val refreshing: Boolean = false, val quoteMessage: String? = null,
) {
    override fun toString() = "HoldingsUi([redacted])"
}

internal fun localPortfolioRepository(app: Application): LocalPortfolioRepository {
    val path = app.noBackupFilesDir
    return LocalPortfolioRepository(
        AtomicPortfolioSlot(File(path, "native-portfolio-schema3-v1.json")),
        AtomicPortfolioSlot(File(path, "native-portfolio-previous-v1.json")),
        AtomicPortfolioSlot(File(path, "native-portfolio-before-import-v1.json")),
    ) { "native-" + UUID.randomUUID() }
}

internal class HoldingsModel(app: Application) : AndroidViewModel(app) {
    private val repository = localPortfolioRepository(app)
    private val mutable = MutableStateFlow(HoldingsUi())
    val state = mutable.asStateFlow()
    private var session: PortfolioSession? = null
    private var opening: Job? = null
    private var quoteJob: Job? = null
    private var generation = 0L

    fun open() {
        if (mutable.value.shown) return
        mutable.value = HoldingsUi(shown = true, loading = true)
        opening = viewModelScope.launch {
            session = withContext(Dispatchers.IO) { repository.open() }
            val ready = session
            mutable.value = HoldingsUi(shown = true, writable = ready != null,
                rows = ready?.portfolio?.active.orEmpty(), error = if (ready == null) HoldingError.DAMAGED else null)
        }
    }
    fun close() {
        if (mutable.value.saving) return
        opening?.cancel()
        invalidateQuotes()
        session = null
        mutable.value = HoldingsUi()
    }
    fun openEditor(existing: String?) {
        val current = mutable.value
        if (!current.shown || !current.writable || current.saving || current.draft != null) return
        val row = existing?.let { code -> current.rows.firstOrNull { it.fundCode == code } }
        if (existing != null && row == null) return
        val draft = if (row == null) HoldingDraft() else HoldingDraft(row.fundCode, row.fundName,
            row.shares.toPlainString(), row.costNav?.toPlainString().orEmpty(), editing = true)
        mutable.value = current.copy(draft = draft, savedMessage = null)
    }
    fun type(field: HoldingField, value: String) {
        val state = mutable.value
        val draft = state.draft ?: return
        if (state.saving) return
        val update = when (field) {
            HoldingField.CODE -> if (draft.editing) draft else draft.copy(code = value.take(12), error = null)
            HoldingField.NAME -> draft.copy(name = value.take(121), error = null)
            HoldingField.SHARES -> draft.copy(shares = value.take(32), error = null)
            HoldingField.COST -> draft.copy(cost = value.take(32), error = null)
        }
        mutable.value = state.copy(draft = update)
    }
    fun cancelEditor() {
        if (!mutable.value.saving) mutable.value = mutable.value.copy(draft = null)
    }
    fun saveEditor() {
        val draft = mutable.value.draft ?: return
        save(if (draft.editing) HoldingCommand.EDIT else HoldingCommand.ADD,
            draft.code, draft.name, draft.shares, draft.cost)
    }
    fun remove(code: String) = save(HoldingCommand.REMOVE, code, "", "", "")

    private fun save(command: HoldingCommand, code: String, name: String, shares: String, cost: String) {
        val current = mutable.value
        val base = session ?: return
        if (!current.shown || !current.writable || current.saving) return
        when (val edit = changeHolding(base.portfolio, command, code, name, shares, cost, Instant.now())) {
            is HoldingEdit.Rejected -> {
                mutable.value = if (current.draft != null) current.copy(draft = current.draft.copy(error = edit.error))
                    else current.copy(error = edit.error, savedMessage = null)
            }
            is HoldingEdit.Updated -> {
                invalidateQuotes()
                mutable.value = current.copy(saving = true, refreshing = false, confirmedCodes = emptySet(),
                    quoteMessage = null, savedMessage = null, error = null)
                viewModelScope.launch {
                    val saved = withContext(Dispatchers.IO) { repository.save(base, edit.portfolio) }
                    val ui = mutable.value
                    if (saved == null) {
                        // Keep the editor text, and don't overwrite from an unconfirmed baseline.
                        mutable.value = ui.copy(saving = false, writable = false, error = HoldingError.STORE,
                            draft = ui.draft?.copy(error = HoldingError.STORE))
                        return@launch
                    }
                    session = saved
                    val rows = saved.portfolio.active
                    val codes = rows.map { it.fundCode }.toSet()
                    mutable.value = ui.copy(saving = false, draft = null, rows = rows,
                        quotes = ui.quotes.filterKeys { it in codes }, savedMessage = when (command) {
                            HoldingCommand.ADD -> "已保存持仓。"
                            HoldingCommand.EDIT -> "已更新持仓。"
                            HoldingCommand.REMOVE -> "已移除持仓。"
                        })
                }
            }
        }
    }
    fun refreshAfterConsent() {
        val state = mutable.value
        val codes = state.rows.take(MAX_ACTIVE_HOLDINGS).map { it.fundCode }
        if (!state.shown || state.refreshing || state.saving || !state.writable || !requestableCodes(codes)) return
        val requestGeneration = ++generation
        mutable.value = state.copy(refreshing = true, confirmedCodes = emptySet(), quoteMessage = null)
        quoteJob = viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { PublicEstimates.fetch(codes) }
                if (requestGeneration != generation) return@launch
                val ui = mutable.value
                val (quotes, confirmed) = reconcile(ui.quotes, found)
                val normalized = confirmed.intersect(codes.toSet())
                mutable.value = ui.copy(quotes = quotes, confirmedCodes = normalized, refreshing = false,
                    quoteMessage = if (normalized.size == codes.size) "已核对行情，实际覆盖及日期见下方。"
                        else "部分行情未核对，未用零值补齐。")
            } catch (error: IOException) {
                if (requestGeneration != generation) return@launch
                mutable.value = mutable.value.copy(refreshing = false, confirmedCodes = emptySet(),
                    quoteMessage = classifyNetworkFailure(error).kind.explanation)
            }
        }
    }
    private fun invalidateQuotes() {
        generation++
        quoteJob?.cancel()
        quoteJob = null
    }
}
