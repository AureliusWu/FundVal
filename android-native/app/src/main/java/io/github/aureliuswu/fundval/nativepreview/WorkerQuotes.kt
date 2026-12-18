package io.github.aureliuswu.fundval.nativepreview

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader
import java.math.BigDecimal
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

private val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val datetimePattern = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}(:[0-9]{2}(\\.[0-9]{1,9})?)?(Z|[+-][0-9]{2}:[0-9]{2})?$")
private val codePattern = Regex("[0-9]{6}")
private val cnTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val numeric = Regex("[+-]?[0-9]{1,12}(\\.[0-9]{1,12})?")

internal fun parseWorker(body: String, expectedCodes: Set<String>, received: Instant): Map<String, QuoteRecord> {
    val root = strictObject(body)
    val version = root.get("schema_version")
    if (version != null && !(version.isJsonPrimitive && version.asJsonPrimitive.isNumber &&
        version.asString in setOf("1", "2"))) throw JsonParseException("Unsupported envelope")
    val status = root.safeText("status")
    if (status !in setOf("ok", "degraded", "partial", "unavailable")) {
        throw JsonParseException("Unexpected response status")
    }
    val rows = root.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
        ?: throw JsonParseException("Missing rows")
    if (rows.size() > expectedCodes.size) throw JsonParseException("Unexpected row count")
    if (status == "unavailable") return emptyMap()
    val codesSeen = mutableSetOf<String>()
    return buildMap {
        for (element in rows) {
            if (!element.isJsonObject) throw JsonParseException("Invalid row")
            val row = element.asJsonObject
            val code = row.safeText("code") ?: throw JsonParseException("Missing fund code")
            if (code !in expectedCodes || !codesSeen.add(code)) throw JsonParseException("Unexpected fund code")
            val normalized = normalizeQuote(row, received) ?: continue
            put(code, normalized)
        }
    }
}

internal fun parseCachedRow(raw: String, expectedCode: String, received: Instant): QuoteRecord? =
    try {
        val row = strictObject(raw)
        if (row.safeText("code") != expectedCode) null else normalizeQuote(row, received)
    } catch (_: JsonParseException) { null }

private fun normalizeQuote(row: JsonObject, received: Instant): QuoteRecord? {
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
    // Keep the existing cache schema and serialize exact decimal text, including source scale.
    val cache = JsonObject().apply {
        addProperty("code", code)
        addProperty("kind", row.safeText("kind"))
        addProperty("status", status)
        addProperty("source", source)
        addProperty("value_date", asOf.toString())
        nav?.let { addProperty(if (isOfficial) "value_nav" else "estimate_nav", it.toPlainString()) }
        change?.let { addProperty(if (isOfficial) "value_change" else "estimate_change", it.toPlainString()) }
        baseNav?.let { addProperty("base_nav", it.toPlainString()) }
        baseDate?.let { addProperty("base_nav_date", it.toString()) }
        observedRaw?.let { addProperty("source_time", it) }
    }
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
        val old = previous[code]
        if (old == null || !sameQuoteObservation(old.quote, candidate.quote)) candidate
        else if (old.quote.sourceStatus == candidate.quote.sourceStatus) old
        else {
            // Health metadata can change without a new market observation.
            val status = candidate.quote.sourceStatus
            val cache = strictObject(old.raw).apply { addProperty("status", status) }
            old.copy(quote = old.quote.copy(sourceStatus = status), raw = cache.toString())
        }
    }
    return (previous + revised) to accepted.keys
}

internal fun sameQuoteObservation(old: Quote, next: Quote): Boolean {
    fun sameValue(a: BigDecimal?, b: BigDecimal?) = if (a == null || b == null) a == b else a.compareTo(b) == 0
    return old.copy(nav = null, change = null, baseNav = null, sourceStatus = null) ==
        next.copy(nav = null, change = null, baseNav = null, sourceStatus = null) &&
        sameValue(old.nav, next.nav) && sameValue(old.change, next.change) && sameValue(old.baseNav, next.baseNav)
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

private fun strictObject(body: String): JsonObject {
    val reader = JsonReader(StringReader(body)).apply { strictness = Strictness.STRICT }
    return try {
        val result = JsonParser.parseReader(reader)
        if (!result.isJsonObject || reader.peek() != JsonToken.END_DOCUMENT) {
            throw JsonParseException("Expected a single JSON object")
        }
        result.asJsonObject
    } catch (_: IOException) {
        throw JsonParseException("Invalid JSON document")
    }
}

private fun JsonObject.safeText(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        ?.trim()?.takeIf { text -> text.isNotEmpty() && text.length <= 128 &&
            text.none { it.isISOControl() || it in "<>" || Character.getType(it) == Character.FORMAT.toInt() } }

private fun parseDate(value: String): LocalDate? =
    if (!datePattern.matches(value)) null else runCatching { LocalDate.parse(value) }.getOrNull()

private fun JsonObject.date(key: String): LocalDate? = safeText(key)?.let(::parseDate)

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

private fun JsonObject.number(key: String): BigDecimal? {
    // Gson retains the JSON number's lexical precision on both Android and the JVM.
    val text = get(key)?.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString ?: return null
    return if (numeric.matches(text)) text.toBigDecimalOrNull() else null
}
private fun JsonObject.nav(key: String) = number(key)?.takeIf { it.signum() > 0 && it <= BigDecimal("1000000") }
private fun JsonObject.change(key: String) = number(key)?.takeIf { it >= BigDecimal("-100") && it <= BigDecimal("10000") }

internal enum class FailureKind(val code: String, val explanation: String) {
    DNS("DNS", "无法解析行情服务地址。可切换 Wi‑Fi／移动数据后重试。"),
    TLS("TLS", "安全连接未建立。请检查系统日期和时间，或换网络后重试。"),
    TIMEOUT("TIMEOUT", "行情请求超时。可稍后重试。"),
    CONNECT("CONNECT", "无法连接行情服务。请检查网络或稍后重试。"),
    HTTP("HTTP", "行情服务返回了非成功状态。可稍后重试。"),
    CONTENT("CONTENT", "行情服务返回的内容不是可用的 JSON。可稍后重试。"),
    RESPONSE("RESPONSE", "行情响应内容或格式异常。可稍后重试。"),
    EMPTY("EMPTY", "服务已响应，但没有这次可用的行情。可稍后重试。"),
    NETWORK("NETWORK", "连接中断或读取失败。可换网络后重试。"),
}

internal data class QuoteFailure(val kind: FailureKind, val httpStatus: Int? = null) {
    val code get() = httpStatus?.let { "${kind.code} $it" } ?: kind.code
}

internal class QuoteFetchException(val failure: QuoteFailure) : IOException(failure.code)

internal fun classifyNetworkFailure(error: IOException): QuoteFailure =
    (error as? QuoteFetchException)?.failure ?: QuoteFailure(
        when (error) {
            is UnknownHostException -> FailureKind.DNS
            is SSLException -> FailureKind.TLS
            is SocketTimeoutException -> FailureKind.TIMEOUT
            is ConnectException, is NoRouteToHostException -> FailureKind.CONNECT
            else -> FailureKind.NETWORK
        }
    )

internal fun parsePublicResponse(
    status: Int,
    contentType: String?,
    body: () -> String,
    received: () -> Instant,
): Map<String, QuoteRecord> = parsePublicResponse(status, contentType, publicFunds.map { it.code }.toSet(), body, received)

internal fun parsePublicResponse(
    status: Int,
    contentType: String?,
    expectedCodes: Set<String>,
    body: () -> String,
    received: () -> Instant,
): Map<String, QuoteRecord> {
    if (status != 200) throw QuoteFetchException(QuoteFailure(FailureKind.HTTP, status.takeIf { it in 100..599 }))
    val mime = contentType?.substringBefore(';')?.trim()
    if (mime?.equals("application/json", ignoreCase = true) != true) {
        throw QuoteFetchException(QuoteFailure(FailureKind.CONTENT))
    }
    val payload = body()
    val quotes = try {
        parseWorker(payload, expectedCodes, received())
    } catch (_: JsonParseException) {
        throw QuoteFetchException(QuoteFailure(FailureKind.RESPONSE))
    }
    if (quotes.isEmpty()) throw QuoteFetchException(QuoteFailure(FailureKind.EMPTY))
    return quotes
}

internal object PublicEstimates {
    private const val ENDPOINT = "https://sinan-estimate-push.ligugu69.workers.dev/estimates"
    private const val MAX_BYTES = 128 * 1024

    fun fetch(codes: List<String> = publicFunds.map { it.code }): Map<String, QuoteRecord> {
        require(requestableCodes(codes))
        val connection = URL(ENDPOINT + "?codes=" + codes.joinToString(",")).openConnection() as HttpsURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        return try {
            // Fetch status before inspecting headers; never consume redirect/error bodies or persist diagnostics.
            val status = connection.responseCode
            val contentType = if (status == 200) connection.contentType else null
            parsePublicResponse(status, contentType, codes.toSet(), body = {
                val deadline = System.nanoTime() + 15_000_000_000L
                connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val bytes = ByteArray(4096)
                    while (true) {
                        val count = input.read(bytes)
                        if (System.nanoTime() > deadline) {
                            throw QuoteFetchException(QuoteFailure(FailureKind.TIMEOUT))
                        }
                        if (count == -1) break
                        if (count + output.size() > MAX_BYTES) {
                            throw QuoteFetchException(QuoteFailure(FailureKind.RESPONSE))
                        }
                        output.write(bytes, 0, count)
                    }
                    try {
                        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString()
                    } catch (_: CharacterCodingException) {
                        throw QuoteFetchException(QuoteFailure(FailureKind.RESPONSE))
                    }
                }
            }, received = Instant::now)
        } finally { connection.disconnect() }
    }
}
