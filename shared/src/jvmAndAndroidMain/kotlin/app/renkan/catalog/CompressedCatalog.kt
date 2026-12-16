package app.renkan.catalog

import app.renkan.catalog.CatalogProblem.ChecksumMismatch
import app.renkan.catalog.CatalogProblem.CompressedTooLarge
import app.renkan.catalog.CatalogProblem.CompressedTruncated
import app.renkan.catalog.CatalogProblem.CorruptCompressedData
import app.renkan.catalog.CatalogProblem.InflatedTooLarge
import app.renkan.catalog.CatalogProblem.NotGzip
import app.renkan.catalog.CatalogProblem.SizeMismatch
import app.renkan.catalog.CatalogProblem.TrailingData
import app.renkan.catalog.CatalogProblem.UnsupportedGzip
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Decodes a repository index published as one gzip member, the form repositories serve.
 *
 * The compressed size is checked first. Each inflation request asks for at most one byte more than
 * [CatalogLimits.maxInflatedBytes] still allows, so no more than one byte past the limit is ever
 * inflated, and the declared size never sizes a buffer. The inflater may still find damaged data that
 * follows within the same request and report that instead. The member's CRC-32
 * and size must match what was inflated, and nothing may follow its trailer, so a cut or extended
 * download is rejected even where the Protobuf message would end cleanly.
 */
internal object CompressedCatalog {

    private const val HEADER_BYTES = 10
    private const val TRAILER_BYTES = 8
    private const val DEFLATE = 8
    private const val HEADER_CRC = 0x02
    private const val EXTRA = 0x04
    private const val NAME = 0x08
    private const val COMMENT = 0x10
    private const val RESERVED = 0xE0
    private const val CHUNK_BYTES = 64 * 1024

    fun decode(compressed: ByteArray, limits: CatalogLimits = CatalogLimits()): CatalogDecoding =
        inflated(compressed, limits) { CatalogDecoder.decode(it, limits) }

    /** Decodes the package list published at [index]'s separate list address, compressed as an index is. */
    fun decodeSeparateList(compressed: ByteArray, index: SourceCatalog, limits: CatalogLimits = CatalogLimits()): CatalogDecoding =
        inflated(compressed, limits) { CatalogDecoder.decodeSeparateList(it, index, limits) }

    private fun inflated(compressed: ByteArray, limits: CatalogLimits, decode: (ByteArray) -> CatalogDecoding): CatalogDecoding {
        val bytes = try {
            inflate(compressed, limits)
        } catch (rejection: CatalogRejection) {
            return CatalogDecoding.Rejected(rejection.problem)
        }
        return decode(bytes)
    }

    private fun inflate(compressed: ByteArray, limits: CatalogLimits): ByteArray {
        if (compressed.size > limits.maxCompressedBytes) reject(CompressedTooLarge(limits.maxCompressedBytes))
        if (compressed.isNotEmpty() && compressed[0] != 0x1F.toByte()) reject(NotGzip)
        if (compressed.size > 1 && compressed[1] != 0x8B.toByte()) reject(NotGzip)
        if (compressed.size < HEADER_BYTES) reject(CompressedTruncated)
        if (compressed[2].toInt() != DEFLATE) reject(UnsupportedGzip)
        val flags = compressed[3].toInt() and 0xFF
        if (flags and RESERVED != 0) reject(UnsupportedGzip)

        var position = HEADER_BYTES
        if (flags and EXTRA != 0) {
            position = within(compressed, position, 2)
            position = within(compressed, position, unsignedShort(compressed, position - 2))
        }
        if (flags and NAME != 0) position = afterTerminator(compressed, position)
        if (flags and COMMENT != 0) position = afterTerminator(compressed, position)
        if (flags and HEADER_CRC != 0) {
            val checked = position
            position = within(compressed, position, 2)
            val crc = CRC32().apply { update(compressed, 0, checked) }.value
            if (crc and 0xFFFF != unsignedShort(compressed, checked).toLong()) reject(ChecksumMismatch)
        }

        val output = BoundedBytes(limits.maxInflatedBytes)
        val inflater = Inflater(true)
        try {
            inflater.setInput(compressed, position, compressed.size - position)
            val chunk = ByteArray(CHUNK_BYTES)
            while (!inflater.finished()) {
                val consumedBefore = inflater.bytesRead
                val count = try {
                    inflater.inflate(chunk, 0, output.nextRequest(CHUNK_BYTES))
                } catch (_: DataFormatException) {
                    reject(CorruptCompressedData)
                }
                output.append(chunk, count)
                if (count == 0 && !inflater.finished()) {
                    if (inflater.needsInput()) reject(CompressedTruncated)
                    if (inflater.needsDictionary() || inflater.bytesRead == consumedBefore) reject(CorruptCompressedData)
                }
            }
            position = compressed.size - inflater.remaining
        } finally {
            inflater.end()
        }

        if (compressed.size - position < TRAILER_BYTES) reject(CompressedTruncated)
        val crc = CRC32().apply { update(output.bytes, 0, output.size) }.value
        if (crc != unsignedInt(compressed, position)) reject(ChecksumMismatch)
        if (output.size.toLong() != unsignedInt(compressed, position + 4)) reject(SizeMismatch)
        if (position + TRAILER_BYTES != compressed.size) reject(TrailingData)
        return output.bytes.copyOf(output.size)
    }

    private fun within(bytes: ByteArray, position: Int, count: Int): Int {
        if (count > bytes.size - position) reject(CompressedTruncated)
        return position + count
    }

    private fun afterTerminator(bytes: ByteArray, position: Int): Int {
        for (index in position until bytes.size) {
            if (bytes[index] == 0.toByte()) return index + 1
        }
        reject(CompressedTruncated)
    }

    private fun unsignedShort(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private fun unsignedInt(bytes: ByteArray, at: Int): Long =
        unsignedShort(bytes, at).toLong() or (unsignedShort(bytes, at + 2).toLong() shl 16)

    /** Collects inflated bytes, growing by doubling up to [limit]. */
    private class BoundedBytes(private val limit: Int) {
        var bytes = ByteArray(minOf(limit, CHUNK_BYTES))
            private set
        var size = 0
            private set

        /** The most bytes worth inflating next: up to [chunkBytes], and at most one past the limit. */
        fun nextRequest(chunkBytes: Int): Int {
            val remaining = limit - size
            return if (remaining >= chunkBytes) chunkBytes else remaining + 1
        }

        fun append(chunk: ByteArray, count: Int) {
            if (count > limit - size) reject(InflatedTooLarge(limit))
            if (size + count > bytes.size) {
                bytes = bytes.copyOf(maxOf(size + count, minOf(limit.toLong(), bytes.size * 2L).toInt()))
            }
            chunk.copyInto(bytes, size, 0, count)
            size += count
        }
    }
}
