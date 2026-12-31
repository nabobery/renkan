package app.renkan.library

import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.PageSink
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ChapterRestore
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.ReadingProgress
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.rawExecuteBetweenTransactions
import app.renkan.library.storage.rows
import app.renkan.library.storage.withLibrary
import app.renkan.library.storage.withRawConnection
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import app.renkan.reader.showingUnlessFailed
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The pages a chapter from a source has here, which leaves the claimed page clear of both ends. */
private const val SOURCE_PAGES = 20

/**
 * The library hands the reader the page the other app stopped on: for a chapter with a chosen file,
 * and for one whose pages the source stores as it opens, when the translation the source names
 * agrees with the backup's. Opening writes nothing, accepting only moves the view, and a change made
 * in between refuses the jump.
 */
class ClaimedPlaceReadingTest {

    /** What the backup said about every chapter here: the other app stopped on page index 5 of 20. */
    private val stoppedAt = ImportedReadingFacts(isRead = false, lastPage = 5)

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

        /** The source whose pages a chapter opens, which a test sets before it opens one. */
        var sourceInstance: SourceInstanceId? = null

        /**
         * The pages of a chapter from a source. As the library's own opening does, it stores them as
         * it opens the chapter, and sends one image per page as it is read.
         */
        private val source = object : RemoteChapters {
            override suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId?, requires: Set<ChapterRequirement>): ChapterPages {
                val database = library.openDatabase()
                val ticket = database.read { it.remote.sourceTicket(requireNotNull(sourceInstance)) }
                database.write { it.remote.storePages(ticket, chapterId, replacing, SOURCE_PAGES) }
                return object : ChapterPages {
                    override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
                        val bytes = RealImages.stripedPng(800, 1200, band = 1200, first = page.ordinal + 1)
                        sink.begin(bytes.size.toLong())
                        sink.write(bytes, 0, bytes.size)
                        return CheckedImage(ImageFormat.Png, 800, 1200, bytes.size.toLong(), bytes.size.toLong())
                    }

                    override fun close() {}
                }
            }
        }

        // Built on first use, so a title can be imported before the library opens its file.
        val library: LibraryController by lazy {
            LibraryController(
                databasePath, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {},
                reading = PageReading(resources, DesktopPageImaging()),
                remoteChapters = source,
            )
        }

        /** A CBZ of 800 × 1200 pages, each one coloured by its label. */
        fun archive(name: String, pages: Int = 20): Path {
            val file = files.resolve(name)
            val entries = (1..pages).map { label ->
                TestZip.Entry("$label.png", RealImages.stripedPng(800, 1200, band = 1200, first = label), TestZip.DEFLATED)
            }
            Files.write(file, TestZip.archive(entries))
            return file
        }

        suspend fun idle(): LibraryState = library.state.first { it.loaded && it.activity == null }

        /** A title from a backup, in the library, with the chapters a test gives it. */
        suspend fun seed(chapters: List<ChapterRestore>): EditionId =
            SourceLinkFixture.restore(databasePath, listOf(SourceLinkFixture.title(chapters = chapters)))
                .getValue(SourceLinkFixture.series)

        suspend fun chapterOf(edition: EditionId, key: String): ChapterId = withLibrary(databasePath) { db ->
            db.read { reader -> reader.imports.chapters(edition).single { it.facts.key == key }.chapterId }
        }

        /** Links [file] to [chapter] through the library's own action. */
        suspend fun link(chapter: ChapterId, file: Path) {
            val shown = idle().editions.flatMap { it.chapters }.single { it.id == chapter }
            picker.archives.addLast(file)
            val before = library.state.first { it.loaded && it.categoriesCurrent && it.activity == null }.listingVersion
            library.linkFile(shown, null, before, Agreement())
            library.state.first { it.listingVersion > before && it.notice == "Linked 1 chapter." }
        }

        /** Links the title of [edition] to a source that lists [listing]. */
        suspend fun linkSource(edition: EditionId, listing: RemoteEditionListing) {
            withLibrary(databasePath) { db ->
                val ticket = db.read { it.remote.sourceTicket(requireNotNull(sourceInstance)) }
                db.write {
                    it.remote.linkImportedEdition(with(SourceLinkFixture) { it.linkWrite(ticket, edition, ImportFixture.collection, listing) })
                }
            }
        }

        suspend fun open(chapter: ChapterId): ChapterReader {
            library.openChapter(chapter)
            return withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == chapter } }.also { it.setViewport(400, 600) }
        }

        /** Closes the open chapter, once the library published what the closing left. */
        suspend fun close() {
            val before = idle().listingVersion
            library.closeChapter()
            assertNull(library.reader.value)
            library.state.first { it.listingVersion > before }
        }

        suspend fun revision(chapter: ChapterId): ManifestRevision = library.openDatabase().read { it.manifestRevisions(chapter).single() }

        /** Saves a place midway through the second page of [chapter], as reading there would. */
        suspend fun savePlace(chapter: ChapterId) {
            val revision = revision(chapter)
            val position = ReadingPosition(
                PageAnchor(revision.pages[1].id, 0.5), ReadingMode.Continuous, ReadingDirection.TopToBottom,
            )
            library.openDatabase().write { it.saveReadingPosition(ReadingPositionUpdate(chapter, 0, revision.id, position)) }
        }

        /** Every row of [table], read without the library. */
        fun rows(table: String): List<String> = withRawConnection(databasePath) { it.rows("SELECT * FROM $table") }
    }

    private fun fixture(test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-claimed-reading").toRealPath()
        val fixture = Fixture(root)
        try {
            runBlocking {
                withTimeout(120_000) {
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

    /** The view once it offers the page the other app stopped on. */
    private suspend fun ChapterReader.offered(): ReaderView.Showing = withTimeout(30_000) {
        view.first { (it as? ReaderView.Showing)?.claimedPage != null } as ReaderView.Showing
    }

    /** The view once its first page is [number]. */
    private suspend fun ChapterReader.at(number: Int): ReaderView.Showing = withTimeout(30_000) {
        view.first { (it as? ReaderView.Showing)?.pages?.firstOrNull()?.number == number } as ReaderView.Showing
    }

    /** The view once every page on it was drawn, or failed. */
    private suspend fun ChapterReader.drawn(): ReaderView.Showing =
        showingUnlessFailed(30.seconds) { it.pages.all { page -> page.tiles.isNotEmpty() || page.failure != null } }

    @Test
    fun aChapterWithAChosenFileOffersThePageTheOtherAppStoppedOnAndOpeningWritesNothing() = fixture {
        val chapter = chapterWithAFile()

        val reader = open(chapter)
        val offered = reader.offered()

        // Page index 5 of 20 is page 6 counted from 1, and the view does not move by itself.
        assertEquals(6, offered.claimedPage)
        assertEquals(1, offered.pages.first().number)
        close()
        assertEquals(emptyList(), rows("reading_progress"))
        assertEquals(emptyList(), rows("reading_history"))
    }

    @Test
    fun acceptingTheOfferMovesTheViewToTheOfferedPageAndClosingThereWritesNothing() = fixture {
        val chapter = chapterWithAFile()
        val reader = open(chapter)
        assertEquals(6, reader.offered().claimedPage)

        reader.goToClaimedPlace()
        val moved = reader.at(6)

        assertNull(moved.claimedPage)
        assertEquals(6, moved.pages.first().number)
        close()
        assertEquals(emptyList(), rows("reading_progress"))
        assertEquals(emptyList(), rows("reading_history"))
    }

    @Test
    fun acceptingThenReadingOnSavesAPlaceFromTheOfferedPageOnwards() = fixture {
        val chapter = chapterWithAFile()
        val reader = open(chapter)
        assertEquals(6, reader.offered().claimedPage)

        reader.goToClaimedPlace()
        reader.at(6)
        reader.scrollBy(300f)
        reader.settle()
        val revision = revision(chapter)
        val saved = withTimeout(20_000) {
            var progress: ReadingProgress? = null
            while (progress?.position == null) {
                delay(20)
                progress = library.openDatabase().read { it.readingProgress(chapter) }
            }
            progress!!
        }

        assertEquals(0, saved.generation)
        assertEquals(revision.id, saved.revisionId)
        val index = revision.pages.indexOfFirst { it.id == assertNotNull(saved.position).anchor.pageId }
        assertTrue(index >= 5, "The place was saved on page index $index.")
    }

    @Test
    fun aChapterWithASavedPlaceResumesThereAndOffersNothing() = fixture {
        val chapter = chapterWithAFile()
        savePlace(chapter)

        val reader = open(chapter)
        val shown = reader.drawn()

        assertNull(shown.claimedPage)
        assertEquals(2, shown.pages.first().number)
        // Nothing offers the other app's page later either.
        delay(200)
        assertNull((reader.view.value as ReaderView.Showing).claimedPage)
    }

    @Test
    fun aChapterThatChangedWhileTheOfferStoodRefusesTheJump() = fixture {
        val chapter = chapterWithAFile()
        val reader = open(chapter)
        assertEquals(6, reader.offered().claimedPage)

        // The other app now says another page, written where the reader cannot see it happen.
        library.rawExecuteBetweenTransactions(databasePath, "UPDATE imported_chapter SET last_page = 12 WHERE chapter_id = '${chapter.value}'")
        reader.goToClaimedPlace()
        val refused = withTimeout(20_000) {
            reader.view.first { (it as? ReaderView.Showing)?.notice == "This chapter changed, so Renkan can't go to that page." }
        } as ReaderView.Showing

        assertEquals(1, refused.pages.first().number)
        assertNull(refused.claimedPage)
    }

    @Test
    fun aChapterWhoseSourceStoresItsPagesAsItOpensOffersThePageWhenTheTranslationAgrees() = fixture {
        val edition = seed(
            listOf(SourceLinkFixture.chapter(SourceLinkFixture.book("B1"), translation = "A, B", reading = stoppedAt)),
        )
        sourceInstance = SourceLinkFixture.addSources(databasePath)[0]
        val key = SourceLinkFixture.book("B1")
        linkSource(
            edition,
            RemoteEditionListing(
                SourceLinkFixture.series, "Listed title",
                listOf(RemoteChapterListing(key, "Chapter 1", "1", "A, B", listOf("A", "B"))),
            ),
        )
        val chapter = chapterOf(edition, key)
        // Only opening the chapter gives it pages, in the same read that reads the offer.
        assertTrue(withLibrary(databasePath) { db -> db.read { it.manifestRevisions(chapter) } }.isEmpty(), "The chapter had pages before it opened.")

        val reader = open(chapter)

        assertEquals(6, reader.offered().claimedPage)
        assertEquals(SOURCE_PAGES, revision(chapter).pages.size)
    }

    @Test
    fun theChapterOpenedAfterAnotherStillOffersAndTheOneBeforeItAtItsEndDoesNot() = fixture {
        val edition = seed(listOf(SourceLinkFixture.chapter("/1", reading = stoppedAt), SourceLinkFixture.chapter("/2", reading = stoppedAt)))
        val first = chapterOf(edition, "/1")
        val second = chapterOf(edition, "/2")
        link(first, archive("First.cbz"))
        link(second, archive("Second.cbz"))

        val reader = open(first)
        assertEquals(6, reader.offered().claimedPage)
        library.openAdjacentChapter(first, forward = true)
        val next = withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == second } }.also { it.setViewport(400, 600) }

        // The carried layout starts at the chapter's start, so the offer stands.
        assertEquals(6, next.offered().claimedPage)

        library.openAdjacentChapter(second, forward = false)
        val before = withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == first } }.also { it.setViewport(400, 600) }
        val end = before.drawn()

        // Opened at its end, the chapter never offers the other app's page.
        assertNull(end.claimedPage)
        assertEquals(20, end.pages.last().number)
        delay(200)
        assertNull((before.view.value as ReaderView.Showing).claimedPage)
    }

    /** A chapter of a title from a backup, at page index 5, with a file of 20 pages linked to it. */
    private suspend fun Fixture.chapterWithAFile(): ChapterId {
        val edition = seed(listOf(SourceLinkFixture.chapter("/1", reading = stoppedAt)))
        val chapter = chapterOf(edition, "/1")
        link(chapter, archive("Claimed.cbz"))
        return chapter
    }

}
