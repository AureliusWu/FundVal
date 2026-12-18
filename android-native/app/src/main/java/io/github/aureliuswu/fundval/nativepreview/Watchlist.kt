package io.github.aureliuswu.fundval.nativepreview

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.Reader
import java.util.Locale

internal const val MAX_WATCHLIST = 50
private val sixDigits = Regex("[0-9]{6}")
internal fun isPublicFundCode(code: String) = sixDigits.matches(code)
internal fun requestableCodes(codes: List<String>) =
    codes.size in 1..MAX_WATCHLIST && codes.distinct().size == codes.size && codes.all(::isPublicFundCode)

internal fun encodeWatchlist(codes: List<String>): String {
    require(codes.isEmpty() || requestableCodes(codes))
    return codes.joinToString(",")
}

internal fun decodeWatchlist(encoded: String?): List<String>? {
    if (encoded.isNullOrEmpty()) return emptyList()
    if (encoded.length > MAX_WATCHLIST * 7 - 1) return null
    return encoded.split(',').takeIf(::requestableCodes)
}

internal fun canUsePersonalQuotes(personalMode: Boolean, optedIn: Boolean, codes: List<String>) =
    personalMode && optedIn && requestableCodes(codes)

internal data class CatalogRow(val fund: Fund, val pinyin: String)

internal class FundCatalog(private val rows: List<CatalogRow>) {
    private val byCode = rows.associateBy { it.fund.code }
    fun fund(code: String): Fund = byCode[code]?.fund ?: Fund(code, "基金 $code")

    fun search(input: String): List<Fund> {
        val query = input.trim().takeIf { it.isNotEmpty() && it.length <= 48 } ?: return emptyList()
        val upper = query.uppercase(Locale.ROOT)
        return sequence {
            byCode[query]?.let { yield(it.fund) }
            for (entry in rows) {
                if (entry.fund.code != query && (entry.fund.code.startsWith(query) ||
                        entry.fund.name.contains(query, ignoreCase = true) || entry.pinyin.contains(upper))) {
                    yield(entry.fund)
                }
            }
        }.take(8).toList()
    }
}

internal fun readFundCatalog(source: Reader): FundCatalog =
    JsonReader(source).apply { strictness = Strictness.STRICT }.use { json ->
        val rows = mutableListOf<CatalogRow>()
        val codes = mutableSetOf<String>()
        fun readText(): String {
            require(json.peek() == JsonToken.STRING)
            return json.nextString().trim()
        }
        json.beginArray()
        while (json.hasNext()) {
            require(rows.size < 50_000)
            var code: String? = null
            var name: String? = null
            var pinyin: String? = null
            json.beginObject()
            while (json.hasNext()) when (json.nextName()) {
                "code" -> { require(code == null); code = readText() }
                "name" -> { require(name == null); name = readText() }
                "pinyin" -> { require(pinyin == null); pinyin = readText() }
                else -> json.skipValue()
            }
            json.endObject()
            val id = requireNotNull(code).also { require(isPublicFundCode(it) && codes.add(it)) }
            val fundName = requireNotNull(name).also { require(it.length in 1..160 && it.none(Char::isISOControl)) }
            val romanized = requireNotNull(pinyin).uppercase(Locale.ROOT).also { require(it.length <= 200) }
            rows += CatalogRow(Fund(id, fundName), romanized)
        }
        json.endArray()
        require(json.peek() == JsonToken.END_DOCUMENT && rows.isNotEmpty())
        FundCatalog(rows)
    }
