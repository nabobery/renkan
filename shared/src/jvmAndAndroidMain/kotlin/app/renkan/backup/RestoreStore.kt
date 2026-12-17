package app.renkan.backup

import app.renkan.library.storage.FreshRestore
import app.renkan.library.storage.ImportAttempt
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ImportCounts
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.ImportReceipt
import app.renkan.library.storage.LibraryDatabase
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val AndroidBackupApp.storedName: String get() = when (this) {
    AndroidBackupApp.Mihon -> "mihon"
    AndroidBackupApp.Komikku -> "komikku"
}

/** What tells afterwards whether an import was stored. */
internal class ReviewedImport(val attempt: ImportAttempt, val counts: ImportCounts) {
    constructor(file: StagedBackup, preview: BackupPreview, ids: Pair<ImportAttemptId, ImportCollectionId>) : this(
        ImportAttempt(
            ids.first, ids.second, ImportFormat.Android,
            file.digest, ANDROID_RESTORE_VERSION,
            file.chosen?.storedName,
            preview.importGroups(),
        ),
        preview.importCounts(),
    )

    fun result(receipt: ImportReceipt): RestoreStatus =
        if (receipt.attempt != attempt) RestoreStatus.Conflict else receipt.status(counts != receipt.counts)

    suspend fun check(db: LibraryDatabase): RestoreStatus? = db.read { reader ->
        reader.imports.receipt(attempt.id)?.let { return@read result(it) }
        if (reader.imports.isFresh()) null else RestoreStatus.NotApplied
    }

    suspend fun apply(db: LibraryDatabase, rows: FreshRestore): RestoreStatus = db.write { writer ->
        val imports = writer.imports
        imports.receipt(attempt.id)?.let { return@write result(it) }
        val at = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
        val receipt = imports.restoreFresh(attempt, rows, at)
        check(receipt.attempt == attempt && receipt.appliedAt == at && receipt.counts == counts)
        receipt.status()
    }
}

internal fun ImportReceipt.status(discrepancy: Boolean = false) =
    RestoreStatus.Imported(appliedAt, attempt.groups.toSet(), counts.mapValues { it.value.toMap() }, discrepancy, isMerge = attempt.decisions != null)

/** What the library said of a merge it turned down, once no receipt of it was found. */
internal fun RestoreStatus.unlessRefused(reason: MergeRefusal?): RestoreStatus =
    if (this == RestoreStatus.NotApplied && reason != null) RestoreStatus.NotMerged(reason) else this

internal suspend fun LibraryDatabase.recover(pending: ReviewedImport?): RestoreStatus = try {
    read { reader ->
        if (pending == null) reader.imports.latestReceipt()?.status() ?: RestoreStatus.Empty
        else reader.imports.receipt(pending.attempt.id)?.let(pending::result) ?: RestoreStatus.NotApplied
    }
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    RestoreStatus.Unknown
}
