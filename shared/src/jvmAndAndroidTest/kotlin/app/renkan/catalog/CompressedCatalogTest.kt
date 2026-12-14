package app.renkan.catalog

import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.sample
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.CatalogFixtures.store
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class CompressedCatalogTest {

    private val expected = (CatalogDecoder.decode(sample) as CatalogDecoding.Decoded).catalog

    private fun decoded(compressed: ByteArray, limits: CatalogLimits = CatalogLimits()): SourceCatalog =
        when (val result = CompressedCatalog.decode(compressed, limits)) {
            is CatalogDecoding.Decoded -> result.catalog
            is CatalogDecoding.Rejected -> fail("Rejected: ${result.problem}")
        }

    private fun problem(compressed: ByteArray, limits: CatalogLimits = CatalogLimits()): CatalogProblem =
        when (val result = CompressedCatalog.decode(compressed, limits)) {
            is CatalogDecoding.Decoded -> fail("Decoded: ${result.catalog}")
            is CatalogDecoding.Rejected -> result.problem
        }

    private fun gzip(data: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }.toByteArray()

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

    /** Raw deflate data ending at a byte boundary without a final block, so more blocks can follow. */
    private fun syncFlushed(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            do {
                val count = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
                out.write(buffer, 0, count)
            } while (count == buffer.size)
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun littleEndian(value: Long, bytes: Int) = ByteArray(bytes) { (value ushr (8 * it)).toByte() }

    private fun crc(data: ByteArray, length: Int = data.size) = CRC32().apply { update(data, 0, length) }.value

    /** One gzip member written field by field. */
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
    fun gzipMemberDecodesToTheSameCatalogAsItsContents() {
        assertEquals(expected, decoded(gzip(sample)))
        assertEquals(expected, decoded(member()))
    }

    @Test
    fun optionalHeaderFieldsAreSkipped() {
        val name = "index.pb".encodeToByteArray() + 0
        val comment = "comment".encodeToByteArray() + 0
        val extra = littleEndian(6, 2) + byteArrayOf(0x41, 0x42, 2, 0, 9, 9)
        assertEquals(expected, decoded(member(flags = 0x01)))
        assertEquals(expected, decoded(member(flags = 0x04 or 0x08 or 0x10, optional = extra + name + comment)))
        assertEquals(expected, decoded(member(flags = 0x02 or 0x08, optional = name, headerCrc = { crc(it) and 0xFFFF })))
        assertEquals(CatalogProblem.ChecksumMismatch, problem(member(flags = 0x02, headerCrc = { (crc(it) + 1) and 0xFFFF })))
    }

    @Test
    fun headersOtherThanOneDeflateMemberAreRejected() {
        assertEquals(CatalogProblem.NotGzip, problem(sample))
        assertEquals(CatalogProblem.NotGzip, problem(byteArrayOf(0x1F, 0x8C.toByte()) + member().copyOfRange(2, member().size)))
        assertEquals(CatalogProblem.UnsupportedGzip, problem(member(method = 7)))
        listOf(0x20, 0x40, 0x80).forEach { reserved -> assertEquals(CatalogProblem.UnsupportedGzip, problem(member(flags = reserved))) }
        assertEquals(CatalogProblem.CompressedTruncated, problem(byteArrayOf()))
        assertEquals(CatalogProblem.CompressedTruncated, problem(byteArrayOf(0x1F)))
        assertEquals(CatalogProblem.CompressedTruncated, problem(member(flags = 0x08, optional = "unterminated".encodeToByteArray(), body = byteArrayOf(), crc = 0, size = 0).copyOf(22)))
        assertEquals(CatalogProblem.CompressedTruncated, problem(member(flags = 0x04, optional = littleEndian(60_000, 2), body = byteArrayOf())))
    }

    @Test
    fun everyCutIsRejected() {
        val compressed = member()
        for (length in 0 until compressed.size) {
            assertIs<CatalogDecoding.Rejected>(CompressedCatalog.decode(compressed.copyOf(length)), "Prefix of $length bytes")
        }
        assertEquals(CatalogProblem.CompressedTruncated, problem(compressed.copyOf(compressed.size - 1)))
        assertEquals(CatalogProblem.CompressedTruncated, problem(compressed.copyOf(compressed.size - 8)))
    }

    @Test
    fun trailerMustMatchWhatWasInflated() {
        assertEquals(CatalogProblem.ChecksumMismatch, problem(member(crc = crc(sample) xor 1)))
        assertEquals(CatalogProblem.SizeMismatch, problem(member(size = sample.size + 1L)))
        assertEquals(CatalogProblem.SizeMismatch, problem(member(size = 0xFFFF_FFFFL)))
    }

    @Test
    fun nothingMayFollowTheFirstMember() {
        assertEquals(CatalogProblem.TrailingData, problem(member() + 0))
        assertEquals(CatalogProblem.TrailingData, problem(member() + member()))
        assertEquals(CatalogProblem.TrailingData, problem(gzip(sample) + gzip(byteArrayOf())))
    }

    @Test
    fun damagedDeflateDataIsRejected() {
        assertEquals(CatalogProblem.CorruptCompressedData, problem(member(body = byteArrayOf(0x07, 0, 0, 0))))
        assertEquals(CatalogProblem.CorruptCompressedData, problem(member(body = ByteArray(64) { -1 })))
        assertEquals(CatalogProblem.CompressedTruncated, problem(member(body = rawDeflate(sample).let { it.copyOf(it.size / 2) })))
    }

    @Test
    fun limitsAdmitTheirBoundAndRejectOneMore() {
        val compressed = member()
        assertEquals(expected, decoded(compressed, CatalogLimits(maxCompressedBytes = compressed.size)))
        assertEquals(CatalogProblem.CompressedTooLarge(compressed.size - 1), problem(compressed, CatalogLimits(maxCompressedBytes = compressed.size - 1)))
        assertEquals(expected, decoded(compressed, CatalogLimits(maxInflatedBytes = sample.size)))
        assertEquals(CatalogProblem.InflatedTooLarge(sample.size - 1), problem(compressed, CatalogLimits(maxInflatedBytes = sample.size - 1)))
    }

    @Test
    fun smallLimitsAdmitAnExpandingIndexExactlyAndRejectOneByteLess() {
        val expanding = store(listOf(extension("app.example", listOf(source(1, name = "a".repeat(4_000))))))
        val compressed = member(data = expanding)
        val expected = (CatalogDecoder.decode(expanding) as CatalogDecoding.Decoded).catalog
        assertTrue(compressed.size * 10 < expanding.size, "${compressed.size} bytes inflate to ${expanding.size}")
        assertEquals(expected, decoded(compressed, CatalogLimits(maxInflatedBytes = expanding.size)))
        assertEquals(CatalogProblem.InflatedTooLarge(expanding.size - 1), problem(compressed, CatalogLimits(maxInflatedBytes = expanding.size - 1)))
        assertEquals(expected, decoded(compressed, CatalogLimits(maxInflatedBytes = Int.MAX_VALUE)))
        assertEquals(this.expected, decoded(member(), CatalogLimits(maxInflatedBytes = Int.MAX_VALUE)))
    }

    /**
     * Valid output followed by an invalid block. Inflation produces at most one byte past the limit, so
     * damage two or more bytes beyond it is never reached. Damage right after that byte may be found in
     * the same request, and either rejection is acceptable.
     */
    @Test
    fun inflationProducesNoMoreThanOneBytePastTheLimit() {
        val limit = 100
        val invalidBlock = byteArrayOf(0x07, 0, 0, 0)
        fun damagedAfter(valid: Int) = member(data = ByteArray(valid) { (it * 31).toByte() }, body = syncFlushed(ByteArray(valid) { (it * 31).toByte() }) + invalidBlock)
        listOf(limit + 2, limit + 3, 1_000, 60_000).forEach { valid ->
            assertEquals(CatalogProblem.InflatedTooLarge(limit), problem(damagedAfter(valid), CatalogLimits(maxInflatedBytes = limit)), "$valid valid bytes")
        }
        val atOnePast = problem(damagedAfter(limit + 1), CatalogLimits(maxInflatedBytes = limit))
        assertTrue(atOnePast == CatalogProblem.InflatedTooLarge(limit) || atOnePast == CatalogProblem.CorruptCompressedData, "$atOnePast")
        assertEquals(CatalogProblem.CorruptCompressedData, problem(damagedAfter(limit), CatalogLimits(maxInflatedBytes = limit)))
        assertEquals(CatalogProblem.CorruptCompressedData, problem(damagedAfter(limit - 1), CatalogLimits(maxInflatedBytes = limit)))
    }

    @Test
    fun expansionStopsAtTheLimitWhateverTheTrailerClaims() {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        val body = ByteArrayOutputStream()
        try {
            val zeros = ByteArray(1024 * 1024)
            val buffer = ByteArray(8192)
            repeat(64) {
                deflater.setInput(zeros)
                while (!deflater.needsInput()) body.write(buffer, 0, deflater.deflate(buffer))
            }
            deflater.finish()
            while (!deflater.finished()) body.write(buffer, 0, deflater.deflate(buffer))
        } finally {
            deflater.end()
        }
        val bomb = member(data = byteArrayOf(), body = body.toByteArray(), crc = 0, size = 16)
        assertEquals(CatalogProblem.InflatedTooLarge(CatalogLimits().maxInflatedBytes), problem(bomb))
    }

    @Test
    fun problemsInTheInflatedIndexAreReported() {
        assertEquals(CatalogProblem.InvalidFieldNumber("store"), problem(gzip(byteArrayOf(0))))
    }

    @Test
    fun everySingleByteChangeIsDecodedOrRejected() {
        val compressed = member()
        for (position in compressed.indices) {
            for (value in 0..255) {
                val changed = compressed.copyOf()
                changed[position] = value.toByte()
                when (val result = CompressedCatalog.decode(changed)) {
                    is CatalogDecoding.Decoded -> assertEquals(expected, result.catalog, "Byte $position set to $value")
                    is CatalogDecoding.Rejected -> Unit
                }
            }
        }
    }
}
