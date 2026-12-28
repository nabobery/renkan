package app.renkan.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.library.storage.useThenClose
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class CollectionDirectoryTest {
    /** Records the transactions, and the pages of imports with where each starts and how long it may be. */
    private class PagingDriver : SQLiteDriver {
        val transactions = ArrayList<String>()
        val pages = ArrayList<Pair<Long, Long>>()
        @Volatile var onPage: () -> Unit = {}

        fun forget() {
            transactions.clear()
            pages.clear()
        }

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    if (sql.startsWith("BEGIN")) transactions.add(sql)
                    val statement = db.prepare(sql)
                    if ("FROM import_commit o" !in sql || "o.sequence > ?" !in sql) return statement
                    return object : SQLiteStatement by statement {
                        private val bound = LongArray(2)

                        override fun bindLong(index: Int, value: Long) {
                            bound[index - 1] = value
                            if (index == 2) {
                                pages.add(bound[0] to bound[1])
                                onPage()
                            }
                            statement.bindLong(index, value)
                        }
                    }
                }
            }
        }
    }

    private fun collections(ids: Iterable<String>) = "INSERT INTO import_collection VALUES " + ids.joinToString { "('$it', 'android')" }

    /** Imports [first] to [last] into [collection], at times that run backwards. */
    private fun imports(collection: String, first: Int, last: Int) = arrayOf(
        "WITH RECURSIVE n (i) AS (SELECT $first UNION ALL SELECT i + 1 FROM n WHERE i < $last) " +
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) SELECT 'r' || i, '$collection', '${"a".repeat(64)}', 1, 100000 - i FROM n",
        "WITH RECURSIVE n (i) AS (SELECT $first UNION ALL SELECT i + 1 FROM n WHERE i < $last) INSERT INTO import_commit SELECT i, 'r' || i FROM n",
    )

    private fun directoryTest(vararg rows: String, body: suspend (path: String, db: LibraryDatabase, driver: PagingDriver) -> Unit) = libraryTest { path ->
        LibraryDatabase.open(path, PackageFormat.Apk).close()
        rawExecute(path, *rows)
        val driver = PagingDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            driver.forget()
            withTimeout(20_000) { body(path, db, driver) }
        }
    }

    private fun FoundCollections.numbers() = listed.map { it.number to it.id.value }

    @Test
    fun oneCollectionWithManyImportsTakesOnePage() = directoryTest(collections(listOf("a")), *imports("a", 1, 10_000)) { _, db, driver ->
        val found = CollectionDirectory(db).find()
        assertEquals(listOf(1 to "a"), found.numbers())
        assertEquals(99_999, found.listed.single().since.toEpochMilliseconds())
        assertEquals(Triple(0, false, false), Triple(found.unseen, found.canLookFurther, found.isTooMany))
        assertEquals(listOf(0L to 256L), driver.pages)
        assertEquals(List(2) { "BEGIN DEFERRED" }, driver.transactions)
    }

    @Test
    fun numbersFollowTheOrderOfFirstImportsAndNotTheClockOrTheTable() = directoryTest(
        collections(listOf("late", "early")), *imports("early", 1, 599), *imports("late", 600, 600), *imports("early", 601, 700),
    ) { path, db, driver ->
        val directory = CollectionDirectory(db)
        assertEquals(listOf(1 to "early", 2 to "late"), directory.find().numbers())
        assertEquals(listOf(0L to 256L, 256L to 256L, 512L to 256L), driver.pages)
        driver.forget()
        assertEquals(listOf(1 to "early", 2 to "late"), directory.find().numbers())
        assertEquals(emptyList(), driver.pages)
        assertEquals(1, driver.transactions.size)
        rawExecute(path, collections(listOf("new")), *imports("early", 701, 720), *imports("new", 721, 721))
        assertEquals(listOf(1 to "early", 2 to "late", 3 to "new"), directory.find().numbers())
        assertEquals(700L, driver.pages.single().first)
        assertEquals(listOf(1 to "early", 2 to "late", 3 to "new"), CollectionDirectory(db).find().numbers())
    }

    @Test
    fun oneVisitReadsSoManyPagesAndTheNextOneContinues() = directoryTest(
        collections(listOf("a", "far")), *imports("a", 1, 40 * 256 + 5), *imports("far", 40 * 256 + 6, 40 * 256 + 6),
    ) { _, db, driver ->
        val directory = CollectionDirectory(db)
        val first = directory.find()
        assertEquals(listOf(1 to "a"), first.numbers())
        assertEquals(1 to true, first.unseen to first.canLookFurther)
        assertEquals((0 until 40).map { it * 256L to 256L }, driver.pages)
        driver.forget()
        val second = directory.find()
        assertEquals(listOf(1 to "a", 2 to "far"), second.numbers())
        assertEquals(0 to false, second.unseen to second.canLookFurther)
        assertEquals(listOf(40L * 256), driver.pages.map { it.first })
    }

    @Test
    fun aCollectionWithoutAnImportIsNotLookedForBeyondTheEnd() = directoryTest(collections(listOf("a", "odd")), *imports("a", 1, 3)) { _, db, driver ->
        val found = CollectionDirectory(db).find()
        assertEquals(listOf(1 to "a"), found.numbers())
        assertEquals(1 to false, found.unseen to found.canLookFurther)
        assertEquals(1, driver.pages.size)
    }

    @Test
    fun aFailedPageIsReadAgainAndNothingIsSkipped() = directoryTest(collections(listOf("a", "b")), *imports("a", 1, 300), *imports("b", 301, 301)) { _, db, driver ->
        val directory = CollectionDirectory(db)
        driver.onPage = { if (driver.pages.size == 2) throw IOException() }
        assertFailsWith<IOException> { directory.find() }
        driver.forget()
        driver.onPage = {}
        assertEquals(listOf(1 to "a", 2 to "b"), directory.find().numbers())
        assertEquals(listOf(256L), driver.pages.map { it.first })
    }

    @Test
    fun aSaveThatWaitsForAPageGoesBeforeTheNextOne() = directoryTest(collections(listOf("a", "b")), *imports("a", 1, 600), *imports("b", 601, 601)) { _, db, driver ->
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            driver.onPage = {
                if (driver.pages.size == 1) {
                    entered.complete(Unit)
                    check(release.await(10, SECONDS))
                }
            }
            val finding = async(Dispatchers.IO) { CollectionDirectory(db).find() }
            entered.await()
            val asked = CompletableDeferred<Unit>()
            val save = launch(start = CoroutineStart.UNDISPATCHED) {
                asked.complete(Unit)
                db.write { it.createCategory("Saved") }
            }
            asked.await()
            release.countDown()
            save.join()
            assertEquals(2, finding.await().listed.size)
            assertEquals(listOf("BEGIN DEFERRED", "BEGIN DEFERRED", "BEGIN IMMEDIATE", "BEGIN DEFERRED", "BEGIN DEFERRED"), driver.transactions)
        }
    }

    @Test
    fun cancellingBetweenPagesReadsNoMoreAndKeepsWhatWasFinished() = directoryTest(collections(listOf("a", "b")), *imports("a", 1, 600), *imports("b", 601, 601)) { _, db, driver ->
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            driver.onPage = {
                if (driver.pages.size == 2) {
                    entered.complete(Unit)
                    check(release.await(10, SECONDS))
                }
            }
            val directory = CollectionDirectory(db)
            val finding = launch(Dispatchers.IO) { directory.find() }
            entered.await()
            finding.cancel()
            release.countDown()
            finding.cancelAndJoin()
            assertEquals(2, driver.pages.size)
            driver.forget()
            driver.onPage = {}
            assertEquals(2, directory.find().listed.size)
            assertTrue(driver.pages.first().first in listOf(256L, 512L))
        }
    }

    @Test
    fun moreCollectionsThanCanBeListedOfferNone() {
        for (count in listOf(1_000, 1_001)) directoryTest(
            collections((1..count).map { "c$it" }),
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) SELECT 'r' || rowid, id, '${"a".repeat(64)}', 1, 1 FROM import_collection",
            "INSERT INTO import_commit SELECT rowid, 'r' || rowid FROM import_collection",
        ) { _, db, driver ->
            val found = CollectionDirectory(db).find()
            assertEquals(count > 1_000, found.isTooMany)
            assertEquals(if (found.isTooMany) 0 else 1_000, found.listed.size)
            assertFalse(found.canLookFurther)
            assertEquals(if (found.isTooMany) 0 else 4, driver.pages.size)
        }
    }

    @Test
    fun titlesAreCountedInOneTransactionEachAndWithinALimit() = libraryTest { path ->
        seed(path) { category("Secret", 1) { varint(900, 1) }; series(7, "a"); series(7, "b"); series(7, "c") { varint(17, 1) } }
        val driver = PagingDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            driver.forget()
            assertEquals(2, CollectionDirectory(db, countedRows = 3).shownTitles(someCollection))
            assertEquals(1, driver.transactions.size)
            assertNull(CollectionDirectory(db, countedRows = 2).shownTitles(someCollection))
        }
    }
}
