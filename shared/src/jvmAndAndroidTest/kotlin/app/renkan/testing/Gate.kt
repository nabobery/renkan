package app.renkan.testing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * A one-shot gate that blocking work in a test waits at until the test opens it.
 *
 * A wait that runs out throws where it waited instead of letting the work carry on as if the gate
 * had opened. The failure is also kept, and [open] throws it on the test's thread, so it is seen
 * even when the code under test catches what its work throws.
 */
class Gate(private val name: String) {
    private val latch = CountDownLatch(1)
    private val missed = AtomicReference<AssertionError?>()

    val isOpen: Boolean get() = latch.count == 0L

    /** Blocks until the gate is open, failing once [timeout] passes first. */
    fun pass(timeout: Duration) {
        if (latch.await(timeout.inWholeNanoseconds, TimeUnit.NANOSECONDS)) return
        val failure = AssertionError("$name stayed shut for $timeout.")
        missed.compareAndSet(null, failure)
        throw failure
    }

    /** Opens the gate for every wait, then fails if a wait ran out before it opened. Calling it again only checks again. */
    fun open() {
        latch.countDown()
        missed.get()?.let { throw AssertionError("Work stopped waiting at $name before the test opened it.", it) }
    }
}
