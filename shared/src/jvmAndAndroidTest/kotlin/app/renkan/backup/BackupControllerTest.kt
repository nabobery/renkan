package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.PickOwners
import app.renkan.library.storage.CategoryId
import app.renkan.reader.ResourceBudget
import app.renkan.testing.Gate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class BackupControllerTest {

    private val directory: Path = Files.createTempDirectory("renkan-backup")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val library = MutableStateFlow(LibraryState(loaded = true, categoriesCurrent = true))
    private val memory = ResourceBudget(100)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    private class Picked(private val size: Long?, private val open: () -> InputStream) : PickedBackup {
        override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T = open().use { block(it, size) }
    }

    private fun file(bytes: ByteArray, reported: Long? = bytes.size.toLong()) = Picked(reported) { ByteArrayInputStream(bytes) }

    private fun controller(vararg picks: PickedBackup?, limits: BackupLimits = BackupLimits(), decode: BackupDecode = previewDecode(limits), beforePublish: suspend () -> Unit = {}): BackupController {
        val waiting = ArrayDeque(picks.toList())
        return BackupController({ waiting.removeFirst() }, ArchiveStaging(directory, limits.maxCompressedBytes), library, memory, reservedBytes = 60, scope, decode, limits, beforePublish)
    }

    private suspend inline fun <reified T : BackupState> BackupController.await(crossinline matches: (T) -> Boolean = { true }): T =
        withTimeout(10_000) { state.first { it is T && matches(it) } } as T

    private fun assertNothingKept() {
        assertEquals(emptyList(), directory.listDirectoryEntries())
        assertEquals(0, memory.inUse)
    }

    private val sample = proto { category("Open", 1); series(1, "a") { text(3, "One") } }

    /** Only sync fields, so the app must be named. */
    private val unclear = proto { series(1, "a") { text(3, "One"); varint(106, 5) } }

    @Test
    fun changingOnlyTheGzipTimestampBetweenPassesIsRefused() = runBlocking<Unit> {
        val bytes = gzip(unclear)
        val backups = controller(file(bytes, reported = null))
        backups.choose()
        backups.await<BackupState.AppNeeded>()
        val changed = bytes.copyOf()
        changed[4] = (changed[4].toInt() xor 1).toByte()
        assertTrue(java.util.zip.GZIPInputStream(changed.inputStream()).use { it.readBytes() }.contentEquals(unclear))
        Files.write(directory.listDirectoryEntries().single(), changed)
        backups.readAs(AndroidBackupApp.Komikku)
        val result = withTimeout(10_000) { backups.state.first { it is BackupState.Shown || it is BackupState.Idle } }
        assertTrue(result is BackupState.Idle && result.problem == PreviewProblem.Incomplete)
        backups.end()
        assertNothingKept()
    }

    @Test
    fun searchesRequireOptInForEachNewFile() = runBlocking<Unit> {
        val bytes = proto { generatedSearch() }
        val backups = controller(file(bytes), file(bytes))
        repeat(2) {
            backups.choose()
            val shown = backups.await<BackupState.Shown>()
            val preview = shown.preview
            assertEquals(setOf(PreviewGroup.Titles, PreviewGroup.Categories, PreviewGroup.Reading, PreviewGroup.History), preview.selection.groups)
            backups.select(shown.result, PreviewGroup.SavedSearches, true)
            backups.await<BackupState.Shown> { row -> row.preview.groups.any { it.group == PreviewGroup.SavedSearches && it.count.included == 1 } }
            backups.current().end()
        }
    }

    @Test
    fun staleSearchToggleCannotOptInAnotherFileWhileReading() = staleSearchToggle(duringRead = true)

    @Test
    fun staleSearchToggleCannotOptInAnIdenticalFileShownLater() = staleSearchToggle(duringRead = false)

    private fun staleSearchToggle(duringRead: Boolean) = runBlocking<Unit> {
        val bytes = proto {
            generatedSearch()
            repeat(TitlePage.ROWS + 1) { series(1, it.toString()) { text(3, "Title") } }
        }
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val decoder = previewDecode(BackupLimits())
        var reads = 0
        val firstFile = if (duringRead) proto { generatedSearch() } else bytes
        val backups = controller(file(firstFile), file(bytes), decode = BackupDecode { app, open ->
            if (++reads == 2) {
                reading.complete(Unit)
                release.await()
            }
            decoder.decode(app, open)
        })
        val window = BackupWindows(backups).open(scope, backups::choose)
        fun toggle(shown: BackupState.Shown): () -> Unit {
            val group = shown.preview.groups.single { it.group == PreviewGroup.SavedSearches && it.isSupported }
            return { window.select(shown.result, group.group, true) }
        }
        window.choose()
        val first = backups.await<BackupState.Shown>()
        val stale = toggle(first)
        window.choose()
        withTimeout(10_000) { reading.await() }
        if (duringRead) stale()
        release.complete(Unit)
        val second = backups.await<BackupState.Shown> { it.result != first.result }
        assertFalse(PreviewGroup.SavedSearches in second.preview.selection.groups)
        if (!duringRead) stale()
        window.showPage(1)
        val next = backups.await<BackupState.Shown> { it.preview.titles.index == 1 }
        assertFalse(PreviewGroup.SavedSearches in next.preview.selection.groups)
        toggle(second)()
        val selected = backups.await<BackupState.Shown> { PreviewGroup.SavedSearches in it.preview.selection.groups }
        assertEquals(second.result, selected.result)
        assertEquals(1, selected.preview.titles.index)
        window.current().end()
        assertNothingKept()
    }

    @Test
    fun aggregateSearchExhaustionRefusesTheWholePreview() = runBlocking<Unit> {
        val bytes = proto { category("Kept"); repeat(3) { generatedSearch(filters = "[]") } }
        val backups = controller(file(bytes), limits = BackupLimits(maxRecords = 5))
        backups.choose()
        assertEquals(PreviewProblem.TooLarge, backups.await<BackupState.Idle> { it.problem != null }.problem)
        assertNothingKept()
    }

    @Test
    fun theCopyGoesAfterDecodingAndTheMemoryAfterClosing() = runBlocking<Unit> {
        val backups = controller(file(sample))
        backups.choose()
        assertEquals("One", backups.await<BackupState.Shown>().preview.titles.rows.single().title)
        assertEquals(emptyList(), directory.listDirectoryEntries())
        assertEquals(60, memory.inUse)
        backups.close()
        backups.await<BackupState.Idle>()
        assertNothingKept()
    }

    @Test
    fun theNamedAppReadsTheSameCopyAfterTheOriginalChanged() = runBlocking<Unit> {
        var current = unclear
        var opened = 0
        val backups = controller(Picked(null) { opened++; ByteArrayInputStream(current) })
        backups.choose()
        assertEquals(AndroidBackupApp.entries.toSet(), backups.await<BackupState.AppNeeded>().choices)
        current = sample
        backups.readAs(AndroidBackupApp.Mihon)
        val preview = backups.await<BackupState.Shown>().preview
        assertEquals(AndroidBackupApp.Mihon, preview.app)
        assertEquals(listOf(UnusedField(BackupGroup.Series, "106", 1)), preview.unusedFields)
        assertEquals(1, opened)
    }

    @Test
    fun anAppThatWasNotOfferedIsIgnored() = runBlocking<Unit> {
        val backups = controller(file(proto { earlySource(1, "S"); series(1, "a") { varint(106, 5); text(800, "Own") } }))
        backups.choose()
        assertEquals(setOf(AndroidBackupApp.Komikku), backups.await<BackupState.AppNeeded>().choices)
        backups.readAs(AndroidBackupApp.Mihon)
        assertIs<BackupState.AppNeeded>(backups.state.value)
        backups.readAs(AndroidBackupApp.Komikku)
        assertEquals(AndroidBackupApp.Komikku, backups.await<BackupState.Shown>().preview.app)
    }

    @Test
    fun badOrPartialFilesAreRefusedWithoutTheirDetails() = runBlocking<Unit> {
        val failing = Picked(null) { throw IOException("content://SECRET/document") }
        val cases = listOf(
            file(ByteArray(0)), file(byteArrayOf(0x1F, 0x8B.toByte(), 8)),
            // Ends between two records, so only the reported size tells.
            file(sample, reported = sample.size + 40L), file(sample, reported = sample.size - 1L), failing,
            Picked(null) { throw SecurityException("content://SECRET/document") },
        )
        cases.forEach { picked ->
            val backups = controller(picked)
            backups.choose()
            val idle = backups.await<BackupState.Idle> { it.problem != null }
            assertFalse("SECRET" in idle.toString())
            assertNothingKept()
        }
        val tooLong = controller(file(sample, reported = null), limits = BackupLimits(maxCompressedBytes = sample.size - 1L))
        tooLong.choose()
        tooLong.await<BackupState.Idle> { it.problem != null }
        assertNothingKept()
    }

    private val secretLibrary = backup("manga" to listOf(mangaRow("SECRET key", "SECRET source")), "categories" to listOf("SECRET category"))

    /** Files the app can't preview, whoever wrote them. The last JSON is an old Android backup. */
    private val unsupported = mapOf(
        "JSON" to json(secretLibrary).encodeToByteArray(),
        "property list" to plist(secretLibrary),
        "later property list" to "bplist17SECRET".encodeToByteArray(),
        "old Android JSON" to """{"version":2,"mangas":[{"manga":["SECRET"]}]}""".encodeToByteArray(),
        "markup" to "<html>SECRET</html>".encodeToByteArray(),
    )

    @Test
    fun unsupportedFilesEndInOneStateThatTellsNothing() = runBlocking<Unit> {
        unsupported.forEach { (name, bytes) ->
            var opened = 0
            val backups = controller(Picked(bytes.size.toLong()) { opened++; ByteArrayInputStream(bytes) })
            backups.choose()
            assertEquals(BackupState.Idle(PreviewProblem.UnsupportedFormat), backups.await<BackupState.Idle> { it.problem != null }, name)
            assertEquals(1, opened, name)
            assertNothingKept()
        }
    }

    /** Stops inside the provider, so the state between two files can be seen. */
    private class Paused(private val bytes: ByteArray) : PickedBackup {
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T {
            reading.complete(Unit)
            resume.await()
            return ByteArrayInputStream(bytes).use { block(it, bytes.size.toLong()) }
        }
    }

    @Test
    fun anUnsupportedFileLeavesNothingOfTheOneShownBefore() = runBlocking<Unit> {
        unsupported.forEach { (name, bytes) ->
            library.value = LibraryState(loaded = true, categoriesCurrent = true, categories = listOf(LibraryCategory(CategoryId("1"), "open", hidden = false)))
            val next = Paused(bytes)
            val backups = controller(file(sample), next)
            backups.choose()
            backups.await<BackupState.Shown> { it.preview.conflicts?.names == listOf("Open") }

            backups.choose()
            withTimeout(10_000) { next.reading.await() }
            assertEquals(BackupState.Working(PreviewStep.Copying), backups.state.value, name)
            assertEquals(60, memory.inUse, "only the new file's")
            next.resume.complete(Unit)

            val refused = BackupState.Idle(PreviewProblem.UnsupportedFormat)
            assertEquals(refused, backups.await<BackupState.Idle> { it.problem != null }, name)
            assertNothingKept()
            // Nothing counts the earlier file any more, so a change to the library or selection can't show it again.
            withTimeout(10_000) { library.subscriptionCount.first { it == 0 } }
            library.value = LibraryState(loaded = true, categoriesCurrent = true)
            backups.select(1, PreviewGroup.Categories, false)
            backups.showPage(1)
            backups.readAs(AndroidBackupApp.Mihon)
            assertEquals<BackupState>(refused, backups.state.value, name)
        }
    }

    @Test
    fun aSupportedFileCanFollowAnUnsupportedOne() = runBlocking<Unit> {
        val backups = controller(file(unsupported.getValue("JSON")), file(sample))
        backups.choose()
        backups.await<BackupState.Idle> { it.problem != null }
        backups.choose()
        assertEquals("One", backups.await<BackupState.Shown>().preview.titles.rows.single().title)
        backups.close()
        assertEquals(BackupState.Idle(), backups.await<BackupState.Idle>())
        assertNothingKept()
    }

    /** As if the switch were left on. The decoder succeeds, and the controller still refuses what it returns. */
    @Test
    fun aDecodedAidokuBackupIsRefusedAllTheSame() = runBlocking<Unit> {
        for (bytes in listOf(unsupported.getValue("JSON"), unsupported.getValue("property list"))) {
            var decoded: BackupDecoding? = null
            val backups = controller(
                file(sample), file(bytes),
                decode = { app, open -> BackupFile(readsAidoku = true).decode(app, open).also { decoded = it } },
            )
            backups.choose()
            backups.await<BackupState.Shown>()
            backups.choose()
            assertEquals(BackupState.Idle(PreviewProblem.UnsupportedFormat), backups.await<BackupState.Idle> { it.problem != null })
            assertIs<BackupDecoding.AidokuDecoded>(decoded)
            assertNothingKept()
        }
    }

    @Test
    fun rawAndCompressedAndroidFilesThatLookAlikeAreStillShown() = runBlocking<Unit> {
        val raw = proto { series(1, "key") { text(3, "T".repeat(114)) } }
        assertEquals(listOf<Byte>(0x0A, 0x7B), raw.take(2))
        val compressed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(raw) } }.toByteArray()
        for (bytes in listOf(raw, compressed)) {
            val backups = controller(file(bytes))
            backups.choose()
            assertEquals("T".repeat(114), backups.await<BackupState.Shown>().preview.titles.rows.single().title)
            backups.close()
            backups.await<BackupState.Idle>()
            assertNothingKept()
        }
    }

    @Test
    fun withoutRoomNothingIsOpened() = runBlocking<Unit> {
        val held = assertNotNull(memory.tryReserve(50))
        var opened = false
        val backups = controller(Picked(null) { opened = true; ByteArrayInputStream(sample) })
        backups.choose()
        backups.await<BackupState.Idle> { it.problem != null }
        assertFalse(opened)
        held.release()
        assertNothingKept()
    }

    @Test
    fun closingJustBeforePublishingShowsNothing() = runBlocking<Unit> {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backups = controller(file(sample), beforePublish = { reached.complete(Unit); release.await() })
        backups.choose()
        withTimeout(10_000) { reached.await() }
        backups.close()
        release.complete(Unit)
        assertEquals(BackupState.Idle(), backups.await<BackupState.Idle>())
        assertNothingKept()
    }

    @Test
    fun aCategoryHiddenWhileCountingIsNotNamed() = runBlocking<Unit> {
        fun listed(hidden: Boolean) = LibraryState(loaded = true, categoriesCurrent = true, categories = listOf(LibraryCategory(CategoryId("1"), "Open", hidden)))
        library.value = listed(hidden = false)
        var isFirst = true
        val backups = controller(file(sample), beforePublish = {
            if (isFirst) library.value = listed(hidden = true)
            isFirst = false
        })
        val shown = CopyOnWriteArrayList<BackupState>()
        val watching = launch(Dispatchers.Unconfined) { backups.state.collect(shown::add) }
        backups.choose()
        val preview = backups.await<BackupState.Shown> { it.preview.conflicts != null && it.preview.conflicts?.visible == 0 }.preview
        watching.cancel()
        assertEquals(CategoryConflicts(emptyList(), visible = 0, hidden = 1), preview.conflicts)
        assertTrue(shown.none { "Open" in it.toString() }, "$shown")
    }

    /** Reads until it is cancelled, and then holds up its cleanup until [release]. */
    private class SlowToEnd : PickedBackup {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T = try {
            reading.complete(Unit)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { release.await() }
        }
    }

    /** Its cancelling blocks the thread that cancels it until [release], as closing a provider's file can. */
    private class CancelsSlowly : PickedBackup {
        val reading = CompletableDeferred<Unit>()
        val cancelling = CountDownLatch(1)
        val release = Gate("the slow cancellation")
        @Volatile var onCancel: () -> Unit = {}

        override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T = suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation {
                cancelling.countDown()
                onCancel()
                release.pass(10.seconds)
            }
            reading.complete(Unit)
        }
    }

    @Test
    fun aCleanupThatBlocksWhoeverCancelsItHoldsUpNoOtherCall() = runBlocking<Unit> {
        val cancellers = listOf<Pair<String, suspend (BackupController) -> Unit>>(
            "choosing" to { it.choose() }, "closing" to { it.close() }, "ending the current one" to { it.current().end() }, "quitting" to { it.end() },
        )
        for ((name, cancel) in cancellers) {
            val slow = CancelsSlowly()
            val backups = controller(slow, null)
            backups.choose()
            withTimeout(10_000) { slow.reading.await() }
            val cancelling = launch(Dispatchers.IO) { cancel(backups) }
            try {
                assertTrue(withContext(Dispatchers.IO) { slow.cancelling.await(10, TimeUnit.SECONDS) }, name)
                val others = launch(Dispatchers.IO) {
                    backups.readAs(AndroidBackupApp.Mihon)
                    backups.select(1, PreviewGroup.Titles, false)
                    backups.current()
                    backups.close()
                }
                assertNotNull(withTimeoutOrNull(5_000) { others.join() }, "$name holds up the other calls")
            } finally {
                slow.release.release()
            }
            slow.release.open()
            withTimeout(10_000) { cancelling.join() }
            withTimeout(10_000) { backups.end() }
            assertEquals(BackupState.Idle(), backups.state.value, name)
            assertNothingKept()
        }
    }

    /** What the first call asks for and what is asked for while it cancels the earlier work, and whether the file is then shown. */
    private class Overlap(val name: String, val first: (BackupController) -> Unit, val during: (BackupController) -> Unit, val shows: Boolean)

    @Test
    fun whatIsAskedForWhileTheEarlierWorkIsCancelledComesLast() = runBlocking<Unit> {
        val overlaps = listOf(
            Overlap("closing during a choice", first = { it.choose() }, during = { it.close() }, shows = false),
            Overlap("choosing during closing", first = { it.close() }, during = { it.choose() }, shows = true),
        )
        for (overlap in overlaps) {
            var opened = 0
            val slow = CancelsSlowly().apply { release.open() }
            val backups = controller(slow, Picked(sample.size.toLong()) { opened++; ByteArrayInputStream(sample) })
            backups.choose()
            withTimeout(10_000) { slow.reading.await() }
            slow.onCancel = { overlap.during(backups) }
            overlap.first(backups)
            val ended = backups.await<BackupState> { it is BackupState.Shown || it == BackupState.Idle() }
            assertEquals(overlap.shows, ended is BackupState.Shown, "${overlap.name}: $ended")
            withTimeout(10_000) { backups.end() }
            assertEquals(if (overlap.shows) 1 else 0, opened, overlap.name)
            assertNothingKept()
        }
    }

    @Test
    fun endingWhatIsCurrentWaitsForItsCleanup() = runBlocking<Unit> {
        val slow = SlowToEnd()
        val backups = controller(slow)
        backups.choose()
        withTimeout(10_000) { slow.reading.await() }
        val ending = launch(Dispatchers.Default) { backups.current().end() }
        backups.await<BackupState.Working> { it.step == PreviewStep.Closing }
        assertTrue(ending.isActive)
        slow.release.complete(Unit)
        withTimeout(10_000) { ending.join() }
        assertEquals(BackupState.Idle(), backups.state.value)
        assertNothingKept()
    }

    @Test
    fun endingAnEarlierChoiceNeitherClosesNorAwaitsALaterOne() = runBlocking<Unit> {
        val slow = SlowToEnd()
        val backups = controller()
        val (first, second) = BackupWindows(backups).run {
            open(scope) { backups.choose { slow } } to open(scope) { backups.choose { awaitCancellation() } }
        }
        first.choose()
        withTimeout(10_000) { slow.reading.await() }
        val (chosen, shown) = backups.current() to first.current()
        second.choose()
        val endings = listOf(chosen, shown, first.current()).map { launch(Dispatchers.Default) { it.end() } }
        assertNull(withTimeoutOrNull(200) { endings.first().join() }, "its cleanup is not done")
        assertTrue(endings.all { it.isActive })
        slow.release.complete(Unit)
        withTimeout(10_000) { endings.joinAll() }
        assertEquals(BackupState.Working(PreviewStep.Choosing), backups.state.value)
        withTimeout(10_000) { second.state.first { it == BackupState.Working(PreviewStep.Choosing) } }
        second.current().end()
        assertEquals(BackupState.Idle(), backups.state.value)
    }

    @Test
    fun everyChoiceShowsAResultOfItsOwn() = runBlocking<Unit> {
        val backups = controller(file(sample), file(sample))
        backups.choose()
        val first = backups.await<BackupState.Shown>()
        backups.select(first.result, PreviewGroup.Categories, false)
        assertEquals(first.result, backups.await<BackupState.Shown> { PreviewGroup.Categories !in it.preview.selection.groups }.result)
        backups.choose()
        val second = backups.await<BackupState.Shown> { it.result != first.result }
        assertEquals(first.preview, second.preview)
    }

    @Test
    fun aFileIsPickedFromTheWindowThatAskedForIt() = runBlocking<Unit> {
        val slow = SlowToEnd()
        val owners = PickOwners<Unit, PickedBackup>()
        val launched = CopyOnWriteArrayList<String>()
        val picks = ArrayDeque(listOf(slow, file(sample)))
        val (first, second) = listOf("first", "second").map { name ->
            owners.open().apply { attach { launched += name; deliver(Unit, picks.removeFirst()); true } }
        }
        val backups = controller()
        val window = BackupWindows(backups).open(scope) { backups.choose { first.pick(Unit) } }
        second.focus()
        window.choose()
        withTimeout(10_000) { slow.reading.await() }
        window.choose()
        first.focus()
        second.focus()
        slow.release.complete(Unit)
        backups.await<BackupState.Shown>()
        assertEquals(listOf("first", "first"), launched)
    }

    @Test
    fun nothingCanBeChosenOnceTheAppIsQuitting() = runBlocking<Unit> {
        val backups = controller(file(sample), file(sample))
        backups.choose()
        backups.await<BackupState.Shown>()
        backups.end()
        backups.choose()
        assertEquals(BackupState.Idle(), backups.state.value)
        backups.end()
        assertNothingKept()
    }

    @Test
    fun countsBelongToTheSelectionAndLibraryTheyAreShownWith() = runBlocking<Unit> {
        val backups = controller(file(sample))
        backups.choose()
        backups.await<BackupState.Shown>()
        library.value = LibraryState(loaded = true, categoriesCurrent = true, categories = listOf(LibraryCategory(CategoryId("1"), "open", hidden = false)))
        val shown = backups.await<BackupState.Shown> { it.preview.conflicts == CategoryConflicts(listOf("Open"), visible = 1, hidden = 0) }
        backups.select(shown.result, PreviewGroup.Categories, false)
        val preview = backups.await<BackupState.Shown> { PreviewGroup.Categories !in it.preview.selection.groups }.preview
        assertEquals(CategoryConflicts(emptyList(), 0, 0), preview.conflicts)
    }

    @Test
    fun aStaleLibraryIsNotComparedAndItsNamesGo() = runBlocking<Unit> {
        val named = listOf(LibraryCategory(CategoryId("1"), "open", hidden = false))
        library.value = LibraryState(loaded = true, categoriesCurrent = true, categories = named)
        val backups = controller(file(sample))
        backups.choose()
        backups.await<BackupState.Shown> { it.preview.conflicts?.visible == 1 }
        // As after a failed listing: loaded and writable, with the rows of an earlier one.
        library.value = LibraryState(loaded = true, writable = true, categoriesCurrent = false, categories = named)
        backups.await<BackupState.Shown> { it.preview.conflicts == null }
        library.value = LibraryState(loaded = true, categoriesCurrent = true, categories = named.map { it.copy(hidden = true) })
        backups.await<BackupState.Shown> { it.preview.conflicts == CategoryConflicts(emptyList(), visible = 0, hidden = 1) }
    }

    @Test
    fun copiesOfAnEndedProcessAreClearedFirst() = runBlocking<Unit> {
        Files.write(directory.resolve("left.part"), sample)
        val backups = controller(file(sample))
        backups.choose()
        backups.await<BackupState.Shown>()
        assertEquals(emptyList(), directory.listDirectoryEntries())
    }

    /** The refusal itself, before the controller turns it into a state, which would look the same for a decoded one. */
    @Test
    fun thePreviewsOwnDecoderNeverReadsPastAnAidokuHeader() = runBlocking<Unit> {
        for (bytes in listOf(unsupported.getValue("JSON"), unsupported.getValue("property list"))) {
            assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { ByteArrayInputStream(bytes) }, "a valid backup")
            var closed = 0
            val start = object : InputStream() {
                private var position = 0
                override fun read(): Int = throw AssertionError("Read in blocks")
                override fun read(into: ByteArray, offset: Int, count: Int): Int {
                    if (position == 8) throw AssertionError("Read past the first eight bytes")
                    val length = minOf(count, 8 - position)
                    bytes.copyInto(into, offset, position, position + length)
                    position += length
                    return length
                }
                override fun close() { closed++ }
            }
            assertEquals(BackupDecoding.Refused(BackupProblem.AidokuDisabled), previewDecode(BackupLimits()).decode(null) { start })
            assertEquals(1, closed)
        }
    }

    @Test
    fun choosingNothingLeavesNothingAndNoProblem() = runBlocking<Unit> {
        val backups = controller(null, file(sample), null)
        backups.choose()
        assertEquals(BackupState.Idle(), backups.await<BackupState.Idle>())
        backups.choose()
        backups.await<BackupState.Shown>()
        backups.choose()
        assertEquals(BackupState.Idle(), backups.await<BackupState.Idle>())
        assertNothingKept()
    }

    /** Blocks in a read until it is closed, like a provider that stopped answering. */
    private class Stalled : InputStream() {
        val reading = CompletableDeferred<Unit>()
        private val closed = CountDownLatch(1)
        override fun read(): Int = throw AssertionError("Read in blocks")
        override fun read(into: ByteArray, offset: Int, count: Int): Int {
            reading.complete(Unit)
            closed.await()
            throw IOException("closed")
        }
        override fun close() = closed.countDown()
    }

    @Test
    fun closingEndsAStalledCopyAndKeepsNothing() = runBlocking<Unit> {
        val stalled = Stalled()
        val backups = controller(Picked(null) { stalled }, file(sample))
        backups.choose()
        withTimeout(10_000) { stalled.reading.await() }
        assertEquals(1, directory.listDirectoryEntries().size)
        backups.close()
        assertEquals(BackupState.Idle(), backups.await<BackupState.Idle>())
        assertNothingKept()
        backups.choose()
        backups.await<BackupState.Shown>()
    }

    @Test
    fun aNewChoiceWaitsForTheCleanupOfEveryEarlierOne() = runBlocking<Unit> {
        val stalled = Stalled()
        var atPick = -1L
        val picks = ArrayDeque<PickedBackup>(listOf(Picked(null) { stalled }, file(sample)))
        val backups = BackupController(
            { if (picks.size == 1) atPick = memory.inUse + directory.listDirectoryEntries().size; picks.removeFirst() },
            ArchiveStaging(directory, 1000), library, memory, reservedBytes = 60, scope, previewDecode(BackupLimits()), BackupLimits(),
        )
        backups.choose()
        withTimeout(10_000) { stalled.reading.await() }
        // The one in between ends before it began, and must not let the next one past the first.
        backups.close()
        backups.choose()
        assertEquals("One", backups.await<BackupState.Shown>().preview.titles.rows.single().title)
        assertEquals(0, atPick)
        assertEquals(60, memory.inUse)
    }

    @Test
    fun closingWhileTheAppIsAskedForDeletesTheCopy() = runBlocking<Unit> {
        val backups = controller(file(unclear))
        backups.choose()
        backups.await<BackupState.AppNeeded>()
        assertEquals(1, directory.listDirectoryEntries().size)
        backups.close()
        backups.await<BackupState.Idle>()
        assertNothingKept()
        backups.readAs(AndroidBackupApp.Mihon)
        assertEquals<BackupState>(BackupState.Idle(), backups.state.value)
    }

    @Test
    fun endingReturnsOnceNothingIsKept() = runBlocking<Unit> {
        val backups = controller(file(sample))
        backups.choose()
        backups.await<BackupState.Shown>()
        withTimeout(10_000) { backups.end() }
        assertNothingKept()
        assertEquals<BackupState>(BackupState.Idle(), backups.state.value)
    }

    @Test
    fun closingWithNothingOpenChangesNothing() = runBlocking<Unit> {
        val backups = controller()
        backups.close()
        assertEquals<BackupState>(BackupState.Idle(), backups.state.value)
    }

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    @Test
    fun thePreviewSaysWhatShowsThatTheFileIsWhole() = runBlocking<Unit> {
        for ((bytes, encoding) in listOf(sample to BackupEncoding.Protobuf, gzip(sample) to BackupEncoding.VerifiedGzip)) {
            for (size in listOf(null, bytes.size.toLong())) {
                val backups = controller(file(bytes, reported = size))
                backups.choose()
                assertEquals(BackupEvidence(encoding, isSizeKnown = size != null), backups.await<BackupState.Shown>().preview.evidence)
                backups.end()
            }
            for (wrong in listOf(bytes.size - 1L, bytes.size + 1L, 0L)) {
                val backups = controller(file(bytes, reported = wrong))
                backups.choose()
                assertEquals(BackupState.Idle(PreviewProblem.Incomplete), backups.await<BackupState.Idle> { it.problem != null })
                assertNothingKept()
            }
        }
    }

    @Test
    fun onlyASizeOrAChecksumShowsThatAFileWasCutBetweenRecords() = runBlocking<Unit> {
        val whole = sample + proto { series(1, "lost") }
        val raw = controller(file(sample, reported = null))
        raw.choose()
        val shown = raw.await<BackupState.Shown>().preview
        assertEquals(1, shown.titles.visible)
        assertEquals(BackupEvidence(BackupEncoding.Protobuf, isSizeKnown = false), shown.evidence)
        raw.end()
        val sized = controller(file(sample, reported = whole.size.toLong()))
        sized.choose()
        assertEquals(PreviewProblem.Incomplete, sized.await<BackupState.Idle> { it.problem != null }.problem)
        // The same cut inside gzip, with and without a trailer, and one with damage to the trailer.
        val compressed = gzip(whole)
        for (bytes in listOf(compressed.dropLast(8), compressed.dropLast(1), compressed.dropLast(1) + 99.toByte(), compressed.toList() + 0.toByte())) {
            val backups = controller(file(bytes.toByteArray(), reported = null))
            backups.choose()
            assertEquals(PreviewProblem.Unreadable, backups.await<BackupState.Idle> { it.problem != null }.problem)
        }
    }

    @Test
    fun theEvidenceIsThatOfTheCopyReadForTheNamedApp() = runBlocking<Unit> {
        val bytes = gzip(unclear)
        val backups = controller(file(bytes))
        backups.choose()
        backups.await<BackupState.AppNeeded>()
        backups.readAs(AndroidBackupApp.Komikku)
        assertEquals(BackupEvidence(BackupEncoding.VerifiedGzip, isSizeKnown = true), backups.await<BackupState.Shown>().preview.evidence)
    }
}
