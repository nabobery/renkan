package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.backup.ANDROID_RESTORE_VERSION
import app.renkan.backup.BackupContents
import app.renkan.backup.BackupLimits
import app.renkan.backup.IncomingRecords
import app.renkan.backup.MergeChoices
import app.renkan.backup.MergeComparison
import app.renkan.backup.MergeDestination
import app.renkan.backup.MergePlan
import app.renkan.backup.MergeScope
import app.renkan.backup.PreviewSelection
import app.renkan.backup.SupportedGroups
import app.renkan.backup.amplyLimited
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.chapterOffers
import app.renkan.backup.compareDestination
import app.renkan.backup.consenting
import app.renkan.backup.freshRestoreOf
import app.renkan.backup.generatedSearch
import app.renkan.backup.groupsOf
import app.renkan.backup.importGroups
import app.renkan.backup.into
import app.renkan.backup.komikku
import app.renkan.backup.maskOrder
import app.renkan.backup.mergePreviewOf
import app.renkan.backup.previewOf
import app.renkan.backup.separately
import app.renkan.backup.series
import app.renkan.backup.someCollection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

class MergeReadBoundaryTest {
    /** Records what reaches SQLite once the library is open. */
    private class CountingDriver : SQLiteDriver {
        val prepared = ArrayList<String>()
        var open = 0
        var runs = 0
        var longestText = 0

        @Volatile var onRow: (sql: String) -> Unit = {}

        fun forget() {
            prepared.clear()
            runs = 0
            longestText = 0
        }

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = db.prepare(sql)
                    prepared.add(sql.trim())
                    open++
                    return object : SQLiteStatement by statement {
                        private var isRunning = false

                        override fun step(): Boolean {
                            if (!isRunning) runs++
                            isRunning = true
                            return statement.step().also { if (it) onRow(sql) }
                        }

                        override fun reset() {
                            isRunning = false
                            statement.reset()
                        }

                        override fun getText(index: Int): String = statement.getText(index).also { longestText = maxOf(longestText, it.length) }

                        override fun close() {
                            open--
                            statement.close()
                        }
                    }
                }
            }
        }
    }

    private suspend fun file(titles: Int) = komikku {
        category("K", 1)
        for (t in 0 until titles) series(7, "t$t") { varint(17, 1); text(6, "x".repeat(5000)); for (c in 0 until 3) chapter("c$c") { varint(6, 3) } }
        generatedSearch(7)
    }

    private suspend fun seed(path: String, contents: BackupContents) {
        val shown = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        val attempt = ImportFixture.attempt(collection = someCollection, adapterVersion = ANDROID_RESTORE_VERSION, groups = shown.importGroups())
        val restore = freshRestoreOf(contents, shown, BackupLimits())
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
    }

    private suspend fun counted(path: String, body: suspend (CountingDriver, LibraryDatabase) -> Unit) {
        val driver = CountingDriver()
        LibraryDatabase.open(path, driver).useThenClose { db ->
            assertEquals(0, driver.open)
            driver.forget()
            body(driver, db)
        }
        assertEquals(0, driver.open)
    }

    private val CountingDriver.selects get() = prepared.filter { it != "BEGIN DEFERRED" && it != "COMMIT" && it != "ROLLBACK" }

    @Test
    fun oneTransactionOfSelectsServesEveryChoiceAndPage() {
        val costs = listOf(1, 60).map { titles ->
            var cost = Triple(0, 0, 0)
            libraryTest { path ->
                val contents = file(titles)
                seed(path, contents)
                counted(path) { driver, db ->
                    val facts = assertIs<MergeComparison.Ready>(compareDestination(contents, into(), db, amplyLimited)).facts
                    assertEquals("BEGIN DEFERRED" to "COMMIT", driver.prepared.first() to driver.prepared.last())
                    assertEquals(driver.selects.size + 2, driver.prepared.size)
                    assertTrue(driver.selects.all { it.startsWith("SELECT") }, "${driver.selects}")
                    assertEquals(driver.selects.distinct().size, driver.selects.size, "a statement was prepared twice")
                    assertEquals(0, driver.open)
                    cost = Triple(titles, driver.selects.size, driver.runs - 2)
                    driver.forget()
                    for (mask in 0 until 32) {
                        val plan = MergePlan(facts, consenting(*groupsOf(mask, maskOrder).toTypedArray()))
                        for (page in 0..1) mergePreviewOf(plan, page)
                        chapterOffers(plan, 0, 0)
                        plan.basis
                    }
                    assertEquals(0, driver.runs)
                }
            }
            cost
        }
        val (one, many) = costs
        println("titles, statements, queries: $costs")
        assertEquals(one.second, many.second)
        assertEquals(0, (many.third - one.third) % 59)
        assertEquals(13, (many.third - one.third) / 59)
    }

    @Test
    fun noQueryOfATitleWalksAWholeTable() = libraryTest { path ->
        val contents = file(1)
        seed(path, contents)
        val queries = LinkedHashSet<String>()
        for (scope in listOf(into(), separately)) counted(path) { driver, db ->
            assertIs<MergeComparison.Ready>(compareDestination(contents, scope, db, amplyLimited))
            queries.addAll(driver.selects)
        }
        withRawConnection(path) { db ->
            // Rows of these are counted first, with a limit, whatever they belong to.
            val counted = setOf("category", "imported_category", "imported_saved_search", "import_collection", "edition_category", "o", "(subquery-1)", "CONSTANT")
            for (sql in queries) {
                val plan = db.prepare("EXPLAIN QUERY PLAN $sql").use { row -> buildList { while (row.step()) add(row.getText(3)) } }
                println("$sql\n  ${plan.joinToString("\n  ")}\n")
                for (step in plan.filter { it.startsWith("SCAN") }) assertTrue(step.split(" ")[1] in counted, "$step in $sql")
                assertFalse(plan.any { "TEMP B-TREE" in it || "AUTOMATIC" in it }, "$plan")
            }
        }
    }

    @Test
    fun aRefusedTitleIsNeverCopiedAndLeavesNothingOpen() = libraryTest { path ->
        val contents = file(1)
        seed(path, contents)
        counted(path) { driver, db ->
            assertEquals(MergeComparison.Refused.TooLarge, compareDestination(contents, into(), db, amplyLimited.copy(maxTitleBytes = 4999)))
            assertEquals("ROLLBACK", driver.prepared.last())
            assertEquals(0, driver.open)
            assertTrue(driver.longestText < 100, "${driver.longestText}")
            assertEquals(1, db.read { it.categories().size })
            assertIs<MergeComparison.Ready>(compareDestination(contents, into(), db, amplyLimited))
            assertTrue(driver.longestText >= 5000)
        }
    }

    @Test
    fun aProblemInTheComparisonRollsBackAndClosesItsStatements() = libraryTest { path ->
        seed(path, file(2))
        counted(path) { driver, db ->
            assertFailsWith<IllegalStateException> {
                db.readMerge(amplyLimited) { library, _ ->
                    library.title(someCollection, "7", "t0")
                    error("stop")
                }
            }
            assertEquals("ROLLBACK", driver.prepared.last())
            assertEquals(0, driver.open)
            lateinit var kept: StoredLibrary
            db.readMerge(amplyLimited) { library, _ -> kept = library }
            assertFailsWith<IllegalStateException> { kept.categories() }
            assertEquals(0, driver.open)
        }
    }

    @Test
    fun cancellingStopsAtTheNextRowAndLetsTheWaitingSaveThrough() = libraryTest { path ->
        val contents = file(3)
        seed(path, contents)
        counted(path) { driver, db ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var rows = 0
            driver.onRow = { sql ->
                if ("p.generation" in sql && ++rows == 2) {
                    entered.countDown()
                    check(release.await(TIMEOUT_SECONDS, SECONDS)) { "The test did not release the read." }
                }
            }
            withTimeout(TIMEOUT_SECONDS.seconds) {
                coroutineScope {
                    val comparing = async(Dispatchers.IO) { compareDestination(contents, into(), db, amplyLimited) }
                    try {
                        assertTrue(entered.await(TIMEOUT_SECONDS, SECONDS), "The read did not start.")
                        val saving = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { db.write { it.createCategory("Saved") } }
                        assertFalse(saving.isCompleted)
                        comparing.cancel()
                        release.countDown()
                        comparing.cancelAndJoin()
                        assertFailsWith<CancellationException> { comparing.await() }
                        saving.await()
                    } finally {
                        release.countDown()
                    }
                }
            }
            assertEquals(2, rows)
            assertEquals(1, driver.prepared.count { it == "ROLLBACK" })
            assertEquals(0, driver.open)
            assertEquals(listOf("K", "Saved"), db.read { reader -> reader.categories().map { it.name } })
        }
    }

    @Test
    fun anotherConnectionCannotChangeWhatOneComparisonSees() = libraryTest { path ->
        val contents = file(3)
        seed(path, contents)
        counted(path) { driver, db ->
            var refusals = 0
            driver.onRow = { sql ->
                if ("p.generation" in sql) withRawConnection(path) { other ->
                    assertFailsWith<SQLiteException> { other.execSQL("UPDATE imported_chapter SET last_page = 9") }
                    refusals++
                }
            }
            suspend fun basis() = MergePlan(assertIs<MergeComparison.Ready>(compareDestination(contents, into(), db, amplyLimited)).facts, MergeChoices(SupportedGroups)).basis
            val during = basis()
            assertEquals(9, refusals)
            driver.onRow = {}
            assertEquals(during, basis())
            rawExecute(path, "UPDATE imported_chapter SET last_page = 9")
            assertTrue(during != basis())
        }
    }

    @Test
    fun theWritersOwnTransactionCanCompareAgain() = libraryTest { path ->
        val contents = file(2)
        seed(path, contents)
        counted(path) { driver, db ->
            val scope: MergeScope = into()
            val incoming = IncomingRecords(contents, scope) {}
            val before = assertIs<IncomingRecords.Read>(db.readMerge(amplyLimited, incoming::read))
            driver.forget()
            val again = db.write { writer ->
                val budget = MergeBudget(amplyLimited) {}
                (writer as SqlLibraryReader).merges(budget).use { incoming.read(it, budget) }
            }
            assertEquals(before.titles, assertIs<IncomingRecords.Read>(again).titles)
            assertEquals(listOf("BEGIN IMMEDIATE"), driver.prepared.filter { it.startsWith("BEGIN") })
        }
    }

    @Test
    fun longIdsAndFormatsAreMeasuredBeforeTheyAreCopied() = libraryTest { path ->
        val contents = file(1)
        seed(path, contents)
        val long = "i".repeat(4096)
        rawExecute(path, "INSERT INTO category VALUES ('$long', 'Y', 0)", "INSERT INTO import_collection VALUES ('b', '$long')")
        counted(path) { driver, db ->
            assertEquals(MergeComparison.Refused.TooLarge, compareDestination(contents, into(), db, amplyLimited.copy(maxTextBytes = 1000)))
            val there = into().copy(destination = MergeDestination.Existing(ImportCollectionId("b")))
            assertEquals(MergeComparison.Refused.OtherFormat, compareDestination(contents, there, db, amplyLimited))
            assertTrue(driver.longestText < 1000, "${driver.longestText}")
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
