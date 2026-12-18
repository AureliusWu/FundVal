package io.github.aureliuswu.fundval.nativepreview

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal val chinaZone: ZoneId = ZoneId.of("Asia/Shanghai")

internal enum class QuoteType(val label: String) {
    OFFICIAL("正式净值"), INTRADAY("盘中估算"), HOLDINGS_MODEL("重仓模型估算"), QDII("海外下一净值估算")
}

internal data class Fund(val code: String, val name: String)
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

internal data class Quote(
    val type: QuoteType,
    val nav: BigDecimal?,
    val change: BigDecimal?,
    val asOf: LocalDate,
    val baseDate: LocalDate?,
    val baseNav: BigDecimal?,
    val observed: String?,
    val source: String,
    val sourceStatus: String? = null,
)
internal data class QuoteRecord(val fundCode: String, val quote: Quote, val received: Instant, val raw: String)
internal enum class RefreshState { IDLE, LOADING, READY, UNCHANGED, PARTIAL, OFFLINE, ERROR }
internal data class QuoteUi(val quote: Quote?, val cached: Boolean, val received: Instant?)
internal data class PreviewState(
    val live: Boolean = false,
    val records: Map<String, QuoteRecord> = emptyMap(),
    val updatedCodes: Set<String> = emptySet(),
    val refresh: RefreshState = RefreshState.IDLE,
    val failure: QuoteFailure? = null,
    val personal: Boolean = false,
    val personalOptIn: Boolean = false,
    val personalFunds: List<Fund> = emptyList(),
    val watchlistWritable: Boolean = true,
    val savingWatchlist: Boolean = false,
    val watchlistMessage: String? = null,
    val catalogFailed: Boolean = false,
    val catalogLoading: Boolean = false,
    val catalogMatches: List<Fund> = emptyList(),
) {
    val funds get() = if (personal) personalFunds else if (live) publicFunds else demoFunds
    fun quoteFor(fund: Fund): QuoteUi {
        if (!live) return QuoteUi(demoQuotes[fund.code], false, null)
        val record = records[fund.code] ?: return QuoteUi(null, false, null)
        return QuoteUi(record.quote, fund.code !in updatedCodes, record.received)
    }
}

private val demoQuotes = mapOf(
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

internal fun formatChange(value: BigDecimal?): String {
    if (value == null) return "—"
    val rounded = value.setScale(2, RoundingMode.HALF_UP)
    return when {
        value.signum() != 0 && rounded.signum() == 0 -> if (value.signum() < 0) "−<0.01%" else "+<0.01%"
        value.signum() > 0 -> "+${rounded.toPlainString()}%"
        value.signum() < 0 -> "−${rounded.abs().toPlainString()}%"
        else -> "0.00%"
    }
}

internal fun formatNav(value: BigDecimal?): String = value?.toPlainString() ?: "—"

internal fun sourceLabel(source: String) = when (source) {
    "eastmoney_official_nav" -> "东方财富 · 司南公开接口"
    "eastmoney_fundgz", "eastmoney_fundgz_js", "eastmoney_jsonp" -> "东方财富 · 司南公开接口"
    "合成样本" -> "合成样本"
    else -> "司南公开接口"
}

internal fun quoteTags(shown: QuoteUi, quote: Quote, live: Boolean, today: LocalDate): List<String> =
    buildList {
        if (shown.cached) add("旧缓存")
        when (quote.sourceStatus) {
            "stale" -> add("源行情过期")
            "delayed" -> add("源行情有延迟")
        }
        if (live && quote.type != QuoteType.OFFICIAL && quote.asOf < today) add("历史估算")
        if (live && quote.type == QuoteType.INTRADAY && quote.observed?.length == 10) add("源仅提供日期")
    }
