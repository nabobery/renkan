package app.renkan.library.refresh

import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.RefreshInterval
import app.renkan.library.storage.RefreshOutcome
import app.renkan.library.storage.RefreshResult
import app.renkan.library.storage.RefreshTrigger
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.pagesNamed
import app.renkan.library.storage.withLibrary
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout

/** What one start of the platform's job does with the runner and the notice, over the real library. */
class RefreshJobTest {

    /** Stands in for [LibraryRefresh]: records how it was called and does what [doing] says. */
    private class FakeRunner : RefreshRunner {
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var doing: suspend () -> RefreshEnd = { error("not expected") }

        override suspend fun refresh(trigger: RefreshTrigger): RefreshEnd {
            calls += "refresh ${trigger.name}"
            return doing()
        }

        override suspend fun resume(): RefreshEnd? {
            calls += "resume"
            return doing()
        }
    }

    private class Notices : RefreshNotices {
        val posted = CopyOnWriteArrayList<RefreshNotice>()
        override fun post(notice: RefreshNotice) {
            posted += notice
        }
    }

    private inner class Fixture(val db: LibraryDatabase) {
        val runner = FakeRunner()
        val notices = Notices()
        val network = MutableStateFlow(NetworkKind.Unmetered)
        val batteryLow = MutableStateFlow(false)
        val job = RefreshJob({ db }, runner, notices, network, batteryLow)

        suspend fun add(name: String): EditionId = db.write {
            it.importEdition(LocalEditionImport(name, null, name, listOf(LocalChapterImport("$name/1.cbz", "1", null, pagesNamed("1.png"))))).editionId
        }

        /** Finishes a run of [results] as a runner would, and returns how it ended. */
        suspend fun finished(vararg results: RefreshResult, trigger: RefreshTrigger = RefreshTrigger.Scheduled): RefreshEnd = db.write { writer ->
            val run = writer.refresh.beginRun(trigger, Clock.System.now()).id
            results.forEach { writer.refresh.record(run, it) }
            writer.refresh.finishRun(run, Clock.System.now())
            RefreshEnd.Finished(run)
        }

        suspend fun notified(): Boolean = db.read { it.refresh.latestFinishedRun()!!.notified }
    }

    private fun jobTest(body: suspend Fixture.() -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Daily }
            withTimeout(30_000) { Fixture(db).body() }
        }
    }

    @Test
    fun aDueRefreshRunsOnceAndItsNoticeIsPostedOnceThenMarked() = jobTest {
        val shown = add("Shown")
        val hidden = add("Hidden")
        db.write { writer ->
            val category = writer.createCategory("Shelf")
            writer.setCategoryHidden(category, true)
            writer.setCategoryMembership(hidden, category, true)
        }
        runner.doing = { finished(RefreshResult(shown, RefreshOutcome.Refreshed, 2), RefreshResult(hidden, RefreshOutcome.Refreshed, 5)) }

        assertFalse(job.run())

        assertEquals(listOf("refresh Scheduled"), runner.calls)
        assertEquals(listOf(RefreshNotice("Library refreshed", "2 new chapters in 1 title")), notices.posted)
        assertTrue(notified())

        assertFalse(job.run())
        assertEquals(listOf("refresh Scheduled"), runner.calls)
        assertEquals(1, notices.posted.size)
    }

    @Test
    fun aRefreshWithNothingToTellPostsNothingAndIsStillMarked() = jobTest {
        val title = add("Quiet")
        runner.doing = { finished(RefreshResult(title, RefreshOutcome.Refreshed, 0)) }

        assertFalse(job.run())

        assertEquals(emptyList(), notices.posted)
        assertTrue(notified())
    }

    @Test
    fun nothingRunsWhileTheScheduleIsOffOrTheRefreshIsNotDue() = jobTest {
        db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Off }
        assertFalse(job.run())

        db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Daily }
        db.write { writer ->
            val run = writer.refresh.beginRun(RefreshTrigger.Manual, Clock.System.now() - 1.hours).id
            writer.refresh.finishRun(run, Clock.System.now() - 1.hours)
            writer.refresh.markNotified(run)
        }
        assertFalse(job.run())

        assertEquals(emptyList(), runner.calls)
        assertEquals(emptyList(), notices.posted)
    }

    @Test
    fun aRefreshThatWaitsForItsConditionsDoesNotStart() = jobTest {
        for (kind in listOf(NetworkKind.Unknown, NetworkKind.Metered, NetworkKind.None)) {
            network.value = kind
            assertFalse(job.run(), "$kind")
        }
        network.value = NetworkKind.Unmetered
        batteryLow.value = true
        assertFalse(job.run())

        assertEquals(emptyList(), runner.calls)
    }

    @Test
    fun anUnfinishedRunThatWaitsForItsConditionsAsksToRunAgain() = jobTest {
        db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()) }

        for (kind in listOf(NetworkKind.Unknown, NetworkKind.Metered, NetworkKind.None)) {
            network.value = kind
            assertTrue(job.run(), "$kind")
        }
        network.value = NetworkKind.Unmetered
        batteryLow.value = true
        assertTrue(job.run())

        assertEquals(emptyList(), runner.calls)
    }

    @Test
    fun anUnfinishedRunIsResumedAndAskedForAgainWhileItStaysUnfinished() = jobTest {
        db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()) }

        for (end in listOf(RefreshEnd.Held(RefreshHold.Metered), RefreshEnd.Preempted)) {
            runner.doing = { end }
            assertTrue(job.run(), "$end")
        }

        assertEquals(listOf("resume", "resume"), runner.calls)
        assertEquals(emptyList(), notices.posted)
    }

    @Test
    fun anUnfinishedRunThatTheScheduleStopsWaitsForTheNextPeriod() = jobTest {
        db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()) }

        for (end in listOf(RefreshEnd.Off, RefreshEnd.NotDue(Clock.System.now() + 1.hours))) {
            runner.doing = { end }
            assertFalse(job.run(), "$end")
        }

        assertEquals(listOf("resume", "resume"), runner.calls)
    }

    @Test
    fun aNoticeLeftUnpostedIsPostedByTheNextStartEvenWhenNothingIsDue() = jobTest {
        val title = add("Late")
        finished(RefreshResult(title, RefreshOutcome.SignInNeeded))

        assertFalse(job.run())

        assertEquals(emptyList(), runner.calls)
        assertEquals(listOf(RefreshNotice("Library not fully refreshed", "1 title requires sign-in")), notices.posted)
        assertTrue(notified())
    }

    @Test
    fun aRunThePersonStartedGetsNoNoticeAtTheNextStart() = jobTest {
        val title = add("Asked")
        finished(RefreshResult(title, RefreshOutcome.Refreshed, 3), trigger = RefreshTrigger.Manual)

        assertFalse(job.run())

        assertEquals(emptyList(), notices.posted)
        assertTrue(notified())
    }

    @Test
    fun stoppingTheJobCancelsTheRefreshWhichItSaysWouldRunAgain() = jobTest {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        runner.doing = {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } catch (stopped: CancellationException) {
                cancelled.complete(Unit)
                throw stopped
            }
        }
        val answers = CopyOnWriteArrayList<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = scope.async { job.run(answers::add) }
            entered.await()
            assertEquals(listOf(true), answers)

            started.cancelAndJoin()

            cancelled.await()
            assertEquals(listOf(true), answers)
            assertEquals(emptyList(), notices.posted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRunThatWaitsSaysItWouldRunAgainFromTheMomentItEndsUntilTheJobReturns() = jobTest {
        db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()) }
        val events = CopyOnWriteArrayList<String>()
        runner.doing = {
            events += "refreshing"
            RefreshEnd.Held(RefreshHold.Metered)
        }

        assertTrue(job.run { events += "run again: $it" })

        assertEquals(listOf("run again: true", "refreshing", "run again: true", "run again: true"), events)
    }

    @Test
    fun aJobThatRunsNothingSaysItWouldNotRunAgain() = jobTest {
        val answers = CopyOnWriteArrayList<Boolean>()
        db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Off }

        assertFalse(job.run(answers::add))

        assertEquals(listOf(false), answers)
    }

    /** Starts of a job whose library opens only once [opened] completes, as Android would make them. */
    private inner class GatedStarts(fixture: Fixture, scope: CoroutineScope) {
        val opened = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Boolean>()
        private val job = RefreshJob(
            { asked.complete(Unit); opened.await(); fixture.db },
            fixture.runner,
            fixture.notices,
            fixture.network,
            fixture.batteryLow,
        )
        val starts = RefreshJobStarts<Int>(scope) { retry -> job.run(retry) }

        fun start() = starts.start(1) { finished.complete(it) }
    }

    private fun startsTest(body: suspend Fixture.(scope: CoroutineScope) -> Unit) = jobTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            body(scope)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aStopBeforeTheJobReadTheLibraryAsksToRunAgainForAnUnfinishedRun() = startsTest { scope ->
        db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, Clock.System.now()) }
        val gated = GatedStarts(this, scope)

        gated.start()
        gated.asked.await()

        assertTrue(gated.starts.stop(1))
        assertEquals(emptyList(), runner.calls)
    }

    @Test
    fun aStopBeforeTheJobReadTheLibraryAsksToRunAgainAlsoWithNothingToDo() = startsTest { scope ->
        // An empty library, whose run finishes at once, and then a schedule that is off.
        runner.doing = { finished() }
        for (setup in listOf<suspend () -> Unit>({}, { db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Off } })) {
            setup()
            val gated = GatedStarts(this, scope)
            gated.start()
            gated.asked.await()

            assertTrue(gated.starts.stop(1))

            // The start that follows finds nothing to do and asks for nothing.
            gated.opened.complete(Unit)
            gated.start()
            assertFalse(withTimeout(10_000) { gated.finished.await() })
        }
        assertEquals(listOf("refresh Scheduled"), runner.calls)
    }

    @Test
    fun aStopAfterTheJobFoundNothingDueAsksForNothing() = startsTest { scope ->
        val title = add("Fresh")
        finished(RefreshResult(title, RefreshOutcome.Refreshed, 0))
        for (setup in listOf<suspend () -> Unit>({}, { db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Off } })) {
            setup()
            val decided = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val job = RefreshJob({ db }, runner, notices, network, batteryLow)
            val starts = RefreshJobStarts<Int>(scope) { retry ->
                job.run(retry).also {
                    decided.complete(Unit)
                    cleaning.await()
                }
            }
            starts.start(1) {}
            withTimeout(10_000) { decided.await() }

            assertFalse(starts.stop(1))
            cleaning.complete(Unit)
        }
        assertEquals(emptyList(), runner.calls)
    }
}
