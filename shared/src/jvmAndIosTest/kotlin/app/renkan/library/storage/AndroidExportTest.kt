package app.renkan.library.storage

import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.AndroidBackupEncoder
import app.renkan.backup.BackupDecoding
import app.renkan.backup.BackupLimits
import app.renkan.backup.ExportChoices
import app.renkan.backup.FakeLibrary
import app.renkan.backup.Q
import app.renkan.backup.Stated
import app.renkan.backup.amplyLimited
import app.renkan.backup.androidContents
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.consenting
import app.renkan.backup.decode
import app.renkan.backup.float
import app.renkan.backup.generatedSearch
import app.renkan.backup.series
import app.renkan.backup.seriesKey
import app.renkan.backup.someCollection
import app.renkan.backup.source
import app.renkan.backup.storedChapter
import app.renkan.backup.storedTitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun exportLimits(read: MergeLimits = amplyLimited) = ExportLimits(read, maxPatternNodes = 500_000, maxScanSteps = 50_000_000)

class AndroidExportTest {
    private val scope = ExportScope.Collection(someCollection)
    private val choices = ExportChoices(privatePaths = true, searches = true)

    @Test
    fun storedLibraryRoundTripsThroughBothLayouts() = libraryTest { path ->
        seed(path) {
            category("Reading", 12) { varint(100, 64) }
            category("Secret", 13) { varint(900, 1) }
            source(Long.MIN_VALUE, "Books")
            series(Long.MIN_VALUE, "/books/1") {
                text(3, "漫画"); varint(13, 1234567890123); varint(107, 1234567890)
                varint(17, 12); varint(101, -3); varint(103, Int.MIN_VALUE.toLong()); text(110, "Private note")
                chapter("/read/one", "Chapter 1") { varint(4, 1); varint(5, 1); varint(6, 34); float(9, 1.25f); varint(10, 7) }
                chapter("/unsafe?token=x") { varint(10, 5) }
                chapter("/read/two") { varint(10, 2) }
                message(104) { text(1, "/read/one"); varint(2, 1234); varint(3, 56) }
            }
            series(7, "/private") { varint(17, 13) }
            series(8, "/public") { varint(100, 0); chapter("/c") { varint(5, 1) } }
            generatedSearch(7)
            generatedSearch(Long.MIN_VALUE)
            generatedSearch(Long.MIN_VALUE, "", "[]")
            generatedSearch(Long.MIN_VALUE, "  ", "[]")
        }
        val before = libraryRows(path)
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        for (target in AndroidBackupApp.entries) {
            assertNull(projection.prepare(target, ExportChoices()))
            val export = requireNotNull(projection.prepare(target, choices))
            val bytes = ArrayList<Byte>()
            AndroidBackupEncoder(BackupLimits()).encode(export) { chunk, size ->
                repeat(size) { bytes.add(chunk[it]) }
            }
            val decoded = assertIs<BackupDecoding.Decoded>(decode(bytes.toByteArray(), target, step = 1)).snapshot
            assertEquals(export.snapshot, decoded)
            assertEquals(2, decoded.series.size)
            val book = decoded.series.single { it.isInLibrary.value }
            assertEquals(seriesKey(Long.MIN_VALUE, "/books/1"), book.key)
            assertEquals("漫画", book.title.value)
            assertEquals(1234567890123, book.addedAt.value.raw)
            assertEquals(1234567890L, book.membershipChangedAt?.raw)
            assertEquals(-3, book.chapterFlags.value)
            assertEquals(Int.MIN_VALUE, book.viewerFlags)
            assertFalse(book.notes.isWritten)
            assertEquals("Books", decoded.sources.single().name)
            assertEquals(listOf(12L), book.categoryOrders)
            assertEquals("Reading", decoded.categories.single().name)
            assertEquals(64L, decoded.categories.single().flags.value)
            assertEquals(listOf(1L, 0L), book.chapters.map { it.order.value })
            val first = book.chapters.first()
            assertTrue(first.isRead.value && first.isBookmarked.value)
            assertEquals(34L, first.lastPage.value.index)
            assertEquals(1.25f, first.number.value)
            assertEquals(56L, book.history.single().durationMilliseconds.value)
            assertEquals("/public", decoded.series.single { !it.isInLibrary.value }.key.key)
            if (target == AndroidBackupApp.Komikku) {
                val search = decoded.savedSearches.single()
                assertEquals(Stated("[]", true), search.filters)
                assertEquals("", search.query.value)
            } else assertTrue(decoded.savedSearches.isEmpty())
            val without = requireNotNull(projection.prepare(target, choices.copy(categories = false, notes = true, searches = false))).snapshot
            assertTrue(without.categories.isEmpty() && without.series.all { it.categoryOrders.isEmpty() })
            assertTrue(without.savedSearches.isEmpty())
            assertEquals("Private note", without.series.single { it.isInLibrary.value }.notes.value)
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun budgetFailureDoesNotChangeTheLibraryOrStartAnOutput() = libraryTest { path ->
        seed(path) { series(7, "/manga") { text(3, "Book") } }
        val before = libraryRows(path)
        withLibrary(path) { db ->
            for (limit in listOf(amplyLimited.copy(maxRows = 0), amplyLimited.copy(maxTextBytes = 0), amplyLimited.copy(maxKeptBytes = 0))) {
                assertFailsWith<MergeTooLargeException> { db.readExport(scope, exportLimits(limit)) }
            }
            val export = requireNotNull(db.readExport(scope, exportLimits()).prepare(AndroidBackupApp.Mihon, choices))
            for (limit in listOf(BackupLimits(maxTextBytes = 1), BackupLimits(maxSeriesBytes = 1), BackupLimits(maxInflatedBytes = 1), BackupLimits(maxRecords = 0))) {
                assertFailsWith<IllegalArgumentException> { AndroidBackupEncoder(limit).encode(export) { _, _ -> error("Unexpected write") } }
            }
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun liveBookmarkAndGenerationWinAndStaleMembershipDatesDisappear() = libraryTest { path ->
        seed(path) {
            series(7, "/outside") {
                varint(100, 0); varint(13, 555); varint(107, 6)
                chapter("/1") { varint(4, 1); varint(5, 1); varint(6, 5) }
            }
            series(7, "/kept") {}
        }
        withLibrary(path) { db ->
            db.write { writer ->
                val edition = writer.series().flatMap { writer.editions(it.id) }.single { writer.imports.title(it.id)?.added == false }
                val chapter = writer.imports.chapters(edition.id).single().chapterId
                writer.imports.discardReading(chapter, 0)
                writer.setBookmark(chapter, false)
                writer.imports.addToLibrary(edition.id, null)
            }
            val books = requireNotNull(db.readExport(scope, exportLimits()).prepare(AndroidBackupApp.Mihon, choices)).snapshot.series
            val book = books.single { it.key.key == "/outside" }
            assertTrue(book.isInLibrary.value)
            assertFalse(book.addedAt.isWritten)
            assertNull(book.membershipChangedAt)
            val chapter = book.chapters.single()
            assertFalse(chapter.isRead.value || chapter.isBookmarked.value || chapter.lastPage.isWritten)
        }
    }

    @Test
    fun excludesRemovedLinkedMigratedAndLeakedKeysWithTheirDependents() = libraryTest { path ->
        seed(path) {
            series(7, "/keep")
            series(7, "/removed")
            series(7, "/linked") { chapter("/link") }
            series(7, "/bad?secret")
            series(7, "/leak") { text(4, "contains /bad?secret") }
            series(6901, "/legacy")
            generatedSearch(6901)
        }
        rawExecute(path,
            "UPDATE edition SET removed_at = 1 WHERE id IN (SELECT edition_id FROM imported_edition WHERE series_key = '/removed')",
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) SELECT 'binding', 'private', chapter_id FROM imported_chapter",
        )
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        val komikku = requireNotNull(projection.prepare(AndroidBackupApp.Komikku, choices)).snapshot
        assertEquals(listOf("/keep"), komikku.series.map { it.key.key })
        assertTrue(komikku.savedSearches.isEmpty())
        val mihon = requireNotNull(projection.prepare(AndroidBackupApp.Mihon, choices)).snapshot
        assertEquals(setOf("/legacy", "/keep"), mihon.series.map { it.key.key }.toSet())
    }

    @Test
    fun nativeLibraryRequiresExplicitNarrowingAcrossProfiles() = libraryTest { path ->
        val profiles = SourceLinkFixture.addSources(path).take(2)
        for ((index, profile) in profiles.withIndex()) {
            val ticket = SourceLinkFixture.ticket(path, profile)
            val listing = SourceLinkFixture.listing(listOf("/chapter"), seriesKey = "/series/$index")
            withLibrary(path) { db -> db.write { it.remote.addEdition(ticket, listing, ImportFixture.at) } }
        }
        withLibrary(path) { db ->
            assertNull(db.readExport(ExportScope.Library(), exportLimits()).prepare(AndroidBackupApp.Mihon, choices))
            val selected = db.readExport(ExportScope.Library(profiles.last()), exportLimits())
            val book = requireNotNull(selected.prepare(AndroidBackupApp.Mihon, choices)).snapshot.series.single()
            assertEquals("/series/1", book.key.key)
            assertEquals("/chapter", book.chapters.single().key)
        }
    }

    @Test
    fun resetLeavesAnUnlinkedClaimUnreadAndAChapterWithPagesExcluded() = libraryTest { path ->
        seed(path) {
            series(7, "/open") { chapter("/claim") { varint(4, 1); varint(6, 5) } }
            series(7, "/linked") { chapter("/local") }
        }
        rawExecute(path, "INSERT INTO manifest_revision (id, chapter_id, revision) SELECT 'rev', chapter_id, 1 FROM imported_chapter WHERE chapter_key = '/local'")
        withLibrary(path) { db ->
            db.write { writer ->
                val chapters = writer.series().flatMap { writer.editions(it.id) }.flatMap { writer.imports.chapters(it.id) }
                val local = chapters.single { it.facts.key == "/local" }.chapterId
                writer.markRead(local, ManifestRevisionId("rev"), 0)
                writer.resetReading(local, 0)
                writer.imports.discardReading(chapters.single { it.facts.key == "/claim" }.chapterId, 0)
            }
            val projection = db.readExport(scope, exportLimits())
            for (target in AndroidBackupApp.entries) {
                val book = requireNotNull(projection.prepare(target, choices)).snapshot.series.single()
                assertEquals("/open", book.key.key)
                val chapter = book.chapters.single()
                assertFalse(chapter.isRead.value || chapter.lastPage.isWritten)
            }
        }
    }

    @Test
    fun historicalMergeEvidenceCannotMarkAnImportedChapterRead() = libraryTest { path ->
        seed(path) { series(7, "/open") { chapter("/claim") } }
        val old = storedChapter("/claim", 0, read = true, current = 1, completed = true)
        val stored = FakeLibrary(titles = mapOf(storedTitle("/open", old)))
        val projection = withRawConnection(path) { connection ->
            SqlExportReader(connection, stored, MergeBudget(amplyLimited) {}).read(scope, exportLimits())
        }
        val book = requireNotNull(projection.prepare(AndroidBackupApp.Komikku, choices)).snapshot.series.single()
        assertFalse(book.chapters.single().isRead.value)
    }

    @Test
    fun nativeTitleAllowanceIncludesAllItsChapters() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val chapters = List(20) { RemoteChapterListing("/chapter/$it", "x".repeat(80)) }
        val listing = RemoteEditionListing("/series", "Title", chapters)
        val limits = exportLimits(amplyLimited.copy(maxTitleBytes = 1024))
        withLibrary(path) { db ->
            db.write { it.remote.addEdition(ticket, listing, ImportFixture.at) }
            assertFailsWith<MergeTooLargeException> { db.readExport(ExportScope.Library(), limits) }
            assertEquals(20, db.readExport(ExportScope.Library(), exportLimits()).titles.single().chapters.size)
        }
        rawExecute(path, "UPDATE edition SET removed_at = 1")
        val omitted = withLibrary(path) { it.readExport(ExportScope.Library(), limits) }
        assertTrue(omitted.titles.isEmpty())
        assertEquals(1, omitted.omittedTitles)
    }

    @Test
    fun savedSearchFiltersWithholdRawAndEscapedPrivatePaths() = libraryTest { path ->
        fun filter(name: String) = """[{"_type":"HEADER","name":"$name","_cmaps":{"name":"java.lang.String"}}]"""
        val allowed = filter("""\u002Fpublic""")
        seed(path) {
            category("Hidden", 3) { varint(900, 1) }
            series(7, "/private") { varint(17, 3) }
            series(7, "/visible")
            generatedSearch(7, filters = filter("/private"))
            generatedSearch(7, filters = filter("""\u002Fprivate"""))
            generatedSearch(7, filters = allowed)
        }
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        assertEquals(3, projection.searches.size)
        val komikku = requireNotNull(projection.prepare(AndroidBackupApp.Komikku, choices))
        assertEquals(listOf(allowed), komikku.snapshot.savedSearches.map { it.filters.value })
        assertEquals(2, komikku.searchesLeftOut)
        val mihon = requireNotNull(projection.prepare(AndroidBackupApp.Mihon, choices))
        assertTrue(mihon.snapshot.savedSearches.isEmpty())
    }

    @Test
    fun applyingTheEncodedSearchesAgainAddsNothing() = libraryTest { path ->
        seed(path) {
            series(7, "/s")
            generatedSearch(7, query = "find")
            generatedSearch(7, query = "find", filters = "")
            generatedSearch(7, query = "find", filters = "[]")
            generatedSearch(7, query = "other", filters = "[ ]")
        }
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        val export = requireNotNull(projection.prepare(AndroidBackupApp.Komikku, choices))
        val bytes = ArrayList<Byte>()
        AndroidBackupEncoder(BackupLimits()).encode(export) { chunk, size -> repeat(size) { bytes.add(chunk[it]) } }
        val result = assertIs<BackupDecoding.Decoded>(decode(bytes.toByteArray(), AndroidBackupApp.Komikku))
        assertEquals(setOf("[]", "[ ]"), result.snapshot.savedSearches.map { it.filters.value }.toSet())
        val contents = androidContents(result)
        val restored = path + ".restored"
        seed(restored, contents)
        assertReplayed(restored, contents, consenting(Q))
        assertEquals(2, query(restored, "SELECT name FROM imported_saved_search").size)
    }

    @Test
    fun currentRevisionUsesResumeAndGenerationZeroCanBeCompleteWithoutProgress() = libraryTest { path ->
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
        suspend fun chapters() = withLibrary(path) { db ->
            val projection = db.readExport(ExportScope.Library(), exportLimits())
            requireNotNull(projection.prepare(AndroidBackupApp.Mihon, choices)).snapshot.series.single().chapters.associateBy { it.key }
        }
        val current = chapters()
        assertEquals(1L, current.getValue("/resume").lastPage.value.index)
        assertTrue(current.getValue("/read").isRead.value)
        assertFalse(current.getValue("/read").lastPage.isWritten)
        rawExecute(path, "INSERT INTO manifest_revision (id, chapter_id, revision) SELECT 'new', chapter_id, 2 FROM manifest_revision WHERE id = '/resume'")
        assertFalse(chapters().getValue("/resume").lastPage.isWritten)
    }

    @Test
    fun excludesReferencesToWithheldOriginsAndNewlyExcludedKeys() = libraryTest { path ->
        seed(path) {
            series(7, "https://private.example/secret")
            series(7, "/copy") { text(4, "https://private.example/other") }
            series(7, "/second") { text(6, "includes /copy") }
            series(7, "/third") { chapter("/dropped", "mentions /second") }
            series(7, "/keep") { text(110, "private") }
            source(7, "label /copy")
            generatedSearch(7, query = "mentions /dropped")
        }
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        val file = requireNotNull(projection.prepare(AndroidBackupApp.Komikku, choices)).snapshot
        assertEquals(setOf("/third", "/keep"), file.series.map { it.key.key }.toSet())
        assertTrue(file.sources.isEmpty() && file.savedSearches.isEmpty())
        assertTrue(file.series.all { it.chapters.isEmpty() })
    }

    @Test
    fun hiddenDescriptionsDoNotUseTheVisibleTitleAllowance() = libraryTest { path ->
        seed(path) {
            category("Hidden", 3) { varint(900, 1) }
            series(7, "/hidden") { varint(17, 3); text(6, "x".repeat(4000)); chapter("/private") }
            series(7, "/visible") { text(3, "Book") }
            series(7, "/indirect") { text(6, "see /private") }
        }
        val projection = withLibrary(path) { it.readExport(scope, exportLimits(amplyLimited.copy(maxTitleBytes = 1024))) }
        val file = requireNotNull(projection.prepare(AndroidBackupApp.Mihon, choices)).snapshot
        assertEquals("/visible", file.series.single().key.key)
    }

    @Test
    fun categoryCollisionsAreRemappedTogetherAndNeverWrap() = libraryTest { path ->
        seed(path) {
            category("Z", 2); category("A", 3)
            series(7, "/s") { varint(17, 2); varint(17, 3); varint(105, 2) }
        }
        rawExecute(path, "UPDATE imported_category SET source_order = NULL")
        val projection = withLibrary(path) { it.readExport(scope, exportLimits()) }
        val file = requireNotNull(projection.prepare(AndroidBackupApp.Mihon, choices)).snapshot
        assertEquals(mapOf("A" to 0L, "Z" to 1L), file.categories.associate { it.name to it.order.value })
        assertEquals(listOf(0L, 1L), file.series.single().categoryOrders)
        assertFalse(file.series.single().updateStrategy.isWritten)
        rawExecute(path, "UPDATE imported_category SET source_order = 9223372036854775807")
        val full = withLibrary(path) { it.readExport(scope, exportLimits()) }
        assertFailsWith<IllegalArgumentException> { full.prepare(AndroidBackupApp.Mihon, choices) }
    }
}
