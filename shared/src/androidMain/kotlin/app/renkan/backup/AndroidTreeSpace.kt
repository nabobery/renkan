package app.renkan.backup

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.OperationCanceledException
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import app.renkan.library.index.BlockingCalls
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException

private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

/** Whether a tree from [authority] can report free space on Android [sdk]: only this device's own storage, from Android 11. */
internal fun treeReportsSpace(sdk: Int, authority: String?) = sdk >= 30 && authority == EXTERNAL_STORAGE

internal class AndroidTreeSpace(private val context: Context, private val calls: BlockingCalls) {
    private val resolver = context.contentResolver

    fun available(tree: Uri): Long? {
        calls.checkpoint()
        if (Build.VERSION.SDK_INT < 30 || tree.authority != EXTERNAL_STORAGE) return null
        val id = DocumentsContract.getTreeDocumentId(tree)
        if (id.isBlank() || tree != DocumentsContract.buildTreeDocumentUri(EXTERNAL_STORAGE, id)) return null
        val bytes = treeSpace({ selectedVolume(tree, id) }) {
            calls.checkpoint()
            val storage = context.getSystemService(StorageManager::class.java)
            storage.storageVolumes.map { volume ->
                TreeVolume(volume.mediaStoreVolumeName, volume.isPrimary, volume.state == Environment.MEDIA_MOUNTED) {
                    volume.directory?.let { StatFs(it.path).availableBytes }
                }
            }
        }
        calls.checkpoint()
        return bytes
    }

    /** Whether the volume that holds [tree] is mounted, or null when that can't be told, as for other providers. */
    fun volumeMounted(tree: Uri): Boolean? {
        if (tree.authority != EXTERNAL_STORAGE) return null
        val id = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (':' !in id) return null
        val storage = context.getSystemService(StorageManager::class.java) ?: return null
        val volumes = storage.storageVolumes.map { StoredVolume(it.uuid, it.isPrimary, it.state == Environment.MEDIA_MOUNTED) }
        return treeVolumeMounted(id.substringBefore(':'), volumes)
    }

    @RequiresApi(30)
    private fun selectedVolume(tree: Uri, id: String): String? {
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
            throw SecurityException()
        }
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        val signal = CancellationSignal()
        val writable = calls.run(signal::cancel) {
            resolver.query(document, columns, null, null, null, signal)?.use { it.isWritableTree(id) }
        }
        if (writable != true) return null
        calls.checkpoint()
        return mediaVolume(MediaStore.getMediaUri(context, document))
    }
}

internal fun Cursor.isWritableTree(id: String): Boolean {
    if (count != 1 || !moveToFirst()) return false
    val columns = columnNames
    fun index(name: String) = columns.indices.singleOrNull { columns[it] == name }
    val document = index(Document.COLUMN_DOCUMENT_ID) ?: return false
    val mime = index(Document.COLUMN_MIME_TYPE) ?: return false
    val flags = index(Document.COLUMN_FLAGS) ?: return false
    if (getType(document) != Cursor.FIELD_TYPE_STRING || getString(document) != id) return false
    if (getType(mime) != Cursor.FIELD_TYPE_STRING || getString(mime) != Document.MIME_TYPE_DIR) return false
    if (getType(flags) != Cursor.FIELD_TYPE_INTEGER) return false
    val value = getLong(flags)
    if (value !in 0L..Int.MAX_VALUE.toLong()) return false
    if (value.toInt() and Document.FLAG_DIR_SUPPORTS_CREATE == 0) return false
    if (value.toInt() and (Document.FLAG_VIRTUAL_DOCUMENT or Document.FLAG_PARTIAL) != 0) return false
    val status = extras ?: return true
    if (status.containsKey(DocumentsContract.EXTRA_ERROR)) return false
    return !status.containsKey(DocumentsContract.EXTRA_LOADING) || !status.getBoolean(DocumentsContract.EXTRA_LOADING, true)
}

@RequiresApi(30)
internal fun mediaVolume(item: Uri?): String? {
    if (item == null || item.authority != MediaStore.AUTHORITY || item.pathSegments.size != 3) return null
    val id = item.lastPathSegment?.toLongOrNull() ?: return null
    if (id <= 0) return null
    val name = MediaStore.getVolumeName(item)
    return name.takeIf { item == MediaStore.Files.getContentUri(name, id) }
}

internal class StoredVolume(val uuid: String?, val primary: Boolean, val mounted: Boolean)

/**
 * Whether the one volume a storage tree id names by [volume], `primary` or a removable volume's identifier, is mounted.
 * Null when no volume or more than one matches.
 */
internal fun treeVolumeMounted(volume: String, volumes: List<StoredVolume>): Boolean? =
    volumes.singleOrNull { if (volume == "primary") it.primary else !it.primary && it.uuid.equals(volume, ignoreCase = true) }?.mounted

internal class TreeVolume(val name: String?, val primary: Boolean, val mounted: Boolean, val available: () -> Long?)

internal fun treeSpace(selected: () -> String?, volumes: () -> List<TreeVolume>): Long? {
    try {
        val name = selected()
        if (name.isNullOrBlank() || name == MediaStore.VOLUME_EXTERNAL || name == MediaStore.VOLUME_INTERNAL) return null
        val volume = volumes().singleOrNull { it.name == name } ?: return null
        if (!volume.mounted || volume.primary != (name == MediaStore.VOLUME_EXTERNAL_PRIMARY)) return null
        return volume.available()?.takeIf { it >= 0 }
    } catch (failure: Exception) {
        when (failure) {
            is SecurityException, is FileNotFoundException, is CancellationException -> throw failure
            is OperationCanceledException -> throw CancellationException("Space check cancelled", failure)
            else -> return null
        }
    }
}
