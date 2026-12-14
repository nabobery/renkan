package app.renkan.library

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestZip
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ReadingProgress
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Chapters open from the library at their saved place, and settled places are saved alongside other library work. */
class ChapterReadingTest {

    private class Picker : ChapterPicker {
        val archives = ArrayDeque<Path>()

        override suspend fun pickArchive(): LocalDocument? = archives.removeFirstOrNull()?.let(PathDocuments::describe)

        override suspend fun pickFolder(): LocalDocument? = null
    }

    /** Reads through [PathDocuments], holding each index at [gate] while one is set. */
    private class GatedDocuments(private val delegate: LocalDocuments = PathDocuments()) : LocalDocuments by delegate {
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val entered = CompletableDeferred<Unit>()

        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
            gate?.let { gate ->
                entered.complete(Unit)
                gate.await()
            }
            return delegate.index(document, indexer)
        }
    }

    private class Fixture(val root: Path) {
        val databasePath = root.resolve("library.db").toString()
        val files: Path = Files.createDirectories(root.resolve("files"))
        val picker = Picker()
        val documents = GatedDocuments()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val library = LibraryController(databasePath, documents, picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()))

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
            library.rescan()
            delay(50)
            return idle().also { answering.cancel() }
        }

        /** Opens the chapter titled [title] as soon as the library shows it, alongside any running action. */
        suspend fun open(title: String = "Chapter"): ChapterReader {
            val chapter = library.state.first { it.loaded }.editions.flatMap { it.chapters }.single { it.title == title }
            library.openChapter(chapter.id)
            return assertNotNull(library.reader.value).also { it.setViewport(400, 600) }
        }

        suspend fun close() {
            library.closeChapter()
            assertNull(library.reader.value)
        }

        /** The reading progress of the only chapter, read through a separate connection. */
        suspend fun progress(): ReadingProgress {
            val db = LibraryDatabase.open(databasePath)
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

    private fun fixture(test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-reading").toRealPath()
        val fixture = Fixture(root)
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

    private suspend fun ChapterReader.drawn(): ReaderView.Showing = withTimeout(30_000) {
        view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() || page.failure != null } } as ReaderView.Showing
    }

    private suspend fun ChapterReader.firstShown(): ReaderView.Showing = withTimeout(30_000) {
        view.first { it is ReaderView.Showing } as ReaderView.Showing
    }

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
        val release = CountDownLatch(1)
        // Sees the chapter go away on the thread that takes it away, and holds that thread there.
        val watching = scope.launch(Dispatchers.Unconfined) {
            library.reader.collect { shown ->
                if (shown == null) {
                    noticed.complete(Unit)
                    release.await(30, TimeUnit.SECONDS)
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
            release.countDown()
            withTimeout(10_000) { back.join() }
            watching.cancel()
        }
        assertNull(library.reader.value)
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
}
