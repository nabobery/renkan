package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.activation.Sha256
import app.renkan.backup.copyTextBytes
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

/** Raised inside a recovery when a saved search of the copy already exists, so that the write rolls back. */
internal class SearchConflict : Exception()

/**
 * Inserts each row that [rows] gives, as it arrives, then the receipt. A saved search that already exists raises
 * [SearchConflict]. The caller compares what was inserted with what is stored before the write commits.
 */
internal fun SQLiteConnection.restoreRows(
    attempt: RecoveryAttempt,
    at: Instant,
    limits: SnapshotLimits,
    ensureActive: () -> Unit,
    rows: ((BackupRow) -> Unit) -> Unit,
) {
    var kind: BackupTable? = null
    var insert: SQLiteStatement? = null
    var count = 0
    var remaining = limits.textBytes
    try {
        prepare("SELECT 1 FROM saved_search WHERE id = ?").use { searches ->
            prepare("INSERT INTO disconnected_series (series_id, origin) VALUES (?, ?)").use { origins ->
                rows { row ->
                    ensureActive()
                    if (++count > limits.rows) throw SnapshotTooLargeException()
                    for (value in row.values) if (value is String) {
                        remaining -= copyTextBytes(value)
                        if (remaining < 0) throw SnapshotTooLargeException()
                    }
                    if (row.kind == BackupTable.Search) {
                        searches.bindText(1, row["id"] as String)
                        val exists = searches.step()
                        searches.reset()
                        if (exists) throw SearchConflict()
                    }
                    val fields = if (row.kind == BackupTable.Series) row.kind.columns.dropLast(1) else row.kind.columns
                    if (row.kind != kind) {
                        insert?.close()
                        insert = null
                        val table = row.kind.disconnectedTable ?: row.kind.table
                        insert = prepare("INSERT INTO $table (${fields.joinToString { it.name }}) VALUES (${fields.joinToString { "?" }})")
                        kind = row.kind
                    }
                    val statement = checkNotNull(insert)
                    statement.bindAll(*row.values.take(fields.size).toTypedArray())
                    statement.step()
                    statement.reset()
                    if (row.kind == BackupTable.Series && row["origin"] != null) {
                        origins.bindAll(row["id"], row["origin"])
                        origins.step()
                        origins.reset()
                    }
                }
            }
        }
    } finally {
        insert?.close()
    }
    prepare("INSERT INTO recovery_receipt (attempt_id, content_sha256, applied_at) VALUES (?, ?, ?)").use {
        it.bindAll(attempt.id, attempt.digest.hex, at.toEpochMilliseconds())
        it.step()
    }
    check(recoveryResult(attempt) == RecoveryResult.Applied)
}

/** Gives each recovered row to [visit] as a later copy would read it. */
internal fun SQLiteConnection.visitRecoveredRows(limits: SnapshotLimits, ensureActive: () -> Unit, visit: (BackupRow) -> Unit) =
    visitBackupRows(limits, BackupSelection(notes = true, searches = true), recoveredOnly = true, ensureActive, visit)
