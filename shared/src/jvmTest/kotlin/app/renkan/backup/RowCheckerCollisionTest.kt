package app.renkan.backup

import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupTable
import kotlin.test.assertFailsWith
import org.junit.Test

/** A copy can't make checking its identities slower than linear by choosing identities that share a slot. */
class RowCheckerCollisionTest {
    @Test(timeout = 10_000)
    fun identitiesChosenToShareOneSlotAreStillCheckedQuickly() {
        val rows = List(100_000) { i ->
            val high = i + 1L
            val low = -(high * -0x61c8864680b583ebL)
            val hex = "%016x%016x".format(high, low)
            val id = "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
            BackupRow(BackupTable.Series, listOf(id, "Title", null))
        }
        validateRows(rows)
    }

    @Test(timeout = 10_000)
    fun aProbeChainLongerThanTheBoundRefusesTheCopy() {
        val table = Pairs(seed = 0)
        assertFailsWith<InvalidCopy> {
            for (a in 1L..100_000L) table.put(a, -mixed(a), 0)
        }
    }
}
