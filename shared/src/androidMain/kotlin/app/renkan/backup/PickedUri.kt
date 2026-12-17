package app.renkan.backup

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.FileNotFoundException
import java.io.InputStream
import kotlin.concurrent.thread
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A document chosen with the system picker. It is read with the temporary access that came with the
 * choice, and no lasting access is taken. The size is that of the opened file, or what the provider
 * says when it hands over a pipe.
 */
class PickedUri(private val resolver: ContentResolver, private val uri: Uri) : PickedBackup {

    /** Can be closed by the reader and by cancelling at the same time, which a descriptor itself can't. */
    private class PickedDescriptor(opened: ParcelFileDescriptor) : ParcelFileDescriptor(opened) {
        @Synchronized
        override fun close() = super.close()
    }

    private class Opened(val descriptor: ParcelFileDescriptor, val size: Long?)

    /** Closes the file when the caller is cancelled, whether it is open by then or only later. */
    private class Opening {
        val signal = CancellationSignal()
        private var descriptor: ParcelFileDescriptor? = null
        private var isCancelled = false

        @Synchronized
        fun opened(descriptor: ParcelFileDescriptor) {
            if (isCancelled) throw OperationCanceledException()
            this.descriptor = descriptor
        }

        fun cancel() {
            val opened = synchronized(this) {
                isCancelled = true
                descriptor
            }
            try {
                opened?.close()
            } finally {
                signal.cancel()
            }
        }
    }

    override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T {
        val opened = open()
        return ParcelFileDescriptor.AutoCloseInputStream(opened.descriptor).use { block(it, opened.size) }
    }

    /**
     * Asks the provider on a thread of its own. A provider may ignore being cancelled, and can't be told to
     * stop while its answer about the size is read, so a cancelled caller leaves the thread behind, but
     * no open file.
     */
    private suspend fun open(): Opened = suspendCancellableCoroutine { waiting ->
        val opening = Opening()
        waiting.invokeOnCancellation { opening.cancel() }
        thread(isDaemon = true, name = "backup-open") {
            val opened = try {
                open(opening)
            } catch (failure: Exception) {
                waiting.resumeWithException(failure)
                return@thread
            }
            waiting.resume(opened) { _, late, _ -> late.descriptor.close() }
        }
    }

    private fun open(opening: Opening): Opened {
        val opened = resolver.openFileDescriptor(uri, "r", opening.signal) ?: throw FileNotFoundException("The provider cannot open the file.")
        val descriptor = PickedDescriptor(opened)
        try {
            opening.opened(descriptor)
            return Opened(descriptor, descriptor.statSize.takeIf { it >= 0 } ?: providedSize(opening.signal))
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
    }

    private fun providedSize(signal: CancellationSignal): Long? =
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null, signal)?.use { row ->
            if (row.moveToFirst() && !row.isNull(0)) row.getLong(0).takeIf { it >= 0 } else null
        }
}
