package app.renkan.source

import app.renkan.activation.PackageTrial
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Whether the person waits for a call, or a download does. */
internal enum class SourcePriority { Foreground, Background }

/** What a source needs, read ahead of its turn. [start] runs in its turn, just before the source starts, and may refuse. */
internal fun interface SourcePreparation {
    suspend fun start(): SourceStart
}

/**
 * Keeps extension code apart in time, since a device runs all of it in one place. Whoever asks for
 * the source that runs shares it. Asking for another one, or for [alone], waits until those using
 * it are done and it ended. Requests in the foreground are served in the order they came, so a
 * source in constant use cannot hold up another one. A source nobody used for [idle] ends.
 *
 * Requests in the background give way to those in the foreground. They wait while one waits, and
 * wait for a source the foreground used until it ends. One for another source, or [alone], ends
 * background calls at once, and those see [SourcePreemptedException]. Nothing in the background
 * waits for a source or prepares one while deciding what runs next.
 */
class SourceSessions internal constructor(private val runner: SourceRunner, internal val scope: CoroutineScope, private val idle: Duration = 30.seconds) {

    /** Held while deciding what runs next, also while the foreground waits for what runs now. */
    private val gate = Mutex()

    /** Guards [running], who uses it, [starting] and [waitingInForeground]. Never held while suspending. */
    private val lock = Any()
    private var running: Session? = null
    private var starting: Start? = null

    /** Requests in the foreground that have no source yet, also [alone] while it runs. */
    private var waitingInForeground = 0

    /** Changes whenever what the background waits for may have changed. */
    private val changes = MutableStateFlow(0L)

    /** Requests in the background that wait for their turn. Guarded by [lock]. */
    private var waitingInBackground = 0
    private val backgroundWaits = MutableStateFlow(false)

    /** Whether a request in the background waits for its turn while the foreground or another source has the process. */
    internal val backgroundWaiting: StateFlow<Boolean> = backgroundWaits.asStateFlow()

    /** A source on its way, or one that ran for nobody until it ended. [session] is set once it runs, unless it became [unwanted] before, which cancels [starting]. */
    private class Start(val key: Any, val priority: SourcePriority) {
        var unwanted = false
        var starting: Job? = null

        /** Completed once it runs or nothing of it is left. */
        val settled = CompletableDeferred<Unit>()
        var session: Session? = null
    }

    internal class Session(val key: Any, val source: RunningSource, priority: SourcePriority, private val access: SourceAccess? = null) {
        val users = MutableStateFlow(1)
        var idling: Job? = null
        private val ending = Mutex()
        private var done = false

        /** Whether the foreground used it, which keeps it from the background until it ended. Guarded by the sessions' lock. */
        var servedForeground = priority == SourcePriority.Foreground

        /** Leases in the background, which end when the foreground needs another source. Guarded by the sessions' lock. */
        val background = mutableSetOf<Lease>()

        @Volatile
        var closed = false
            private set

        /** Also not once its requests are made as another account than it started as, which nobody shares. */
        val usable: Boolean get() = !closed && !source.ended && access?.current != false

        /** Lets nobody take it from now on. Whoever takes its key next ends it and starts another. */
        fun retire() {
            closed = true
        }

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
    internal inner class Lease internal constructor(private val session: Session, val priority: SourcePriority) : AutoCloseable {
        private var open = true
        private val preemption = mutableListOf<() -> Unit>()
        val source: RunningSource get() = session.source

        /** Whether the foreground needed the process for another source, which closed this. */
        @Volatile
        var preempted = false
            private set

        /**
         * Runs [request] of [source]. One in the background is cancelled once preempted, and then
         * throws [SourcePreemptedException] whatever it failed with.
         */
        suspend fun <T> call(request: suspend (RunningSource) -> T): T {
            if (priority == SourcePriority.Foreground) return request(source)
            if (preempted) throw SourcePreemptedException()
            // The scope ends only once the call did, so this holds whatever it answered by then.
            val answer = AtomicReference<Any?>()
            try {
                // A supervisor, so a failure of the call reaches the caller as itself and can be told apart.
                return supervisorScope {
                    val asking = async(start = CoroutineStart.LAZY) { request(source).also(answer::set) }
                    val cancelling = whenPreempted { asking.cancel() }
                    try {
                        asking.await()
                    } catch (failure: Throwable) {
                        ensureActive()
                        if (!preempted) throw failure
                        throw SourcePreemptedException(failure)
                    } finally {
                        cancelling.dispose()
                    }
                }
            } catch (failure: Throwable) {
                // The caller gets no answer, so nobody else closes it.
                closeQuietly(answer.get())
                throw failure
            }
        }

        /** Runs [action] once preempted, at once when that happened already, unless disposed of before. Used to close what is still arriving. */
        fun whenPreempted(action: () -> Unit): DisposableHandle {
            val now = synchronized(lock) { preempted.also { if (!it) preemption += action } }
            if (now) {
                action()
                return DisposableHandle {}
            }
            return DisposableHandle { synchronized(lock) { preemption.remove(action) } }
        }

        fun preempt() {
            val actions = synchronized(lock) {
                if (preempted || !open) return
                preempted = true
                preemption.toList().also { preemption.clear() }
            }
            try {
                actions.forEach { it() }
            } finally {
                close()
            }
        }

        override fun close(): Unit = synchronized(lock) {
            if (!open) return
            open = false
            session.background -= this
            session.users.update { it - 1 }
            if (session.users.value == 0 && running === session) {
                session.idling = scope.launch {
                    delay(idle)
                    gate.withLock { if (synchronized(lock) { running === session && session.users.value == 0 }) finish() }
                }
            }
            changed()
        }
    }

    /** Called while holding [lock]. */
    private fun changed() = changes.update { it + 1 }

    private fun closeQuietly(answer: Any?) {
        try {
            (answer as? AutoCloseable)?.close()
        } catch (_: Exception) {
            // Nobody reads it.
        }
    }

    /**
     * The source named by [key], started with what [prepare] returns unless it runs already. A
     * preparation is used once, for one turn, and prepared again when [end] met the source while it
     * started. The foreground prepares in its turn, and the background before it, so neither the
     * foreground nor [alone] waits for that. A preparation's [SourcePreparation.start] runs in the
     * turn and is cancelled when the source becomes unwanted meanwhile, also when the foreground needs
     * another one.
     *
     * @throws SourceFailure when it cannot start.
     */
    internal suspend fun acquire(key: Any, priority: SourcePriority, prepare: suspend () -> SourcePreparation): Lease = when (priority) {
        SourcePriority.Foreground -> inForeground(key) { gate.withLock { acquireInForeground(key, prepare) } }
        SourcePriority.Background -> acquireInBackground(key, prepare)
    }

    /** Called while holding [gate]. */
    private suspend fun acquireInForeground(key: Any, prepare: suspend () -> SourcePreparation): Lease {
        val asking = currentCoroutineContext()
        val shared = synchronized(lock) {
            running?.takeIf { it.key == key && it.usable }?.also { session ->
                // It may have been cancelled so that it does not ask the one that runs now.
                asking.ensureActive()
                session.idling?.cancel()
                session.users.update { it + 1 }
                session.servedForeground = true
            }
        }
        if (shared != null) return Lease(shared, SourcePriority.Foreground)
        finish()
        var session = start(key, SourcePriority.Foreground) { prepare().start() }
        while (session == null) session = start(key, SourcePriority.Foreground) { prepare().start() }
        return Lease(session, SourcePriority.Foreground)
    }

    /**
     * Runs [block] for the foreground, which [key] names the source of, or none for [alone]. Ends what
     * the background does with any other source first, and holds the background back meanwhile.
     */
    private suspend fun <T> inForeground(key: Any?, block: suspend () -> T): T {
        val (leases, attempt) = synchronized(lock) {
            waitingInForeground++
            changed()
            val other = running?.takeIf { it.key != key }?.background?.toList().orEmpty()
            other to starting?.takeIf { it.priority == SourcePriority.Background && it.key != key }?.also { it.unwanted = true }
        }
        try {
            leases.forEach { it.preempt() }
            attempt?.let { synchronized(lock) { it.starting } }?.cancel()
            return block()
        } finally {
            synchronized(lock) {
                waitingInForeground--
                changed()
            }
        }
    }

    private enum class Admission { Wait, Share, Replace }

    /** What the background may do about [key] now. Called while holding [lock]. */
    private fun admission(key: Any): Admission {
        if (waitingInForeground > 0) return Admission.Wait
        val session = running ?: return Admission.Replace
        return when {
            !session.usable -> Admission.Replace
            session.key == key -> Admission.Share
            session.users.value == 0 && !session.servedForeground -> Admission.Replace
            else -> Admission.Wait
        }
    }

    private suspend fun acquireInBackground(key: Any, prepare: suspend () -> SourcePreparation): Lease {
        while (true) {
            awaitAdmission(key)
            val preparation = if (synchronized(lock) { admission(key) } == Admission.Replace) prepare() else null
            gate.withLock { admitInBackground(key, preparation) }?.let { return it }
        }
    }

    /** Waits until the background may do something about [key], counted in [backgroundWaiting] meanwhile. */
    private suspend fun awaitAdmission(key: Any) {
        val waits = synchronized(lock) {
            (admission(key) == Admission.Wait).also { if (it) backgroundWaits.value = ++waitingInBackground > 0 }
        }
        if (!waits) return
        try {
            changes.first { synchronized(lock) { admission(key) } != Admission.Wait }
        } finally {
            synchronized(lock) { backgroundWaits.value = --waitingInBackground > 0 }
        }
    }

    /**
     * A lease of [key], started with [preparation] if it has to start, or null when the background has
     * to wait or prepare again. Called while holding [gate], which it holds only while nothing in use
     * has to end.
     */
    private suspend fun admitInBackground(key: Any, preparation: SourcePreparation?): Lease? {
        val asking = currentCoroutineContext()
        val admitted = synchronized(lock) {
            when (admission(key)) {
                Admission.Wait -> return null
                Admission.Share -> running!!.let { session ->
                    asking.ensureActive()
                    session.idling?.cancel()
                    session.users.update { it + 1 }
                    Lease(session, SourcePriority.Background).also { session.background += it }
                }
                Admission.Replace -> null
            }
        }
        if (admitted != null) return admitted
        if (preparation == null) return null
        // Nobody uses it, so this ends it without waiting.
        finish()
        val session = start(key, SourcePriority.Background, preparation::start) ?: return null
        val lease = Lease(session, SourcePriority.Background)
        val keep = synchronized(lock) { (waitingInForeground == 0).also { if (it) session.background += lease } }
        if (!keep) lease.close()
        return lease.takeIf { keep }
    }

    /**
     * Starts [key], or returns null once nothing of it is left when it became unwanted before it ran.
     * One in the background is unwanted from the start while the foreground waits, and returns null
     * also when it failed once unwanted. Called while holding [gate].
     */
    private suspend fun start(key: Any, priority: SourcePriority, start: suspend () -> SourceStart): Session? {
        var source: RunningSource? = null
        var access: SourceAccess? = null
        val attempt = Start(key, priority)
        synchronized(lock) {
            starting = attempt
            if (priority == SourcePriority.Background && waitingInForeground > 0) attempt.unwanted = true
        }
        try {
            try {
                if (attempt.unwanted) return null
                coroutineScope {
                    // Made ready in it, so whoever no longer wants the source need not wait for that either.
                    val job = async(start = CoroutineStart.LAZY) { source = runner.start(start().also { access = it.access }) }
                    synchronized(lock) {
                        attempt.starting = job
                        if (attempt.unwanted) job.cancel()
                    }
                    try {
                        job.await()
                    } catch (cancelled: CancellationException) {
                        ensureActive()
                        if (!synchronized(lock) { attempt.unwanted }) throw cancelled
                    }
                }
            } catch (failure: Throwable) {
                try {
                    withContext(NonCancellable) { source?.end() }
                } catch (teardown: Throwable) {
                    failure.addSuppressed(teardown)
                }
                if (priority == SourcePriority.Background && synchronized(lock) { attempt.unwanted }) {
                    currentCoroutineContext().ensureActive()
                    return null
                }
                throw failure
            }
            val session = synchronized(lock) {
                // Also when its requests are made as another account already, before it was found unwanted for that.
                source?.takeUnless { attempt.unwanted || access?.current == false }?.let { Session(key, it, priority, access) }?.also {
                    starting = null
                    running = it
                    attempt.session = it
                    changed()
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
    suspend fun <T> alone(block: suspend () -> T): T = inForeground(key = null) {
        gate.withLock {
            finish()
            block()
        }
    }

    /** [trial] that waits for running sources to end and keeps others from starting meanwhile. */
    fun apart(trial: PackageTrial): PackageTrial = PackageTrial { tried, runtime -> alone { trial.run(tried, runtime) } }

    /**
     * Lets nobody take what runs now any more if [unwanted] says so of its key, while what uses it goes on until the next
     * start ends it. What starts for such a key is ended once it started, before anything is asked of it, and another
     * starts in its place. Waits for nothing, so it can be called while holding a lock.
     */
    fun retire(unwanted: (Any) -> Boolean) {
        val stopping = synchronized(lock) {
            running?.takeIf { unwanted(it.key) }?.let {
                it.retire()
                changed()
            }
            starting?.takeIf { unwanted(it.key) }?.let {
                it.unwanted = true
                changed()
                it.starting
            }
        }
        // Not here, since what cancelling runs may wait for what the caller holds.
        stopping?.let { scope.launch { it.cancel() } }
    }

    /** Ends what runs or starts now if [unwanted] says so of its key, also while it is used, and returns once it ended. */
    suspend fun end(unwanted: suspend (Any) -> Boolean) {
        val (session, attempt) = synchronized(lock) { running to starting }
        try {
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
        } finally {
            synchronized(lock) { changed() }
        }
    }

    /**
     * Ends the source that runs if only the background used it, nobody uses it now, nothing starts and the
     * foreground waits for nothing, and returns whether it ended one. A source the foreground used stays until it
     * was idle for its time, as the person may soon use it again. Holds [gate], which whoever takes a source holds
     * too, so none can take it meanwhile.
     */
    suspend fun endIdle(): Boolean = gate.withLock {
        val idle = synchronized(lock) {
            running?.let { it.users.value == 0 && !it.servedForeground } == true && starting == null && waitingInForeground == 0
        }
        if (idle) finish()
        idle
    }

    /** Called while holding [gate]. */
    private suspend fun finish() {
        val session = synchronized(lock) { running } ?: return
        if (session.usable) session.users.first { it == 0 }
        try {
            session.end()
        } finally {
            synchronized(lock) {
                running = null
                changed()
            }
        }
    }
}
