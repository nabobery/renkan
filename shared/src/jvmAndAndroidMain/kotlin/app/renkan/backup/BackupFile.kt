package app.renkan.backup

import app.renkan.backup.BackupProblem.AidokuDisabled
import app.renkan.backup.BackupProblem.UnsupportedMarkup
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Decodes a backup file of any supported app. Its first bytes choose the format, never its name, and a
 * file that fails as one format is not read again as another. Bytes before the format's own are not
 * skipped, because an Android backup can start with them.
 *
 * A raw Android backup whose unknown field 12 starts with `list` and two digits looks like a property
 * list and is refused. Inside gzip it decodes.
 *
 * With [readsAidoku] false, a file that starts like one of Aidoku's is refused as [AidokuDisabled] from
 * those bytes alone. It is never read as an Android backup instead.
 *
 * [decode] closes the stream `open` returns, on every path. A read that blocks delays cancellation, so
 * pass a local copy that does not change. `open`'s and the stream's failures are thrown.
 */
class BackupFile(private val limits: BackupLimits = BackupLimits(), private val readsAidoku: Boolean = true) {

    /** [sourceApp] matters only for an Android backup. */
    suspend fun decode(sourceApp: AndroidBackupApp? = null, open: () -> InputStream): BackupDecoding = withContext(Dispatchers.IO) {
        open().use { stream ->
            val start = stream.start()
            val whole = Prefixed(start, stream)
            when {
                start.firstOrNull() == '<'.code.toByte() -> BackupDecoding.Refused(UnsupportedMarkup)
                AidokuHeader.container(start) != null ->
                    if (readsAidoku) AidokuBackupDecoder(JavaCanonicalText, limits).decode(whole::read) else BackupDecoding.Refused(AidokuDisabled)
                else -> CompressedBackup(limits).decodeOpened(whole, sourceApp)
            }
        }
    }

    /** The first bytes, at most eight and no more reads than it takes to choose a format. */
    private suspend fun InputStream.start(): ByteArray {
        val bytes = ByteArray(AidokuHeader.BYTES)
        var size = 0
        while (AidokuHeader.needsMore(bytes, size)) {
            currentCoroutineContext().ensureActive()
            val read = read(bytes, size, bytes.size - size)
            if (read == -1) break
            check(read > 0) { "The stream returned no bytes." }
            size += read
        }
        return bytes.copyOf(size)
    }

    /** Returns [start] again before the rest of [stream]. */
    private class Prefixed(private val start: ByteArray, private val stream: InputStream) : InputStream() {
        private var position = 0

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(into: ByteArray, offset: Int, count: Int): Int {
            if (position == start.size) return stream.read(into, offset, count)
            val length = minOf(count, start.size - position)
            start.copyInto(into, offset, position, position + length)
            position += length
            return length
        }
    }
}
