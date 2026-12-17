package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.backup.BackupContents
import app.renkan.backup.CategoryChoice
import app.renkan.backup.Fields
import app.renkan.backup.H
import app.renkan.backup.K
import app.renkan.backup.MergeCheck
import app.renkan.backup.MergeChoices
import app.renkan.backup.MergeItem
import app.renkan.backup.MergeResult
import app.renkan.backup.Q
import app.renkan.backup.R
import app.renkan.backup.ReviewedMerge
import app.renkan.backup.T
import app.renkan.backup.TitleValue
import app.renkan.backup.amplyLimited
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.consenting
import app.renkan.backup.float
import app.renkan.backup.generatedSearch
import app.renkan.backup.komikku
import app.renkan.backup.separately
import app.renkan.backup.series
import app.renkan.backup.someCollection
import app.renkan.backup.source
import app.renkan.catalog.ProtoWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

/** When a confirmed merge stores nothing at all, and when a repeated one only finds its receipt. */
class MergeRefusalTest {
    private fun ProtoWriter.read(key: String, time: Long) = message(104) { text(1, key); varint(2, time) }

    private val seeded: Fields = {
        category("K", 1); category("Secret", 2) { varint(900, 1) }
        series(7, "s") {
            varint(17, 1); text(3, "Old"); text(4, "A"); text(6, "x".repeat(300)); text(7, "g")
            chapter("a") { float(9, 1f); varint(6, 3) }; chapter("b") { float(9, 2f) }; chapter("z") { float(9, 3f) }
            read("a", 5)
        }
        series(7, "h") { varint(17, 2); chapter("c") }
        series(7, "other") { chapter("o") }
    }

    /** Changes something of every kind: the titles are new, known and hidden. */
    private suspend fun file(): BackupContents = komikku {
        category("K", 1); category("Secret", 2) { varint(900, 1) }; category("New", 3); category("Twin", 4); category("Fresh", 5) { varint(900, 1) }
        series(7, "n") { varint(17, 3); varint(17, 4); varint(17, 5); text(7, "g"); chapter("a") { varint(6, 3); varint(5, 1) }; read("a", 5) }
        series(7, "s") {
            varint(17, 1); varint(17, 3); text(3, "New title"); text(4, "B"); text(7, "h"); text(7, "i")
            chapter("x"); chapter("a") { float(9, 1f); varint(4, 1); varint(5, 1) }; chapter("b") { float(9, 2f); varint(6, 9) }
            read("a", 6)
        }
        series(7, "h") { varint(17, 2); chapter("c") { varint(6, 3) } }
        source(7, "Site"); generatedSearch(8)
    }

    private val choices = consenting(T, K, R, H, Q).change(
        categories = mapOf(3 to CategoryChoice.Reuse),
        items = setOf(TitleValue.Title, TitleValue.Artist, TitleValue.Genres).mapTo(HashSet<MergeItem>()) { MergeItem.Title(1, it) } + MergeItem.Claim(1, 1) + MergeItem.Bookmark(1, 1) + MergeItem.History(1, 1),
    )

    private suspend fun prepared(path: String, id: String = "attempt-2"): ReviewedMerge {
        seed(path, fields = seeded)
        rawExecute(path, "INSERT INTO category (id, name) VALUES ('twin', 'twin')")
        return reviewed(path, file(), choices, id = id)
    }

    private fun edition(key: String) = "(SELECT edition_id FROM imported_edition WHERE series_key = '$key')"

    private fun chapter(key: String) = "(SELECT chapter_id FROM imported_chapter WHERE chapter_key = '$key')"

    private fun category(name: String) = "(SELECT id FROM category WHERE name = '$name')"

    private suspend inline fun <reified T : Throwable> assertRefused(path: String, merge: ReviewedMerge, name: String) {
        val before = libraryRows(path)
        assertFailsWith<T>(name) { withLibrary(path) { it.writeMerge(merge, mergedAt) } }
        assertEquals(before, libraryRows(path), name)
        assertNull(withLibrary(path) { db -> db.read { it.imports.receipt(merge.attempt.id) } }, name)
    }

    @Test
    fun anyChangeOfWhatWasDecidedAboutRefusesAllOfIt() {
        val changes = mapOf(
            "a new title came in" to listOf("INSERT INTO series (id, title) VALUES ('x', 'x')", "INSERT INTO edition (id, series_id) VALUES ('x', 'x')", "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('x', 'a', '7', 'n', 1)"),
            "a new chapter came in" to listOf("INSERT INTO chapter (id, edition_id) VALUES ('x', ${edition("s")})", "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation) VALUES ('x', ${edition("s")}, 'x', 9, 0)"),
            "another chapter came in" to listOf("INSERT INTO chapter (id, edition_id) VALUES ('x', ${edition("s")})", "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation) VALUES ('x', ${edition("s")}, 'y', 9, 0)"),
            "the search came in" to listOf("INSERT INTO imported_source (collection_id, source_key) VALUES ('a', '8')", "INSERT INTO imported_saved_search (id, collection_id, source_key, source_written, name) VALUES ('x', 'a', '8', 1, 'Synthetic')"),
            "the new category exists" to listOf("INSERT INTO category (id, name) VALUES ('x', 'new')"),
            "the new hidden category exists" to listOf("INSERT INTO category (id, name) VALUES ('x', 'fresh')"),
            "the reused category is gone" to listOf("DELETE FROM category WHERE id = 'twin'"),
            "another category took its name" to listOf("UPDATE category SET id = 'other' WHERE id = 'twin'"),
            "the reused category is hidden" to listOf("UPDATE category SET hidden = 1 WHERE id = 'twin'"),
            "the hidden category is renamed" to listOf("UPDATE category SET name = 'Else' WHERE name = 'Secret'"),
            "the hidden category is shown" to listOf("UPDATE category SET hidden = 0 WHERE name = 'Secret'"),
            "the hidden title left its category" to listOf("DELETE FROM edition_category WHERE edition_id = ${edition("h")}"),
            "the hidden title lost its origin" to listOf("DELETE FROM imported_edition_category WHERE edition_id = ${edition("h")}"),
            "the known title is filed elsewhere" to listOf("DELETE FROM edition_category WHERE edition_id = ${edition("s")}"),
            "the known title is hidden" to listOf("INSERT INTO edition_category VALUES (${edition("s")}, ${category("Secret")})"),
            "it is removed" to listOf("UPDATE edition SET removed_at = 5 WHERE id = ${edition("s")}"),
            "it has files" to listOf("INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('x', 'x', ${edition("s")})"),
            "a chapter has pages" to listOf("INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('x', ${chapter("z")}, 1)"),
            "reading started over" to listOf("INSERT INTO reading_progress (chapter_id, generation) VALUES (${chapter("a")}, 1)"),
            "the claim differs" to listOf("UPDATE imported_chapter SET last_page = 4 WHERE chapter_id = ${chapter("a")}"),
            "the empty chapter was opened" to listOf("INSERT INTO reading_history VALUES (${chapter("b")}, 5)"),
            "the bookmark is set" to listOf("INSERT INTO chapter_bookmark VALUES (${chapter("a")})"),
            "the last-read time differs" to listOf("UPDATE imported_chapter SET read_at = 4 WHERE chapter_id = ${chapter("a")}"),
            "the old artist differs" to listOf("UPDATE imported_edition SET artist = 'AA' WHERE series_key = 's'"),
            "the old genres differ" to listOf("INSERT INTO imported_edition_text VALUES (${edition("s")}, 'genre', 1, 'g')"),
            "the shown title differs" to listOf("UPDATE series SET title = 'Mine' WHERE title = 'Old'"),
            "a chapter moved" to listOf("UPDATE imported_chapter SET position = 8 WHERE chapter_id = ${chapter("z")}"),
            "the source has a name" to listOf("UPDATE imported_source SET label = 'Other' WHERE source_key = '7'"),
        )
        for ((name, edit) in changes) libraryTest { path ->
            val merge = prepared(path)
            rawExecute(path, *edit.toTypedArray())
            assertEquals(MergeCheck.Stale, withLibrary(path) { it.checkMerge(merge) }, name)
            assertRefused<MergeStaleException>(path, merge, name)
        }
    }

    @Test
    fun aTitleThatComesOrGoesInAnotherCollectionDoesNotRefuseASeparateOne() {
        for (overlapped in listOf(false, true)) libraryTest { path ->
            val contents = komikku { series(7, "s") { chapter("c") } }
            fun show(isShown: Boolean) = rawExecute(path, "UPDATE edition SET removed_at = ${if (isShown) "NULL" else "5"}")
            seed(path, contents)
            show(overlapped)
            assertEquals(overlapped, compared(path, contents, separately).overlaps)
            val (merge, late) = listOf("attempt-2", "attempt-3").map { reviewed(path, contents, consenting(T), separately, it, newCollection = "new") }

            show(!overlapped)
            assertEquals(!overlapped, compared(path, contents, separately).overlaps)
            assertEquals(MergeCheck.Ready, withLibrary(path) { it.checkMerge(merge) })
            val before = libraryRows(path)
            written(path, merge)
            val after = libraryRows(path)
            assertEquals(emptyList(), before - after.toSet())
            val own = listOf("import_collection", "imported_source", "series", "edition", "imported_edition", "chapter", "imported_chapter")
            assertEquals(own.associateWith { "-0 +1" }, rowChanges(before, after))
            for (table in listOf("import_receipt", "import_commit")) {
                assertEquals(listOf("attempt-2"), query(path, "SELECT attempt_id FROM $table WHERE attempt_id <> '${ImportFixture.attempt().id.value}'"))
            }
            assertEquals(listOf("new|s"), query(path, "SELECT collection_id, series_key FROM imported_edition WHERE collection_id <> '${someCollection.value}'"))

            // What the warning says doesn't make up for a collection that exists by now.
            assertEquals(MergeCheck.Stale, withLibrary(path) { it.checkMerge(late) })
            assertRefused<MergeStaleException>(path, late, "used")
        }
    }

    @Test
    fun aNewCollectionWhoseIdWasUsedSinceIsStale() = libraryTest { path ->
        seed(path) { series(7, "s") }
        suspend fun apart(key: String, id: String) = reviewed(path, komikku { series(7, key) }, consenting(T), separately, id, newCollection = "new")
        val (one, other) = apart("one", "attempt-2") to apart("other", "attempt-3")
        val receipt = written(path, one)
        assertEquals(MergeCheck.Stale, withLibrary(path) { it.checkMerge(other) })
        assertRefused<MergeStaleException>(path, other, "used")
        assertEquals(receipt, withLibrary(path) { it.writeMerge(one, mergedAt) })
    }

    @Test
    fun otherChangesDoNotMatter() {
        val changes = mapOf(
            "nothing" to emptyList(), "a star" to listOf("UPDATE edition SET favorite = 1"), "what the file leaves out" to listOf("UPDATE imported_edition SET description = 'Mine' WHERE series_key = 's'"),
            "reading another title" to listOf("INSERT INTO reading_history VALUES (${chapter("o")}, 5)", "INSERT INTO reading_progress (chapter_id, generation) VALUES (${chapter("o")}, 1)"),
            "another category" to listOf("INSERT INTO category (id, name) VALUES ('x', 'Zebra')"), "another live search's source" to listOf("INSERT INTO imported_source (collection_id, source_key) VALUES ('a', '99')"),
            "a bookmark set and taken back" to listOf("INSERT INTO chapter_bookmark VALUES (${chapter("a")})", "DELETE FROM chapter_bookmark"),
        )
        for ((name, edit) in changes) libraryTest { path ->
            val merge = prepared(path)
            rawExecute(path, *edit.toTypedArray())
            val before = libraryRows(path)
            assertEquals(MergeCheck.Ready, withLibrary(path) { it.checkMerge(merge) }, name)
            assertEquals(before, libraryRows(path))
            written(path, merge)
            assertEquals(listOf("New title|New title"), query(path, "SELECT i.title, s.title FROM imported_edition i JOIN edition e ON e.id = i.edition_id JOIN series s ON s.id = e.series_id WHERE series_key = 's'"), name)
        }
    }

    @Test
    fun aRepeatedAttemptOnlyFindsItsReceipt() = libraryTest { path ->
        val merge = prepared(path)
        val receipt = written(path, merge)
        // None of this is what was decided about any more, and one thing that the merge stored is taken back.
        rawExecute(path, "UPDATE edition SET removed_at = 5", "UPDATE imported_chapter SET last_page = NULL")
        val before = libraryRows(path)
        withLibrary(path) { db ->
            assertEquals(receipt, db.writeMerge(merge, Instant.fromEpochMilliseconds(1)))
            assertEquals(MergeCheck.Applied(receipt), db.checkMerge(merge))
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun anAttemptWithOtherDecisionsIsRefused() = libraryTest { path ->
        val merge = prepared(path)
        val others = listOf(
            reviewed(path, file(), choices.change(items = emptySet())), reviewed(path, file(), choices.change(filesExistingTitles = false)),
            reviewed(path, file(), choices.change(groups = setOf(T, K, R, H))),
        )
        written(path, merge)
        val before = libraryRows(path)
        withLibrary(path) { db ->
            for (other in others) {
                assertEquals(merge.attempt.id, other.attempt.id)
                assertEquals(MergeCheck.Conflict, db.checkMerge(other))
                assertFailsWith<ImportAttemptMismatchException> { db.writeMerge(other, mergedAt) }
            }
        }
        assertEquals(before, libraryRows(path))
        // A first import used this ID.
        val first = query(path, "SELECT attempt_id FROM import_receipt WHERE mode = 'fresh'").single()
        val taken = reviewed(path, komikku { series(7, "later") }, consenting(T), id = first)
        withLibrary(path) { assertEquals(MergeCheck.Conflict, it.checkMerge(taken)) }
        assertFailsWith<ImportAttemptMismatchException> { withLibrary(path) { it.writeMerge(taken, mergedAt) } }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun aCheckSaysWhyNothingIsToBeWritten() = libraryTest { path ->
        seed(path) { series(7, "s") }
        val before = libraryRows(path)
        val cases = mapOf(
            MergeResult.Unchanged to reviewed(path, komikku { series(7, "s") }, consenting(T)), MergeResult.NothingSelected to reviewed(path, komikku { series(7, "s") }, MergeChoices(emptySet())),
            MergeResult.NoRecords to reviewed(path, komikku { series(7, "s") }, consenting(Q)), MergeResult.AllLeftOut to reviewed(path, komikku { series(7, "n") { varint(100, 0) } }, consenting(T)),
            MergeResult.NeedsTitleOrCategory to reviewed(path, komikku { generatedSearch(7) }, consenting(Q), separately, newCollection = "new"),
        )
        for ((result, merge) in cases) {
            assertEquals(MergeCheck.Nothing(result), withLibrary(path) { it.checkMerge(merge) })
            assertFailsWith<IllegalArgumentException>("$result") { withLibrary(path) { it.writeMerge(merge, mergedAt) } }
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun aLibraryThatGrewTooLargeRefusesUntilItIsReviewedAgain() = libraryTest { path ->
        seed(path, fields = seeded)
        val contents = komikku { series(7, "s") { chapter("a") { float(9, 1f) }; chapter("new") } }
        val merge = reviewed(path, contents, consenting(T), limits = amplyLimited.copy(maxTitleBytes = 2000))
        rawExecute(path, "UPDATE imported_edition SET description = '${"y".repeat(3000)}' WHERE series_key = 's'")
        assertFailsWith<MergeTooLargeException> { withLibrary(path) { it.checkMerge(merge) } }
        assertRefused<MergeTooLargeException>(path, merge, "too large")
        rawExecute(path, "UPDATE imported_edition SET description = NULL")
        val receipt = written(path, merge)
        // Afterwards its receipt is found without a comparison.
        rawExecute(path, "UPDATE imported_edition SET description = '${"y".repeat(3000)}' WHERE series_key = 's'")
        assertEquals(receipt, withLibrary(path) { it.writeMerge(merge, mergedAt) })
    }

    private val operations = listOf("INSERT", "UPDATE", "DELETE")

    private val written = mapOf(
        "series" to "INSERT UPDATE", "edition" to "INSERT", "chapter" to "INSERT", "category" to "INSERT UPDATE", "edition_category" to "INSERT", "chapter_bookmark" to "INSERT",
        "imported_source" to "INSERT UPDATE", "imported_edition" to "INSERT UPDATE", "imported_edition_text" to "INSERT DELETE", "imported_chapter" to "INSERT UPDATE", "imported_category" to "INSERT",
        "imported_edition_category" to "INSERT", "imported_saved_search" to "INSERT", "import_receipt" to "INSERT", "import_receipt_group" to "INSERT", "import_receipt_count" to "INSERT", "import_commit" to "INSERT",
    )

    @Test
    fun aWriteThatFailsOrIsSkippedTakesEverythingBack() = libraryTest { path ->
        val merge = prepared(path)
        val tables = query(path, "SELECT name FROM sqlite_schema WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")
        val met = HashMap<String, MutableList<String>>()
        val before = libraryRows(path)
        for (kind in listOf("ABORT, 'stop'", "IGNORE")) for (table in tables) for (operation in operations) {
            rawExecute(path, "CREATE TRIGGER fault BEFORE $operation ON $table BEGIN SELECT RAISE($kind); END")
            if (operation in written[table].orEmpty().split(" ")) {
                // Nothing that fails later may be taken for the fault.
                assertRefused<Exception>(path, merge, "$kind $operation $table")
                met.getOrPut(table) { ArrayList() }.add(operation)
            }
            rawExecute(path, "DROP TRIGGER fault")
            assertEquals(before, libraryRows(path))
        }
        assertEquals(written.keys, met.keys)
        // Triggers on everything else don't stop it, so nothing else is written.
        for (table in tables) for (operation in operations - written[table].orEmpty().split(" ").toSet()) {
            rawExecute(path, "CREATE TRIGGER fault_${table}_$operation BEFORE $operation ON $table BEGIN SELECT RAISE(ABORT, 'stop'); END")
        }
        written(path, merge)
    }

    @Test
    fun aSkippedStepOfALongerChangeTakesEverythingBack() = libraryTest { path ->
        val merge = prepared(path)
        val steps = listOf(
            "UPDATE OF position ON imported_chapter WHEN new.position < 2147483648", "UPDATE OF position ON imported_chapter WHEN new.position >= 2147483648", "UPDATE OF last_page ON imported_chapter",
            "UPDATE OF bookmarked ON imported_chapter", "UPDATE OF read_at ON imported_chapter", "INSERT ON import_receipt_count WHEN new.outcome = 'changed'", "INSERT ON imported_edition_text WHEN new.value = 'i'",
            "UPDATE OF artist ON imported_edition", "INSERT ON imported_category WHEN new.name = 'Twin'", "INSERT ON imported_source WHEN new.source_key = '8'",
        )
        for (step in steps) {
            rawExecute(path, "CREATE TRIGGER fault BEFORE $step BEGIN SELECT RAISE(IGNORE); END")
            assertRefused<IllegalStateException>(path, merge, step)
            rawExecute(path, "DROP TRIGGER fault")
        }
        written(path, merge)
    }

    @Test
    fun theFirstRowsOfANewCollectionAndABookmarkTakenBackAreGuardedToo() = libraryTest { path ->
        seed(path) { series(7, "s") { chapter("a") { float(9, 1f); varint(6, 3); varint(5, 1) } } }
        val apart = reviewed(path, komikku { series(7, "s") }, consenting(T), separately, newCollection = "new")
        rawExecute(path, "CREATE TRIGGER fault BEFORE INSERT ON import_collection BEGIN SELECT RAISE(IGNORE); END")
        assertRefused<IllegalStateException>(path, apart, "collection")
        rawExecute(path, "DROP TRIGGER fault", "CREATE TRIGGER fault BEFORE DELETE ON chapter_bookmark BEGIN SELECT RAISE(IGNORE); END")
        val back = reviewed(path, komikku { series(7, "s") { chapter("a") { float(9, 1f); varint(6, 3); varint(5, 0) } } }, consenting(R).change(items = setOf(MergeItem.Bookmark(0, 0))))
        assertRefused<IllegalStateException>(path, back, "bookmark")
    }

    @Test
    fun whatTheLibraryKeptIsReadBack() = libraryTest { path ->
        val merge = prepared(path)
        rawExecute(path, "CREATE TRIGGER fault AFTER INSERT ON category WHEN new.name = 'New' BEGIN UPDATE category SET name = 'Other' WHERE id = new.id; END")
        assertRefused<IllegalStateException>(path, merge, "another name")
        rawExecute(path, "DROP TRIGGER fault")
        // The last write before the receipt empties the category that was to hide the new title or the known one.
        for (title in listOf("n", "h")) {
            rawExecute(path, "CREATE TRIGGER fault AFTER UPDATE OF shown_label ON imported_source BEGIN DELETE FROM edition_category WHERE edition_id = ${edition(title)}; END")
            assertRefused<IllegalStateException>(path, merge, title)
            rawExecute(path, "DROP TRIGGER fault")
        }
        written(path, merge)
    }

    @Test
    fun aCaughtFailureStillPreventsTheCommit() = libraryTest { path ->
        val merge = prepared(path)
        rawExecute(path, "UPDATE edition SET removed_at = 5 WHERE id = ${edition("s")}")
        val before = libraryRows(path)
        assertFailsWith<MergeStaleException> {
            withLibrary(path) { db ->
                db.write { writer ->
                    assertFailsWith<MergeStaleException> { (writer as SqlLibraryWriter).merge(merge, mergedAt) }
                    writer.createCategory("Later")
                }
            }
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun aCommitThatAnotherReaderBlocksLeavesNothingAndTheMergeCanBeWrittenLater() = libraryTest { path ->
        val merge = prepared(path)
        val before = libraryRows(path)
        withLibrary(path) { db ->
            val reader = BundledSQLiteDriver().open(path)
            try {
                reader.execSQL("BEGIN")
                reader.texts("SELECT id FROM series")
                assertFailsWith<SQLiteException> { db.writeMerge(merge, mergedAt) }
            } finally {
                reader.close()
            }
        }
        assertEquals(before, libraryRows(path))
        written(path, merge)
    }
}
