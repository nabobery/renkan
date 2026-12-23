package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement

internal val BackupTable.disconnectedTable: String?
    get() = when (this) {
        BackupTable.RemoteEdition, BackupTable.RemoteChapter, BackupTable.RemoteGroup,
        BackupTable.ImportedSource, BackupTable.ImportedEdition, BackupTable.ImportedText,
        BackupTable.ImportedChapter, BackupTable.ImportedMembership, BackupTable.ImportedSearch,
        BackupTable.Search, BackupTable.Filter, BackupTable.FilterStep -> "disconnected_$table"
        else -> null
    }

private data class Origin(val namespace: BackupTable, val disconnected: Boolean, val value: Long)

private fun BackupTable.namespace() = when (this) {
    BackupTable.Series -> BackupTable.Series
    BackupTable.RemoteEdition, BackupTable.Search -> BackupTable.RemoteEdition
    BackupTable.ImportedSource, BackupTable.ImportedEdition, BackupTable.ImportedSearch -> BackupTable.ImportedSource
    else -> error("No origin for $table")
}

internal fun SQLiteConnection.backupRows(
    limits: SnapshotLimits,
    selection: BackupSelection,
    recoveredOnly: Boolean = false,
    ensureActive: () -> Unit,
): List<BackupRow> = buildList { visitBackupRows(limits, selection, recoveredOnly, ensureActive, ::add) }

/** Gives each row to [visit] in the order of a copy, within [limits]. */
internal fun SQLiteConnection.visitBackupRows(
    limits: SnapshotLimits,
    selection: BackupSelection,
    recoveredOnly: Boolean = false,
    ensureActive: () -> Unit,
    visit: (BackupRow) -> Unit,
) {
    var remaining = limits.textBytes
    var count = 0
    val origins = mutableMapOf<Origin, Long>()
    for (kind in BackupTable.entries) {
        ensureActive()
        if (!selection.searches && kind.isSearch()) continue
        val separate = kind.disconnectedTable
        fun read(table: String) {
            prepare(kind.query(selection, table)).use { statement ->
                while (statement.step()) {
                    ensureActive()
                    val bytes = statement.getLong(0)
                    if (count >= limits.rows || bytes !in 0..remaining) throw SnapshotTooLargeException()
                    remaining -= bytes
                    count++
                    val values = kind.columns.mapIndexed { index, field ->
                        val value = statement.value(index + 2, field)
                        if (!recoveredOnly && field.derived && value != null) {
                            val key = Origin(kind.namespace(), statement.getLong(1) != 0L, value as Long)
                            origins.getOrPut(key) { origins.size + 1L }
                        } else value
                    }
                    visit(BackupRow(kind, values))
                }
            }
        }
        if (separate != null) read(separate)
        if (separate == null || !recoveredOnly) read(kind.table)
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

private fun BackupTable.query(selection: BackupSelection, from: String): String {
    val disconnected = from != table
    val expressions = columns.map { field ->
        when {
            field.derived && !disconnected -> originExpression()
            this == BackupTable.ImportedEdition && field.name == "notes" && !selection.notes -> "NULL"
            else -> "r.${field.name}"
        }
    }
    val bytes = columns.indices.filter { columns[it].type == BackupType.Text }
        .joinToString(" + ") { "ifnull(octet_length(${expressions[it]}), 0)" }
    val separate = when {
        this == BackupTable.Series -> "d.origin IS NOT NULL"
        disconnected -> "1"
        this == BackupTable.RemoteEdition -> "x.origin IS NOT NULL"
        else -> "0"
    }
    val ordered = when {
        this == BackupTable.Series ->
            "LEFT JOIN disconnected_series d ON d.series_id = r.id " +
                "LEFT JOIN (SELECT source_id, min(rowid) AS origin FROM series WHERE source_id IS NOT NULL GROUP BY source_id) o " +
                "ON o.source_id = r.source_id ORDER BY r.rowid"
        this == BackupTable.RemoteEdition && !disconnected ->
            "LEFT JOIN reconnected_edition x ON x.edition_id = r.edition_id " +
                "JOIN source_instance s ON s.id = r.source_instance_id ORDER BY r.rowid"
        this == BackupTable.ImportedSource && !selection.searches -> {
            val edition = if (disconnected) "disconnected_imported_edition" else "imported_edition"
            val key = if (disconnected) "origin" else "source_key"
            "WHERE EXISTS (SELECT 1 FROM $edition e WHERE e.collection_id = r.collection_id AND e.$key = r.$key) ORDER BY r.rowid"
        }
        this == BackupTable.Receipt -> "LEFT JOIN import_commit c ON c.attempt_id = r.attempt_id ORDER BY c.sequence"
        else -> "ORDER BY r.rowid"
    }
    return "SELECT $bytes, $separate, ${expressions.joinToString()} FROM $from r $ordered"
}

private fun BackupTable.originExpression() = when (this) {
    BackupTable.Series -> "coalesce(d.origin, o.origin)"
    BackupTable.RemoteEdition -> "coalesce(x.origin, s.rowid)"
    BackupTable.Search -> "(SELECT s.rowid FROM source_instance s WHERE s.id = r.source_instance_id)"
    BackupTable.ImportedSource -> "r.rowid"
    BackupTable.ImportedEdition, BackupTable.ImportedSearch ->
        "(SELECT s.rowid FROM imported_source s WHERE s.collection_id = r.collection_id AND s.source_key = r.source_key)"
    else -> error("No origin for $table")
}
