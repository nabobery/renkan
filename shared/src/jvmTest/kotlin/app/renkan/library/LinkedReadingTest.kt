package app.renkan.library

import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestZip
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ChapterRestore
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedChapterFacts
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.rawExecute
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
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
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
                databasePath, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()),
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

        /**
         * One title from a backup, in the library, with one chapter the other app read and claimed.
         * The chapter's key names it, so a test can look for that name where it must not appear.
         */
        suspend fun seed(chapterKey: String = "/1"): EditionId {
            val title = ImportFixture.title(
                "/solo", added = true,
                chapters = listOf(ImportFixture.chapter(chapterKey, reading = ImportedReadingFacts(isRead = true, lastPage = 1))),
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
        suspend fun link(file: Path) = link(idle().editions.single().chapters.single(), file)

        /** Links [file] as the pages of [chapter], whichever window shows it. */
        suspend fun link(chapter: LibraryChapter, file: Path, hiddenCategory: CategoryId? = null) {
            picker.archives.addLast(file)
            // The listing the library published once it started, so the link agrees to the one shown.
            val before = library.state.first { it.loaded && it.categoriesCurrent && it.activity == null }.listingVersion
            library.linkFile(chapter, hiddenCategory, before, Agreement())
            // Another link left the same notice behind, so wait for this one's listing instead.
            library.state.first { it.listingVersion > before && it.notice == "Linked 1 chapter." }
        }

        /**
         * A title from a backup, outside the library, whose two chapters were stored in the order "/b"
         * then "/a", which is not the order of the files linked to them.
         */
        suspend fun seedOutside(): EditionId {
            val title = ImportFixture.title(
                "/outside", source = "0", added = false,
                chapters = listOf(ImportFixture.chapter("/b"), ImportFixture.chapter("/a")),
            ).copy(shownTitle = "Outside title")
            val counts = mapOf(
                ImportRecord.Nonmember to 1, ImportRecord.Chapter to 2,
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
                db.read { reader ->
                    reader.series().flatMap { series -> reader.editions(series.id) }
                        .single { reader.chapters(it.id).isNotEmpty() }.id
                }
            }
        }

        /**
         * A title from a backup, outside the library and visible, filed in a category the test can
         * hide. It has one chapter that has no pages. Returns its edition and that category.
         */
        suspend fun seedOutsideInACategory(): Pair<EditionId, CategoryId> {
            val title = ImportFixture.title(
                "/outside-filed", source = "0", added = false, categories = setOf(0),
                chapters = listOf(ImportFixture.chapter("/o1")),
            ).copy(shownTitle = "Filed outside title")
            val counts = mapOf(
                ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1,
                ImportRecord.Category to 1, ImportRecord.Assignment to 1,
            ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
            withLibrary(databasePath) { db ->
                db.write {
                    it.imports.restoreFresh(
                        ImportFixture.attempt(),
                        ImportFixture.restore(listOf(title), counts, categories = listOf(ImportFixture.open)),
                        ImportFixture.at,
                    )
                }
            }
            return withLibrary(databasePath) { db ->
                db.read { reader ->
                    val edition = reader.series().flatMap { series -> reader.editions(series.id) }
                        .single { reader.chapters(it.id).isNotEmpty() }
                    edition.id to reader.categories().single().id
                }
            }
        }

        /**
         * A title from a backup, outside the library, kept in a hidden category, with one chapter
         * that has no pages. Returns its edition and the hidden category that reveals it.
         */
        suspend fun seedHiddenOutside(): Pair<EditionId, CategoryId> {
            val title = ImportFixture.title(
                "/hidden-outside", added = false, mustStayHidden = true, categories = setOf(1),
                chapters = listOf(ImportFixture.chapter("/o1")),
            ).copy(shownTitle = "Hidden outside title")
            val counts = mapOf(
                ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1,
                ImportRecord.Category to 2, ImportRecord.Assignment to 1,
            ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
            withLibrary(databasePath) { db ->
                db.write {
                    it.imports.restoreFresh(
                        ImportFixture.attempt(),
                        ImportFixture.restore(
                            listOf(title), counts,
                            categories = listOf(ImportFixture.open, ImportFixture.hidden),
                        ),
                        ImportFixture.at,
                    )
                }
            }
            return withLibrary(databasePath) { db ->
                db.read { reader ->
                    val edition = reader.series().flatMap { series -> reader.editions(series.id) }
                        .single { reader.chapters(it.id).isNotEmpty() }
                    edition.id to reader.categories().single { it.hidden }.id
                }
            }
        }

        /**
         * A title from a backup linked to a source that lists its chapter and adds one the backup
         * never had, with pages recorded for the added chapter. Returns the edition and the id of the
         * chapter the backup listed.
         */
        suspend fun seedLinkedToASource(): Pair<EditionId, ChapterId> {
            val titles = listOf(
                SourceLinkFixture.title(
                    shown = "Imported title",
                    chapters = listOf(SourceLinkFixture.chapter("/secret", reading = ImportedReadingFacts(isRead = true, lastPage = 1))),
                ),
            )
            val edition = SourceLinkFixture.restore(databasePath, titles).getValue(SourceLinkFixture.series)
            val source = SourceLinkFixture.addSources(databasePath)[0]
            withLibrary(databasePath) { db ->
                val ticket = SourceLinkFixture.ticket(databasePath, source)
                db.write {
                    it.remote.linkImportedEdition(
                        with(SourceLinkFixture) {
                            it.linkWrite(ticket, edition, ImportFixture.collection, SourceLinkFixture.listing(listOf("/secret", "/added")))
                        },
                    )
                }
            }
            val (subject, added) = withLibrary(databasePath) { db ->
                db.read { reader ->
                    val chapters = reader.imports.chapters(edition)
                    val subject = chapters.single { it.facts.key == "/secret" }.chapterId
                    val added = reader.remote.remoteChapters(edition).single { it.key == "/added" }.chapterId
                    subject to added
                }
            }
            rawExecute(databasePath, "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('added', '${added.value}', 1)")
            return edition to subject
        }

        /**
         * A title from a backup linked to a source, with one chapter read at the same time under each
         * name of [imported]: the key is the chapter's, and the name is the one the backup gave it
         * (blank or not). The source lists the chapters of [listed] under names of its own, and numbers.
         * Returns the chapters by key.
         */
        suspend fun seedLinkedAndRead(imported: Map<String, String?>, listed: Set<String> = imported.keys): Map<String, ChapterId> {
            val chapters = imported.entries.mapIndexed { index, (key, name) ->
                ChapterRestore(ImportedChapterFacts(key, name = name), shownNumber = (index + 5).toString(), shownTranslation = null)
            }
            val edition = SourceLinkFixture.restore(databasePath, listOf(SourceLinkFixture.title(shown = "Imported title", chapters = chapters)))
                .getValue(SourceLinkFixture.series)
            val source = SourceLinkFixture.addSources(databasePath)[0]
            val listing = RemoteEditionListing(
                SourceLinkFixture.series, "Listed title",
                imported.keys.filter { it in listed }.mapIndexed { index, key -> RemoteChapterListing(key, "Source name ${index + 1}", (index + 1).toString()) },
            )
            withLibrary(databasePath) { db ->
                val ticket = SourceLinkFixture.ticket(databasePath, source)
                db.write { it.remote.linkImportedEdition(with(SourceLinkFixture) { it.linkWrite(ticket, edition, ImportFixture.collection, listing) }) }
            }
            val ids = withLibrary(databasePath) { db ->
                db.read { reader -> reader.imports.chapters(edition).associate { it.facts.key to it.chapterId } }
            }
            rawExecute(
                databasePath,
                *ids.values.mapIndexed { index, id ->
                    "INSERT INTO reading_history (chapter_id, read_at) VALUES ('${id.value}', ${1_700_000_000_000 + index})"
                }.toTypedArray(),
            )
            return ids
        }

        /**
         * Asks for [chapterId], which the library does not list, and returns once the library's own
         * lookup ended. The database is held while asking, so the lookup cannot run before it.
         */
        suspend fun lookupWithoutOpening(chapterId: ChapterId) {
            val jobs = scope.coroutineContext.job
            val lookup = library.openDatabase().read {
                val running = jobs.children.toSet()
                library.openChapter(chapterId)
                val started = jobs.children.toSet() - running
                assertTrue(started.isNotEmpty(), "The library did not look the chapter up.")
                started
            }
            withTimeout(10_000) { lookup.joinAll() }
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
    fun aLinkedChapterOfATitleOutsideTheLibraryOpensAsOutsideTheLibraryShowsIt() = fixture {
        val outsideId = seedOutside()
        val first = assertNotNull(library.outsideDetails(outsideId, hiddenCategory = null, page = 0)).chapters.rows
        // The files are named in the other order than the chapters were stored in.
        link(first[0], archive("Chapter 2.cbz", 1))
        link(first[1], archive("Chapter 1.cbz", 1))
        val shown = assertNotNull(library.outsideDetails(outsideId, null, 0)).chapters.rows

        library.openChapter(shown.first().id)
        // A chapter outside the library is looked up before it opens, so the reader arrives later.
        val reader = withTimeout(20_000) { library.reader.filterNotNull().first() }.also { it.setViewport(400, 600) }
        val listed = library.state.first { it.unlisted != null }

        assertEquals("Name of /b", reader.title)
        assertEquals(listOf("Name of /b", "Name of /a"), listed.unlisted!!.chapters.map { it.title })
        assertNotNull(listed.unlisted!!.importedFrom)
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
        // The link that just finished left its own notice, so wait for this refusal instead.
        val refused = library.state.first { it.notice == "The library changed while this was running. Try again." }
        val progress = library.openDatabase().read { it.readingProgress(chapter.id) }
        val claimed = library.openDatabase().read { reader -> reader.imports.chapters(editionId).single() }

        assertTrue("changed" in refused.notice!!, refused.notice)
        assertEquals(0, progress.generation)
        assertTrue(claimed.hasActiveClaim)
    }

    @Test
    fun markNoticesOfAnImportedChapterNameNeitherItNorItsTitle() = fixture {
        seed(chapterKey = "/secret")
        link(archive("Linked.cbz", 1, 2))
        val chapter = idle().editions.single().chapters.single()
        assertEquals("Name of /secret", chapter.title)

        library.markUnread(chapter)
        val unread = library.state.first { it.notice == "Marked the chapter unread." }
        // The chapter no longer stands as it was shown, so the same mark is refused.
        library.markUnread(chapter)
        val refused = library.state.first {
            it.notice == "The chapter changed since the library showed it, so it wasn't marked. Try again."
        }

        assertEquals("Marked the chapter unread.", unread.notice)
        assertEquals("The chapter changed since the library showed it, so it wasn't marked. Try again.", refused.notice)
        for (notice in listOfNotNull(unread.notice, refused.notice)) {
            for (secret in listOf("Name of /secret", "/secret", "/solo", "Imported title")) {
                assertFalse(secret in notice, "$notice names $secret")
            }
        }
    }

    @Test
    fun aHiddenTitleOutsideTheLibraryTakesMarksOnceThePersonShowsIt() = fixture {
        val (outsideId, hiddenCategory) = seedHiddenOutside()
        val chapter = assertNotNull(library.outsideDetails(outsideId, hiddenCategory, 0)).chapters.rows.single()
        link(chapter, archive("Outside.cbz", 1, 2), hiddenCategory = hiddenCategory)

        val linked = assertNotNull(library.outsideDetails(outsideId, hiddenCategory, 0)).chapters.rows.single()
        val before = idle().listingVersion
        library.markRead(linked, hiddenCategory, Agreement())
        library.state.first { it.listingVersion > before }
        assertTrue(assertNotNull(library.outsideDetails(outsideId, hiddenCategory, 0)).chapters.rows.single().read)
        assertTrue(library.openDatabase().read { it.readingProgress(chapter.id).completed })
        val marked = assertNotNull(library.outsideDetails(outsideId, hiddenCategory, 0)).chapters.rows.single()
        val readVersion = idle().listingVersion
        library.markUnread(marked, hiddenCategory, Agreement())
        library.state.first { it.listingVersion > readVersion }
        assertEquals(1, library.openDatabase().read { it.readingProgress(chapter.id).generation })
    }

    @Test
    fun aLinkedChapterOutsideTheLibraryTakesNoMarkOnceItsTitleIsHidden() = fixture {
        val (outsideId, categoryId) = seedOutsideInACategory()
        val chapter = assertNotNull(library.outsideDetails(outsideId, null, 0)).chapters.rows.single()
        // The title shows outside the library and its chapter has a file, but nothing opened it.
        link(chapter, archive("Outside.cbz", 1, 2))
        val linked = assertNotNull(library.outsideDetails(outsideId, null, 0)).chapters.rows.single()
        assertNotNull(linked.revision)
        assertNull(idle().unlisted)

        // The category its title is in is hidden, and the library reads that back before the mark.
        val before = idle().listingVersion
        library.hideCategory(categoryId)
        val hidden = library.state.first {
            it.categoriesCurrent && it.listingVersion > before && it.categories.single().hidden
        }
        library.markRead(linked)
        val after = library.state.first { it.listingVersion > hidden.listingVersion }

        assertEquals("The chapter changed since the library showed it, so it wasn't marked. Try again.", after.notice)
        assertTrue(!library.openDatabase().read { it.readingProgress(linked.id).completed })
    }

    @Test
    fun closingAHiddenOutsideChapterGivesNoPermissionToMarkIt() = fixture {
        val (id, category) = seedHiddenOutside()
        val chapter = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        link(chapter, archive("Outside.cbz", 1, 2), category)
        library.openChapter(chapter.id)
        withTimeout(20_000) { library.reader.filterNotNull().first() }
        val shown = library.state.first { it.unlisted != null }.unlisted!!.chapters.single()
        close()
        val before = idle().listingVersion
        library.markRead(shown)
        val after = library.state.first { it.listingVersion > before && it.notice?.contains("wasn't marked") == true }
        assertFalse(library.openDatabase().read { it.readingProgress(chapter.id).completed })
        assertTrue(after.notice!!.contains("wasn't marked"))
    }

    @Test
    fun endingTheOutsideAgreementRefusesMarks() = fixture {
        val (id, category) = seedHiddenOutside()
        val chapter = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        link(chapter, archive("Outside.cbz", 1, 2), category)
        val linked = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        val agreement = Agreement().also { it.end() }
        val before = idle().listingVersion
        library.markRead(linked, category, agreement)
        val after = library.state.first { it.listingVersion > before && it.notice?.contains("wasn't marked") == true }
        assertFalse(library.openDatabase().read { it.readingProgress(chapter.id).completed })
        assertTrue(after.notice!!.contains("wasn't marked"))
    }

    @Test
    fun aDifferentRevealedCategoryRefusesAnOutsideMark() = fixture {
        val (id, category) = seedHiddenOutside()
        val chapter = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        link(chapter, archive("Outside.cbz", 1, 2), category)
        val linked = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        val before = idle().listingVersion
        library.markRead(linked, CategoryId("other"), Agreement())
        val after = library.state.first { it.listingVersion > before && it.notice?.contains("wasn't marked") == true }
        assertFalse(library.openDatabase().read { it.readingProgress(chapter.id).completed })
        assertTrue(after.notice!!.contains("wasn't marked"))
    }

    @Test
    fun changingTheRevealedCategoryWhileAMarkWaitsRefusesIt() = fixture {
        val (id, category) = seedHiddenOutside()
        val chapter = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        link(chapter, archive("Outside.cbz", 1, 2), category)
        val linked = assertNotNull(library.outsideDetails(id, category, 0)).chapters.rows.single()
        val agreement = Agreement()
        val before = idle().listingVersion
        library.openDatabase().read {
            library.markUnread(linked, category, agreement)
            agreement.end()
        }
        val after = library.state.first { it.listingVersion > before && it.notice?.contains("wasn't marked") == true }
        assertEquals(0, library.openDatabase().read { it.readingProgress(chapter.id).generation })
        assertTrue(after.notice!!.contains("wasn't marked"))
    }

    @Test
    fun aStaleListingHidesTheOutsideTitleUntilRetryRestoresItsChapters() = fixture {
        val id = seedOutside()
        val chapter = assertNotNull(library.outsideDetails(id, null, 0)).chapters.rows.first()
        link(chapter, archive("Outside.cbz", 1))
        val handle = assertNotNull(library.openImportedReader(id, "/b"))
        val reader = assertNotNull(handle.reader.value)
        assertEquals(chapter.id, reader.chapterId)
        reader.setViewport(400, 600)
        reader.firstShown()
        assertEquals(assertNotNull(library.state.value.unlisted), handle.unlisted.value)
        app.renkan.library.storage.rawExecute(databasePath, "ALTER TABLE series RENAME TO series_away")
        try {
            library.retryListing()
            val stale = library.state.first { !it.categoriesCurrent }
            assertNull(stale.unlisted)
            assertNull(handle.unlisted.value)
        } finally {
            app.renkan.library.storage.rawExecute(databasePath, "ALTER TABLE series_away RENAME TO series")
        }
        library.retryListing()
        val retried = library.state.first { it.categoriesCurrent }
        assertEquals(id, retried.unlisted?.id)
        assertEquals(retried.unlisted, handle.unlisted.value)
        assertEquals(2, retried.editionOf(chapter.id)?.chapters?.size)
    }

    @Test
    fun aLinkedChapterOfARemovedImportedTitleDoesNotOpen() = fixture {
        val editionId = seed()
        link(archive("Linked.cbz", 1, 2))
        val chapter = idle().editions.single().chapters.single()
        assertNotNull(chapter.revision)

        library.removeEdition(editionId)
        val removed = library.state.first { it.removed.isNotEmpty() && !it.savingEditionChange }
        assertTrue(removed.editions.isEmpty())

        // Its pages stay on this device, but a title taken out of the library opens nowhere.
        lookupWithoutOpening(chapter.id)
        assertNull(library.reader.value)
    }

    @Test
    fun markNoticesOfAChapterTheSourceAddedNameNeitherItNorItsTitle() = fixture {
        val (edition, subject) = seedLinkedToASource()
        val added = assertNotNull(idle().editions.single { it.id == edition }.chapters.singleOrNull { it.id != subject })
        assertEquals(ChapterGroup.Listed, added.group)

        library.markUnread(added)

        val marked = library.state.first { it.notice?.endsWith(" unread.") == true }

        // The title is removed while a mark waits, so the mark is refused in the same fixed words.
        rawExecute(databasePath, "UPDATE edition SET removed_at = 1750000000000 WHERE id = '${edition.value}'")
        library.markUnread(added)
        val refused = library.state.first { it.notice?.endsWith("Try again.") == true }

        assertEquals("Marked the chapter unread.", marked.notice)
        assertEquals("The chapter changed since the library showed it, so it wasn't marked. Try again.", refused.notice)
    }

    @Test
    fun aLinkedChapterWithoutANameInTheBackupIsNamedByItsNumberInTheHistory() = fixture {
        val ids = seedLinkedAndRead(mapOf("/blank" to " ", "/named" to "Imported name"))

        val titles = idle().history.associate { it.chapterId to it.chapterTitle }

        // The backup's blank name is not replaced by the source's, and is not shown as nothing.
        assertEquals("Chapter 5", titles.getValue(ids.getValue("/blank")))
    }

    @Test
    fun aLinkedChapterTheBackupGaveNoNameIsNamedByItsNumberInTheHistoryAndTheList() = fixture {
        val ids = seedLinkedAndRead(mapOf("/unnamed" to null, "/named" to "Imported name"))

        val state = idle()
        val titles = state.history.associate { it.chapterId to it.chapterTitle }

        // A backup that names no chapter is not named by the source in its place.
        assertEquals("Chapter 5", titles.getValue(ids.getValue("/unnamed")))
        assertEquals("Chapter 5", state.editions.single().chapters.single { it.id == ids.getValue("/unnamed") }.title)
    }

    @Test
    fun aLinkedChapterNamedInTheBackupKeepsThatNameInTheHistory() = fixture {
        val ids = seedLinkedAndRead(mapOf("/blank" to " ", "/named" to "Imported name"))

        val state = idle()
        val titles = state.history.associate { it.chapterId to it.chapterTitle }

        assertEquals("Imported name", titles.getValue(ids.getValue("/named")))
        // The list names the chapter the same way.
        assertEquals("Imported name", state.editions.single().chapters.single { it.id == ids.getValue("/named") }.title)
    }

    @Test
    fun aListedChapterWithoutPagesIsUnresolvedAndTheOthersWithoutPagesStayDisconnected() = fixture {
        val ids = seedLinkedAndRead(
            mapOf("/listed" to "Listed", "/dropped" to "Dropped", "/backup" to "Backup"),
            listed = setOf("/listed", "/dropped"),
        )
        // The source listed this one before and no longer does.
        rawExecute(databasePath, "UPDATE remote_chapter SET listed = 0 WHERE chapter_id = '${ids.getValue("/dropped").value}'")

        val chapters = idle().editions.single().chapters.associateBy { it.id }

        assertEquals(ChapterAvailability.Unresolved, chapters.getValue(ids.getValue("/listed")).availability)
        assertEquals(ChapterGroup.NoLongerListed, chapters.getValue(ids.getValue("/dropped")).group)
        assertEquals(ChapterAvailability.Disconnected, chapters.getValue(ids.getValue("/dropped")).availability)
        assertEquals(ChapterGroup.FromImportOnly, chapters.getValue(ids.getValue("/backup")).group)
        assertEquals(ChapterAvailability.Disconnected, chapters.getValue(ids.getValue("/backup")).availability)
    }
}
