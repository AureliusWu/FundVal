package io.github.aureliuswu.fundval.nativepreview

import java.math.BigDecimal
import java.time.Instant
import java.util.Collections

internal enum class Schema3BackupMergeError {
    INVALID_LOCAL_ROW, INVALID_BACKUP_ROW, DUPLICATE_LOCAL_IDENTITY, DUPLICATE_BACKUP_IDENTITY, DIVERGENT_TIE,
}

internal sealed interface Schema3BackupMergePlan {
    data class Rejected(val reason: Schema3BackupMergeError) : Schema3BackupMergePlan

    /** A proposal: confirm, then check the same local baseline inside the eventual transaction. */
    class Ready internal constructor(
        rows: List<LegacySafHolding>,
        val insertedCount: Int,
        val replacedCount: Int,
        val tombstoneWrites: Int,
        val newlyDeletedCount: Int,
        val readdedCount: Int,
        val replayCount: Int,
        val keptLocalCount: Int,
    ) : Schema3BackupMergePlan {
        val rows: List<LegacySafHolding> = Collections.unmodifiableList(ArrayList(rows))
        val hasChanges: Boolean get() = insertedCount != 0 || replacedCount != 0
        override fun toString() = "Schema3BackupMergePlan.Ready([redacted])"
    }
}

/**
 * Plans a union of Schema 3 holdings without accessing storage, using a clock,
 * or taking a document device ID. Caller retains its own top-level identity.
 * Never use with a legacy projection. Absence is not evidence of deletion;
 * a winning deletion is represented by its tombstone, not a missing row.
 */
internal object Schema3BackupMergePlanner {
    private const val MAX_REVISION = 9_007_199_254_740_991L
    private val ecmaFloor = Instant.ofEpochMilli(-8_640_000_000_000_000L)
    private val ecmaCeiling = Instant.ofEpochMilli(8_640_000_000_000_000L)
    private val fundCodePattern = Regex("[0-9]{6}")

    fun plan(local: List<LegacySafHolding>, backup: List<LegacySafHolding>): Schema3BackupMergePlan {
        val original = HashMap<String, LegacySafHolding>()
        for (row in local) {
            if (!validRow(row)) return reject(Schema3BackupMergeError.INVALID_LOCAL_ROW)
            if (original.put(row.id, row) != null) return reject(Schema3BackupMergeError.DUPLICATE_LOCAL_IDENTITY)
        }
        val incoming = HashSet<String>()
        val merged = HashMap(original)
        var inserted = 0
        var replaced = 0
        var tombstones = 0
        var newlyDeleted = 0
        var readded = 0
        var replays = 0
        var keptLocal = 0
        for (row in backup) {
            if (!validRow(row)) return reject(Schema3BackupMergeError.INVALID_BACKUP_ROW)
            if (!incoming.add(row.id)) return reject(Schema3BackupMergeError.DUPLICATE_BACKUP_IDENTITY)
            val current = original[row.id]
            if (current == null) {
                merged[row.id] = row
                inserted++
                if (row.deletedAt != null) tombstones++
                continue
            }
            val comparison = compareRank(row, current)
            when {
                comparison > 0 -> {
                    merged[row.id] = row
                    replaced++
                    if (row.deletedAt != null) {
                        tombstones++
                        if (current.deletedAt == null) newlyDeleted++
                    } else if (current.deletedAt != null) {
                        readded++
                    }
                }
                comparison < 0 -> keptLocal++
                samePayload(current, row) -> replays++
                // Web ranks unequal same-rank payloads by canonical JS JSON.
                // Native exact decimals may not survive that encoding; do not
                // guess a winner or return a partial candidate.
                else -> return reject(Schema3BackupMergeError.DIVERGENT_TIE)
            }
        }
        return Schema3BackupMergePlan.Ready(
            merged.values.sortedBy { it.id }, inserted, replaced, tombstones, newlyDeleted, readded, replays, keptLocal,
        )
    }

    private fun compareRank(left: LegacySafHolding, right: LegacySafHolding): Int {
        val revision = left.revision.compareTo(right.revision)
        if (revision != 0) return revision
        val timestamp = left.updatedAt.compareTo(right.updatedAt)
        if (timestamp != 0) return timestamp
        val deletion = (left.deletedAt != null).compareTo(right.deletedAt != null)
        if (deletion != 0) return deletion
        // JVM string order is UTF-16 code unit order, like the web comparator.
        return left.originDeviceId.compareTo(right.originDeviceId)
    }

    private fun samePayload(left: LegacySafHolding, right: LegacySafHolding): Boolean =
        left.id == right.id && left.fundCode == right.fundCode && left.fundName == right.fundName &&
            left.shares.compareTo(right.shares) == 0 && sameCost(left.costNav, right.costNav) &&
            left.createdAt == right.createdAt && left.updatedAt == right.updatedAt &&
            left.deletedAt == right.deletedAt && left.revision == right.revision &&
            left.originDeviceId == right.originDeviceId && left.note == right.note

    private fun sameCost(left: BigDecimal?, right: BigDecimal?): Boolean =
        if (left == null || right == null) left == right else left.compareTo(right) == 0

    private fun validRow(row: LegacySafHolding): Boolean =
        fundCodePattern.matches(row.fundCode) && row.id == "fund:" + row.fundCode &&
            row.fundName.length in 1..120 && row.fundName.isNotBlank() &&
            row.originDeviceId.length in 1..120 && row.originDeviceId.isNotBlank() &&
            row.revision in 1..MAX_REVISION && validDecimal(row.shares) &&
            (row.costNav?.let(::validDecimal) ?: true) && (row.note == null || row.note.length <= 500) &&
            validTime(row.createdAt) && validTime(row.updatedAt) && row.updatedAt >= row.createdAt &&
            (row.deletedAt == null || row.deletedAt == row.updatedAt)

    private fun validDecimal(value: BigDecimal): Boolean =
        value.signum() >= 0 && value.precision() <= 64 && value.scale() in -400..400

    private fun validTime(value: Instant): Boolean =
        value >= ecmaFloor && value <= ecmaCeiling && value.nano % 1_000_000 == 0

    private fun reject(error: Schema3BackupMergeError) = Schema3BackupMergePlan.Rejected(error)
}
