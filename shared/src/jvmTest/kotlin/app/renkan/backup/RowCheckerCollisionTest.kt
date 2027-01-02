package app.renkan.backup

import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupTable
import app.renkan.testing.Gate
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test(timeout = 60_000)
    fun cancellingStopsAGrowingTableOfCrowdedIdentities() = runBlocking {
        val growing = CompletableDeferred<Unit>()
        // The table fills in milliseconds, so the first check waits for the cancel instead of racing it.
        val cancelled = Gate("the cancel of the filling")
        val filled = AtomicBoolean()
        val filling = launch(Dispatchers.Default) {
            val context = currentCoroutineContext()
            val table = Pairs(seed = 0) {
                if (growing.complete(Unit)) cancelled.pass(30.seconds)
                context.ensureActive()
            }
            for (a in 1L..100_000L) table.put(a, (a / 64) * -0x61c8864680b583ebL - mixed(a), 0)
            filled.set(true)
        }
        try {
            withTimeout(30_000) { growing.await() }
            filling.cancel()
        } finally {
            cancelled.release()
        }
        withTimeout(10_000) { filling.join() }
        cancelled.open()
        assertTrue(filling.isCancelled)
        assertFalse(filled.get(), "the table filled up after the cancel")
    }

    @Test
    fun theChecksOfAStagedSnapshotAskTheCallerWhetherToGoOn() {
        var asked = 0
        val encoder = RecordEncoder(DESKTOP_COPY_CAPACITY.limits, copyHeaderBytes(scheduled = true), { asked++ }) { }
        for (i in 1..2_000) encoder.add(BackupRow(BackupTable.Series, listOf(Uuid.random().toString(), "Title", null)))
        assertTrue(asked > 0)
    }
}
