package app.renkan.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.OsConstants
import app.renkan.library.index.BlockingCalls
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal class AndroidTreeDocuments(
    private val resolver: ContentResolver,
    reference: String,
    private val calls: BlockingCalls,
    private val availableBytes: (Uri) -> Long?,
) : TreeDocuments {
    constructor(context: Context, reference: String, calls: BlockingCalls) :
        this(context.contentResolver, reference, calls, AndroidTreeSpace(context, calls)::available)

    private val tree = Uri.parse(reference).also {
        require(it.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(it))
    }
    private val root = DocumentsContract.getTreeDocumentId(tree)
    private fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    override fun available() = availableBytes(tree)?.takeIf { it >= 0 }

    override fun children(limit: Int): Map<String, String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        val signal = CancellationSignal()
        val rows = calls.run(signal::cancel) { resolver.query(children, columns, null, null, null, signal) } ?: throw IOException()
        return rows.use {
            val result = mutableMapOf<String, String>()
            while (it.moveToNext()) {
                calls.checkpoint()
                if (result.size >= limit) throw CopyRefused(CopyResult.TooLarge)
                val id = it.getString(0)
                if (id.isNullOrBlank() || id == root || id in result) throw IOException()
                result[id] = if (it.getString(2) == Document.MIME_TYPE_DIR) "" else it.getString(1).orEmpty()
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

    // SAF has no conditional delete. A provider can replace the document after the last read.
    override fun deleteIfUnchanged(id: String, digest: String) = false
}
