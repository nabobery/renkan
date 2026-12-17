package app.renkan.library.storage

import app.renkan.backup.ANDROID_RESTORE_VERSION
import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.BackupLimits
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewSelection
import app.renkan.backup.SupportedGroups
import app.renkan.backup.androidContents
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.decoded
import app.renkan.backup.float
import app.renkan.backup.freshRestoreOf
import app.renkan.backup.generatedSearch
import app.renkan.backup.importCounts
import app.renkan.backup.importGroups
import app.renkan.backup.previewOf
import app.renkan.backup.series
import app.renkan.backup.source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RestoreAgreementTest {
    @Test
    fun everyChoiceMatchesTheReopenedReceiptAndRows() {
        val choices = listOf(PreviewGroup.Titles, PreviewGroup.Categories, PreviewGroup.Reading, PreviewGroup.History, PreviewGroup.SavedSearches)
        assertEquals(SupportedGroups, choices.toSet())
        for (mask in 0 until 32) libraryTest { path ->
            val selected = choices.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val titles = PreviewGroup.Titles in selected
            val categories = PreviewGroup.Categories in selected
            val reading = PreviewGroup.Reading in selected
            val history = PreviewGroup.History in selected
            val searches = PreviewGroup.SavedSearches in selected
            val contents = androidContents(decoded(AndroidBackupApp.Komikku) {
                category("Clash", 1); category("clash", 2)
                category("Hidden", 3) { varint(900, 1) }
                category("Empty", 4)
                series(7, "a") {
                    varint(17, 1)
                    chapter("c") { varint(4, 1); varint(5, 1); varint(6, 2) }
                    message(104) { text(1, "c"); varint(2, 7) }
                }
                series(8, "a") { varint(17, 3); varint(17, 3) }
                series(0, "a") { varint(100, 0); chapter("c") { varint(6, 4) } }
                series(10, "hidden") { varint(100, 0); varint(17, 3); chapter("c") { varint(5, 1) } }
                generatedSearch(9); generatedSearch(9); generatedSearch(9, unknown = true)
                generatedSearch(9, name = " ")
            })
            val shown = previewOf(contents, PreviewSelection(selected), emptyList())
            assertEquals(titles || categories, shown.hasFreshContent)
            val expectedGroups = ImportGroup.entries.filter { group -> selected.any { it.name == group.name } }.toSet()
            assertEquals(expectedGroups, shown.importGroups())
            val attempt = ImportFixture.attempt(groups = expectedGroups, adapterVersion = ANDROID_RESTORE_VERSION)
            withLibrary(path) { db ->
                if (shown.hasFreshContent) {
                    val restore = freshRestoreOf(contents, shown, BackupLimits())
                    db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) }
                } else {
                    assertFailsWith<NothingToImportException> { freshRestoreOf(contents, shown, BackupLimits()) }
                }
            }
            withLibrary(path) { db ->
                db.read { reader ->
                    assertEquals(!shown.hasFreshContent, reader.imports.isFresh())
                    val expected = if (shown.hasFreshContent) listOf(ImportReceipt(attempt, ImportFixture.at, shown.importCounts())) else emptyList()
                    assertEquals(expected, reader.imports.receipts(), "mask $mask")
                    assertTrue(reader.remote.sources().isEmpty())
                    assertEquals(if (titles && reading) 1 else 0, reader.display.outsideTitles(null, 0).rows.size)
                    if (categories) {
                        val hidden = reader.categories().single { it.hidden }
                        val privateRows = reader.display.outsideTitles(hidden.id, 0).rows
                        assertEquals(if (titles && reading) 1 else 0, privateRows.size)
                        for (row in privateRows) {
                            assertEquals("hidden", reader.imports.title(row.editionId)?.facts?.seriesKey)
                            assertEquals(null, reader.display.outsideDetails(row.editionId, null, 0))
                        }
                    }
                }
            }
            withRawConnection(path) { db ->
                fun count(table: String) = db.long("SELECT count(*) FROM $table").toInt()
                val members = if (!titles) 0 else if (categories) 2 else 1
                val outside = if (!titles || !reading) 0 else if (categories) 2 else 1
                val hidden = if (!titles || !categories) 0 else if (reading) 2 else 1
                val saved = if (shown.hasFreshContent && searches) 1 else 0
                assertEquals(members + outside, count("imported_edition"))
                assertEquals(members + outside + saved, count("imported_source"))
                assertEquals((if (titles) 1 else 0) + outside, count("imported_chapter"))
                val expectedReading = buildSet {
                    if (titles && reading) {
                        add("7|a|c|1|1|2")
                        add("0|a|c|NULL|NULL|4")
                        if (categories) add("10|hidden|c|NULL|1|NULL")
                    } else if (titles) {
                        add("7|a|c|NULL|NULL|NULL")
                    }
                }
                val storedReading = db.rows(
                    """
                    SELECT e.source_key, e.series_key, c.chapter_key, c.read, c.bookmarked, c.last_page
                    FROM imported_chapter c
                    JOIN imported_edition e ON e.edition_id = c.edition_id
                    """.trimIndent(),
                )
                assertEquals(expectedReading, storedReading.toSet(), "reading fields for mask $mask")
                assertEquals(outside, count("chapter_bookmark"))
                val expectedBookmarks = buildSet {
                    if (titles && reading) {
                        add(Triple("7", "a", "c"))
                        if (categories) add(Triple("10", "hidden", "c"))
                    }
                }
                val bookmarks = db.prepare(
                    """
                    SELECT e.source_key, e.series_key, c.chapter_key
                    FROM chapter_bookmark b
                    JOIN imported_chapter c ON c.chapter_id = b.chapter_id
                    JOIN imported_edition e ON e.edition_id = c.edition_id
                    """.trimIndent(),
                ).use { row ->
                    buildSet { while (row.step()) add(Triple(row.getText(0), row.getText(1), row.getText(2))) }
                }
                assertEquals(expectedBookmarks, bookmarks, "bookmark identities for mask $mask")
                assertEquals(if (titles && history) 1 else 0, count("imported_chapter WHERE read_at = 7"))
                assertEquals(if (categories) 2 else 0, count("imported_category"))
                assertEquals(hidden, count("edition_category m JOIN category c ON c.id=m.category_id WHERE c.hidden=1"))
                assertEquals(saved, count("imported_saved_search"))
                assertEquals(0, count("reading_history") + count("reading_progress") + count("chapter_completion") + count("local_file_binding"))
            }
            assertTrue(integrityProblems(path).isEmpty())
        }
    }

    @Test
    fun textPresenceOrderAndOriginalNumbersSurviveTheRealWriter() = libraryTest { path ->
        val bits = 0x7fc01234
        val contents = androidContents(decoded(AndroidBackupApp.Komikku) {
            source(Long.MIN_VALUE, "bad\u0000label")
            series(Long.MIN_VALUE, " same ") {
                text(3, "  Title  "); text(4, ""); text(5, "bad\u0000"); text(6, "Description")
                text(7, ""); text(7, "bad\u0000"); text(7, "A"); varint(8, 0)
                text(9, "https://example.org/cover"); varint(13, 0); varint(14, 3)
                varint(101, 4); varint(103, 5); varint(105, 6); varint(106, -7); varint(107, 8)
                text(108, "B"); text(108, "bad\u0000"); text(108, "A")
                varint(109, 0); text(110, "Note"); varint(111, 0)
                chapter("a", "bad\u0000") {
                    text(3, "bad\u0000"); varint(4, 0); varint(5, 0); varint(6, -1); varint(7, 0); varint(8, 14)
                    float(9, Float.fromBits(bits)); varint(10, 0); varint(11, 12); varint(12, 1)
                }
                chapter("b") { text(3, "B"); float(9, 42.5f); varint(10, 8) }
                chapter("c") { text(3, ""); varint(6, 0); varint(10, 8) }
                message(104) { text(1, "a"); varint(2, -5); varint(3, 0) }
            }
        })
        val shown = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        val restore = freshRestoreOf(contents, shown, BackupLimits())
        assertEquals(mapOf(ImportOutcome.Unsupported to 2, ImportOutcome.Unstorable to 3), restore.counts[ImportRecord.TitleField])
        assertEquals(mapOf(ImportOutcome.Unsupported to 1, ImportOutcome.Unstorable to 2), restore.counts[ImportRecord.ChapterField])
        val attempt = ImportFixture.attempt(groups = shown.importGroups())
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
        withLibrary(path) { db ->
            db.read { reader ->
                val member = reader.display.members().single()
                val title = checkNotNull(reader.imports.title(member.edition.id))
                assertEquals("Title", member.title)
                assertEquals(null, title.sourceLabel)
                assertEquals(
                    ImportedTitleFacts(
                        Long.MIN_VALUE.toString(), " same ", title = "  Title  ", artist = "", description = "Description",
                        genres = listOf("", "A"), status = 0, notes = "Note", addedAtMilliseconds = 0, membershipChangedAtSeconds = 8,
                        changedAtSeconds = -7, legacyViewer = 3, viewerFlags = 5, chapterFlags = 4, updateStrategy = 6,
                        excludedTranslators = listOf("B", "A"), hasDetails = false,
                    ),
                    title.facts,
                )
                val rows = reader.imports.chapters(title.editionId)
                assertEquals(listOf("b", "c", "a"), rows.map { it.facts.key })
                assertEquals(listOf("B", "", null), rows.map { it.facts.translation })
                assertEquals(ImportedReadingFacts(lastPage = 0), rows[1].facts.reading)
                val last = rows.last().facts
                assertEquals(bits, last.number?.toRawBits())
                assertEquals(ImportedChapterFacts("a", number = last.number, order = 0, fetchedAtMilliseconds = 0, uploadedAtMilliseconds = 14,
                    changedAtSeconds = 12, reading = ImportedReadingFacts(false, false, -1), history = ImportedHistoryFacts(-5, 0)), last)
                assertTrue(rows.none { it.hasActiveClaim })
                assertEquals(shown.importCounts(), reader.imports.receipt(attempt.id)?.counts)
            }
        }
    }
}
