package app.renkan.backup

import app.renkan.library.LibraryController
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope

/**
 * The most chapters an Android backup may hold. A fresh restore writes into an empty library, where no reader can be
 * waiting on its write, so its target is about 5 s rather than 2 s. On the one phone measured, every quiet restore of
 * 20,000 chapters wrote within 2.4 s and answered a save asked for during it within 3.2 s, as
 * docs/capacity/restore-and-merge.md records.
 */
internal const val ANDROID_RESTORE_CHAPTER_CAP = 20_000

/**
 * The most chapters a backup merged into an Android library may hold, where a reader's save waits behind the write and
 * the 2 s target holds. On the one phone measured, every quiet merge of 15,000 chapters, with the screen off or with the
 * harness in front, wrote and answered a reader's save asked for during it in at most 1,852 ms, and every one of
 * 20,000 missed 2 s.
 */
internal const val ANDROID_MERGE_CHAPTER_CAP = 15_000

/**
 * The free space an Android write needs on the volume that holds the library: 1.25 times 32 MiB, twice the largest
 * database and journal the phone measured at 20,000 chapters, plus 32 MiB, the capacity measurements' own rule.
 */
internal const val ANDROID_WRITE_SPACE = 32L * 1024 * 1024 * 5 / 4 + 32L * 1024 * 1024

/**
 * The native memory a restore or merge needs beside its heap budget. The phone's process held 12–14 MiB of native
 * memory once started and peaked at 20.6 MiB in a restore or merge, and at 30 MiB in a preview the limits refused.
 * With the harness in front it held 26 MiB once started and grew at most 20.7 MiB above that.
 */
internal const val ANDROID_NATIVE_RESERVE = 32L * 1024 * 1024

/**
 * Admits work while [available] says the system can still give this process at least [reserve] bytes of native
 * memory. An unknown answer, or a failure to read one, declines.
 */
internal class NativeRoom(private val available: () -> Long?, private val reserve: Long = ANDROID_NATIVE_RESERVE) {
    fun admits(): Boolean = try {
        (available() ?: return false) >= reserve
    } catch (_: Exception) {
        false
    }
}

/**
 * Admits a backup of at most [ANDROID_RESTORE_CHAPTER_CAP] chapters, within the same shares of the heap the phone was
 * measured with, while [native] has room. A larger file is refused as too large while it is read. Preparing and writing
 * an import also need [disk] to admit the write, so each refusal comes before anything is written.
 */
internal class AndroidRestoreCapacity(shares: BackupShares, private val disk: DatabaseSpace, private val native: NativeRoom) : RestoreCapacity {
    private val space = shares.restoreSpace()

    override suspend fun admit(target: RestoreTarget, usage: RestoreUsage): RestoreSpace? {
        if (usage.chapters > ANDROID_RESTORE_CHAPTER_CAP) throw PreviewRefusal(PreviewProblem.TooLarge)
        if (!native.admits()) return null
        if (usage.phase >= RestorePhase.Prepare && !disk.admits(target)) throw PreviewRefusal(PreviewProblem.NotEnoughSpace)
        return space
    }
}

/**
 * Admits each set of a comparison of a backup of at most [ANDROID_MERGE_CHAPTER_CAP] chapters while [native] has room.
 * Preparing and writing an import also need [disk] to admit the write.
 */
internal class AndroidMergeCapacity(private val disk: DatabaseSpace, private val native: NativeRoom) : MergeCapacity {
    override suspend fun admit(target: RestoreTarget, usage: MergeUsage): Long? {
        if (usage.file.chapters > ANDROID_MERGE_CHAPTER_CAP) throw MergeSizeRefusal()
        if (!native.admits()) return null
        if (usage.phase >= MergePhase.Prepare && !disk.admits(target)) throw MergeSpaceRefusal()
        return usage.leastBytes()
    }
}

/**
 * Restores and merges into the Android [library] within the limits the phone measurements support. No Android build
 * calls this: restoring and merging stay off there (ADR 0020).
 * [freeSpace] reads the free bytes of a directory and [nativeRoom] the native memory the system can still give. When
 * [availableBytes] leaves no share for a merge, it offers restores only, as the desktop does.
 */
internal fun androidRestores(
    library: LibraryController,
    directory: Path,
    availableBytes: Long,
    scope: CoroutineScope,
    freeSpace: (Path) -> Long,
    nativeRoom: () -> Long?,
): RestoreController {
    val disk = DatabaseSpace(freeSpace, ANDROID_WRITE_SPACE)
    val native = NativeRoom(nativeRoom)
    val merging = BackupShares.within(availableBytes, merging = true).mergeLimits != null
    val shares = BackupShares.within(availableBytes, merging)
    return RestoreController(
        library, directory, availableBytes, scope, AndroidRestoreCapacity(shares, disk, native),
        merge = if (merging) MergePolicy.within(shares, AndroidMergeCapacity(disk, native)) else null,
    )
}
