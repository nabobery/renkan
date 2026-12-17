package app.renkan.backup

import app.renkan.reader.ResourceBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RestoreLeasesTest {
    @Test
    fun failedScratchReservationStillReleasesTheKeptShare() = runBlocking {
        val memory = ResourceBudget(10)
        val leases = RestoreLeases(memory, memory.capacity)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { memory.reserve(4) }
        try {
            assertTrue(memory.isContended)
            val refusal = assertFailsWith<PreviewRefusal> { leases.prepare(RestoreSpace(6, 4)) }
            assertEquals(PreviewProblem.NotEnoughMemory, refusal.problem)
            assertFalse(memory.isContended)
            assertEquals(memory.capacity, memory.inUse)
        } finally {
            leases.release()
        }
        assertEquals(4L, memory.inUse)
        assertTrue(withTimeout(5_000) { waiter.await() }.release())
        assertEquals(0L, memory.inUse)
    }
}
