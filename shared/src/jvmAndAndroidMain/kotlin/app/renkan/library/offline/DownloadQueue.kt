package app.renkan.library.offline

import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.downloads.NetworkPolicy
import app.renkan.library.downloads.pick
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.DownloadSource
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What the queue does now. [running] is the request being downloaded, [stopped] why nothing runs, if so, and
 * [waitingForTurn] whether the running download waits for its source's turn. [hold] says which network rule or
 * device pause prevents a download.
 */
data class DownloadQueueState(
    val running: DownloadRequestId? = null,
    val stopped: DownloadQueueStop? = null,
    val waitingForTurn: Boolean = false,
    val hold: DownloadHold? = null,
)

/**
 * How many attempts a request gets, and how long the queue waits after each failed one but the last. Starting values,
 * not measured against real sources.
 */
data class RequestTries(val attempts: Int = 4, val waits: List<Duration> = listOf(1.minutes, 5.minutes, 30.minutes)) {
    init {
        require(attempts >= 1 && waits.size >= attempts - 1 && waits.none { it.isNegative() })
    }
}

/**
 * Runs the stored download requests through [downloader], one chapter at a time, while [visible] lets it run.
 * Make one per process and [start] it once. Every change of a request names its ID and the state it was seen in, so a
 * result that arrives late changes nothing (ADR 0030).
 *
 * A source that refuses for now makes its request wait and holds its other requests back until [DownloadSource.sourceChanges]
 * counts a change, after which every wait but [DownloadWait.AccountChanged] is queued again. A download goes on only as
 * the account its copy's pages were kept as: one whose source has another waits on [DownloadWait.AccountChanged] before
 * it asks for a page, until the person's own [resume] or [enqueue] confirms the account they were shown.
 *
 * A full or failing device stops the whole queue until a copy is deleted or the app is shown again, and so does an outcome
 * the library could not store, which is stored again before anything else starts.
 */
class DownloadQueue(
    private val library: LibraryDatabase,
    private val source: DownloadSource,
    private val downloader: ChapterDownloader,
    private val store: OfflineStore,
    private val visible: StateFlow<Boolean>,
    private val network: CurrentNetwork,
    private val tries: RequestTries = RequestTries(),
    private val now: () -> Instant = Clock.System::now,
    private val onRunnableAgain: (suspend () -> Unit)? = null,
    private val wait: suspend (Duration) -> Unit = { delay(it) },
) {
    internal data class Idle(
        val check: Int,
        val hold: DownloadHold? = null,
        val retryDue: Boolean = false,
        val stopped: DownloadQueueStop? = null,
    )

    private val checks = AtomicInteger()
    private val idle = MutableStateFlow(Idle(0))

    /** Wait for a fresh check that no chapter can run, including after the current one ends. */
    internal suspend fun awaitIdle(): Idle {
        val first = checkIdle()
        if (first.hold != DownloadHold.UnknownNetwork) return first
        // On a cold start the queue can check before Android reports its default network.
        withTimeoutOrNull(3_000) { network.awaitInitialReport() } ?: return first
        return checkIdle()
    }

    private suspend fun checkIdle(): Idle {
        val check = checks.incrementAndGet()
        wake()
        return idle.first { it.check >= check }
    }

    private val mutableState = MutableStateFlow(DownloadQueueState())
    val state: StateFlow<DownloadQueueState> = mutableState.asStateFlow()

    /** How often the queue looked for the next request, so tests can tell it does not spin. */
    internal val picks = AtomicInteger()

    /** Runs each time the queue may start a download, before it reads which one, so tests can change something then. */
    internal var beforePick: () -> Unit = {}

    /** Lets tests change a request after selection and before registration. */
    internal var afterPick: suspend (DownloadRequest) -> Unit = {}

    /** Last network checked by the collector, so tests can wait for an allowed change. */
    internal val observedNetwork = MutableStateFlow<NetworkKind?>(null)

    /** Runs once an attempt ended with an outcome, before the queue stores it, so tests can change something then. */
    internal var beforeRecord: suspend () -> Unit = {}

    /** How often the queue saw the app hidden, so tests can show it again only once it did. */
    internal val hides = MutableStateFlow(0)

    /** A pick begun before a hold or settings change must not open its source afterwards. */
    private var pickVersion = 0

    /** Call after committing a change to the device or title download settings. */
    suspend fun settingsChanged() {
        val current = synchronized(lock) {
            pickVersion++
            attempt
        }
        try {
            if (current == null) return
            val stop = library.read { reader ->
                val paused = reader.settings[DeviceSetting.DownloadsPaused]
                val strict = reader.requiresUnmetered(current.request)
                // Publish in the order the library read the settings, even when two changes overlap.
                synchronized(lock) {
                    current.unmeteredOnly = strict
                    current.paused = paused
                    current.held(network.kind.value)
                }
            }
            if (stop) current.job.cancel()
        } catch (failure: Exception) {
            current?.job?.cancel()
            if (failure is CancellationException) throw failure
        } finally {
            wake()
        }
    }

    private val wakes = Channel<Unit>(Channel.CONFLATED)

    /** Guards [started], [attempt], [holds], [pickVersion], [unsaved] and [heardWaiting]. Never held across a suspension. */
    private val lock = Any()
    private var started = false
    private var attempt: Attempt? = null

    /** Callers of [holding] under way, while which no attempt starts. */
    private var holds = 0

    /** What the library refused to store, which is stored again before anything else starts. */
    private var unsaved: Unsaved? = null

    /**
     * What the queue last heard from [DownloadSource.waitingForTurn], which [state] shows for the running download. Its
     * collector hears only of a change from that, so a turn won and lost in between leaves it as it was.
     */
    private var heardWaiting = false

    // Touched only by the loop.
    private val blocked = HashSet<SourceInstanceId>()

    @Volatile private var sourcesChanged = true

    /** How often something asked a queue stopped for its device to check the device again. */
    private val rechecks = AtomicInteger()

    /** The [rechecks] a check of the device, or a stop for it, has answered. Touched only by the loop. */
    private var rechecked = 0

    /** [ended] completes once the attempt is over and no longer shown as running. */
    private class Attempt(val request: DownloadRequest, val job: Job, var unmeteredOnly: Boolean) {
        val ended = CompletableDeferred<Unit>()
        var paused = false

        fun held(kind: NetworkKind) = NetworkPolicy.hold(kind, unmeteredOnly, titleOnlyUnmetered = false, paused) != null
    }

    private data class AttemptResult(val group: SourceInstanceId?, val outcome: ChapterDownloadResult)

    private data class Pick(
        val request: DownloadRequest? = null,
        val unmeteredOnly: Boolean = true,
        val hold: DownloadHold? = null,
        val due: Instant? = null,
    )

    /**
     * A write the library refused. One that stores the outcome of an attempt of [request] stores nothing once [dropped],
     * which a resume of the request sets in the write that resumes it.
     */
    private class Unsaved(val request: DownloadRequestId?, val write: suspend (Unsaved) -> Unit) {
        @Volatile var dropped = false
    }

    /** An attempt that [admit] ended, with what to record of it, if anything. */
    private class AttemptEnded(val result: ChapterDownloadResult?) : Exception(null, null, false, false)

    /**
     * Starts the queue in [scope]. It runs until [scope] ends.
     *
     * @throws IllegalStateException when it was started before.
     */
    fun start(scope: CoroutineScope): Job {
        synchronized(lock) {
            check(!started) { "The download queue runs once per process." }
            started = true
        }
        store.withDownloadStopped = ::stopping
        return scope.launch { run() }
    }

    /** Lets the waiting requests go again, after a source changed. */
    internal fun sourcesHaveChanged() {
        sourcesChanged = true
        wake()
    }

    /** Call each time the app comes to the foreground: a queue stopped for its device checks the device again. */
    fun shown() = recheckStorage()

    private fun recheckStorage() {
        rechecks.incrementAndGet()
        wake()
    }

    /** Looks for a request to download, after one was asked for or resumed. */
    fun wake() {
        wakes.trySend(Unit)
    }

    /**
     * Queues a paused or waiting request again. For one waiting on [DownloadWait.AccountChanged] this is the person's
     * confirmation that it may go on as the account [shown], which they were shown as the source's.
     *
     * @throws AccountChangedException when the source has another account than [shown] now. Nothing changed.
     * @throws IllegalArgumentException when confirming without [shown].
     */
    suspend fun resume(id: DownloadRequestId, expected: DownloadStatus, shown: AccountToken? = null): Boolean = holding({ it.id == id }) {
        // An outcome of an earlier attempt would otherwise land on the resumed request, which has its ID and state again.
        val earlier = synchronized(lock) { unsaved?.takeIf { it.request == id } }
        if (expected != DownloadStatus.Waiting(DownloadWait.AccountChanged)) {
            return@holding library.write { writer -> writer.downloads.resume(id, expected).also { if (it) earlier?.dropped = true } }
        }
        requireNotNull(shown) { "Only the account the person was shown is confirmed." }
        val chapter = library.read { it.downloads.request(id) }?.chapterId ?: return@holding false
        val group = source.group(chapter) ?: return@holding false
        source.asAccount(group, shown) { writer ->
            writer.downloads.confirm(id, AccountConfirmation(group, shown)).also { if (it) earlier?.dropped = true }
        }
    }

    /**
     * Asks for the person's [chapters] of [source], as [DownloadRequestsWriter.enqueue] does, and lets them go on as the
     * account [shown], which they were shown as the source's. Like [resume], it first ends an attempt of these chapters.
     *
     * @throws AccountChangedException when the source has another account than [shown] now. Nothing was stored.
     */
    suspend fun enqueue(source: SourceInstanceId, shown: AccountToken, chapters: List<ChapterId>): List<DownloadRequest> {
        val asked = chapters.toSet()
        return requestAs(source, shown, asked) { asked.toList() }
    }

    suspend fun enqueueNext(source: SourceInstanceId, shown: AccountToken, edition: EditionId, count: Int): List<DownloadRequest> =
        enqueue(AccountConfirmation(source, shown), ChapterChoice.Next(edition, count), count)

    /** Picks again in the account-checked write, up to the number the person confirmed. */
    suspend fun enqueue(confirmed: AccountConfirmation, choice: ChapterChoice, shownCount: Int): List<DownloadRequest> {
        require(shownCount >= 0)
        val existing = when (choice) {
            is ChapterChoice.Next -> emptySet()
            is ChapterChoice.Selected -> choice.chapters.toSet()
        }
        return requestAs(confirmed.source, confirmed.token, existing) { reader ->
            choice.pick(reader, confirmed.source).take(shownCount)
        }
    }

    private suspend fun requestAs(
        source: SourceInstanceId,
        shown: AccountToken,
        existing: Set<ChapterId>,
        choose: (LibraryReader) -> List<ChapterId>,
    ): List<DownloadRequest> = holding({ it.chapterId in existing }) {
        val earlier = synchronized(lock) { unsaved }
        this.source.asAccount(source, shown) { writer ->
            val chapters = choose(writer)
            val waiting = earlier?.request?.let(writer.downloads::request)
                ?.takeIf { it.status == DownloadStatus.Waiting(DownloadWait.AccountChanged) }
            writer.downloads.enqueue(chapters, DownloadOrigin.Person, now(), AccountConfirmation(source, shown)).also { requests ->
                if (earlier != null && waiting != null && requests.any { it.id == waiting.id && it.status is DownloadStatus.Queued }) earlier.dropped = true
            }
        }
    }

    suspend fun pause(id: DownloadRequestId, expected: DownloadState): Boolean = holding({ it.id == id && it.status.state == expected }) {
        val earlier = synchronized(lock) { unsaved?.takeIf { it.request == id } }
        library.write { writer -> writer.downloads.pause(id, expected).also { if (it) earlier?.dropped = true } }
    }

    suspend fun pauseAll(): Int = holding({ true }) {
        val earlier = synchronized(lock) { unsaved }
        library.write { writer ->
            val pausable = earlier?.request?.let(writer.downloads::request)?.takeIf {
                it.status is DownloadStatus.Queued || it.status is DownloadStatus.Waiting
            }
            writer.downloads.pauseAll().also {
                if (earlier != null && pausable != null && writer.downloads.request(pausable.id)?.status == DownloadStatus.Paused(DownloadPause.ByPerson)) {
                    earlier.dropped = true
                }
            }
        }
    }

    suspend fun resumeAll(): Int = holding({ false }) {
        val earlier = synchronized(lock) { unsaved }
        library.write { writer ->
            val paused = earlier?.request?.let(writer.downloads::request)
                ?.takeIf { it.status == DownloadStatus.Paused(DownloadPause.ByPerson) }
            writer.downloads.resumeAll().also {
                if (earlier != null && paused != null && writer.downloads.request(paused.id)?.status is DownloadStatus.Queued) earlier.dropped = true
            }
        }
    }

    suspend fun retry(id: DownloadRequestId): Boolean = holding({ it.id == id }) {
        val earlier = synchronized(lock) { unsaved?.takeIf { it.request == id } }
        library.write { writer -> writer.downloads.retry(id, DownloadState.Failed).also { if (it) earlier?.dropped = true } }
    }

    suspend fun moveTo(id: DownloadRequestId, expected: DownloadState, position: Int): Boolean =
        library.write { it.downloads.moveTo(id, expected, position) }.also { if (it) wake() }

    /** Ends the request's download if it runs, then deletes the request. Its kept pages stay. */
    suspend fun cancel(id: DownloadRequestId, expected: DownloadState): Boolean =
        holding({ it.id == id }) { library.write { it.downloads.cancel(id, expected) } }

    /**
     * Runs [block] once no download of [chapterId] runs, and starts no download meanwhile. Use it to delete a copy,
     * since that waits for the copy's lease.
     */
    suspend fun <T> stopping(chapterId: ChapterId, block: suspend () -> T): T = holding({ it.chapterId == chapterId }) { block() }

    /** Ends a running download of [editionId]'s chapters, after the edition was removed and its requests paused. */
    suspend fun editionRemoved(editionId: EditionId) {
        val chapters = library.read { reader -> reader.chapters(editionId).mapTo(HashSet()) { it.id } }
        holding({ it.chapterId in chapters }) {}
    }

    /**
     * Ends the running attempt when [ends] says so, and runs [block] once it ended. No attempt starts meanwhile: one
     * about to start sees the hold and ends at once.
     */
    private suspend fun <T> holding(ends: (DownloadRequest) -> Boolean, block: suspend () -> T): T {
        val running = synchronized(lock) {
            holds++
            pickVersion++
            attempt?.takeIf { ends(it.request) }
        }
        try {
            if (running != null) {
                running.job.cancel()
                running.ended.await()
            }
            return block()
        } finally {
            synchronized(lock) { holds-- }
            wake()
        }
    }

    private suspend fun run() = coroutineScope {
        launch {
            network.kind.collect { kind ->
                val stop = synchronized(lock) { attempt?.takeIf { it.held(kind) } }
                stop?.job?.cancel()
                observedNetwork.value = kind
                wake()
            }
        }
        launch { source.sourceChanges.drop(1).collect { sourcesHaveChanged() } }
        launch { store.changes.drop(1).collect { recheckStorage() } }
        launch {
            visible.collect { shown ->
                if (shown) {
                    recheckStorage()
                } else {
                    synchronized(lock) { attempt }?.job?.cancel()
                    hides.update { it + 1 }
                }
            }
        }
        launch {
            source.waitingForTurn.collect { waiting ->
                synchronized(lock) {
                    heardWaiting = waiting
                    mutableState.update { it.copy(waitingForTurn = waiting && it.running != null) }
                }
            }
        }
        while (true) {
            // What a wake asked for until now is what the checks and the pick below read; a later one wakes the next turn.
            while (wakes.tryReceive().isSuccess) continue
            val check = checks.get()
            val version = synchronized(lock) { if (holds > 0) null else pickVersion }
            if (version == null || !ready()) {
                if (version != null) idle.value = Idle(check, stopped = state.value.stopped)
                wakes.receive()
                continue
            }
            // Recovery can request a job while hidden. Only a visible app or a running job may pick a chapter.
            if (!visible.value) {
                wakes.receive()
                continue
            }
            beforePick()
            picks.incrementAndGet()
            val next = try {
                val at = now()
                library.read { reader -> reader.pick(at, network.kind.value) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                stopUnsaved { library.read { } }
                idle.value = Idle(check, stopped = state.value.stopped)
                wakes.receive()
                continue
            }
            mutableState.update { it.copy(hold = next.hold) }
            if (next.request == null) idle.value = Idle(check, next.hold, next.due != null)
            when {
                next.request != null -> {
                    download(next.request, next.unmeteredOnly, version)
                    // A stopped queue checks again only once something may have changed.
                    if (state.value.stopped != null) {
                        idle.value = Idle(check, stopped = state.value.stopped)
                        wakes.receive()
                    }
                }
                next.due != null -> (next.due - now()).let { if (it.isPositive()) awaitWake(it) }
                else -> wakes.receive()
            }
        }
    }

    private fun LibraryReader.pick(at: Instant, kind: NetworkKind): Pick {
        val unmetered = settings[DeviceSetting.UnmeteredOnly]
        val paused = settings[DeviceSetting.DownloadsPaused]
        val hold = NetworkPolicy.hold(kind, unmetered, titleOnlyUnmetered = false, paused)
        if (hold != null) return Pick(hold = hold)
        val metered = kind == NetworkKind.Metered
        val request = downloads.next(at, blocked, metered)
        if (request == null) {
            val strict = metered && downloads.next(at, blocked) != null
            return Pick(hold = if (strict) DownloadHold.MeteredForTitle else null, due = nextDue(at))
        }
        return Pick(request, requiresUnmetered(request, unmetered))
    }

    private fun LibraryReader.requiresUnmetered(request: DownloadRequest, device: Boolean = settings[DeviceSetting.UnmeteredOnly]) =
        device || settings.onlyUnmetered(checkNotNull(chapterEdition(request.chapterId)))

    /** When the first request that waits for its next attempt [after] may be tried, or null when none does. */
    private fun LibraryReader.nextDue(after: Instant): Instant? =
        downloads.requests().mapNotNull { (it.status as? DownloadStatus.Queued)?.nextAttemptAt?.takeIf { at -> at > after } }.minOrNull()

    private suspend fun awaitWake(delay: Duration) = coroutineScope {
        val timer = launch { wait(delay); wake() }
        try {
            wakes.receive()
        } finally {
            timer.cancel()
        }
    }

    /** Whether the queue may start a download: what could not be stored is stored, and the device has room. */
    private suspend fun ready(): Boolean {
        synchronized(lock) { unsaved }?.let { pending ->
            if (!saved { pending.write(pending) }) return false
            synchronized(lock) { if (unsaved === pending) unsaved = null }
        }
        var resumed = false
        if (sourcesChanged) {
            sourcesChanged = false
            blocked.clear()
            if (!saved { resumed = library.write { it.downloads.resumeWaiting() } > 0 }) {
                sourcesChanged = true
                return false
            }
        }
        when (state.value.stopped) {
            null, DownloadQueueStop.StatusNotSaved -> {}
            DownloadQueueStop.StorageFull, DownloadQueueStop.StorageUnavailable -> {
                val asked = rechecks.get()
                if (asked == rechecked) return false
                rechecked = asked
                if (!store.hasRoom()) return false
                resumed = true
            }
        }
        mutableState.update { it.copy(stopped = null) }
        if (resumed) signalRunnableWork()
        return true
    }

    private suspend fun signalRunnableWork() {
        val schedule = onRunnableAgain ?: return
        try {
            schedule()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // The foreground queue can continue even if scheduling failed.
        }
    }

    /** Runs [write], and stops the queue when the library refused it. */
    private suspend fun saved(write: suspend () -> Unit): Boolean = try {
        write()
        true
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        mutableState.update { it.copy(stopped = DownloadQueueStop.StatusNotSaved, hold = null) }
        false
    }

    /** Stops the queue until [check] succeeds. */
    private fun stopUnsaved(check: suspend () -> Unit) {
        synchronized(lock) { unsaved = Unsaved(null) { check() } }
        mutableState.update { it.copy(stopped = DownloadQueueStop.StatusNotSaved, hold = null) }
    }

    /**
     * Stops the queue for its device until it is checked again, once asked after the first [asked] [rechecks]: one asked
     * while the attempt ran may have made room after the download saw none.
     */
    private fun stopForDevice(reason: DownloadQueueStop, asked: Int) {
        rechecked = asked
        mutableState.update { it.copy(stopped = reason) }
    }

    /** Downloads [request] and records how that ended. */
    private suspend fun download(request: DownloadRequest, unmeteredOnly: Boolean, version: Int) = supervisorScope {
        afterPick(request)
        val asked = rechecks.get()
        val job = async(start = CoroutineStart.LAZY) {
            val group = try {
                source.group(request.chapterId)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                null
            }
            ensureActive()
            // The network may have changed during lookup before the collector got a turn.
            if (synchronized(lock) { checkNotNull(attempt).held(network.kind.value) }) return@async null
            val outcome = try {
                downloader.download(request.chapterId) { opening -> admit(request, opening.revision, opening.token) }
            } catch (ended: AttemptEnded) {
                ended.result
            }
            outcome?.let { AttemptResult(group, it) }
        }
        val current = Attempt(request, job, unmeteredOnly)
        val cancelled = synchronized(lock) {
            attempt = current
            val ends = holds > 0 || !visible.value || version != pickVersion || current.held(network.kind.value)
            if (!ends) mutableState.update { it.copy(running = request.id, waitingForTurn = heardWaiting) }
            ends
        }
        try {
            val result = try {
                if (cancelled) job.cancel()
                job.await()
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                // The download was cancelled; its request stays as it is.
                if (failure is CancellationException) null else {
                    // The library failed, or an invariant broke: nothing is known of how the request ended.
                    stopUnsaved { library.write { } }
                    null
                }
            }
            // The attempt is over only once its outcome is stored, so whatever waits for it to end comes after that.
            if (result != null) {
                beforeRecord()
                record(request, result.group, result.outcome, asked)
            }
        } finally {
            // A cancelled queue stops waiting at once, while the download may still be closing what it holds.
            withContext(NonCancellable) { job.join() }
            synchronized(lock) { attempt = null }
            mutableState.update { it.copy(running = null, waitingForTurn = false) }
            current.ended.complete(Unit)
        }
    }

    /**
     * Checks, once the chapter is open as [revision] and the account [token], that [request] may still be downloaded, and
     * pins its first pages. One whose copy has pages of another account waits for the person before anything is asked.
     */
    private suspend fun admit(request: DownloadRequest, revision: ManifestRevisionId, token: AccountToken) {
        val ends = library.write { writer ->
            val current = writer.downloads.request(request.id)
            when {
                current == null || current.status !is DownloadStatus.Queued -> return@write AttemptEnded(null)
                current.revisionId == null -> if (!writer.downloads.pinPages(request.id, DownloadState.Queued, revision)) return@write AttemptEnded(null)
                current.revisionId != revision -> return@write AttemptEnded(ChapterDownloadResult.Superseded)
            }
            val kept = writer.offline.copyOf(request.chapterId, revision)?.accountToken
            if (kept == null || kept == token) return@write null
            writer.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged))
            AttemptEnded(null)
        }
        if (ends != null) throw ends
    }

    /**
     * Stores how the attempt of [request] ended, under the request's ID and the state it was seen in. [asked] is how many
     * [rechecks] there were when it began.
     */
    private suspend fun record(request: DownloadRequest, group: SourceInstanceId?, result: ChapterDownloadResult, asked: Int) {
        when (result) {
            ChapterDownloadResult.Preempted, ChapterDownloadResult.Released -> return
            ChapterDownloadResult.StorageFull -> return stopForDevice(DownloadQueueStop.StorageFull, asked)
            ChapterDownloadResult.StorageUnavailable -> return stopForDevice(DownloadQueueStop.StorageUnavailable, asked)
            // The source made the request wait itself when its copy has pages of another account; one that has none goes
            // on as the new account.
            is ChapterDownloadResult.Waiting -> if (result.reason == DownloadWait.AccountChanged) return else if (group != null) blocked += group
            else -> {}
        }
        val pending = Unsaved(request.id) { self -> library.write { writer -> if (!self.dropped) finish(writer, request, group, result) } }
        if (!saved { pending.write(pending) }) synchronized(lock) { unsaved = pending }
    }

    /** The write that records [result]. The runner ends its attempt whatever [DownloadRequestsWriter.finish] returns. */
    private fun finish(writer: LibraryWriter, request: DownloadRequest, group: SourceInstanceId?, result: ChapterDownloadResult) {
        val outcome = when (result) {
            ChapterDownloadResult.Complete -> DownloadOutcome.Downloaded
            is ChapterDownloadResult.Waiting -> DownloadOutcome.Wait(
                if (result.reason == DownloadWait.SourceUnavailable && group != null && writer.remote.source(group)?.enabled == false) DownloadWait.SourceTurnedOff else result.reason,
            )
            ChapterDownloadResult.Changed, ChapterDownloadResult.Superseded -> DownloadOutcome.Fail(DownloadFailure.PagesChanged)
            ChapterDownloadResult.NotListed -> DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)
            is ChapterDownloadResult.Failed -> {
                val spent = (writer.downloads.request(request.id) ?: return).attempts + 1
                if (spent < tries.attempts) DownloadOutcome.RetryAt(now() + tries.waits[spent - 1]) else DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)
            }
            ChapterDownloadResult.Preempted, ChapterDownloadResult.Released, ChapterDownloadResult.StorageFull, ChapterDownloadResult.StorageUnavailable -> return
        }
        writer.downloads.finish(request.id, DownloadState.Queued, outcome)
    }
}
