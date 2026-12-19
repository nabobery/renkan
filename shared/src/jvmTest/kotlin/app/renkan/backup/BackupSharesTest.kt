package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val MIB = 1024L * 1024

/** The budget the app has for a library on [heapClassMiB] of heap: 112 of its 192 parts, as measured. */
private fun budgetOf(heapClassMiB: Long): Long = heapClassMiB * MIB * 112 / 192

class BackupSharesTest {

    /** What the plan's table says of one measured class: its two shares in bytes, and the records a preview may read. */
    private class Row(val heapClassMiB: Long, val merge: Long, val preview: Long, val records: Int)

    private val rows = listOf(
        Row(128, 19_573_418, 58_720_256, 47_986),
        Row(192, 29_360_128, 88_080_384, 75_978),
        Row(512, 67_108_864, 246_065_834, 226_602),
        Row(1024, 67_108_864, 532_824_064, 500_000),
        Row(2048, 67_108_864, 532_824_064, 500_000),
    )

    private fun sharesOf(heapClassMiB: Long) = BackupShares.within(budgetOf(heapClassMiB), merging = true)

    @Test
    fun eachClassSplitsItsBudgetAsTheTableSays() {
        for (row in rows) {
            val shares = sharesOf(row.heapClassMiB)
            val where = "on a heap class of ${row.heapClassMiB} MiB"
            assertEquals(budgetOf(row.heapClassMiB), shares.availableBytes, where)
            assertEquals(row.merge, shares.mergeBytes, "$where: the merge share")
            assertEquals(row.preview, shares.previewBytes, "$where: the preview share")
            assertEquals(row.records, shares.preview.backup.maxRecords, "$where: the records a preview reads")
        }
    }

    @Test
    fun nothingAboveTheTwoSharesIsEverReserved() {
        for (row in rows) {
            val shares = sharesOf(row.heapClassMiB)
            val one = checkNotNull(shares.mergeLimits).let { it.maxKeptBytes + it.maxTitleBytes }
            val where = "on a heap class of ${row.heapClassMiB} MiB"
            assertTrue(shares.previewBytes + shares.mergeBytes <= shares.availableBytes, "$where: the shares pass the budget")
            assertTrue(shares.preview.reservedBytes <= shares.previewBytes, "$where: the preview reserves past its share")
            assertTrue(2 * one <= shares.mergeBytes, "$where: two sets of facts pass the merge share")
        }
    }

    @Test
    fun aComparisonKeepsAQuarterOfItsShareAndReadsOneTitleOfAnEighth() {
        for (row in rows) {
            val share = sharesOf(row.heapClassMiB).mergeBytes
            val limits = checkNotNull(sharesOf(row.heapClassMiB).mergeLimits)
            val where = "on a heap class of ${row.heapClassMiB} MiB"
            assertEquals(share / 4, limits.maxKeptBytes, "$where: the facts it keeps")
            assertEquals(share / 8, limits.maxTitleBytes, "$where: the one title it reads")
            assertEquals(100_000L + share / 1_024, limits.maxQueries, "$where: the queries it runs")
            assertEquals(1_000_000L + share / 8, limits.maxRows, "$where: the rows it visits")
            assertEquals(4 * share, limits.maxTextBytes, "$where: the text it reads")
        }
    }

    @Test
    fun aQuarterOfTheBudgetIsClampedToSixteenAndSixtyFourMiB() {
        for ((mib, merge) in listOf(
            63L to 16 * MIB,
            64L to 16 * MIB,
            65L to 16 * MIB + MIB / 4,
            255L to 64 * MIB - MIB / 4,
            256L to 64 * MIB,
            257L to 64 * MIB,
        )) {
            val shares = BackupShares.within(mib * MIB, merging = true)
            assertEquals(merge, shares.mergeBytes, "$mib MiB: the merge share")
            assertEquals(mib * MIB - merge, shares.previewBytes, "$mib MiB: the preview share")
        }
    }

    @Test
    fun theSmallestBudgetWhosePreviewShareHoldsTheSmallestPreviewLimits() {
        val smallestLimits = PreviewLimits.within(0).reservedBytes
        val smallest = smallestLimits + 16 * MIB
        val fits = BackupShares.within(smallest, merging = true)
        assertEquals(smallestLimits, fits.previewBytes)
        assertEquals(smallestLimits, fits.preview.reservedBytes)
        val refused = BackupShares.within(smallest - 1, merging = true)
        assertEquals(smallestLimits - 1, refused.previewBytes)
        assertTrue(refused.preview.reservedBytes > refused.previewBytes, "one byte short still claims to fit")
    }

    @Test
    fun withoutMergingThePreviewHasTheWholeBudget() {
        for (available in listOf(63 * MIB, 112 * MIB, 320 * MIB, 1L shl 30)) {
            val shares = BackupShares.within(available, merging = false)
            val usual = PreviewLimits.within(available)
            assertEquals(available, shares.availableBytes)
            assertEquals(available, shares.previewBytes, "at $available bytes")
            assertEquals(0, shares.mergeBytes, "at $available bytes")
            assertNull(shares.mergeLimits, "at $available bytes")
            assertEquals(usual.backup, shares.preview.backup, "at $available bytes")
            assertEquals(usual.reservedBytes, shares.preview.reservedBytes, "at $available bytes")
        }
    }

    @Test
    fun aBudgetBelowTheSmallestMergeIsAllMergeShare() {
        val shares = BackupShares.within(8 * MIB, merging = true)
        assertEquals(8 * MIB, shares.mergeBytes)
        assertEquals(0, shares.previewBytes)
        assertEquals(0, BackupShares.within(-MIB, merging = true).mergeBytes)
    }
}
