package app.renkan.library

import app.renkan.catalog.PackageFormat
import java.io.InputStream
import app.renkan.backup.CopyResult
import app.renkan.backup.DESKTOP_COPY_CAPACITY
import app.renkan.backup.DailyOptions
import app.renkan.backup.DesktopSchedule
import app.renkan.backup.chapter
import app.renkan.backup.float
import app.renkan.backup.series
import app.renkan.backup.source
import app.renkan.catalog.proto
import app.renkan.backup.retainedClick
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.renkan.ui.RenkanApp
import app.renkan.backup.PreviewStep
import app.renkan.backup.PickedBackup
import app.renkan.backup.BackupState
import app.renkan.backup.BackupController
import app.renkan.backup.RestoreController
import app.renkan.backup.RestorePhase
import app.renkan.backup.RestoreSpace
import app.renkan.backup.RestoreStep
import app.renkan.backup.RestoreCapacity
import androidx.sqlite.execSQL
import app.renkan.activation.PackageApproval
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.SourceId
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.PageSink
import app.renkan.library.index.TestImages
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingProgress
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceProfileId
import app.renkan.library.storage.long
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.rawExecuteBetweenTransactions
import app.renkan.testing.Gate
import app.renkan.library.storage.rows
import app.renkan.library.storage.withRawConnection
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderSession
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import app.renkan.reader.RealImages.bandColor
import app.renkan.reader.RealImages.close as similar
import app.renkan.reader.RealImages.colorAt
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/** Chapters open from the library at their saved place, and settled places are saved alongside other library work. */
class ChapterReadingTest {

    private class Picker : ChapterPicker {
        val archives = ArrayDeque<Path>()
        val folders = ArrayDeque<Path>()

        override suspend fun pickArchive(): LocalDocument? = archives.removeFirstOrNull()?.let(PathDocuments::describe)

        override suspend fun pickFolder(): LocalDocument? = folders.removeFirstOrNull()?.let(PathDocuments::describe)
    }

    /**
     * Reads through [PathDocuments], holding each index at [gate] while one is set, and the next
     * opening of pages at [openGate], without letting cancellation end that wait. Counts page reads
     * that fail in [failedReads]. With [holdingArchives], archives are read through [channels] that
     * can hold their reads.
     */
    private class GatedDocuments(private val delegate: LocalDocuments = PathDocuments()) : LocalDocuments by delegate {
        @Volatile var holdingArchives = false
        val channels: MutableList<HoldingChannel> = CopyOnWriteArrayList()

        @Volatile var gate: CompletableDeferred<Unit>? = null
        val entered = CompletableDeferred<Unit>()

        @Volatile var openGate: CompletableDeferred<Unit>? = null
        val openEntered = CompletableDeferred<Unit>()
        val failedReads = AtomicInteger()

        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
            gate?.let { gate ->
                entered.complete(Unit)
                gate.await()
            }
            return delegate.index(document, indexer)
        }

        override suspend fun openPages(reference: String, grant: String?, isFolder: Boolean, indexer: LocalChapterIndexer): ChapterPages {
            openGate?.let { gate ->
                openGate = null
                openEntered.complete(Unit)
                withContext(NonCancellable) { gate.await() }
            }
            val pages = if (holdingArchives && !isFolder) {
                indexer.archivePages { HoldingChannel(withContext(Dispatchers.IO) { Files.newByteChannel(Path.of(reference)) }).also { channels += it } }
            } else {
                delegate.openPages(reference, grant, isFolder, indexer)
            }
            return object : ChapterPages by pages {
                override suspend fun read(page: PageReference, sink: PageSink): CheckedImage = try {
                    pages.read(page, sink)
                } catch (failure: Exception) {
                    if (failure !is kotlinx.coroutines.CancellationException) failedReads.incrementAndGet()
                    throw failure
                }
            }
        }
    }

    /** A file whose reads, once [holding], wait until it is closed, as a slow disk's do, and then fail. */
    private class HoldingChannel(private val file: SeekableByteChannel) : SeekableByteChannel by file {
        @Volatile var holding = false
        val held = CompletableDeferred<Unit>()
        private val closed = Gate("closing the held file")

        override fun read(dst: ByteBuffer): Int {
            if (!holding) return file.read(dst)
            held.complete(Unit)
            closed.pass(30.seconds)
            throw ClosedChannelException()
        }

        override fun close() {
            try {
                closed.open()
            } finally {
                file.close()
            }
        }
    }

    private class Fixture(val root: Path, multipleReaders: Boolean = false) {
        val databasePath = root.resolve("library.db").toString()
        val files: Path = Files.createDirectories(root.resolve("files"))
        val picker = Picker()
        val documents = GatedDocuments()
        @Volatile var beforeReading: () -> suspend () -> Unit = { {} }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val library = LibraryController(databasePath, PackageFormat.Apk, documents, picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()), beforeReading = { beforeReading() }, multipleReaders = multipleReaders)

        /** A CBZ of 800 × 1200 pages, each one colour picked by its label, so equal labels mean equal pages. */
        fun archive(name: String, vararg labels: Int): Path {
            val file = files.resolve(name)
            val entries = labels.mapIndexed { index, label -> TestZip.Entry("${index + 1}.png", RealImages.stripedPng(800, 1200, band = 1200, first = label), TestZip.DEFLATED) }
            Files.write(file, TestZip.archive(entries))
            return file
        }

        suspend fun idle(): LibraryState = library.state.first { it.loaded && it.activity == null }

        suspend fun add(file: Path): LibraryState {
            idle()
            picker.archives.addLast(file)
            library.addFile()
            return idle()
        }

        /** Rescans, accepting every update it offers. */
        suspend fun rescanAccepting(): LibraryState {
            idle()
            val answering = scope.launch {
                library.state.mapNotNull { it.question }.distinctUntilChanged { a, b -> a === b }.collect { it.answer(true) }
            }
            // The rescan shows its activity before it returns, so the library is idle again only once it ended.
            library.rescan()
            return idle().also { answering.cancel() }
        }

        /** Opens the chapter titled [title] as soon as the library shows it, alongside any running action. */
        suspend fun open(title: String = "Chapter"): ChapterReader {
            val chapter = library.state.first { it.loaded }.editions.flatMap { it.chapters }.single { it.title == title }
            library.openChapter(chapter.id)
            return assertNotNull(library.reader.value).also { it.setViewport(400, 600) }
        }

        /** Goes back to the library, which closes the chapter in the background. Opening the next one waits for that. */
        fun close() {
            library.closeChapter()
            assertNull(library.reader.value)
        }

        /**
         * The reading progress of the only chapter, read through a separate connection once the
         * library closed, so nothing it still writes or reads overlaps.
         */
        suspend fun progress(): ReadingProgress {
            library.close()
            val db = LibraryDatabase.open(databasePath, PackageFormat.Apk)
            try {
                return db.read { reader ->
                    val chapter = reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) }.first()
                    reader.readingProgress(chapter.id)
                }
            } finally {
                db.close()
            }
        }
    }

    private fun fixture(multipleReaders: Boolean = false, test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-reading").toRealPath()
        val fixture = Fixture(root, multipleReaders)
        try {
            runBlocking {
                withTimeout(60_000) {
                    fixture.test()
                    fixture.library.close()
                }
            }
        } finally {
            fixture.scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun chapterWithoutPagesIsNeverOpenedNorTheNeighbourOfAnother() = fixture {
        add(archive("Chapter 1.cbz", 1))
        val local = idle().editions.single().chapters.single()
        val unresolved = local.copy(id = ChapterId("remote"), title = "Remote", availability = ChapterAvailability.Unresolved, revision = null)
        val mixed = idle().let { state -> state.copy(editions = state.editions.map { it.copy(chapters = listOf(local, unresolved, local.copy(ChapterId("last")))) }) }

        assertNull(mixed.adjacentChapter(local.id, forward = true))
        assertNull(mixed.adjacentChapter(ChapterId("last"), forward = false))

        library.close()
        withRawConnection(databasePath) { connection ->
            connection.execSQL("INSERT INTO chapter (id, edition_id, number) SELECT 'remote', id, '2' FROM edition")
        }
        val reopened = LibraryController(databasePath, PackageFormat.Apk, documents, picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()))
        val listed = reopened.state.first { it.loaded }.editions.single().chapters
        assertEquals(listOf(ChapterAvailability.Unchecked, ChapterAvailability.Unresolved), listed.map { it.availability })
        reopened.openChapter(ChapterId("remote"))
        assertNull(reopened.reader.value)
        reopened.openChapter(local.id)
        assertEquals(local.id, reopened.reader.value?.chapterId)
        reopened.close()
    }

    /** Waits until the chapter shows what [isReached] wants, failing at once with what the reader says when the chapter cannot be opened. */
    private suspend fun ChapterReader.shownWhen(isReached: (ReaderView.Showing) -> Boolean): ReaderView.Showing = withTimeout(30_000) {
        val view = view.first { it is ReaderView.Failed || (it is ReaderView.Showing && isReached(it)) }
        assertIs<ReaderView.Showing>(view, "The chapter did not open: $view")
    }

    private suspend fun ChapterReader.drawn(): ReaderView.Showing = shownWhen { it.pages.all { page -> page.tiles.isNotEmpty() || page.failure != null } }

    private suspend fun ChapterReader.firstShown(): ReaderView.Showing = shownWhen { true }

    @Test
    fun chapterOpensAtItsStartSavesNothingUntilMovedAndReopensWhereItSettled() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))

        val first = open()
        val shown = first.drawn()
        assertEquals(1, shown.pages.first().number)
        assertTrue(RealImages.close(RealImages.bandColor(1), shown.pages.first().tiles.first().image.let { with(RealImages) { it.colorAt(it.width / 2, 0) } }))
        close()
        library.close()
        assertNull(progress().position)

        val reopened = Fixture(root).apply { idle() }
        val reader = reopened.open()
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        reopened.close()
        val restored = reopened.open()
        val first2 = restored.firstShown()
        reopened.close()
        reopened.library.close()
        reopened.scope.cancel()

        assertEquals(2, first2.pages.first().number)
        assertEquals(-300f, first2.pages.first().top)
        val saved = assertNotNull(progress().position)
        assertEquals(0.5, saved.anchor.offset)
    }

    @Test
    fun reopeningWaitsForCloseToRetryTheFailedSettledPlace() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        // Opening reads the library, and a second connection adding the trigger meanwhile would lock that read out.
        reader.drawn()
        rawExecute(databasePath, "CREATE TRIGGER refuse_history BEFORE INSERT ON reading_history BEGIN SELECT RAISE(ABORT, 'full'); END")
        try {
            reader.moveAndSettle()
            reader.view.first { it is ReaderView.Showing && it.notice == "Your place couldn't be saved." }
            assertEquals(0, historyRows())
        } finally {
            rawExecute(databasePath, "DROP TRIGGER refuse_history")
        }
        reader.scrollBy(300f)

        // Hold the database so the retry cannot finish before the next session attaches.
        val reopened = library.openDatabase().read {
            close()
            library.openChapter(reader.chapterId)
            assertNotNull(library.reader.value)
        }
        reopened.setViewport(400, 600)
        val shown = reopened.firstShown()
        assertEquals(2, shown.pages.first().number)
        assertEquals(-300f, shown.pages.first().top)
        assertNull(shown.notice)
        close()
        assertEquals(0.5, assertNotNull(progress().position).anchor.offset)
        assertEquals(1, historyRows())
    }

    @Test
    fun quittingClosesTheLibraryOnceInTheBackgroundAfterSavingTheLastSettledPlace() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()

        val quitting = library.closeInBackground()
        assertSame(quitting, library.closeInBackground())
        withTimeout(10_000) { quitting.join() }

        assertNull(library.reader.value)
        assertEquals(0.5, assertNotNull(progress().position).anchor.offset)
    }

    @Test
    fun quittingWhileGoingBackWaitsForTheChapterToCloseBeforeClosingTheLibrary() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        val noticed = CompletableDeferred<Unit>()
        val release = Gate("the thread that took the chapter away")
        // Sees the chapter go away on the thread that takes it away, and holds that thread there.
        val watching = scope.launch(Dispatchers.Unconfined) {
            library.reader.collect { shown ->
                if (shown == null) {
                    noticed.complete(Unit)
                    release.pass(30.seconds)
                }
            }
        }
        val back = scope.launch { library.closeChapter() }
        try {
            withTimeout(10_000) { noticed.await() }
            withTimeout(10_000) { library.closeInBackground().join() }

            assertEquals(0, resources.tileBytes.inUse, "The library closed while the chapter still held pixels.")
            assertEquals(0, resources.decoders.inUse)
            assertEquals(0, resources.inputBytes.inUse)
            assertEquals(0.5, assertNotNull(progress().position).anchor.offset)
        } finally {
            release.release()
            withTimeout(10_000) { back.join() }
            watching.cancel()
        }
        release.open()
        assertNull(library.reader.value)
    }

    @Test
    fun chapterReadsNothingUntilWhatRanBeforeItEnded() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val waiting = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        beforeReading = { { waiting.complete(Unit); ended.await() } }
        documents.openGate = CompletableDeferred(Unit)

        val reader = open()
        withTimeout(10_000) { waiting.await() }
        assertTrue(!documents.openEntered.isCompleted)
        assertEquals(ReaderView.Opening, reader.view.value)
        ended.complete(Unit)
        reader.firstShown()
        assertTrue(documents.openEntered.isCompleted)
    }

    @Test
    fun chapterWaitsForTheBackupChosenBeforeItAndNotForALaterOne() = chapterWait(scoped = false)

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun readerNavigationRevokesTheIdleBackupVisit() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val restore = RestoreController(library, root.resolve("backups"), 128L shl 20, scope, RestoreCapacity { _, _ -> null })
        val observer = restore.openWindow { error("Stale picker") }
        val later = restore.openWindow { if (it.claim()) awaitCancellation() else null }
        beforeReading = { restore.current()::end }
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = library, backups = observer) }
                onNodeWithText("More").performClick()
                onNodeWithText("Check a backup").performClick()
                val choose = onNodeWithText("Choose a file").retainedClick()
                runBlocking { open().firstShown() }
                waitForIdle()
                close()
                onNodeWithText("Check a backup").assertExists()
                later.choose()
                val active = later.current()
                runOnIdle { choose() }
                assertSame(active, restore.current())
            }
        } finally {
            restore.end()
        }
    }

    @Test
    fun chapterWaitsOnlyForTheScopedWorkItCaptured() = chapterWait(scoped = true)

    private fun chapterWait(scoped: Boolean) = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : PickedBackup {
            override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T = try {
                reading.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        }
        val directory = root.resolve("backups")
        val restore = if (scoped) RestoreController(library, directory, 128L shl 20, scope, RestoreCapacity { _, _ -> null }) else null
        val preview = if (!scoped) BackupController({ slow }, directory, library.state, 1L shl 30, scope) else null
        val first = restore?.openWindow { if (it.claim()) slow else null } ?: checkNotNull(preview)
        val later = restore?.openWindow { if (it.claim()) awaitCancellation() else null } ?: checkNotNull(preview)
        beforeReading = { (restore?.current() ?: first.current())::end }
        documents.openGate = CompletableDeferred(Unit)
        first.choose()
        withTimeout(10_000) { reading.await() }

        val reader = open()
        if (preview != null) preview.choose { awaitCancellation() } else later.choose()
        assertNull(withTimeoutOrNull(200) { documents.openEntered.await() })
        release.complete(Unit)
        reader.firstShown()
        assertEquals(BackupState.Working(PreviewStep.Choosing), later.state.value)
        restore?.end()
        preview?.end()
    }

    @Test
    fun chapterLeftWhileItWaitsForWhatRanBeforeItClosesAtOnce() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val waiting = CompletableDeferred<Unit>()
        beforeReading = { { waiting.complete(Unit); awaitCancellation() } }
        documents.openGate = CompletableDeferred(Unit)
        open()
        withTimeout(10_000) { waiting.await() }
        close()
        beforeReading = { {} }
        open().firstShown()
        withTimeout(10_000) { library.close() }
    }

    @Test
    fun readingAChapterAgainEndsOnlyWhatRanBeforeItOpened() = fixture {
        val file = archive("Chapter.cbz", 1, 2, 3)
        add(file)
        Files.delete(file)
        val captured = AtomicInteger()
        val ended = AtomicInteger()
        beforeReading = { captured.incrementAndGet(); { ended.incrementAndGet() } }
        val reader = open()
        withTimeout(10_000) { reader.view.first { it is ReaderView.Failed } }
        reader.retry()
        withTimeout(10_000) { while (ended.get() < 2) delay(5) }
        assertEquals(1, captured.get())
    }

    @Test
    fun chapterDoesNotOpenOnceQuittingStarted() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val chapter = library.state.value.editions.flatMap { it.chapters }.single()

        val quitting = library.closeInBackground()
        library.openChapter(chapter.id)
        assertNull(library.reader.value)
        withTimeout(10_000) { quitting.join() }
        library.openChapter(chapter.id)

        assertNull(library.reader.value)
        assertSame(quitting, library.closeInBackground())
        assertEquals(0, resources.decoders.inUse)
    }

    @Test
    fun placeCarriesToARevisionOnlyThroughThePageWithTheSameImage() = fixture {
        val file = archive("Chapter.cbz", 1, 2, 3)
        add(file)
        open().apply {
            drawn()
            scrollBy(900f)
            settle()
        }
        close()
        // Opening again waits until closing saved the place, so the rescan below cannot overtake it.
        assertEquals(2, open().firstShown().pages.first().number)
        close()

        archive("Chapter.cbz", 7, 2, 3)
        rescanAccepting()
        val carried = open().firstShown()
        close()

        archive("Chapter.cbz", 7, 8, 3)
        rescanAccepting()
        val dropped = open().firstShown()
        close()

        assertEquals(2, carried.pages.first().number)
        assertEquals(-300f, carried.pages.first().top)
        assertEquals(1, dropped.pages.first().number)
        assertEquals(0f, dropped.pages.first().top)
    }

    @Test
    fun chapterAddedBeforeWebpCountedKeepsItsPagesUntilItsUpdateIsAccepted() = fixture {
        // An ignored name stands for a WebP page in an archive that an earlier version added.
        fun chapter(second: String) = files.resolve("Chapter.cbz").also { file ->
            val entries = listOf(1, 3, 4).map { TestZip.Entry("$it.png", RealImages.stripedPng(800, 1200, band = 1200, first = it), TestZip.DEFLATED) }
            Files.write(file, TestZip.archive(listOf(entries[0], TestZip.Entry(second, RealImages.stripedWebp(800, 1200, band = 1200, first = 2), TestZip.DEFLATED)) + entries.drop(1)))
        }
        add(chapter("2.ignored"))
        open().apply {
            drawn()
            scrollBy(900f)
            settle()
        }
        close()
        chapter("2.webp")

        idle()
        library.rescan()
        library.state.mapNotNull { it.question }.first().answer(false)
        val declined = idle()
        val kept = open().drawn()
        close()
        rescanAccepting()
        val reader = open()
        val carried = reader.drawn()
        reader.scrollBy(-600f)
        val added = reader.view.first { view -> view is ReaderView.Showing && view.pages.any { it.number == 2 && it.tiles.isNotEmpty() } } as ReaderView.Showing
        close()

        assertEquals("1 chapter has changed pages.", declined.notice)
        assertEquals(2, kept.pages.first().number)
        assertEquals(-300f, kept.pages.first().top)
        assertNull(kept.problem)
        assertTrue(similar(bandColor(3), kept.pages.first().tiles.first().image.colorAt(10, 10)))
        assertEquals(3, carried.pages.first().number, "The page added before it moves the saved image, not the place in it.")
        assertEquals(-300f, carried.pages.first().top)
        assertTrue(similar(bandColor(3), carried.pages.first().tiles.first().image.colorAt(10, 10)))
        assertTrue(similar(bandColor(2), added.pages.first { it.number == 2 }.tiles.first().image.colorAt(10, 10)))
    }

    @Test
    fun placeIsSavedWhileAnImportWaitsForItsFiles() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()

        val gate = CompletableDeferred<Unit>().also { documents.gate = it }
        picker.archives.addLast(archive("Other.cbz", 4))
        library.addFile()
        documents.entered.await()
        reader.scrollBy(900f)
        reader.settle()
        close()
        val restored = withTimeout(10_000) { open().firstShown() }
        close()

        assertEquals(LibraryActivity.Adding, library.state.value.activity)
        assertEquals(2, restored.pages.first().number)
        assertEquals(-300f, restored.pages.first().top)
        gate.complete(Unit)
        assertEquals(2, idle().editions.size)
    }

    @Test
    fun chapterUpdatedWhileOpenSaysItsPlaceIsNoLongerSaved() = fixture {
        val file = archive("Chapter.cbz", 1, 2, 3)
        add(file)
        val reader = open()
        reader.drawn()

        archive("Chapter.cbz", 1, 5, 3)
        rescanAccepting()
        val notice = withTimeout(10_000) { reader.view.first { (it as? ReaderView.Showing)?.notice != null } }
        reader.scrollBy(900f)
        reader.settle()
        close()

        assertNotNull((notice as ReaderView.Showing).notice)
        assertNull(progress().position)
    }

    @Test
    fun chapterWhoseFileIsGoneShowsWhyAndReturnsToTheLibrary() = fixture {
        val file = archive("Chapter.cbz", 1, 2)
        add(file)
        Files.delete(file)

        val reader = open()
        val failed = withTimeout(10_000) { reader.view.first { it is ReaderView.Failed } }
        close()

        assertTrue((failed as ReaderView.Failed).message.isNotBlank())
        assertEquals(0, resources.tileBytes.inUse)
    }

    /** Reports every frame the reader shows as drawn, as the screen does, until [done]. */
    private suspend fun ChapterReader.drawFramesUntil(done: suspend () -> Boolean) = withTimeout(30_000) {
        while (!done()) {
            (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
            delay(20)
        }
    }

    /** Starts reading [chapterId] over through a separate connection, while the library does nothing else. */
    private suspend fun Fixture.startOver(chapterId: ChapterId) {
        val db = LibraryDatabase.open(databasePath, PackageFormat.Apk)
        try {
            db.write { writer -> writer.resetReading(chapterId, writer.readingProgress(chapterId).generation) }
        } finally {
            db.close()
        }
    }

    private fun LibraryState.onlyChapter(): LibraryChapter = editions.single().chapters.single()

    private suspend fun Fixture.question(): LibraryQuestion = withTimeout(10_000) { library.state.mapNotNull { it.question }.first() }

    @Test
    fun chapterReadToItsEndIsSavedAsReadAndTheLibrarySaysSo() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()

        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        close()
        assertTrue(progress().completed)

        val read = withTimeout(10_000) { library.state.first { state -> state.editions.single().chapters.single().read } }
        assertTrue(read.editions.single().chapters.single().read)
        assertEquals(0, resources.tileBytes.inUse)
    }

    @Test
    fun closingWhileADragHoldsTheEndCompletesNothingAndReopensAtTheLastSettledPlace() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()

        reader.scrollBy(10_000f)
        reader.drawn()
        val held = withTimeoutOrNull(1_000) { reader.drawFramesUntil { (reader as ReaderSession).savedAsRead } }
        assertNull(held, "The end drawn while the drag was held completed the chapter.")
        close()
        val reopened = open().firstShown()
        close()

        assertEquals(2, reopened.pages.first().number)
        assertEquals(-300f, reopened.pages.first().top)
        val progress = progress()
        assertTrue(!progress.completed, "Closing while the drag held the end completed the chapter.")
        assertEquals(0.5, assertNotNull(progress.position).anchor.offset)
        assertEquals(progress.position?.anchor, progress.furthest, "The furthest place reached the end the drag never settled at.")
    }

    @Test
    fun checkReadingTheArchiveYieldsItToThePageANewLayoutShowsAndTheChapterCompletesOnceThatPageIsDrawn() = fixture {
        documents.holdingArchives = true
        add(archive("Chapter.cbz", 1, 2, 3, 4, 5, 6, 7))
        val reader = open()
        reader.setViewport(1200, 900)
        reader.drawn()
        reader.scrollBy(100_000f)
        withTimeout(30_000) {
            reader.view.first { it is ReaderView.Showing && it.pages.map { page -> page.number } == listOf(7) && it.pages.single().tiles.isNotEmpty() }
        }
        documents.channels.forEach { it.holding = true }
        reader.drawFramesUntil { documents.channels.any { it.held.isCompleted } }

        reader.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        val spread = withTimeoutOrNull(5_000) {
            reader.view.first { it is ReaderView.Showing && it.pages.map { page -> page.number } == listOf(6, 7) && it.pages.all { page -> page.tiles.isNotEmpty() } }
        }
        assertNotNull(spread, "Page 6 was not drawn while a check held the archive.")
        assertTrue(!(reader as ReaderSession).savedAsRead)
        reader.drawFramesUntil { reader.savedAsRead }
        close()
        assertTrue(progress().completed)
        assertEquals(0, documents.failedReads.get(), "A read failed instead of stopping.")
        assertEquals(0, resources.tileBytes.inUse)
        assertEquals(0, resources.decoders.inUse)
    }

    @Test
    fun chapterWhoseFileMovedOpensOnceRelinkedFromTheReader() = fixture {
        val file = archive("Chapter.cbz", 1, 2)
        add(file)
        val moved = Files.move(file, files.resolve("Moved.cbz"))

        val reader = open()
        val failed = withTimeout(10_000) { reader.view.first { it is ReaderView.Failed } } as ReaderView.Failed
        assertTrue(ReaderAction.Relink in failed.actions, "${failed.actions}")
        picker.archives.addLast(moved)
        library.relink(reader.chapterId)
        withTimeout(30_000) {
            reader.view.first { it !is ReaderView.Failed }
            reader.drawn()
        }
        idle()
        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        close()
        library.close()
        assertTrue(progress().completed)
    }

    @Test
    fun relinkingAnOpenChapterToOtherPagesAsksFirstAndOnlyThenStopsSavingItsPlace() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        val other = archive("Other.cbz", 1, 5, 3)

        picker.archives.addLast(other)
        library.relink(reader.chapterId)
        question().answer(false)
        idle()
        assertNull((reader.view.value as ReaderView.Showing).notice)

        picker.archives.addLast(other)
        library.relink(reader.chapterId)
        question().answer(true)
        idle()
        val notice = withTimeout(10_000) { reader.view.first { (it as? ReaderView.Showing)?.notice != null } } as ReaderView.Showing
        reader.scrollBy(900f)
        reader.settle()
        close()

        assertTrue("changed" in notice.notice!!, notice.notice)
        assertNull(progress().position)
        assertEquals(0, historyRows())
    }

    @Test
    fun openChapterKeepsSavingItsPlaceWhenItsPagesCannotBeCheckedAfterAnAction() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()

        library.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE manifest_revision RENAME TO manifest_revision_away")
        try {
            rescanAccepting()
        } finally {
            library.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE manifest_revision_away RENAME TO manifest_revision")
        }
        val unchecked = reader.view.value as ReaderView.Showing
        reader.scrollBy(900f)
        reader.settle()
        close()

        assertNull(unchecked.notice)
        assertEquals(0.5, assertNotNull(progress().position).anchor.offset)
        assertEquals(1, historyRows())
    }

    @Test
    fun progressStartedOverWhileTheChapterIsOpenStopsSavingWithItsOwnNoticeAndCompletesNothing() = fixture {
        add(archive("Chapter.cbz", 1, 2))
        val reader = open()
        reader.drawn()
        val chapterId = reader.chapterId
        val db = LibraryDatabase.open(databasePath, PackageFormat.Apk)
        val generation = try {
            db.write { writer -> writer.resetReading(chapterId, writer.readingProgress(chapterId).generation).generation }
        } finally {
            db.close()
        }

        reader.scrollBy(10_000f)
        reader.settle()
        val notice = withTimeout(10_000) { reader.view.first { (it as? ReaderView.Showing)?.notice != null } } as ReaderView.Showing
        repeat(20) {
            (reader.view.value as? ReaderView.Showing)?.let { reader.drawn(it.frame) }
            delay(20)
        }
        close()
        library.close()

        assertTrue("reset" in notice.notice!!, notice.notice)
        val progress = progress()
        assertEquals(generation, progress.generation)
        assertNull(progress.position)
        assertTrue(!progress.completed)
    }

    @Test
    fun goingBackWhileARelinkWaitsForAnAnswerLeavesTheAnswerToTheLibrary() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        picker.archives.addLast(archive("Other.cbz", 4, 5, 6))
        library.relink(reader.chapterId)
        val question = question()

        close()
        question.answer(true)
        val state = idle()

        assertEquals("Relinked “Chapter”.", state.notice)
        assertNull(library.reader.value)
        assertNull(progress().position)
        assertEquals(0, resources.tileBytes.inUse)
        assertEquals(0, resources.decoders.inUse)
    }

    @Test
    fun chapterWhoseProgressStartedOverIsNoLongerShownAsReadOnceTheLibraryIsReadAgain() = fixture {
        add(archive("Chapter.cbz", 1, 2))
        val reader = open()
        reader.drawn()
        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        close()
        withTimeout(10_000) { library.state.first { it.onlyChapter().read } }

        startOver(reader.chapterId)
        val rescanned = rescanAccepting()

        assertTrue(!rescanned.onlyChapter().read, "The chapter is still shown as read.")
        assertTrue(!progress().completed)
    }

    @Test
    fun chapterWhoseProgressStartedOverBeforeItClosedIsNotShownAsRead() = fixture {
        add(archive("Chapter.cbz", 1, 2))
        val reader = open()
        reader.drawn()
        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        startOver(reader.chapterId)

        close()
        // Opening again waits until the chapter that was open finished closing.
        open().firstShown()
        val shown = library.state.value.onlyChapter()
        close()

        assertTrue(!shown.read, "The chapter is shown as read although its progress started over.")
    }

    @Test
    fun chapterReadWhileAnImportWaitsIsShownAsReadWithoutWaitingForTheImport() = fixture {
        add(archive("Chapter.cbz", 1, 2))
        val reader = open()
        reader.drawn()
        val gate = CompletableDeferred<Unit>().also { documents.gate = it }
        picker.archives.addLast(archive("Other.cbz", 4))
        library.addFile()
        documents.entered.await()

        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        close()
        val read = withTimeout(10_000) { library.state.first { state -> state.editions.flatMap { it.chapters }.single { it.title == "Chapter" }.read } }

        assertEquals(LibraryActivity.Adding, read.activity)
        gate.complete(Unit)
        assertEquals(2, idle().editions.size)
        assertTrue(progress().completed)
    }

    private fun Fixture.historyEntries(): List<String> =
        withRawConnection(databasePath) { it.rows("SELECT chapter_id, read_at FROM reading_history ORDER BY chapter_id") }

    private fun Fixture.historyRows(): Long = withRawConnection(databasePath) { it.long("SELECT count(*) FROM reading_history") }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun pageIndicatorCountsOnlyPagesWithRowsInsideTheViewport() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        runDesktopComposeUiTest(width = 400, height = 664) {
            setContent { RenkanApp(library = library) }
            onNodeWithText("Page 1").assertIsDisplayed()
            assertEquals(0.25f, reader.scrollBy(0.25f))
            val pages = assertIs<ReaderView.Showing>(reader.view.value).pages
            assertEquals(listOf(1, 2), pages.map { it.number })
            assertEquals(600f, pages.last().top)
            onNodeWithText("Page 1").assertIsDisplayed()

            reader.scrollBy(0.75f)
            onNodeWithText("Pages 1–2").assertIsDisplayed()
            reader.scrollBy(598.75f)
            onNodeWithText("Page 2").assertIsDisplayed()
        }
        close()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun dismissingReadingModeSavesNeitherUnsettledScrollingNorAnUntouchedPagedChapter() = fixture {
        val (first, middle, last) = addSeries("Ch. 1.cbz", "Ch. 2.cbz", "Ch. 3.cbz", pages = 1).chapters
        val before = storage { db -> db.read { listOf(it.readingProgress(first.id), it.readingProgress(last.id)) } }
        val column = open("Ch. 1")
        column.drawn()
        runComposeUiTest {
            setContent { RenkanApp(library = library) }
            waitForIdle()
            assertTrue(column.scrollBy(50f) > 0f)
            repeat(2) {
                onNodeWithContentDescription("Reading mode").performClick()
                onNodeWithText("Close").performClick()
            }
            assertSame(column, library.reader.value)
        }
        close()
        val pivot = open("Ch. 2")
        pivot.drawn()
        pivot.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        library.openAdjacentChapter(middle.id, forward = true)
        val paged = assertNotNull(library.reader.value)
        paged.setViewport(400, 600)
        assertEquals(ReadingMode.TwoPages, paged.drawn().mode)
        runComposeUiTest {
            setContent { RenkanApp(library = library) }
            repeat(2) {
                onNodeWithContentDescription("Reading mode").performClick()
                onNodeWithText("Close").performClick()
            }
            assertSame(paged, library.reader.value)
        }
        close()
        library.close()
        assertEquals(before, storage { db -> db.read { listOf(it.readingProgress(first.id), it.readingProgress(last.id)) } })
        assertEquals(1, historyRows(), "Only the deliberate layout change in the middle chapter adds history.")
    }

    @Test
    fun openingAndResizingAddNoHistoryAndReadingAddsOneEntryThatOpensTheChapter() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        reader.setViewport(500, 700)
        reader.drawn()
        close()
        val again = open()
        again.firstShown()
        assertEquals(emptyList(), library.state.value.history)

        again.drawn()
        again.scrollBy(900f)
        again.settle()
        close()
        val listed = withTimeout(10_000) { library.state.first { it.history.isNotEmpty() } }
        val entry = listed.history.single()
        library.openChapter(entry.chapterId)
        val reopened = assertNotNull(library.reader.value)
        reopened.setViewport(400, 600)
        reopened.firstShown()
        close()

        assertEquals(reader.chapterId, entry.chapterId)
        assertEquals("Chapter", entry.chapterTitle)
        assertEquals(reader.chapterId, reopened.chapterId)
        assertNotNull(progress().position)
        assertEquals(1, historyRows())
    }

    @Test
    fun markingUnreadWhileTheChapterIsStillOpeningStopsItsSavingWithTheResetNotice() = fixture {
        add(archive("Chapter.cbz", 1, 2))
        val gate = CompletableDeferred<Unit>().also { documents.openGate = it }
        val reader = open()
        documents.openEntered.await()

        library.markUnread(library.state.value.onlyChapter())
        withTimeout(10_000) { library.state.first { it.onlyChapter().generation == 1L } }
        gate.complete(Unit)
        reader.drawn()
        reader.scrollBy(10_000f)
        reader.settle()
        repeat(20) {
            (reader.view.value as? ReaderView.Showing)?.let { reader.drawn(it.frame) }
            delay(20)
        }
        val notice = (reader.view.value as ReaderView.Showing).notice
        close()

        assertTrue(notice?.contains("reset") == true, notice)
        val progress = progress()
        assertEquals(1, progress.generation)
        assertNull(progress.position)
        assertTrue(!progress.completed)
        assertEquals(0, historyRows())
    }

    @Test
    fun markingTheOpenChapterUnreadStopsSavingItsPlaceWithTheResetNotice() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()

        library.markUnread(library.state.value.onlyChapter())
        val notice = withTimeout(10_000) { reader.view.first { (it as? ReaderView.Showing)?.notice != null } } as ReaderView.Showing
        reader.scrollBy(900f)
        reader.settle()
        close()

        assertTrue("reset" in notice.notice!!, notice.notice)
        val progress = progress()
        assertEquals(1, progress.generation)
        assertNull(progress.position)
        assertEquals(0, historyRows())
    }

    @Test
    fun markingUnreadRightAfterGoingBackLeavesTheChapterStartedOver() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        reader.scrollBy(-300f)
        reader.settle()

        close()
        library.markUnread(library.state.value.onlyChapter())
        withTimeout(10_000) { library.state.first { it.notice == "Marked “Chapter” unread." } }

        assertEquals(ReadingProgress(reader.chapterId, 1, null, null, null, completed = false), progress())
    }

    @Test
    fun markingReadKeepsTheSavedPlaceAndAddsNoHistory() = fixture {
        add(archive("Chapter.cbz", 1, 2, 3))
        val reader = open()
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        close()
        val read = withTimeout(10_000) { library.state.first { it.history.isNotEmpty() } }

        library.markRead(library.state.value.onlyChapter())
        val marked = withTimeout(10_000) { library.state.first { it.onlyChapter().read } }

        assertEquals(read.history, marked.history)
        assertTrue(marked.onlyChapter().started)
        val progress = progress()
        assertTrue(progress.completed)
        assertNotNull(progress.position)
        assertEquals(1, historyRows())
    }

    @Test
    fun relinkWhileARetryWaitsForTheEarlierFileOpensTheChapterFromTheNewOneAtOnce() = fixture {
        val file = archive("Chapter.cbz", 1, 2)
        add(file)
        val moved = Files.move(file, files.resolve("Moved.cbz"))
        val reader = open()
        withTimeout(10_000) { reader.view.first { it is ReaderView.Failed } }
        val gate = CompletableDeferred<Unit>().also { documents.openGate = it }
        reader.retry()
        withTimeout(10_000) { documents.openEntered.await() }

        picker.archives.addLast(moved)
        library.relink(reader.chapterId)
        try {
            reader.drawn()
        } finally {
            gate.complete(Unit)
        }
        idle()
        reader.scrollBy(10_000f)
        reader.settle()
        reader.drawFramesUntil { (reader as ReaderSession).savedAsRead }
        val shown = reader.view.value as ReaderView.Showing
        close()

        assertNull(shown.problem)
        assertTrue(progress().completed)
        assertEquals(1, historyRows())
        assertEquals(0, resources.decoders.inUse)
    }

    @Test
    fun missingFolderPageIsReadAgainOnRetryOnlyOnceItsBytesAreTheSameAgain() = fixture {
        val folder = Files.createDirectories(files.resolve("Chapter"))
        for (label in 1..2) Files.write(folder.resolve("$label.png"), RealImages.stripedPng(800, 1200, band = 1200, first = label))
        picker.folders.addLast(folder)
        idle()
        library.addFolder()
        idle()
        val page = folder.resolve("2.png")
        val original = Files.readAllBytes(page)
        Files.delete(page)

        val reader = open()
        withTimeout(10_000) { while (documents.failedReads.get() < 1) delay(10) }
        reader.scrollBy(10_000f)
        reader.settle()
        val missing = withTimeout(10_000) { reader.view.first { (it as? ReaderView.Showing)?.problem != null } } as ReaderView.Showing
        assertTrue(ReaderAction.Retry in missing.problem!!.actions, "${missing.problem}")

        Files.write(page, RealImages.stripedPng(800, 1200, band = 1200, first = 9))
        reader.retry()
        withTimeout(10_000) { while (documents.failedReads.get() < 2) delay(10) }
        repeat(25) {
            (reader.view.value as? ReaderView.Showing)?.let { reader.drawn(it.frame) }
            delay(20)
        }
        assertTrue(!(reader as ReaderSession).savedAsRead, "A page with other bytes completed the chapter.")

        Files.write(page, original)
        reader.retry()
        reader.drawFramesUntil { reader.savedAsRead }
        close()
        assertTrue(progress().completed)
    }

    /** Adds a folder of chapter archives named [names], each with [pages] pages, as one edition. */
    private suspend fun Fixture.addSeries(vararg names: String, pages: Int = 3): LibraryEdition {
        val folder = Files.createDirectories(files.resolve("Series"))
        for (name in names) Files.write(folder.resolve(name), Files.readAllBytes(archive("$name.tmp", *IntArray(pages) { it + 1 })))
        picker.folders.addLast(folder)
        idle()
        library.addFolder()
        return idle().editions.single()
    }

    @Test
    fun aDirectOpenKeepsTheCurrentReaderUntilItNavigatesOrCloses() = fixture {
        val (one, two) = addSeries("1.cbz", "2.cbz").chapters
        library.openChapter(one.id)
        val first = assertNotNull(library.reader.value)
        library.openChapter(two.id)
        assertSame(first, library.reader.value)
        library.openAdjacentChapter(one.id, forward = true)
        assertEquals(two.id, library.reader.value?.chapterId)
        close()
        assertEquals(0, historyRows())
    }

    private suspend fun ReaderHandle.show(): ChapterReader =
        assertNotNull(reader.value).also { it.setViewport(400, 600); it.drawn() }

    @Test
    fun occupiedNeighboursFocusTheirReaderAndFreeOnesReuseTheRequestingReader() = fixture(multipleReaders = true) {
        val (one, two, three) = addSeries("1.cbz", "2.cbz", "3.cbz").chapters
        val left = assertNotNull(library.openReader(one.id))
        val right = assertNotNull(library.openReader(two.id))
        val first = left.show()
        val second = right.show()
        assertSame(right, library.openReader(two.id))
        assertSame(right, left.adjacent(one.id, forward = true))
        assertSame(first, left.reader.value)
        assertSame(second, right.reader.value)
        assertSame(right, right.adjacent(two.id, forward = true))
        assertEquals(three.id, right.show().chapterId)
        assertNull(right.adjacent(two.id, forward = false))
        assertSame(left, left.adjacent(one.id, forward = true))
        assertEquals(two.id, left.show().chapterId)
        assertEquals(setOf(left, right), library.readers.value.toSet())
        assertEquals(0, historyRows())
        library.close()
        assertTrue(library.readers.value.isEmpty())
        assertEquals(0, resources.tileBytes.inUse)
        assertEquals(0, resources.inputBytes.inUse)
        assertEquals(0, resources.decoders.inUse)
    }

    @Test
    fun reopeningWaitsForAnotherReadersFailedSettledSaveAndBlocksRestoreUntilDrained() = fixture(multipleReaders = true) {
        val (one, two) = addSeries("1.cbz", "2.cbz").chapters
        val handle = assertNotNull(library.openReader(one.id))
        val first = handle.show()
        library.rawExecuteBetweenTransactions(databasePath, "CREATE TRIGGER refuse_history BEFORE INSERT ON reading_history BEGIN SELECT RAISE(ABORT, 'full'); END")
        try {
            first.moveAndSettle()
            first.view.first { it is ReaderView.Showing && it.notice == "Your place couldn't be saved." }
        } finally {
            library.rawExecuteBetweenTransactions(databasePath, "DROP TRIGGER refuse_history")
        }
        first.scrollBy(300f)
        val held = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val db = library.openDatabase()
        val holding = scope.launch { db.read { held.complete(Unit); check(release.await(20, TimeUnit.SECONDS)) } }
        held.await()
        val reopening = try {
            handle.close()
            assertTrue(library.readers.value.isEmpty())
            library.assertRestoreRefused()
            val waiting = scope.async(start = CoroutineStart.UNDISPATCHED) { library.openReader(one.id) }
            assertTrue(!waiting.isCompleted)
            val other = assertNotNull(library.openReader(two.id))
            assertEquals(listOf(other), library.readers.value)
            waiting
        } finally {
            release.countDown()
        }
        holding.join()
        val reopened = assertNotNull(reopening.await())
        val shown = reopened.show().firstShown()
        assertEquals(2, shown.pages.first().number)
        assertEquals(-300f, shown.pages.first().top)
        assertNull(shown.notice)
        assertEquals(listOf(one.id), db.read { it.readingHistory(10).map { row -> row.chapterId } })
        assertEquals(0.5, assertNotNull(db.read { it.readingProgress(one.id).position }).anchor.offset)
    }

    private suspend fun LibraryController.assertRestoreRefused() {
        val version = state.value.listingVersion
        val listing = RestoreListing()
        try {
            assertNull(listing.write(version, {}, { true }) { error("Restore ran while reading") })
        } finally {
            listing.release()
        }
        try {
            assertNull(listing.claim(version, {}, { true }) { error("Merge ran while reading") })
        } finally {
            listing.release()
        }
    }

    @Test
    fun restoreAndMergeExcludeNewReadersUntilRelease() = fixture(multipleReaders = true) {
        val chapter = add(archive("Chapter.cbz", 1)).onlyChapter()
        for (merge in listOf(false, true)) {
            val version = idle().listingVersion
            val listing = library.RestoreListing()
            try {
                val run: suspend () -> Boolean = {
                    assertNull(library.openReader(chapter.id))
                    true
                }
                val accepted = if (merge) listing.claim(version, {}, { true }, run) else listing.write(version, {}, { true }, run)
                assertEquals(true, accepted)
                assertNull(library.openReader(chapter.id))
            } finally {
                listing.release()
            }
            library.showStored(null)
        }
        val reader = assertNotNull(library.openReader(chapter.id))
        library.assertRestoreRefused()
        assertSame(reader, library.readers.value.single())
    }

    @Test
    fun resetChangedAndFailedChecksAffectOnlyTheRightReaders() = fixture(multipleReaders = true) {
        val (one, two, three) = addSeries("1.cbz", "2.cbz", "3.cbz").chapters
        val first = assertNotNull(library.openReader(one.id)).show()
        val second = assertNotNull(library.openReader(two.id)).show()
        val third = assertNotNull(library.openReader(three.id)).show()
        library.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE manifest_revision RENAME TO manifest_revision_away")
        try {
            assertNull(library.showStored(null))
        } finally {
            library.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE manifest_revision_away RENAME TO manifest_revision")
        }
        library.showStored(null)
        library.markUnread(one)
        first.view.first { it is ReaderView.Showing && it.notice?.contains("reset") == true }
        picker.archives.addLast(archive("Changed.cbz", 4, 5, 6))
        library.relink(two.id)
        question().answer(true)
        second.view.first { it is ReaderView.Showing && it.notice?.contains("changed") == true }
        assertTrue("reset" in assertNotNull(first.firstShown().notice))
        assertNull(third.firstShown().notice)
        listOf(first, second, third).forEach { it.scrollBy(900f); it.settle() }
        library.close()
        assertNull(progressOf(one.id).position)
        assertNull(progressOf(two.id).position)
        assertEquals(0.5, assertNotNull(progressOf(three.id).position).anchor.offset)
        assertEquals(1, historyRows())
    }

    private fun ChapterReader.displayedTiles() =
        assertIs<ReaderView.Showing>(view.value).pages.associate { page ->
            page.number to page.tiles.map { it.image }
        }

    @Test
    fun twoReadersKeepTheirTilesDuringALargePreviewAndScheduledCopy() = fixture(multipleReaders = true) {
        val (one, two) = addSeries("1.cbz", "2.cbz").chapters
        val first = assertNotNull(library.openReader(one.id)).show()
        val second = assertNotNull(library.openReader(two.id)).show()
        val before = listOf(first, second).associateWith { it.displayedTiles() }
        for (pages in before.values) assertTrue(pages.isNotEmpty() && pages.values.all { it.isNotEmpty() })
        val contents = proto {
            source(7, "Site")
            repeat(2_000) { n -> series(7, "/$n") { text(3, "Title $n"); chapter("/chapter") { float(9, 1f) } } }
        }
        val picked = object : PickedBackup {
            override suspend fun <T> read(block: suspend (InputStream, Long?) -> T) =
                contents.inputStream().use { block(it, contents.size.toLong()) }
        }
        val preview = BackupController({ picked }, root.resolve("preview"), library.state, 1L shl 30, scope)
        val schedule = DesktopSchedule(root.resolve("schedule"), Files.createDirectory(root.resolve("copies")), preview.memory, DESKTOP_COPY_CAPACITY)
        try {
            schedule.confirm(DailyOptions(2), 0, acknowledged = true)
            preview.choose()
            val result = preview.state.first { it !is BackupState.Working }
            if (result is BackupState.AppNeeded) preview.readAs(result.choices.first())
            assertIs<BackupState.Shown>(preview.state.first { it !is BackupState.Working && it !is BackupState.AppNeeded })
            assertTrue(preview.memory.inUse > 0)
            assertEquals(CopyResult.Saved, schedule.onForeground(library.openDatabase()))
            for ((reader, pages) in before) {
                val after = reader.displayedTiles()
                assertEquals(pages.keys, after.keys)
                for ((page, images) in pages) {
                    val shown = after.getValue(page)
                    assertEquals(images.size, shown.size)
                    images.forEachIndexed { index, image ->
                        assertSame(image, shown[index], "Replaced tile $index on page $page of ${reader.chapterId}")
                    }
                }
            }
            assertTrue(resources.tileBytes.inUse > 0)
            assertEquals(ReaderLimits.Desktop, resources.limits)
            assertTrue(resources.decoders.peak in 1..3)
            assertTrue(resources.tileBytes.peak <= resources.limits.tileBytes)
            assertTrue(resources.inputBytes.peak <= resources.limits.inputBytes)
            assertEquals(0, historyRows())
            first.moveAndSettle()
            second.moveAndSettle()
        } finally {
            preview.end()
            schedule.close()
        }
        library.close()
        assertEquals(2, historyRows())
    }

    @Test
    fun chaptersAreListedInTheNaturalOrderOfTheirTitles() = fixture {
        val edition = addSeries("Ch. 1.5.cbz", "Ch. 1.cbz", "Ch. 10.cbz", "Ch. 2.cbz")

        assertEquals(listOf("Ch. 1", "Ch. 1.5", "Ch. 2", "Ch. 10"), edition.chapters.map { it.title })
    }

    /** The reading progress of [chapterId], read through a separate connection once the library closed. */
    private suspend fun Fixture.progressOf(chapterId: ChapterId): ReadingProgress {
        library.close()
        val db = LibraryDatabase.open(databasePath, PackageFormat.Apk)
        try {
            return db.read { it.readingProgress(chapterId) }
        } finally {
            db.close()
        }
    }

    private suspend fun <T> Fixture.storage(block: suspend (LibraryDatabase) -> T): T {
        val db = LibraryDatabase.open(databasePath, PackageFormat.Apk)
        return try {
            block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun Fixture.restarted(): LibraryController =
        LibraryController(databasePath, PackageFormat.Apk, documents, picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()))
            .also { library -> library.state.first { it.loaded } }

    /** Adds a repository that lists one extension with one source, and approves the extension. */
    private fun LibraryWriter.approvedOrigin(): SourceOrigin {
        val signer = Sha256("ab".repeat(32))
        val repository = catalog.addRepository("https://one.example/index.pb")
        val index = CatalogFixtures.store(listOf(CatalogFixtures.extension("app.example", listOf(CatalogFixtures.source(7)), versionCode = 1)), signingKey = signer.hex)
        catalog.activateCatalog(catalog.beginRefresh(repository), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog, Clock.System.now())
        val approval = PackageApproval(repository, "app.example", signer, 1, Sha256("1".padStart(64, '0')), PackageFormat.Apk)
        activation.startProbe(approval, checkNotNull(catalog.repository(repository)).snapshot)
        activation.activate(approval)
        return SourceOrigin(repository, signer)
    }

    private val remoteListing = RemoteEditionListing(
        "/series", "Remote", listOf("1", "2", "3").map { RemoteChapterListing("/$it", "Ch. $it", it) },
    )

    /**
     * Makes [edition] one from a source, which was only read unless it was [added]. Its pages still come from its files,
     * in place of the source pages the library cannot read yet.
     */
    private suspend fun Fixture.readFromASource(edition: LibraryEdition, added: Boolean = false): SourceInstanceId {
        val source = storage { db ->
            db.write { writer ->
                writer.remote.addSource(SourceConfiguration("app.example", SourceId(7), null, SourceProfileId.Default), writer.approvedOrigin(), SourceLabels())
            }
        }
        withRawConnection(databasePath) { connection ->
            connection.execSQL("INSERT INTO remote_edition VALUES ('${edition.id.value}', '${source.value}', '/series', NULL, 0, 0, ${if (added) 1 else 0})")
            edition.chapters.forEachIndexed { index, chapter ->
                connection.execSQL(
                    "INSERT INTO remote_chapter VALUES ('${chapter.id.value}', '${edition.id.value}', '/${index + 1}', 'Ch. ${index + 1}', $index, 1)",
                )
            }
        }
        return source
    }

    /** The chapter that opens, which takes a moment for a title the library does not list. */
    private suspend fun LibraryController.reading(): ChapterReader =
        withTimeout(10_000) { reader.filterNotNull().first() }.also { it.setViewport(400, 600) }

    /**
     * Asks [library] for [chapterId], which it does not list, and does [next] before the library can
     * look that chapter up. Returns once the lookup ended.
     */
    private suspend fun Fixture.openBeforeLookup(library: LibraryController, chapterId: ChapterId, next: () -> Unit = {}) {
        val jobs = scope.coroutineContext.job
        // The lookup reads the database, which runs one transaction at a time.
        val lookup = library.openDatabase().read {
            val running = jobs.children.toSet()
            library.openChapter(chapterId)
            val started = jobs.children.toSet() - running
            next()
            started
        }
        assertTrue(lookup.isNotEmpty(), "The library did not look the chapter up.")
        withTimeout(10_000) { lookup.joinAll() }
    }

    private suspend fun ChapterReader.moveAndSettle() {
        drawn()
        scrollBy(900f)
        settle()
    }

    @Test
    fun removedTitleFromASourceOpensAndResumesWhileItStaysRemovedUntilItIsRestored() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz", "Ch. 3.cbz")
        val (one, two) = edition.chapters
        library.close()
        readFromASource(edition, added = true)
        fun LibraryState.assertStillRemoved() {
            assertEquals(emptyList(), editions)
            assertEquals(listOf(edition.id), removed.map { it.id })
            assertEquals(emptyList(), history)
        }

        val first = restarted()
        first.removeEdition(edition.id)
        withTimeout(10_000) { first.state.first { it.removed.isNotEmpty() && !it.savingEditionChange } }
        first.openChapter(one.id)
        first.reading().moveAndSettle()
        first.state.value.assertStillRemoved()
        first.closeChapter()
        withTimeout(10_000) { first.state.first { it.unlisted?.chapters?.first()?.started == true } }.assertStillRemoved()
        first.close()

        val second = restarted()
        second.openChapter(one.id)
        assertEquals(2, second.reading().firstShown().pages.first().number, "The chapter did not open where it was left.")
        second.openAdjacentChapter(one.id, forward = true)
        assertEquals(two.id, second.reader.value?.chapterId)
        second.reading().moveAndSettle()
        second.closeChapter()
        withTimeout(10_000) { second.state.first { it.unlisted?.chapters?.get(1)?.started == true } }.assertStillRemoved()
        second.close()

        val third = restarted()
        third.state.value.assertStillRemoved()
        third.restoreEdition(edition.id)
        val restored = withTimeout(10_000) { third.state.first { it.editions.isNotEmpty() && !it.savingEditionChange } }
        assertEquals(emptyList(), restored.removed)
        assertEquals(edition.chapters.map { it.id }, restored.editions.single().chapters.map { it.id })
        assertEquals(listOf(true, true, false), restored.editions.single().chapters.map { it.started })
        assertEquals(listOf(two.id, one.id), restored.history.map { it.chapterId })
        third.close()
    }

    @Test
    fun titleOfASourceThatIsGoneStaysReadableAndKeepsItsReadingOnceTheSourceIsConnectedAgain() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz", "Ch. 3.cbz")
        val one = edition.chapters.first()
        library.close()
        val source = readFromASource(edition, added = true)
        storage { db -> db.write { writer -> writer.catalog.removeRepository(writer.catalog.repositories().single().id) } }

        val without = restarted()
        assertEquals(edition.chapters.map { it.id }, without.state.value.editions.single().chapters.map { it.id })
        without.openChapter(one.id)
        without.reading().moveAndSettle()
        without.closeChapter()
        withTimeout(10_000) { without.state.first { it.history.isNotEmpty() } }
        without.close()

        val progress = storage { db ->
            val progress = db.read { it.readingProgress(one.id) }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginRefresh(edition.id) } }
            db.write { writer -> writer.remote.reconnectSource(source, checkNotNull(writer.remote.source(source)).connection, writer.approvedOrigin()) }
            val ticket = db.write { it.remote.beginRefresh(edition.id) }
            db.write { it.remote.refreshEdition(ticket, remoteListing, Clock.System.now()) }
            progress
        }
        assertNotNull(progress.position)

        val again = restarted()
        assertEquals(edition.chapters.map { it.id }, again.state.value.editions.single().chapters.map { it.id })
        assertEquals(listOf(one.id), again.state.value.history.map { it.chapterId })
        again.close()
        assertEquals(progress, storage { db -> db.read { it.readingProgress(one.id) } })
    }

    @Test
    fun titleRestoredWhileItsChapterIsOpenIsListedOnceAndKeepsItsNeighbours() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        val (one, two) = edition.chapters
        library.close()
        readFromASource(edition, added = true)
        storage { db -> db.write { it.removeEdition(edition.id, Clock.System.now()) } }

        val reopened = restarted()
        val handle = assertNotNull(reopened.openReader(one.id))
        reopened.reading()
        assertEquals(assertNotNull(reopened.state.value.unlisted), handle.unlisted.value)
        reopened.restoreEdition(edition.id)
        val restored = withTimeout(10_000) { reopened.state.first { it.editions.isNotEmpty() && !it.savingEditionChange } }
        assertNull(restored.unlisted)
        assertNull(handle.unlisted.value)
        assertEquals(two.id, restored.adjacentChapter(one.id, forward = true)?.id)
        assertEquals(one.id, reopened.reader.value?.chapterId)
        reopened.close()
    }

    @Test
    fun chapterOpensWhenItsTitleIsRestoredBeforeTheLibraryLookedItUp() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        val (one, two) = edition.chapters
        library.close()
        readFromASource(edition, added = true)
        storage { db -> db.write { it.removeEdition(edition.id, Clock.System.now()) } }

        val reopened = restarted()
        val busy = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val restoring = scope.launch {
            reopened.openDatabase().write { writer ->
                busy.complete(Unit)
                runBlocking { release.await() }
                writer.restoreEdition(edition.id)
            }
        }
        busy.await()
        reopened.openChapter(one.id)
        release.complete(Unit)
        restoring.join()

        assertEquals(one.id, reopened.reading().chapterId)
        val shown = reopened.state.value
        assertEquals(listOf(edition.id), shown.editions.map { it.id })
        assertEquals(emptyList(), shown.removed)
        assertNull(shown.unlisted)
        assertEquals(two.id, shown.adjacentChapter(one.id, forward = true)?.id)
        reopened.close()
    }

    @Test
    fun unlistedChaptersInvalidateAnOutstandingSpaceProbe() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        library.close()
        readFromASource(edition)
        val reopened = restarted()
        val version = reopened.state.value.listingVersion
        val probing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val phases = mutableListOf<RestorePhase>()
        val restore = RestoreController(reopened, root.resolve("stages"), 128L shl 20, scope, RestoreCapacity { _, usage ->
            phases.add(usage.phase)
            probing.complete(Unit)
            resume.await()
            RestoreSpace(1024, 1024)
        })
        val window = restore.openWindow { entry ->
            if (!entry.claim()) return@openWindow null
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T) = byteArrayOf(0).inputStream().use { block(it, 1L) }
            }
        }
        try {
            withTimeout(10_000) {
                window.choose()
                probing.await()
                reopened.openChapter(edition.chapters.first().id)
                reopened.state.first { it.unlisted?.chapters?.size == 2 }
                assertEquals(version, reopened.state.value.listingVersion)
                resume.complete(Unit)
                window.frame.first { it.step == RestoreStep.Refused }
                assertEquals(listOf(RestorePhase.Stage), phases)
            }
        } finally {
            resume.complete(Unit)
            restore.end()
            reopened.close()
        }
    }

    @Test
    fun closingWhileAnUnlistedTitleIsBeingShownKeepsItsChapterFromOpening() = fixture {
        val edition = addSeries("Ch. 1.cbz")
        library.close()
        readFromASource(edition)

        val reopened = restarted()
        val closed = CompletableDeferred<Unit>()
        // Sees the title on the thread that shows it, and goes back at once.
        val watching = scope.launch(Dispatchers.Unconfined) {
            reopened.state.first { it.unlisted != null }
            reopened.closeChapter()
            closed.complete(Unit)
        }
        reopened.openChapter(edition.chapters.single().id)
        withTimeout(10_000) {
            closed.await()
            // Taken back once the library knows that the chapter may not open.
            reopened.state.first { it.unlisted == null }
        }
        assertNull(reopened.reader.value)
        watching.join()
        reopened.close()
    }

    @Test
    fun openingAnUnlistedTitleGivesWayToWhatThePersonDoesNext() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        val (one, two) = edition.chapters
        add(archive("Local.cbz", 1))
        val local = idle().editions.single { it.id != edition.id }
        library.close()
        val source = readFromASource(edition)
        val unresolved = ChapterId("unresolved")
        withRawConnection(databasePath) { connection ->
            connection.execSQL("INSERT INTO series (id, title) VALUES ('other', 'Other')")
            connection.execSQL("INSERT INTO edition (id, series_id) VALUES ('other', 'other')")
            connection.execSQL("INSERT INTO chapter (id, edition_id) VALUES ('${unresolved.value}', 'other')")
            connection.execSQL("INSERT INTO remote_edition VALUES ('other', '${source.value}', '/other', NULL, 0, 0, 1)")
            connection.execSQL("INSERT INTO remote_chapter VALUES ('${unresolved.value}', 'other', '/1', 'Ch. 1', 0, 1)")
        }

        val reopened = restarted()
        openBeforeLookup(reopened, one.id) { reopened.openChapter(two.id) }
        assertEquals(two.id, reopened.reading().chapterId)
        reopened.closeChapter()

        openBeforeLookup(reopened, one.id) {
            reopened.openChapter(local.chapters.single().id)
            assertEquals(local.chapters.single().id, reopened.reader.value?.chapterId)
        }
        assertEquals(local.chapters.single().id, reopened.reader.value?.chapterId)
        reopened.closeChapter()

        openBeforeLookup(reopened, one.id) { reopened.closeChapter() }
        assertNull(reopened.reader.value, "A chapter asked for before going back to the library opened.")

        assertNull(reopened.state.value.editions.single { it.seriesTitle == "Other" }.chapters.single().revision)
        openBeforeLookup(reopened, one.id) { reopened.openChapter(unresolved) }
        assertNull(reopened.reader.value, "A chapter asked for before one whose pages aren't known opened.")

        reopened.removeEdition(local.id)
        withTimeout(10_000) { reopened.state.first { it.removed.isNotEmpty() && !it.savingEditionChange } }
        openBeforeLookup(reopened, local.chapters.single().id)
        assertNull(reopened.reader.value, "A removed local title opened.")
        reopened.close()
    }

    @Test
    fun titleReadBeforeItIsAddedOpensFromHistoryAfterARestartAndKeepsItsReadingWhenAdded() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz", "Ch. 3.cbz")
        val (one, two) = edition.chapters
        library.close()
        val source = readFromASource(edition)

        val first = restarted()
        val listed = first.state.value
        assertEquals(listOf(emptyList(), emptyList()), listOf(listed.editions, listed.removed))
        assertNull(listed.unlisted)
        assertEquals(emptyList(), listed.history)

        // Looking at a chapter saves nothing. Moving in it does.
        first.openChapter(one.id)
        first.reading().drawn()
        first.closeChapter()
        first.openChapter(one.id)
        first.reading().run {
            drawn()
            assertEquals(emptyList(), first.state.value.history)
            scrollBy(900f)
            settle()
        }
        first.closeChapter()
        assertEquals(listOf(one.id), withTimeout(10_000) { first.state.first { it.history.isNotEmpty() } }.history.map { it.chapterId })
        first.close()

        val second = restarted()
        val recent = second.state.value
        assertEquals(listOf(emptyList(), emptyList()), listOf(recent.editions, recent.removed))
        val entry = recent.history.single()
        assertEquals(one.id to edition.id, entry.chapterId to entry.editionId)
        assertNull(recent.unlisted, "Listing recent chapters loaded their title's pages.")
        second.openChapter(entry.chapterId)
        assertEquals(2, second.reading().firstShown().pages.first().number, "The chapter did not open where it was left.")
        assertEquals(two.id, second.state.value.adjacentChapter(one.id, forward = true)?.id)
        second.openAdjacentChapter(one.id, forward = true)
        assertEquals(two.id, second.reader.value?.chapterId)
        second.reading().run {
            drawn()
            scrollBy(900f)
            settle()
        }
        second.closeChapter()
        withTimeout(10_000) { second.state.first { it.history.size == 2 } }
        second.markRead(assertNotNull(second.state.value.unlisted).chapters[0])
        withTimeout(10_000) { second.state.first { it.unlisted?.chapters?.get(0)?.read == true } }
        second.close()

        val (before, added) = storage { db ->
            val before = db.read { reader -> listOf(one, two).map { reader.readingProgress(it.id) } to reader.readingHistory(10) }
            val ticket = db.read { it.remote.sourceTicket(source) }
            before to db.write { it.remote.addEdition(ticket, remoteListing, Clock.System.now()) }
        }
        assertEquals(edition.id to RemoteAddOutcome.Added, added.editionId to added.outcome)
        storage { db ->
            assertEquals(before, db.read { reader -> listOf(one, two).map { reader.readingProgress(it.id) } to reader.readingHistory(10) })
        }

        val third = restarted()
        val shown = third.state.value
        assertEquals(edition.chapters.map { it.id }, shown.editions.single().chapters.map { it.id })
        assertEquals(listOf(true, false, false), shown.editions.single().chapters.map { it.read })
        assertEquals(listOf(true, true, false), shown.editions.single().chapters.map { it.started })
        assertEquals(listOf(two.id, one.id), shown.history.map { it.chapterId })
        third.close()
    }

    @Test
    fun nextAndPreviousChaptersOpenInTheLayoutBeingReadAtTheirStartAndEndWithoutSavingOrCompleting() = fixture {
        val (one, two) = addSeries("Ch. 1.cbz", "Ch. 2.cbz").chapters
        val listed = library.state.value
        assertEquals(two.id, listed.adjacentChapter(one.id, forward = true)?.id)
        assertEquals(one.id, listed.adjacentChapter(two.id, forward = false)?.id)
        assertNull(listed.adjacentChapter(two.id, forward = true))
        assertNull(listed.adjacentChapter(one.id, forward = false))

        val first = open("Ch. 1")
        first.drawn()
        first.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        library.openAdjacentChapter(one.id, forward = true)
        val second = assertNotNull(library.reader.value)
        assertEquals(two.id, second.chapterId)
        second.setViewport(400, 600)
        val start = second.drawn()
        assertEquals(listOf(1), start.pages.map { it.number })
        assertEquals(ReadingMode.SinglePage to ReadingDirection.RightToLeft, start.mode to start.direction)

        library.openAdjacentChapter(one.id, forward = true)
        assertSame(second, library.reader.value, "A request for a chapter already left changed the open one.")
        library.openAdjacentChapter(two.id, forward = true)
        assertSame(second, library.reader.value, "The last chapter has no next one.")

        library.openAdjacentChapter(two.id, forward = false)
        val back = assertNotNull(library.reader.value)
        assertEquals(one.id, back.chapterId)
        back.setViewport(400, 600)
        val end = back.drawn()
        assertEquals(listOf(3), end.pages.map { it.number }, "The previous chapter opens at its end.")
        assertEquals(ReadingMode.SinglePage, end.mode)
        repeat(25) {
            (back.view.value as? ReaderView.Showing)?.let { back.drawn(it.frame) }
            delay(20)
        }
        assertTrue(!(back as ReaderSession).savedAsRead, "Opening at the end completed the chapter.")
        close()

        val left = progressOf(one.id)
        assertEquals(ReadingMode.SinglePage to ReadingDirection.RightToLeft, assertNotNull(left.position).let { it.mode to it.direction })
        assertEquals(0.0, left.position.anchor.offset)
        assertTrue(!left.completed, "Leaving a chapter that was not read to its end marked it read.")
        assertNull(progressOf(two.id).position, "Opening the next chapter saved a place in it.")

        val reopened = Fixture(root).apply { idle() }
        val again = reopened.open("Ch. 1").firstShown()
        reopened.close()
        reopened.library.close()
        reopened.scope.cancel()
        assertEquals(ReadingMode.SinglePage to ReadingDirection.RightToLeft, again.mode to again.direction)
        assertEquals(listOf(1), again.pages.map { it.number })
    }

    @Test
    fun chapterOpenedFromOneStillOpeningOrThatCannotBeOpenedPassesTheLayoutOn() = fixture {
        val (one, two, three) = addSeries("Ch. 1.cbz", "Ch. 2.cbz", "Ch. 3.cbz").chapters
        val first = open("Ch. 1")
        first.drawn()
        first.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)

        // The person moves on again while the next chapter's pages are still opening.
        val opening = CompletableDeferred<Unit>().also { documents.openGate = it }
        library.openAdjacentChapter(one.id, forward = true)
        withTimeout(10_000) { documents.openEntered.await() }
        library.openAdjacentChapter(two.id, forward = true)
        opening.complete(Unit)
        val third = assertNotNull(library.reader.value)
        assertEquals(three.id, third.chapterId)
        third.setViewport(400, 600)
        assertEquals(ReadingMode.SinglePage to ReadingDirection.RightToLeft, third.drawn().let { it.mode to it.direction })

        // A chapter between them that cannot be opened passes it on too.
        Files.delete(files.resolve("Series").resolve("Ch. 2.cbz"))
        library.openAdjacentChapter(three.id, forward = false)
        val missing = assertNotNull(library.reader.value)
        assertEquals(two.id, missing.chapterId)
        withTimeout(30_000) { missing.view.first { it is ReaderView.Failed } }
        library.openAdjacentChapter(two.id, forward = false)
        val back = assertNotNull(library.reader.value)
        assertEquals(one.id, back.chapterId)
        back.setViewport(400, 600)
        assertEquals(ReadingMode.SinglePage to ReadingDirection.RightToLeft, back.drawn().let { it.mode to it.direction })
        close()
    }

    /** Chooses [layout] for [editionId] through [library] and waits until the library shows it. */
    private suspend fun choose(library: LibraryController, editionId: EditionId, layout: ReadingLayout?): LibraryState = withTimeout(10_000) {
        library.setReadingLayout(editionId, layout)
        library.state.first { state -> state.editions.single { it.id == editionId }.readingLayout == layout && state.activity == null }
    }

    private fun ReaderView.Showing.layout() = ReadingLayout(mode, direction)

    @Test
    fun chaptersOfAnEditionWithAChosenLayoutOpenInItFreshOrAtTheirSavedPlaceAndKeepTheirProgress() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        val (one, two) = edition.chapters
        val read = open("Ch. 1")
        read.drawn()
        read.scrollBy(900f)
        read.settle()
        close()
        val before = progressOf(one.id)
        assertEquals(ReadingMode.Continuous, assertNotNull(before.position).mode)
        val history = historyEntries()
        assertEquals(1, history.size)

        val reopened = restarted()
        try {
            val layout = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            choose(reopened, edition.id, layout)
            reopened.openChapter(two.id)
            val fresh = assertNotNull(reopened.reader.value).also { it.setViewport(400, 600) }
            assertEquals(layout, fresh.firstShown().layout(), "A chapter never read did not open in the edition's layout.")
            reopened.closeChapter()
            reopened.openChapter(one.id)
            val saved = assertNotNull(reopened.reader.value).also { it.setViewport(400, 600) }
            val shown = saved.drawn()
            assertEquals(layout, shown.layout(), "A chapter with a saved place did not open in the edition's layout.")
            assertTrue(shown.pages.any { it.number == 2 }, "The chapter did not open at its saved place.")
            reopened.closeChapter()
        } finally {
            reopened.close()
        }

        assertEquals(history, historyEntries(), "Opening chapters in the edition's layout wrote history or moved when a chapter was read.")
        assertEquals(before, storage { db -> db.read { it.readingProgress(one.id) } }, "Opening in the edition's layout changed the chapter's place, furthest point or read mark.")
        assertNull(storage { db -> db.read { it.readingProgress(two.id) } }.position, "Opening a fresh chapter in the edition's layout saved a place in it.")
    }

    @Test
    fun theEditionsLayoutComesBeforeTheLayoutCarriedToTheNextAndPreviousChapter() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        val (one, two) = edition.chapters
        val layout = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.LeftToRight)
        choose(library, edition.id, layout)

        val first = open("Ch. 1")
        assertEquals(layout, first.drawn().layout())
        first.setLayout(ReadingMode.Continuous, ReadingDirection.TopToBottom)
        withTimeout(10_000) { first.view.first { it is ReaderView.Showing && it.mode == ReadingMode.Continuous } }

        library.openAdjacentChapter(one.id, forward = true)
        val second = assertNotNull(library.reader.value)
        assertEquals(two.id, second.chapterId)
        second.setViewport(400, 600)
        val start = second.drawn()
        assertEquals(layout, start.layout(), "The next chapter kept the layout carried from the one before.")
        assertEquals(listOf(1), start.pages.map { it.number })

        second.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        withTimeout(10_000) { second.view.first { it is ReaderView.Showing && it.mode == ReadingMode.TwoPages } }
        library.openAdjacentChapter(two.id, forward = false)
        val back = assertNotNull(library.reader.value)
        assertEquals(one.id, back.chapterId)
        back.setViewport(400, 600)
        val end = back.drawn()
        assertEquals(layout, end.layout(), "The previous chapter kept the layout carried from the one after.")
        assertEquals(listOf(3), end.pages.map { it.number }, "The previous chapter did not open at its end.")
        close()
    }

    @Test
    fun resettingTheEditionsLayoutOpensChaptersInTheirOwnLayoutAgainAndKeepsTheirProgress() = fixture {
        val edition = addSeries("Ch. 1.cbz", "Ch. 2.cbz")
        val one = edition.chapters.first()
        val read = open("Ch. 1")
        read.drawn()
        read.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        withTimeout(10_000) { read.view.first { it is ReaderView.Showing && it.mode == ReadingMode.SinglePage } }
        read.settle()
        close()
        idle()

        choose(library, edition.id, ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight))
        assertEquals(ReadingMode.TwoPages, open("Ch. 2").firstShown().mode)
        close()
        val reset = choose(library, edition.id, null)
        assertNull(reset.editions.single().readingLayout)

        assertEquals(ReadingLayout(ReadingMode.Continuous, ReadingDirection.TopToBottom), open("Ch. 2").firstShown().layout(), "A fresh chapter kept the reset layout.")
        close()
        assertEquals(ReadingLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft), open("Ch. 1").firstShown().layout(), "A read chapter did not reopen in its own layout.")
        close()
        idle()

        val kept = assertNotNull(progressOf(one.id).position)
        assertEquals(ReadingMode.SinglePage to ReadingDirection.RightToLeft, kept.mode to kept.direction, "Resetting rewrote the chapter's saved layout.")
        assertNull(storage { db -> db.read { it.readingLayout(edition.id) } })
    }

    @Test
    fun anotherEditionOfTheSameTitleKeepsOpeningInItsOwnLayout() = fixture {
        val chosen = addSeries("Ch. 1.cbz")
        val folder = Files.createDirectories(files.resolve("Other"))
        Files.write(folder.resolve("Ch. 9.cbz"), Files.readAllBytes(archive("Other.tmp", 1, 2, 3)))
        picker.folders.addLast(folder)
        library.addFolder()
        val other = idle().editions.single { it.id != chosen.id }
        library.close()
        withRawConnection(databasePath) { connection ->
            connection.execSQL("UPDATE edition SET series_id = (SELECT series_id FROM edition WHERE id = '${chosen.id.value}')")
        }

        val reopened = restarted()
        try {
            val editions = reopened.state.first { it.loaded && it.editions.size == 2 }.editions
            assertEquals(1, editions.map { it.seriesTitle }.distinct().size, "The editions are not of the same title.")
            val layout = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            val shown = choose(reopened, chosen.id, layout)
            assertNull(shown.editions.single { it.id == other.id }.readingLayout)

            reopened.openChapter(other.chapters.single().id)
            val reader = assertNotNull(reopened.reader.value).also { it.setViewport(400, 600) }
            assertEquals(ReadingLayout(ReadingMode.Continuous, ReadingDirection.TopToBottom), reader.firstShown().layout(), "Another edition took the chosen layout.")
            reopened.closeChapter()
            reopened.openChapter(chosen.chapters.single().id)
            val chosenReader = assertNotNull(reopened.reader.value).also { it.setViewport(400, 600) }
            assertEquals(layout, chosenReader.firstShown().layout())
            reopened.closeChapter()
        } finally {
            reopened.close()
        }
        assertNull(storage { db -> db.read { it.readingLayout(other.id) } })
    }

    @Test
    fun theEditionsLayoutStaysWhenTheLibraryRestartsAndWhenAChapterStartsOver() = fixture {
        val edition = addSeries("Ch. 1.cbz")
        val one = edition.chapters.single()
        val read = open("Ch. 1")
        read.drawn()
        read.scrollBy(900f)
        read.settle()
        close()
        val layout = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        choose(library, edition.id, layout)
        library.close()

        val reopened = restarted()
        try {
            val listed = reopened.state.first { it.loaded && it.activity == null }.editions.single()
            assertEquals(layout, listed.readingLayout, "The chosen layout did not survive a restart.")
            reopened.openChapter(one.id)
            val resumed = assertNotNull(reopened.reader.value).also { it.setViewport(400, 600) }
            assertEquals(layout, resumed.firstShown().layout())
            reopened.closeChapter()

            reopened.markUnread(reopened.state.value.editions.single().chapters.single())
            withTimeout(10_000) { reopened.state.first { !it.editions.single().chapters.single().started } }
            reopened.openChapter(one.id)
            val over = assertNotNull(reopened.reader.value).also { it.setViewport(400, 600) }
            val start = over.drawn()
            assertEquals(layout, start.layout(), "A chapter that started over lost the edition's layout.")
            assertEquals(listOf(1), start.pages.map { it.number })
            reopened.closeChapter()
        } finally {
            reopened.close()
        }
    }

    @Test
    fun rescanRecordsMissingPageDetailsOfUnchangedChaptersWithoutChangingThemOrTheirProgress() = fixture {
        val file = files.resolve("Turned.cbz")
        val entries = listOf(
            TestZip.Entry("1.png", RealImages.stripedPng(800, 1200, band = 1200, first = 1), TestZip.DEFLATED),
            TestZip.Entry("2.jpg", TestImages.jpegWith(30, 20, TestImages.exif(6)), TestZip.DEFLATED),
        )
        Files.write(file, TestZip.archive(entries))
        add(file)
        val reader = open("Turned")
        reader.drawn()
        reader.scrollBy(300f)
        reader.settle()
        close()
        library.close()

        fun pages() = withRawConnection(databasePath) { it.rows("SELECT id, manifest_revision_id, ordinal, width, height, byte_count, orientation FROM page ORDER BY ordinal") }
        fun progressRows() = withRawConnection(databasePath) { it.rows("SELECT * FROM reading_progress") }
        val recorded = pages()
        val progress = progressRows()
        assertEquals(listOf("1", "6"), recorded.map { it.substringAfterLast('|') }, "The pages were not recorded with their orientations.")
        assertEquals(1, progress.size)
        // As in a library from before the reader recorded orientations, or sizes for the first page.
        rawExecute(databasePath, "UPDATE page SET orientation = NULL", "UPDATE page SET width = NULL, height = NULL, byte_count = NULL WHERE ordinal = 0")

        val reopened = Fixture(root).apply { idle() }
        val rescanned = reopened.rescanAccepting()
        reopened.library.close()
        reopened.scope.cancel()
        assertEquals("All chapters are ready.", rescanned.notice)
        assertEquals(recorded, pages(), "Rescan did not record the missing details in place.")
        assertEquals(progress, progressRows())
        assertEquals(1L, withRawConnection(databasePath) { it.long("SELECT count(*) FROM manifest_revision") })
    }
}
