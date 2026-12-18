package app.renkan.library

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestZip
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A chapter of a title that came from a backup, once a file is linked to it, opens at its saved place
 * through the real database, reader and desktop decoders, and takes the same marks as any other
 * chapter with a file.
 */
class LinkedReadingTest {

    /** Answers file picks in order, and never asks for a folder. */
    private class Picker : ChapterPicker {
        val archives = ArrayDeque<Path>()

        override suspend fun pickArchive(): LocalDocument? = archives.removeFirstOrNull()?.let(PathDocuments::describe)

        override suspend fun pickFolder(): LocalDocument? = null
    }

    private class Fixture(val root: Path) {
        val databasePath = root.resolve("library.db").toString()
        val files: Path = Files.createDirectories(root.resolve("files"))
        val picker = Picker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))

        // Built on first use, so a title can be imported before the library opens its file.
        val library: LibraryController by lazy {
            LibraryController(
                databasePath, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()),
            )
        }

        /** A CBZ of 800 × 1200 pages, each one coloured by its label. */
        fun archive(name: String, vararg labels: Int): Path {
            val file = files.resolve(name)
            val entries = labels.mapIndexed { index, label ->
                TestZip.Entry("${index + 1}.png", RealImages.stripedPng(800, 1200, band = 1200, first = label), TestZip.DEFLATED)
            }
            Files.write(file, TestZip.archive(entries))
            return file
        }

        suspend fun idle(): LibraryState = library.state.first { it.loaded && it.activity == null }

        /** One title from a backup, in the library, with one chapter the other app read and claimed. */
        suspend fun seed(): EditionId {
            val title = ImportFixture.title(
                "/solo", added = true,
                chapters = listOf(ImportFixture.chapter("/1", reading = ImportedReadingFacts(isRead = true, lastPage = 1))),
            ).copy(shownTitle = "Imported title")
            val counts = mapOf(
                ImportRecord.Title to 1, ImportRecord.Chapter to 1, ImportRecord.Reading to 1,
            ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
            withLibrary(databasePath) { db ->
                db.write {
                    it.imports.restoreFresh(
                        ImportFixture.attempt(),
                        ImportFixture.restore(listOf(title), counts, categories = emptyList()),
                        ImportFixture.at,
                    )
                }
            }
            return withLibrary(databasePath) { db ->
                db.read { reader -> reader.series().flatMap { series -> reader.editions(series.id) }.single().id }
            }
        }

        /** Links [file] as the pages of the edition's only chapter, as the library's action does. */
        suspend fun link(file: Path) {
            val chapter = idle().editions.single().chapters.single()
            picker.archives.addLast(file)
            library.linkFile(chapter, hiddenCategory = null, library.state.value.listingVersion, Agreement())
            library.state.first { it.notice == "Linked 1 chapter." }
        }

        /** Opens the linked chapter once the library lists its pages. */
        suspend fun open(): ChapterReader {
            val chapter = idle().editions.single().chapters.single()
            library.openChapter(chapter.id)
            return assertNotNull(library.reader.value).also { it.setViewport(400, 600) }
        }

        fun close() {
            library.closeChapter()
            assertNull(library.reader.value)
        }
    }

    private fun fixture(test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-linked-reading").toRealPath()
        val fixture = Fixture(root)
        try {
            runBlocking {
                withTimeout(60_000) {
                    try {
                        fixture.test()
                    } finally {
                        fixture.library.close()
                    }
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
    fun aLinkedChapterOpensAtItsStartSavesNothingUntilMovedAndReopensWhereItSettled() = fixture {
        seed()
        link(archive("Linked.cbz", 1, 2, 3))

        val first = open()
        val shown = first.drawn()
        assertEquals(1, shown.pages.first().number)
        val chapterId = first.chapterId
        close()
        // Opening the linked chapter writes no place of its own.
        assertNull(library.openDatabase().read { it.readingProgress(chapterId) }.position)

        val reader = open()
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        close()
        val reopened = open()
        val settled = reopened.firstShown()
        close()

        assertEquals(2, settled.pages.first().number)
        val saved = assertNotNull(library.openDatabase().read { it.readingProgress(chapterId) }.position)
        assertEquals(0.5, saved.anchor.offset)
    }

    @Test
    fun markingALinkedChapterUnreadStartsItOverAndStopsTheOpenReaderSaving() = fixture {
        val editionId = seed()
        link(archive("Linked.cbz", 1, 2, 3))
        val chapter = idle().editions.single().chapters.single()
        library.setBookmark(chapter.id, true)
        library.state.first { it.editions.single().chapters.single().bookmarked }

        val reader = open()
        reader.drawn()
        library.markUnread(idle().editions.single().chapters.single())
        val notice = withTimeout(10_000) { reader.view.first { (it as? ReaderView.Showing)?.notice != null } } as ReaderView.Showing
        reader.scrollBy(900f)
        reader.settle()
        close()

        assertTrue("reset" in notice.notice!!, notice.notice)
        val progress = library.openDatabase().read { it.readingProgress(chapter.id) }
        assertEquals(1, progress.generation)
        assertNull(progress.position)
        // The other app's claim no longer counts, and what the person marked stays.
        val claimed = library.openDatabase().read { reader -> reader.imports.chapters(editionId).single() }
        assertFalse(claimed.hasActiveClaim)
        assertTrue(library.openDatabase().read { it.isBookmarked(chapter.id) })
    }

    @Test
    fun clearingImportedReadingOfALinkedChapterIsRefusedWithoutChangingIt() = fixture {
        val editionId = seed()
        link(archive("Linked.cbz", 1, 2))
        val chapter = idle().editions.single().chapters.single()
        // The chapter shows what the other app said, although it now has pages.
        assertNotNull(chapter.claim)

        library.clearImportedReading(chapter)
        val refused = library.state.first { it.notice != null }
        val progress = library.openDatabase().read { it.readingProgress(chapter.id) }
        val claimed = library.openDatabase().read { reader -> reader.imports.chapters(editionId).single() }

        assertTrue("changed" in refused.notice!!, refused.notice)
        assertEquals(0, progress.generation)
        assertTrue(claimed.hasActiveClaim)
    }
}
