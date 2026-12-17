package app.renkan.reader

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResourceBudgetTest {

    @Test
    fun reservationAtTheLimitFitsAndOneUnitMoreDoesNot() = runBlocking {
        val budget = ResourceBudget(100)

        assertNull(budget.tryReserve(101))
        assertFailsWith<BudgetExceededException> { budget.reserve(101) }
        val whole = assertNotNull(budget.tryReserve(100))
        assertNull(budget.tryReserve(1))
        whole.release()
        val part = budget.reserve(99)
        assertNotNull(budget.tryReserve(1))
        assertNull(budget.tryReserve(1))
        part.release()
        assertEquals(1, budget.inUse)
        assertEquals(100, budget.peak)
    }

    @Test
    fun aReservationIsReturnedExactlyOnce() {
        val budget = ResourceBudget(10)
        val reservation = assertNotNull(budget.tryReserve(6))
        val other = assertNotNull(budget.tryReserve(4))

        assertTrue(reservation.release())
        assertFalse(reservation.release())
        assertFalse(reservation.release())

        assertEquals(4, budget.inUse)
        other.release()
        assertEquals(0, budget.inUse)
    }

    @Test
    fun waitingRequestsAreServedInOrder() = runBlocking {
        val budget = ResourceBudget(10)
        val held = assertNotNull(budget.tryReserve(8))
        val order = mutableListOf<Long>()

        val large = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { budget.reserve(9).also { synchronized(order) { order += 9 } } }
        val small = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { budget.reserve(2).also { synchronized(order) { order += 2 } } }
        yield()

        // The small request would fit, but the large one asked first.
        assertNull(budget.tryReserve(2))
        assertTrue(budget.isContended)
        held.release()
        val first = withTimeout(5_000) { large.await() }
        assertEquals(listOf(9L), synchronized(order) { order.toList() })
        first.release()
        withTimeout(5_000) { small.await() }.release()
        assertEquals(listOf(9L, 2L), synchronized(order) { order.toList() })
        assertEquals(0, budget.inUse)
    }

    @Test
    fun cancelledWaiterTakesNothingAndLetsOthersThrough() = runBlocking {
        val budget = ResourceBudget(10)
        val held = assertNotNull(budget.tryReserve(10))
        val waiting = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { budget.reserve(10) }
        val after = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { budget.reserve(4) }

        waiting.cancelAndJoin()
        held.release()

        withTimeout(5_000) { after.await() }.release()
        assertEquals(0, budget.inUse)
        assertFalse(budget.isContended)
    }

    @Test
    fun keepingPartReturnsTheRestToWaitersAndReleasesOnce() = runBlocking {
        val budget = ResourceBudget(10)
        val decoding = assertNotNull(budget.tryReserve(10))
        val waiting = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { budget.reserve(6) }

        val shown = decoding.keep(4)

        withTimeout(5_000) { waiting.await() }.release()
        assertFalse(decoding.release())
        assertEquals(4, budget.inUse)
        assertTrue(shown.release())
        assertFalse(shown.release())
        assertEquals(0, budget.inUse)
    }

    @Test
    fun aSumBeyondTheLargestNumberDoesNotFit() = runBlocking {
        val budget = ResourceBudget(Long.MAX_VALUE)
        val held = assertNotNull(budget.tryReserve(5))
        assertNull(budget.tryReserve(Long.MAX_VALUE))
        val other = budget.reserve(5)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { budget.reserve(Long.MAX_VALUE) }
        assertTrue(budget.isContended)
        other.release()
        assertTrue(budget.isContended)
        assertEquals(5, budget.inUse)
        held.release()
        withTimeout(5_000) { waiting.await() }.release()
        assertEquals(0, budget.inUse)
    }
}
