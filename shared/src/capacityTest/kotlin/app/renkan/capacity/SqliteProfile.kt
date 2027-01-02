package app.renkan.capacity

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement

/** Sample synchronously on the library connection. CACHE_USED has no SQLite high-water mark. */
internal class CacheSamples {
    var count = 0
    var maxBytes = 0L
    private var statements = 0

    fun before(db: SQLiteConnection, sql: String) {
        if (sql != "COMMIT" && statements++ % 512 != 0) return
        db.prepare("SELECT renkan_cache_bytes()").use {
            check(it.step())
            val bytes = it.getLong(0)
            check(bytes > 0)
            maxBytes = maxOf(maxBytes, bytes)
            count++
        }
    }
}

internal class StatementTimes {
    var prepares = 0
    var steps = 0
    var prepareNanos = 0L
    var stepNanos = 0L

    fun prepare(db: SQLiteConnection, sql: String): SQLiteStatement {
        val start = System.nanoTime()
        val statement = db.prepare(sql)
        prepareNanos += System.nanoTime() - start
        prepares++
        return object : SQLiteStatement by statement {
            override fun step(): Boolean {
                val start = System.nanoTime()
                val row = statement.step()
                stepNanos += System.nanoTime() - start
                steps++
                return row
            }
        }
    }
}

/** One committed import and the first subsequent read of LibraryDisplay.members on its connection. */
internal class SqliteProfile {
    val write = CacheSamples()
    val listing = CacheSamples()
    val statements = linkedMapOf<String, StatementTimes>()
    var beginNanos = 0L
    var commitNanos = 0L
    var otherNanos = 0L
    private var readingMembers = false
    private var abandoned = false
    var complete = false
        private set

    fun prepareWrite(db: SQLiteConnection, sql: String): SQLiteStatement {
        write.before(db, sql)
        if (sql == "COMMIT") return db.prepare(sql)
        val name = when {
            sql.startsWith("INSERT INTO chapter ") -> "chapter"
            "INSERT INTO imported_chapter (" in sql -> "importedChapter"
            else -> "remaining"
        }
        return statements.getOrPut(name, ::StatementTimes).prepare(db, sql)
    }

    fun committed(elapsed: Long, commit: Long) {
        commitNanos = commit
        otherNanos = elapsed - beginNanos - commit - statements.values.sumOf { it.prepareNanos + it.stepNanos }
    }

    fun prepareListing(db: SQLiteConnection, sql: String): SQLiteStatement? {
        if (complete || abandoned) return null
        if ("ORDER BY s.rowid, e.rowid" in sql) readingMembers = true
        if (!readingMembers) return null
        if (sql == "ROLLBACK" || sql.startsWith("BEGIN")) {
            abandoned = true
            return null
        }
        listing.before(db, sql)
        if (sql != "COMMIT") return null
        val statement = db.prepare(sql)
        return object : SQLiteStatement by statement {
            override fun step(): Boolean = statement.step().also { complete = true }
        }
    }
}
