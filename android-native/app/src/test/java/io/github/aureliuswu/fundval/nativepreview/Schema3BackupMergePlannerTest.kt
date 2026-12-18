package io.github.aureliuswu.fundval.nativepreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

class Schema3BackupMergePlannerTest {
    private val created = Instant.parse("2026-12-10T01:00:00.000Z")
    private val early = Instant.parse("2026-12-14T01:00:00.000Z")
    private val late = Instant.parse("2026-12-18T01:00:00.000Z")

    private fun row(
        code: String = "000001", id: String = "fund:$code", shares: String = "2.125",
        cost: String? = "0", createdAt: Instant = created, updatedAt: Instant = early,
        deleted: Boolean = false, revision: Long = 1, deviceId: String = "device:synthetic-a", note: String? = null,
    ) = LegacySafHolding(
        id, code, "合成基金", BigDecimal(shares), cost?.let(::BigDecimal), createdAt, updatedAt,
        if (deleted) updatedAt else null, revision, deviceId, note,
    )

    private fun ready(local: List<LegacySafHolding>, backup: List<LegacySafHolding>) =
        Schema3BackupMergePlanner.plan(local, backup) as Schema3BackupMergePlan.Ready

    private fun reject(local: List<LegacySafHolding>, backup: List<LegacySafHolding>, reason: Schema3BackupMergeError) =
        assertEquals(Schema3BackupMergePlan.Rejected(reason), Schema3BackupMergePlanner.plan(local, backup))

    @Test fun unionPreservesUnmentionedRowsAndOriginsIncludingTombstones() {
        val own = row("000003", note = "only local")
        val tombstone = row("000002", deleted = true)
        val added = row("000001", cost = null, deviceId = "device:synthetic-backup")
        val plan = ready(listOf(own, tombstone), listOf(added))
        assertEquals(listOf("000001", "000002", "000003"), plan.rows.map { it.fundCode })
        assertEquals(1, plan.insertedCount)
        assertEquals(0, plan.replacedCount)
        assertTrue(plan.hasChanges)
        assertSame(added, plan.rows[0])
        assertSame(tombstone, plan.rows[1])
        assertSame(own, plan.rows[2])
        assertEquals("device:synthetic-backup", plan.rows[0].originDeviceId)
        assertEquals("device:synthetic-a", plan.rows[2].originDeviceId)
    }

    @Test fun revisionsBeatClocksAndPrecisionIsNotLost() {
        val local = row(updatedAt = late, revision = 2, shares = "0")
        val precise = row(updatedAt = early, revision = 3, shares = "0.00000000000000000001000000000000000001")
        val plan = ready(listOf(local), listOf(precise))
        assertSame(precise, plan.rows.single())
        assertEquals(BigDecimal("0.00000000000000000001000000000000000001"), plan.rows.single().shares)
        assertEquals(1, plan.replacedCount)
        val reverse = ready(listOf(precise), listOf(local))
        assertFalse(reverse.hasChanges)
        assertEquals(1, reverse.keptLocalCount)
    }

    @Test fun laterTimestampThenTombstoneWinAtTiedRevision() {
        val earlier = row(deleted = true, revision = 3, deviceId = "device:synthetic-z")
        val active = row(updatedAt = late, revision = 3)
        val deleted = row(updatedAt = late, deleted = true, revision = 3, deviceId = "device:0")
        assertEquals(1, ready(listOf(earlier), listOf(active)).readdedCount)
        val plan = ready(listOf(active), listOf(deleted))
        assertSame(deleted, plan.rows.single())
        assertEquals(1, plan.tombstoneWrites)
        assertEquals(1, plan.newlyDeletedCount)
        assertFalse(ready(listOf(deleted), listOf(active)).hasChanges)
    }

    @Test fun onlyTheAuthoritativeNewerRowCanReaddATombstone() {
        val deleted = row(revision = 9, deleted = true)
        val stale = row(updatedAt = late, revision = 8)
        val fresh = row(updatedAt = late, revision = 10, cost = null)
        assertSame(deleted, ready(listOf(deleted), listOf(stale)).rows.single())
        val plan = ready(listOf(deleted), listOf(fresh))
        assertSame(fresh, plan.rows.single())
        assertNull(plan.rows.single().deletedAt)
        assertEquals(1, plan.readdedCount)
    }

    @Test fun utf16OriginTieBreakIsConsistentAcrossDirections() {
        val smaller = row(revision = 4, deviceId = "device:synthetic-a")
        val larger = row(revision = 4, deviceId = "device:synthetic-b", note = "winning note")
        assertSame(larger, ready(listOf(smaller), listOf(larger)).rows.single())
        assertSame(larger, ready(listOf(larger), listOf(smaller)).rows.single())
    }

    @Test fun numericalScaleDoesNotCauseSpuriousConflictOrReplayWrite() {
        val local = row(shares = "0.125", cost = "0")
        val imported = row(shares = "0.1250", cost = "0.00")
        val replay = ready(listOf(local), listOf(imported))
        assertEquals(1, replay.replayCount)
        assertFalse(replay.hasChanges)
        assertSame(local, replay.rows.single())
        assertFalse(ready(ready(emptyList(), listOf(imported)).rows, listOf(imported)).hasChanges)
    }

    @Test fun divergentSameRankVersionRejectsEntirePlan() {
        val local = row(shares = "1.000000000000000000000001", cost = null)
        val other = row("000002")
        reject(listOf(local), listOf(other, row(shares = "1.000000000000000000000002", cost = null)), Schema3BackupMergeError.DIVERGENT_TIE)
        reject(listOf(local), listOf(row(shares = local.shares.toString(), cost = "0")), Schema3BackupMergeError.DIVERGENT_TIE)
        reject(listOf(local), listOf(row(shares = local.shares.toString(), cost = null, note = "")), Schema3BackupMergeError.DIVERGENT_TIE)
    }

    @Test fun emptyIsNoOpButTombstoneOnlyBackupIsNotEmpty() {
        val local = row()
        val blank = ready(listOf(local), emptyList())
        assertFalse(blank.hasChanges)
        assertSame(local, blank.rows.single())
        val tombstone = row("000002", deleted = true)
        val plan = ready(listOf(local), listOf(tombstone))
        assertTrue(plan.hasChanges)
        assertEquals(1, plan.tombstoneWrites)
        assertEquals(0, plan.newlyDeletedCount)
        assertSame(tombstone, plan.rows.last())
    }

    @Test fun corruptOrDuplicatedInputOnEitherSideFailsClosed() {
        val valid = row()
        val other = row("000002")
        reject(listOf(valid, valid), listOf(other), Schema3BackupMergeError.DUPLICATE_LOCAL_IDENTITY)
        reject(listOf(other), listOf(valid, valid), Schema3BackupMergeError.DUPLICATE_BACKUP_IDENTITY)
        reject(listOf(row(id = "fund:000002")), emptyList(), Schema3BackupMergeError.INVALID_LOCAL_ROW)
        reject(listOf(valid), listOf(other, row("000003", revision = 0)), Schema3BackupMergeError.INVALID_BACKUP_ROW)
        reject(emptyList(), listOf(row(revision = 9_007_199_254_740_992L)), Schema3BackupMergeError.INVALID_BACKUP_ROW)
        reject(emptyList(), listOf(row(createdAt = late)), Schema3BackupMergeError.INVALID_BACKUP_ROW)
        reject(emptyList(), listOf(row(shares = "-0.01")), Schema3BackupMergeError.INVALID_BACKUP_ROW)
        reject(emptyList(), listOf(row(updatedAt = early.plusNanos(17))), Schema3BackupMergeError.INVALID_BACKUP_ROW)
    }

    @Test fun planRowsAreImmutableAndDiagnosticsAreRedacted() {
        val plan = ready(emptyList(), listOf(row(shares = "1.125", note = "do not log")))
        assertThrows(UnsupportedOperationException::class.java) { (plan.rows as MutableList).clear() }
        listOf("000001", "1.125", "do not log", "device:synthetic-a").forEach {
            assertFalse(plan.toString().contains(it))
        }
    }
}
