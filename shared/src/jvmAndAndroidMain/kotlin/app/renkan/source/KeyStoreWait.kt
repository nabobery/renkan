package app.renkan.source

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Checks the key store again, in [scope], until it can give the key, in one wait for every source it keeps from
 * starting. One check runs at a time, and one asked for meanwhile gets that one's answer. An answer of
 * [KeyStoreCheck.Ready] or [KeyStoreCheck.NoKey] ends the wait, and [recovered] runs once for it.
 */
internal class KeyStoreWait(
    private val scope: CoroutineScope,
    private val check: suspend () -> KeyStoreCheck,
    /** How long the wait lasts before each check. The last repeats. */
    private val retries: () -> List<Duration>,
    private val time: () -> TimeSource,
    private val recovered: () -> Unit,
) {
    private val lock = Any()

    /** The check under way. Guarded by [lock]. */
    private var running: Deferred<KeyStoreCheck>? = null

    /** The wait under way. Guarded by [lock]. */
    private var waiting: Job? = null

    /** When the last check ended, and what it answered. Guarded by [lock]. */
    private var last: Pair<TimeMark, KeyStoreCheck>? = null

    private val mutableChecking = MutableStateFlow(false)
    private val mutableChecked = MutableStateFlow(0L)

    /** Whether a check runs. */
    val checking: StateFlow<Boolean> = mutableChecking.asStateFlow()

    /** How many checks ended, counted once each has settled the wait. */
    val checked: StateFlow<Long> = mutableChecked.asStateFlow()

    /** Starts the wait, unless it is under way. */
    fun await() {
        val started = synchronized(lock) {
            if (waiting != null) return
            scope.launch(start = CoroutineStart.LAZY) { checkOnSchedule() }.also { waiting = it }
        }
        started.invokeOnCompletion { synchronized(lock) { if (waiting === started) waiting = null } }
        started.start()
    }

    /**
     * Checks the store, or joins the check under way. Within [REST] of the last check's end it asks nothing and
     * answers what that check did.
     */
    suspend fun checkAgain(): KeyStoreCheck {
        synchronized(lock) {
            val recent = last
            if (running == null && recent != null && recent.first.elapsedNow() < REST) return recent.second
        }
        return shared().await()
    }

    private suspend fun checkOnSchedule() {
        var asked = 0
        while (true) {
            val waits = retries()
            delay(waits[minOf(asked++, waits.lastIndex)])
            shared().await()
        }
    }

    private fun shared(): Deferred<KeyStoreCheck> {
        val started = synchronized(lock) {
            running?.let { return it }
            scope.async(start = CoroutineStart.LAZY) { settle(answer()) }.also {
                running = it
                mutableChecking.value = true
            }
        }
        started.invokeOnCompletion {
            synchronized(lock) {
                if (running === started) {
                    running = null
                    mutableChecking.value = false
                }
            }
            mutableChecked.update { it + 1 }
        }
        started.start()
        return started
    }

    /** What the store answers. One that fails in a way it should not could not say, so the wait goes on. */
    private suspend fun answer(): KeyStoreCheck = try {
        check()
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        KeyStoreCheck.Waiting(KeyStoreProblem.Unavailable)
    }

    private fun settle(answer: KeyStoreCheck): KeyStoreCheck {
        val ended = synchronized(lock) {
            last = time().markNow() to answer
            if (answer is KeyStoreCheck.Waiting) null else waiting.also { waiting = null }
        }
        if (ended != null) {
            ended.cancel()
            recovered()
        }
        return answer
    }

    private companion object {
        /** How long after a check ends another asked for answers what it did. */
        val REST = 2.seconds
    }
}
