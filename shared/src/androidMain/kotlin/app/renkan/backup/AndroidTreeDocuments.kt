package app.renkan.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.OsConstants
import app.renkan.library.index.BlockingCalls
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException

/**
 * A scheduled copy's folder on a document provider. [volumeMounted] says whether the tree's volume is mounted, or null
 * when it can't tell. A failed space check or listing reports [FolderGone] only as [treeFolderGone] decides.
 *
 * SAF has no conditional delete, so cleanup moves a copy into a private claim folder with
 * [DocumentsContract.moveDocument] and checks the moved document before it deletes it. A document without
 * [Document.FLAG_SUPPORTS_MOVE] and [Document.FLAG_SUPPORTS_DELETE] isn't claimed, and its copy stays.
 */
internal class AndroidTreeDocuments(
    private val resolver: ContentResolver,
    reference: String,
    private val calls: BlockingCalls,
    private val volumeMounted: (Uri) -> Boolean? = { null },
    private val availableBytes: (Uri) -> Long?,
) : TreeDocuments {
    constructor(context: Context, reference: String, calls: BlockingCalls) :
        this(context.contentResolver, reference, calls, AndroidTreeSpace(context, calls))

    private constructor(resolver: ContentResolver, reference: String, calls: BlockingCalls, space: AndroidTreeSpace) :
        this(resolver, reference, calls, space::volumeMounted, space::available)

    private val tree = Uri.parse(reference).also {
        require(it.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(it))
    }
    private val root = DocumentsContract.getTreeDocumentId(tree)
    private fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    override val supportsCopies = treeReportsSpace(Build.VERSION.SDK_INT, tree.authority)

    override fun available(): Long? {
        availableBytes(tree)?.takeIf { it >= 0 }?.let { return it }
        // Only a tree whose space could have been read can say its folder is gone.
        if (supportsCopies && tree == DocumentsContract.buildTreeDocumentUri(tree.authority, root) && gone()) throw FolderGone()
        return null
    }

    private fun gone(): Boolean = treeFolderGone({ volumeMounted(tree) }) {
        calls.run({}) { DocumentsContract.findDocumentPath(resolver, document(root)) }
    }

    override fun children(limit: Int): Map<String, String> = children(root, limit)

    override fun children(folder: String, limit: Int): Map<String, String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        val signal = CancellationSignal()
        val rows = try {
            calls.run(signal::cancel) { resolver.query(children, columns, null, null, null, signal) }
        } catch (missing: FileNotFoundException) {
            if (gone()) throw FolderGone()
            throw missing
        } ?: throw if (gone()) FolderGone() else IOException()
        return rows.use {
            val result = mutableMapOf<String, String>()
            while (it.moveToNext()) {
                calls.checkpoint()
                if (result.size >= limit) throw CopyRefused(CopyResult.TooLarge)
                val id = it.getString(0)
                if (id.isNullOrBlank() || id == root || id == folder || id in result) throw IOException()
                val name = it.getString(1).orEmpty()
                result[id] = if (it.getString(2) == Document.MIME_TYPE_DIR) "$name/" else name
            }
            val extras = it.extras
            if (extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true || extras?.getString(DocumentsContract.EXTRA_ERROR) != null) throw IOException()
            result
        }
    }

    override fun create(name: String): String {
        val uri = DocumentsContract.createDocument(resolver, document(root), "application/octet-stream", name) ?: throw IOException()
        val id = DocumentsContract.getDocumentId(uri)
        valid(id != root && uri == document(id))
        return id
    }

    private fun open(id: String, mode: String): ParcelFileDescriptor {
        val signal = CancellationSignal()
        return calls.run(signal::cancel) { resolver.openFileDescriptor(document(id), mode, signal) } ?: throw IOException()
    }

    override fun input(id: String): InputStream = ParcelFileDescriptor.AutoCloseInputStream(open(id, "r"))

    override fun output(id: String): OutputStream {
        val descriptor = open(id, "rw")
        try {
            valid(descriptor.statSize == 0L)
            return object : ParcelFileDescriptor.AutoCloseOutputStream(descriptor) {
                override fun write(bytes: ByteArray, offset: Int, length: Int) = writing { super.write(bytes, offset, length) }
                override fun close() = writing { super.close() }
            }
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
    }

    private inline fun writing(block: () -> Unit) {
        try {
            block()
        } catch (failure: IOException) {
            if ((failure.cause as? ErrnoException)?.errno == OsConstants.ENOSPC) throw CopyRefused(CopyResult.Full)
            throw failure
        }
    }

    override fun claimable(id: String): Boolean {
        val signal = CancellationSignal()
        val columns = arrayOf(Document.COLUMN_FLAGS)
        val flags = calls.run(signal::cancel) { resolver.query(document(id), columns, null, null, null, signal) }?.use {
            if (it.moveToFirst()) it.getInt(0) else null
        } ?: return false
        return flags and Document.FLAG_SUPPORTS_MOVE != 0 && flags and Document.FLAG_SUPPORTS_DELETE != 0
    }

    override fun createFolder(name: String): String {
        val uri = DocumentsContract.createDocument(resolver, document(root), Document.MIME_TYPE_DIR, name) ?: throw IOException()
        val id = DocumentsContract.getDocumentId(uri)
        valid(id != root && uri == document(id))
        // A provider may rename a document it creates. A claim folder is found again only by its own name.
        if (displayName(id) != name) {
            DocumentsContract.deleteDocument(resolver, uri)
            throw IOException()
        }
        return id
    }

    private fun displayName(id: String): String? {
        val signal = CancellationSignal()
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME)
        return calls.run(signal::cancel) { resolver.query(document(id), columns, null, null, null, signal) }?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    override fun move(id: String, folder: String): String {
        val uri = DocumentsContract.moveDocument(resolver, document(id), document(root), document(folder)) ?: throw IOException()
        val moved = DocumentsContract.getDocumentId(uri)
        valid(moved != root && moved != folder && uri == document(moved))
        return moved
    }

    override fun delete(id: String) {
        valid(id != root)
        if (!DocumentsContract.deleteDocument(resolver, document(id))) throw IOException()
    }
}

/**
 * Whether a tree's folder reads as missing: [locate] throws [FileNotFoundException] while the volume reads as mounted
 * before and after it. `ExternalStorageProvider` also throws it for a failed `stat` or, from Android 15, a path it
 * failed to resolve, so this doesn't prove the folder is gone. [locate] stands for [DocumentsContract.findDocumentPath] on the tree's own document. A
 * `DocumentsProvider` answers that call with the exception only when its own lookup throws it. `ContentResolver.query`
 * can't tell: the provider turns a missing document into a null cursor, as the resolver does a provider that died. A
 * path, no answer, a provider that failed or a volume that isn't known to be mounted leaves it undetermined.
 */
internal fun treeFolderGone(volumeMounted: () -> Boolean?, locate: () -> Any?): Boolean {
    if (volumeMounted() != true) return false
    try {
        locate()
    } catch (_: FileNotFoundException) {
        return volumeMounted() == true
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
    }
    return false
}
