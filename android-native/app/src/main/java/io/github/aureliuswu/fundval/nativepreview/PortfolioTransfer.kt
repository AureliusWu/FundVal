package io.github.aureliuswu.fundval.nativepreview

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.temporal.ChronoUnit

internal enum class PortfolioImportWrite { SAVED, STALE, UNVERIFIED }
internal enum class PortfolioExportKind { CURRENT, PRE_IMPORT }
internal enum class PortableExportWrite { VERIFIED, UNVERIFIED }
internal enum class PortfolioReviewError {
    NO_CHANGE, LOCAL_UNAVAILABLE, DIVERGENT_TIE, LIMIT, INVALID_COMBINATION,
}

internal data class PortfolioImportCounts(
    val addedActive: Int,
    val replaced: Int,
    val removedActive: Int,
    val readded: Int,
    val tombstones: Int,
    val unchangedOrOlder: Int,
)

internal class PreparedPortfolioImport internal constructor(
    internal val baseline: PortfolioSession,
    internal val candidate: LocalPortfolio,
    val counts: PortfolioImportCounts,
    removedCodes: List<String>,
) {
    val removedCodes: List<String> = java.util.Collections.unmodifiableList(ArrayList(removedCodes))
    override fun toString() = "PreparedPortfolioImport([redacted])"
}

internal sealed interface PortfolioReview {
    class Ready(val prepared: PreparedPortfolioImport) : PortfolioReview
    data class Blocked(val reason: PortfolioReviewError) : PortfolioReview
}

internal fun preparePortfolioImport(
    repository: LocalPortfolioRepository, backup: LegacySafBackupPreview, now: Instant,
): PortfolioReview {
    val base = repository.open() ?: return PortfolioReview.Blocked(PortfolioReviewError.LOCAL_UNAVAILABLE)
    val plan = Schema3BackupMergePlanner.plan(base.portfolio.rows, backup.holdings)
    if (plan is Schema3BackupMergePlan.Rejected) {
        return PortfolioReview.Blocked(if (plan.reason == Schema3BackupMergeError.DIVERGENT_TIE)
            PortfolioReviewError.DIVERGENT_TIE else PortfolioReviewError.INVALID_COMBINATION)
    }
    plan as Schema3BackupMergePlan.Ready
    if (!plan.hasChanges) return PortfolioReview.Blocked(PortfolioReviewError.NO_CHANGE)
    if (plan.rows.size > MAX_LOCAL_ROWS) return PortfolioReview.Blocked(PortfolioReviewError.LIMIT)
    val local = base.portfolio
    val updated = maxOf(local.updatedAt, now.truncatedTo(ChronoUnit.MILLIS),
        plan.rows.maxOfOrNull { it.updatedAt } ?: Instant.EPOCH, Instant.EPOCH)
    val candidate = LocalPortfolio(local.deviceId, updated, plan.rows)
    // Validate the *actual* future bytes before showing an actionable confirmation.
    // In particular never bury a limit/encoding failure after the user decides.
    val roundTrip = try { decodeLocalPortfolio(encodeLocalPortfolio(candidate)) }
        catch (_: IllegalArgumentException) { null }
    if (roundTrip == null) return PortfolioReview.Blocked(PortfolioReviewError.INVALID_COMBINATION)
    val existing = local.rows.associateBy { it.fundCode }
    val newlyActive = plan.rows.count { it.deletedAt == null && it.fundCode !in existing }
    val removed = plan.rows.filter { it.deletedAt != null && existing[it.fundCode]?.let { localRow -> localRow.deletedAt == null } == true }
        .map { it.fundCode }
    return PortfolioReview.Ready(PreparedPortfolioImport(base, candidate, PortfolioImportCounts(
        newlyActive, plan.replacedCount, plan.newlyDeletedCount, plan.readdedCount, plan.tombstoneWrites,
        plan.replayCount + plan.keptLocalCount,
    ), removed))
}

/** No delete/overwrite retry: if the provider fails readback, report uncertainty. */
internal fun writeVerifiedPortfolioExport(
    bytes: ByteArray, openOutput: () -> OutputStream?, openReadback: () -> InputStream?,
): PortableExportWrite = try {
    writeAndCompare(bytes, openOutput, openReadback)
} catch (_: IOException) { PortableExportWrite.UNVERIFIED }
catch (_: SecurityException) { PortableExportWrite.UNVERIFIED }

private fun writeAndCompare(
    bytes: ByteArray, openOutput: () -> OutputStream?, openReadback: () -> InputStream?,
): PortableExportWrite {
    if (decodeLocalPortfolio(bytes) == null) return PortableExportWrite.UNVERIFIED
    val output = openOutput() ?: return PortableExportWrite.UNVERIFIED
    output.use { it.write(bytes); it.flush() }
    val readback = openReadback() ?: return PortableExportWrite.UNVERIFIED
    return readback.use { input ->
        val buffer = ByteArray(8192)
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
            if (count <= 0) return@use PortableExportWrite.UNVERIFIED
            for (index in 0 until count) if (buffer[index] != bytes[offset + index]) {
                return@use PortableExportWrite.UNVERIFIED
            }
            offset += count
        }
        if (input.read() == -1) PortableExportWrite.VERIFIED else PortableExportWrite.UNVERIFIED
    }
}
