package app.renkan.library.refresh

import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.RefreshOutcome
import app.renkan.library.storage.RefreshResult
import app.renkan.library.storage.RefreshRunId
import app.renkan.library.storage.RefreshTrigger
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.AccountChangedException
import app.renkan.source.SourceFailure
import app.renkan.source.SourcePreemptedException
import app.renkan.source.SourceProblem
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** How a call of [LibraryRefresh] ended. Only [Finished] finished a run. */
sealed interface RefreshEnd {
    data class Finished(val run: RefreshRunId) : RefreshEnd

    /** A scheduled run waits for [reason] to clear. One that began stays unfinished and goes on later. */
    data class Held(val reason: RefreshHold) : RefreshEnd

    /** A scheduled run is not due before [at]. */
    data class NotDue(val at: Instant) : RefreshEnd

    /** The schedule is off. A run that began stays unfinished, and the next refresh goes on with it. */
    data object Off : RefreshEnd

    /** The person needed the source's process each time a scheduled run asked its next title. The run stays unfinished and goes on later. */
    data object Preempted : RefreshEnd
}

/** The refresh that runs now. [run] is null until it began or found its run. */
data class ActiveRefresh(val run: RefreshRunId?, val askedByPerson: Boolean)

/**
 * Refreshes the titles of the library from their sources, one run at a time. See ADR 0035.
 *
 * A call while a refresh runs joins it and gets how it ended. Once the person asked for it, also by joining a
 * scheduled one, it no longer waits for the schedule, [network] or [batteryLow], and asks its next titles in the
 * foreground. A scheduled refresh alone asks in the background and checks the schedule and its conditions before
 * each title. The run stops, unfinished, when every call waiting for it was cancelled, and the next refresh goes on
 * where it stopped. Titles are refreshed one source after another. Nothing is asked within a library transaction.
 */
class LibraryRefresh(
    private val database: suspend () -> LibraryDatabase,
    private val source: RefreshSource,
    private val network: StateFlow<NetworkKind>,
    private val batteryLow: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val onDownloadsQueued: (suspend (unmeteredOnly: Boolean) -> Unit)? = null,
) {
    private class Running(askedByPerson: Boolean) {
        @Volatile var askedByPerson = askedByPerson
        val end = CompletableDeferred<RefreshEnd>()
        var callers = 1
        lateinit var job: Job
    }

    /** Guards [current] and what [active] says. */
    private val lock = Mutex()
    private var current: Running? = null

    /** Held while a refresh runs, until it is done stopping, so two never overlap. */
    private val turn = Mutex()

    private val mutableActive = MutableStateFlow<ActiveRefresh?>(null)
    val active: StateFlow<ActiveRefresh?> = mutableActive.asStateFlow()

    /** Refreshes the library, or joins the refresh that runs, and returns how it ended. */
    suspend fun refresh(trigger: RefreshTrigger): RefreshEnd = join(trigger, resumeOnly = false)!!

    /**
     * Goes on with the unfinished run, as a scheduled refresh, or joins the refresh that runs. Returns null, and
     * starts nothing, when no run is unfinished.
     */
    suspend fun resume(): RefreshEnd? = join(RefreshTrigger.Scheduled, resumeOnly = true)

    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun join(trigger: RefreshTrigger, resumeOnly: Boolean): RefreshEnd? {
        val askedByPerson = trigger == RefreshTrigger.Manual
        val running = lock.withLock {
            current?.let { running ->
                running.callers++
                if (askedByPerson && !running.askedByPerson) {
                    running.askedByPerson = true
                    mutableActive.value = mutableActive.value?.copy(askedByPerson = true)
                }
                return@withLock running
            }
            if (resumeOnly && database().read { it.refresh.unfinishedRun() } == null) return null
            Running(askedByPerson).also { running ->
                current = running
                mutableActive.value = ActiveRefresh(run = null, askedByPerson)
                // Started atomically, so it ends and settles also when cancelled before it began.
                running.job = scope.launch(start = CoroutineStart.ATOMIC) {
                    val ended = try {
                        Result.success(
                            turn.withLock {
                                currentCoroutineContext().ensureActive()
                                run(running, trigger)
                            },
                        )
                    } catch (failure: Throwable) {
                        Result.failure(failure)
                    }
                    // Before anyone learns how it ended, so a call after that starts a refresh of its own.
                    withContext(NonCancellable) { lock.withLock { if (current === running) clear() } }
                    ended.fold({ running.end.complete(it) }, { running.end.completeExceptionally(it) })
                    (ended.exceptionOrNull() as? CancellationException)?.let { throw it }
                }
                running.job.invokeOnCompletion { cause -> running.end.completeExceptionally(cause ?: CancellationException("The refresh ended unsettled.")) }
            }
        }
        try {
            return running.end.await()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                lock.withLock {
                    running.callers--
                    if (running.callers == 0 && current === running) {
                        clear()
                        running.job.cancel()
                    }
                }
            }
            throw cancelled
        }
    }

    /** Called while holding [lock]. */
    private fun clear() {
        current = null
        mutableActive.value = null
    }

    private suspend fun run(running: Running, trigger: RefreshTrigger): RefreshEnd {
        val library = database()
        stopping(library, running)?.let { return it }
        val run = library.write { it.refresh.beginRun(trigger, clock.now()) }.id
        lock.withLock { if (current === running) mutableActive.value = ActiveRefresh(run, running.askedByPerson) }
        val (plan, recorded) = library.read { reader ->
            val candidates = reader.refresh.candidates()
            val results = reader.refresh.results(run)
            val instances = candidates.associate { it.editionId to it.sourceInstance }
            val plan = planRefresh(candidates, reader.refresh.includedHiddenCategories(), results.mapTo(HashSet()) { it.editionId })
            plan to results.mapNotNull { result -> instances[result.editionId]?.let { it to result.outcome } }
        }
        // What the run already learned of a source, also before it stopped.
        val learned = HashMap<SourceInstanceId, RefreshOutcome>()
        for ((instance, outcome) in recorded) {
            if (instance !in learned && library.isOfTheSource(instance, outcome, notStarted = false)) learned[instance] = outcome
        }
        for (group in plan) {
            for (edition in group.editions) {
                stopping(library, running)?.let { return it }
                // Once the source itself can't be asked, its other titles get the same outcome without asking it again.
                val known = learned[group.sourceInstance]
                if (known != null) {
                    record(library, run, edition, known)
                } else {
                    when (val asked = refreshTitle(library, running, run, edition)) {
                        is Asked.Stopped -> return asked.end
                        is Asked.Recorded -> if (library.isOfTheSource(group.sourceInstance, asked.outcome, asked.notStarted)) learned[group.sourceInstance] = asked.outcome
                    }
                }
            }
        }
        library.write { it.refresh.finishRun(run, clock.now()) }
        return RefreshEnd.Finished(run)
    }

    /**
     * How a scheduled run ends before its next title, or null when it goes on. A stop is taken together with
     * joining, so once a person joined meanwhile the run goes on as theirs, and a person who joins after it gets a
     * refresh of their own.
     */
    private suspend fun stopping(library: LibraryDatabase, running: Running): RefreshEnd? {
        if (running.askedByPerson) return null
        return conditions(library)?.let { endUnlessJoined(running, it) }
    }

    /** Ends [running] with [end], or returns null once a person joined it, so it goes on as theirs. */
    private suspend fun endUnlessJoined(running: Running, end: RefreshEnd): RefreshEnd? = lock.withLock {
        if (running.askedByPerson) null else end.also { if (current === running) clear() }
    }

    /** How the schedule and its conditions end a scheduled run now, or null when it may go on. */
    private suspend fun conditions(library: LibraryDatabase): RefreshEnd? {
        val due = library.read { reader ->
            refreshDue(
                interval = reader.settings[DeviceSetting.RefreshSchedule],
                lastFinishedAt = reader.refresh.latestFinishedRun()?.finishedAt,
                runUnfinished = reader.refresh.unfinishedRun() != null,
                now = clock.now(),
                network = network.value,
                unmeteredOnly = reader.settings[DeviceSetting.RefreshUnmeteredOnly],
                batteryLow = batteryLow.value,
                batteryNotLow = reader.settings[DeviceSetting.RefreshBatteryNotLow],
            )
        }
        return when (due) {
            RefreshDue.DueNow, RefreshDue.Running -> null
            RefreshDue.Off -> RefreshEnd.Off
            is RefreshDue.NotYet -> RefreshEnd.NotDue(due.at)
            is RefreshDue.Waiting -> RefreshEnd.Held(due.reason)
        }
    }

    /**
     * What became of asking a title: the outcome it recorded, or how the run ended before the title got one.
     * [Recorded.notStarted] says the source could not be started.
     */
    private sealed interface Asked {
        data class Recorded(val outcome: RefreshOutcome, val notStarted: Boolean = false) : Asked

        data class Stopped(val end: RefreshEnd) : Asked
    }

    /**
     * Refreshes one title of [run]. Asks again when the source's process was needed meanwhile or the source got
     * another account, a scheduled run only once it may still go on. A title the person's use of the source kept
     * interrupting gets no result, and the run ends unfinished.
     */
    private suspend fun refreshTitle(library: LibraryDatabase, running: Running, run: RefreshRunId, edition: EditionId): Asked {
        var accountChanges = 0
        var preemptions = 0
        while (true) {
            var notStarted = false
            if (!library.read { it.isRefreshed(edition) }) return Asked.Recorded(record(library, run, edition, RefreshOutcome.Skipped))
            val failure = try {
                // Again once the source is held and when storing, since the title may have left the run while it waited.
                val unmeteredOnly = source.refreshTitle(
                    edition,
                    running.askedByPerson,
                    admit = { if (!library.read { it.isRefreshed(edition) }) throw LeftTheRunException() },
                ) { writer, refreshed ->
                    if (!writer.isRefreshed(edition)) throw LeftTheRunException()
                    writer.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, refreshed.newChapters))
                    if (refreshed.downloadsQueued > 0) writer.settings[DeviceSetting.UnmeteredOnly] else null
                }
                if (unmeteredOnly != null) scheduleDownloads(unmeteredOnly)
                return Asked.Recorded(RefreshOutcome.Refreshed)
            } catch (_: LeftTheRunException) {
                RefreshOutcome.Skipped
            } catch (_: SourcePreemptedException) {
                if (++preemptions >= MAX_PREEMPTIONS) endUnlessJoined(running, RefreshEnd.Preempted)?.let { return Asked.Stopped(it) }
                null
            } catch (_: AccountChangedException) {
                if (++accountChanges < MAX_ACCOUNT_CHANGES) null else RefreshOutcome.SourceFailed
            } catch (_: ListingRefusedException) {
                RefreshOutcome.ListingRefused
            } catch (failure: SourceFailure) {
                notStarted = failure.notStarted
                outcomeOf(library, failure.problem, edition)
            } catch (_: IOException) {
                RefreshOutcome.SourceFailed
            }
            if (failure != null) return Asked.Recorded(record(library, run, edition, failure), notStarted)
            stopping(library, running)?.let { return Asked.Stopped(it) }
        }
    }

    private suspend fun scheduleDownloads(unmeteredOnly: Boolean) {
        val schedule = onDownloadsQueued ?: return
        try {
            withContext(NonCancellable) { schedule(unmeteredOnly) }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // A scheduling failure cannot undo the title's committed result or its requests.
        }
    }

    private suspend fun outcomeOf(library: LibraryDatabase, problem: SourceProblem, edition: EditionId): RefreshOutcome = when (problem) {
        SourceProblem.SignInNeeded -> RefreshOutcome.SignInNeeded
        SourceProblem.OriginNotApproved -> RefreshOutcome.SiteNotApproved
        SourceProblem.RuntimeUnsupported -> RefreshOutcome.RuntimeUnsupported
        SourceProblem.Unavailable -> library.read { reader ->
            val instance = reader.remote.remoteEdition(edition)?.sourceId?.let(reader.remote::source)
            if (instance?.enabled == false) RefreshOutcome.SourceTurnedOff else RefreshOutcome.SourceUnavailable
        }
        else -> RefreshOutcome.SourceFailed
    }

    /**
     * Whether [outcome] of a title says [instance] itself can't be asked for any title. A source that is unavailable
     * can't be when it [notStarted] or the library can't use it any more, and one that failed only when it
     * [notStarted]. Otherwise the outcome is that title's.
     */
    private suspend fun LibraryDatabase.isOfTheSource(instance: SourceInstanceId, outcome: RefreshOutcome, notStarted: Boolean): Boolean = when (outcome) {
        RefreshOutcome.SignInNeeded, RefreshOutcome.SiteNotApproved, RefreshOutcome.RuntimeUnsupported -> true
        RefreshOutcome.SourceUnavailable, RefreshOutcome.SourceTurnedOff -> notStarted || read { reader ->
            try {
                reader.remote.sourceTicket(instance)
                false
            } catch (_: LibraryStaleStateException) {
                true
            }
        }
        RefreshOutcome.SourceFailed -> notStarted
        RefreshOutcome.Refreshed, RefreshOutcome.ListingRefused, RefreshOutcome.Skipped -> false
    }

    /** Whether a run refreshes [edition] now. */
    private fun LibraryReader.isRefreshed(edition: EditionId): Boolean = refresh.candidate(edition)?.isEligible(refresh.includedHiddenCategories()) == true

    /** A title left the run while its source was asked, so nothing of its refresh is stored. */
    private class LeftTheRunException : Exception("The title is no longer refreshed.")

    /** Records [outcome] for [edition], or [RefreshOutcome.Skipped] once a run no longer refreshes it, and returns what it recorded. */
    private suspend fun record(library: LibraryDatabase, run: RefreshRunId, edition: EditionId, outcome: RefreshOutcome): RefreshOutcome =
        library.write { writer ->
            val recorded = if (writer.isRefreshed(edition)) outcome else RefreshOutcome.Skipped
            writer.refresh.record(run, RefreshResult(edition, recorded))
            recorded
        }

    private companion object {
        /** How many calls of a title may end with its source getting another account, the last of which makes it count as failed. */
        const val MAX_ACCOUNT_CHANGES = 3

        /**
         * How many calls of a title the person's use of the source may interrupt, the last of which stops a scheduled run.
         * Counted apart from [MAX_ACCOUNT_CHANGES]. A run the person joined meanwhile asks the title once more, in the foreground.
         */
        const val MAX_PREEMPTIONS = 3
    }
}
