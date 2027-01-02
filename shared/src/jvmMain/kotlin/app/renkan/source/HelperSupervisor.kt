package app.renkan.source

import app.renkan.activation.VerifiedJar
import app.renkan.catalog.SourceId
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long a helper may take. [connect] runs from the moment its process has started to its hello: the
 * launch itself blocks in the system, which bounds it, and no coroutine can stop it. [call] runs from
 * asking to the end of an answer, image bodies included, [trial] from asking for a trial to the end of its
 * answer, [gracefulEnd] from asking it to end to the end of all it sent and its exit, [exitConfirm] from ending it without asking
 * to the system saying it is gone, and [verdict] from then to its adapter's [HelperVerdict], which on
 * Windows comes once the launcher checked the job and removed the helper's profile.
 */
internal data class HelperLimits(
    val connect: Duration = 30.seconds,
    val call: Duration = 90.seconds,
    val trial: Duration = 30.seconds,
    val gracefulEnd: Duration = 2.seconds,
    val exitConfirm: Duration = 5.seconds,
    val verdict: Duration = 30.seconds,
)

/** A helper took longer than one of [HelperLimits] allows, which the supervisor ended it for. */
internal class HelperDeadlineException(message: String) : HelperProtocolException(message)

/**
 * Runs one desktop helper at a time. Each start is an epoch with its own process and connection,
 * which are never used again once it ends. A timeout, a broken protocol or [HelperEpoch.invalidate]
 * ends the epoch, closes both ends, ends the process without asking it and waits for the system to
 * say it is gone. If the system never does, no helper starts again, so code that may still run never
 * has a second process beside it. Once it is gone the epoch waits, for at most [HelperLimits.verdict],
 * for what the adapter's trusted side concluded, and the next start waits for that, so a launcher that
 * is still checking and cleaning up never meets the next one.
 *
 * Its watchdog runs apart from whoever calls, and holds none of their locks.
 */
internal class HelperSupervisor(private val launcher: HelperLauncher, private val limits: HelperLimits = HelperLimits()) {
    /**
     * Its own threads, which no caller blocked in a read or a write can take, so the watchdog and
     * ending a helper still run when every shared IO thread is busy.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val lock = Any()
    private var epochs = 0L
    private var current: HelperEpoch? = null
    private var unconfirmed: Long? = null

    /** The process ID of a helper whose end the system did not confirm, after which none starts. */
    val unconfirmedHelper: Long? get() = synchronized(lock) { unconfirmed }

    /** Starts a helper and waits for its hello. Throws [SourceFailure] with [SourceProblem.Unavailable] when none can run. */
    suspend fun start(): DesktopGuest {
        synchronized(lock) { current }?.let { previous ->
            check(!previous.valid) { "A helper is still running." }
            withContext(NonCancellable) { previous.finished.await() }
        }
        val epoch = synchronized(lock) {
            unconfirmed?.let { throw SourceFailure(SourceProblem.Unavailable, "An earlier helper may still be running.") }
            check(current == null) { "A helper is still running." }
            val process = try {
                launcher.start()
            } catch (failure: IOException) {
                throw SourceFailure(SourceProblem.Unavailable, cause = failure)
            }
            HelperEpoch(++epochs, process).also { current = it }
        }
        // Only now is the epoch whole, and able to hear that its connection was lost.
        epoch.connection.start()
        val cause = try {
            withTimeoutOrNull(limits.connect) { epoch.connection.awaitHello() }?.let { return DesktopGuest(epoch) }
            HelperDeadlineException("The helper did not say hello within ${limits.connect}.")
        } catch (failure: IOException) {
            failure
        } catch (failure: CancellationException) {
            epoch.invalidate(IOException("Nobody waits for the helper any more."))
            throw failure
        }
        epoch.invalidate(cause)
        withContext(NonCancellable) { epoch.finished.await() }
        throw SourceFailure(SourceProblem.Unavailable, "The helper did not start.", cause)
    }

    /** One start of a helper. */
    inner class HelperEpoch internal constructor(val number: Long, private val process: HelperProcess) {
        /** The watchdog of each call whose answer has not ended. */
        private val watchers = ConcurrentHashMap<Int, Job>()

        val connection = HelperConnection(process.input, process.output, lost = ::lost, answered = ::answered)
        val pid: Long get() = process.pid

        /** Completes once the epoch ended, with whether the system confirmed the process is gone. */
        val exited = CompletableDeferred<Boolean>()

        /** Completes after [exited], with what the adapter's trusted side concluded, or [HelperVerdict.NONE]. */
        val finished = CompletableDeferred<HelperVerdict>()

        /** Completes once the answer on stream 0 ended and all its code was written, or fails with why the epoch ended first. */
        val answeredWhole = CompletableDeferred<Unit>()

        /**
         * How the reader of what the helper sent stopped when the supervisor asked the helper to end, before it ended
         * the connection. Null when the epoch ended without asking, so nothing shows every frame was judged.
         */
        @Volatile
        var drained: HelperDrain? = null
            private set

        /** The first break of the protocol the connection heard, also one heard while the epoch was ending. */
        @Volatile
        var broken: HelperProtocolException? = null
            private set

        @Volatile
        var valid = true
            private set

        /** Why the epoch ended, which the first to end it decides. */
        @Volatile
        var cause: IOException? = null
            private set

        private val ending = AtomicBoolean(false)
        private val watching = Job(scope.coroutineContext[Job])

        private fun lost(cause: IOException) {
            if (cause is HelperProtocolException && broken == null) broken = cause
            invalidate(cause)
        }

        private fun answered(number: Int) {
            watchers[number]?.cancel()
            if (number == 0) answeredWhole.complete(Unit)
        }

        /** Ends this epoch without asking the helper. Calling it again, or after [end], does nothing more. */
        fun invalidate(cause: IOException) {
            if (ending.compareAndSet(false, true)) beginEnding(cause) { tearDown(graceful = false, cause) }
        }

        /** Asks the helper to end, ends it if it does not, and returns once its end is confirmed or cannot be. */
        suspend fun end(): Boolean {
            if (ending.compareAndSet(false, true)) {
                val cause = IOException("The helper was ended.")
                beginEnding(cause) { tearDown(graceful = true, cause) }
            }
            return withContext(NonCancellable) { exited.await() }
        }

        /** Records [cause] before anything can see the epoch ended, so whoever wakes for its end learns why. */
        private fun beginEnding(cause: IOException, tearDown: () -> Unit) {
            this.cause = cause
            valid = false
            answeredWhole.completeExceptionally(cause)
            scope.launch { tearDown() }
        }

        /** Ends the epoch if call [number] has no whole answer within [HelperLimits.call], or a trial on stream 0 within [HelperLimits.trial]. */
        fun watch(number: Int, trial: Boolean = false) {
            val limit = if (trial) limits.trial else limits.call
            val watcher = scope.launch(watching) {
                delay(limit)
                if (!connection.answering(number)) return@launch
                invalidate(HelperDeadlineException(if (trial) "The trial had no whole answer within $limit." else "Call $number had no whole answer within $limit."))
            }
            watchers[number] = watcher
            watcher.invokeOnCompletion { watchers.remove(number, watcher) }
            // Its answer may have ended before there was a watchdog to cancel.
            if (!connection.answering(number)) watcher.cancel()
        }

        /** The watchdog of call [number], while its answer has not ended. */
        fun watcher(number: Int): Job? = watchers[number]

        /** Blocks for at most [HelperLimits.gracefulEnd], [HelperLimits.exitConfirm] and [HelperLimits.verdict]. */
        private fun tearDown(graceful: Boolean, cause: IOException) {
            watching.cancel()
            if (graceful) {
                val deadline = TimeSource.Monotonic.markNow() + limits.gracefulEnd
                connection.closeGracefully()
                // Every frame the helper sent is judged before the connection ends, which stops the reader judging any.
                drained = connection.awaitDrained(limits.gracefulEnd)
                runCatching { process.awaitExit((-deadline.elapsedNow()).coerceAtLeast(Duration.ZERO)) }
            }
            connection.shutdown(cause)
            closeEnds()
            // An adapter that fails to end or wait for its process leaves its end unconfirmed.
            val confirmed = runCatching {
                process.killTree()
                process.awaitExit(limits.exitConfirm)
            }.getOrDefault(false)
            synchronized(lock) {
                if (!confirmed) unconfirmed = process.pid
            }
            exited.complete(confirmed)
            // Nothing vouches for a helper whose end the system did not confirm.
            val verdict = if (confirmed) runCatching { process.awaitVerdict(limits.verdict) }.getOrDefault(HelperVerdict.NONE) else HelperVerdict.NONE
            synchronized(lock) {
                if (current === this) current = null
            }
            finished.complete(verdict)
        }

        private fun closeEnds() {
            // Closing waits for a write the pipe holds up, which only ending the process releases.
            thread(isDaemon = true, name = "Renkan helper ends") {
                runCatching { process.output.close() }
                runCatching { process.input.close() }
            }
        }
    }
}

/** The parent side of one helper epoch, for a [SourceRelay]. Once its epoch ended, nothing reaches any helper through it. */
internal class DesktopGuest(private val epoch: HelperSupervisor.HelperEpoch) : SourceGuest {
    val epochNumber: Long get() = epoch.number
    val pid: Long get() = epoch.pid
    val usage: HelperUsage get() = epoch.connection.usage

    override val died: Boolean get() = !epoch.valid

    /** Why its epoch ended, or null while it runs. */
    val endedBecause: IOException? get() = epoch.cause

    /** The first break of the protocol its connection heard, also while the epoch was ending, or null. */
    val brokenBy: HelperProtocolException? get() = epoch.broken

    /** How the reader of what the helper sent stopped once [end] asked it to end, or null when nothing asked. */
    val drained: HelperDrain? get() = epoch.drained

    /** The watchdog of call [number], while its answer has not ended. */
    fun watcher(number: Int): Job? = epoch.watcher(number)

    /**
     * Tries the version whose [code] this is, the snapshot [app.renkan.activation.JarPackageInspector.snapshot] checked just now. Its
     * entry classes start without any network, and what they created comes on the line returned as a
     * [app.renkan.activation.TrialAnswer]. The epoch ends unless that answer ends within [HelperLimits.trial]. Throws
     * [SourceFailure] with [SourceProblem.TooLarge] when its reader would refuse the code.
     */
    fun trial(code: VerifiedJar): SourceLine {
        ensureValid()
        val stream = code.forHelper() ?: throw SourceFailure(SourceProblem.TooLarge, "The extension's code is larger than a helper accepts.")
        return epoch.connection.trial(stream).also { epoch.watch(0, trial = true) }
    }

    /**
     * Starts the source with [code], whose fetches go to [relay]. Its outcome comes on the line returned.
     * The code is the snapshot [app.renkan.activation.JarPackageInspector.snapshot] checked just now, and it reaches the helper
     * only as frames: no path, directory or class path leaves Renkan. Throws [SourceFailure] with
     * [SourceProblem.TooLarge] when its reader would refuse the code.
     */
    fun open(sourceId: SourceId, settings: Map<String, String>, code: VerifiedJar, relay: SourceRelay): SourceLine {
        ensureValid()
        val stream = code.forHelper() ?: throw SourceFailure(SourceProblem.TooLarge, "The extension's code is larger than a helper accepts.")
        val fetches = object : HelperFetches {
            override fun fetch(number: Int, request: ByteArray, line: SourceLine) = relay.fetch(number, request, line)
            override fun abort(number: Int) = relay.abort(number)
        }
        return epoch.connection.open(sourceId, settings, stream, fetches).also { epoch.watch(0) }
    }

    override fun call(number: Int, kind: SourceCall, argument: ByteArray): SourceLine {
        ensureValid()
        return epoch.connection.call(number, kind, argument).also { epoch.watch(number) }
    }

    override fun cancel(number: Int) = epoch.connection.cancel(number)

    override suspend fun end() {
        epoch.end()
    }

    /** Waits for the epoch to end, however it does, and returns whether the system confirmed the helper is gone. */
    suspend fun awaitExit(): Boolean = epoch.exited.await()

    /**
     * Returns once the answer on stream 0, to a trial or an open, ended and all the code behind it was written.
     * Throws [IOException] with why the epoch ended first.
     */
    suspend fun awaitAnsweredWhole() = epoch.answeredWhole.await()

    /** Waits for the epoch to end and returns what the adapter's trusted side concluded of the helper. */
    suspend fun awaitVerdict(): HelperVerdict = epoch.finished.await()

    private fun ensureValid() {
        if (!epoch.valid) throw SourceFailure(SourceProblem.Failed, "The extension has ended.")
    }
}

/** The frames that carry this snapshot to a helper, in its order, or null when a helper would refuse it. */
internal fun VerifiedJar.forHelper(): HelperCodeStream? =
    HelperCodeStream.of(digest, entryClasses, entries.map { entry -> HelperCodeEntry(entry.name, entry.size, entry::bytes) })
