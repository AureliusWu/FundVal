package io.github.aureliuswu.fundval.nativepreview

import androidx.compose.runtime.Composable

internal const val hasPreviewContent = false
internal const val watchlistReturnLabel = "返回首页"
internal val publicFunds: List<Fund> = emptyList()
internal val demoFunds: List<Fund> = emptyList()
internal val demoQuotes: Map<String, Quote> = emptyMap()

@Suppress("UNUSED_PARAMETER")
internal fun previewModeLabel(live: Boolean) = "公开行情"
@Suppress("UNUSED_PARAMETER")
internal fun syntheticSourceLabel(source: String): String? = null

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun PreviewChannelHeader(state: PreviewState, selectMode: (Boolean) -> Unit, refresh: () -> Unit) = Unit
