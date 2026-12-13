package app.renkan.library.index

/**
 * Builds image files whose structure is valid without encoding real pixels. The checks under test
 * never decode pixel data, so compressed image data can be arbitrary bytes.
 */
object TestImages {

    private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    fun png(width: Long, height: Long, label: String = "page"): ByteArray =
        pngSignature + ihdr(width, height) + chunk("IDAT", label.encodeToByteArray()) + chunk("IEND", ByteArray(0))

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

    fun sof(marker: Int, width: Int, height: Int): ByteArray =
        segment(marker, byteArrayOf(8) + uint16(height) + uint16(width) + byteArrayOf(1, 1, 0x11, 0))

    fun segment(marker: Int, data: ByteArray): ByteArray = bytes(0xFF, marker) + uint16(data.size + 2) + data

    fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun uint16(value: Int) = bytes(value shr 8 and 0xFF, value and 0xFF)

    private fun uint32(value: Long) =
        bytes((value shr 24 and 0xFF).toInt(), (value shr 16 and 0xFF).toInt(), (value shr 8 and 0xFF).toInt(), (value and 0xFF).toInt())
}
