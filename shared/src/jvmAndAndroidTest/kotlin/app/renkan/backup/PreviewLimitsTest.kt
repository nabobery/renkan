package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PreviewLimitsTest {
    private val mib = 1024L * 1024

    @Test
    fun whatIsReservedFitsWhatIsAvailableOrNothingCanBeRead() {
        for (available in 1L..2048L step 7) {
            val limits = PreviewLimits.within(available * mib)
            val fits = limits.reservedBytes <= available * mib
            val needed = limits.backup.run { 8 * mib + 2 * maxInflatedBytes + 512L * maxRecords }
            assertTrue(limits.reservedBytes >= needed, "$available MiB reserves ${limits.reservedBytes} of $needed")
            assertTrue(fits || limits.backup == PreviewLimits.within(0).backup, "$available MiB")
        }
        assertTrue(PreviewLimits.within(-mib).reservedBytes > 0)
    }

    @Test
    fun moreMemoryNeverLowersALimitAndNeverExceedsTheUsualOnes() {
        val limits = listOf(0L, 64, 128, 256, 512, 1024, 4096).map { PreviewLimits.within(it * mib).backup }
        for ((less, more) in limits.zipWithNext()) {
            assertTrue(less.maxInflatedBytes <= more.maxInflatedBytes && less.maxRecords <= more.maxRecords && less.maxSeriesBytes <= more.maxSeriesBytes)
        }
        assertEquals(BackupLimits(), limits.last())
    }
}
