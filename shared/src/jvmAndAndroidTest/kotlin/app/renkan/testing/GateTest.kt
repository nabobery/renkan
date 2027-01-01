package app.renkan.testing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class GateTest {
    @Test
    fun aWaitTheGateOpensForPassesAndOpeningReportsNothing() {
        val gate = Gate("gate")
        val waiting = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val waiter = thread {
            waiting.countDown()
            try {
                gate.pass(10.seconds)
            } catch (thrown: Throwable) {
                failure.set(thrown)
            }
        }
        assertTrue(waiting.await(10, TimeUnit.SECONDS))
        gate.open()
        waiter.join(10_000)
        assertFalse(waiter.isAlive)
        assertNull(failure.get())
        assertTrue(gate.isOpen)
    }

    @Test
    fun aWaitThatRanOutThrowsAndOpeningReportsIt() {
        val gate = Gate("gate")
        val waited = assertFailsWith<AssertionError> { gate.pass(1.milliseconds) }
        val reported = assertFailsWith<AssertionError> { gate.open() }
        assertEquals(waited, reported.cause)
        assertEquals(waited, gate.release())
    }

    @Test
    fun aWaitThatRunsOutAsTheGateOpensIsEitherLetThroughOrReported() {
        repeat(2_000) { round ->
            val gate = Gate("gate $round")
            val start = CountDownLatch(2)
            val failure = AtomicReference<Throwable?>()
            val waiter = thread {
                start.countDown()
                start.await()
                try {
                    gate.pass((round % 50).microseconds)
                } catch (thrown: Throwable) {
                    failure.set(thrown)
                }
            }
            start.countDown()
            start.await()
            val reported = runCatching { gate.open() }.exceptionOrNull()
            waiter.join(10_000)
            assertFalse(waiter.isAlive, "The wait of round $round never ended.")
            val waited = failure.get()
            if (waited != null) assertEquals(waited, reported?.cause, "Round $round ran out without opening reporting it.")
            else assertNull(reported, "Round $round reported a wait that passed.")
        }
    }
}
