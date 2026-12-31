package app.renkan.testing

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration

/**
 * A one-shot gate that blocking work in a test waits at until the test opens it.
 *
 * A wait that runs out throws where it waited instead of letting the work carry on as if the gate
 * had opened. The failure is also kept, and [open] throws it on the test's thread, so it is seen
 * even when the code under test catches what its work throws. Whether a wait ran out and whether
 * the gate opened are decided under one lock, so a wait that [open] did not release in time is
 * always one [open] reports.
 */
class Gate(private val name: String) {
    private val lock = ReentrantLock()
    private val opened = lock.newCondition()
    private var isOpenNow = false
    private var missed: AssertionError? = null

    val isOpen: Boolean get() = lock.withLock { isOpenNow }

    /** Blocks until the gate is open, failing once [timeout] passes first. */
    fun pass(timeout: Duration) {
        lock.withLock {
            var left = timeout.inWholeNanoseconds
            while (!isOpenNow) {
                if (left <= 0) {
                    val failure = AssertionError("$name stayed shut for $timeout.")
                    if (missed == null) missed = failure
                    throw failure
                }
                left = opened.awaitNanos(left)
            }
        }
    }

    /** Opens the gate for every wait, then fails if a wait ran out before it opened. Calling it again only checks again. */
    fun open() {
        release()?.let { throw AssertionError("Work stopped waiting at $name before the test opened it.", it) }
    }

    /**
     * Opens the gate for every wait without failing, for cleanup that must run whatever happened, and returns what a
     * wait that ran out first recorded. Call [open] once the cleanup is done to report it.
     */
    fun release(): AssertionError? = lock.withLock {
        isOpenNow = true
        opened.signalAll()
        missed
    }
}
