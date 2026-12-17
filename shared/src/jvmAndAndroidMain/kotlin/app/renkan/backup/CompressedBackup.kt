package app.renkan.backup

import app.renkan.backup.BackupProblem.ChecksumMismatch
import app.renkan.backup.BackupProblem.CompressedTooLarge
import app.renkan.backup.BackupProblem.CompressedTruncated
import app.renkan.backup.BackupProblem.CorruptCompressedData
import app.renkan.backup.BackupProblem.SizeMismatch
import app.renkan.backup.BackupProblem.TrailingData
import app.renkan.backup.BackupProblem.UnsupportedGzip
import java.io.Closeable
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Decodes a backup file, with or without gzip. The bytes decide which, never the file's name, and a
 * damaged gzip file is not read again as anything else.
 *
 * [decode] closes the stream `open` returns, on every path. A read that blocks delays cancellation, so
 * pass a local copy that does not change. `open`'s and the stream's failures are thrown.
 */
class CompressedBackup(private val limits: BackupLimits = BackupLimits()) {
    suspend fun decode(sourceApp: AndroidBackupApp? = null, open: () -> InputStream): BackupDecoding = withContext(Dispatchers.IO) {
        open().use { stream -> decodeOpened(stream, sourceApp) }
    }

    /** Leaves [stream] open and reads it on the caller's thread. */
    internal suspend fun decodeOpened(stream: InputStream, sourceApp: AndroidBackupApp?): BackupDecoding =
        FileBackupInput(stream, limits.maxCompressedBytes, currentCoroutineContext()).use { input ->
            val result = AndroidBackupDecoder(limits).decode(input, sourceApp)
            if (result is BackupDecoding.Decoded && input.isVerifiedGzip) result.copy(encoding = BackupEncoding.VerifiedGzip) else result
        }
}

/** Reads one gzip member, or the file itself when it has no gzip signature, through one fixed buffer. */
private class FileBackupInput(private val stream: InputStream, private val maxBytes: Long, private val context: CoroutineContext) : BackupInput, Closeable {

    private val buffer = ByteArray(BUFFER_BYTES)
    private var position = 0
    private var end = 0
    private var bytesReceived = 0L

    private var isStarted = false
    private var isFinished = false
    private var inflater: Inflater? = null

    /** True once the trailer matched and nothing followed it. */
    val isVerifiedGzip: Boolean get() = inflater != null && isFinished

    private val headerCrc = CRC32()
    private val contentCrc = CRC32()

    override fun read(into: ByteArray, offset: Int, count: Int): Int {
        if (!isStarted) {
            isStarted = true
            if (hasGzipSignature()) {
                readHeader()
                inflater = Inflater(true)
            }
        }
        if (isFinished) return -1
        return inflater?.let { inflate(it, into, offset, count) } ?: copy(into, offset, count)
    }

    override fun close() {
        inflater?.end()
    }

    private fun copy(into: ByteArray, offset: Int, count: Int): Int {
        if (position == end && !fill()) return -1
        val length = minOf(count, end - position)
        buffer.copyInto(into, offset, position, position + length)
        position += length
        return length
    }

    private fun inflate(inflater: Inflater, into: ByteArray, offset: Int, count: Int): Int {
        while (true) {
            if (inflater.needsInput()) {
                if (position == end && !fill()) reject(CompressedTruncated)
                inflater.setInput(buffer, position, end - position)
                position = end
            }
            val length = try {
                inflater.inflate(into, offset, count)
            } catch (_: DataFormatException) {
                reject(CorruptCompressedData)
            }
            if (length > 0) {
                contentCrc.update(into, offset, length)
                return length
            }
            if (inflater.finished()) {
                position = end - inflater.remaining
                readTrailer(inflater.bytesWritten)
                isFinished = true
                return -1
            }
            if (inflater.needsDictionary() || !inflater.needsInput()) reject(CorruptCompressedData)
        }
    }

    /** Looks at the first two bytes without taking them. */
    private fun hasGzipSignature(): Boolean {
        while (end < 2) if (!fill()) return false
        return buffer[0] == 0x1F.toByte() && buffer[1] == 0x8B.toByte()
    }

    private fun readHeader() {
        repeat(2) { headerByte() }
        if (headerByte() != DEFLATE) reject(UnsupportedGzip)
        val flags = headerByte()
        if (flags and RESERVED != 0) reject(UnsupportedGzip)
        repeat(6) { headerByte() }
        if (flags and EXTRA != 0) repeat(headerByte() or (headerByte() shl 8)) { headerByte() }
        if (flags and NAME != 0) skipPastZero()
        if (flags and COMMENT != 0) skipPastZero()
        if (flags and HEADER_CRC != 0) {
            val expected = headerCrc.value and 0xFFFF
            if (number(2) != expected) reject(ChecksumMismatch)
        }
    }

    private fun readTrailer(inflatedBytes: Long) {
        if (number(4) != contentCrc.value) reject(ChecksumMismatch)
        if (number(4) != inflatedBytes and 0xFFFF_FFFFL) reject(SizeMismatch)
        if (position < end || fill()) reject(TrailingData)
    }

    private fun skipPastZero() {
        do { val byte = headerByte() } while (byte != 0)
    }

    private fun headerByte(): Int = byte().also(headerCrc::update)

    private fun number(bytes: Int): Long = (0 until bytes).fold(0L) { value, index -> value or (byte().toLong() shl (8 * index)) }

    private fun byte(): Int {
        if (position == end && !fill()) reject(CompressedTruncated)
        return buffer[position++].toInt() and 0xFF
    }

    /** Adds bytes after those not taken yet. False at the end of the file. */
    private fun fill(): Boolean {
        if (position == end) {
            position = 0
            end = 0
        }
        val wanted = minOf(buffer.size - end - 1L, maxBytes - bytesReceived).toInt() + 1
        // A gzip header, or blocks without content, can take the whole file before a byte is returned.
        context.ensureActive()
        val count = stream.read(buffer, end, wanted)
        if (count == -1) return false
        check(count > 0) { "The stream returned no bytes." }
        end += count
        bytesReceived += count
        if (bytesReceived > maxBytes) reject(CompressedTooLarge(maxBytes))
        return true
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val DEFLATE = 8
        const val HEADER_CRC = 0x02
        const val EXTRA = 0x04
        const val NAME = 0x08
        const val COMMENT = 0x10
        const val RESERVED = 0xE0
    }
}
