package app.renkan.backup

import app.renkan.library.LibraryController
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope

/**
 * Previews, restores and merges Android backups into the desktop [library], for the lifetime of the app. Files are
 * copied into [directory] while they are read. [availableBytes] is the heap left beside everything else the app may
 * hold while a backup is shown, and splits into a share for the preview and one for a merge.
 *
 * A backup with more than [DESKTOP_CHAPTER_CAP] chapters is refused before anything is written, and so is a write
 * while the disk that holds the library has less than [DESKTOP_WRITE_SPACE] bytes free or its free space can't be read.
 */
class DesktopRestores internal constructor(
    library: LibraryController,
    directory: Path,
    availableBytes: Long,
    scope: CoroutineScope,
    freeSpace: (Path) -> Long,
) {
    constructor(library: LibraryController, directory: Path, availableBytes: Long, scope: CoroutineScope) :
        this(library, directory, availableBytes, scope, ::usableSpace)

    private val controller: RestoreController

    init {
        val disk = DatabaseSpace(freeSpace)
        val merging = BackupShares.within(availableBytes, merging = true).mergeLimits != null
        val shares = BackupShares.within(availableBytes, merging)
        controller = RestoreController(
            library,
            directory,
            availableBytes,
            scope,
            DesktopRestoreCapacity(shares, disk),
            merge = if (merging) MergePolicy.within(shares, DesktopMergeCapacity(disk)) else null,
        )
    }

    /** The heap a preview and a restore reserve, which a scheduled copy reserves from too, so the two never overlap. */
    internal val memory get() = controller.previewMemory

    /** What a window shows backups with, choosing files with that window's [files]. */
    fun openWindow(files: RestorePicker): BackupPreviews = controller.openWindow(files)

    /** The work of the latest choice, which has to end before a chapter is read. */
    fun current(): PreviewWork = controller.current()

    /** Ends all work, waiting for a write that has started, before the library closes. */
    suspend fun end() = controller.end()
}

/** The most chapters a desktop backup may hold. Every measured restore and merge up to it wrote within 2 s. */
internal const val DESKTOP_CHAPTER_CAP = 20_000

/**
 * Admits a file of at most [chapterCap] chapters. Like the capacity measurements, it keeps three quarters of the
 * preview's lease for the decoded file and an eighth of the rest of its share for writing. A larger file is refused
 * as too large while it is read, before anything is written.
 */
internal class DesktopRestoreCapacity(
    shares: BackupShares,
    private val disk: DatabaseSpace,
    private val chapterCap: Int = DESKTOP_CHAPTER_CAP,
) : RestoreCapacity {
    private val space: RestoreSpace? = run {
        val share = shares.previewBytes
        val retained = minOf(PreviewLimits.within(maxOf(share, 1)).reservedBytes, share) * 3 / 4
        val scratch = maxOf(1, (share - retained) / 8)
        if (retained > 0) RestoreSpace(retained, scratch) else null
    }

    override suspend fun admit(target: RestoreTarget, usage: RestoreUsage): RestoreSpace? {
        if (usage.chapters > chapterCap) throw PreviewRefusal(PreviewProblem.TooLarge)
        if (usage.phase >= RestorePhase.Prepare && !disk.admits(target)) throw PreviewRefusal(PreviewProblem.NotEnoughSpace)
        return space
    }
}

/**
 * Admits each set of a comparison with the least its limits allow, so that two sets fit in the merge share. Preparing
 * and writing an import also need [disk] to admit the write.
 */
internal class DesktopMergeCapacity(private val disk: DatabaseSpace) : MergeCapacity {
    override suspend fun admit(target: RestoreTarget, usage: MergeUsage): Long {
        if (usage.phase >= MergePhase.Prepare && !disk.admits(target)) throw MergeSpaceRefusal()
        return usage.limits.maxKeptBytes + usage.limits.maxTitleBytes
    }
}

/**
 * The free space a desktop write needs on the disk that holds the library: 1.25 times 32 MiB, twice the largest database
 * and journal measured at [DESKTOP_CHAPTER_CAP] chapters, plus 32 MiB, the capacity measurements' own rule.
 */
internal const val DESKTOP_WRITE_SPACE = 32L * 1024 * 1024 * 5 / 4 + 32L * 1024 * 1024

/** Admits a write while the disk that holds the database has [required] bytes free. Any failure to read it declines. */
internal class DatabaseSpace(private val freeSpace: (Path) -> Long, private val required: Long = DESKTOP_WRITE_SPACE) {
    fun admits(target: RestoreTarget): Boolean = try {
        freeSpace(target.database.toAbsolutePath().parent) >= required
    } catch (_: Exception) {
        false
    }
}

private fun usableSpace(directory: Path): Long = Files.getFileStore(directory).usableSpace
