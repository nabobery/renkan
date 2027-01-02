package app.renkan.backup

import android.content.Context
import android.os.StatFs
import app.renkan.library.LibraryController
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope

/**
 * Previews, restores and merges Android backups into the [library], for the lifetime of the app. Files are copied into
 * [directory] while they are read. [availableBytes] is the heap left beside everything else the app may hold while a
 * backup is shown, and splits into a share for the preview and one for a merge.
 *
 * A backup with more than [ANDROID_RESTORE_CHAPTER_CAP] chapters is refused before anything is written, and a merge of
 * one with more than [ANDROID_MERGE_CHAPTER_CAP] before anything is compared. So is a write while the volume that holds
 * the library has less than [ANDROID_WRITE_SPACE] bytes free, or any work while the system can give the process less
 * than [ANDROID_NATIVE_RESERVE] bytes of native memory, and when either can't be read. The app doesn't make one yet:
 * restoring and merging stay off on Android (ADR 0020).
 */
class AndroidRestores internal constructor(
    library: LibraryController,
    directory: Path,
    availableBytes: Long,
    scope: CoroutineScope,
    freeSpace: (Path) -> Long,
    nativeRoom: () -> Long?,
) {
    constructor(context: Context, library: LibraryController, directory: Path, availableBytes: Long, scope: CoroutineScope) :
        this(library, directory, availableBytes, scope, ::availableSpace, androidNativeRoom(context.applicationContext))

    private val controller = androidRestores(library, directory, availableBytes, scope, freeSpace, nativeRoom)

    /** The heap a preview and a restore reserve, which a scheduled copy reserves from too, so the two never overlap. */
    internal val memory get() = controller.previewMemory

    /** What an activity shows backups with, choosing files with that activity's [files]. */
    fun openWindow(files: RestorePicker): BackupPreviews = controller.openWindow(files)

    /** The work of the latest choice, which has to end before a chapter is read. */
    fun current(): PreviewWork = controller.current()

    /** Ends all work, waiting for a write that has started, before the library closes. */
    suspend fun end() = controller.end()
}

private fun availableSpace(directory: Path): Long = StatFs(directory.toString()).availableBytes
