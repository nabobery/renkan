package app.renkan.library.storage

import app.renkan.backup.AidokuExportPlan
import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.AidokuExportTooLargeException
import app.renkan.backup.BackupLimits
import app.renkan.backup.ExportCategory
import app.renkan.backup.ExportChoices
import app.renkan.backup.ExportProjection
import app.renkan.backup.ExportTitle
import app.renkan.backup.hasEndlessMarks
import app.renkan.backup.isAidokuBackupName
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.float
import app.renkan.backup.generatedSearch
import app.renkan.backup.platformCanonicalText
import app.renkan.backup.prepareAidoku
import app.renkan.backup.series
import app.renkan.backup.someCollection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.renkan.backup.decoding

class AidokuExportTest {
    private val scope = ExportScope.Collection(someCollection)
    private val choices = ExportChoices(privatePaths = true, notes = true, searches = true)
    private val date = 1_700_000_000_123L

    private suspend fun ExportProjection.aidoku(choices: ExportChoices = this@AidokuExportTest.choices, limits: BackupLimits = BackupLimits()): AidokuExportPlan? =
        prepareAidoku(choices, platformCanonicalText(), limits, "Renkan", date)

    @Test
    fun collectionBecomesAidokuRecordsWithPagesCountedFromOne() = libraryTest { path ->
        seed(path) {
            category("Reading", 12)
            series(7, "/books/1") {
                text(3, "漫画"); varint(13, date); varint(17, 12); varint(8, 2); text(110, "Private note")
                chapter("/read/one", "Chapter 1") { varint(4, 1); varint(5, 1); varint(6, 34); float(9, 1.25f); varint(10, 1) }
                chapter("/read/two", "Chapter 2") { varint(10, 0) }
                message(104) { text(1, "/read/one"); varint(2, date + 1000); varint(3, 56) }
            }
            series(8, "/outside") { varint(100, 0); chapter("/c", "Seen") { varint(6, 4) } }
            series(9, "/never") { varint(100, 0); chapter("/marked", "Marked") { varint(5, 1) } }
            generatedSearch(7)
        }
        val before = libraryRows(path)
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        assertNull(projection.aidoku(ExportChoices()))
        val plan = requireNotNull(projection.aidoku())
        val export = plan.export
        assertEquals("Renkan", export.name)
        assertEquals(date, export.createdAtMillis)
        assertEquals(listOf("Reading"), export.categories)
        assertEquals(listOf("/books/1", "/outside"), export.books.map { it.id })
        assertEquals(1, plan.titlesLeftOut)
        val book = export.books.first()
        assertEquals("7", book.source.text)
        assertEquals("漫画", book.title)
        assertEquals(2.toShort(), book.status)
        assertTrue(book.inLibrary)
        assertEquals(date, book.addedAtMillis)
        assertNull(book.openedAtMillis)
        assertEquals(setOf("Reading"), book.categories)
        val mihon = requireNotNull(projection.prepare(AndroidBackupApp.Mihon, choices)).snapshot.series.first().chapters
        assertEquals(mihon.sortedBy { it.order.value }.map { it.key }, book.chapters.map { it.id })
        assertEquals(listOf<Short>(0, 1), book.chapters.map { it.order })
        val read = book.chapters.single { it.id == "/read/one" }
        assertEquals("Chapter 1", read.title)
        assertEquals(1.25f, read.number)
        val history = requireNotNull(read.history)
        assertTrue(history.completed)
        assertEquals(35.toShort(), history.progress)
        assertEquals(date + 1000, history.readAtMillis)
        assertNull(book.chapters.single { it.id == "/read/two" }.history)
        val outside = export.books.last()
        assertFalse(outside.inLibrary)
        assertTrue(outside.categories.isEmpty())
        val seen = requireNotNull(outside.chapters.single().history)
        assertFalse(seen.completed)
        assertEquals(5.toShort(), seen.progress)
        assertNull(seen.readAtMillis)
        val without = requireNotNull(projection.aidoku(choices.copy(categories = false))).export
        assertTrue(without.categories.isEmpty() && without.books.all { it.categories.isEmpty() })
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun leavesOutWhatAnAndroidExportLeavesOut() = libraryTest { path ->
        seed(path) {
            category("Hidden", 3) { varint(900, 1) }
            series(7, "/keep") { chapter("/kept", "Kept"); chapter("/unsafe?token=x", "Unsafe") }
            series(7, "/removed")
            series(7, "/linked") { chapter("/link", "Linked") }
            series(7, "/bad?secret")
            series(7, "/leak") { text(3, "contains /bad?secret") }
            series(7, "/hidden") { varint(17, 3) }
            series(0, "/local")
        }
        rawExecute(path,
            "UPDATE edition SET removed_at = 1 WHERE id IN (SELECT edition_id FROM imported_edition WHERE series_key = '/removed')",
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) SELECT 'binding', 'private', chapter_id FROM imported_chapter WHERE chapter_key = '/link'",
        )
        val plan = requireNotNull(withLibrary(path) { it.readExport(scope, exportLimits()) }.aidoku())
        val book = plan.export.books.single()
        assertEquals("/keep", book.id)
        assertEquals(listOf("/kept"), book.chapters.map { it.id })
        assertTrue(plan.export.categories.isEmpty())
        assertEquals(6, plan.titlesLeftOut)
    }

    @Test
    fun categoriesAidokuWouldJoinStayOutTogether() = libraryTest { path ->
        val marks = "a" + "\u0301".repeat(101)
        seed(path) {
            category("Caf\u00e9", 1); category("Cafe\u0301", 2); category("Plain", 3); category(marks, 4); category("\uD800\uDC00", 5)
            series(7, "/s") { varint(17, 1); varint(17, 2); varint(17, 3); varint(17, 4); varint(17, 5) }
        }
        val export = requireNotNull(withLibrary(path) { it.readExport(scope, exportLimits()) }.aidoku()).export
        assertEquals(listOf("Plain"), export.categories)
        assertEquals(setOf("Plain"), export.books.single().categories)
    }

    @Test
    fun aNameLeftOutForItsMarksStillKeepsAnEqualNameOut() = libraryTest { path ->
        val rejected = "a" + "\u0301".repeat(101)
        val equal = "\u00e1" + "\u0301".repeat(100)
        assertTrue(hasEndlessMarks(rejected))
        assertFalse(hasEndlessMarks(equal))
        assertEquals(platformCanonicalText().nfc(rejected), platformCanonicalText().nfc(equal))
        seed(path) {
            category(rejected, 1); category(equal, 2); category("Plain", 3)
            series(7, "/s") { varint(17, 1); varint(17, 2); varint(17, 3) }
        }
        val export = requireNotNull(withLibrary(path) { it.readExport(scope, exportLimits()) }.aidoku()).export
        assertEquals(listOf("Plain"), export.categories)
        assertEquals(setOf("Plain"), export.books.single().categories)
    }

    @Test
    fun textTheEncoderCannotWriteStaysOut() = decoding {
        val shelf = CategoryId("shelf")
        fun title(key: String, name: String) =
            ExportTitle(ImportedTitleFacts("7", key, title = name), name, true, setOf(shelf), listOf(ImportedChapterFacts("/one", "One")))
        val projection = ExportProjection(
            listOf(
                title("/fine", "Fine"),
                ExportTitle(
                    ImportedTitleFacts("7", "/late", isInLibrary = false, title = "Late"), "Late", false, emptySet(),
                    listOf(ImportedChapterFacts("/late/1", "One", history = ImportedHistoryFacts(Long.MAX_VALUE, null))),
                ),
            ),
            mapOf(shelf to ExportCategory("Shelf \uDB40", 1)), emptyMap(), emptyList(), emptyList(), 0, exportLimits(),
        )
        val export = requireNotNull(projection.aidoku()).export
        assertEquals(listOf("/fine"), export.books.map { it.id })
        assertTrue(export.categories.isEmpty() && export.books.single().categories.isEmpty())
        assertFalse(hasEndlessMarks("Shelf \uDB40"))
        assertFalse(isAidokuBackupName("Name \uD800", BackupLimits()))
    }

    @Test
    fun nativeResumePageCountsFromOne() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val listing = SourceLinkFixture.listing(listOf("/resume", "/read"), seriesKey = "/series")
        withLibrary(path) { db -> db.write { it.remote.addEdition(ticket, listing, ImportFixture.at) } }
        rawExecute(path,
            "INSERT INTO manifest_revision (id, chapter_id, revision) SELECT chapter_key, chapter_id, 1 FROM remote_chapter",
            "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name) VALUES ('a', '/resume', 0, 'a'), ('b', '/resume', 1, 'b'), ('c', '/resume', 2, 'c')",
            "INSERT INTO reading_progress (chapter_id, generation, manifest_revision_id, page_id, page_offset, mode, direction, furthest_page_id, furthest_offset) " +
                "SELECT chapter_id, 0, id, 'b', 0, 'single_page', 'left_to_right', 'c', 0 FROM manifest_revision WHERE id = '/resume'",
            "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) SELECT chapter_id, 0, id FROM manifest_revision WHERE id = '/read'",
        )
        val book = withLibrary(path) { db -> requireNotNull(db.readExport(ExportScope.Library(), exportLimits()).aidoku()).export.books.single() }
        assertEquals("/series", book.id)
        assertTrue(book.inLibrary)
        val chapters = book.chapters.associateBy { it.id }
        val resume = requireNotNull(chapters.getValue("/resume").history)
        assertEquals(2.toShort(), resume.progress)
        assertFalse(resume.completed)
        val read = requireNotNull(chapters.getValue("/read").history)
        assertTrue(read.completed)
        assertNull(read.progress)
    }

    @Test
    fun aPageAidokuCannotHoldLeavesTheRestOfTheHistory() = libraryTest { path ->
        seed(path) { series(7, "/s") { chapter("/long", "Long") { varint(4, 1); varint(6, 40_000) } } }
        val chapter = requireNotNull(withLibrary(path) { it.readExport(scope, exportLimits()) }.aidoku()).export.books.single().chapters.single()
        val history = requireNotNull(chapter.history)
        assertNull(history.progress)
        assertTrue(history.completed)
    }

    @Test
    fun anUnreadPageAidokuCannotHoldKeepsItsHistoryRow() = libraryTest { path ->
        seed(path) {
            series(7, "/in") { chapter("/in/1", "Long") { varint(6, 40_000) } }
            series(8, "/outside") { varint(100, 0); chapter("/outside/1", "Long") { varint(6, 40_000) } }
        }
        val plan = requireNotNull(withLibrary(path) { it.readExport(scope, exportLimits()) }.aidoku())
        assertEquals(0, plan.titlesLeftOut)
        assertEquals(setOf("/in", "/outside"), plan.export.books.map { it.id }.toSet())
        for (book in plan.export.books) {
            val history = requireNotNull(book.chapters.single().history) { book.id }
            assertNull(history.progress)
            assertNull(history.readAtMillis)
            assertFalse(history.completed)
        }
    }

    @Test
    fun refusesBeyondTheLimitsBeforeWriting() = libraryTest { path ->
        seed(path) {
            series(7, "/a") { chapter("/1", "One") }
            series(7, "/b") { chapter("/2", "Two") }
        }
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        assertEquals(2, requireNotNull(projection.aidoku(limits = BackupLimits(maxSeries = 2))).export.books.size)
        assertFailsWith<AidokuExportTooLargeException> { projection.aidoku(limits = BackupLimits(maxSeries = 1)) }
    }
}
