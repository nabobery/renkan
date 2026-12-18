package app.renkan.backup

/** What a previewed file may hold at most, and the heap that reading and showing such a file takes. */
class PreviewLimits private constructor(val backup: BackupLimits, val reservedBytes: Long) {

    companion object {
        private const val MiB = 1024L * 1024

        /** One wide character makes all of a text take two bytes for each letter. */
        private const val HEAP_PER_INFLATED_BYTE = 2L

        /** The costliest records found, hidden categories with one name, took 480 on Android. */
        private const val HEAP_PER_RECORD = 512L
        private const val FIXED_HEAP = 8L * MiB

        /** Below this share of the usual limits, too few libraries would fit for it to be of use. */
        private const val SMALLEST_SHARE = 1.0 / 16

        /**
         * The usual limits, or the share of them that [availableBytes] of heap has room for. When even the
         * smallest share does not fit, [reservedBytes] is more than is available, and nothing can be read.
         */
        fun within(availableBytes: Long): PreviewLimits {
            val usual = BackupLimits()
            val share = ((availableBytes - FIXED_HEAP).toDouble() / (usual.heapBytes() - FIXED_HEAP)).coerceIn(SMALLEST_SHARE, 1.0)
            val limits = usual.copy(
                maxCompressedBytes = (usual.maxCompressedBytes * share).toLong(),
                maxInflatedBytes = (usual.maxInflatedBytes * share).toLong(),
                maxRecords = (usual.maxRecords * share).toInt(),
                maxSeries = (usual.maxSeries * share).toInt(),
                maxSeriesBytes = (usual.maxSeriesBytes * share).toInt(),
            )
            return PreviewLimits(limits, limits.heapBytes())
        }

        private fun BackupLimits.heapBytes() = FIXED_HEAP + maxInflatedBytes * HEAP_PER_INFLATED_BYTE + maxRecords * HEAP_PER_RECORD
    }
}
