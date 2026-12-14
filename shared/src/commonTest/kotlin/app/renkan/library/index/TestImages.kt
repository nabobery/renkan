package app.renkan.library.index

/**
 * Builds image files whose structure is valid. A PNG holds black pixels in a complete zlib stream,
 * so reading it for display accepts it. JPEG scans hold arbitrary bytes, since no check under test
 * decodes them.
 */
object TestImages {

    private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    /** Uncompressed image data beyond this size is not generated, as for images refused by their size. */
    private const val MAX_IMAGE_DATA = 1L shl 28

    /**
     * An 8-bit RGBA PNG of [width] × [height] black pixels. [label] is kept in a text chunk, so
     * different labels give different files. An image whose data would exceed [MAX_IMAGE_DATA]
     * holds placeholder bytes instead, which only checks of its header accept.
     */
    fun png(width: Long, height: Long, label: String = "page"): ByteArray {
        val rawBytes = height * (1 + width * 4)
        val data = if (rawBytes <= MAX_IMAGE_DATA) zlibOfZeros(rawBytes) else label.encodeToByteArray()
        return pngSignature + ihdr(width, height) + chunk("tEXt", "Label".encodeToByteArray() + byteArrayOf(0) + label.encodeToByteArray()) +
            chunk("IDAT", data) + chunk("IEND", ByteArray(0))
    }

    /**
     * A zlib stream of [count] zero bytes: one fixed-Huffman block of a literal zero, then copies
     * of the byte before at the longest length, then literals for the rest.
     */
    private fun zlibOfZeros(count: Long): ByteArray {
        val bits = BitWriter()
        bits.write(1, 1)
        bits.write(1, 2)
        var left = count
        if (left > 0) {
            bits.huffman(0b00110000, 8)
            left--
        }
        while (left >= 258) {
            bits.huffman(0b11000101, 8)
            bits.huffman(0, 5)
            left -= 258
        }
        repeat(left.toInt()) { bits.huffman(0b00110000, 8) }
        bits.huffman(0, 7)
        val adler = ((count % 65521) shl 16) or 1
        return byteArrayOf(0x78, 0x01) + bits.bytes() + uint32(adler)
    }

    /** Writes values least significant bit first and Huffman codes most significant bit first, as deflate does. */
    private class BitWriter {
        private val output = ArrayList<Byte>()
        private var current = 0
        private var used = 0

        fun write(value: Int, count: Int) {
            for (bit in 0 until count) push(value shr bit and 1)
        }

        fun huffman(code: Int, length: Int) {
            for (bit in length - 1 downTo 0) push(code shr bit and 1)
        }

        private fun push(bit: Int) {
            current = current or (bit shl used)
            if (++used == 8) {
                output.add(current.toByte())
                current = 0
                used = 0
            }
        }

        fun bytes(): ByteArray = (if (used > 0) output + current.toByte() else output).toByteArray()
    }

    fun ihdr(width: Long, height: Long): ByteArray =
        chunk("IHDR", uint32(width) + uint32(height) + byteArrayOf(8, 6, 0, 0, 0))

    fun pngOf(vararg chunks: ByteArray): ByteArray = chunks.fold(pngSignature) { file, chunk -> file + chunk }

    fun chunk(type: String, data: ByteArray): ByteArray {
        val typeAndData = type.encodeToByteArray() + data
        return uint32(data.size.toLong()) + typeAndData + uint32(Crc32.of(typeAndData))
    }

    /** A baseline JPEG: SOI, APP0, quantization table, SOF0, Huffman table, one scan and EOI. */
    fun jpeg(width: Int, height: Int, scan: ByteArray = byteArrayOf(0x12, 0x34, 0x56)): ByteArray =
        bytes(0xFF, 0xD8) +
            segment(0xE0, "JFIF".encodeToByteArray() + byteArrayOf(0, 1, 1, 0, 0, 1, 0, 1, 0, 0)) +
            segment(0xDB, ByteArray(65)) +
            sof(0xC0, width, height) +
            segment(0xC4, ByteArray(20)) +
            segment(0xDA, byteArrayOf(1, 1, 0, 0, 63, 0)) + scan +
            bytes(0xFF, 0xD9)

    /**
     * An APP1 segment holding EXIF data: a TIFF header in [littleEndian] or big-endian byte order,
     * then, at [ifdOffset], an IFD whose entries are a width tag and the orientation tag with
     * [value] stored as [type]. [padding] bytes follow the header before the IFD.
     */
    fun exif(value: Int, littleEndian: Boolean = false, ifdOffset: Int = 8, type: Int = 3, padding: Int = 0, entries: Int = 2): ByteArray {
        fun u16(v: Int) = if (littleEndian) bytes(v and 0xFF, v shr 8 and 0xFF) else bytes(v shr 8 and 0xFF, v and 0xFF)
        fun u32(v: Int) = if (littleEndian) u16(v and 0xFFFF) + u16(v ushr 16) else u16(v ushr 16) + u16(v and 0xFFFF)
        val header = (if (littleEndian) "II" else "MM").encodeToByteArray() + u16(42) + u32(ifdOffset)
        val widthEntry = u16(0x0100) + u16(3) + u32(1) + u16(640) + u16(0)
        val orientationEntry = u16(0x0112) + u16(type) + u32(1) + u16(value) + u16(0)
        val ifd = u16(entries) + widthEntry + orientationEntry + u32(0)
        return segment(0xE1, "Exif".encodeToByteArray() + bytes(0, 0) + header + ByteArray(padding) + ifd)
    }

    /** [jpeg] with [segments] after its JFIF segment. */
    fun jpegWith(width: Int, height: Int, vararg segments: ByteArray): ByteArray {
        val plain = jpeg(width, height)
        val afterJfif = 2 + 4 + 14
        return segments.fold(plain.copyOfRange(0, afterJfif)) { file, segment -> file + segment } + plain.copyOfRange(afterJfif, plain.size)
    }

    fun sof(marker: Int, width: Int, height: Int): ByteArray =
        segment(marker, byteArrayOf(8) + uint16(height) + uint16(width) + byteArrayOf(1, 1, 0x11, 0))

    fun segment(marker: Int, data: ByteArray): ByteArray = bytes(0xFF, marker) + uint16(data.size + 2) + data

    fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun uint16(value: Int) = bytes(value shr 8 and 0xFF, value and 0xFF)

    private fun uint32(value: Long) =
        bytes((value shr 24 and 0xFF).toInt(), (value shr 16 and 0xFF).toInt(), (value shr 8 and 0xFF).toInt(), (value and 0xFF).toInt())
}
