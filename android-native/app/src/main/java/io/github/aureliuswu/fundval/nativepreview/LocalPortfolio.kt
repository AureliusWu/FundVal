package io.github.aureliuswu.fundval.nativepreview

import com.google.gson.stream.JsonWriter
import java.io.IOException
import java.io.StringWriter
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoUnit

internal const val MAX_ACTIVE_HOLDINGS = 50
internal const val MAX_LOCAL_ROWS = 2000
private const val MAX_REVISION = 9_007_199_254_740_991L
private val amountText = Regex("[0-9]{1,12}([.][0-9]{1,12})?")
private val localId = Regex("native-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val devicePrefix = Regex("""^\{"schema":3,"deviceId":"(native-[0-9a-f-]{36})","updatedAt":""")
private val fullInstant = DateTimeFormatterBuilder().appendInstant(3).toFormatter()

private fun schema3Timestamp(value: Instant): String {
    val formatted = fullInstant.format(value)
    if (formatted.first() != '+' && formatted.first() != '-') return formatted
    val separator = formatted.indexOf('-', startIndex = 1)
    // ECMAScript's canonical ISO string uses six digits after an expanded-year sign.
    return formatted.substring(0, 1) + formatted.substring(1, separator).padStart(6, '0') + formatted.substring(separator)
}


internal class LocalPortfolio(val deviceId: String, val updatedAt: Instant, rows: List<LegacySafHolding>) {
    val rows: List<LegacySafHolding> = java.util.Collections.unmodifiableList(ArrayList(rows))
    val active get() = rows.filter { it.deletedAt == null }
    override fun toString() = "LocalPortfolio([redacted])"
}

internal enum class HoldingError(val messageZh: String) {
    CODE("基金代码必须是 6 位数字。"),
    NAME("名称最多 120 字，不可包含控制字符。"),
    SHARES("份额必须大于 0，整数和小数部分均最多 12 位。"),
    COST("成本净值可留空，或填非负数，整数和小数部分均最多 12 位。"),
    EXISTS("该基金已有持仓，请编辑现有条目。"),
    MISSING("持仓已变更，请返回列表重新操作。"),
    LIMIT("本候选最多支持 50 只有效持仓。"),
    REVISION("持仓版本或保留记录达到上限，未保存。"),
    STORE("未能确认保存。请关闭并重新打开持仓，核对后再试。"),
    DAMAGED("本机持仓无法校验。未覆盖文件，也未按空持仓处理。"),
}
internal sealed interface HoldingEdit {
    data class Updated(val portfolio: LocalPortfolio) : HoldingEdit
    data class Rejected(val error: HoldingError) : HoldingEdit
}
internal enum class HoldingCommand { ADD, EDIT, REMOVE }

internal fun changeHolding(
    document: LocalPortfolio, command: HoldingCommand, rawCode: String, rawName: String,
    rawShares: String, rawCost: String, now: Instant,
): HoldingEdit {
    fun rejected(error: HoldingError) = HoldingEdit.Rejected(error)
    val code = rawCode.trim()
    if (!isPublicFundCode(code)) return rejected(HoldingError.CODE)
    val old = document.rows.firstOrNull { it.fundCode == code }
    val exists = old != null && old.deletedAt == null
    if (command == HoldingCommand.ADD && exists) return rejected(HoldingError.EXISTS)
    if (command != HoldingCommand.ADD && !exists) return rejected(HoldingError.MISSING)
    if (command == HoldingCommand.ADD && document.active.size >= MAX_ACTIVE_HOLDINGS) return rejected(HoldingError.LIMIT)
    if (old == null && document.rows.size >= MAX_LOCAL_ROWS) return rejected(HoldingError.REVISION)
    val revision = old?.revision ?: 0L
    if (revision >= MAX_REVISION) return rejected(HoldingError.REVISION)
    val timestamp = maxOf(now.truncatedTo(ChronoUnit.MILLIS), document.updatedAt, Instant.EPOCH)
    val row = when (command) {
        HoldingCommand.REMOVE -> requireNotNull(old).let {
            LegacySafHolding(it.id, code, it.fundName, it.shares, it.costNav, it.createdAt, timestamp,
                timestamp, revision + 1L, document.deviceId, it.note)
        }
        else -> {
            val name = rawName.trim().ifEmpty { code }
            if (name.length > 120 || name.any(Char::isISOControl) || !isValidUnicode(name)) return rejected(HoldingError.NAME)
            val shares = rawShares.trim().takeIf(amountText::matches)?.toBigDecimalOrNull()
                ?.takeIf { it.signum() > 0 } ?: return rejected(HoldingError.SHARES)
            val inputCost = rawCost.trim()
            val cost = if (inputCost.isEmpty()) null else
                inputCost.takeIf(amountText::matches)?.toBigDecimalOrNull() ?: return rejected(HoldingError.COST)
            LegacySafHolding("fund:$code", code, name, shares, cost, old?.createdAt ?: timestamp,
                timestamp, null, revision + 1L, document.deviceId, old?.note)
        }
    }
    return HoldingEdit.Updated(LocalPortfolio(document.deviceId, timestamp,
        (document.rows.filterNot { it.fundCode == code } + row).sortedBy { it.id }))
}

private fun isValidUnicode(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        val c = text[index++]
        if (c.isLowSurrogate() || (c.isHighSurrogate() && (index == text.length || !text[index++].isLowSurrogate()))) return false
    }
    return true
}

internal fun encodeLocalPortfolio(document: LocalPortfolio): ByteArray {
    require(localId.matches(document.deviceId) && document.rows.size <= MAX_LOCAL_ROWS)
    val output = StringWriter()
    JsonWriter(output).use { json ->
        json.serializeNulls = true
        json.beginObject()
        json.name("schema").value(3)
        json.name("deviceId").value(document.deviceId)
        json.name("updatedAt").value(schema3Timestamp(document.updatedAt))
        json.name("holdings").beginArray()
        for (row in document.rows.sortedBy { it.id }) {
            json.beginObject()
            json.name("id").value(row.id)
            json.name("fundCode").value(row.fundCode)
            json.name("fundName").value(row.fundName)
            json.name("shares").value(row.shares)
            json.name("costNav").value(row.costNav)
            json.name("createdAt").value(schema3Timestamp(row.createdAt))
            json.name("updatedAt").value(schema3Timestamp(row.updatedAt))
            json.name("deletedAt").value(row.deletedAt?.let(::schema3Timestamp))
            json.name("revision").value(row.revision)
            json.name("deviceId").value(row.originDeviceId)
            json.name("note").value(row.note)
            json.endObject()
        }
        json.endArray()
        json.endObject()
    }
    return output.toString().toByteArray(Charsets.UTF_8)
}

internal fun decodeLocalPortfolio(bytes: ByteArray): LocalPortfolio? {
    if (bytes.size > LegacySafBackupReader.MAX_BACKUP_BYTES) return null
    // A portable backup cannot select the device identity; only the canonical
    // private repository header can supply the persisted local identity.
    val deviceId = devicePrefix.find(String(bytes, 0, minOf(bytes.size, 110), Charsets.UTF_8))
        ?.groupValues?.get(1)?.takeIf(localId::matches) ?: return null
    val validated = LegacySafBackupReader.read(bytes.inputStream()) as? LegacySafReadResult.Ready ?: return null
    if (validated.preview.holdings.size > MAX_LOCAL_ROWS || validated.preview.excludedAccuracyHistory) return null
    return LocalPortfolio(deviceId, validated.preview.updatedAt, validated.preview.holdings)
}

internal interface PortfolioSlot {
    // null is absence only. Unreadable or oversized existing files throw.
    @Throws(IOException::class)
    fun read(): ByteArray?
    @Throws(IOException::class)
    fun write(bytes: ByteArray)
}

internal class PortfolioSession internal constructor(val portfolio: LocalPortfolio, internal val baseline: ByteArray?) {
    override fun toString() = "PortfolioSession([redacted])"
}

internal class LocalPortfolioRepository(
    private val main: PortfolioSlot, private val previous: PortfolioSlot,
    private val preImport: PortfolioSlot? = null, private val freshId: () -> String,
) {
    fun open(): PortfolioSession? = synchronized(processLock) {
        try {
            val bytes = main.read()
            val doc = if (bytes == null) LocalPortfolio(freshId(), Instant.EPOCH, emptyList()) else decodeLocalPortfolio(bytes)
            doc?.let { PortfolioSession(it, bytes) }
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
    }

    fun save(base: PortfolioSession, replacement: LocalPortfolio): PortfolioSession? = synchronized(processLock) {
        try {
            saveChecked(base, replacement)
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
        catch (_: IllegalArgumentException) { null }
    }

    fun applyImport(prepared: PreparedPortfolioImport): PortfolioImportWrite = synchronized(processLock) {
        try {
            if (!sameBytes(main.read(), prepared.baseline.baseline)) return@synchronized PortfolioImportWrite.STALE
            if (saveChecked(prepared.baseline, prepared.candidate, pinBeforeImport = true) == null) {
                PortfolioImportWrite.UNVERIFIED
            } else {
                PortfolioImportWrite.SAVED
            }
        } catch (_: IOException) { PortfolioImportWrite.UNVERIFIED }
        catch (_: SecurityException) { PortfolioImportWrite.UNVERIFIED }
        catch (_: IllegalArgumentException) { PortfolioImportWrite.UNVERIFIED }
    }

    fun exportBytes(kind: PortfolioExportKind): ByteArray? = synchronized(processLock) {
        try {
            val source = when (kind) {
                PortfolioExportKind.CURRENT -> main
                PortfolioExportKind.PRE_IMPORT -> preImport
            }
            source?.read()?.takeIf { decodeLocalPortfolio(it) != null }?.copyOf()
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
    }

    // Activity recreation or a second Activity instance can otherwise run a
    // check/write pair against the same files concurrently. App has one process.
    private companion object { val processLock = Any() }

    private fun saveChecked(
        base: PortfolioSession, replacement: LocalPortfolio, pinBeforeImport: Boolean = false,
    ): PortfolioSession? {
        val current = main.read()
        if (!sameBytes(current, base.baseline)) return null
        if (replacement.deviceId != base.portfolio.deviceId || replacement.updatedAt < base.portfolio.updatedAt) return null
        val next = encodeLocalPortfolio(replacement)
        val verified = decodeLocalPortfolio(next) ?: return null
        if (current != null) {
            if (decodeLocalPortfolio(current) == null) return null
            previous.write(current)
            if (!sameBytes(previous.read(), current)) return null
        }
        if (pinBeforeImport) {
            val checkpoint = preImport ?: return null
            val before = current ?: encodeLocalPortfolio(base.portfolio)
            if (decodeLocalPortfolio(before) == null) return null
            checkpoint.write(before)
            if (!sameBytes(checkpoint.read(), before)) return null
        }
        main.write(next)
        if (!sameBytes(main.read(), next)) return null
        return PortfolioSession(verified, next)
    }

    private fun sameBytes(a: ByteArray?, b: ByteArray?): Boolean =
        if (a == null || b == null) a == null && b == null else a.contentEquals(b)
}

internal data class HoldingValuation(
    val asOf: LocalDate, val nav: BigDecimal, val intervalStart: LocalDate?, val intervalBase: BigDecimal?,
    val value: BigDecimal, val costProfit: BigDecimal?, val stale: Boolean,
)

internal fun holdingValuation(row: LegacySafHolding, record: QuoteRecord?): HoldingValuation? {
    val observation = record?.takeIf { it.fundCode == row.fundCode }?.quote ?: return null
    if (observation.type != QuoteType.OFFICIAL || observation.source != "eastmoney_official_nav") return null
    val nav = observation.nav?.takeIf { it.signum() > 0 } ?: return null
    val intervalBase = observation.baseNav?.takeIf { it.signum() > 0 }
    val intervalDate = observation.baseDate?.takeIf { it < observation.asOf && intervalBase != null }
    return HoldingValuation(observation.asOf, nav, intervalDate, intervalBase.takeIf { intervalDate != null }, row.shares.multiply(nav),
        row.costNav?.let { row.shares.multiply(nav.subtract(it)) },
        observation.sourceStatus !in setOf("ok", "success", "fresh", "latest_official", "official", "realtime"))
}

internal data class PortfolioValuation(val covered: Int, val total: Int, val commonDate: LocalDate?)

internal fun portfolioValuation(rows: List<LegacySafHolding>, records: Map<String, QuoteRecord>): PortfolioValuation {
    val active = rows.filter { it.deletedAt == null }
    val available = active.mapNotNull { holdingValuation(it, records[it.fundCode]) }.filterNot { it.stale }
    val date = available.firstOrNull()?.asOf
    val complete = active.isNotEmpty() && available.size == active.size && available.all { it.asOf == date }
    // The Worker has no verified NAV denomination; never sum potentially mixed currencies.
    return PortfolioValuation(available.size, active.size, date.takeIf { complete })
}

internal fun formatPortfolioMoney(value: BigDecimal): String {
    val rounded = value.setScale(2, RoundingMode.HALF_UP)
    return if (value.signum() != 0 && rounded.signum() == 0) {
        if (value.signum() < 0) "−<0.01" else "<0.01"
    } else rounded.toPlainString()
}
