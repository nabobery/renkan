package app.renkan.backup

import app.renkan.library.storage.MergeLimits

/**
 * How the memory for a backup splits between reading a file and comparing it with a library. The two shares are
 * set once and nothing moves between them, so a decoded file can never take what a comparison needs.
 */
class BackupShares private constructor(
    val availableBytes: Long,
    /** What the preview and a fresh restore may hold. Its limits never reach into [mergeBytes]. */
    val previewBytes: Long,
    val preview: PreviewLimits,
    /** What the comparisons and the reviewed plan of a merge may hold. Zero without merging. */
    val mergeBytes: Long,
) {
    /** Two sets of facts fit in [mergeBytes]: the comparison shown and the one a review prepares. */
    internal val mergeLimits: MergeLimits? = if (mergeBytes > 0) limitsOf(mergeBytes) else null

    companion object {
        private const val MiB = 1024L * 1024

        /** What a comparison needs at least, so that a budget smaller than this one leaves it nothing. */
        private const val SMALLEST_MERGE = 16 * MiB

        /** Past this, a comparison of the largest modelled library reads nothing more. */
        private const val LARGEST_MERGE = 64 * MiB

        /** Without [merging], the preview has all of [availableBytes], as it has had before. */
        fun within(availableBytes: Long, merging: Boolean): BackupShares {
            if (!merging) return BackupShares(availableBytes, availableBytes, PreviewLimits.within(availableBytes), 0)
            val room = maxOf(availableBytes, 0)
            val merge = minOf(room, (room / 4).coerceIn(SMALLEST_MERGE, LARGEST_MERGE))
            val previewBytes = minOf(room - merge, PreviewLimits.within(Long.MAX_VALUE).reservedBytes)
            return BackupShares(availableBytes, previewBytes, PreviewLimits.within(previewBytes), merge)
        }

        /** The facts and one plan of a comparison, read from a share of [merge] bytes. */
        private fun limitsOf(merge: Long) = MergeLimits(
            maxQueries = 100_000L + merge / 1_024,
            maxRows = 1_000_000L + merge / 8,
            maxTextBytes = 4 * merge,
            maxTitleBytes = merge / 8,
            maxKeptBytes = merge / 4,
        )
    }
}
