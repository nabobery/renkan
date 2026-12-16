package app.renkan.source

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * What crosses between Renkan and a running source. Transactions only say what is wanted. Answers,
 * which can be large or late, come through a [Line] sent along.
 */
internal object SourceProtocol {
    /** To the source's process: open package file, class names, source ID, settings, [IBinder] for fetching and a line for the outcome. */
    const val OPEN = IBinder.FIRST_CALL_TRANSACTION + 10

    /** To the source's process: number, [Kind], argument and a line for the answer. */
    const val CALL = IBinder.FIRST_CALL_TRANSACTION + 11

    /** To the source's process: number of a call nobody waits for any more. */
    const val CANCEL = IBinder.FIRST_CALL_TRANSACTION + 12

    /** To Renkan: number, [FetchRequest] and a line for the answer. */
    const val FETCH = IBinder.FIRST_CALL_TRANSACTION + 20

    /** To Renkan: number of a fetch nobody waits for any more. */
    const val ABORT = IBinder.FIRST_CALL_TRANSACTION + 21

    enum class Kind { Popular, Latest, Search, Chapters, Pages, Image, Abilities, Cover }
}

/**
 * One end of a pair of connected sockets. Unlike a pipe, [close] wakes a thread blocked on either
 * end, whichever process it is in, so nothing that stalls can hold up who waits for it.
 */
internal class Line(private val end: ParcelFileDescriptor) : Closeable {
    private var closed = false

    val input: InputStream = object : InputStream() {
        private val stream = FileInputStream(end.fileDescriptor)
        override fun read(): Int = stream.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = stream.read(bytes, offset, length)
        override fun close() = this@Line.close()
    }

    val output: OutputStream = object : OutputStream() {
        private val stream = FileOutputStream(end.fileDescriptor)
        override fun write(byte: Int) = stream.write(byte)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = stream.write(bytes, offset, length)
        override fun close() = this@Line.close()
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            // Before closing, which by itself would leave a blocked thread blocked.
            try {
                Os.shutdown(end.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
                // The other end is gone.
            }
            end.close()
        }
    }

    companion object {
        /** The end of a line that other code sent, or null for anything else, which [close] might not release. */
        fun receive(end: ParcelFileDescriptor): Line? {
            val isSocket = try {
                OsConstants.S_ISSOCK(Os.fstat(end.fileDescriptor).st_mode)
            } catch (_: ErrnoException) {
                false
            }
            if (isSocket) return Line(end)
            end.close()
            return null
        }

        /** A line, and the end to send to the other process and close here afterwards. */
        fun open(): Pair<Line, ParcelFileDescriptor> = ParcelFileDescriptor.createSocketPair().let { (ours, theirs) -> Line(ours) to theirs }
    }
}
