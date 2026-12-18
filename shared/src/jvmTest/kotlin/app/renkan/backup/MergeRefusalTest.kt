package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.reader.ResourceBudget
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Refusals that come back once their request is superseded, but before it is cancelled. The run has one thread, and a
 * policy here never suspends, so no cancellation can arrive before its refusal is handled.
 */
class MergeRefusalTest {
    private class Shown(val frame: MergeFrame?, val version: Long?, val refusal: PreviewProblem? = null)

    private class Running(val fixture: RestoreFixture, file: StagedBackup, database: LibraryDatabase) {
        private val lock = Any()
        private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val probe = MergeProbe()
        val library = fixture.library
        val memory = ResourceBudget(64L shl 20)
        val shown = MutableStateFlow(Shown(null, null))
        val phases get() = probe.phases
        var checkFile: suspend () -> Unit = {}
        var compare by probe::compare
        private val run = MergeRun(
            file, probe.policy, RestoreTarget(Path.of(fixture.path), fixture.directory), memory, library, database, CollectionDirectory(database), lock, { checkFile() },
            { frame, version -> shown.value = Shown(frame, version) }, { ImportAttemptId.random() to ImportCollectionId.random() },
        ) { _, _, probe, take ->
            probe()
            if (synchronized(lock) { take() }) null else MergeProblem.LibraryBusy
        }

        private val job = CoroutineScope(thread + SupervisorJob()).launch {
            try {
                run.run()
            } catch (refusal: PreviewRefusal) {
                shown.value = Shown(null, null, refusal.problem)
            }
        }

        fun act(change: MergeRun.(MergeFrame) -> MergeFrame?) = synchronized(lock) {
            val displayed = shown.value
            run.change(checkNotNull(displayed.frame))?.let { shown.value = Shown(it, displayed.version) }
        }

        suspend fun asked() = shown.first { it.frame?.stage == MergeStage.Asking && it.frame.collections != null }.frame!!

        suspend fun end() {
            try {
                job.cancelAndJoin()
            } finally {
                thread.close()
            }
            assertEquals(0, memory.inUse)
        }
    }

    private val file: Fields = { series(7, "S") { text(3, "Shown") } }

    /** Into a library with two pages of collections. */
    private fun running(block: suspend Running.() -> Unit) = libraryTest { path ->
        seed(path, fields = file)
        val others = (2..60).toList()
        rawExecute(
            path, "INSERT INTO import_collection SELECT 'c' || value, 'android' FROM json_each('$others')",
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) SELECT 'r' || value, 'c' || value, '${"b".repeat(64)}', 1, 5 FROM json_each('$others')",
            "INSERT INTO import_commit SELECT value, 'r' || value FROM json_each('$others')",
        )
        val fixture = RestoreFixture(path)
        var running: Running? = null
        val failure = runCatching {
            withTimeout(10_000) {
                fixture.ready()
                val staged = StagedBackup(komikku(file), Sha256("a".repeat(64)), null, RestoreUsage(RestorePhase.Preview, 1, titles = 1))
                val started = Running(fixture, staged, fixture.library.openDatabase()).also { running = it }
                assertEquals(0, started.asked().collections!!.index)
                started.block()
            }
        }.exceptionOrNull()
        // Each end has its own limit, also after the body timed out, and runs even when the one before failed.
        val ends = listOfNotNull(
            runCatching { withContext(NonCancellable) { withTimeout(5_000) { running?.end() } } }.exceptionOrNull(),
            runCatching { fixture.end(5_000) }.exceptionOrNull(),
        )
        val first = failure ?: ends.firstOrNull() ?: return@libraryTest
        ends.filter { it !== first }.forEach(first::addSuppressed)
        throw first
    }

    /** Asks for page 1 of the collections, and refuses that once [supersede] has run. Returns what shows next. */
    private suspend fun Running.refusingAPage(supersede: () -> Unit): Shown {
        val before = shown.value
        var wasActive = false
        checkFile = {
            checkFile = {}
            supersede()
            wasActive = currentCoroutineContext().isActive
            throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
        }
        act { showCollections(it, 1) }
        return shown.first { it !== before }.also { assertTrue(wasActive) }
    }

    private suspend fun Running.refusingAComparison(supersede: () -> Unit) {
        act { answer(it, MergeAnswers(MergeTarget.Separate)) }
        val done = CompletableDeferred<Boolean>()
        compare = {
            compare = { 6L shl 20 }
            supersede()
            done.complete(currentCoroutineContext().isActive)
            null
        }
        act { compare(it) }
        assertTrue(done.await())
    }

    /** Returns once the library shows another listing. It blocks the thread of the run, so that nothing cancels meanwhile. */
    private fun Running.changeTheLibrary() {
        val version = library.state.value.listingVersion
        val changed = CountDownLatch(1)
        fixture.scope.launch(Dispatchers.Default) {
            library.state.first { it.categoriesCurrent && it.listingVersion != version }
            changed.countDown()
        }
        library.retryListing()
        check(changed.await(5, SECONDS))
    }

    @Test
    fun aRefusedPageEndsNothingOnceAnotherIsAskedFor() = running {
        val next = refusingAPage { act { showCollections(it, 0) } }
        assertNull(next.refusal)
        assertEquals(0, next.frame!!.collections!!.index)
    }

    @Test
    fun aRefusedPageEndsNothingOnceItIsAskedForAgain() = running {
        val next = refusingAPage {
            act { showCollections(it, 0) }
            act { showCollections(it, 1) }
        }
        assertNull(next.refusal)
        assertEquals(1, next.frame!!.collections!!.index)
    }

    @Test
    fun aRefusedPageThatIsStillWantedEndsTheRun() = running {
        assertEquals(PreviewProblem.NotEnoughMemory, refusingAPage {}.refusal)
    }

    @Test
    fun aRefusedComparisonIsMadeForTheNextListing() = running {
        val version = library.state.value.listingVersion
        refusingAComparison { changeTheLibrary() }
        // The questions without the request to compare would show at once, and then nothing more.
        val next = shown.first { it.version != null && it.version != version && it.frame!!.stage != MergeStage.Comparing }
        assertEquals(MergeStage.Compared, next.frame!!.stage)
        assertEquals(2, phases.count { it == MergePhase.Compare })
        assertEquals(6L shl 20, memory.inUse)
    }

    @Test
    fun aRefusedComparisonThatIsStillWantedReturnsToTheQuestions() = running {
        refusingAComparison {}
        val next = shown.first { it.frame?.problem != null }.frame!!
        assertEquals(MergeStage.Asking to MergeProblem.NotEnoughMemory, next.stage to next.problem)
        assertEquals(1, phases.count { it == MergePhase.Compare })
        assertEquals(0, memory.inUse)
    }
}
