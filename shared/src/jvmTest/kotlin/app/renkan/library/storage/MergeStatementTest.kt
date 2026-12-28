package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.backup.K
import app.renkan.backup.MergeCheck
import app.renkan.backup.MergeItem
import app.renkan.backup.MergeResult
import app.renkan.backup.R
import app.renkan.backup.ReviewedMerge
import app.renkan.backup.T
import app.renkan.backup.TitleValue
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.consenting
import app.renkan.backup.float
import app.renkan.backup.komikku
import app.renkan.backup.series
import app.renkan.backup.source
import app.renkan.catalog.PackageFormat
import app.renkan.source.SourceFixture.addSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Which statements a merge runs, in what order, and what cancelling its caller does. */
class MergeStatementTest {
    /** Calls [after] when a statement has made a step. */
    private class WatchingDriver : SQLiteDriver {
        val prepared = ArrayList<String>()

        /** Every execution in order, also when one statement runs more than once. Further rows of one execution don't count. */
        val executed = ArrayList<String>()
        var open = 0

        @Volatile var after: (sql: String) -> Unit = {}

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = db.prepare(sql)
                    // Every write of the library settles source connections before its commit.
                    if (!sql.trim().startsWith(SETTLEMENT)) prepared.add(sql.trim())
                    open++
                    return object : SQLiteStatement by statement {
                        private var hasMoreRows = false

                        override fun step(): Boolean {
                            if (!hasMoreRows) executed.add(sql.trim())
                            hasMoreRows = false
                            hasMoreRows = statement.step()
                            after(sql)
                            return hasMoreRows
                        }

                        override fun reset() {
                            hasMoreRows = false
                            statement.reset()
                        }

                        override fun close() {
                            open--
                            statement.close()
                        }
                    }
                }
            }
        }
    }

    private suspend fun watching(path: String, body: suspend (WatchingDriver, LibraryDatabase) -> Unit) {
        val driver = WatchingDriver()
        val db = LibraryDatabase.open(path, driver, PackageFormat.Apk)
        try {
            driver.prepared.clear()
            body(driver, db)
            driver.after = {}
            assertEquals(0, driver.open)
        } finally {
            db.close()
        }
    }

    /** Requires exactly one execution for each of [starts], in that order. */
    private fun assertExecuted(starts: List<String>, executed: List<String>) {
        assertEquals(starts.size, executed.size, "$executed")
        for ((start, sql) in starts.zip(executed)) assertTrue(sql.startsWith(start), "$start in $executed")
    }

    private suspend fun merge(path: String): ReviewedMerge {
        seed(path) { category("K", 1); series(7, "s") { text(4, "A"); chapter("a") { float(9, 1f) }; chapter("b") { float(9, 2f) } } }
        val contents = komikku {
            category("K", 1); category("New", 2); source(7, "Site")
            series(7, "s") { varint(17, 1); varint(17, 2); text(4, "B"); chapter("x"); chapter("a") { float(9, 1f); varint(6, 3); varint(5, 1) }; chapter("b") { float(9, 2f) } }
        }
        return reviewed(path, contents, consenting(T, K, R).change(items = setOf(MergeItem.Title(0, TitleValue.Artist), MergeItem.Bookmark(0, 1))))
    }

    @Test
    fun theReceiptIsLookedForFirstAndIsEnough() = libraryTest { path ->
        val merge = merge(path)
        withLibrary(path) { it.addSource() }
        fun sources() = query(path, "SELECT * FROM source_instance")
        val connected = sources()
        assertEquals(1, connected.size)
        watching(path) { driver, db ->
            val receipt = db.writeMerge(merge, mergedAt)
            assertEquals(connected, sources())
            val first = driver.prepared.toList()
            assertEquals("BEGIN IMMEDIATE", first[0])
            assertTrue("FROM import_receipt r" in first[1], first[1])
            assertEquals("COMMIT", first.last())
            val rows = libraryRows(path)
            val lookup = listOf("SELECT r.attempt_id, ", "SELECT name FROM import_receipt_group ", "SELECT record, outcome, count FROM import_receipt_count ")
            driver.prepared.clear()
            driver.executed.clear()
            assertEquals(receipt, db.writeMerge(merge, mergedAt))
            assertExecuted(listOf("BEGIN IMMEDIATE") + lookup + SETTLEMENT + "COMMIT", driver.executed)
            driver.executed.clear()
            assertEquals(MergeCheck.Applied(receipt), db.checkMerge(merge))
            assertExecuted(listOf("BEGIN DEFERRED") + lookup + "COMMIT", driver.executed)
            assertEquals(connected, sources())
            assertEquals(rows, libraryRows(path))
            assertTrue(driver.prepared.all { it in setOf("BEGIN IMMEDIATE", "BEGIN DEFERRED", "COMMIT") || it.startsWith("SELECT") && "FROM import_receipt" in it }, "${driver.prepared}")
        }
    }

    @Test
    fun aMergeWithoutChangesOnlyReads() = libraryTest { path ->
        seed(path) { series(7, "s") }
        val merge = reviewed(path, komikku { series(7, "s") }, consenting(T))
        watching(path) { driver, db ->
            val bytes = File(path).readBytes()
            assertEquals(MergeCheck.Nothing(MergeResult.Unchanged), db.checkMerge(merge))
            assertEquals("BEGIN DEFERRED" to "COMMIT", driver.prepared.first() to driver.prepared.last())
            assertTrue(driver.prepared.drop(1).dropLast(1).all { it.startsWith("SELECT") }, "${driver.prepared}")
            assertContentEquals(bytes, File(path).readBytes())
        }
    }

    /** Runs [work] and cancels it once a statement with [query] has made a step. */
    private suspend fun <T> cancelledAt(driver: WatchingDriver, query: String, work: suspend () -> T) = coroutineScope {
        lateinit var job: Job
        var isMet = false
        driver.after = { if (query in it && !isMet) { isMet = true; job.cancel() } }
        val working = async(Dispatchers.IO, start = CoroutineStart.LAZY) { work() }
        job = working
        assertFailsWith<CancellationException> { working.await() }
        working.join()
        assertTrue(isMet, query)
        driver.after = {}
    }

    @Test
    fun cancellingAWriteThatBeganLosesOnlyTheAnswer() {
        for (query in listOf("FROM import_receipt r", "p.generation", "INSERT INTO chapter", "COMMIT")) libraryTest { path ->
            val merge = merge(path)
            watching(path) { driver, db ->
                cancelledAt(driver, query) { db.writeMerge(merge, mergedAt) }
                assertFalse("ROLLBACK" in driver.prepared)
                val receipt = assertNotNull(db.read { it.imports.receipt(merge.attempt.id) }, query)
                assertEquals(receipt, db.writeMerge(merge, ImportFixture.at))
            }
        }
    }

    @Test
    fun cancellingACheckStopsItAtTheNextRow() = libraryTest { path ->
        val merge = merge(path)
        watching(path) { driver, db ->
            cancelledAt(driver, "p.generation") { db.checkMerge(merge) }
            assertEquals("ROLLBACK", driver.prepared.last())
            assertTrue("p.generation" in driver.prepared[driver.prepared.size - 2])
            assertEquals(MergeCheck.Ready, db.checkMerge(merge))
        }
    }

    @Test
    fun theDetailsOfOneTitleLookOnlyAtItsOwnSource() = libraryTest { path ->
        seed(path) { for (id in 1L..3L) { series(id, "s") { varint(100, 0); chapter("c") { varint(6, 3) } }; source(id, "Site $id") } }
        val id = EditionId(query(path, "SELECT edition_id FROM imported_edition WHERE source_key = '2'").single())
        watching(path) { driver, db ->
            val details = assertNotNull(db.read { it.display.outsideDetails(id, hiddenCategory = null, page = 0) })
            assertEquals("Site 2", details.title.origin.label)
            val selects = driver.prepared.filter { it.startsWith("SELECT") }
            withRawConnection(path) { raw ->
                for (sql in selects) {
                    val plan = raw.prepare("EXPLAIN QUERY PLAN $sql").use { row -> buildList { while (row.step()) add(row.getText(3)) } }
                    assertFalse(plan.any { it.startsWith("SCAN") }, "$plan for $sql")
                }
            }
        }
    }

    @Test
    fun noStatementOfAMergeOrOfWhatItIsChosenFromWalksATitleTable() = libraryTest { path ->
        val merge = merge(path)
        val statements = LinkedHashSet<String>()
        watching(path) { driver, db ->
            db.writeMerge(merge, mergedAt)
            db.read { it.imports.run { latestReceipt(); collections(5); commits(0, 5); shownTitles(ImportCollectionId("a"), 100) } }
            db.read { it.display.members() }
            assertTrue(driver.executed.any { CHAPTERS_OF_A_TITLE in it })
            statements.addAll(driver.prepared.filter { sql -> listOf("BEGIN", "COMMIT", "ROLLBACK").none(sql::startsWith) })
        }
        // Only these walk a table: short lists, the newest import, rows that were limited before, and the whole library.
        val walks = listOf(
            "category" to "SELECT octet_length(id) + octet_length(name) AS size FROM category LIMIT ?",
            "category" to "SELECT id, name, hidden FROM category ORDER BY rowid",
            "import_commit" to "WHERE r.attempt_id = (SELECT attempt_id FROM import_commit ORDER BY sequence DESC LIMIT 1)",
            "import_collection" to "SELECT id, format FROM import_collection ORDER BY rowid LIMIT ?",
            "(subquery-1)" to "SELECT 1 FROM imported_edition i LEFT JOIN edition_category m ON m.edition_id = i.edition_id WHERE i.collection_id = ? LIMIT ?",
            "src" to "SELECT src.collection_id, src.source_key, src.shown_label FROM imported_source src",
            "e" to "FROM series s JOIN edition e ON e.series_id = s.id LEFT JOIN imported_edition i ON i.edition_id = e.id",
        )
        for ((_, query) in walks) assertEquals(1, statements.count { query in it }, query)
        withRawConnection(path) { db ->
            for (sql in statements) {
                val plan = db.prepare("EXPLAIN QUERY PLAN $sql").use { row -> buildList { while (row.step()) add(row.getText(3)) } }
                if (plan.any { it.startsWith("SCAN") }) println("$sql\n  ${plan.joinToString("\n  ")}\n")
                // Also a statement that may walk one table must not walk another, or the same one twice.
                val walked = plan.filter { it.startsWith("SCAN") && it != "SCAN CONSTANT ROW" }.map { it.split(" ")[1] }
                assertEquals(walks.filter { (_, query) -> query in sql }.map { (table, _) -> table }, walked, "$plan for $sql")
                // SQLite walks a table to build such an index.
                assertFalse(plan.any { "AUTOMATIC" in it }, "$plan for $sql")
                if (CHAPTERS_OF_A_TITLE in sql) assertTrue(plan.any { it.startsWith("SEARCH i USING") && it.endsWith("(edition_id=?)") }, "$plan for $sql")
                // A change must find its row by a key.
                if (sql.startsWith("UPDATE") || sql.startsWith("DELETE")) assertFalse(plan.any { it.startsWith("SCAN") }, "$plan for $sql")
                if ("import_commit" in sql) assertFalse(plan.any { "TEMP B-TREE" in it }, "$plan for $sql")
            }
        }
        assertTrue(statements.count { it.startsWith("UPDATE") } >= 5)
    }

    private companion object {
        const val SETTLEMENT = "UPDATE source_instance AS i SET"
        const val CHAPTERS_OF_A_TITLE = "i.generation, p.generation, "
    }
}
