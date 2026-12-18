package io.github.aureliuswu.fundval.nativepreview

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupProjectionTest {
    @Test fun convertsBackupToEphemeralCountsAndBeijingDateWithoutIdentityOrAmounts() {
        val stamp = Instant.parse("2026-12-17T18:35:00Z")
        val result = LegacySafReadResult.Ready(LegacySafBackupPreview(stamp, emptyList(), true))
        assertEquals(BackupPreviewState.Summary(0, 0, "2026-12-18", true), summarizeBackup(result))
    }

    @Test fun invalidBackupProjectsOnlyItsSafeFailureCategory() {
        assertEquals(BackupPreviewState.Error(LegacySafBackupError.UNSUPPORTED_SCHEMA),
            summarizeBackup(LegacySafReadResult.Rejected(LegacySafBackupError.UNSUPPORTED_SCHEMA)))
    }
}
