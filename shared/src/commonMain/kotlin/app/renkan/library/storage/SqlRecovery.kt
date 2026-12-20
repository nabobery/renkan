package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import app.renkan.activation.Sha256
import kotlin.time.Instant

internal data class RecoveryAttempt(val id: String, val digest: Sha256) {
    init {
        require(id.isNotEmpty() && '\u0000' !in id)
    }
}

internal enum class RecoveryResult { Applied, Occupied, Conflict }

internal fun SQLiteConnection.recoveryResult(attempt: RecoveryAttempt): RecoveryResult? =
    prepare("SELECT content_sha256 FROM recovery_receipt WHERE attempt_id = ?").use { statement ->
        statement.bindText(1, attempt.id)
        when {
            !statement.step() -> null
            statement.getText(0) == attempt.digest.hex -> RecoveryResult.Applied
            else -> RecoveryResult.Conflict
        }
    }

internal fun SQLiteConnection.hasRecoveredSearches(): Boolean =
    prepare("SELECT 1 FROM disconnected_saved_search LIMIT 1").use { it.step() }

internal fun SQLiteConnection.conflictsWithSearches(rows: List<BackupRow>): Boolean {
    return prepare("SELECT 1 FROM saved_search WHERE id = ?").use { query ->
        rows.any { row ->
            if (row.kind != BackupTable.Search) return@any false
            query.bindText(1, row["id"] as String)
            query.step().also { query.reset() }
        }
    }
}

internal fun SQLiteConnection.restoreRows(
    attempt: RecoveryAttempt,
    rows: List<BackupRow>,
    at: Instant,
    limits: SnapshotLimits,
    ensureActive: () -> Unit,
) {
    var index = 0
    while (index < rows.size) {
        val kind = rows[index].kind
        val fields = if (kind == BackupTable.Series) kind.columns.dropLast(1) else kind.columns
        val table = kind.disconnectedTable ?: kind.table
        val sql = "INSERT INTO $table (${fields.joinToString { it.name }}) VALUES (${fields.joinToString { "?" }})"
        prepare(sql).use { insert ->
            while (index < rows.size && rows[index].kind == kind) {
                ensureActive()
                val row = rows[index++]
                insert.bindAll(*row.values.take(fields.size).toTypedArray())
                insert.step()
                insert.reset()
                if (kind == BackupTable.Series && row["origin"] != null) {
                    prepare("INSERT INTO disconnected_series (series_id, origin) VALUES (?, ?)").use {
                        it.bindAll(row["id"], row["origin"])
                        it.step()
                    }
                }
            }
        }
    }
    prepare("INSERT INTO recovery_receipt (attempt_id, content_sha256, applied_at) VALUES (?, ?, ?)").use {
        it.bindAll(attempt.id, attempt.digest.hex, at.toEpochMilliseconds())
        it.step()
    }
    check(recoveryResult(attempt) == RecoveryResult.Applied)
    val selection = BackupSelection(notes = true, searches = true)
    check(backupRows(limits, selection, recoveredOnly = true, ensureActive = ensureActive) == rows)
}
