package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/** The order of imports and the bounded reads that a chooser of collections uses. */
class ImportOrderTest {
    private suspend fun seed(path: String) = withLibrary(path) { db -> db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) } }

    private fun receipt(id: String, collection: String, at: Long, sequence: Int) = arrayOf(
        "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) VALUES ('$id', '$collection', '${"a".repeat(64)}', 1, $at)",
        "INSERT INTO import_commit VALUES ($sequence, '$id')",
    )

    @Test
    fun theLatestReceiptFollowsItsNumberAndNotTheClock() = libraryTest { path ->
        withLibrary(path) { db -> assertNull(db.read { it.imports.latestReceipt() }) }
        seed(path)
        assertEquals(listOf("1|attempt-1"), withRawConnection(path) { it.rows("SELECT * FROM import_commit") })
        rawExecute(path, "INSERT INTO import_collection VALUES ('b', 'android')", *receipt("third", "b", 5, 3), *receipt("second", "library-1", 9, 2))
        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(listOf("third", "second", "attempt-1"), reader.imports.receipts().map { it.attempt.id.value })
                assertEquals("third", reader.imports.latestReceipt()?.attempt?.id?.value)
            }
        }
    }

    @Test
    fun collectionsAndCommitsComeInBoundedPages() = libraryTest { path ->
        seed(path)
        rawExecute(
            path, "INSERT INTO import_collection VALUES ('b', 'android'), ('c', 'android')",
            *receipt("2", "b", 5, 2), *receipt("3", "library-1", 4, 3), *receipt("5", "c", 1, 5),
        )
        withLibrary(path) { db ->
            db.read { reader ->
                val imports = reader.imports
                assertEquals(listOf("library-1", "b", "c"), imports.collections(5).map { it.id.value })
                assertEquals(listOf(ImportFormat.Android), imports.collections(1).map { it.format })
                val first = imports.commits(0, 2)
                assertEquals(listOf(ImportCommit(1, ImportFixture.collection, ImportFixture.at), ImportCommit(2, ImportCollectionId("b"), Instant.fromEpochMilliseconds(5))), first)
                assertEquals(listOf(3L to "library-1", 5L to "c"), imports.commits(first.last().sequence, 2).map { it.sequence to it.collection.value })
                assertEquals(emptyList(), imports.commits(5, 2))
            }
        }
    }

    @Test
    fun shownTitlesAreCountedOnlyWithinTheGivenRows() = libraryTest { path ->
        seed(path)
        withLibrary(path) { db ->
            // Four titles: one in an open category, one in an open and a hidden one, and two in none.
            suspend fun shown(rows: Int) = db.read { it.imports.shownTitles(ImportFixture.collection, rows) }
            assertEquals(listOf(null, 3, 3), listOf(4, 5, 100).map { shown(it) })
            assertEquals(0, db.read { it.imports.shownTitles(ImportCollectionId("none"), 0) })
            db.write { writer -> writer.removeEdition(writer.display.members().first().edition.id, ImportFixture.at) }
            assertEquals(2, shown(5))
        }
    }
}
