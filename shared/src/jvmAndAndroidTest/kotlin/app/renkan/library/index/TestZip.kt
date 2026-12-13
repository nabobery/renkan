package app.renkan.library.index

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Writes ZIP archives byte by byte, so tests control duplicate names, checksums, flags and the
 * end records, including ones that standard writers refuse to produce.
 */
object TestZip {

    const val STORED = 0
    const val DEFLATED = 8
    const val BZIP2 = 12
    const val UTF8_NAMES = 0x800
    const val ENCRYPTED = 0x1
    const val DATA_DESCRIPTOR = 0x8
    const val FAT = 0
    const val UNIX = 3
    const val LOCAL_HEADER = 0x04034b50
    const val REGULAR_FILE = 0b1000_000_110_100_100
    const val SYMBOLIC_LINK = 0b1010_000_111_111_111

    /** How a data descriptor follows the payload of an entry with general purpose bit 3. */
    enum class Descriptor(val signed: Boolean, val zip64: Boolean) {
        Signed(true, false),
        Unsigned(false, false),

        /** Sizes of eight bytes, announced by a ZIP64 extra field in the local header. */
        Signed64(true, true),
        Unsigned64(false, true),
    }

    /**
     * [compressed] replaces the bytes that [method] would produce from [data]. [nameBytes] are
     * written as the name. [compressedSize] replaces the payload's length in both headers, and
     * [headerOffsetDelta] moves the local header offset that the directory records. With
     * [descriptor], both headers set bit 3, the local header leaves checksum and sizes empty and the
     * descriptor follows the payload. [descriptorCrc] replaces its checksum and [descriptorLength]
     * keeps only its first bytes. The `local` values replace what the local header alone records.
     */
    class Entry(
        val name: String,
        val data: ByteArray,
        val method: Int = STORED,
        val crc: Long = crcOf(data),
        val size: Long = data.size.toLong(),
        val flags: Int = UTF8_NAMES,
        val unixMode: Int = REGULAR_FILE,
        val compressed: ByteArray? = null,
        val nameBytes: ByteArray = name.encodeToByteArray(),
        val madeBy: Int = UNIX,
        val localSignature: Int = LOCAL_HEADER,
        val compressedSize: Long? = null,
        val headerOffsetDelta: Int = 0,
        val descriptor: Descriptor? = null,
        val descriptorCrc: Long = crc,
        val descriptorLength: Int? = null,
        val localNameBytes: ByteArray = nameBytes,
        val localFlags: Int? = null,
        val localMethod: Int = method,
        val localCrc: Long = crc,
        val localSize: Long = size,
    ) {
        val centralFlags: Int get() = if (descriptor != null) flags or DATA_DESCRIPTOR else flags
    }

    /** Choices about the records after the entries. */
    data class Layout(
        val prefix: ByteArray = ByteArray(0),
        val zip64: Boolean = false,
        val declaredEntries: Int? = null,
        val directorySizeDelta: Int = 0,
        val gapAfterDirectory: Int = 0,
        val diskNumber: Int = 0,
        val comment: ByteArray = ByteArray(0),
        val commentLengthDelta: Int = 0,
        val zip64RecordSizeDelta: Int = 0,
    )

    fun crcOf(data: ByteArray): Long = CRC32().apply { update(data) }.value

    fun archive(entries: List<Entry>, layout: Layout = Layout()): ByteArray {
        val body = ByteArrayOutputStream()
        val payloads = entries.map { it.compressed ?: if (it.method == DEFLATED) deflate(it.data) else it.data }
        val offsets = entries.zip(payloads) { entry, payload ->
            val offset = body.size()
            val name = entry.localNameBytes
            val descriptor = entry.descriptor
            val compressedSize = entry.compressedSize ?: payload.size.toLong()
            val extra = if (descriptor?.zip64 == true) bytes(20) { putShort(1).putShort(16).putLong(0).putLong(0) } else ByteArray(0)
            body.write(
                bytes(30 + name.size + extra.size) {
                    putInt(entry.localSignature).putShort(if (descriptor?.zip64 == true) 45 else 20).putShort(entry.localFlags ?: entry.centralFlags)
                    putShort(entry.localMethod).putShort(0).putShort(0x21)
                    when {
                        descriptor == null -> putInt(entry.localCrc.toInt()).putInt(compressedSize.toInt()).putInt(entry.localSize.toInt())
                        descriptor.zip64 -> putInt(0).putInt(-1).putInt(-1)
                        else -> putInt(0).putInt(0).putInt(0)
                    }
                    putShort(name.size).putShort(extra.size).put(name).put(extra)
                },
            )
            body.write(payload)
            if (descriptor != null) {
                val written = bytes(24) {
                    if (descriptor.signed) putInt(0x08074b50)
                    putInt(entry.descriptorCrc.toInt())
                    if (descriptor.zip64) putLong(compressedSize).putLong(entry.size) else putInt(compressedSize.toInt()).putInt(entry.size.toInt())
                }
                val length = (if (descriptor.signed) 4 else 0) + 4 + if (descriptor.zip64) 16 else 8
                body.write(written, 0, entry.descriptorLength ?: length)
            }
            offset
        }
        val directoryOffset = body.size()
        for (index in entries.indices) {
            val entry = entries[index]
            val name = entry.nameBytes
            val compressedSize = entry.compressedSize ?: payloads[index].size.toLong()
            body.write(
                bytes(46 + name.size) {
                    putInt(0x02014b50).putShort(entry.madeBy shl 8 or 20).putShort(20).putShort(entry.centralFlags).putShort(entry.method)
                    putShort(0).putShort(0x21).putInt(entry.crc.toInt()).putInt(compressedSize.toInt()).putInt(entry.size.toInt())
                    putShort(name.size).putShort(0).putShort(0).putShort(0).putShort(0)
                    putInt(entry.unixMode shl 16).putInt(offsets[index] + entry.headerOffsetDelta).put(name)
                },
            )
        }
        val directorySize = body.size() - directoryOffset + layout.directorySizeDelta
        body.write(ByteArray(layout.gapAfterDirectory))
        val count = layout.declaredEntries ?: entries.size
        if (layout.zip64) {
            val recordOffset = body.size()
            body.write(
                bytes(56) {
                    putInt(0x06064b50).putLong(44L + layout.zip64RecordSizeDelta).putShort(45).putShort(45).putInt(layout.diskNumber).putInt(0)
                    putLong(count.toLong()).putLong(count.toLong()).putLong(directorySize.toLong()).putLong(directoryOffset.toLong())
                },
            )
            body.write(bytes(20) { putInt(0x07064b50).putInt(0).putLong(recordOffset.toLong()).putInt(1) })
        }
        body.write(
            bytes(22 + layout.comment.size) {
                putInt(0x06054b50)
                if (layout.zip64) {
                    putShort(0xFFFF).putShort(0xFFFF).putShort(0xFFFF).putShort(0xFFFF).putInt(-1).putInt(-1)
                } else {
                    putShort(layout.diskNumber).putShort(layout.diskNumber).putShort(count).putShort(count)
                    putInt(directorySize).putInt(directoryOffset)
                }
                putShort(layout.comment.size + layout.commentLengthDelta).put(layout.comment)
            },
        )
        return layout.prefix + body.toByteArray()
    }

    fun deflate(data: ByteArray): ByteArray = deflate(sequenceOf(data to data.size))

    /** Raw deflate of [count] zero bytes, without holding them in memory. */
    fun deflateZeros(count: Long): ByteArray {
        val zeros = ByteArray(1 shl 20)
        val chunks = generateSequence(count) { it - zeros.size }.takeWhile { it > 0 }.map { zeros to minOf(it, zeros.size.toLong()).toInt() }
        return deflate(chunks)
    }

    private fun deflate(chunks: Sequence<Pair<ByteArray, Int>>): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        try {
            for ((chunk, length) in chunks) {
                deflater.setInput(chunk, 0, length)
                while (!deflater.needsInput()) out.write(buffer, 0, deflater.deflate(buffer))
            }
            deflater.finish()
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun bytes(size: Int, write: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()

    private fun ByteBuffer.putShort(value: Int): ByteBuffer = putShort(value.toShort())
}
