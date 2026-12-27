package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.catalog.PackageFormat
import kotlinx.coroutines.runBlocking

/** Creates a new empty directory and returns its path. */
expect fun createTemporaryDirectory(): String

expect fun deleteRecursively(path: String)

/** Runs [body] with the path of a library file in a new directory, then deletes the directory. */
fun libraryTest(body: suspend (path: String) -> Unit) {
    val directory = createTemporaryDirectory()
    try {
        runBlocking { body("$directory/library.db") }
    } finally {
        deleteRecursively(directory)
    }
}

suspend fun <T> LibraryDatabase.useThenClose(block: suspend (LibraryDatabase) -> T): T =
    try {
        block(this)
    } finally {
        close()
    }

suspend fun <T> withLibrary(path: String, block: suspend (LibraryDatabase) -> T): T =
    LibraryDatabase.open(path, PackageFormat.Apk).useThenClose(block)

/** Every row the reader returns, including identities, in a form tests compare exactly. */
suspend fun LibraryDatabase.contents(): List<String> = read { it.describe(withIds = true) }

/** Like [contents] without identities, to compare with what an import should produce. */
suspend fun LibraryDatabase.shape(): List<String> = read { it.describe(withIds = false) }

fun LibraryReader.describe(withIds: Boolean): List<String> {
    val reader = this
    fun id(value: String) = if (withIds) " $value" else ""
    return buildList {
        for (series in reader.series()) {
            val source = series.source?.let { "${it.sourceId}|${it.seriesKey}" }
            add("series${id(series.id.value)} title=${series.title} source=$source")
            for (edition in reader.editions(series.id)) {
                add("  edition${id(edition.id.value)} name=${edition.name}")
                for (chapter in reader.chapters(edition.id)) {
                    add("    chapter${id(chapter.id.value)} number=${chapter.number} translation=${chapter.translation}")
                    for (revision in reader.manifestRevisions(chapter.id)) {
                        add("      revision${id(revision.id.value)} ${revision.revision} date=${revision.publicationDate}")
                        revision.pages.forEach {
                            add(
                                "        page${id(it.id.value)} ${it.ordinal} ${it.entryName} " +
                                    "source=${it.sourceOrdinal} sha256=${it.contentSha256} failure=${it.failure}",
                            )
                        }
                    }
                }
            }
        }
        for (binding in reader.localFileBindings()) {
            val target = if (withIds) {
                " edition=${binding.editionId?.value} chapter=${binding.chapterId?.value}"
            } else {
                if (binding.editionId != null) " edition" else " chapter"
            }
            add("binding${id(binding.id.value)} ${binding.accessReference}$target modified=${binding.fileModifiedAt}")
        }
    }
}

data class LibraryCounts(val series: Int, val editions: Int, val chapters: Int, val pages: Int, val bindings: Int)

suspend fun LibraryDatabase.counts(): LibraryCounts = read { reader ->
    val editions = reader.series().flatMap { reader.editions(it.id) }
    val chapters = editions.flatMap { reader.chapters(it.id) }
    LibraryCounts(
        series = reader.series().size,
        editions = editions.size,
        chapters = chapters.size,
        pages = chapters.sumOf { reader.manifestRevisions(it.id).last().pages.size },
        bindings = reader.localFileBindings().size,
    )
}

/** Opens [path] with a plain connection, without the store's checks or foreign key enforcement. */
fun <T> withRawConnection(path: String, block: (SQLiteConnection) -> T): T {
    val connection = BundledSQLiteDriver().open(path)
    try {
        return block(connection)
    } finally {
        connection.close()
    }
}

fun SQLiteConnection.texts(sql: String): List<String> = prepare(sql).use { statement ->
    buildList { while (statement.step()) add(statement.getText(0)) }
}

/** Every row [sql] returns, each as its columns' text joined by `|`, with `NULL` for a null. */
fun SQLiteConnection.rows(sql: String): List<String> = prepare(sql).use { statement ->
    buildList {
        while (statement.step()) {
            add((0 until statement.getColumnCount()).joinToString("|") { if (statement.isNull(it)) "NULL" else statement.getText(it) })
        }
    }
}

fun SQLiteConnection.long(sql: String): Long = prepare(sql).use { statement ->
    check(statement.step()) { "No result for $sql" }
    statement.getLong(0)
}

fun rawExecute(path: String, vararg statements: String) = withRawConnection(path) { connection ->
    statements.forEach(connection::execSQL)
}

/**
 * Problems reported by SQLite's integrity and foreign key checks, and copies that are not being deleted whose account
 * does not match whether they kept pages, on a schema that records it. Empty when the file is sound.
 */
fun integrityProblems(path: String): List<String> = withRawConnection(path) { connection ->
    connection.texts("PRAGMA integrity_check").filter { it != "ok" } +
        connection.texts("SELECT \"table\" || ' row ' || rowid || ' -> ' || parent FROM pragma_foreign_key_check") +
        if ("account_token" !in connection.texts("SELECT name FROM pragma_table_info('offline_copy')")) emptyList() else connection.texts(
            """
            SELECT 'offline_copy ' || id || CASE WHEN account_token IS NULL THEN ' has pages without an account' ELSE ' has an account without pages' END
            FROM offline_copy
            WHERE state <> 'releasing' AND (account_token IS NULL) = EXISTS (SELECT 1 FROM offline_page p WHERE p.copy_id = offline_copy.id)
            ORDER BY id
            """,
        )
}
