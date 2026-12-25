package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.library.refresh.RefreshCandidate
import kotlin.time.Instant

private const val RUN_COLUMNS = "id, trigger, started_at, finished_at, notified"

/** Reads refresh runs within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlRefreshReader(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
) : RefreshReader {

    override fun unfinishedRun(): RefreshRun? =
        list("SELECT $RUN_COLUMNS FROM refresh_run WHERE finished_at IS NULL") { it.toRun() }.singleOrNull()

    override fun latestFinishedRun(): RefreshRun? =
        list("SELECT $RUN_COLUMNS FROM refresh_run WHERE finished_at IS NOT NULL ORDER BY id DESC LIMIT 1") { it.toRun() }.singleOrNull()

    override fun results(run: RefreshRunId): List<RefreshResult> =
        list("SELECT edition_id, outcome, new_chapters FROM refresh_result WHERE run_id = ? ORDER BY rowid", run.value) { row ->
            RefreshResult(
                EditionId(row.getText(0)),
                RefreshOutcome.entries.first { it.code == row.getText(1) },
                row.getLong(2).toInt(),
            )
        }

    override fun latestResults(): List<RefreshResult> = latestFinishedRun()?.let { results(it.id) }.orEmpty()

    override fun isExcluded(editionId: EditionId): Boolean =
        list("SELECT 1 FROM refresh_exclusion WHERE edition_id = ?", editionId.value) { true }.isNotEmpty()

    override fun exclusions(): Set<EditionId> =
        list("SELECT edition_id FROM refresh_exclusion ORDER BY edition_id") { EditionId(it.getText(0)) }.toSet()

    override fun includedHiddenCategories(): Set<CategoryId> =
        list("SELECT category_id FROM refresh_hidden_category ORDER BY category_id") { CategoryId(it.getText(0)) }.toSet()

    override fun candidates(): List<RefreshCandidate> = candidatesWhere("1")

    override fun candidate(editionId: EditionId): RefreshCandidate? = candidatesWhere("e.id = ?", editionId.value).singleOrNull()

    private fun candidatesWhere(condition: String, vararg arguments: Any?): List<RefreshCandidate> {
        val hidden = list(
            """
            SELECT m.edition_id, m.category_id FROM edition_category m JOIN category k ON k.id = m.category_id
                JOIN edition e ON e.id = m.edition_id
            WHERE k.hidden = 1 AND $condition
            """,
            *arguments,
        ) { EditionId(it.getText(0)) to CategoryId(it.getText(1)) }
            .groupBy({ it.first }, { it.second })
        return list(
            """
            SELECT e.id, m.source_instance_id, $EDITION_ADDED, e.removed_at IS NOT NULL,
                EXISTS (SELECT 1 FROM refresh_exclusion x WHERE x.edition_id = e.id)
            FROM remote_edition m JOIN edition e ON e.id = m.edition_id
            WHERE $condition ORDER BY e.id
            """,
            *arguments,
        ) { row ->
            val id = EditionId(row.getText(0))
            RefreshCandidate(
                id, SourceInstanceId(row.getText(1)), added = row.getLong(2) == 1L, removed = row.getLong(3) == 1L,
                excluded = row.getLong(4) == 1L, hiddenCategories = hidden[id].orEmpty().toSet(),
            )
        }
    }

    protected fun storedRun(id: RefreshRunId): RefreshRun? =
        list("SELECT $RUN_COLUMNS FROM refresh_run WHERE id = ?", id.value) { it.toRun() }.singleOrNull()

    private fun SQLiteStatement.toRun() = RefreshRun(
        id = RefreshRunId(getLong(0)),
        trigger = RefreshTrigger.entries.first { it.code == getText(1) },
        startedAt = Instant.fromEpochMilliseconds(getLong(2)),
        finishedAt = if (isNull(3)) null else Instant.fromEpochMilliseconds(getLong(3)),
        notified = getLong(4) == 1L,
    )

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    protected fun execute(sql: String, vararg arguments: Any?) {
        requireActive()
        connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            statement.step()
        }
    }
}

/** Writes refresh runs. A failure of any statement makes the whole transaction roll back, through [guard]. */
internal class SqlRefreshWriter(
    connection: SQLiteConnection,
    requireActive: () -> Unit,
    private val guard: WriteGuard,
) : SqlRefreshReader(connection, requireActive), RefreshWriter {

    override fun beginRun(trigger: RefreshTrigger, at: Instant): RefreshRun = guard.run {
        unfinishedRun()?.let { return@run it }
        execute("INSERT INTO refresh_run (trigger, started_at) VALUES (?, ?)", trigger.code, at.toEpochMilliseconds())
        checkNotNull(unfinishedRun())
    }

    override fun record(run: RefreshRunId, result: RefreshResult): Boolean = guard.run {
        if (requireRun(run).finishedAt != null) throw LibraryStaleStateException("The refresh run has finished.")
        val inLibrary = inLibrary(result.editionId) ?: throw LibraryStaleStateException("The library has no edition ${result.editionId}.")
        val recorded = list("SELECT 1 FROM refresh_result WHERE run_id = ? AND edition_id = ?", run.value, result.editionId.value) { true }
        if (recorded.isNotEmpty()) return@run false
        if (!inLibrary && result.outcome != RefreshOutcome.Skipped) {
            throw LibraryStaleStateException("A title outside the library can only be skipped.")
        }
        execute(
            "INSERT INTO refresh_result (run_id, edition_id, outcome, new_chapters) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
            run.value, result.editionId.value, result.outcome.code, result.newChapters,
        )
        true
    }

    override fun finishRun(run: RefreshRunId, at: Instant): Boolean = guard.run {
        val stored = requireRun(run)
        if (stored.finishedAt != null) return@run false
        val notified = if (stored.trigger == RefreshTrigger.Manual) 1 else 0
        execute("UPDATE refresh_run SET finished_at = max(?, started_at), notified = ? WHERE id = ?", at.toEpochMilliseconds(), notified, run.value)
        val earlier = "SELECT id FROM refresh_run WHERE finished_at IS NOT NULL AND id <> ?"
        execute("DELETE FROM refresh_result WHERE run_id IN ($earlier)", run.value)
        execute("DELETE FROM refresh_run WHERE id IN ($earlier)", run.value)
        true
    }

    override fun markNotified(run: RefreshRunId): Boolean = guard.run {
        val stored = requireRun(run)
        if (stored.finishedAt == null || stored.notified) return@run false
        execute("UPDATE refresh_run SET notified = 1 WHERE id = ?", run.value)
        true
    }

    override fun setExcluded(editionId: EditionId, excluded: Boolean) = guard.run {
        if (excluded) {
            requireInLibrary(editionId)
            execute("INSERT INTO refresh_exclusion (edition_id) VALUES (?) ON CONFLICT DO NOTHING", editionId.value)
        } else {
            execute("DELETE FROM refresh_exclusion WHERE edition_id = ?", editionId.value)
        }
    }

    override fun setHiddenCategoryIncluded(categoryId: CategoryId, included: Boolean) = guard.run {
        if (included) {
            val hidden = list("SELECT hidden FROM category WHERE id = ?", categoryId.value) { it.getLong(0) == 1L }.singleOrNull()
                ?: throw LibraryStaleStateException("The library has no category $categoryId.")
            if (!hidden) throw LibraryStaleStateException("The category is not hidden.")
            execute("INSERT INTO refresh_hidden_category (category_id) VALUES (?) ON CONFLICT DO NOTHING", categoryId.value)
        } else {
            execute("DELETE FROM refresh_hidden_category WHERE category_id = ?", categoryId.value)
        }
    }

    private fun requireRun(id: RefreshRunId): RefreshRun = storedRun(id) ?: throw LibraryStaleStateException("The refresh run is gone.")

    /** Whether the edition is in the library, or null when it is missing. */
    private fun inLibrary(editionId: EditionId): Boolean? = list(
        "SELECT e.removed_at IS NULL AND $EDITION_ADDED FROM edition e WHERE e.id = ?",
        editionId.value,
    ) { it.getLong(0) == 1L }.singleOrNull()

    private fun requireInLibrary(editionId: EditionId) {
        val inLibrary = inLibrary(editionId) ?: throw LibraryStaleStateException("The library has no edition $editionId.")
        if (!inLibrary) throw LibraryStaleStateException("The edition is not in the library.")
    }
}
