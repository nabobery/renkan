package app.renkan.source

import app.renkan.activation.PackageTrial
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps extension code apart in time, since a device runs all of it in one place. Whoever asks for
 * the source that runs shares it. Asking for another one, or for [alone], waits until those using
 * it are done and it ended. Requests are served in the order they came, so a source in constant use
 * cannot hold up another one. A source nobody used for [idle] ends.
 */
class SourceSessions internal constructor(private val runner: SourceRunner, internal val scope: CoroutineScope, private val idle: Duration = 30.seconds) {

    /** Held while deciding what runs next, also while waiting for what runs now. */
    private val gate = Mutex()

    /** Guards [running], who uses it, and [starting]. Never held while suspending. */
    private val lock = Any()
    private var running: Session? = null
    private var starting: Start? = null

    /** A source on its way, or one that ran for nobody until it ended. [session] is set once it runs, unless it became [unwanted] before, which cancels [starting]. */
    private class Start(val key: Any) {
        var unwanted = false
        var starting: Job? = null

        /** Completed once it runs or nothing of it is left. */
        val settled = CompletableDeferred<Unit>()
        var session: Session? = null
    }

    internal class Session(val key: Any, val source: RunningSource) {
        val users = MutableStateFlow(1)
        var idling: Job? = null
        private val ending = Mutex()
        private var done = false

        @Volatile
        var closed = false
            private set

        val usable: Boolean get() = !closed && !source.ended

        suspend fun end() = withContext(NonCancellable) {
            closed = true
            ending.withLock {
                if (done) return@withLock
                // Told once, also when that fails.
                done = true
                source.end()
            }
        }
    }

    /** Use of a running [source] until it is closed, which may happen on any thread and more than once. */
    internal inner class Lease internal constructor(private val session: Session) : AutoCloseable {
        private var open = true
        val source: RunningSource get() = session.source

        override fun close(): Unit = synchronized(lock) {
            if (!open) return
            open = false
            session.users.update { it - 1 }
            if (session.users.value == 0 && running === session) {
                session.idling = scope.launch {
                    delay(idle)
                    gate.withLock { if (synchronized(lock) { running === session && session.users.value == 0 }) finish() }
                }
            }
        }
    }

    /**
     * The source named by [key], started with what [start] returns unless it runs already. [start]
     * is called just before, and again when [end] met the source while it started.
     *
     * @throws SourceFailure when it cannot start.
     */
    internal suspend fun acquire(key: Any, start: suspend () -> SourceStart): Lease = gate.withLock {
        val asking = currentCoroutineContext()
        val shared = synchronized(lock) {
            running?.takeIf { it.key == key && it.usable }?.also { session ->
                // It may have been cancelled so that it does not ask the one that runs now.
                asking.ensureActive()
                session.idling?.cancel()
                session.users.update { it + 1 }
            }
        }
        if (shared != null) return Lease(shared)
        finish()
        var session = start(key, start)
        while (session == null) session = start(key, start)
        Lease(session)
    }

    /** Starts [key], or returns null once nothing of it is left when it became unwanted before it ran. Called while holding [gate]. */
    private suspend fun start(key: Any, start: suspend () -> SourceStart): Session? {
        var source: RunningSource? = null
        val attempt = Start(key)
        synchronized(lock) { starting = attempt }
        try {
            try {
                val prepared = start()
                coroutineScope {
                    val job = launch(start = CoroutineStart.LAZY) { source = runner.start(prepared) }
                    synchronized(lock) {
                        attempt.starting = job
                        if (attempt.unwanted) job.cancel()
                    }
                    job.join()
                }
            } catch (failure: Throwable) {
                try {
                    withContext(NonCancellable) { source?.end() }
                } catch (teardown: Throwable) {
                    failure.addSuppressed(teardown)
                }
                throw failure
            }
            val session = synchronized(lock) {
                source?.takeUnless { attempt.unwanted }?.let { Session(key, it) }?.also {
                    starting = null
                    running = it
                    attempt.session = it
                }
            }
            if (session == null) withContext(NonCancellable) { source?.end() }
            return session
        } finally {
            // Only now, so whoever ends it meanwhile waits until nothing of it is left.
            synchronized(lock) { starting = null }
            attempt.settled.complete(Unit)
        }
    }

    /** Runs [block] while no source runs or starts. */
    suspend fun <T> alone(block: suspend () -> T): T = gate.withLock {
        finish()
        block()
    }

    /** [trial] that waits for running sources to end and keeps others from starting meanwhile. */
    fun apart(trial: PackageTrial): PackageTrial = PackageTrial { tried, runtime -> alone { trial.run(tried, runtime) } }

    /** Ends what runs or starts now if [unwanted] says so of its key, also while it is used, and returns once it ended. */
    suspend fun end(unwanted: suspend (Any) -> Boolean) {
        val (session, attempt) = synchronized(lock) { running to starting }
        if (session != null && unwanted(session.key)) session.end()
        if (attempt != null && unwanted(attempt.key)) {
            val (job, started) = synchronized(lock) {
                attempt.unwanted = true
                attempt.starting to attempt.session
            }
            started?.end()
            if (job != null) {
                job.cancel()
                attempt.settled.await()
            }
        }
    }

    /** Called while holding [gate]. */
    private suspend fun finish() {
        val session = synchronized(lock) { running } ?: return
        if (session.usable) session.users.first { it == 0 }
        try {
            session.end()
        } finally {
            synchronized(lock) { running = null }
        }
    }
}
