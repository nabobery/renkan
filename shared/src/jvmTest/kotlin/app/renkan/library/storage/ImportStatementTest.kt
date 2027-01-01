package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import app.renkan.library.storage.ImportFixture.attempt
import app.renkan.library.storage.ImportFixture.chapter
import app.renkan.library.storage.ImportFixture.title
import app.renkan.library.storage.ImportOutcome.Stored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which statements a restore prepares, and that a failure or a cancelled caller leaves none of them open. */
class ImportStatementTest {
    private val restore = ImportFixture.restore(
        titles = listOf("/a", "/b").map { key -> title(key, chapters = (1..CHAPTERS).map { chapter("$key/$it", order = it.toLong()) }) },
        counts = mapOf(ImportRecord.Title to mapOf(Stored to 2), ImportRecord.Chapter to mapOf(Stored to 2 * CHAPTERS)),
        categories = emptyList(),
        sourceLabels = emptyMap(),
    )

    private suspend fun LibraryDatabase.restoreFresh() = write { it.imports.restoreFresh(attempt(), restore, ImportFixture.at) }

    private fun storedChapters(path: String) = query(path, "SELECT count(*) FROM imported_chapter c JOIN chapter k ON k.id = c.chapter_id").single()

    @Test
    fun eachChangeOfARestoreIsPreparedOnceHoweverManyRowsItWrites() = libraryTest { path ->
        withLibrary(path) {}
        watching(path) { driver, db ->
            assertEquals(restore.counts, db.restoreFresh().counts)
            assertEquals(2 * CHAPTERS, driver.executed.count { it.startsWith(CHAPTER_INSERT) })
            assertEquals(2 * CHAPTERS, driver.executed.count { it.startsWith(IMPORTED_CHAPTER_INSERT) })
            val changes = driver.prepared.filter { it.endsWith(" RETURNING 1") }
            assertEquals(1, changes.count { it.startsWith(CHAPTER_INSERT) })
            assertEquals(1, changes.count { it.startsWith(IMPORTED_CHAPTER_INSERT) })
            assertEquals(changes.distinct(), changes)
        }
        assertEquals("${2 * CHAPTERS}", storedChapters(path))
        assertEquals(listOf("/a|$CHAPTERS", "/b|$CHAPTERS"), query(path, "SELECT series_key, max(position) + 1 FROM imported_chapter c JOIN imported_edition e ON e.edition_id = c.edition_id GROUP BY 1 ORDER BY 1"))
    }

    @Test
    fun aRowThatFailsAfterOthersWereWrittenLeavesNothingAndNoStatementOpen() = libraryTest { path ->
        withLibrary(path) {}
        val before = libraryRows(path)
        for (table in listOf("chapter", "imported_chapter")) for (refusal in listOf("ABORT, 'refused'", "IGNORE")) {
            // The statement has written rows before the one it fails at, in the second title.
            rawExecute(path, "CREATE TRIGGER refuse BEFORE INSERT ON $table WHEN (SELECT count(*) FROM $table) >= ${CHAPTERS + 5} BEGIN SELECT RAISE($refusal); END")
            watching(path) { _, db ->
                if (refusal == "IGNORE") assertFailsWith<IllegalStateException>(table) { db.restoreFresh() } else assertFailsWith<SQLiteException>(table) { db.restoreFresh() }
                assertNull(db.read { it.imports.receipt(attempt().id) }, table)
            }
            assertEquals(before, libraryRows(path), "$refusal $table")
            rawExecute(path, "DROP TRIGGER refuse")
        }
        watching(path) { _, db -> assertEquals(restore.counts, db.restoreFresh().counts) }
        assertEquals("${2 * CHAPTERS}", storedChapters(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun cancellingARestoreThatBeganLosesOnlyTheAnswer() = libraryTest { path ->
        withLibrary(path) {}
        watching(path) { driver, db ->
            // Each execution of the insert steps to its row and then to its end.
            cancelledAt(driver, IMPORTED_CHAPTER_INSERT, steps = 2 * (CHAPTERS + 5)) { db.restoreFresh() }
            assertFalse("ROLLBACK" in driver.prepared)
            val receipt = assertNotNull(db.read { it.imports.receipt(attempt().id) })
            assertEquals(receipt, db.restoreFresh())
        }
        assertEquals("${2 * CHAPTERS}", storedChapters(path))
    }

    private companion object {
        const val CHAPTERS = 25
    }
}
