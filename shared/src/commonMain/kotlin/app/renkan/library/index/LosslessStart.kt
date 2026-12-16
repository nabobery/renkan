package app.renkan.library.index

/**
 * Reads the start of WebP lossless data for an image of [width] × [height]: the transforms, the
 * color cache and how many groups of prefix codes the pixels use. That decides how much memory a
 * decoder needs for the image, which a few bytes can make many times larger than the image itself.
 * Keeps only the codes of the small image it is reading, never any pixels. The prefix codes of the
 * pixels come next and are left to the decoder.
 */
internal class LosslessStart(private val width: Int, private val height: Int) {

    /** Whether no decoder could read the data. */
    var invalid = false
        private set

    /** Whether everything before the prefix codes of the pixels was read. */
    var complete = false
        private set

    /**
     * Bytes a decoder keeps for the image once [complete]: every pixel and 17 rows of them, what
     * the transforms need, and the tables of every group of codes. Tables that exactly fill the space
     * libwebp sets aside make it set aside as much again, so they count twice.
     */
    var wholeImageBytes = 0L
        private set

    private var bits = 0L
    private var bitCount = 0
    private var wantedBits = 1
    private val reading = iterator { start() }

    fun feed(byte: Int) {
        if (complete || invalid) return
        bits = bits or (byte.toLong() shl bitCount)
        bitCount += 8
        if (bitCount < wantedBits) return
        try {
            if (reading.hasNext()) reading.next() else complete = true
        } catch (_: InvalidData) {
            invalid = true
        }
    }

    private class InvalidData : Exception()

    /** Reads the next [count] bits, least significant first, waiting for more bytes when needed. */
    private suspend fun SequenceScope<Unit>.read(count: Int): Int {
        while (bitCount < count) {
            wantedBits = count
            yield(Unit)
        }
        val value = (bits and ((1L shl count) - 1)).toInt()
        bits = bits ushr count
        bitCount -= count
        return value
    }

    private suspend fun SequenceScope<Unit>.start() {
        var codedWidth = width
        var kept = 0L
        val seen = BooleanArray(4)
        while (read(1) == 1) {
            val transform = read(2)
            if (seen[transform]) throw InvalidData()
            seen[transform] = true
            when (transform) {
                PREDICTOR, CROSS_COLOR -> {
                    val blockBits = read(3) + 2
                    kept += image(blocks(codedWidth, blockBits), blocks(height, blockBits)).pixels
                }
                COLOR_INDEXING -> {
                    val colors = read(8) + 1
                    kept += image(colors, 1).pixels
                    codedWidth = blocks(codedWidth, if (colors > 16) 0 else if (colors > 4) 1 else if (colors > 2) 2 else 3)
                }
            }
        }
        val cacheBits = cacheBits()
        var groups = 1
        if (read(1) == 1) {
            val blockBits = read(3) + 2
            val codes = image(blocks(codedWidth, blockBits), blocks(height, blockBits))
            kept += codes.pixels
            groups = codes.largestGroup + 1
        }
        val pixels = width.toLong() * height + PIXEL_ROWS_BESIDE_THE_IMAGE * width
        wholeImageBytes = BYTES_PER_PIXEL * (pixels + kept) + groups * (TABLE_SEGMENTS * (FIXED_TABLE_ENTRIES + GREEN_TABLE_ENTRIES[cacheBits]) * BYTES_PER_ENTRY + GROUP_BYTES)
    }

    private fun blocks(size: Int, bits: Int): Int = (size + (1 shl bits) - 1) shr bits

    private suspend fun SequenceScope<Unit>.cacheBits(): Int {
        if (read(1) == 0) return 0
        return read(4).also { if (it !in 1..MAX_CACHE_BITS) throw InvalidData() }
    }

    private class SmallImage(val pixels: Long, val largestGroup: Int)

    /**
     * Reads an image that describes blocks of the real one or its palette. A copied or cached pixel
     * repeats an earlier one or is zero, so literal pixels alone decide the [SmallImage.largestGroup].
     * Pixels that take no bits are all alike and are not read one by one, so the work is bounded by the data.
     */
    private suspend fun SequenceScope<Unit>.image(width: Int, height: Int): SmallImage {
        val cacheBits = cacheBits()
        val green = prefixCode(LITERALS + LENGTHS + if (cacheBits > 0) 1 shl cacheBits else 0)
        val red = prefixCode(LITERALS)
        val blue = prefixCode(LITERALS)
        val alpha = prefixCode(LITERALS)
        val distance = prefixCode(DISTANCES)
        val pixels = width.toLong() * height
        val sameLiteral = green.only in 0 until LITERALS && listOf(red, blue, alpha).all { it.only >= 0 }
        if (sameLiteral) return SmallImage(pixels, (red.only shl 8) or green.only)
        if (green.only >= LITERALS + LENGTHS) return SmallImage(pixels, 0)
        var left = pixels
        var largestGroup = 0
        while (left > 0) {
            val symbol = symbol(green)
            if (symbol < LITERALS) {
                largestGroup = maxOf(largestGroup, (symbol(red) shl 8) or symbol)
                symbol(blue)
                symbol(alpha)
                left--
            } else if (symbol < LITERALS + LENGTHS) {
                // There is nothing to copy before the first pixel.
                if (left == pixels) throw InvalidData()
                left -= copied(symbol - LITERALS)
                copied(symbol(distance))
                if (left < 0) throw InvalidData()
            } else {
                left--
            }
        }
        return SmallImage(pixels, largestGroup)
    }

    /** The length or distance that [prefix] and its extra bits stand for. */
    private suspend fun SequenceScope<Unit>.copied(prefix: Int): Int {
        if (prefix < 4) return prefix + 1
        val extraBits = (prefix - 2) shr 1
        return ((2 + (prefix and 1)) shl extraBits) + read(extraBits) + 1
    }

    /** A canonical prefix code: how many codes have each length, and the symbols in code order. */
    private class PrefixCode(lengths: IntArray) {
        val counts = IntArray(MAX_CODE_LENGTH + 1)
        val symbols: IntArray

        /** The only symbol, which takes no bits, or -1. */
        val only: Int

        init {
            for (length in lengths) counts[length]++
            val used = lengths.size - counts[0]
            counts[0] = 0
            val next = IntArray(MAX_CODE_LENGTH + 2)
            for (length in 1..MAX_CODE_LENGTH) next[length + 1] = next[length] + counts[length]
            symbols = IntArray(used)
            for (symbol in lengths.indices) if (lengths[symbol] > 0) symbols[next[lengths[symbol]]++] = symbol
            only = if (used == 1) symbols[0] else -1
            if (used != 1) {
                var free = 1
                for (length in 1..MAX_CODE_LENGTH) {
                    free = free * 2 - counts[length]
                    if (free < 0) throw InvalidData()
                }
                if (free != 0) throw InvalidData()
            }
        }
    }

    private suspend fun SequenceScope<Unit>.symbol(code: PrefixCode): Int {
        if (code.only >= 0) return code.only
        var value = 0
        var first = 0
        var index = 0
        for (length in 1..MAX_CODE_LENGTH) {
            value = value or read(1)
            val count = code.counts[length]
            if (value - first < count) return code.symbols[index + value - first]
            index += count
            first = (first + count) shl 1
            value = value shl 1
        }
        throw InvalidData()
    }

    private suspend fun SequenceScope<Unit>.prefixCode(alphabet: Int): PrefixCode {
        val lengths = IntArray(alphabet)
        if (read(1) == 1) {
            val two = read(1) == 1
            lengths[read(if (read(1) == 1) 8 else 1).also { if (it >= alphabet) throw InvalidData() }] = 1
            if (two) lengths[read(8).also { if (it >= alphabet) throw InvalidData() }] = 1
            return PrefixCode(lengths)
        }
        val lengthLengths = IntArray(LENGTH_CODE_ORDER.size)
        for (index in 0 until read(4) + 4) lengthLengths[LENGTH_CODE_ORDER[index]] = read(3)
        val lengthCode = PrefixCode(lengthLengths)
        var left = alphabet
        if (read(1) == 1) left = 2 + read(2 + 2 * read(3))
        if (left > alphabet) throw InvalidData()
        var symbol = 0
        var previous = 8
        while (symbol < alphabet && left-- > 0) {
            val length = symbol(lengthCode)
            if (length < 16) {
                lengths[symbol++] = length
                if (length != 0) previous = length
                continue
            }
            val repeats = when (length) {
                16 -> 3 + read(2)
                17 -> 3 + read(3)
                else -> 11 + read(7)
            }
            if (symbol + repeats > alphabet) throw InvalidData()
            if (length == 16) lengths.fill(previous, symbol, symbol + repeats)
            symbol += repeats
        }
        return PrefixCode(lengths)
    }

    private companion object {
        const val PREDICTOR = 0
        const val CROSS_COLOR = 1
        const val COLOR_INDEXING = 3
        const val MAX_CACHE_BITS = 11
        const val LITERALS = 256
        const val LENGTHS = 24
        const val DISTANCES = 40
        const val MAX_CODE_LENGTH = 15
        val LENGTH_CODE_ORDER = intArrayOf(17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)

        const val BYTES_PER_PIXEL = 4L
        const val PIXEL_ROWS_BESIDE_THE_IMAGE = 17L

        /** Entries of libwebp's decoding tables for one group: those of four codes, and of the green code by the bits of the color cache. */
        const val FIXED_TABLE_ENTRIES = 630L * 3 + 410
        val GREEN_TABLE_ENTRIES = longArrayOf(654, 656, 658, 662, 670, 686, 718, 782, 912, 1168, 1680, 2704)
        const val BYTES_PER_ENTRY = 4L
        const val TABLE_SEGMENTS = 2L
        const val GROUP_BYTES = 640L
    }
}
