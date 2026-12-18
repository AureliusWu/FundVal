package io.github.aureliuswu.fundval.nativepreview

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigDecimal
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.HttpsURLConnection

private val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val datetimePattern = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}(:[0-9]{2}(\\.[0-9]{1,9})?)?(Z|[+-][0-9]{2}:[0-9]{2})?$")
private val codePattern = Regex("[0-9]{6}")
private val cnTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val numeric = Regex("[+-]?[0-9]{1,12}(\\.[0-9]{1,12})?")

internal fun parseWorker(body: String, expectedCodes: Set<String>, received: Instant): Map<String, QuoteRecord> {
    val root = strictObject(body)
    val version = root.opt("schema_version")
    if (version != null && version != 1 && version != 2) throw JSONException("Unsupported envelope")
    if (root.optString("status") !in setOf("ok", "degraded", "partial", "unavailable")) {
        throw JSONException("Unexpected response status")
    }
    val items = root.getJSONArray("items")
    if (root.optString("status") == "unavailable") return emptyMap()
    if (items.length() > expectedCodes.size) throw JSONException("Unexpected row count")
    val codesSeen = mutableSetOf<String>()
    return buildMap {
        for (index in 0 until items.length()) {
            val row = items.getJSONObject(index)
            val code = row.optString("code")
            if (code !in expectedCodes || !codesSeen.add(code)) throw JSONException("Unexpected fund code")
            val normalized = normalizeQuote(row, received) ?: continue
            put(code, normalized)
        }
    }
}

internal fun parseCachedRow(raw: String, expectedCode: String, received: Instant): QuoteRecord? =
    try {
        val row = strictObject(raw)
        if (row.optString("code") != expectedCode) null else normalizeQuote(row, received)
    } catch (_: JSONException) { null }

private fun normalizeQuote(row: JSONObject, received: Instant): QuoteRecord? {
    val code = row.safeText("code")?.takeIf(codePattern::matches) ?: return null
    val type = when (row.safeText("kind")) {
        "official_nav" -> QuoteType.OFFICIAL
        "intraday_estimate" -> QuoteType.INTRADAY
        else -> return null
    }
    val status = row.safeText("status")?.takeIf { it in setOf("ok", "success", "fresh", "delayed",
        "modeled", "degraded", "stale", "latest_official", "official", "realtime") } ?: return null
    val today = received.atZone(chinaZone).toLocalDate()
    val asOf = (row.date("value_date") ?: if (type == QuoteType.OFFICIAL) row.date("nav_date") else null)
        ?: return null
    if (asOf > today) return null
    if (type == QuoteType.OFFICIAL && row.date("nav_date")?.let { it != asOf } == true) return null
    val observedRaw = row.safeText("source_time")
    val observed = if (observedRaw == null) null else observedTime(observedRaw, received) ?: return null
    if (type != QuoteType.OFFICIAL && observed == null) return null
    if (type == QuoteType.INTRADAY && observed?.take(10) != asOf.toString()) return null
    val baseDate = row.date("base_nav_date")?.takeIf { it < asOf && it <= today }
    val baseNav = row.nav("base_nav")?.takeIf { baseDate != null }
    val isOfficial = type == QuoteType.OFFICIAL
    val nav = if (isOfficial) row.nav("value_nav") else row.nav("estimate_nav") ?: row.nav("value_nav")
    val change = if (baseDate == null) null else if (isOfficial) row.change("value_change") else row.change("estimate_change")
    if (nav == null && change == null) return null
    val source = row.safeText("source") ?: return null
    val quote = Quote(type, nav, change, asOf, baseDate, baseNav, observed, source, status)
    val cache = JSONObject()
        .put("code", code)
        .put("kind", row.optString("kind"))
        .put("status", status)
        .put("source", source)
        .put("value_date", asOf.toString())
        .put(if (isOfficial) "value_nav" else "estimate_nav", nav?.toPlainString())
        .put(if (isOfficial) "value_change" else "estimate_change", change?.toPlainString())
        .put("base_nav", baseNav?.toPlainString())
        .put("base_nav_date", baseDate?.toString())
        .put("source_time", observedRaw)
    return QuoteRecord(code, quote, received, cache.toString())
}

internal fun reconcile(
    previous: Map<String, QuoteRecord>,
    fresh: Map<String, QuoteRecord>,
): Pair<Map<String, QuoteRecord>, Set<String>> {
    val accepted = fresh.filter { (code, next) ->
        val old = previous[code]?.quote
        old == null || next.quote.asOf > old.asOf ||
            (next.quote.asOf == old.asOf && notRegressingWithinDate(old, next.quote))
    }
    val revised = accepted.mapValues { (code, candidate) ->
        // A successful request may re-confirm an identical public quote;
        // it does not give that quote a newer first-acquired timestamp.
        previous[code]?.takeIf { it.quote == candidate.quote } ?: candidate
    }
    return (previous + revised) to accepted.keys
}

private fun notRegressingWithinDate(old: Quote, next: Quote): Boolean {
    if (old.type != next.type) return next.type == QuoteType.OFFICIAL
    if (old.observed != null && (next.observed == null || next.observed < old.observed)) return false
    if (old.observed == next.observed) {
        // Do not replace a richer same-period row with a partial retry.
        if ((old.nav != null && next.nav == null) || (old.change != null && next.change == null)) return false
    }
    return true
}

private fun strictObject(body: String): JSONObject {
    val tokener = JSONTokener(body)
    val result = tokener.nextValue() as? JSONObject ?: throw JSONException("Expected an object")
    if (tokener.nextClean() != 0.toChar()) throw JSONException("Trailing content")
    return result
}

private fun JSONObject.safeText(key: String): String? = (opt(key) as? String)
    ?.trim()?.takeIf { text -> text.isNotEmpty() && text.length <= 128 &&
        text.none { it.isISOControl() || it in "<>" || Character.getType(it) == Character.FORMAT.toInt() } }

private fun parseDate(value: String): LocalDate? =
    if (!datePattern.matches(value)) null else runCatching { LocalDate.parse(value) }.getOrNull()

private fun JSONObject.date(key: String): LocalDate? = safeText(key)?.let(::parseDate)

private fun observedTime(value: String, received: Instant): String? {
    val today = received.atZone(chinaZone).toLocalDate()
    parseDate(value)?.let { return if (it <= today) it.toString() else null }
    if (!datetimePattern.matches(value)) return null
    val iso = value.replace(' ', 'T')
    val time = runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(iso).atZone(chinaZone).toInstant() }.getOrNull()
        ?: return null
    if (time.isAfter(received.plusSeconds(120))) return null
    return cnTime.format(time.atZone(chinaZone))
}

private fun JSONObject.number(key: String): BigDecimal? {
    val raw = opt(key)
    if (raw !is String && raw !is Number) return null
    val text = raw.toString()
    return if (numeric.matches(text)) text.toBigDecimalOrNull() else null
}
private fun JSONObject.nav(key: String) = number(key)?.takeIf { it.signum() > 0 && it <= BigDecimal("1000000") }
private fun JSONObject.change(key: String) = number(key)?.takeIf { it >= BigDecimal("-100") && it <= BigDecimal("10000") }

internal object PublicEstimates {
    private const val ENDPOINT = "https://sinan-estimate-push.ligugu69.workers.dev/estimates"
    private const val MAX_BYTES = 128 * 1024

    fun fetch(): Map<String, QuoteRecord> {
        val codes = publicFunds.map { it.code }
        val connection = URL(ENDPOINT + "?codes=" + codes.joinToString(",")).openConnection() as HttpsURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        return try {
            if (connection.responseCode != 200) throw IOException("Estimate HTTP failure")
            val mime = connection.contentType?.substringBefore(';')?.trim()
            if (mime?.equals("application/json", ignoreCase = true) != true) throw IOException("Unexpected content")
            val deadline = System.nanoTime() + 15_000_000_000L
            val body = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val bytes = ByteArray(4096)
                while (true) {
                    val count = input.read(bytes)
                    if (count == -1) break
                    if (count + output.size() > MAX_BYTES || System.nanoTime() > deadline) {
                        throw IOException("Estimate response exceeds limits")
                    }
                    output.write(bytes, 0, count)
                }
                output.toString("UTF-8")
            }
            parseWorker(body, codes.toSet(), Instant.now())
        } finally { connection.disconnect() }
    }
}
