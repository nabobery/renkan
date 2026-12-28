package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.backup.ByteInput
import app.renkan.backup.CopyLimits
import app.renkan.backup.RenkanCopy
import app.renkan.backup.RenkanFormat
import app.renkan.backup.TestDecisionHash
import app.renkan.backup.bytesOf
import app.renkan.backup.manual
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.SourceLinkFixture.linkWrite
import app.renkan.source.FilterChoice
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
import app.renkan.source.SourceQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupSnapshotTest {
    private val limits = SnapshotLimits(rows = 500, textBytes = 50_000)
    private fun List<BackupRow>.from(table: String) = filter { it.kind.table == table }

    @Test
    fun removedChapterKeepsOldCompletionAndBothPlacesWithoutFileAccess() = libraryTest { path ->
        withLibrary(path) { db ->
            val book = singleChapterEdition("Book", "private-path", SourceReference("private-site", "private-series"))
            val added = db.write { it.importEdition(book) }
            val chapter = added.chapters.single().chapterId
            val first = db.read { it.manifestRevisions(chapter).single() }
            val page = first.pages.single().id
            db.write {
                it.markRead(chapter, first.id, 0)
                it.resetReading(chapter, 0)
                it.saveReadingPosition(
                    ReadingPositionUpdate(
                        chapter, 1, first.id, ReadingPosition(PageAnchor(page, 0.125), ReadingMode.SinglePage, ReadingDirection.RightToLeft),
                        furthest = PageAnchor(page, 0.875), readAt = ImportFixture.at,
                    ),
                )
                it.setBookmark(chapter, true)
                it.importEdition(book.copy(chapters = listOf(book.chapters.single().copy(pages = pagesNamed("next.png")))))
                it.removeEdition(added.editionId, ImportFixture.at)
            }
            val rows = db.backupSnapshot(limits)
            assertEquals(2, rows.from("manifest_revision").size)
            assertEquals(2, rows.from("page").size)
            assertEquals(listOf(chapter.value, 0L, first.id.value), rows.from("chapter_completion").single().values)
            assertEquals(
                listOf(chapter.value, 1L, first.id.value, page.value, 0.125, "single_page", "right_to_left", page.value, 0.875),
                rows.from("reading_progress").single().values,
            )
            assertEquals(listOf(chapter.value, ImportFixture.at.toEpochMilliseconds()), rows.from("reading_history").single().values)
            assertEquals(chapter.value, rows.from("chapter_bookmark").single()["chapter_id"])
            assertEquals(ImportFixture.at.toEpochMilliseconds(), rows.from("edition").single()["removed_at"])
            verifyRecovery(path, rows)
            assertFalse(rows.flatMap { it.values }.joinToString().contains("private-"))
        }
    }

    @Test
    fun notesAndSearchesAreIndependentAndReceiptsStayInCommitOrder() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
        }
        SourceLinkFixture.addSecondCollection(path)
        rawExecute(
            path,
            "INSERT INTO imported_saved_search VALUES ('search','library-1','7',1,'Secret search','Query','Filters')",
            "UPDATE import_receipt SET applied_at = -1 WHERE attempt_id = 'second'",
        )
        withLibrary(path) { db ->
            val default = db.backupSnapshot(limits)
            val receipts = default.from("import_receipt")
            assertEquals(listOf("attempt-1", "second"), receipts.map { it["attempt_id"] })
            assertEquals(listOf(1L, 2L), default.from("import_commit").map { it["sequence"] })
            assertEquals(ImportGroup.entries.size, default.from("import_receipt_group").size)
            assertEquals(ImportFixture.counts.values.sumOf { it.size }, default.from("import_receipt_count").size)
            for (notes in listOf(false, true)) for (searches in listOf(false, true)) {
                val rows = db.backupSnapshot(limits, BackupSelection(notes, searches))
                if (!notes && !searches) assertEquals(default, rows)
                assertEquals(receipts, rows.from("import_receipt"))
                val contents = rows.flatMap { it.values }.joinToString()
                assertEquals(notes, "A note" in contents)
                assertEquals(searches, "Secret search" in contents)
                assertFalse("漫画?a" in contents || "library.example" in contents)
                val editions = rows.from("imported_edition")
                assertEquals(5, editions.map { it["origin"] }.distinct().size)
                assertEquals(5, rows.from("imported_chapter").count { it["edition_id"] == editions.first()["edition_id"] })
                assertTrue(rows.from("imported_chapter").any { it["number_bits"] == ImportFixture.damagedNumber.toRawBits().toLong() })
                assertTrue(rows.from("imported_chapter").any { it["read_duration_ms"] == 0L && it["last_page"] == -3L })
            }
        }
    }

    @Test
    fun linkedTitleAndLiveSearchKeepTheirSharedOriginApartFromAnotherProfile() = libraryTest { path ->
        val keys = listOf("a", "b").map(SourceLinkFixture::book)
        val title = SourceLinkFixture.title(chapters = keys.map { ChapterRestore(ImportedChapterFacts(it, name = "Name"), null, null) })
        val edition = SourceLinkFixture.restore(path, listOf(title)).values.single()
        val (first, second) = SourceLinkFixture.addSources(path)
        val listing = SourceLinkFixture.listing(keys)
        withLibrary(path) { db ->
            db.write { writer ->
                val link = writer.linkWrite(writer.remote.sourceTicket(first), edition, ImportFixture.collection, listing)
                writer.remote.linkImportedEdition(link)
                writer.remote.keepForReading(writer.remote.sourceTicket(second), listing, SourceLinkFixture.at)
                val filters = listOf(
                    FilterChoice(listOf(FilterStep("Type")), FilterValue.Toggle(true)),
                    FilterChoice(listOf(FilterStep("Genre")), FilterValue.Option(FilterStep("Drama"))),
                    FilterChoice(listOf(FilterStep("Text")), FilterValue.Text("")),
                    FilterChoice(listOf(FilterStep("Tag")), FilterValue.Include(IncludeRule.Exclude)),
                    FilterChoice(listOf(FilterStep("Order")), FilterValue.Sort(FilterStep("Name"), ascending = true)),
                )
                writer.remote.saveSearch(first, "Saved\t", SourceQuery.Search("private-query", filters))
            }
            val basic = db.backupSnapshot(limits)
            assertTrue(basic.none { it.kind.table.startsWith("saved_search") })
            val rows = db.backupSnapshot(limits, BackupSelection(searches = true))
            val remote = rows.from("remote_edition")
            assertEquals(2, remote.map { it["origin"] }.distinct().size)
            assertEquals(listOf(1L, 0L), remote.map { it["added"] })
            assertEquals(edition.value, remote.first()["edition_id"])
            assertEquals(remote.first()["origin"], rows.from("saved_search").single()["origin"])
            assertEquals("private-query", rows.from("saved_search").single()["query"])
            assertEquals(listOf("toggle", "option", "text", "include", "sort"), rows.from("saved_search_filter").map { it["kind"] })
            assertEquals("Type", rows.from("saved_search_filter_step").first()["name"])
            val format = RenkanFormat(CopyLimits(100_000, 2_000, limits), ::TestDecisionHash)
            val copy = RenkanCopy(manual, rows)
            assertEquals(copy, format.read(ByteInput(format.bytesOf(copy))))
            verifyRecovery(path, rows)
            assertEquals(
                rows.from("imported_chapter").map { it["chapter_id"] },
                rows.from("remote_chapter").filter { it["edition_id"] == edition.value }.map { it["chapter_id"] },
            )
            val contents = rows.flatMap { it.values }.joinToString()
            assertFalse(listOf(first.value, second.value, "library.example", "one.example", "app.example.linker").any { it in contents })
        }
    }

    @Test
    fun seriesOriginsUseTheFirstRowPerSourceWithoutACorrelatedLookup() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(
            path,
            """
            INSERT INTO series (rowid, id, title, source_id, source_series_key) VALUES
                (7, 'a', 'Title', 'first', 'z'),
                (9, 'b', 'Title', NULL, NULL),
                (12, 'c', 'Title', 'second', 'z'),
                (21, 'd', 'Title', 'first', 'a'),
                (28, 'e', 'Title', 'second', 'a')
            """.trimIndent(),
        )
        withRawConnection(path) { connection ->
            val plan = mutableListOf<String>()
            val traced = object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    if ("FROM series r " in sql) {
                        connection.prepare("EXPLAIN QUERY PLAN $sql").use { row ->
                            while (row.step()) plan.add(row.getText(3))
                        }
                    }
                    return connection.prepare(sql)
                }
            }
            val series = traced.backupRows(limits, BackupSelection()) {}.from("series")
            assertEquals(listOf("a", "b", "c", "d", "e"), series.map { it["id"] })
            val raw = traced.backupRows(limits, BackupSelection(), recoveredOnly = true) {}.from("series")
            assertEquals(listOf(7L, null, 12L, 7L, 12L), raw.map { it["origin"] })
            assertEquals(listOf(1L, null, 2L, 1L, 2L), series.map { it["origin"] })
            assertTrue(plan.isNotEmpty())
            assertFalse(plan.any { "CORRELATED" in it }, plan.joinToString())
        }
    }

    private suspend fun verifyRecovery(path: String, rows: List<BackupRow>) {
        val target = "$path-recovered"
        val attempt = RecoveryAttempt("recover", app.renkan.activation.Sha256("a".repeat(64)))
        withLibrary(target) { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, rows), limits, ImportFixture.at))
        }
        withLibrary(target) { db ->
            assertEquals(rows, db.backupSnapshot(limits, BackupSelection(true, true)))
            for (remote in rows.from("remote_edition")) {
                val restored = db.read { it.edition(EditionId(remote["edition_id"] as String)) }
                assertEquals(remote["added"] == 1L, restored?.added)
            }
        }
        withRawConnection(target) { db ->
            for (table in listOf("source_instance", "remote_edition", "saved_search", "local_file_binding")) {
                assertEquals(0, db.long("SELECT count(*) FROM $table"), table)
            }
        }
    }

    @Test
    fun equalReadingTimesKeepTheirInsertionOrder() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(
            path,
            "INSERT INTO series (id, title) VALUES ('s','Title')",
            "INSERT INTO edition (id, series_id) VALUES ('e','s')",
            "INSERT INTO chapter (id, edition_id) VALUES ('a','e'), ('z','e')",
            "INSERT INTO reading_history VALUES ('z', 2), ('a', 2)",
        )
        withLibrary(path) { db ->
            assertEquals(listOf("z", "a"), db.backupSnapshot(limits).from("reading_history").map { it["chapter_id"] })
        }
    }

    @Test
    fun readIsOneSnapshotEvenWhenAnotherConnectionCommitsBetweenTables() = libraryTest { path ->
        withLibrary(path) {}
        withRawConnection(path) { assertEquals(listOf("wal"), it.texts("PRAGMA journal_mode = WAL")) }
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                val connection = BundledSQLiteDriver().open(fileName)
                return object : SQLiteConnection by connection {
                    var saved = false
                    override fun prepare(sql: String): SQLiteStatement {
                        if (!saved && sql.contains("FROM chapter_completion ")) {
                            saved = true
                            rawExecute(
                                fileName,
                                "BEGIN IMMEDIATE",
                                "UPDATE reading_progress SET generation = 1",
                                "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) SELECT chapter_id, 1, id FROM manifest_revision",
                                "COMMIT",
                            )
                        }
                        return connection.prepare(sql)
                    }
                }
            }
        }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            val chapter = db.write { it.importEdition(singleChapterEdition("Title", "book")) }.chapters.single()
            rawExecute(path, "INSERT INTO reading_progress (chapter_id, generation) VALUES ('${chapter.chapterId.value}', 0)")
            val before = db.backupSnapshot(limits)
            assertEquals(0L, before.from("reading_progress").single()["generation"])
            assertTrue(before.from("chapter_completion").isEmpty())
            val after = db.backupSnapshot(limits)
            assertEquals(1L, after.from("reading_progress").single()["generation"])
            assertEquals(1L, after.from("chapter_completion").single()["generation"])
        }
    }

    @Test
    fun limitsCountUtf8AndRowsAcrossTablesAndRefuseInsteadOfTruncating() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(path, "INSERT INTO series (id, title) VALUES ('a','本')", "INSERT INTO edition (id, series_id) VALUES ('b','a')")
        withLibrary(path) { db ->
            assertEquals(2, db.backupSnapshot(SnapshotLimits(2, 6)).size)
            assertFailsWith<SnapshotTooLargeException> { db.backupSnapshot(SnapshotLimits(1, 6)) }
            assertFailsWith<SnapshotTooLargeException> { db.backupSnapshot(SnapshotLimits(2, 5)) }
            assertEquals(2, db.backupSnapshot(limits).size)
        }
    }
}
