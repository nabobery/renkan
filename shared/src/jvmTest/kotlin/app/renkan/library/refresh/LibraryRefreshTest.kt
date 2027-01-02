package app.renkan.library.refresh

import app.renkan.activation.ActivePackages
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.NewChapterRule
import app.renkan.library.storage.RefreshInterval
import app.renkan.library.storage.RefreshOutcome
import app.renkan.library.storage.RefreshResult
import app.renkan.library.storage.RefreshRunId
import app.renkan.library.storage.RefreshTrigger
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.AccountChangedException
import app.renkan.source.FakeRunner
import app.renkan.source.FakeSecrets
import app.renkan.source.KeyStoreProblem
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.ListedTitle
import app.renkan.source.ListedTitles
import app.renkan.source.ScriptedServer
import app.renkan.source.ServerKey
import app.renkan.source.SourceFailure
import app.renkan.source.SourceFixture
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.sourceIds
import app.renkan.source.SourceGateway
import app.renkan.source.SourcePreemptedException
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceSessions
import app.renkan.activation.ActiveCode
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Runs refreshes of the library through the real gateway, session sharing and database, with scripted sources. */
class LibraryRefreshTest {

    /** The system clock, which holds the thread that next reads it once [hold] was called, until [release]. */
    private class HeldClock : Clock {
        private val released = CountDownLatch(1)
        private val holding = AtomicBoolean()
        val reading = CompletableDeferred<Unit>()

        fun hold() = holding.set(true)

        fun release() = released.countDown()

        override fun now(): Instant {
            if (holding.compareAndSet(true, false)) {
                reading.complete(Unit)
                released.await()
            }
            return Clock.System.now()
        }
    }

    private inner class Fixture(val db: LibraryDatabase, val scope: CoroutineScope) {
        /** The series keys the sources were asked to list, once [listen] began. */
        val asked = CopyOnWriteArrayList<String>()

        @Volatile private var listening = false

        /** What a source lists for a title, by default one chapter more than when it was added. */
        @Volatile var answering: suspend (ListedTitle) -> ListedChapters = { listed(it, chapters = 2) }

        val server = ScriptedServer().apply {
            chapters = { title ->
                if (listening) {
                    asked += title.key
                    answering(title)
                } else {
                    listed(title, chapters = 1)
                }
            }
        }
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        val sessions = SourceSessions(runner, scope, idle = 50.milliseconds)

        /** The code of every source's extension, which counts each time a source is prepared. */
        @Volatile var code: suspend () -> ActiveCode? = { SourceFixture.code() }
        val preparations = AtomicInteger()
        val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> preparations.incrementAndGet(); code() } }, secrets) {
            onDownloadsQueued(it)
        }
        val network = MutableStateFlow(NetworkKind.Unmetered)
        val batteryLow = MutableStateFlow(false)
        val clock = HeldClock()
        var onDownloadsQueued: suspend (Boolean) -> Unit = {}
        val refresh = LibraryRefresh({ db }, gateway, network, batteryLow, scope, clock) { onDownloadsQueued(it) }

        fun listed(title: ListedTitle, chapters: Int) =
            ListedChapters("Title ${title.key}", List(chapters) { ListedChapter("${title.key}/${it + 1}", "${it + 1}", it + 1f) })

        suspend fun source(index: Int): SourceInstanceId = db.addSource(sourceIds[index]).also { secrets.kept[it] = "key-$index" }

        suspend fun title(source: SourceInstanceId, key: String): EditionId =
            gateway.add(gateway.chapters(source, ListedTitle(key, key)), allowSameTitle = true).editionId

        /** The order a run refreshes [titles] in: by source instance, then by edition. */
        suspend fun order(titles: List<EditionId>): List<EditionId> = db.read { reader ->
            titles.sortedWith(compareBy({ reader.remote.remoteEdition(it)!!.sourceId.value }, { it.value }))
        }

        suspend fun key(edition: EditionId): String = db.read { it.remote.remoteEdition(edition)!!.seriesKey }

        fun listen() {
            listening = true
        }

        suspend fun results(run: RefreshRunId) = db.read { it.refresh.results(run) }
    }

    private fun refreshTest(body: suspend Fixture.() -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                // Scheduled refreshes are on unless a test turns them off.
                db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Daily }
                withTimeout(30_000) { Fixture(db, scope).body() }
            } finally {
                scope.cancel()
            }
        }
    }

    private fun Fixture.cancelAtListingCommit() {
        answering = { title ->
            // The next write stores the listing. Observe COMMIT inline, before the database dispatcher returns.
            scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                db.changes.drop(1).first()
                scope.cancel()
            }
            listed(title, chapters = 2)
        }
        listen()
    }

    @Test
    fun cancellingAtTheSingleTitleCommitStillSchedulesItsRequests() = refreshTest {
        val edition = title(source(0), "/a")
        db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        val signals = mutableListOf<Boolean>()
        onDownloadsQueued = { signals += it }
        cancelAtListingCommit()

        val end = CompletableDeferred<Result<Int>>()
        scope.launch { end.complete(runCatching { gateway.refresh(edition) }) }
        assertIs<CancellationException>(end.await().exceptionOrNull())
        assertEquals(1, db.read { it.downloads.requests().size })
        assertEquals(listOf(true), signals)
    }

    @Test
    fun cancellingAtTheScheduledTitleCommitStillSchedulesItsRequests() = refreshTest {
        val edition = title(source(0), "/a")
        db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        val signals = mutableListOf<Boolean>()
        onDownloadsQueued = { signals += it }
        cancelAtListingCommit()

        val end = runCatching { refresh.refresh(RefreshTrigger.Scheduled) }
        assertIs<CancellationException>(end.exceptionOrNull())
        assertEquals(1, db.read { it.downloads.requests().size })
        val run = checkNotNull(db.read { it.refresh.unfinishedRun() })
        assertEquals(edition, results(run.id).single().editionId)
        assertEquals(listOf(true), signals)
    }

    @Test
    fun cancellationAfterTheTitleCommitsStillSignalsWithTheCommittedNetworkRule() = refreshTest {
        val edition = title(source(0), "/a")
        db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        listen()
        val cancelling = object : RefreshSource {
            override suspend fun <T> refreshTitle(
                editionId: EditionId,
                askedByPerson: Boolean,
                admit: suspend () -> Unit,
                alsoStore: (LibraryWriter, RefreshChanges) -> T,
            ): T {
                val result = gateway.refreshTitle(editionId, askedByPerson, admit, alsoStore)
                db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
                currentCoroutineContext().cancel()
                return result
            }
        }
        val signals = mutableListOf<Boolean>()
        val runner = LibraryRefresh({ db }, cancelling, network, batteryLow, scope) { strict ->
            currentCoroutineContext().ensureActive()
            signals += strict
        }
        val end = runCatching { runner.refresh(RefreshTrigger.Scheduled) }
        assertIs<CancellationException>(end.exceptionOrNull())
        assertEquals(1, db.read { it.downloads.requests().size })
        assertEquals(listOf(true), signals)
    }

    @Test
    fun aRunSignalsOnlyNewRuleRequestsAfterTheirTitleCommits() = refreshTest {
        val source = source(0)
        val edition = title(source, "/a")
        title(source, "/b")
        db.write {
            it.settings.setNewChapters(edition, NewChapterRule.Queue)
            it.settings[DeviceSetting.UnmeteredOnly] = false
        }
        val signals = mutableListOf<Pair<Boolean, Int>>()
        onDownloadsQueued = { strict ->
            signals += strict to db.read { reader ->
                val run = checkNotNull(reader.refresh.unfinishedRun())
                assertTrue(reader.refresh.results(run.id).any { it.editionId == edition })
                reader.downloads.requests().count { it.origin == DownloadOrigin.Rule }
            }
            error("Scheduling refused")
        }
        listen()
        assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Scheduled))
        assertEquals(listOf(false to 1), signals)

        // An earlier request is still queued, but this run added nothing.
        assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))
        assertEquals(listOf(false to 1), signals)

        db.write { it.settings[DeviceSetting.UnmeteredOnly] = true }
        answering = { listed(it, chapters = 4) }
        assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))
        assertEquals(listOf(false to 1, true to 3), signals)
    }

    @Test
    fun aRunRefreshesEveryTitleOneSourceAfterAnotherAndQueuesByRule() = refreshTest {
        val (first, second) = listOf(source(0), source(1))
        val titles = listOf(title(first, "/a"), title(second, "/b"), title(first, "/c"), title(second, "/d"))
        val excluded = title(first, "/excluded").also { id -> db.write { it.refresh.setExcluded(id, true) } }
        val queued = titles[2]
        db.write { it.settings.setNewChapters(queued, NewChapterRule.Queue) }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        val order = order(titles)
        assertEquals(order.map { key(it) }, asked)
        assertEquals(order.map { RefreshResult(it, RefreshOutcome.Refreshed, newChapters = 1) }, results(end.run))
        assertEquals(end.run, db.read { it.refresh.latestFinishedRun() }!!.id)
        assertNull(db.read { it.refresh.unfinishedRun() })
        assertNull(refresh.active.value)
        assertEquals(listOf(key(queued) + "/2"), db.read { reader ->
            reader.downloads.requests().map { request ->
                assertEquals(DownloadOrigin.Rule, request.origin)
                reader.remote.remoteChapters(queued).first { it.chapterId == request.chapterId }.key
            }
        })
        assertEquals(1, db.read { it.remote.remoteChapters(excluded).size })
    }

    @Test
    fun aRefreshAskedForWhileARunGoesOnJoinsItAndLiftsItsConditions() = refreshTest {
        val source = source(0)
        val titles = order(listOf(title(source, "/a"), title(source, "/b"), title(source, "/c")))
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        answering = { title ->
            if (title.key == key(titles[0])) {
                entered.complete(Unit)
                gate.await()
            }
            listed(title, chapters = 2)
        }
        listen()

        val scheduled = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        entered.await()
        val run = refresh.active.first { it?.run != null }!!.run!!
        val manual = scope.async { refresh.refresh(RefreshTrigger.Manual) }
        refresh.active.first { it?.askedByPerson == true }
        network.value = NetworkKind.Metered
        gate.complete(Unit)

        assertEquals(RefreshEnd.Finished(run), scheduled.await())
        assertEquals(RefreshEnd.Finished(run), manual.await())
        assertEquals(titles.map { key(it) }, asked)
        assertEquals(listOf(run), db.read { listOfNotNull(it.refresh.latestFinishedRun()?.id) })
    }

    @Test
    fun aRefreshThePersonJoinsAsksItsNextTitleInTheForeground() = refreshTest {
        val (refreshed, browsed) = listOf(source(0), source(1))
        val titles = order(listOf(title(refreshed, "/a"), title(refreshed, "/b")))
        val (first, second) = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
        val (firstGate, secondGate) = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
        answering = { title ->
            when (title.key) {
                key(titles[0]) -> if (first.complete(Unit)) firstGate.await()
                key(titles[1]) -> if (second.complete(Unit)) secondGate.await()
            }
            listed(title, chapters = 2)
        }
        listen()

        val scheduled = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        first.await()
        val manual = scope.async { refresh.refresh(RefreshTrigger.Manual) }
        refresh.active.first { it?.askedByPerson == true }
        firstGate.complete(Unit)
        second.await()

        // Browsing another source would end a call in the background at once. It waits for one in the foreground.
        val browsing = scope.async { gateway.titles(browsed, SourceQuery.Popular, page = 1) }
        assertNull(withTimeoutOrNull(300) { browsing.await() })
        secondGate.complete(Unit)

        val end = assertIs<RefreshEnd.Finished>(manual.await())
        assertEquals(end, scheduled.await())
        browsing.await()
        assertEquals(titles.map { key(it) }, asked)
        assertEquals(titles.map { RefreshResult(it, RefreshOutcome.Refreshed, 1) }, results(end.run))
    }

    @Test
    fun aScheduledRunWaitsForItsNetworkAndBatteryAndOneThePersonAsksForDoesNot() = refreshTest {
        val source = source(0)
        val edition = title(source, "/a")
        listen()

        db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Off }
        assertEquals(RefreshEnd.Off, refresh.refresh(RefreshTrigger.Scheduled))
        db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Daily }
        network.value = NetworkKind.Metered
        assertEquals(RefreshEnd.Held(RefreshHold.Metered), refresh.refresh(RefreshTrigger.Scheduled))
        network.value = NetworkKind.None
        assertEquals(RefreshEnd.Held(RefreshHold.NoNetwork), refresh.refresh(RefreshTrigger.Scheduled))
        network.value = NetworkKind.Unmetered
        batteryLow.value = true
        assertEquals(RefreshEnd.Held(RefreshHold.BatteryLow), refresh.refresh(RefreshTrigger.Scheduled))
        assertEquals(emptyList(), asked)
        assertNull(db.read { it.refresh.unfinishedRun() ?: it.refresh.latestFinishedRun() })

        db.write {
            it.settings[DeviceSetting.RefreshBatteryNotLow] = false
            it.settings[DeviceSetting.RefreshUnmeteredOnly] = false
        }
        network.value = NetworkKind.Metered
        assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Scheduled))
        val finishedAt = db.read { it.refresh.latestFinishedRun()!!.finishedAt!! }
        val notDue = assertIs<RefreshEnd.NotDue>(refresh.refresh(RefreshTrigger.Scheduled))
        assertEquals(finishedAt + RefreshInterval.Daily.every!!, notDue.at)

        db.write {
            it.settings[DeviceSetting.RefreshBatteryNotLow] = true
            it.settings[DeviceSetting.RefreshUnmeteredOnly] = true
        }
        val manual = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 0)), results(manual.run))
        assertEquals(listOf("/a", "/a"), asked)
    }

    @Test
    fun aScheduledRunHeldOnTheWayGoesOnWhereItStopped() = refreshTest {
        val source = source(0)
        val titles = order(listOf(title(source, "/a"), title(source, "/b"), title(source, "/c")))
        answering = { title ->
            network.value = NetworkKind.Metered
            listed(title, chapters = 2)
        }
        listen()

        assertEquals(RefreshEnd.Held(RefreshHold.Metered), refresh.refresh(RefreshTrigger.Scheduled))
        val run = db.read { it.refresh.unfinishedRun() }!!.id
        assertEquals(listOf(RefreshResult(titles[0], RefreshOutcome.Refreshed, 1)), results(run))

        network.value = NetworkKind.Unmetered
        answering = { listed(it, chapters = 2) }
        assertEquals(RefreshEnd.Finished(run), refresh.resume())

        assertEquals(titles.map { key(it) }, asked)
        assertEquals(titles.map { RefreshResult(it, RefreshOutcome.Refreshed, 1) }, results(run))
        assertNull(refresh.resume())
    }

    @Test
    fun eachTitleGetsWhatItsRefreshCameTo() = refreshTest {
        val source = source(0)
        // A title after the failing one shows that its failure is not the source's.
        val (fine, refused, failing, after, gone) = order(listOf(title(source, "/a"), title(source, "/b"), title(source, "/c"), title(source, "/d"), title(source, "/e")))
        val keys = mapOf(key(fine) to fine, key(refused) to refused, key(failing) to failing, key(after) to after)
        answering = { title ->
            when (keys[title.key]) {
                fine -> listed(title, chapters = 3).also { db.write { it.removeEdition(gone, Clock.System.now()) } }
                refused -> listed(title, chapters = 2).let { it.copy(chapters = it.chapters + it.chapters.first()) }
                failing -> throw SourceFailure(SourceProblem.ServerFailed)
                after -> listed(title, chapters = 2)
                else -> error("${title.key} was asked")
            }
        }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        assertEquals(
            listOf(
                RefreshResult(fine, RefreshOutcome.Refreshed, 2),
                RefreshResult(refused, RefreshOutcome.ListingRefused),
                RefreshResult(failing, RefreshOutcome.SourceFailed),
                RefreshResult(after, RefreshOutcome.Refreshed, 1),
                RefreshResult(gone, RefreshOutcome.Skipped),
            ),
            results(end.run),
        )
        assertEquals(listOf(fine, refused, failing, after).map { key(it) }, asked)
        assertEquals(1, db.read { it.remote.remoteChapters(refused).size })
    }

    @Test
    fun aSourceThatCannotBeAskedGivesItsReasonToEachOfItsTitlesAndIsAskedOnce() = refreshTest {
        val (off, signedOut) = listOf(source(0), source(1))
        val titles = listOf(title(off, "/a"), title(off, "/b"), title(signedOut, "/c"), title(signedOut, "/d"))
        db.write { it.remote.setSourceEnabled(off, false) }
        answering = { throw SourceFailure(SourceProblem.SignInNeeded) }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        val sourceOf = titles.associateWith { edition -> db.read { it.remote.remoteEdition(edition)!!.sourceId } }
        val expected = order(titles).map { edition ->
            RefreshResult(edition, if (sourceOf[edition] == off) RefreshOutcome.SourceTurnedOff else RefreshOutcome.SignInNeeded)
        }
        assertEquals(expected, results(end.run))
        assertEquals(listOf(key(order(titles).first { sourceOf[it] == signedOut })), asked)
    }

    @Test
    fun aSourceWhoseKeyStoreCannotAnswerIsAskedOnceForAllItsTitles() = refreshTest {
        val source = source(0)
        val titles = listOf(title(source, "/a"), title(source, "/b"), title(source, "/c"))
        // Ends the source that added the titles, so the refresh has to start it and read its key.
        gateway.changeSecret(source, "key-again")
        secrets.locked = KeyStoreProblem.Locked
        val before = secrets.storeReads.get()
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        assertEquals(order(titles).map { RefreshResult(it, RefreshOutcome.SourceUnavailable) }, results(end.run))
        assertEquals(1, secrets.storeReads.get() - before)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun aScheduledRefreshAfterAStartAsksALockedKeyStoreOncePerSourceAndGoesOnOnceItIsUnlocked() = refreshTest {
        val instances = listOf(source(0), source(1))
        val titles = instances.flatMap { source -> listOf(title(source, "/a"), title(source, "/b"), title(source, "/c")) }
        // As after a start: nothing runs, and no account was read yet.
        sessions.end { true }
        val started = SourceGateway({ db }, SourceSessions(runner, scope, idle = 50.milliseconds), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets) {}
        val scheduled = LibraryRefresh({ db }, started, network, batteryLow, scope, clock) {}
        secrets.locked = KeyStoreProblem.Locked
        val before = secrets.storeReads.get()
        listen()

        val locked = assertIs<RefreshEnd.Finished>(scheduled.refresh(RefreshTrigger.Scheduled))

        assertEquals(order(titles).map { RefreshResult(it, RefreshOutcome.SourceUnavailable) }, results(locked.run))
        assertEquals(instances.size, secrets.storeReads.get() - before)
        assertEquals(emptyList(), asked)

        secrets.locked = null
        val unlocked = assertIs<RefreshEnd.Finished>(scheduled.refresh(RefreshTrigger.Manual))
        assertEquals(order(titles).map { RefreshResult(it, RefreshOutcome.Refreshed, 1) }, results(unlocked.run))
    }

    @Test
    fun aTitleTheForegroundInterruptedIsAskedAgainAndRecordedOnce() = refreshTest {
        val (background, foreground) = listOf(source(0), source(1))
        val edition = title(background, "/a")
        val entered = CompletableDeferred<Unit>()
        answering = { title ->
            if (entered.complete(Unit)) CompletableDeferred<Unit>().await()
            listed(title, chapters = 2)
        }
        listen()

        val running = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        entered.await()
        gateway.titles(foreground, SourceQuery.Popular, page = 1)

        val end = assertIs<RefreshEnd.Finished>(running.await())
        assertEquals(listOf("/a", "/a"), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 1)), results(end.run))
    }

    @Test
    fun cancellingEveryCallerStopsTheRunAndAResumeFinishesIt() = refreshTest {
        val source = source(0)
        val titles = order(listOf(title(source, "/a"), title(source, "/b")))
        val entered = CompletableDeferred<Unit>()
        answering = { title ->
            if (title.key == key(titles[1]) && entered.complete(Unit)) CompletableDeferred<Unit>().await()
            listed(title, chapters = 2)
        }
        listen()

        val caller = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        entered.await()
        caller.cancelAndJoin()
        refresh.active.first { it == null }
        val run = db.read { it.refresh.unfinishedRun() }!!.id
        assertEquals(listOf(RefreshResult(titles[0], RefreshOutcome.Refreshed, 1)), results(run))

        // As after a restart: another runner finds the run unfinished.
        val restarted = LibraryRefresh({ db }, gateway, network, batteryLow, scope)
        assertEquals(RefreshEnd.Finished(run), restarted.resume())
        assertEquals(listOf(titles[0], titles[1], titles[1]).map { key(it) }, asked)
        assertEquals(titles.map { RefreshResult(it, RefreshOutcome.Refreshed, 1) }, results(run))
    }

    @Test
    fun aRunThatStoppedAfterItsLastResultIsOnlyFinished() = refreshTest {
        val source = source(0)
        val edition = title(source, "/a")
        val run = db.write {
            val run = it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()).id
            it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, 3))
            run
        }
        listen()

        assertEquals(RefreshEnd.Finished(run), refresh.resume())

        assertEquals(emptyList(), asked)
        assertEquals(run, db.read { it.refresh.latestFinishedRun() }!!.id)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 3)), results(run))
    }

    @Test
    fun aPersonWhoJoinsWhileAScheduledRunChecksItsConditionsGetsARefresh() = refreshTest {
        val edition = title(source(0), "/a")
        network.value = NetworkKind.Metered
        listen()

        clock.hold()
        val scheduled = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        val manual = try {
            clock.reading.await()
            scope.async { refresh.refresh(RefreshTrigger.Manual) }.also {
                refresh.active.first { it?.askedByPerson == true }
                scheduled.cancelAndJoin()
            }
        } finally {
            // The database's one thread reads the clock.
            clock.release()
        }

        val end = assertIs<RefreshEnd.Finished>(manual.await())
        assertEquals(listOf("/a"), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 1)), results(end.run))
    }

    @Test
    fun aRefreshWhoseRunnerCannotRunEndsItsCallersAndTheNextCallStartsAgain() = refreshTest {
        val stopped = LibraryRefresh({ db }, gateway, network, batteryLow, CoroutineScope(Job().apply { cancel() }))

        repeat(2) {
            val ended = scope.async { runCatching { stopped.refresh(RefreshTrigger.Manual) } }.await()
            assertIs<CancellationException>(ended.exceptionOrNull())
            assertNull(stopped.active.value)
        }
        assertNull(db.read { it.refresh.unfinishedRun() })
    }

    @Test
    fun aRunWaitsUntilEveryRunBeforeItEndedAlsoOneThatNeverBegan() = refreshTest {
        title(source(0), "/a")
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val later = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val cleaning = object : RefreshSource {
            override suspend fun <T> refreshTitle(editionId: EditionId, askedByPerson: Boolean, admit: suspend () -> Unit, alsoStore: (LibraryWriter, RefreshChanges) -> T): T {
                if (calls.getAndIncrement() == 0) {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { cleanup.await() }
                    }
                }
                later.complete(Unit)
                return gateway.refreshTitle(editionId, askedByPerson, admit, alsoStore)
            }
        }
        val runner = LibraryRefresh({ db }, cleaning, network, batteryLow, scope)

        val first = scope.async { runner.refresh(RefreshTrigger.Scheduled) }
        entered.await()
        first.cancelAndJoin()
        val second = scope.async { runner.refresh(RefreshTrigger.Manual) }
        runner.active.first { it != null }
        second.cancelAndJoin()
        val third = scope.async { runner.refresh(RefreshTrigger.Manual) }

        assertNull(withTimeoutOrNull(300) { later.await() })
        cleanup.complete(Unit)
        assertIs<RefreshEnd.Finished>(third.await())
    }

    @Test
    fun aTitleTheForegroundKeepsInterruptingLeavesTheRunUnfinishedForLater() = refreshTest {
        val (background, foreground) = listOf(source(0), source(1))
        val edition = title(background, "/a")
        val entries = Channel<Unit>(Channel.UNLIMITED)
        answering = {
            entries.send(Unit)
            awaitCancellation()
        }
        listen()

        val running = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        repeat(3) {
            entries.receive()
            gateway.titles(foreground, SourceQuery.Popular, page = 1)
        }
        val end = select {
            running.onAwait { it }
            entries.onReceive { fail("The title was asked a fourth time.") }
        }

        assertEquals(RefreshEnd.Preempted, end)
        val run = db.read { it.refresh.unfinishedRun() }!!.id
        assertEquals(emptyList(), results(run))
        answering = { listed(it, chapters = 2) }
        assertEquals(RefreshEnd.Finished(run), refresh.resume())
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 1)), results(run))
    }

    @Test
    fun aScheduledRunChecksItsConditionsBeforeAskingAnInterruptedTitleAgain() = refreshTest {
        val (background, foreground) = listOf(source(0), source(1))
        title(background, "/a")
        val entries = Channel<Unit>(Channel.UNLIMITED)
        answering = {
            entries.send(Unit)
            awaitCancellation()
        }
        listen()

        val running = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        entries.receive()
        network.value = NetworkKind.Metered
        gateway.titles(foreground, SourceQuery.Popular, page = 1)
        val end = select {
            running.onAwait { it }
            entries.onReceive { fail("The title was asked again on a metered network.") }
        }

        assertEquals(RefreshEnd.Held(RefreshHold.Metered), end)
        assertEquals(emptyList(), results(db.read { it.refresh.unfinishedRun() }!!.id))
    }

    @Test
    fun aSourceThatKeepsGettingAnotherAccountIsTriedThreeTimesInAll() = refreshTest {
        val source = source(0)
        val edition = title(source, "/a")
        // Ends the source that added the title, so the refresh has to prepare it.
        gateway.changeSecret(source, "key-again")
        preparations.set(0)
        code = {
            gateway.changeSecret(source, "key-${preparations.get()}")
            SourceFixture.code()
        }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Scheduled))

        assertEquals(3, preparations.get())
        assertEquals(emptyList(), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.SourceFailed)), results(end.run))
    }

    @Test
    fun aSourceWhoseExtensionCannotStartIsPreparedOnceForAllItsTitles() = refreshTest {
        val source = source(0)
        val titles = order(listOf(title(source, "/a"), title(source, "/b")))
        // Ends the source that added the titles, so the refresh has to prepare it.
        gateway.changeSecret(source, "key-again")
        preparations.set(0)
        code = { null }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        assertEquals(1, preparations.get())
        assertEquals(emptyList(), asked)
        assertEquals(titles.map { RefreshResult(it, RefreshOutcome.SourceUnavailable) }, results(end.run))
    }

    @Test
    fun aResumedRunGivesWhatItLearnedOfASourceToItsOtherTitles() = refreshTest {
        val (signedOut, fine) = listOf(source(0), source(1))
        val (first, second) = order(listOf(title(signedOut, "/a"), title(signedOut, "/b")))
        val other = title(fine, "/c")
        val run = db.write {
            val run = it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()).id
            it.refresh.record(run, RefreshResult(first, RefreshOutcome.SignInNeeded))
            run
        }
        listen()

        assertEquals(RefreshEnd.Finished(run), refresh.resume())

        assertEquals(listOf("/c"), asked)
        assertEquals(
            setOf(
                RefreshResult(first, RefreshOutcome.SignInNeeded),
                RefreshResult(second, RefreshOutcome.SignInNeeded),
                RefreshResult(other, RefreshOutcome.Refreshed, 1),
            ),
            results(run).toSet(),
        )
    }

    @Test
    fun aTitleExcludedWhileItsRequestWaitsBehindTheForegroundIsSkipped() = refreshTest {
        val (refreshed, browsed) = listOf(source(0), source(1))
        val edition = title(refreshed, "/a")
        db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        val browsing = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        server.titles = { _, _ ->
            browsing.complete(Unit)
            answered.await()
            ListedTitles(emptyList(), hasMore = false)
        }
        val starting = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        runner.starting = { start ->
            if (start.sourceId == sourceIds[0]) {
                starting.complete(Unit)
                started.await()
            }
        }
        listen()

        val browse = scope.async { gateway.titles(browsed, SourceQuery.Popular, page = 1) }
        browsing.await()
        val running = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        answered.complete(Unit)
        browse.await()
        // The refresh holds its turn and starts the source when the title leaves the run.
        starting.await()
        db.write { it.refresh.setExcluded(edition, true) }
        started.complete(Unit)

        val end = assertIs<RefreshEnd.Finished>(running.await())
        assertEquals(emptyList(), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Skipped)), results(end.run))
        assertEquals(emptyList(), db.read { it.downloads.requests() })
    }

    @Test
    fun aTitleExcludedWhileItsSourceAnswersIsSkippedAndQueuesNothing() = refreshTest {
        onDownloadsQueued = { throw AssertionError("A rolled-back refresh scheduled downloads") }
        val edition = title(source(0), "/a")
        db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        val stored = db.read { reader -> reader.remote.remoteChapters(edition).map { it.key } }
        answering = { title ->
            db.write { it.refresh.setExcluded(edition, true) }
            listed(title, chapters = 2)
        }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        assertEquals(listOf("/a"), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Skipped)), results(end.run))
        assertEquals(emptyList(), db.read { it.downloads.requests() })
        assertEquals(listOf("/a/1"), stored)
        assertEquals(stored, db.read { reader -> reader.remote.remoteChapters(edition).map { it.key } })
    }

    @Test
    fun unsupportedOrDeniedStartupMakesTheSourceUnavailableForThisRun() {
        for (problem in listOf(SourceProblem.Unsupported, SourceProblem.PermissionDenied)) refreshTest {
            val source = source(0)
            val titles = order(listOf(title(source, "/a"), title(source, "/b")))
            gateway.changeSecret(source, "key-again")
            val starts = AtomicInteger()
            runner.starting = {
                starts.incrementAndGet()
                throw SourceFailure(problem)
            }
            listen()
            val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))
            assertEquals(1, starts.get())
            assertEquals(titles.map { RefreshResult(it, RefreshOutcome.SourceUnavailable) }, results(end.run))
        }
    }

    @Test
    fun aSourceThatFailsToStartIsStartedOnceForAllItsTitles() {
        val failures = listOf<() -> Exception>({ SourceFailure(SourceProblem.TimedOut) }, { SourceFailure(SourceProblem.Failed) }, { IOException("No socket pair.") })
        for (failure in failures) refreshTest {
            val problem = failure()
            val source = source(0)
            val titles = order(listOf(title(source, "/a"), title(source, "/b")))
            // Ends the source that added the titles, so the refresh has to start it.
            gateway.changeSecret(source, "key-again")
            val starts = AtomicInteger()
            runner.starting = {
                starts.incrementAndGet()
                throw failure()
            }
            listen()

            val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

            assertEquals(1, starts.get(), "$problem")
            assertEquals(emptyList(), asked)
            assertEquals(titles.map { RefreshResult(it, RefreshOutcome.SourceFailed) }, results(end.run), "$problem")
        }
    }

    @Test
    fun aTitleWhoseSourceGetsAnotherAccountWhileItListsIsAskedAgain() = refreshTest {
        val source = source(0)
        val edition = title(source, "/a")
        val listing = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        answering = { title ->
            if (listing.complete(Unit)) released.await()
            listed(title, chapters = 2)
        }
        listen()

        val running = scope.async { refresh.refresh(RefreshTrigger.Scheduled) }
        listing.await()
        gateway.changeSecret(source, "another")
        released.complete(Unit)

        val end = assertIs<RefreshEnd.Finished>(running.await())
        assertEquals(listOf("/a", "/a"), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 1)), results(end.run))
        assertEquals("another", ServerKey.decode(secrets.kept[source]!!)?.key)
    }
    @Test
    fun aPersonWhoJoinsAfterEveryRetryOfATitleGetsItAskedOnceMoreInTheForeground() = refreshTest {
        val edition = title(source(0), "/a")
        val calls = CopyOnWriteArrayList<Boolean>()
        val fifth = CompletableDeferred<Unit>()
        val preempted = CompletableDeferred<Unit>()
        val retrying = object : RefreshSource {
            override suspend fun <T> refreshTitle(editionId: EditionId, askedByPerson: Boolean, admit: suspend () -> Unit, alsoStore: (LibraryWriter, RefreshChanges) -> T): T {
                calls += askedByPerson
                when (calls.size) {
                    1, 2 -> throw AccountChangedException()
                    3, 4 -> throw SourcePreemptedException()
                    5 -> {
                        fifth.complete(Unit)
                        preempted.await()
                        throw SourcePreemptedException()
                    }
                }
                return gateway.refreshTitle(editionId, askedByPerson, admit, alsoStore)
            }
        }
        val runner = LibraryRefresh({ db }, retrying, network, batteryLow, scope)
        listen()

        val scheduled = scope.async { runner.refresh(RefreshTrigger.Scheduled) }
        fifth.await()
        val manual = scope.async { runner.refresh(RefreshTrigger.Manual) }
        runner.active.first { it?.askedByPerson == true }
        preempted.complete(Unit)

        val end = assertIs<RefreshEnd.Finished>(manual.await())
        assertEquals(end, scheduled.await())
        assertEquals(List(5) { false } + true, calls)
        assertEquals(listOf("/a"), asked)
        assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 1)), results(end.run))
    }
    @Test
    fun aListingThatBreaksOffAfterTheSourceStartedFailsOnlyItsTitle() = refreshTest {
        val source = source(0)
        val (broken, next) = order(listOf(title(source, "/a"), title(source, "/b")))
        val brokenKey = key(broken)
        answering = { title ->
            if (title.key == brokenKey) throw IOException("The connection broke off.")
            listed(title, chapters = 2)
        }
        listen()

        val end = assertIs<RefreshEnd.Finished>(refresh.refresh(RefreshTrigger.Manual))

        assertEquals(listOf(broken, next).map { key(it) }, asked)
        assertEquals(listOf(RefreshResult(broken, RefreshOutcome.SourceFailed), RefreshResult(next, RefreshOutcome.Refreshed, 1)), results(end.run))
    }
}
