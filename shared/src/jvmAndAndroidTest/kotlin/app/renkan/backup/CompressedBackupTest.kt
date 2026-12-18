package app.renkan.backup

import app.renkan.backup.BackupProblem.*
import app.renkan.catalog.proto
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

class CompressedBackupTest {

    private val sample = proto {
        series(1, "key") { text(3, "Title"); chapter("c") { float(9, 42.1f) } }
        source(1, "Source")
    }

    /** Hands out at most [step] bytes and records whether it was closed. */
    private class Stream(bytes: ByteArray, private val step: Int = Int.MAX_VALUE) : FilterInputStream(ByteArrayInputStream(bytes)) {
        var taken = 0L
            private set
        var isClosed = false
            private set

        override fun read(): Int = super.read().also { if (it >= 0) taken++ }
        override fun read(into: ByteArray, offset: Int, count: Int): Int = super.read(into, offset, minOf(count, step)).also { if (it > 0) taken += it }
        override fun close() {
            isClosed = true
            super.close()
        }
    }

    private suspend fun decodeFile(bytes: ByteArray, limits: BackupLimits = BackupLimits(), step: Int = Int.MAX_VALUE): BackupDecoding {
        val stream = Stream(bytes, step)
        return CompressedBackup(limits).decode { stream }.also { assertTrue(stream.isClosed) }
    }

    private suspend fun refusal(bytes: ByteArray, limits: BackupLimits = BackupLimits()): BackupProblem =
        when (val result = decodeFile(bytes, limits)) {
            is BackupDecoding.Refused -> result.problem
            else -> fail("Not refused: $result")
        }

    private fun rawDeflate(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun littleEndian(value: Long, bytes: Int) = ByteArray(bytes) { (value ushr (8 * it)).toByte() }

    private fun crc(data: ByteArray) = CRC32().apply { update(data) }.value

    private fun member(
        data: ByteArray = sample,
        method: Int = 8,
        flags: Int = 0,
        optional: ByteArray = byteArrayOf(),
        headerCrc: ((ByteArray) -> Long)? = null,
        body: ByteArray = rawDeflate(data),
        crc: Long = crc(data),
        size: Long = data.size.toLong(),
    ): ByteArray {
        var header = byteArrayOf(0x1F, 0x8B.toByte(), method.toByte(), flags.toByte(), 1, 2, 3, 4, 0, 3) + optional
        headerCrc?.let { header += littleEndian(it(header), 2) }
        return header + body + littleEndian(crc, 4) + littleEndian(size, 4)
    }

    @Test
    fun gzipAndPlainFilesDecodeAlikeHoweverReadsAreSplit() = decoding {
        val expected = assertIs<BackupDecoding.Decoded>(decode(sample))
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(sample) } }.toByteArray()
        for (step in listOf(1, 2, 3, Int.MAX_VALUE)) {
            for (bytes in listOf(gzip, member())) assertEquals<BackupDecoding>(expected.copy(encoding = BackupEncoding.VerifiedGzip), decodeFile(bytes, step = step))
            assertEquals<BackupDecoding>(expected, decodeFile(sample, step = step))
        }
    }

    @Test
    fun optionalHeaderFieldsAreSkipped() = decoding {
        val name = "a.tachibk".encodeToByteArray() + 0
        val extra = littleEndian(3, 2) + byteArrayOf(1, 2, 3)
        assertIs<BackupDecoding.Decoded>(decodeFile(member(flags = 0x1C, optional = extra + name + name)))
        assertIs<BackupDecoding.Decoded>(decodeFile(member(flags = 0x0A, optional = name, headerCrc = { crc(it) and 0xFFFF })))
        assertEquals(ChecksumMismatch, refusal(member(flags = 0x02, headerCrc = { (crc(it) + 1) and 0xFFFF })))
        assertEquals(UnsupportedGzip, refusal(member(flags = 0x20)))
        assertEquals(UnsupportedGzip, refusal(member(method = 7)))
    }

    @Test
    fun emptyJsonAndUnrelatedFilesAreRefused() = decoding {
        assertEquals(NotABackup, refusal(byteArrayOf()))
        assertEquals(Json, refusal("{\"version\":2}".encodeToByteArray()))
        assertIs<BackupDecoding.Refused>(decodeFile("PK\u0003\u0004 not a backup".encodeToByteArray()))
        assertEquals(NotABackup, refusal(member(data = byteArrayOf())))
    }

    /** A damaged gzip file is never read again as plain Protobuf. */
    @Test
    fun everyCutIsRefused() = decoding {
        val compressed = member()
        for (length in compressed.indices) assertIs<BackupDecoding.Refused>(decodeFile(compressed.copyOf(length)), "Prefix of $length bytes")
        for (length in 2 until compressed.size) assertEquals(CompressedTruncated, refusal(compressed.copyOf(length)), "Prefix of $length bytes")
    }

    @Test
    fun damagedDataAndTrailersAreRefused() = decoding {
        assertEquals(ChecksumMismatch, refusal(member(crc = crc(sample) xor 1)))
        assertEquals(SizeMismatch, refusal(member(size = sample.size + 1L)))
        assertEquals(TrailingData, refusal(member() + 0))
        assertEquals(TrailingData, refusal(member() + member()))
        assertEquals(CorruptCompressedData, refusal(member(body = byteArrayOf(0x07, 0, 0, 0))))
    }

    @Test
    fun byteLimitsAdmitTheirBoundAndRefuseOneMore() = decoding {
        val compressed = member()
        val size = compressed.size.toLong()
        assertIs<BackupDecoding.Decoded>(decodeFile(compressed, BackupLimits(maxCompressedBytes = size)))
        assertEquals(CompressedTooLarge(size - 1), refusal(compressed, BackupLimits(maxCompressedBytes = size - 1)))
        assertIs<BackupDecoding.Decoded>(decodeFile(compressed, BackupLimits(maxInflatedBytes = sample.size.toLong())))
        assertEquals(InflatedTooLarge(sample.size - 1L), refusal(compressed, BackupLimits(maxInflatedBytes = sample.size - 1L)))
        assertEquals(InflatedTooLarge(sample.size - 1L), refusal(sample, BackupLimits(maxInflatedBytes = sample.size - 1L)))
    }

    @Test
    fun theLargestByteLimitsRead() = decoding {
        val limits = BackupLimits(maxCompressedBytes = Long.MAX_VALUE, maxInflatedBytes = Long.MAX_VALUE)
        for (bytes in listOf(sample, member())) assertIs<BackupDecoding.Decoded>(decodeFile(bytes, limits))
    }

    /** An unknown field of 256 MiB of zeros in a small file, stopped at 1 MiB without reading the file to its end. */
    @Test
    fun expansionStopsAtTheLimit() = decoding {
        val length = 256 * 1024 * 1024
        val body = ByteArrayOutputStream()
        GZIPOutputStream(body).use { out ->
            out.write(proto { key(700, 2); rawVarint(length.toLong()) })
            val zeros = ByteArray(1024 * 1024)
            repeat(256) { out.write(zeros) }
        }
        val stream = Stream(body.toByteArray())
        assertTrue(body.size() < 1024 * 1024)
        val result = CompressedBackup(BackupLimits(maxInflatedBytes = 1024 * 1024)).decode { stream }
        assertEquals(BackupDecoding.Refused(InflatedTooLarge(1024 * 1024)), result)
        assertTrue(stream.taken < body.size() / 2, "Read ${stream.taken} of ${body.size()} bytes")
    }

    @Test
    fun readFailuresAreThrownAndTheStreamIsClosed() = decoding {
        var isClosed = false
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("gone")
            override fun close() { isClosed = true }
        }
        assertFailsWith<IOException> { CompressedBackup().decode { failing } }
        assertTrue(isClosed)
        assertFailsWith<IOException> { CompressedBackup().decode { throw IOException("revoked") } }
    }

    /** A whole file, one with a wrong size, one that is cut and one without gzip, each cancelled by the read of its last byte or its end. */
    @Test
    fun cancellationDuringTheLastReadReturnsNothingAndClosesTheStream() = decoding {
        val whole = member()
        val damaged = whole.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        for (bytes in listOf(whole, damaged, whole.copyOf(whole.size - 1), sample)) {
            lateinit var cancel: () -> Unit
            var reads = 0
            var returned: BackupDecoding? = null
            var isClosed = false
            val stream = object : FilterInputStream(ByteArrayInputStream(bytes)) {
                override fun read(into: ByteArray, offset: Int, count: Int): Int {
                    if (available() <= 1) cancel()
                    reads++
                    return super.read(into, offset, minOf(count, maxOf(1, available() - 1)))
                }
                override fun close() { isClosed = true }
            }
            val job = launch(start = CoroutineStart.LAZY) { returned = CompressedBackup().decode { stream } }
            cancel = { job.cancel() }
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(reads >= 2)
            assertNull(returned)
            assertTrue(isClosed)
        }
    }

    /** A name or comment in the header can fill the whole file. Nothing more is read once its reader is gone. */
    @Test
    fun cancellationEndsTheReadingOfALongGzipHeader() = decoding {
        for (flags in listOf(0x08, 0x10, 0x18)) {
            lateinit var cancel: () -> Unit
            var reads = 0
            var readsAfterCancelling = 0
            var isClosed = false
            val start = byteArrayOf(0x1F, 0x8B.toByte(), 8, flags.toByte(), 0, 0, 0, 0, 0, 3)
            val stream = object : InputStream() {
                override fun read(): Int = throw AssertionError("Read in blocks")
                override fun read(into: ByteArray, offset: Int, count: Int): Int {
                    if (reads > 3) readsAfterCancelling++
                    if (reads == 3) cancel()
                    val length = minOf(count, start.size)
                    if (reads++ == 0) start.copyInto(into, offset, 0, length) else into.fill(1, offset, offset + length)
                    return length
                }
                override fun close() { isClosed = true }
            }
            var returned: BackupDecoding? = null
            val job = launch(start = CoroutineStart.LAZY) { returned = BackupFile(BackupLimits(maxCompressedBytes = 100_000), readsAidoku = false).decode { stream } }
            cancel = { job.cancel() }
            job.join()
            assertTrue(job.isCancelled)
            assertNull(returned)
            assertTrue(isClosed)
            assertEquals(0, readsAfterCancelling)
        }
    }
}
