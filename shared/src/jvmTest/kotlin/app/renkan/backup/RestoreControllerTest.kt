package app.renkan.backup

import androidx.sqlite.SQLiteException
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.proto
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.ReaderHandle
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportGroup
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecuteBetweenTransactions
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.RealImages
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import app.renkan.testing.Gate

/**
 * Runs what it is given on [Dispatchers.Default], and tells whether any of it is still waiting to run or running. Between
 * [hold] and [release] it keeps what it is given, without blocking a thread, and hands it on at [release].
 */
internal class CountingDispatcher : CoroutineDispatcher() {
    private val tasks = java.util.concurrent.atomic.AtomicInteger()

    /** What waits for [release], in the order it was given. Guarded by itself. */
    private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()
    private var holding = false

    /** Called on the dispatching thread before each task is handed on. */
    @Volatile var onDispatch: () -> Unit = {}

    val isIdle: Boolean get() = tasks.get() == 0

    fun hold() = synchronized(held) { holding = true }

    fun release() {
        val waiting = synchronized(held) {
            holding = false
            held.toList().also { held.clear() }
        }
        for ((context, task) in waiting) Dispatchers.Default.dispatch(context, task)
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.incrementAndGet()
        onDispatch()
        val task = Runnable {
            try {
                block.run()
            } finally {
                tasks.decrementAndGet()
            }
        }
        synchronized(held) {
            if (holding) {
                held.add(context to task)
                return
            }
        }
        Dispatchers.Default.dispatch(context, task)
    }
}

internal fun Any.privateField(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

/** Whether closing has decided that no restore write or merge is admitted any more. Read under the lock that claims take. */
internal fun LibraryController.claimsClosed(): Boolean = synchronized(checkNotNull(privateField("admission"))) { privateField("restoreWritesClosed") as Boolean }

/** Polls [condition] until it holds. The caller's timeout bounds it. */
internal suspend fun until(condition: () -> Boolean) {
    while (!condition()) delay(2)
}

/**
 * Runs [body], then each of [ends] within its own limit and beside cancellation, also after [body] failed, timed out or
 * an earlier end failed. Throws the first failure, with the later ones suppressed.
 */
internal suspend fun endingAfter(body: suspend () -> Unit, vararg ends: suspend () -> Unit) {
    val failure = runCatching { body() }.exceptionOrNull()
    val endFailures = ends.mapNotNull { end -> runCatching { withContext(NonCancellable) { withTimeout(5_000) { end() } } }.exceptionOrNull() }
    val first = failure ?: endFailures.firstOrNull() ?: return
    endFailures.filter { it !== first }.forEach(first::addSuppressed)
    throw first
}

/** With [libraryDispatcher], the library runs on a scope of its own that only that dispatcher runs. With [reading], it opens chapters. */
internal class RestoreFixture(
    val path: String,
    val driver: RestoreDriver = RestoreDriver(),
    val available: Long = 128L shl 20,
    merge: MergePolicy? = null,
    val libraryDispatcher: CountingDispatcher? = null,
    reading: app.renkan.reader.PageReading? = null,
    multipleReaders: Boolean = false,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val libraryScope = libraryDispatcher?.let { CoroutineScope(SupervisorJob() + it) } ?: scope
    var pickArchive: suspend () -> app.renkan.library.access.LocalDocument? = { error("Unexpected archive") }
    val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
        override suspend fun pickArchive() = pickArchive.invoke()
        override suspend fun pickFolder() = error("Unexpected folder")
    }, NoGrants, libraryScope, app.renkan.library.index.LocalChapterIndexer(), {}, reading,
        open = { app.renkan.library.storage.LibraryDatabase.open(it, driver, PackageFormat.Apk) }, multipleReaders = multipleReaders)
    val directory = Path.of("$path.stages")
    var afterAdmission: () -> Unit = {}
    var afterConfirmation: suspend () -> Unit = {}
    var scratch = 1024L
    var largestFile = 16L shl 20
    var probe: suspend (RestoreUsage) -> RestoreSpace? = { RestoreSpace(64L shl 20, scratch) }
    var ids = { app.renkan.library.storage.ImportAttemptId.random() to app.renkan.library.storage.ImportCollectionId.random() }
    var mapping: suspend () -> Unit = {}
    var maps = 0
    val usage = mutableListOf<RestoreUsage>()
    val controller = RestoreController(library, directory, available, scope, RestoreCapacity { target, request ->
        check(target.database == Path.of(path) && target.staging == directory)
        usage.add(request)
        if (request.chapters > 50_000 || request.physicalBytes > largestFile) null else probe(request)
    }, afterAdmission = { afterAdmission() }, afterConfirmation = { afterConfirmation() }, ids = { ids() }, merge = merge) { file, preview, limits ->
        maps++
        mapping()
        check(file.limits === limits)
        freshRestoreOf(file, preview, limits)
    }

    suspend fun ready() {
        library.state.first { it.loaded && it.categoriesCurrent }
        controller.status.first { it !is RestoreStatus.Loading }
    }

    /**
     * Ends the controller and always closes the library and cancels [scope] and [libraryScope], even after a timeout,
     * keeping the first failure. Each blocking step has [timeoutMillis] of its own, which a caller's timeout can't shorten.
     */
    suspend fun end(timeoutMillis: Long = 5_000) = withContext(NonCancellable) {
        val reserved = runCatching {
            withTimeout(timeoutMillis) { controller.end() }
            controller.reservedBytes
        }
        val closed = runCatching { withTimeout(timeoutMillis) { library.close() } }
        scope.cancel()
        libraryScope.cancel()
        reserved.exceptionOrNull()?.let { failure ->
            closed.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        closed.getOrThrow()
        assertEquals(0L, reserved.getOrThrow())
    }

    fun window(bytes: ByteArray, declared: Long? = bytes.size.toLong()) = controller.openWindow { entry ->
        if (!entry.claim()) return@openWindow null
        object : PickedBackup {
            override suspend fun <T> read(block: suspend (InputStream, Long?) -> T) = bytes.inputStream().use { block(it, declared) }
        }
    }
}

internal suspend fun RestoreWindow.shown(): RestoreFrame = frame.first { it.state is BackupState.Shown }

/** Reviews the first frame that offers it, since one still checking a change ignores a review, and returns the actions of the frame that asks to confirm. */
internal suspend fun RestoreWindow.review(): RestoreActions {
    actions(frame.first { it.canReview }).review()
    return actions(frame.first { it.step == RestoreStep.Confirm })
}

class RestoreControllerTest {
    private fun fixture(block: suspend RestoreFixture.() -> Unit) = libraryTest { path -> fixture(path, block = block) }

    private suspend fun fixture(path: String, merge: MergePolicy? = null, available: Long = 128L shl 20, block: suspend RestoreFixture.() -> Unit) {
        withTimeout(15_000) {
            val f = RestoreFixture(path, available = available, merge = merge)
            try {
                f.ready()
                f.block()
            } finally {
                f.end()
            }
        }
    }

    @Test
    fun anEndThatStallsFailsInTimeAndStillClosesTheLibrary() = libraryTest { path ->
        val f = RestoreFixture(path)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val runner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(15_000) { f.ready() }
            f.probe = {
                entered.complete(Unit)
                // Blocks the thread, so that no cancellation ends the work before it is released.
                check(release.await(30, SECONDS))
                null
            }
            f.window(bytes).choose()
            withTimeout(15_000) { entered.await() }
            val ending = runner.async { runCatching { f.end(timeoutMillis = 200) } }
            val ended = withTimeoutOrNull(5_000) { ending.await() }
            assertNotNull(ended, "The end didn't return")
            val failure = ended.exceptionOrNull()
            assertTrue(failure is TimeoutCancellationException, "$failure")
            assertEquals(emptyList(), failure.suppressed.toList())
            assertFalse(f.scope.isActive)
        } finally {
            release.countDown()
            withContext(NonCancellable) {
                runCatching { withTimeout(5_000) { f.controller.end() } }
                runCatching { withTimeout(5_000) { f.library.close() } }
                f.scope.cancel()
                runner.cancel()
            }
        }
    }

    private val bytes = proto {
        series(7, "same") {
            text(3, "Listed")
            text(110, "original")
            chapter("c") { varint(5, 1) }
        }
        generatedSearch(8, query = "private-control", filters = "[]")
    }

    @Test
    fun inlineCancellationCannotClearTheReplacementFrame() = fixture {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Pair<RestoreFrame, PreviewWork>>()
        lateinit var w: RestoreWindow
        w = controller.openWindow { entry ->
            check(entry.claim())
            if (!waiting.isCompleted) suspendCancellableCoroutine<Nothing> { picker ->
                picker.invokeOnCancellation {
                    w.choose()
                    replacement.complete(w.frame.value to w.current())
                }
                waiting.complete(Unit)
            }
            entered.complete(Unit)
            release.await()
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T) =
                    bytes.inputStream().use { block(it, bytes.size.toLong()) }
            }
        }
        w.choose()
        waiting.await()
        val old = w.current()
        try {
            w.close()
            val (choosing, current) = replacement.await()
            entered.await()
            old.end()
            assertTrue(current !== old && w.current() === current && controller.current() === current)
            assertEquals(BackupState.Working(PreviewStep.Choosing), choosing.state)
            assertTrue(w.frame.value === choosing)
        } finally {
            release.complete(Unit)
        }
        w.shown()
    }

    private enum class Exit { Close, Work, Dispose, Shutdown }

    @Test
    fun closeReleasesOwnershipBeforeProviderCancellation() = cancellationBarrier(Exit.Close)

    @Test
    fun endingCapturedWorkReleasesOwnershipBeforeProviderCancellation() = cancellationBarrier(Exit.Work)

    @Test
    fun disposalReleasesOwnershipBeforeProviderCancellation() = cancellationBarrier(Exit.Dispose)

    @Test
    fun shutdownReleasesOwnershipBeforeProviderCancellation() = cancellationBarrier(Exit.Shutdown)

    private fun cancellationBarrier(exit: Exit) = fixture {
        val reading = CompletableDeferred<Unit>()
        val cancelling = CompletableDeferred<Unit>()
        val release = Gate("the provider's cancellation")
        val w = controller.openWindow { entry ->
            check(entry.claim())
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T = suspendCancellableCoroutine { provider ->
                    provider.invokeOnCancellation {
                        cancelling.complete(Unit)
                        release.pass(10.seconds)
                    }
                    reading.complete(Unit)
                }
            }
        }
        val observer = window(bytes)
        w.choose()
        reading.await()
        val captured = w.current()
        val closing = scope.launch(Dispatchers.IO) {
            when (exit) {
                Exit.Close -> w.close()
                Exit.Work -> captured.end()
                Exit.Dispose -> w.dispose()
                Exit.Shutdown -> controller.end()
            }
        }
        try {
            cancelling.await()
            val acquired = CompletableDeferred<Unit>()
            scope.launch(Dispatchers.IO) {
                observer.dispose()
                acquired.complete(Unit)
            }
            assertTrue(withTimeoutOrNull(2_000) { acquired.await() } != null, "Provider cleanup held the ownership lock")
        } finally {
            release.release()
            closing.join()
        }
        release.open()
        captured.end()
        if (exit == Exit.Dispose || exit == Exit.Shutdown) {
            w.choose()
            assertTrue(controller.current() === captured)
        }
    }

    @Test
    fun bothWindowsStayFinishingThroughAQueuedRefresh() = blockedRefresh(ReceiptAt.Absent)

    @Test
    fun receiptAtReviewStaysFinishingUntilRefreshCompletes() = blockedRefresh(ReceiptAt.Review)

    @Test
    fun receiptAtConfirmationStaysFinishingUntilRefreshCompletes() = blockedRefresh(ReceiptAt.Confirmation)

    private enum class ReceiptAt { Absent, Review, Confirmation }

    private fun blockedRefresh(existing: ReceiptAt) = fixture {
        val attempt = ImportFixture.attempt(
            sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(),
            groups = ImportGroup.entries.toSet() - ImportGroup.SavedSearches,
        )
        ids = { attempt.id to attempt.collection }
        suspend fun seed() {
            library.openDatabase().write { it.imports.restoreFresh(attempt, ImportFixture.restore(), ImportFixture.at) }
        }
        val owner = window(bytes)
        val other = window(bytes)
        val before = other.current()
        val reading = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        owner.choose()
        val displayed = owner.frame.first { it.canReview }
        driver.beforeListing = {
            reading.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            throw java.io.IOException()
        }
        try {
            if (existing == ReceiptAt.Review) seed()
            owner.actions(displayed).review()
            if (existing != ReceiptAt.Review) {
                val confirm = owner.actions(owner.frame.first { it.step == RestoreStep.Confirm })
                if (existing == ReceiptAt.Confirmation) seed()
                confirm.confirm()
            }
            reading.await()
            assertTrue(owner.status.value == RestoreStatus.Finishing)
            assertTrue(other.status.value == RestoreStatus.Finishing)
            other.choose()
            assertTrue(other.current() === before)
            val quit = scope.launch(Dispatchers.Unconfined) { controller.end() }
            assertFalse(quit.isCompleted)
            assertTrue(other.status.value == RestoreStatus.Finishing)
            release.countDown()
            quit.join()
        } finally {
            release.countDown()
        }
        assertTrue(other.status.value is RestoreStatus.Imported)
        assertFalse(library.state.value.categoriesCurrent)
        assertEquals(if (existing == ReceiptAt.Absent) 1 else 0, maps)
        assertEquals(1, driver.writes)
    }


    @Test
    fun queuedPickerChecksOwnershipAtDispatch() = fixture {
        val queued = CompletableDeferred<() -> Unit>()
        val completed = CompletableDeferred<Unit>()
        var opened = 0
        val a = controller.openWindow { entry ->
            queued.complete {
                if (entry.claim()) opened++
                completed.complete(Unit)
            }
            completed.await()
            null
        }
        a.choose()
        val dispatch = queued.await()
        val b = window(bytes)
        afterAdmission = { java.awt.EventQueue.invokeAndWait { dispatch() } }
        b.choose()
        b.shown()
        assertEquals(0, opened)
    }

    @Test
    fun pickerClaimIsSingleUseAndALateResultCannotBeRead() = fixture {
        val queued = CompletableDeferred<() -> Unit>()
        val dispatched = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var entered = 0
        var reads = 0
        val a = controller.openWindow { entry ->
            queued.complete {
                repeat(2) { if (entry.claim()) entered++ }
                dispatched.complete(Unit)
            }
            dispatched.await()
            withContext(NonCancellable) { release.await() }
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T {
                    reads++
                    error("Superseded provider")
                }
            }
        }
        try {
            a.choose()
            val dispatch = queued.await()
            java.awt.EventQueue.invokeAndWait { dispatch() }
            val captured = a.current()
            val b = window(bytes)
            afterAdmission = {
                release.complete(Unit)
                runBlocking { withTimeout(5_000) { captured.end() } }
            }
            b.choose()
            b.shown()
            assertEquals(0, reads)
            assertEquals(1, entered)
            assertEquals(0, maps)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun unclaimedResultCannotOpenItsProvider() = fixture {
        var reads = 0
        val w = controller.openWindow {
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T {
                    reads++
                    error("No dispatch")
                }
            }
        }
        w.choose()
        w.frame.first { it.state is BackupState.Idle }
        assertEquals(0, reads)
    }

    @Test
    fun supersededBeforePickerEntryDoesNotAskForAFile() = fixture {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val a = controller.openWindow { entry ->
            if (!entry.claim()) return@openWindow null
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        }
        var picks = 0
        val b = controller.openWindow { entry -> if (entry.claim()) picks++; null }
        val c = window(bytes)
        try {
            a.choose()
            entered.await()
            b.choose()
            val captured = b.current()
            afterAdmission = {
                release.complete(Unit)
                runBlocking { withTimeout(5_000) { captured.end() } }
            }
            c.choose()
            c.shown()
            assertEquals(0, picks)
            assertTrue(c.current() === controller.current())
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun occupiedAfterReviewIsNotAnAttemptOrReceipt() = fixture {
        val w = window(bytes)
        w.choose()
        val confirm = w.review()
        val before = library.restoreLifetime
        library.openDatabase().write { it.createCategory("Other") }
        confirm.confirm()
        w.frame.first { it.state is BackupState.Idle }
        w.current().end()
        assertEquals(before, library.restoreLifetime)
        assertTrue(controller.status.value == RestoreStatus.Empty)
        assertEquals(RestoreStep.Refused, w.frame.value.step)
        assertEquals(BackupState.Idle(PreviewProblem.LibraryChanged), w.frame.value.state)
        assertEquals(0, maps)
        assertEquals(0, driver.writes)
    }

    @Test
    fun queuedListingOnlyEntersAfterRestoreReleasesItsCharges() = fixture {
        val inside = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        driver.beforeCommit = {
            inside.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        val w = window(bytes)
        val atEntry = CompletableDeferred<Long>()
        val atRead = CompletableDeferred<Long>()
        driver.beforeListing = { atRead.complete(controller.reservedBytes) }
        try {
            w.choose()
            w.review().confirm()
            inside.await()
            scope.launch(Dispatchers.Unconfined) {
                val gate = library.RestoreListing()
                try {
                    gate.write(-1, probe = { atEntry.complete(controller.reservedBytes) }, promote = { false }) {
                        error("No second write")
                    }
                } finally {
                    gate.release()
                }
            }
            library.retryListing()
        } finally {
            release.countDown()
        }
        assertEquals(0L, atEntry.await())
        assertEquals(0L, atRead.await())
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals(1, driver.writes)
    }

    @Test
    fun closingWaitsForAnAdmittedRestoreWrite() = fixture {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gate = library.RestoreListing()
        val write = scope.async {
            try {
                gate.write(library.state.value.listingVersion, probe = {}, promote = { true }) {
                    entered.complete(Unit)
                    release.await()
                    runCatching { library.outsideTitles(null, 0) }
                }
            } finally {
                gate.release()
            }
        }
        entered.await()
        val closing = library.closeInBackground()
        try {
            assertEquals(null, withTimeoutOrNull(500) { closing.join() })
        } finally {
            release.complete(Unit)
        }
        assertTrue(checkNotNull(write.await()).isSuccess)
        closing.join()
    }

    @Test
    fun aRestoreWriteAfterClosingIsRefused() = fixture {
        val version = library.state.value.listingVersion
        library.closeInBackground().join()
        var promoted = false
        var applied = false
        val gate = library.RestoreListing()
        val written = try {
            gate.write(version, probe = {}, promote = { promoted = true; true }) { applied = true }
        } finally {
            gate.release()
        }
        assertEquals(null, written)
        assertFalse(promoted)
        assertFalse(applied)
    }

    @Test
    fun quitDuringPreparationDrainsChargesAndRefusesLaterChoices() = fixture {
        val ready = CompletableDeferred<Unit>()
        probe = {
            if (it.phase == RestorePhase.Commit) {
                ready.complete(Unit)
                awaitCancellation()
            }
            RestoreSpace(64L shl 20, 1024)
        }
        val w = window(bytes)
        w.choose()
        w.review().confirm()
        ready.await()
        assertEquals((64L shl 20) + 1024, controller.reservedBytes)
        controller.end()
        val work = controller.current()
        w.choose()
        assertTrue(work === controller.current())
        assertEquals(0L, controller.reservedBytes)
        assertEquals(1, maps)
        assertEquals(0, driver.writes)
    }

    @Test
    fun staleAppAndCloseCallbacksCannotAnswerOrEndAReplacement() = fixture {
        val w = window(proto { series(7, "same") { varint(106, 5) } })
        w.choose()
        val old = w.actions(w.frame.first { it.state is BackupState.AppNeeded })
        val oldWork = w.current()
        w.choose()
        val second = w.frame.first { it.state is BackupState.AppNeeded }
        old.readAs(AndroidBackupApp.Mihon)
        old.close()
        oldWork.end()
        assertTrue(w.frame.value === second)
        w.actions(second).readAs(AndroidBackupApp.Komikku)
        w.review().confirm()
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals("komikku", library.openDatabase().read { it.imports.receipts().single().attempt.app })
    }

    @Test
    fun sameIdDifferentAttemptNeverMapsOrReplaces() = fixture {
        val attempt = ImportFixture.attempt()
        ids = { attempt.id to attempt.collection }
        val w = window(bytes)
        w.choose()
        val confirm = w.review()
        library.openDatabase().write { it.imports.restoreFresh(attempt, ImportFixture.restore(), ImportFixture.at) }
        confirm.confirm()
        controller.status.first { it == RestoreStatus.Conflict }
        assertEquals(0, maps)
        assertEquals(1, driver.writes)
        assertTrue(library.openDatabase().read { it.imports.receipts().single().attempt == attempt })
    }

    @Test
    fun aFreshRestoreRefusedForAChapterOpeningInItsOwnWindowSaysToCloseIt() = libraryTest { path ->
        withTimeout(15_000) {
            val pages = Files.createTempDirectory("renkan-fresh-reading")
            val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(pages, Long.MAX_VALUE)), DesktopPageImaging())
            val f = RestoreFixture(path, reading = reading, multipleReaders = true)
            try {
                f.ready()
                with(f) {
                    val w = window(bytes)
                    w.choose()
                    val confirm = w.review()
                    // The write's last check runs once it holds the listing, so a chapter that starts to open then waits for it.
                    val opening = CompletableDeferred<Deferred<ReaderHandle?>>()
                    probe = { request ->
                        if (request.phase == RestorePhase.Commit && !opening.isCompleted) {
                            opening.complete(scope.async(start = CoroutineStart.UNDISPATCHED) { library.openReader(ChapterId("unlisted")) })
                        }
                        RestoreSpace(64L shl 20, scratch)
                    }
                    confirm.confirm()
                    val refused = w.frame.first { (it.state as? BackupState.Idle)?.problem != null }
                    assertEquals(PreviewProblem.ReadersOpen, (refused.state as BackupState.Idle).problem)
                    assertEquals(RestoreStep.Refused, refused.step)
                    assertEquals(0, driver.writes)
                    assertEquals(null, opening.await().await())
                    assertTrue(library.openDatabase().read { it.imports.isFresh() })
                }
            } finally {
                f.end()
                pages.toFile().deleteRecursively()
            }
        }
    }

    @Test
    fun optInUsesChargedValidationAndReleasesBeforeListing() = fixture {
        val w = window(bytes)
        w.choose()
        val first = w.shown()
        val id = (first.state as BackupState.Shown).result
        w.select(id, PreviewGroup.SavedSearches, true)
        val selected = w.frame.first { it.canReview && it.revision == 1L }
        w.actions(selected).review()
        val confirm = w.actions(w.frame.first { it.step == RestoreStep.Confirm })
        var atCommit = -1L
        var atListing = -1L
        driver.beforeCommit = { atCommit = controller.reservedBytes }
        driver.beforeListing = { atListing = controller.reservedBytes }
        confirm.confirm()
        controller.status.first { it is RestoreStatus.Imported }
        w.current().end()
        assertEquals((64L shl 20) + 1024, atCommit)
        assertEquals(0L, atListing)
        val measured = usage.single { it.phase == RestorePhase.Commit }
        assertTrue(measured.searchWork > 0)
        assertEquals(1, measured.selectedSearches)
        assertEquals(1, measured.acceptedSearches)
        val receipt = library.openDatabase().read { it.imports.receipts().single() }
        assertTrue(ImportGroup.SavedSearches in receipt.attempt.groups)
        assertEquals(mapOf(ImportOutcome.Stored to 1), receipt.counts[ImportRecord.SavedSearch])
    }

    @Test
    fun stagingNeverWritesBeyondTheAdmittedSize() = fixture {
        for (declared in listOf(1L, 0L, bytes.size - 1L, bytes.size + 1L, Long.MAX_VALUE, null, bytes.size.toLong())) {
            var largest = 0L
            var closed = false
            var measuredAtClose = false
            val phases = usage.size
            val w = controller.openWindow { entry ->
                if (!entry.claim()) return@openWindow null
                object : PickedBackup {
                    override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T {
                        fun measure(): Boolean = java.nio.file.Files.list(directory).use { files ->
                            val sizes = files.toList().map(java.nio.file.Files::size)
                            largest = maxOf(largest, sizes.maxOrNull() ?: 0)
                            sizes.isNotEmpty()
                        }
                        val input = object : java.io.ByteArrayInputStream(bytes) {
                            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                                measure()
                                return super.read(buffer, offset, minOf(length, 3))
                            }

                            override fun close() {
                                if (!closed) measuredAtClose = measure()
                                closed = true
                            }
                        }
                        return input.use { block(it, declared) }
                    }
                }
            }
            w.choose()
            val frame = w.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
            assertTrue(closed)
            assertEquals(declared != Long.MAX_VALUE, measuredAtClose, "The copy of $declared bytes was not measured before its deletion")
            assertTrue(java.nio.file.Files.list(directory).use { it.findAny().isEmpty })
            assertTrue(largest <= (declared ?: bytes.size.toLong()), "Wrote $largest bytes after admitting $declared")
            if (declared == null || declared == bytes.size.toLong()) {
                assertTrue(frame.state is BackupState.Shown)
                assertEquals(bytes.size.toLong(), largest)
            } else {
                assertEquals(RestoreStep.Refused, frame.step)
                assertTrue(usage.drop(phases).none { it.phase == RestorePhase.Decode })
            }
            w.current().end()
        }
        assertEquals(0, maps)
    }

    @Test
    fun staleResidentListingCannotBeAdmittedAsEmpty() = fixture {
        driver.beforeListing = { throw java.io.IOException() }
        library.retryListing()
        library.state.first { !it.categoriesCurrent }
        val w = window(bytes)
        w.choose()
        val result = w.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
        assertEquals(RestoreStep.Refused, result.step)
        assertEquals(BackupState.Idle(PreviewProblem.Unavailable), result.state)
        assertTrue(usage.isEmpty())
        assertEquals(0, maps)
    }

    @Test
    fun capacityHasToFitLiveLeasesBeforeCopyAndAfterPreparation() = fixture {
        probe = { RestoreSpace(128L shl 20, 1) }
        val w = window(bytes)
        w.choose()
        val refused = w.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
        assertEquals(RestoreStep.Refused, refused.step)
        assertEquals(listOf(RestorePhase.Stage), usage.map { it.phase })
        probe = { RestoreSpace(64L shl 20, if (it.phase == RestorePhase.Commit) 2048 else 1024) }
        w.choose()
        w.review().confirm()
        w.frame.first { it.step == RestoreStep.Refused }
        assertEquals(1, maps)
        assertEquals(0, driver.writes)
        assertTrue(library.openDatabase().read { it.imports.isFresh() })
    }

    @Test
    fun staleListingDoesNotRenewReviewOnAPageRequest() = fixture {
        val w = window(bytes)
        w.choose()
        val old = w.review()
        val version = library.state.value.listingVersion
        library.retryListing()
        library.state.first { it.listingVersion != version }
        val refreshed = w.frame.first { it.canReview }
        old.confirm()
        w.showPage(1)
        val after = w.frame.first { it !== refreshed && it.state is BackupState.Shown }
        assertTrue(after.canReview)
        assertEquals(0, maps)
        w.current().end()
    }

    @Test
    fun unknownSizeGzipBindsBothPassesAndExplicitChoice() = fixture {
        val raw = proto { series(7, "a") { text(3, "One"); varint(106, 5) } }
        val gzip = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(raw) }
        }.toByteArray()
        val w = window(gzip, null)
        w.choose()
        val app = w.frame.first { it.state is BackupState.AppNeeded }
        w.actions(app).readAs(AndroidBackupApp.Komikku)
        w.review().confirm()
        controller.status.first { it is RestoreStatus.Imported }
        val passes = usage.filter { it.phase == RestorePhase.Decode }
        assertEquals(listOf(1, 2), passes.map { it.pass })
        assertTrue(passes.all { it.inflatedBytes == raw.size.toLong() && it.physicalBytes == gzip.size.toLong() && it.records > 0 })
        val attempt = library.openDatabase().read { it.imports.receipts().single().attempt }
        assertEquals("komikku", attempt.app)
        assertTrue(attempt.sha256.hex == MessageDigest.getInstance("SHA-256").digest(gzip).toHexString())
    }

    @Test
    fun listingChangeDuringStageSpaceCheckIsUnavailable() = fixture {
        val w = duringSpaceCheck(RestorePhase.Stage) { relist(current = true) }
        val result = w.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
        assertEquals(BackupState.Idle(PreviewProblem.Unavailable), result.state)
        assertEquals(RestoreStep.Refused, result.step)
        assertEquals(listOf(RestorePhase.Stage), usage.map { it.phase })
        assertEquals(0, maps)
        assertEquals(0, driver.writes)
    }

    @Test
    fun unchangedListingDuringStageSpaceCheckAllowsPreview() = fixture {
        val w = duringSpaceCheck(RestorePhase.Stage) {}
        val result = w.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
        assertIs<BackupState.Shown>(result.state)
        assertTrue(result.canReview)
        w.current().end()
    }

    @Test
    fun outsideTitleShownDuringStageSpaceCheckIsUnavailable() = libraryTest { path ->
        withTimeout(30_000) {
            val outside = seedLinkableOutsideTitle(path)
            val root = Files.createTempDirectory("renkan-outside-reading")
            val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE)), DesktopPageImaging())
            val f = RestoreFixture(path, reading = reading)
            try {
                f.ready()
                with(f) {
                    val chapter = assertNotNull(library.outsideDetails(outside, null, 0)).chapters.rows.single()
                    val file = root.resolve("Outside.cbz")
                    Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", RealImages.stripedPng(800, 1200, band = 1200, first = 1), TestZip.DEFLATED))))
                    pickArchive = { PathDocuments.describe(file) }
                    val before = library.state.first { it.loaded && it.categoriesCurrent && it.activity == null }.listingVersion
                    library.linkFile(chapter, null, before, Agreement())
                    library.state.first { it.listingVersion > before && it.notice == "Linked 1 chapter." }

                    val w = duringSpaceCheck(RestorePhase.Stage) {
                        val version = library.state.value.listingVersion
                        assertNull(library.state.value.unlisted)
                        // A title outside the library opens without a new listing, so only the edition on show changes.
                        assertNotNull(library.openReader(chapter.id))
                        val shown = library.state.first { it.unlisted != null }
                        assertEquals(outside, shown.unlisted?.id)
                        assertEquals(version, shown.listingVersion)
                    }
                    val result = w.frame.first { it.state is BackupState.Shown || it.step == RestoreStep.Refused }
                    assertEquals(BackupState.Idle(PreviewProblem.Unavailable), result.state)
                    assertEquals(RestoreStep.Refused, result.step)
                    assertEquals(listOf(RestorePhase.Stage), usage.map { it.phase })
                    assertEquals(0, maps)
                }
            } finally {
                f.end()
                root.toFile().deleteRecursively()
            }
        }
    }

    /** A title from a backup, outside the library, with one chapter that has no pages until a file is linked to it. */
    private suspend fun seedLinkableOutsideTitle(path: String): EditionId {
        val title = ImportFixture.title("/outside", source = "0", added = false, chapters = listOf(ImportFixture.chapter("/a")))
        val counts = mapOf(ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        return withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(listOf(title), counts, categories = emptyList()), ImportFixture.at) }
            db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.single { reader.chapters(it.id).isNotEmpty() }.id }
        }
    }

    @Test
    fun listChangeWhilePreparingRejectsBeforeMapping() = fixture {
        checkRelistDuringPrepare(current = true, expected = PreviewProblem.LibraryChanged)
    }

    @Test
    fun failedListingDuringPrepareSpaceCheckIsUnavailable() = fixture {
        checkRelistDuringPrepare(current = false, expected = PreviewProblem.Unavailable)
    }

    private suspend fun RestoreFixture.checkRelistDuringPrepare(current: Boolean, expected: PreviewProblem) {
        // If requireSpace misses the change, fail the lease before the later consent check can give the same refusal.
        val w = duringSpaceCheck(RestorePhase.Prepare, RestoreSpace(available, 1)) { relist(current) }
        val refused = w.frame.first { it.state is BackupState.Idle }
        assertEquals(BackupState.Idle(expected), refused.state)
        assertEquals(RestoreStep.Refused, refused.step)
        assertEquals(0, maps)
        assertEquals(0, driver.writes)
    }

    private suspend fun RestoreFixture.relist(current: Boolean) {
        if (!current) driver.beforeListing = { throw java.io.IOException() }
        val version = library.state.value.listingVersion
        library.retryListing()
        val latest = library.state.first { it.listingVersion != version }
        assertTrue(latest.loaded)
        assertEquals(current, latest.categoriesCurrent)
    }

    private suspend fun RestoreFixture.duringSpaceCheck(
        phase: RestorePhase,
        space: RestoreSpace = RestoreSpace(64L shl 20, scratch),
        change: suspend () -> Unit,
    ): RestoreWindow {
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val admit = probe
        probe = {
            if (it.phase == phase) {
                paused.complete(Unit)
                resume.await()
                space
            } else admit(it)
        }
        val w = window(bytes)
        w.choose()
        if (phase == RestorePhase.Prepare) w.review().confirm()
        paused.await()
        try {
            change()
        } finally {
            resume.complete(Unit)
        }
        return w
    }

    @Test
    fun anOccupiedLibraryWhoseListingFailsAfterConfirmationIsUnavailable() = fixture {
        val w = window(bytes)
        w.choose()
        val confirm = w.review()
        afterConfirmation = {
            library.openDatabase().write { it.createCategory("Other") }
            driver.beforeListing = { throw java.io.IOException() }
            library.retryListing()
            library.state.first { !it.categoriesCurrent }
        }
        confirm.confirm()
        val refused = withTimeout(5_000) { w.frame.first { it.step == RestoreStep.Refused } }
        assertEquals(BackupState.Idle(PreviewProblem.Unavailable), refused.state)
        assertEquals(0, maps)
        assertEquals(0, driver.writes)
    }

    @Test
    fun aListingChangeDuringMappingRefusesTheReviewedImport() = fixture {
        checkRelistDuringMapping(PreviewProblem.LibraryChanged)
    }

    @Test
    fun aFailedListingDuringMappingLeavesTheLibraryUnavailable() = fixture {
        driver.beforeListing = { throw java.io.IOException() }
        checkRelistDuringMapping(PreviewProblem.Unavailable)
    }

    private suspend fun RestoreFixture.checkRelistDuringMapping(expected: PreviewProblem) {
        mapping = {
            val version = library.state.value.listingVersion
            library.retryListing()
            library.state.first { it.listingVersion != version }
        }
        val w = window(bytes)
        w.choose()
        w.review().confirm()
        val refused = withTimeout(5_000) { w.frame.first { it.step == RestoreStep.Refused } }
        assertEquals(BackupState.Idle(expected), refused.state)
        assertEquals(1, maps)
        assertEquals(0, driver.writes)
    }

    @Test
    fun receiptBeforeMappingReturnsHistoricalFactsAndRefreshesTheLibrary() = fixture {
        val attempt = ImportFixture.attempt(
            sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(),
            groups = ImportGroup.entries.toSet() - ImportGroup.SavedSearches,
        )
        ids = { attempt.id to attempt.collection }
        val w = window(bytes)
        w.choose()
        val action = w.review()
        val before = library.restoreLifetime
        val receipt = library.openDatabase().write { it.imports.restoreFresh(attempt, ImportFixture.restore(), ImportFixture.at) }
        action.confirm()
        val recorded = controller.status.first { it is RestoreStatus.Imported } as RestoreStatus.Imported
        controller.current().end()
        assertEquals(0, maps)
        assertEquals(1, driver.writes)
        assertTrue(recorded.discrepancy)
        assertEquals(receipt.appliedAt, recorded.at)
        assertEquals(receipt.counts, recorded.counts)
        assertTrue(library.restoreLifetime != before)
        assertTrue(library.state.value.editions.isNotEmpty())
    }

    @Test
    fun pageAloneDoesNotRevokeConsent() = fixture {
        val preparing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        probe = {
            if (it.phase == RestorePhase.Prepare) {
                preparing.complete(Unit)
                release.await()
            }
            RestoreSpace(64L shl 20, 1024)
        }
        val w = window(proto { repeat(51) { series(7, "title-$it") } })
        w.choose()
        val confirm = w.review()
        w.showPage(1)
        w.frame.first { (it.state as? BackupState.Shown)?.preview?.titles?.index == 1 }
        confirm.confirm()
        preparing.await()
        assertEquals(RestoreStep.Preparing, w.frame.value.step)
        release.complete(Unit)
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals(1, maps)
    }

    @Test
    fun freshAgreementIncludesTheStoredTime() = fixture {
        driver.changeTime = true
        val w = window(bytes)
        w.choose()
        w.review().confirm()
        val result = controller.status.first { it == RestoreStatus.NotApplied || it is RestoreStatus.Imported }
        assertTrue(result == RestoreStatus.NotApplied)
        assertTrue(library.openDatabase().read { it.imports.isFresh() })
    }

    @Test
    fun confirmedBytesSurviveReopenWithSearchesOff() = libraryTest { path ->
        val f = RestoreFixture(path)
        try {
            withTimeout(15_000) {
                f.ready()
                val window = f.window(bytes)
                window.choose()
                val action = window.review()
                action.confirm()
                action.confirm()
                f.controller.status.first { it is RestoreStatus.Imported }
                assertEquals(1, f.maps)
            }
        } finally {
            f.end()
        }
        withLibrary(path) { db ->
            db.read { reader ->
                val receipt = reader.imports.receipts().single()
                assertEquals(ImportGroup.entries.toSet() - ImportGroup.SavedSearches, receipt.attempt.groups)
                assertEquals(null, receipt.attempt.app)
                assertEquals(1, receipt.attempt.adapterVersion)
                assertTrue(receipt.attempt.sha256.hex == MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
                assertEquals(mapOf(ImportOutcome.NotSelected to 1), receipt.counts[ImportRecord.SavedSearch])
                val id = reader.editions(reader.series().single().id).single().id
                assertTrue(reader.imports.title(id)?.facts?.notes == "original")
                assertTrue(reader.isBookmarked(reader.chapters(id).single().id))
            }
        }
        val restarted = RestoreFixture(path)
        try {
            withTimeout(10_000) { restarted.ready() }
            assertTrue(restarted.controller.status.value is RestoreStatus.Imported)
            assertEquals(0, restarted.maps)
        } finally {
            restarted.end()
        }
    }

    @Test
    fun oldWindowAndRevertedSelectionCannotConfirm() = fixture {
        val a = window(bytes)
        val b = window(bytes)
        a.choose()
        val old = a.review()
        val captured = a.current()
        b.choose()
        val shown = b.shown()
        old.close()
        old.confirm()
        captured.end()
        assertTrue(b.frame.value === shown)
        val prior = b.review()
        val result = (shown.state as BackupState.Shown).result
        b.select(result, PreviewGroup.SavedSearches, true)
        // A selection is made on the frame on show, and one replaced meanwhile by the checked revision is ignored.
        b.frame.first { it.revision == 1L && it.canReview }
        b.select(result, PreviewGroup.SavedSearches, false)
        b.frame.first { it.revision == 2L && it.state is BackupState.Shown && it.canReview }
        prior.confirm()
        assertEquals(0, maps)
        assertTrue(library.openDatabase().read { it.imports.isFresh() })
        val fresh = b.review()
        prior.confirm()
        assertEquals(RestoreStep.Confirm, b.frame.value.step)
        fresh.confirm()
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals(1, maps)
    }

    @Test
    fun rawUnknownLengthCannotBeReviewed() = fixture {
        val raw = window(bytes, null)
        raw.choose()
        val shown = raw.shown()
        assertFalse(shown.canReview)
        raw.actions(shown).review()
        raw.actions(shown).confirm()
        raw.current().end()
        assertEquals(0, maps)
        assertTrue(library.openDatabase().read { it.imports.isFresh() })
    }

    @Test
    fun fullPreviewLeaseAdmitsTheRemainingBudgetAndRefusesOneByteMore() = fixture {
        val limits = PreviewLimits.within(available)
        val full = limits.reservedBytes
        assertTrue(limits.backup.maxRecords < BackupLimits().maxRecords)
        val remaining = available - full
        fun RestoreUsage.preview() = if (phase == RestorePhase.Stage) RestoreSpace(1, 1) else RestoreSpace(full - 1, 1)

        probe = {
            if (it.phase == RestorePhase.Prepare) RestoreSpace(full, remaining + 1)
            else it.preview()
        }
        val w = window(bytes)
        w.choose()
        val first = w.frame.first { it.step == RestoreStep.Refused || it.state is BackupState.Shown }
        assertEquals(RestoreStep.Preview, first.step)
        val confirmation = w.review()
        assertEquals(full, controller.reservedBytes)
        confirmation.confirm()
        val result = w.frame.first { it.state is BackupState.Idle }
        assertEquals(RestoreStep.Refused, result.step)
        assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), result.state)
        assertEquals(RestorePhase.Prepare, usage.last().phase)
        assertEquals(0, maps)
        assertEquals(0, driver.writes)
        assertEquals(0L, controller.reservedBytes)
        assertTrue(library.openDatabase().read { it.imports.isFresh() && it.imports.receipts().isEmpty() })

        probe = {
            if (it.phase == RestorePhase.Prepare || it.phase == RestorePhase.Commit) RestoreSpace(full, remaining)
            else it.preview()
        }
        var reservedWhileMapping = 0L
        mapping = { reservedWhileMapping = controller.reservedBytes }
        w.choose()
        val exact = w.review()
        assertEquals(full, controller.reservedBytes)
        exact.confirm()
        assertEquals(RestoreStep.Preview, w.frame.first { it.state is BackupState.Idle }.step)
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals(available, reservedWhileMapping)
        assertEquals(1, maps)
        assertEquals(1, driver.writes)
    }

    @Test
    fun chapterLimitsApplyAtAnalysisAndAgainBeforeCommit() = fixture {
        val input = proto {
            series(7, "first") {
                chapter("a")
                chapter("b")
            }
            series(7, "second") { chapter("c") }
        }
        val w = window(input)
        fun RestoreUsage.admit(total: Long, largest: Int) =
            if (chapters > total || maxChapters > largest) null else RestoreSpace(64L shl 20, scratch)

        probe = { it.admit(total = 2, largest = 2) }
        w.choose()
        val refused = w.frame.first { it.step == RestoreStep.Refused || it.state is BackupState.Shown }
        assertEquals(RestoreStep.Refused, refused.step)
        assertEquals(RestorePhase.Analyse, usage.last().phase)
        assertEquals(3L, usage.last().chapters)
        assertEquals(2, usage.last().maxChapters)
        assertEquals(0, maps)
        assertEquals(0L, controller.reservedBytes)

        probe = { it.admit(total = 3, largest = if (it.phase == RestorePhase.Commit) 1 else 2) }
        w.choose()
        w.review().confirm()
        assertEquals(RestoreStep.Refused, w.frame.first { it.state is BackupState.Idle }.step)
        assertEquals(RestorePhase.Commit, usage.last().phase)
        assertEquals(3L, usage.last().chapters)
        assertEquals(2, usage.last().maxChapters)
        assertEquals(1, maps)
        assertEquals(0, driver.writes)
        assertEquals(0L, controller.reservedBytes)

        probe = { it.admit(total = 3, largest = 2) }
        w.choose()
        w.review().confirm()
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals(1, driver.writes)
    }

    @Test
    fun fullDatabaseRollsBackBeforeAnotherRestoreAfterReopen() = libraryTest { path ->
        val input = proto { series(7, "s") { text(3, "x".repeat(64 * 1024)) } }
        fixture(path) {
            val failure = CompletableDeferred<SQLiteException>()
            driver.limitSeriesInsert = failure
            val w = window(input)
            w.choose()
            w.review().confirm()
            val result = controller.status.first { it != RestoreStatus.Empty && it != RestoreStatus.Finishing }
            assertEquals(RestoreStatus.NotApplied, result)
            assertTrue(failure.isCompleted)
            assertTrue("full" in failure.await().message.orEmpty())
            assertEquals(1, driver.writes)
        }
        assertEquals(emptyList(), libraryRows(path))
        assertEquals(emptyList(), integrityProblems(path))
        fixture(path) {
            assertEquals(RestoreStatus.Empty, controller.status.value)
            assertTrue(library.openDatabase().read { it.imports.isFresh() && it.imports.receipts().isEmpty() })
            val w = window(input)
            w.choose()
            w.review().confirm()
            controller.status.first { it is RestoreStatus.Imported }
        }
        withLibrary(path) { db ->
            db.read {
                assertEquals(1, it.imports.receipts().size)
                assertEquals(1, it.series().size)
            }
        }
    }

    @Test
    fun lostAcknowledgementAndFailedReadRequireReceiptOnlyRetry() = fixture {
        driver.afterCommit = {
            driver.refuseReceipt = true
            throw kotlinx.coroutines.CancellationException()
        }
        val a = window(bytes)
        a.choose()
        a.review().confirm()
        controller.status.first { it == RestoreStatus.Unknown }
        controller.current().end()
        assertTrue(controller.status.value == RestoreStatus.Unknown)
        val b = window(bytes)
        b.choose()
        assertTrue(b.frame.value.state is BackupState.Idle)
        driver.refuseReceipt = false
        val reading = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        driver.beforeListing = {
            reading.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            b.checkAgain()
            reading.await()
            assertTrue(a.status.value == RestoreStatus.Finishing)
            assertTrue(b.status.value == RestoreStatus.Finishing)
        } finally {
            release.countDown()
        }
        controller.status.first { it is RestoreStatus.Imported }
        b.checkAgain()
        assertEquals(1, maps)
        assertEquals(1, driver.writes)
        assertEquals(1, library.openDatabase().read { it.imports.receipts().size })
    }

    @Test
    fun failedRollbackNeedsAReopenToProveAbsence() = libraryTest { path ->
        val stuck = RestoreFixture(path)
        try {
            withTimeout(15_000) {
                stuck.ready()
                stuck.driver.beforeCommit = { throw java.io.IOException() }
                stuck.driver.refuseRollback = true
                val w = stuck.window(bytes)
                w.choose()
                w.review().confirm()
                w.status.first { it == RestoreStatus.Unknown }
                stuck.controller.current().end()
                val retrying = CompletableDeferred<Unit>()
                val release = java.util.concurrent.CountDownLatch(1)
                stuck.driver.beforeBegin = {
                    retrying.complete(Unit)
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                }
                try {
                    w.checkAgain()
                    retrying.await()
                    assertTrue(w.status.value == RestoreStatus.Finishing)
                } finally {
                    release.countDown()
                }
                w.status.first { it == RestoreStatus.Unknown }
                w.choose()
                assertTrue(w.frame.value.state is BackupState.Idle)
                assertEquals(1, stuck.maps)
                assertEquals(1, stuck.driver.writes)
            }
        } finally {
            stuck.end()
        }
        val reopened = RestoreFixture(path)
        try {
            withTimeout(15_000) {
                reopened.ready()
                assertTrue(reopened.controller.status.value == RestoreStatus.Empty)
                assertTrue(reopened.library.openDatabase().read { it.imports.isFresh() })
                assertEquals(0, reopened.driver.writes)
                val w = reopened.window(bytes)
                w.choose()
                w.review().confirm()
                w.status.first { it is RestoreStatus.Imported }
                assertEquals(1, reopened.driver.writes)
            }
        } finally {
            reopened.end()
        }
    }

    /** Runs [block] with a controller whose own scope can be cancelled while the fixture stays active. */
    private suspend fun RestoreFixture.starting(
        from: LibraryController,
        context: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext,
        block: suspend (RestoreController, CoroutineScope) -> Unit,
    ) {
        val own = CoroutineScope(SupervisorJob() + Dispatchers.Default + context)
        try {
            block(RestoreController(from, directory, 128L shl 20, own, RestoreCapacity { _, _ -> null }), own)
        } finally {
            own.cancel()
            own.coroutineContext.job.join()
        }
    }

    private fun RestoreFixture.opening(open: suspend () -> app.renkan.library.storage.LibraryDatabase) =
        LibraryController("$path.other", PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope, app.renkan.library.index.LocalChapterIndexer(), {}, open = { open() })

    @Test
    fun cancellingTheStartupReceiptReadPublishesNoResult() = fixture {
        val reading = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        driver.beforeReceipt = {
            reading.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            throw java.io.IOException()
        }
        try {
            starting(library) { starting, own ->
                reading.await()
                own.cancel()
                release.countDown()
                own.coroutineContext.job.join()
                assertTrue(starting.status.value == RestoreStatus.Loading)
            }
        } finally {
            release.countDown()
        }
    }

    /** Records each coroutine once it has suspended and left its thread. */
    private class Suspensions : kotlinx.coroutines.ThreadContextElement<Unit> {
        val jobs = kotlinx.coroutines.flow.MutableStateFlow(emptySet<kotlinx.coroutines.Job>())
        override val key = Key
        override fun updateThreadContext(context: kotlin.coroutines.CoroutineContext) = Unit

        @Synchronized
        override fun restoreThreadContext(context: kotlin.coroutines.CoroutineContext, oldState: Unit) {
            jobs.value += context.job
        }

        companion object Key : kotlin.coroutines.CoroutineContext.Key<Suspensions>
    }

    @Test
    fun cancellingWhileTheLibraryOpensPublishesNoResult() = fixture {
        val closed = opening { awaitCancellation() }
        val suspensions = Suspensions()
        starting(closed, suspensions) { starting, own ->
            starting.current().end()
            // Only recovery is left, and it can't get past its wait for a library that never opens.
            val recovery = own.coroutineContext.job.children.single { it.isActive }
            suspensions.jobs.first { recovery in it }
            own.cancel()
            own.coroutineContext.job.join()
            assertTrue(starting.status.value == RestoreStatus.Loading)
        }
        closed.close()
    }

    /** The second of two commits, whose receipt has the earlier time, so that neither the oldest nor the latest time picks it. */
    @Test
    fun checkingAgainAfterAFailedStartupReadShowsTheLatestReceipt() = libraryTest { path ->
        val one: Fields = {
            source(7, "Site")
            series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f) } }
        }
        seed(path, fields = one)
        fixture(path, merge = MergeProbe().policy, available = 1L shl 30) {
            val seeded = assertIs<RestoreStatus.Imported>(controller.status.value)
            val w = opened {
                one()
                series(7, "N") { text(3, "New"); chapter("n") { float(9, 1f) } }
            }
            w.comparedWith()
            w.reviewedMerge().confirm()
            val merged = assertIs<RestoreStatus.Imported>(w.mergeResult())
            assertNotEquals(seeded.counts, merged.counts)
            val earlier = seeded.at.toEpochMilliseconds() - 1
            library.rawExecuteBetweenTransactions(path, "UPDATE import_receipt SET applied_at = $earlier WHERE mode = 'merge'")
            driver.beforeReceipt = { throw java.io.IOException() }
            starting(library) { starting, _ ->
                assertTrue(starting.status.first { it != RestoreStatus.Loading } == RestoreStatus.Unknown)
                val again = starting.openWindow { null }
                again.checkAgain()
                assertTrue(starting.status.first { it != RestoreStatus.Loading } == RestoreStatus.Unknown)
                driver.beforeReceipt = {}
                again.checkAgain()
                val shown = starting.status.first { it != RestoreStatus.Loading } as RestoreStatus.Imported
                assertEquals(kotlin.time.Instant.fromEpochMilliseconds(earlier), shown.at)
                assertEquals(merged.counts, shown.counts)
                assertTrue(shown.isMerge)
            }
        }
    }

    @Test
    fun failedStartupReadsAreReportedWhileTheControllerIsActive() = fixture {
        for (failure in listOf(java.io.IOException(), kotlinx.coroutines.CancellationException())) {
            driver.beforeReceipt = { throw failure }
            starting(library) { starting, _ ->
                assertTrue(starting.status.first { it != RestoreStatus.Loading } == RestoreStatus.Unknown)
            }
            val closed = opening { throw failure }
            starting(closed) { starting, _ ->
                assertTrue(starting.status.first { it != RestoreStatus.Loading } == RestoreStatus.Unavailable)
            }
            closed.close()
        }
    }

    @Test
    fun failedCommitRollsBackAndNeedsNewConsent() = fixture {
        driver.beforeCommit = { throw java.io.IOException() }
        val w = window(bytes)
        w.choose()
        val old = w.review()
        old.confirm()
        controller.status.first { it == RestoreStatus.NotApplied }
        controller.current().end()
        assertTrue(library.openDatabase().read { it.imports.isFresh() })
        driver.beforeCommit = {}
        w.choose()
        w.shown()
        old.confirm()
        assertEquals(1, maps)
        w.review().confirm()
        controller.status.first { it is RestoreStatus.Imported }
        assertEquals(2, driver.writes)
    }

    @Test
    fun failedRelistDoesNotUndoTheReceipt() = fixture {
        driver.beforeListing = { throw java.io.IOException() }
        val w = window(bytes)
        w.choose()
        w.review().confirm()
        controller.status.first { it is RestoreStatus.Imported }
        controller.current().end()
        assertFalse(library.state.value.categoriesCurrent)
        driver.beforeListing = {}
        library.retryListing()
        library.state.first { it.categoriesCurrent && it.editions.size == 1 }
        assertEquals(1, driver.writes)
    }

    @Test
    fun finishCannotBeReplacedOrCancelled() = fixture {
        val inside = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        driver.beforeCommit = {
            inside.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        val a = window(bytes)
        val b = window(bytes)
        a.choose()
        val before = a.current()
        val other = b.current()
        try {
            a.review().confirm()
            inside.await()
            b.choose()
            a.choose()
            assertTrue(before === a.current() && other === b.current())
            a.dispose()
            assertTrue(controller.status.value == RestoreStatus.Finishing)
        } finally {
            release.countDown()
        }
        controller.end()
        assertTrue(controller.status.value is RestoreStatus.Imported)
        assertEquals(1, driver.writes)
    }
}
