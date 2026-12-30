package app.renkan.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import app.renkan.library.LibraryController
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * The limits one scheduled copy may use on Android. Nothing outside this module can make one, and [measured] is null:
 * the device trials in docs/capacity/android-scheduled-copies.md set no production limit yet, so Android offers no
 * schedule until a measured capacity is recorded here.
 */
class AndroidScheduleCapacity internal constructor(internal val copy: CopyCapacity) {
    companion object {
        /** The capacity measured for release builds, or null while none is. */
        val measured: AndroidScheduleCapacity? = null
    }
}

/**
 * Daily copies of [library] to a document tree that [trees] asks for, while [visible], or null without a [capacity],
 * before anything is read or stored. A copy shares the heap budget of [backups]' previews, and the schedule keeps its
 * folder access in the library's own records.
 */
fun androidScheduledBackups(
    context: Context,
    library: LibraryController,
    backups: BackupController,
    scope: CoroutineScope,
    visible: StateFlow<Boolean>,
    trees: BackupTreePicker,
    capacity: AndroidScheduleCapacity?,
): ScheduledBackups? {
    val limits = capacity?.copy ?: return null
    val access = library.backupTrees ?: return null
    val keys = AndroidSecretStore(context)
    val data = File(library.databasePath).absoluteFile.parentFile
    return TreeScheduledBackups(
        library, access, { tree, calls -> AndroidTreeDocuments(context, tree, calls) }, backups.memory, limits, keys,
        SecretRemovals(keys, File(context.noBackupFilesDir, "scheduled-backup-removals.txt").toPath()), trees, visible, scope,
        recoverySpace = { freeBytes(data) }, label = ::treeLabel,
    )
}

/** The free space where the library lives, or null when it can't be read. */
private fun freeBytes(directory: File?): Long? = try {
    directory?.let { StatFs(it.path).availableBytes }?.takeIf { it >= 0 }
} catch (_: IllegalArgumentException) {
    null
}

/** A folder on this device's storage reads as its path there. Other providers' identifiers aren't meant to be read. */
internal fun treeLabel(tree: String): String = try {
    val uri = Uri.parse(tree)
    val id = DocumentsContract.getTreeDocumentId(uri)
    if (uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == "com.android.externalstorage.documents" && ':' in id) {
        storageTreeLabel(id)
    } else {
        OTHER_PROVIDER
    }
} catch (_: IllegalArgumentException) {
    OTHER_PROVIDER
}

internal fun storageTreeLabel(id: String): String {
    val volume = id.substringBefore(':')
    val path = id.substringAfter(':')
    if (volume == "primary") return path.ifBlank { "Top folder of the device's storage" }
    return if (path.isBlank()) "Top folder of $volume" else "$path on $volume"
}

private const val OTHER_PROVIDER = "A folder from another app"
