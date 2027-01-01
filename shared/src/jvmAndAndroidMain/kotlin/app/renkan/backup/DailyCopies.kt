package app.renkan.backup

import app.renkan.library.storage.BackupSelection
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.util.Properties
import kotlin.uuid.Uuid

internal data class DailyOptions(
    val retention: Int,
    val encrypted: Boolean = false,
    val selection: BackupSelection = BackupSelection(),
) {
    init {
        require(retention >= FEWEST_KEPT_COPIES)
    }

    companion object {
        const val warning = UNENCRYPTED_COPY_WARNING
    }
}

internal data class DailyStatus(
    val id: Uuid,
    val retention: Int?,
    val encrypted: Boolean,
    val selection: BackupSelection,
    val nextDue: Long,
    val lastSuccess: Long?,
    val result: CopyResult,
    val unfinished: Boolean,
    internal val secretId: String?,
)

internal class CopyCapacity(val limits: CopyLimits, val heapBytes: Long, val recoveryBytes: Long, val maxFiles: Int) {
    init {
        require(heapBytes > 0 && recoveryBytes > 0 && maxFiles > 0)
    }

    val writeBytes = Math.multiplyExact(encryptedFileBytes(limits.totalBytes), 2L)

    /** The free space a copy of [records] needs in its folder: room to stage it and to publish it, encrypted. */
    fun writeBytes(records: CopyRecords, scheduled: Boolean) = Math.multiplyExact(encryptedFileBytes(copyBytes(records, scheduled)), 2L)
}

internal class CopyRefused(val reason: CopyResult) : Exception()

internal fun RecoverySecret.identifier() = JavaDecisionHash().apply { add(export().encodeToByteArray()) }.finish().hex

internal suspend fun <T> CopyCapacity.reserved(memory: ResourceBudget, block: suspend () -> T): T {
    val lease = memory.tryReserve(heapBytes) ?: throw CopyRefused(CopyResult.CapacityUnavailable)
    try {
        return block()
    } finally {
        lease.release()
    }
}

internal enum class CopyProblem { Damaged, Unsupported, Unreadable, Locked }
internal enum class CopyResult {
    NotDue, Saved, CleanupIncomplete, Interrupted, KeyUnavailable, CapacityUnavailable, TooLarge, Full, LostAccess, Invalid, Failed,

    /** The folder's provider can't report the free space a copy needs, so no copy is ever written there. */
    FolderUnsupported,

    /** The provider says the folder itself no longer exists, as opposed to being out of reach for now. */
    FolderGone,

    /** The secret store answered and holds no secret under the name the schedule's records give. */
    KeyLost,
}

private const val DAY = 86_400_000L
internal fun nextDaily(now: Long, due: Long) = Math.addExact(now, DAY - Math.floorMod(Math.subtractExact(now, due), DAY))

internal fun Properties.startSchedule(nextDue: Long, options: DailyOptions, keyId: String?): Uuid {
    require(options.encrypted == (keyId != null))
    val id = Uuid.random()
    setProperty("schedule", id.toString())
    setProperty("encrypted", options.encrypted.toString())
    if (keyId != null) setProperty("secretId", keyId)
    setProperty("notes", options.selection.notes.toString())
    setProperty("searches", options.selection.searches.toString())
    setProperty("next", nextDue.toString())
    setProperty("keep", options.retention.toString())
    setProperty("number", "0")
    return id
}

internal val Properties.unfinished get() = containsKey("attempt") || containsKey("pruning")

internal fun Properties.statusOfSchedule(): DailyStatus? {
    val id = getProperty("schedule") ?: return null
    return DailyStatus(
        Uuid.parse(id),
        getProperty("keep")?.toIntOrNull()?.takeIf { it >= 2 },
        getProperty("encrypted").toBooleanStrict(),
        BackupSelection(getProperty("notes", "false").toBooleanStrict(), getProperty("searches", "false").toBooleanStrict()),
        getProperty("next").toLong(),
        getProperty("success")?.toLong(),
        getProperty("result")?.let(CopyResult::valueOf) ?: CopyResult.NotDue,
        unfinished,
        getProperty("secretId"),
    )
}

internal fun requireSpace(available: Long?, required: Long) {
    if (available == null) throw CopyRefused(CopyResult.CapacityUnavailable)
    if (available < required) throw CopyRefused(CopyResult.Full)
}

internal fun copyProblem(failure: Exception) = when (failure) {
    is InvalidCopy -> CopyProblem.Damaged
    is UnsupportedCopyVersion -> CopyProblem.Unsupported
    is SecretRequired, is CopyAuthenticationFailed -> CopyProblem.Locked
    is IOException, is SecurityException, is CopyTooLarge -> CopyProblem.Unreadable
    else -> throw failure
}

internal fun outcomeOf(result: CopyResult) = when (result) {
    CopyResult.NotDue -> CopyOutcome.None
    CopyResult.Saved -> CopyOutcome.Saved
    CopyResult.CleanupIncomplete -> CopyOutcome.CleanupIncomplete
    CopyResult.Interrupted -> CopyOutcome.Interrupted
    CopyResult.KeyUnavailable -> CopyOutcome.KeyUnavailable
    CopyResult.CapacityUnavailable -> CopyOutcome.CapacityUnavailable
    CopyResult.TooLarge -> CopyOutcome.TooLarge
    CopyResult.Full -> CopyOutcome.Full
    CopyResult.LostAccess -> CopyOutcome.LostAccess
    CopyResult.Invalid -> CopyOutcome.Invalid
    CopyResult.Failed -> CopyOutcome.Failed
    CopyResult.FolderUnsupported -> CopyOutcome.FolderUnsupported
    CopyResult.FolderGone -> CopyOutcome.FolderGone
    CopyResult.KeyLost -> CopyOutcome.KeyLost
}

internal fun fileProblem(problem: CopyProblem) = when (problem) {
    CopyProblem.Damaged -> CopyFileProblem.Damaged
    CopyProblem.Unsupported -> CopyFileProblem.Unsupported
    CopyProblem.Unreadable -> CopyFileProblem.Unreadable
    CopyProblem.Locked -> CopyFileProblem.Locked
}
