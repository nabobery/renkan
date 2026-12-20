package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement

internal fun SQLiteConnection.backupRows(
    limits: SnapshotLimits,
    selection: BackupSelection,
    ensureActive: () -> Unit,
): List<BackupRow> = buildList {
    var remaining = limits.textBytes
    for (kind in BackupTable.entries) {
        ensureActive()
        if (!selection.searches && kind.isSearch()) continue
        prepare(kind.query(selection)).use { statement ->
            while (statement.step()) {
                ensureActive()
                val bytes = statement.getLong(0)
                if (size >= limits.rows || bytes !in 0..remaining) throw SnapshotTooLargeException()
                remaining -= bytes
                val values = kind.columns.mapIndexed { index, field -> statement.value(index + 1, field) }
                add(BackupRow(kind, values))
            }
        }
    }
}

private fun SQLiteStatement.value(index: Int, field: BackupColumn): Any? {
    if (isNull(index)) {
        check(field.nullable)
        return null
    }
    return when (field.type) {
        BackupType.Text -> getText(index)
        BackupType.Integer -> getLong(index)
        BackupType.Real -> getDouble(index)
    }
}

private fun BackupTable.isSearch() = when (this) {
    BackupTable.Search, BackupTable.Filter, BackupTable.FilterStep, BackupTable.ImportedSearch -> true
    else -> false
}

private fun BackupTable.query(selection: BackupSelection): String {
    val expressions = columns.map { field ->
        when {
            field.derived -> originExpression()
            this == BackupTable.ImportedEdition && field.name == "notes" && !selection.notes -> "NULL"
            else -> "r.${field.name}"
        }
    }
    val bytes = columns.indices.filter { columns[it].type == BackupType.Text }
        .joinToString(" + ") { "ifnull(octet_length(${expressions[it]}), 0)" }
    val ordered = when {
        this == BackupTable.Series ->
            "LEFT JOIN (SELECT source_id, min(rowid) AS origin FROM series WHERE source_id IS NOT NULL GROUP BY source_id) o " +
                "ON o.source_id = r.source_id ORDER BY r.rowid"
        this == BackupTable.ImportedSource && !selection.searches ->
            "WHERE EXISTS (SELECT 1 FROM imported_edition e WHERE e.collection_id = r.collection_id AND e.source_key = r.source_key) ORDER BY r.rowid"
        this == BackupTable.Receipt -> "LEFT JOIN import_commit c ON c.attempt_id = r.attempt_id ORDER BY c.sequence"
        else -> "ORDER BY r.rowid"
    }
    return "SELECT $bytes, ${expressions.joinToString()} FROM $table r $ordered"
}

private fun BackupTable.originExpression() = when (this) {
    BackupTable.Series -> "o.origin"
    BackupTable.RemoteEdition, BackupTable.Search -> "(SELECT s.rowid FROM source_instance s WHERE s.id = r.source_instance_id)"
    BackupTable.ImportedSource -> "r.rowid"
    BackupTable.ImportedEdition, BackupTable.ImportedSearch ->
        "(SELECT s.rowid FROM imported_source s WHERE s.collection_id = r.collection_id AND s.source_key = r.source_key)"
    else -> error("No origin for $table")
}
