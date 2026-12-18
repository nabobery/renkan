package app.renkan.capacity

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * Wraps the bundled driver and times the one transaction that writes an import. It begins with the write
 * transaction's `BEGIN IMMEDIATE`, for a restore and for a merge alike, and ends when its commit returns.
 * Only the first of the run's immediate transactions is the import's, so a save asked for during its write
 * and a category removed after it are not counted as one.
 */
class TimingDriver : SQLiteDriver {

    /** Runs once, inside the import's write transaction, after it has begun. */
    @Volatile
    var onWriteBegun: () -> Unit = {}

    /** Keeps the file as large as it was at the first series, so that the write fails as a full disk does. */
    @Volatile
    var capPagesAfterFirstSeriesInsert = false

    @Volatile
    var writeCount = 0
        private set

    /** Whether the page cap was reached, which is the refusal the rollback run expects. */
    @Volatile
    var pageCapReached = false
        private set

    /** Whether the file was kept from growing at the first series, which is what makes the write fail. */
    @Volatile
    var capApplied = false
        private set

    @Volatile
    private var begunNanos = 0L

    @Volatile
    private var endedNanos = 0L

    /** How long the import's write transaction took, or null when there was none. */
    val writeMillis: Long? get() = endedNanos.takeIf { it > begunNanos }?.let { (it - begunNanos) / 1_000_000 }

    /** When the write's transaction began, and when its commit returned, or 0 before each happened. */
    val writeBeginNanos: Long get() = begunNanos

    val writeEndNanos: Long get() = endedNanos

    private var writing = false
    private var isImmediate = false
    private var capped = false

    fun reset() {
        writeCount = 0
        begunNanos = 0
        endedNanos = 0
        writing = false
        capped = false
        capApplied = false
        pageCapReached = false
    }

    override fun open(fileName: String): SQLiteConnection {
        val db = BundledSQLiteDriver().open(fileName)
        return object : SQLiteConnection by db {
            override fun prepare(sql: String): SQLiteStatement {
                if (sql.startsWith("BEGIN")) {
                    isImmediate = sql == "BEGIN IMMEDIATE"
                }
                if (isImmediate && !writing && writeCount == 0) begin()
                if (writing && !capped && capPagesAfterFirstSeriesInsert && sql.startsWith("INSERT INTO series ")) applyCap(db)
                if (sql == "ROLLBACK" && writing) {
                    writing = false
                    endedNanos = System.nanoTime()
                }
                val statement = db.prepare(sql)
                return when {
                    !writing -> statement
                    sql == "COMMIT" -> object : SQLiteStatement by statement {
                        override fun step(): Boolean = stepOrFail(statement)
                    }
                    capped -> object : SQLiteStatement by statement {
                        override fun step(): Boolean = stepWhileCapped(statement)
                    }
                    else -> statement
                }
            }
        }
    }

    /** Keeps the file as large as it is, so that the statement it is about to run cannot fit its row. */
    private fun applyCap(db: SQLiteConnection) {
        capped = true
        capApplied = true
        val pages = db.long("PRAGMA page_count")
        check(db.long("PRAGMA max_page_count = $pages") == pages)
    }

    private fun stepWhileCapped(statement: SQLiteStatement): Boolean = try {
        statement.step()
    } catch (failure: Throwable) {
        pageCapReached = true
        throw failure
    }

    private fun begin() {
        writing = true
        writeCount++
        begunNanos = System.nanoTime()
        onWriteBegun()
    }

    private fun stepOrFail(statement: SQLiteStatement): Boolean = try {
        statement.step().also {
            writing = false
            endedNanos = System.nanoTime()
        }
    } catch (failure: Throwable) {
        if (capPagesAfterFirstSeriesInsert && failure.message.orEmpty().contains("full", ignoreCase = true)) pageCapReached = true
        throw failure
    }

    private fun SQLiteConnection.long(sql: String): Long = prepare(sql).use { statement ->
        if (!statement.step()) error("No row from $sql")
        statement.getLong(0)
    }
}
