package io.github.aureliuswu.fundval.nativepreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.time.Instant

class LegacySafBackupReaderTest {
    companion object {
        private const val CREATED = "2026-12-17T01:00:00.000Z"
        private const val UPDATE = "2026-12-18T01:00:00.000Z"
        private const val LABEL = "合成基金 🚃"
        private const val NOTE = "仅用于测试"
        private const val DEVICE = "device:synthetic-backup"
        private const val ORIGIN = "device:synthetic-row-origin"
    }

    private fun holding(
        code: String = "000001",
        shares: String = "0.125",
        cost: String = "null",
        deleted: String = "null",
        revision: String = "1",
    ) = """{"id":"fund:$code","fundCode":"$code","fundName":"$LABEL","shares":$shares,"costNav":$cost,"createdAt":"$CREATED","updatedAt":"$UPDATE","deletedAt":$deleted,"revision":$revision,"deviceId":"$ORIGIN","note":"$NOTE"}"""

    private fun backup(
        holdings: String = holding(),
        schema: String = "3",
        time: String = UPDATE,
        extension: String = "",
    ) = """{"schema":$schema,"updatedAt":"$time","deviceId":"$DEVICE","holdings":[$holdings]$extension}"""

    private fun read(text: String) = LegacySafBackupReader.read(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
    private fun ready(text: String) = (read(text) as LegacySafReadResult.Ready).preview
    private fun reject(text: String, expected: LegacySafBackupError) =
        assertEquals(LegacySafReadResult.Rejected(expected), read(text))

    @Test fun preservesBothNullAndZeroAndKeepsTombstones() {
        val input = listOf(
            holding("000003", cost = "1.9999999999999998", deleted = "\"$UPDATE\"", revision = "7"),
            holding("000002", shares = "0", cost = "0"),
            holding("000001", shares = "0.125"),
        ).joinToString(",")
        val preview = ready(backup(input))
        assertEquals(Instant.parse(UPDATE), preview.updatedAt)
        assertEquals(listOf("000001", "000002", "000003"), preview.holdings.map { it.fundCode })
        assertEquals(BigDecimal("0.125"), preview.holdings[0].shares)
        assertNull(preview.holdings[0].costNav)
        assertEquals(BigDecimal.ZERO, preview.holdings[1].shares)
        assertEquals(BigDecimal.ZERO, preview.holdings[1].costNav)
        assertEquals(BigDecimal("1.9999999999999998"), preview.holdings[2].costNav)
        assertEquals(Instant.parse(UPDATE), preview.holdings[2].deletedAt)
        assertEquals(7L, preview.holdings[2].revision)
        assertEquals(2, preview.activeCount)
        assertEquals(1, preview.tombstoneCount)
        assertFalse(preview.isEmpty)
    }

    @Test fun canonicalNumericEdgesAreNotRoundedOrCoerced() {
        val preview = ready(backup(holding(shares = "5e-324", cost = "1.7976931348623157e+308", revision = "9007199254740991")))
        val edge = preview.holdings.single()
        assertEquals(BigDecimal("5e-324"), edge.shares)
        assertEquals(BigDecimal("1.7976931348623157e+308"), edge.costNav)
        assertEquals(9_007_199_254_740_991L, edge.revision)
        assertEquals(BigDecimal.ZERO, ready(backup(holding(shares = "-0"))).holdings.single().shares)
    }

    @Test fun amountsMustBeFiniteNonnegativeJsonNumbersAndRevisionMustBeSafe() {
        listOf("\"1\"", "null", "-0.1", "1e999", "1e-500", "1e2147483647", "true").forEach {
            reject(backup(holding(shares = it)), LegacySafBackupError.INVALID_HOLDING)
        }
        listOf("\"0\"", "false", "-1", "1e500").forEach {
            reject(backup(holding(cost = it)), LegacySafBackupError.INVALID_HOLDING)
        }
        listOf("0", "1.0", "\"1\"", "9007199254740992", "-1").forEach {
            reject(backup(holding(revision = it)), LegacySafBackupError.INVALID_HOLDING)
        }
    }

    @Test fun emptyAndTombstonesOnlyAreDistinct() {
        val empty = ready(backup(holdings = ""))
        assertTrue(empty.isEmpty)
        assertEquals(0, empty.activeCount)
        assertEquals(0, empty.tombstoneCount)
        val tombstones = ready(backup(holding(deleted = "\"$UPDATE\"")))
        assertFalse(tombstones.isEmpty)
        assertEquals(0, tombstones.activeCount)
        assertEquals(1, tombstones.tombstoneCount)
        reject("", LegacySafBackupError.EMPTY_FILE)
    }

    @Test fun onlyTheSafSchema3EnvelopeIsAccepted() {
        reject(backup(schema = "4"), LegacySafBackupError.UNSUPPORTED_SCHEMA)
        reject(backup(schema = "2"), LegacySafBackupError.UNSUPPORTED_SCHEMA)
        reject(backup(schema = "\"3\""), LegacySafBackupError.INVALID_SHAPE)
        reject("""{"format":1,"generation":1,"snapshot":{}}""", LegacySafBackupError.INVALID_SHAPE)
        reject("[" + holding() + "]", LegacySafBackupError.INVALID_SHAPE)
        reject(backup(extension = ",\"token\":\"synthetic-not-a-real-secret\""), LegacySafBackupError.INVALID_SHAPE)
        reject("""{"schema":3,"holdings":[]}""", LegacySafBackupError.INVALID_SHAPE)
    }

    @Test fun noPartialResultsAfterBadRowsOrDuplicates() {
        val good = holding()
        val bad = holding("000002").replace("\"shares\":0.125,", "")
        reject(backup("$good,$bad"), LegacySafBackupError.INVALID_HOLDING)
        reject(backup("$good,$good"), LegacySafBackupError.DUPLICATE_IDENTITY)
        reject(backup(good.replace("fund:000001", "fund:000002")), LegacySafBackupError.INVALID_HOLDING)
        reject(backup(good.replace("\"costNav\":null,", "")), LegacySafBackupError.INVALID_HOLDING)
        reject(backup(good.replace("000001", "１２３４５６")), LegacySafBackupError.INVALID_HOLDING)
    }

    @Test fun invalidTimesAndMismatchedTombstoneAreRejected() {
        reject(backup(time = CREATED), LegacySafBackupError.INVALID_SHAPE)
        reject(backup(time = "2026-02-30T01:00:00.000Z"), LegacySafBackupError.INVALID_SHAPE)
        reject(backup(time = "2026-12-18T24:00:00.000Z"), LegacySafBackupError.INVALID_SHAPE)
        reject(backup(time = "2026-12-18T01:00:60.000Z"), LegacySafBackupError.INVALID_SHAPE)
        reject(backup(time = "2026-12-18T01:00:00+00:00"), LegacySafBackupError.INVALID_SHAPE)
        reject(backup(holding(deleted = "\"$CREATED\"")), LegacySafBackupError.INVALID_HOLDING)
        reject(backup(holding().replace(CREATED, "2026-12-19T00:00:00.000Z")), LegacySafBackupError.INVALID_HOLDING)
        assertEquals(Instant.parse("+10000-01-01T00:00:00Z"), ready(backup(time = "+010000-01-01T00:00:00.000Z")).updatedAt)
    }

    @Test fun rejectsAmbiguousAndNonstandardJson() {
        reject(backup().replace("\"schema\":3", "\"schema\":3,\"sch\\u0065ma\":3"), LegacySafBackupError.DUPLICATE_MEMBER)
        reject(backup(holding().replace("\"shares\":0.125", "\"shares\":0.125,\"shares\":0")), LegacySafBackupError.DUPLICATE_MEMBER)
        val invalid = listOf(
            backup() + "{}",
            backup().dropLast(1),
            backup().replace("\"schema\"", "'schema'"),
            backup().replace("\"schema\":3", "/* comment */ \"schema\":3"),
            backup().replace("0.125", "NaN"),
            backup().replace("0.125", "01"),
            backup().dropLast(1) + ",}",
        )
        invalid.forEach { reject(it, LegacySafBackupError.INVALID_JSON) }
    }

    @Test fun utf8AndUnicodeAreValidatedWithoutLoggingContent() {
        val unicode = ready(backup()).holdings.single()
        assertEquals(LABEL, unicode.fundName)
        assertEquals(NOTE, unicode.note)
        reject(backup().replace(NOTE, "\\uD800"), LegacySafBackupError.INVALID_HOLDING)
        reject(backup().replace(NOTE, "\\uDC00"), LegacySafBackupError.INVALID_HOLDING)
        val invalidBytes = byteArrayOf(0xC3.toByte(), 0x28)
        assertEquals(
            LegacySafReadResult.Rejected(LegacySafBackupError.INVALID_UTF8),
            LegacySafBackupReader.read(ByteArrayInputStream(invalidBytes)),
        )
    }

    @Test fun accuracyIsExcludedAndCannotSupplyPortfolioFields() {
        val present = ready(backup(extension = ""","overseasAccuracy":[{"code":"999999","predicted_change":-2.5}]"""))
        assertTrue(present.excludedAccuracyHistory)
        assertEquals(listOf("000001"), present.holdings.map { it.fundCode })
        assertFalse(ready(backup(extension = ""","overseasAccuracy":[]""")).excludedAccuracyHistory)
        reject(backup(extension = ""","overseasAccuracy":{}"""), LegacySafBackupError.INVALID_SHAPE)
        reject(backup(extension = ""","overseasAccuracy":[{"code":"1","code":"2"}]"""), LegacySafBackupError.DUPLICATE_MEMBER)
        reject(
            backup(extension = ",\"overseasAccuracy\":[" + "[".repeat(40) + "0" + "]".repeat(40) + "]"),
            LegacySafBackupError.INVALID_SHAPE,
        )
    }

    @Test fun streamSizeCheckedByBytesAndNeverTrustsMetadata() {
        val raw = backup()
        val padding = LegacySafBackupReader.MAX_BACKUP_BYTES - raw.toByteArray(Charsets.UTF_8).size
        assertEquals(1, ready(raw + " ".repeat(padding)).activeCount)
        reject(raw + " ".repeat(padding + 1), LegacySafBackupError.TOO_LARGE)
    }

    @Test fun leavesStreamOwnershipToCallerAndNeverPublishesFailedReads() {
        val stream = object : ByteArrayInputStream(backup().toByteArray(Charsets.UTF_8)) {
            var closed = false
            override fun close() { closed = true }
        }
        assertTrue(LegacySafBackupReader.read(stream) is LegacySafReadResult.Ready)
        assertFalse(stream.closed)
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("synthetic provider failure")
        }
        assertEquals(
            LegacySafReadResult.Rejected(LegacySafBackupError.SOURCE_UNREADABLE),
            LegacySafBackupReader.read(failing),
        )
        val zeroFirst = object : ByteArrayInputStream(backup().toByteArray(Charsets.UTF_8)) {
            var first = true
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (first) { first = false; return 0 }
                return super.read(target, offset, length)
            }
        }
        assertTrue(LegacySafBackupReader.read(zeroFirst) is LegacySafReadResult.Ready)
    }

    @Test fun previewsAreRepeatableReadOnlyAndKeepOnlyRowOrigin() {
        val first = ready(backup())
        val second = ready(backup())
        assertEquals(first.holdings[0].shares, second.holdings[0].shares)
        assertEquals(ORIGIN, first.holdings[0].originDeviceId)
        assertEquals(first.holdings[0].originDeviceId, second.holdings[0].originDeviceId)
        assertThrows(UnsupportedOperationException::class.java) {
            (first.holdings as MutableList).clear()
        }
        val renderedForLogs = listOf(first, first.holdings[0]).toString()
        listOf(LABEL, NOTE, DEVICE, ORIGIN, "000001", "0.125").forEach {
            assertFalse(renderedForLogs.contains(it))
        }
    }
}
