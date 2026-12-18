package io.github.aureliuswu.fundval.nativepreview

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Collections

internal enum class LegacySafBackupError {
    EMPTY_FILE,
    TOO_LARGE,
    SOURCE_UNREADABLE,
    INVALID_UTF8,
    INVALID_JSON,
    INVALID_SHAPE,
    UNSUPPORTED_SCHEMA,
    DUPLICATE_MEMBER,
    INVALID_HOLDING,
    DUPLICATE_IDENTITY,
}

internal sealed interface LegacySafReadResult {
    data class Ready(val preview: LegacySafBackupPreview) : LegacySafReadResult
    data class Rejected(val error: LegacySafBackupError) : LegacySafReadResult
}

internal class LegacySafHolding internal constructor(
    val id: String,
    val fundCode: String,
    val fundName: String,
    val shares: BigDecimal,
    val costNav: BigDecimal?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant?,
    val revision: Long,
    val originDeviceId: String,
    val note: String?,
) {
    override fun toString() = "LegacySafHolding([redacted])"
}

internal class LegacySafBackupPreview internal constructor(
    val updatedAt: Instant,
    holdings: List<LegacySafHolding>,
    val excludedAccuracyHistory: Boolean,
) {
    val holdings: List<LegacySafHolding> = Collections.unmodifiableList(ArrayList(holdings))
    val activeCount: Int = this.holdings.count { it.deletedAt == null }
    val tombstoneCount: Int = this.holdings.size - activeCount
    val isEmpty: Boolean = this.holdings.isEmpty()
    override fun toString() = "LegacySafBackupPreview([redacted])"
}

/**
 * Reads only the genuine legacy SAF export from v16.0.1-android.7.
 * It is not the internal AtomicFile checkpoint reader or a persistence API.
 * Caller owns and closes the stream, and should call on an I/O dispatcher.
 * A result is valid only for an explicit preview; it cannot authorize a merge.
 */
internal object LegacySafBackupReader {
    const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    private const val MAX_REVISION = 9_007_199_254_740_991L
    private const val MAX_ECMASCRIPT_MILLIS = 8_640_000_000_000_000L
    private const val MAX_IGNORED_DEPTH = 32
    private val code = Regex("[0-9]{6}")
    private val positiveInteger = Regex("[1-9][0-9]*")
    private val utcTimestamp = Regex("(?:[0-9]{4}|[+-][0-9]{6})-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z")
    private val topMembers = setOf("schema", "updatedAt", "deviceId", "holdings")
    private val holdingMembers = setOf(
        "id", "fundCode", "fundName", "shares", "costNav", "createdAt", "updatedAt",
        "deletedAt", "revision", "deviceId", "note",
    )

    fun read(input: InputStream): LegacySafReadResult {
        val bytes = try {
            boundedRead(input)
        } catch (failure: InvalidBackup) {
            return LegacySafReadResult.Rejected(failure.reason)
        } catch (_: IOException) {
            return LegacySafReadResult.Rejected(LegacySafBackupError.SOURCE_UNREADABLE)
        } catch (_: SecurityException) {
            return LegacySafReadResult.Rejected(LegacySafBackupError.SOURCE_UNREADABLE)
        }
        if (bytes.isEmpty()) return LegacySafReadResult.Rejected(LegacySafBackupError.EMPTY_FILE)
        val source = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return LegacySafReadResult.Rejected(LegacySafBackupError.INVALID_UTF8)
        }

        return try {
            JsonReader(StringReader(source)).use { reader ->
                reader.strictness = Strictness.STRICT
                val preview = readBackup(reader)
                requireBackup(reader.peek() == JsonToken.END_DOCUMENT, LegacySafBackupError.INVALID_JSON)
                LegacySafReadResult.Ready(preview)
            }
        } catch (failure: InvalidBackup) {
            LegacySafReadResult.Rejected(failure.reason)
        } catch (_: IOException) {
            // Gson exception messages can contain names or document locations. Do not expose them.
            LegacySafReadResult.Rejected(LegacySafBackupError.INVALID_JSON)
        } catch (_: IllegalStateException) {
            LegacySafReadResult.Rejected(LegacySafBackupError.INVALID_JSON)
        } catch (_: NumberFormatException) {
            LegacySafReadResult.Rejected(LegacySafBackupError.INVALID_JSON)
        }
    }

    private fun boundedRead(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val block = ByteArray(8192)
        var remaining = MAX_BACKUP_BYTES
        while (true) {
            // Read at most one excess byte, even for an unbounded content provider.
            val count = input.read(block, 0, minOf(block.size, remaining + 1))
            if (count == -1) break
            if (count == 0) {
                val single = input.read()
                if (single == -1) break
                requireBackup(remaining > 0, LegacySafBackupError.TOO_LARGE)
                output.write(single)
                remaining--
            } else {
                requireBackup(count <= remaining, LegacySafBackupError.TOO_LARGE)
                output.write(block, 0, count)
                remaining -= count
            }
        }
        return output.toByteArray()
    }

    private fun readBackup(reader: JsonReader): LegacySafBackupPreview {
        requireToken(reader, JsonToken.BEGIN_OBJECT, LegacySafBackupError.INVALID_SHAPE)
        reader.beginObject()
        val seen = HashSet<String>()
        var updatedAt: Instant? = null
        var holdings: List<LegacySafHolding>? = null
        var excludedAccuracyHistory = false
        while (reader.hasNext()) {
            when (readUniqueName(reader, seen)) {
                "schema" -> {
                    requireToken(reader, JsonToken.NUMBER, LegacySafBackupError.INVALID_SHAPE)
                    requireBackup(reader.nextString() == "3", LegacySafBackupError.UNSUPPORTED_SCHEMA)
                }
                "updatedAt" -> updatedAt = timestamp(reader, LegacySafBackupError.INVALID_SHAPE)
                // Validate, then discard. The source document's device ID is not the new device ID.
                "deviceId" -> text(reader, 120, required = true, error = LegacySafBackupError.INVALID_SHAPE)
                "holdings" -> holdings = readHoldings(reader)
                "overseasAccuracy" -> {
                    requireToken(reader, JsonToken.BEGIN_ARRAY, LegacySafBackupError.INVALID_SHAPE)
                    reader.beginArray()
                    excludedAccuracyHistory = reader.hasNext()
                    while (reader.hasNext()) discardValue(reader, 1)
                    reader.endArray()
                }
                else -> reject(LegacySafBackupError.INVALID_SHAPE)
            }
        }
        reader.endObject()
        requireBackup(seen.containsAll(topMembers), LegacySafBackupError.INVALID_SHAPE)
        val documentTime = updatedAt ?: reject(LegacySafBackupError.INVALID_SHAPE)
        val records = holdings ?: reject(LegacySafBackupError.INVALID_SHAPE)
        requireBackup(
            documentTime >= Instant.EPOCH && records.all { it.updatedAt <= documentTime },
            LegacySafBackupError.INVALID_SHAPE,
        )
        return LegacySafBackupPreview(documentTime, records, excludedAccuracyHistory)
    }

    private fun readHoldings(reader: JsonReader): List<LegacySafHolding> {
        requireToken(reader, JsonToken.BEGIN_ARRAY, LegacySafBackupError.INVALID_SHAPE)
        reader.beginArray()
        val records = ArrayList<LegacySafHolding>()
        val codes = HashSet<String>()
        while (reader.hasNext()) {
            val holding = readHolding(reader)
            requireBackup(codes.add(holding.fundCode), LegacySafBackupError.DUPLICATE_IDENTITY)
            records += holding
        }
        reader.endArray()
        return records.sortedBy { it.id }
    }

    private fun readHolding(reader: JsonReader): LegacySafHolding {
        val invalid = LegacySafBackupError.INVALID_HOLDING
        requireToken(reader, JsonToken.BEGIN_OBJECT, invalid)
        reader.beginObject()
        val seen = HashSet<String>()
        var id: String? = null
        var fundCode: String? = null
        var fundName: String? = null
        var shares: BigDecimal? = null
        var costNav: BigDecimal? = null
        var createdAt: Instant? = null
        var updatedAt: Instant? = null
        var deletedAt: Instant? = null
        var revision: Long? = null
        var deviceId: String? = null
        var note: String? = null
        while (reader.hasNext()) {
            when (readUniqueName(reader, seen)) {
                "id" -> id = text(reader, 11, required = true, error = invalid)
                "fundCode" -> fundCode = text(reader, 6, required = true, error = invalid)
                "fundName" -> fundName = text(reader, 120, required = true, error = invalid)
                "shares" -> shares = decimal(reader)
                "costNav" -> costNav = if (takeNull(reader)) null else decimal(reader)
                "createdAt" -> createdAt = timestamp(reader, invalid)
                "updatedAt" -> updatedAt = timestamp(reader, invalid)
                "deletedAt" -> deletedAt = if (takeNull(reader)) null else timestamp(reader, invalid)
                "revision" -> revision = revision(reader)
                "deviceId" -> deviceId = text(reader, 120, required = true, error = invalid)
                "note" -> note = if (takeNull(reader)) null else text(reader, 500, required = false, error = invalid)
                else -> reject(invalid)
            }
        }
        reader.endObject()
        requireBackup(seen == holdingMembers, invalid)
        val checkedCode = fundCode ?: reject(invalid)
        val checkedId = id ?: reject(invalid)
        val created = createdAt ?: reject(invalid)
        val updated = updatedAt ?: reject(invalid)
        requireBackup(
            code.matches(checkedCode) && checkedId == "fund:$checkedCode" && updated >= created &&
                (deletedAt == null || deletedAt == updated),
            invalid,
        )
        return LegacySafHolding(
            checkedId, checkedCode, fundName ?: reject(invalid), shares ?: reject(invalid),
            costNav, created, updated, deletedAt, revision ?: reject(invalid), deviceId ?: reject(invalid), note,
        )
    }

    private fun timestamp(reader: JsonReader, error: LegacySafBackupError): Instant {
        val raw = text(reader, 27, required = true, error = error)
        requireBackup(utcTimestamp.matches(raw), error)
        val parsed = try {
            OffsetDateTime.parse(raw)
        } catch (_: DateTimeParseException) {
            reject(error)
        }
        requireBackup(
            when (raw.first()) {
                '+' -> parsed.year >= 10000
                '-' -> parsed.year < 0
                else -> parsed.year in 0..9999
            },
            error,
        )
        val instant = parsed.toInstant()
        requireBackup(instant.toEpochMilli() in -MAX_ECMASCRIPT_MILLIS..MAX_ECMASCRIPT_MILLIS, error)
        return instant
    }

    private fun revision(reader: JsonReader): Long {
        val invalid = LegacySafBackupError.INVALID_HOLDING
        requireToken(reader, JsonToken.NUMBER, invalid)
        val raw = reader.nextString()
        requireBackup(raw.length <= 16 && positiveInteger.matches(raw), invalid)
        return raw.toLongOrNull()?.takeIf { it in 1..MAX_REVISION } ?: reject(invalid)
    }

    private fun decimal(reader: JsonReader): BigDecimal {
        val invalid = LegacySafBackupError.INVALID_HOLDING
        requireToken(reader, JsonToken.NUMBER, invalid)
        val raw = reader.nextString()
        requireBackup(raw.length <= 64, invalid)
        val value = raw.toBigDecimalOrNull() ?: reject(invalid)
        requireBackup(value.scale() in -400..400 && value.signum() >= 0, invalid)
        // The original producer had finite ECMAScript numbers; do not allow
        // out-of-range inputs or silently change underflowing data to zero.
        val approximate = value.toDouble()
        requireBackup(approximate.isFinite() && (approximate != 0.0 || value.signum() == 0), invalid)
        return value
    }

    private fun text(reader: JsonReader, max: Int, required: Boolean, error: LegacySafBackupError): String {
        requireToken(reader, JsonToken.STRING, error)
        val value = reader.nextString()
        requireBackup(value.length <= max && (!required || value.isNotBlank()) && validUnicode(value), error)
        return value
    }

    private fun validUnicode(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val unit = value[index++]
            if (unit.isLowSurrogate()) return false
            if (unit.isHighSurrogate() && (index == value.length || !value[index++].isLowSurrogate())) return false
        }
        return true
    }

    private fun takeNull(reader: JsonReader): Boolean {
        if (reader.peek() != JsonToken.NULL) return false
        reader.nextNull()
        return true
    }

    private fun readUniqueName(reader: JsonReader, seen: MutableSet<String>): String {
        val name = reader.nextName()
        requireBackup(seen.add(name), LegacySafBackupError.DUPLICATE_MEMBER)
        return name
    }

    // The old export includes model accuracy history. It is validated as JSON
    // and discarded, rather than accidentally imported as portfolio data.
    private fun discardValue(reader: JsonReader, depth: Int) {
        requireBackup(depth <= MAX_IGNORED_DEPTH, LegacySafBackupError.INVALID_SHAPE)
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val seen = HashSet<String>()
                while (reader.hasNext()) {
                    readUniqueName(reader, seen)
                    discardValue(reader, depth + 1)
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) discardValue(reader, depth + 1)
                reader.endArray()
            }
            JsonToken.STRING, JsonToken.NUMBER, JsonToken.BOOLEAN, JsonToken.NULL -> reader.skipValue()
            else -> reject(LegacySafBackupError.INVALID_JSON)
        }
    }

    private class InvalidBackup(val reason: LegacySafBackupError) : RuntimeException()
    private fun reject(error: LegacySafBackupError): Nothing = throw InvalidBackup(error)
    private fun requireBackup(condition: Boolean, error: LegacySafBackupError) {
        if (!condition) reject(error)
    }
    private fun requireToken(reader: JsonReader, expected: JsonToken, error: LegacySafBackupError) {
        requireBackup(reader.peek() == expected, error)
    }
}
