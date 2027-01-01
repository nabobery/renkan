package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.PackageFormat
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Every write of the library settles source connections before its commit. */
internal const val SETTLEMENT = "UPDATE source_instance AS i SET"

internal const val CHAPTER_INSERT = "INSERT INTO chapter "

internal const val IMPORTED_CHAPTER_INSERT = "INSERT INTO imported_chapter ("

/** Calls [after] when a statement has made a step. */
internal class WatchingDriver : SQLiteDriver {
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

internal suspend fun watching(path: String, body: suspend (WatchingDriver, LibraryDatabase) -> Unit) {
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

/** Runs [work] and cancels it once statements with [query] have made [steps] steps. */
internal suspend fun <T> cancelledAt(driver: WatchingDriver, query: String, steps: Int = 1, work: suspend () -> T) = coroutineScope {
    lateinit var job: Job
    var stepped = 0
    driver.after = { if (query in it && ++stepped == steps) job.cancel() }
    val working = async(Dispatchers.IO, start = CoroutineStart.LAZY) { work() }
    job = working
    assertFailsWith<CancellationException> { working.await() }
    working.join()
    assertTrue(stepped >= steps, query)
    driver.after = {}
}
