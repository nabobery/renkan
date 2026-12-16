package app.renkan.library.index

import kotlin.io.encoding.Base64

/**
 * WebP files that libwebp 1.6.0 encoded from images made for these tests, and the chunks to build
 * others from. Each shows [WIDTH] × [HEIGHT] pixels, red above row 17 and blue below, and in
 * [lossyWithAlpha] the columns from 10 on are half transparent.
 */
object TestWebps {
    const val WIDTH = 21
    const val HEIGHT = 35

    /** A `VP8 ` chunk alone, at quality 90. */
    val lossy: ByteArray = Base64.decode(
        "UklGRoQAAABXRUJQVlA4IHgAAABQBgCdASoVACMAPjEWiEKiISEYDVQAIAMEoAeQPyD8Jf1V3EC1AfwDCAP4B7f92q/oABV6hHpCm+IUAAD+9Sdf//mAwwBD" +
            "Huv//0cDF5n9rrx327F3+gPJgs5xV5Y8Ve+EjPL6/j6JBt5Wa73s3HIJzCBuDCAAAAA=",
    )

    /** A `VP8L` chunk alone. */
    val lossless: ByteArray = Base64.decode(
        "UklGRi4AAABXRUJQVlA4TCEAAAAvFIAIAA8wIhdRvRXz/EcLCLONZjJ/yv3vBCL6PwHlHqcA",
    )

    /** `VP8X`, a losslessly compressed `ALPH` and `VP8 `, at quality 90. */
    val lossyWithAlpha: ByteArray = Base64.decode(
        "UklGRrQAAABXRUJQVlA4WAoAAAAQAAAAFAAAIgAAQUxQSBUAAAABD/DA/4iIICQgPPH/owt6RP+DvAAAVlA4IHgAAABQBgCdASoVACMAPjEWiEKiISEYDVQA" +
            "IAMEoAeQPyD8Jf1V3EC1AfwDCAP4B7f92q/oABV6hHpCm+IUAAD+9Sdf//mAwwBDHuv//0cDF5n9rrx327F3+gPJgs5xV5Y8Ve+EjPL6/j6JBt5Wa73s3HIJ" +
            "zCBuDCAAAAA=",
    )

    /** A lossless file of [width] × [height] ARGB pixels, each stored as its four bytes. */
    fun exact(width: Int, height: Int, argb: (x: Int, y: Int) -> Int): ByteArray = losslessFile(width, height) {
        noTransformsCacheOrGroups()
        // All 256 values have codes of eight bits, and green has no lengths or cache entries.
        repeat(4) {
            write(0, 1)
            write(LENGTH_8_POSITION - 4 + 1, 4)
            repeat(LENGTH_8_POSITION) { write(0, 3) }
            write(1, 3)
            write(1, 1)
            write(3, 3)
            write(256 - 2, 8)
        }
        only(0)
        for (y in 0 until height) for (x in 0 until width) {
            val pixel = argb(x, y)
            for (shift in listOf(8, 16, 0, 24)) huffman(pixel ushr shift and 0xFF, 8)
        }
    }

    /** A lossless file whose pixels are all [argb], which takes no bits for them, however many they are. */
    fun solid(width: Int, height: Int, argb: Int): ByteArray = losslessFile(width, height) {
        noTransformsCacheOrGroups()
        for (shift in listOf(8, 16, 0, 24)) only(argb ushr shift and 0xFF)
        only(0)
    }

    /** The start of a lossless file that gives every block of 4 × 4 pixels codes of its own, as many as 65,536, and then ends. */
    fun manyGroups(width: Int, height: Int): ByteArray = losslessFile(width, height) {
        write(0, 2)
        write(1, 1)
        write(0, 3)
        // The image of group numbers: no cache, red and green free, blue and alpha zero.
        write(0, 1)
        repeat(2) {
            write(0, 1)
            write(LENGTH_8_POSITION - 4 + 1, 4)
            repeat(LENGTH_8_POSITION) { write(0, 3) }
            write(1, 3)
            write(1, 1)
            write(3, 3)
            write(256 - 2, 8)
        }
        repeat(3) { only(0) }
        repeat((width + 3) / 4 * ((height + 3) / 4)) { block ->
            huffman(block and 0xFF, 8)
            huffman(block shr 8 and 0xFF, 8)
        }
    }

    /**
     * A one-color lossless file whose blocks of 4 × 4 pixels name their codes through one [green]
     * symbol, below 256 a literal with [red] beside it and above a copy, so the map takes no bits.
     */
    fun constantGroup(width: Int, height: Int, green: Int, red: Int = 0): ByteArray = losslessFile(width, height) {
        write(0, 2)
        write(1, 1)
        write(0, 3)
        write(0, 1)
        if (green < 256) only(green) else onlyLength(green)
        only(red)
        repeat(3) { only(0) }
        // The pixels' own codes for every group the map may name.
        repeat(((red shl 8) or (green and 0xFF)) + 1) { repeat(5) { only(0) } }
    }

    /** A code whose only symbol is the length [symbol], beyond what the short form can name. */
    private fun TestImages.BitWriter.onlyLength(symbol: Int) {
        // Codes for the lengths 0 and 1, one bit each, and runs of zeros.
        write(0, 1)
        write(LENGTH_1_POSITION - 4 + 1, 4)
        for (position in 0..LENGTH_1_POSITION) write(if (position == LENGTH_0_POSITION || position == LENGTH_1_POSITION) 1 else 0, 3)
        write(0, 1)
        for (length in 0 until 256 + 24) write(if (length == symbol) 1 else 0, 1)
    }

    private fun losslessFile(width: Int, height: Int, data: TestImages.BitWriter.() -> Unit): ByteArray {
        val bits = TestImages.BitWriter()
        bits.write(0x2F, 8)
        bits.write(width - 1, 14)
        bits.write(height - 1, 14)
        bits.write(1, 1)
        bits.write(0, 3)
        bits.data()
        return riff(chunk("VP8L", bits.bytes()))
    }

    private fun TestImages.BitWriter.noTransformsCacheOrGroups() = write(0, 3)

    /** A prefix code whose only symbol is [value], which takes no bits. */
    private fun TestImages.BitWriter.only(value: Int) {
        write(1, 1)
        write(0, 1)
        write(1, 1)
        write(value, 8)
    }

    /** Where the length 8 stands in the order in which lengths of codes for lengths are stored. */
    private const val LENGTH_8_POSITION = 11
    private const val LENGTH_0_POSITION = 2
    private const val LENGTH_1_POSITION = 3

    /** The payload of the first chunk of [file] named [type]. */
    fun payload(file: ByteArray, type: String): ByteArray {
        var at = 12
        while (true) {
            val size = le(file, at + 4)
            if (file.decodeToString(at, at + 4) == type) return file.copyOfRange(at + 8, at + 8 + size)
            at += 8 + size + size % 2
        }
    }

    /** A complete file of [chunks], whose size its header states. */
    fun riff(vararg chunks: ByteArray): ByteArray {
        val content = chunks.fold("WEBP".encodeToByteArray()) { file, chunk -> file + chunk }
        return "RIFF".encodeToByteArray() + le32(content.size.toLong()) + content
    }

    /** A chunk of [data] with its padding. */
    fun chunk(type: String, data: ByteArray, statedSize: Long = data.size.toLong()): ByteArray =
        type.encodeToByteArray() + le32(statedSize) + data + ByteArray(data.size % 2)

    /** A `VP8X` chunk for a canvas of [width] × [height]. */
    fun vp8x(flags: Int = 0, width: Int = WIDTH, height: Int = HEIGHT): ByteArray =
        chunk("VP8X", le32(flags.toLong()) + le32(width - 1L).copyOf(3) + le32(height - 1L).copyOf(3))

    val vp8: ByteArray get() = chunk("VP8 ", payload(lossy, "VP8 "))
    val vp8l: ByteArray get() = chunk("VP8L", payload(lossless, "VP8L"))
    val alph: ByteArray get() = chunk("ALPH", payload(lossyWithAlpha, "ALPH"))

    /** [lossy] with an `EXIF` chunk that holds [tiff] after its image. */
    fun withExif(tiff: ByteArray): ByteArray = riff(vp8x(EXIF), vp8, chunk("EXIF", tiff))

    /** The TIFF data of the JPEG segment that [TestImages.exif] builds. */
    fun tiff(segment: ByteArray): ByteArray = segment.copyOfRange(10, segment.size)

    fun le32(value: Long): ByteArray = ByteArray(4) { (value shr 8 * it).toByte() }

    private fun le(bytes: ByteArray, at: Int): Int = (0..3).sumOf { (bytes[at + it].toInt() and 0xFF) shl 8 * it }

    const val ANIMATION = 0x02
    const val XMP = 0x04
    const val EXIF = 0x08
    const val ALPHA = 0x10
    const val ICCP = 0x20
}
