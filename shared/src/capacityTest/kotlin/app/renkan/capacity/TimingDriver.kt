package app.renkan.capacity

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * Wraps the bundled driver and times the one transaction that writes an import. It begins with the write
 * transaction's `BEGIN IMMEDIATE`, for a restore and for a merge alike, and ends when its commit returns.
 * Only the first of the run's immediate transactions is the import's, so a save asked for during its write
 * and a category removed after it are not counted as one.
 */
internal class TimingDriver(private val extension: String? = null) : SQLiteDriver {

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
    private var capped = false

    @Volatile
    private var profile: SqliteProfile? = null

    fun reset(profile: SqliteProfile? = null) {
        this.profile = profile
        writeCount = 0
        begunNanos = 0
        endedNanos = 0
        writing = false
        capped = false
        capApplied = false
        pageCapReached = false
    }

    override fun open(fileName: String): SQLiteConnection {
        val db = BundledSQLiteDriver().apply { extension?.let { addExtension(it) } }.open(fileName)
        return object : SQLiteConnection by db {
            private var listingProfile: SqliteProfile? = null

            override fun prepare(sql: String): SQLiteStatement {
                if (writing && !capped && capPagesAfterFirstSeriesInsert && sql.startsWith("INSERT INTO series ")) applyCap(db)
                if (sql == "ROLLBACK" && writing) {
                    writing = false
                    endedNanos = System.nanoTime()
                }
                val statement = try {
                    when {
                        writing -> profile?.prepareWrite(db, sql)
                        else -> listingProfile?.prepareListing(db, sql)
                    } ?: db.prepare(sql)
                } catch (failure: Throwable) {
                    recordFailure(failure)
                    throw failure
                }
                return when {
                    sql == "BEGIN IMMEDIATE" && !writing && writeCount == 0 -> object : SQLiteStatement by statement {
                        override fun step(): Boolean {
                            val started = System.nanoTime()
                            return statement.step().also { begin(started) }
                        }
                    }
                    !writing -> statement
                    sql == "COMMIT" -> object : SQLiteStatement by statement {
                        override fun step(): Boolean = stepOrFail(statement).also { listingProfile = profile }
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
        recordFailure(failure)
        throw failure
    }

    private fun begin(started: Long) {
        profile?.beginNanos = System.nanoTime() - started
        writing = true
        writeCount++
        begunNanos = started
        onWriteBegun()
    }

    private fun stepOrFail(statement: SQLiteStatement): Boolean = try {
        val start = if (profile != null) System.nanoTime() else 0L
        statement.step().also {
            writing = false
            endedNanos = System.nanoTime()
            profile?.committed(endedNanos - begunNanos, endedNanos - start)
        }
    } catch (failure: Throwable) {
        recordFailure(failure)
        throw failure
    }

    private fun recordFailure(failure: Throwable) {
        if (capped && failure is SQLiteException &&
            failure.message.orEmpty().startsWith("Error code: 13,")
        ) pageCapReached = true
    }

    private fun SQLiteConnection.long(sql: String): Long = prepare(sql).use { statement ->
        if (!statement.step()) error("No row from $sql")
        statement.getLong(0)
    }
}
