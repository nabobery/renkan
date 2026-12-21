package app.renkan.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/** Opens one document per way a provider can behave, named by the last part of the address. */
class PickedFileProvider : ContentProvider() {

    /** The only way to open a document that passes the caller's [signal] on. */
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?) =
        AssetFileDescriptor(open(uri, signal), 0, AssetFileDescriptor.UNKNOWN_LENGTH)

    private fun open(uri: Uri, signal: CancellationSignal?): ParcelFileDescriptor = when (uri.lastPathSegment) {
        BACKUP -> ParcelFileDescriptor.open(File(context!!.cacheDir, BACKUP), ParcelFileDescriptor.MODE_READ_ONLY)
        FILE -> {
            val file = File(context!!.cacheDir, "picked-file").apply { writeBytes(CONTENT) }
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { file.delete() }
        }
        PIPE, SIZED_PIPE, EMPTY_SIZED_PIPE -> pipe { output -> output.write(CONTENT) }
        SHORT_PIPE -> pipe { output -> output.write(CONTENT, 0, CONTENT.size - 1) }
        FAILING_PIPE -> {
            val (reading, writing) = ParcelFileDescriptor.createReliablePipe()
            ParcelFileDescriptor.AutoCloseOutputStream(writing.dup()).use { it.write(CONTENT) }
            writing.closeWithError("The connection ended.")
            reading
        }
        STALLED_READ -> unfinishedPipe().also { stalled.complete(Unit) }
        STALLED_ROW -> unfinishedPipe()
        SLOW_CLOSE_ROW, SLOW_CLOSE_READ -> SlowToClose(unfinishedPipe()).also { slowToClose = it }
        STALLED_OPEN -> {
            stallUntilCancelled(signal)
        }
        else -> throw SecurityException("Access ended.")
    }

    private fun stallUntilCancelled(signal: CancellationSignal?): Nothing {
        val cancelled = CountDownLatch(1)
        signal!!.setOnCancelListener(cancelled::countDown)
        stalled.complete(Unit)
        cancelled.await()
        throw OperationCanceledException()
    }

    private fun unfinishedPipe(): ParcelFileDescriptor {
        val (reading, writing) = ParcelFileDescriptor.createPipe()
        stalledWriter = writing
        return reading
    }

    private fun pipe(write: (OutputStream) -> Unit): ParcelFileDescriptor {
        val (reading, writing) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseOutputStream(writing).use(write)
        return reading
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?, signal: CancellationSignal?): Cursor {
        val sizes = object : MatrixCursor(arrayOf(OpenableColumns.SIZE)) {
            override fun onMove(oldPosition: Int, newPosition: Int): Boolean =
                when (uri.lastPathSegment) {
                    STALLED_ROW, SLOW_CLOSE_ROW -> {
                        stalled.complete(Unit)
                        rowRelease.await()
                        false
                    }
                    else -> super.onMove(oldPosition, newPosition)
                }
        }
        return sizes.apply { addRow(arrayOf<Any?>(when (uri.lastPathSegment) { SIZED_PIPE, SHORT_PIPE -> CONTENT.size.toLong(); EMPTY_SIZED_PIPE -> 0L; else -> null })) }
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor =
        query(uri, projection, selection, selectionArgs, sortOrder, null)

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

    /** Waits in its first closing for a second one, which must not come before the first ended. */
    class SlowToClose(opened: ParcelFileDescriptor) : ParcelFileDescriptor(opened) {
        val closing = CompletableDeferred<Unit>()
        val closedTwiceAtOnce = CountDownLatch(1)
        private val inClose = AtomicInteger()

        override fun close() {
            if (inClose.incrementAndGet() > 1) closedTwiceAtOnce.countDown()
            if (closing.complete(Unit)) closedTwiceAtOnce.await(1, TimeUnit.SECONDS)
            super.close()
            inClose.decrementAndGet()
        }
    }

    companion object {
        const val BACKUP = "picked-backup"
        const val SHORT_PIPE = "short-pipe"
        const val FILE = "file"
        const val PIPE = "pipe"
        const val SIZED_PIPE = "sized-pipe"
        const val EMPTY_SIZED_PIPE = "empty-sized-pipe"
        const val FAILING_PIPE = "failing-pipe"
        const val STALLED_READ = "stalled-read"
        const val STALLED_ROW = "stalled-row"
        const val SLOW_CLOSE_ROW = "slow-close-row"
        const val SLOW_CLOSE_READ = "slow-close-read"
        const val STALLED_OPEN = "stalled-open"
        const val REVOKED = "revoked"
        val CONTENT = ByteArray(1_000) { it.toByte() }

        /** Completes when the test's reader waits for the provider. */
        @Volatile var stalled = CompletableDeferred<Unit>()

        /** Lets a stalled row go on, which no cancelling does. Each test that stalls one sets its own. */
        @Volatile var rowRelease = CountDownLatch(1)

        @Volatile var slowToClose: SlowToClose? = null

        /** Kept open so that the read stays blocked. Writing to it fails once the reader has closed its end. */
        @Volatile var stalledWriter: ParcelFileDescriptor? = null
    }
}
