package io.github.aureliuswu.fundval.nativepreview

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Instant

internal class PreviewViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("native_preview_public_quotes", Context.MODE_PRIVATE)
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
        if (prefs.getBoolean("public_mode", false)) {
            enterPublicMode()
        }
    }

    fun selectMode(public: Boolean) {
        if (public == mutable.value.live) return
        prefs.edit { putBoolean("public_mode", public) }
        if (public) {
            enterPublicMode()
        } else {
            refreshJob?.cancel()
            mutable.value = PreviewState()
        }
    }

    private fun enterPublicMode() {
        mutable.value = PreviewState(live = true)
        refreshJob = viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) {
                publicFunds.mapNotNull { fund ->
                    val row = prefs.getString("row_${fund.code}", null) ?: return@mapNotNull null
                    val stamp = prefs.getLong("received_${fund.code}", 0).takeIf {
                        it > 0 && it <= Instant.now().plusSeconds(120).toEpochMilli()
                    } ?: return@mapNotNull null
                    parseCachedRow(row, fund.code, Instant.ofEpochMilli(stamp))?.let { fund.code to it }
                }.toMap()
            }
            mutable.value = mutable.value.copy(records = cached)
            performRefresh()
        }
    }

    fun refresh() {
        if (!mutable.value.live || refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch { performRefresh() }
    }

    private suspend fun performRefresh() {
        if (!hasNetwork()) {
            mutable.value = mutable.value.copy(refresh = RefreshState.OFFLINE, updatedCodes = emptySet(), failure = null)
            return
        }
        mutable.value = mutable.value.copy(refresh = RefreshState.LOADING, updatedCodes = emptySet(), failure = null)
        try {
            val quotes = withContext(Dispatchers.IO) { PublicEstimates.fetch() }
            val previous = mutable.value.records
            val (merged, confirmed) = reconcile(previous, quotes)
            val changedRecords = confirmed.filter { previous[it] != merged[it] }
            val anyNewQuote = changedRecords.any { code ->
                val old = previous[code]
                old == null || !sameQuoteObservation(old.quote, merged.getValue(code).quote)
            }
            if (changedRecords.isNotEmpty()) prefs.edit {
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
                    confirmed.size != publicFunds.size -> RefreshState.PARTIAL
                    !anyNewQuote -> RefreshState.UNCHANGED
                    else -> RefreshState.READY
                },
                failure = null
            )
        } catch (error: IOException) {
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
        if (!current.live || current.refresh == RefreshState.LOADING) return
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
