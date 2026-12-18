package io.github.aureliuswu.fundval.nativepreview

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.AtomicFile
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant

internal class PreviewViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("native_preview_public_quotes", Context.MODE_PRIVATE)
    private val personalPrefs = app.getSharedPreferences("native_watchlist_quotes_v1", Context.MODE_PRIVATE)
    private val watchFile = AtomicFile(File(app.noBackupFilesDir, "native-watchlist-v1"))
    private var watchCodes: List<String> = emptyList()
    private var catalog: FundCatalog? = null
    private var loadingWatchlist: Job? = null
    private var searchJob: Job? = null
    private var quoteGeneration = 0L
    private val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val mutable = MutableStateFlow(PreviewState())
    val state = mutable.asStateFlow()
    private var refreshJob: Job? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { viewModelScope.launch { checkNetwork() } }
        override fun onLost(network: Network) { viewModelScope.launch { checkNetwork() } }
    }

    init {
        connectivity.registerDefaultNetworkCallback(networkCallback)
        // No network activity until the explicit public-mode choice is enabled.
        if (hasPreviewContent && prefs.getBoolean("public_mode", false)) {
            enterPublicMode()
        }
    }

    fun selectMode(public: Boolean) {
        if (public && !hasPreviewContent) return
        if (mutable.value.savingWatchlist || (!mutable.value.personal && public == mutable.value.live)) return
        invalidateQuotes()
        searchJob?.cancel()
        loadingWatchlist?.cancel()
        if (hasPreviewContent) prefs.edit { putBoolean("public_mode", public) }
        if (public) {
            enterPublicMode()
        } else {
            refreshJob?.cancel()
            mutable.value = PreviewState()
        }
    }

    private fun enterPublicMode() {
        if (!hasPreviewContent) return
        mutable.value = PreviewState(live = true)
        refreshJob = viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { readCache(prefs, publicFunds.map { it.code }) }
            mutable.value = mutable.value.copy(records = cached)
            performRefresh()
        }
    }

    fun openWatchlist() {
        if (mutable.value.personal || mutable.value.savingWatchlist) return
        invalidateQuotes()
        searchJob?.cancel()
        mutable.value = PreviewState(live = true, personal = true, watchlistWritable = false, catalogLoading = true)
        loadingWatchlist = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) { readWatchlist() }
            watchCodes = loaded.orEmpty()
            val loadedCatalog = catalog ?: withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().assets.open("fund-catalog.json")
                        .reader(Charsets.UTF_8).let(::readFundCatalog)
                }.getOrNull()
            }
            catalog = loadedCatalog
            val cached = withContext(Dispatchers.IO) { readCache(personalPrefs, watchCodes) }
            mutable.value = mutable.value.copy(
                personalFunds = watchCodes.map(::fundFor),
                records = cached,
                personalOptIn = personalPrefs.getBoolean("opt_in", false),
                watchlistWritable = loaded != null,
                watchlistMessage = if (loaded == null) "无法读取自选；已保留原文件，未覆盖。" else null,
                catalogLoading = false,
                catalogFailed = loadedCatalog == null,
            )
        }
    }

    fun searchCatalog(input: String) {
        if (!mutable.value.personal) return
        searchJob?.cancel()
        val source = catalog
        if (source == null || input.isBlank()) {
            mutable.value = mutable.value.copy(catalogMatches = emptyList())
            return
        }
        // Clear old results immediately, so a quick tap cannot add a previous search result.
        mutable.value = mutable.value.copy(catalogMatches = emptyList())
        searchJob = viewModelScope.launch {
            val matches = withContext(Dispatchers.Default) { source.search(input) }
            if (mutable.value.personal) mutable.value = mutable.value.copy(catalogMatches = matches)
        }
    }

    private fun fundFor(code: String) = catalog?.fund(code) ?: Fund(code, "基金 $code")

    private fun readWatchlist(): List<String>? = try {
        watchFile.openRead().use {
            val bytes = ByteArray(MAX_WATCHLIST * 7)
            var size = 0
            while (size < bytes.size) {
                val count = it.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size == bytes.size) null else decodeWatchlist(String(bytes, 0, size, Charsets.UTF_8))
        }
    } catch (_: FileNotFoundException) {
        // Missing is empty. Unreadable existing data is not permission to overwrite it.
        if (watchFile.baseFile.exists() || File(watchFile.baseFile.path + ".bak").exists()) null else emptyList()
    } catch (_: IOException) { null }

    private fun writeWatchlist(codes: List<String>): Boolean {
        val data = encodeWatchlist(codes).toByteArray(Charsets.UTF_8)
        val stream = try { watchFile.startWrite() } catch (_: IOException) { return false }
        return try {
            stream.write(data)
            watchFile.finishWrite(stream)
            readWatchlist() == codes
        } catch (_: IOException) {
            watchFile.failWrite(stream)
            false
        }
    }

    fun updateWatchlist(raw: String, add: Boolean) {
        val current = mutable.value
        if (!current.personal || !current.watchlistWritable || current.savingWatchlist) return
        val code = raw.trim()
        val error = when {
            !isPublicFundCode(code) -> "请输入 6 位数字基金代码。"
            add && code in watchCodes -> "该基金已在自选中。"
            add && watchCodes.size >= MAX_WATCHLIST -> "自选已满（最多 50 只）。"
            !add && code !in watchCodes -> return
            else -> null
        }
        if (error != null) {
            mutable.value = current.copy(watchlistMessage = error)
            return
        }
        val next = if (add) watchCodes + code else watchCodes - code
        invalidateQuotes()
        mutable.value = current.copy(savingWatchlist = true, refresh = RefreshState.IDLE,
            updatedCodes = emptySet(), failure = null, watchlistMessage = null)
        viewModelScope.launch {
            val verified = withContext(Dispatchers.IO) {
                val saved = writeWatchlist(next)
                if (saved && !add) personalPrefs.edit {
                    remove("row_$code")
                    remove("received_$code")
                }
                if (saved) next else readWatchlist()
            }
            if (verified != null) watchCodes = verified
            mutable.value = mutable.value.copy(
                savingWatchlist = false,
                watchlistWritable = verified != null,
                personalFunds = watchCodes.map(::fundFor),
                records = mutable.value.records.filterKeys { it in watchCodes },
                watchlistMessage = if (verified == next) (if (add) "已加入自选。" else "已移除自选。")
                    else "未能确认保存；请重试。没有发送任何行情请求。"
            )
        }
    }

    fun setPersonalOptIn(enabled: Boolean) {
        if (!mutable.value.personal || mutable.value.savingWatchlist || mutable.value.catalogLoading) return
        invalidateQuotes()
        personalPrefs.edit { putBoolean("opt_in", enabled) }
        mutable.value = mutable.value.copy(personalOptIn = enabled, refresh = RefreshState.IDLE,
            updatedCodes = emptySet(), failure = null)
    }

    private fun invalidateQuotes() {
        quoteGeneration++
        refreshJob?.cancel()
        refreshJob = null
    }

    private fun readCache(store: android.content.SharedPreferences, codes: List<String>) =
        codes.mapNotNull { code ->
            val row = store.getString("row_$code", null) ?: return@mapNotNull null
            val stamp = store.getLong("received_$code", 0).takeIf {
                it > 0 && it <= Instant.now().plusSeconds(120).toEpochMilli()
            } ?: return@mapNotNull null
            parseCachedRow(row, code, Instant.ofEpochMilli(stamp))?.let { code to it }
        }.toMap()


    fun refresh() {
        val current = mutable.value
        if (!current.live || current.savingWatchlist || refreshJob?.isActive == true) return
        if (current.personal && (!current.watchlistWritable || !canUsePersonalQuotes(true, current.personalOptIn, watchCodes))) return
        refreshJob = viewModelScope.launch { performRefresh() }
    }

    private suspend fun performRefresh() {
        val current = mutable.value
        val queryGeneration = quoteGeneration
        val codes = if (current.personal) watchCodes else publicFunds.map { it.code }
        if ((!current.personal && !hasPreviewContent) ||
            (current.personal && !canUsePersonalQuotes(true, current.personalOptIn, codes))) return
        val cache = if (current.personal) personalPrefs else prefs
        if (!hasNetwork()) {
            mutable.value = mutable.value.copy(refresh = RefreshState.OFFLINE, updatedCodes = emptySet(), failure = null)
            return
        }
        mutable.value = mutable.value.copy(refresh = RefreshState.LOADING, updatedCodes = emptySet(), failure = null)
        try {
            val quotes = withContext(Dispatchers.IO) { PublicEstimates.fetch(codes) }
            if (queryGeneration != quoteGeneration) return
            val previous = mutable.value.records
            val (merged, confirmed) = reconcile(previous, quotes)
            val changedRecords = confirmed.filter { previous[it] != merged[it] }
            val anyNewQuote = changedRecords.any { code ->
                val old = previous[code]
                old == null || !sameQuoteObservation(old.quote, merged.getValue(code).quote)
            }
            if (changedRecords.isNotEmpty()) cache.edit {
                changedRecords.forEach { code ->
                    val row = merged.getValue(code)
                    putString("row_$code", row.raw)
                    putLong("received_$code", row.received.toEpochMilli())
                }
            }
            val online = hasNetwork()
            mutable.value = mutable.value.copy(
                records = merged,
                updatedCodes = if (online) confirmed else emptySet(),
                refresh = when {
                    !online -> RefreshState.OFFLINE
                    confirmed.size != codes.size -> RefreshState.PARTIAL
                    !anyNewQuote -> RefreshState.UNCHANGED
                    else -> RefreshState.READY
                },
                failure = null
            )
        } catch (error: IOException) {
            if (queryGeneration != quoteGeneration) return
            val online = hasNetwork()
            mutable.value = mutable.value.copy(
                refresh = if (online) RefreshState.ERROR else RefreshState.OFFLINE,
                updatedCodes = emptySet(),
                failure = if (online) classifyNetworkFailure(error) else null
            )
        }
    }

    private fun hasNetwork() = connectivity.activeNetwork != null

    private fun checkNetwork() {
        val current = mutable.value
        if (!current.live || current.refresh == RefreshState.LOADING ||
            (current.personal && !canUsePersonalQuotes(true, current.personalOptIn, watchCodes))) return
        if (!hasNetwork()) {
            mutable.value = current.copy(refresh = RefreshState.OFFLINE, updatedCodes = emptySet(), failure = null)
        } else if (current.refresh == RefreshState.OFFLINE) {
            mutable.value = current.copy(refresh = RefreshState.IDLE, failure = null)
        }
    }

    override fun onCleared() {
        connectivity.unregisterNetworkCallback(networkCallback)
        super.onCleared()
    }
}
