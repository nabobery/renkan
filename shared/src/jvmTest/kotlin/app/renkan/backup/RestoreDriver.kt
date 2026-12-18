package app.renkan.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.library.storage.long
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred

internal class RestoreDriver : SQLiteDriver {
    @Volatile var beforeBegin: () -> Unit = {}
    @Volatile var beforeReceipt: () -> Unit = {}
    @Volatile var beforeCommit: () -> Unit = {}
    @Volatile var afterCommit: () -> Unit = {}
    @Volatile var beforeListing: () -> Unit = {}
    @Volatile var beforeClose: () -> Unit = {}
    @Volatile var beforeCollections: () -> Unit = {}
    @Volatile var beforeShownTitles: () -> Unit = {}
    @Volatile var changeTime = false
    @Volatile var refuseRollback = false
    @Volatile var refuseReceipt = false
    @Volatile var writes = 0
    @Volatile var limitSeriesInsert: CompletableDeferred<SQLiteException>? = null

    /** Also counts a merge as a write. It starts with the look for its receipt, since it needn't add a collection. */
    @Volatile var seesMerges = false
    private var writing = false
    private var isImmediate = false

    override fun open(fileName: String): SQLiteConnection {
        val db = BundledSQLiteDriver().open(fileName)
        return object : SQLiteConnection by db {
            override fun close() {
                beforeClose()
                db.close()
            }

            override fun prepare(sql: String): SQLiteStatement {
                if (sql.startsWith("BEGIN")) {
                    beforeBegin()
                    isImmediate = sql == "BEGIN IMMEDIATE"
                }
                if (seesMerges && isImmediate && !writing && sql.contains("FROM import_receipt r")) {
                    writing = true
                    writes++
                }
                if (writing && changeTime && sql.contains("FROM import_receipt r")) {
                    db.prepare("UPDATE import_receipt SET applied_at = applied_at + 1").use { it.step() }
                }
                if (sql.contains("FROM import_receipt r")) {
                    beforeReceipt()
                    if (refuseReceipt) throw IOException()
                }
                if (sql.contains("FROM series s JOIN edition e")) beforeListing()
                if (sql.contains("FROM import_collection ORDER BY rowid")) beforeCollections()
                if (sql.contains("FROM imported_edition i LEFT JOIN edition_category m")) beforeShownTitles()
                if (!writing && sql.startsWith("INSERT INTO import_collection")) {
                    writing = true
                    writes++
                }
                val failure = limitSeriesInsert
                if (writing && failure != null && sql.startsWith("INSERT INTO series ")) {
                    check(db.long("SELECT count(*) FROM import_collection") == 1L)
                    val pages = db.long("PRAGMA page_count")
                    check(db.long("PRAGMA max_page_count = $pages") == pages)
                    val statement = db.prepare(sql)
                    return object : SQLiteStatement by statement {
                        override fun step(): Boolean = try {
                            statement.step()
                        } catch (error: SQLiteException) {
                            failure.complete(error)
                            throw error
                        }
                    }
                }
                if (sql == "ROLLBACK" && writing) {
                    if (refuseRollback) throw IOException()
                    writing = false
                }
                if (!writing || sql != "COMMIT") return db.prepare(sql)
                beforeCommit()
                val statement = db.prepare(sql)
                return object : SQLiteStatement by statement {
                    override fun step(): Boolean = statement.step().also {
                        writing = false
                        afterCommit()
                    }
                }
            }
        }
    }
}
