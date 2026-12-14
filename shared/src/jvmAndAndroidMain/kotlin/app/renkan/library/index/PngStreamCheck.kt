package app.renkan.library.index

import java.io.Closeable
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Checks the image data of a PNG file as its bytes stream past, in fixed memory, so a page is
 * known to be complete before reading it counts as finished. Decoders cannot be trusted with this:
 * some return an image for a stream that ends early, has a bad filter byte or carries extra rows.
 *
 * Bytes that are not a PNG are ignored. For a PNG it requires:
 * - the signature, a 13-byte header chunk first, intact chunk checksums and an end chunk,
 * - a palette chunk before the image data of a palette image,
 * - image data chunks that follow one another, holding one zlib stream without a preset dictionary
 *   and with a correct Adler-32 checksum,
 * - exactly the bytes the header calls for once inflated: one filter byte from 0 to 4 at the start
 *   of every scanline and each scanline's exact length, pass by pass for an Adam7 interlaced image,
 *   where passes without pixels have no scanlines.
 *
 * Empty image data chunks are allowed anywhere among the image data. After the zlib stream ends,
 * the rest of the chunk it ends in may hold only zero bytes, which some encoders leave as padding
 * and decoders ignore. Any other byte, such as the start of a second stream, and any later image
 * data chunk that is not empty fail the image, and nothing after the stream is inflated. Inflating
 * to even one byte beyond what the header calls for fails too, which bounds the work. A header
 * beyond the side or pixel [limits] fails before anything is inflated, and [checkpoint] runs before
 * each piece of inflated output, so it can stop a long check. Bytes after the end chunk are ignored.
 * [close] releases the inflater, and must be called however checking ends.
 */
internal class PngStreamCheck(
    private val limits: ChapterIndexLimits = ChapterIndexLimits(),
    private val checkpoint: () -> Unit = {},
) : Closeable {

    private enum class State { Signature, ChunkHeader, ChunkData, ChunkCrc, Done }

    private var state = State.Signature
    private var isPng = true
    private var problem: String? = null
    private var complete = false

    private val signature = ByteArray(PNG_SIGNATURE.size)
    private var signatureCount = 0

    private val chunkHeader = ByteArray(8)
    private var chunkHeaderCount = 0
    private var chunkType = ""
    private var chunkRemaining = 0L
    private val chunkCrc = CRC32()
    private var storedCrc = 0L
    private var storedCrcCount = 0
    private var chunkIndex = 0

    private val header = ByteArray(13)
    private var headerCount = 0
    private var colorType = -1
    private var sawPalette = false
    private var sawImageData = false
    private var imageDataEnded = false

    private val inflater = Inflater()
    private var inflaterEnded = false

    /** The index of the chunk the zlib stream ended in, once it ended. */
    private var streamEndChunk = -1
    private val output = ByteArray(OUTPUT_BUFFER)

    /** Scanline length and count of each pass that has pixels. */
    private var passes: List<Pair<Long, Long>> = emptyList()
    private var pass = 0
    private var rowInPass = 0L
    private var byteInRow = 0L

    /** Whether the bytes began like a PNG. */
    val checksPng: Boolean get() = isPng

    /** Why the image is not complete, or null when every check passed. Call after the last byte. */
    fun problem(): String? {
        problem?.let { return it }
        if (!isPng) return null
        if (!complete) return if (state == State.Done) "The image data is incomplete." else "The file ends before its end chunk."
        return null
    }

    fun update(bytes: ByteArray, offset: Int, length: Int) {
        var index = offset
        val end = offset + length
        while (index < end && state != State.Done) {
            when (state) {
                State.Signature -> {
                    signature[signatureCount] = bytes[index++]
                    if (signature[signatureCount] != PNG_SIGNATURE[signatureCount]) {
                        isPng = false
                        state = State.Done
                    } else if (++signatureCount == signature.size) {
                        state = State.ChunkHeader
                    }
                }
                State.ChunkHeader -> {
                    chunkHeader[chunkHeaderCount++] = bytes[index++]
                    if (chunkHeaderCount == chunkHeader.size) beginChunk()
                }
                State.ChunkData -> {
                    val count = minOf((end - index).toLong(), chunkRemaining).toInt()
                    chunkData(bytes, index, count)
                    index += count
                }
                State.ChunkCrc -> {
                    storedCrc = storedCrc shl 8 or (bytes[index++].toLong() and 0xFF)
                    if (++storedCrcCount == 4) endChunk()
                }
                State.Done -> Unit
            }
        }
    }

    override fun close() {
        if (!inflaterEnded) {
            inflaterEnded = true
            inflater.end()
        }
    }

    private fun beginChunk() {
        chunkHeaderCount = 0
        val length = chunkHeader.uint32(0)
        chunkType = chunkHeader.decodeToString(4, 8)
        val first = chunkIndex == 0
        when {
            length > Int.MAX_VALUE -> return fail("A chunk is longer than PNG allows.")
            !chunkType.all { it in 'A'..'Z' || it in 'a'..'z' } -> return fail("A chunk has an invalid type.")
            first != (chunkType == "IHDR") || (first && length != 13L) -> return fail("The header chunk is missing or malformed.")
            chunkType == "IDAT" && imageDataEnded -> return fail("Image data chunks are not consecutive.")
            chunkType == "IDAT" && colorType == PALETTE && !sawPalette -> return fail("A palette image has no palette before its data.")
            chunkType != "IDAT" && sawImageData -> imageDataEnded = true
        }
        chunkRemaining = length
        chunkCrc.reset()
        chunkCrc.update(chunkHeader, 4, 4)
        storedCrc = 0
        storedCrcCount = 0
        state = if (length == 0L) State.ChunkCrc else State.ChunkData
    }

    private fun chunkData(bytes: ByteArray, offset: Int, length: Int) {
        chunkCrc.update(bytes, offset, length)
        when (chunkType) {
            "IHDR" -> {
                bytes.copyInto(header, headerCount, offset, offset + length)
                headerCount += length
            }
            "IDAT" -> inflate(bytes, offset, length)
        }
        chunkRemaining -= length
        if (problem == null && chunkRemaining == 0L) state = State.ChunkCrc
    }

    private fun endChunk() {
        if (storedCrc != chunkCrc.value) return fail("The $chunkType chunk's checksum does not match.")
        chunkIndex++
        state = State.ChunkHeader
        when (chunkType) {
            "IHDR" -> readHeader()
            "PLTE" -> sawPalette = true
            "IDAT" -> sawImageData = true
            "IEND" -> finish()
        }
    }

    private fun readHeader() {
        val width = header.uint32(0)
        val height = header.uint32(4)
        val depth = header[8].toInt()
        colorType = header[9].toInt()
        val channels = when (colorType) {
            0, PALETTE -> 1
            2 -> 3
            4 -> 2
            6 -> 4
            else -> return fail("The header has an unknown colour type.")
        }
        val interlace = header[12].toInt()
        if (width !in 1..Int.MAX_VALUE || height !in 1..Int.MAX_VALUE || depth !in setOf(1, 2, 4, 8, 16) || interlace !in 0..1) {
            return fail("The header is invalid.")
        }
        if (width > limits.maxImageSide || height > limits.maxImageSide || width * height > limits.maxImagePixels) {
            return fail("The image is larger than the limits allow.")
        }
        val bitsPerPixel = channels.toLong() * depth
        fun scanline(pixels: Long) = 1 + (pixels * bitsPerPixel + 7) / 8
        passes = if (interlace == 0) {
            listOf(scanline(width) to height)
        } else {
            ADAM7.mapNotNull { (x, y, dx, dy) ->
                val columns = if (width > x) (width - x + dx - 1) / dx else 0
                val rows = if (height > y) (height - y + dy - 1) / dy else 0
                if (columns == 0L || rows == 0L) null else scanline(columns) to rows
            }
        }
    }

    private fun inflate(bytes: ByteArray, offset: Int, length: Int) {
        if (problem != null) return
        if (passes.isEmpty()) return fail("Image data comes before a valid header.")
        if (inflater.finished()) return padding(bytes, offset, length)
        inflater.setInput(bytes, offset, length)
        try {
            while (problem == null) {
                checkpoint()
                val count = inflater.inflate(output)
                if (count > 0) {
                    scanlines(count)
                } else if (inflater.needsDictionary()) {
                    return fail("The zlib stream needs a preset dictionary.")
                } else if (inflater.finished()) {
                    streamEndChunk = chunkIndex
                    val remaining = inflater.remaining
                    return padding(bytes, offset + length - remaining, remaining)
                } else {
                    return
                }
            }
        } catch (_: DataFormatException) {
            fail("The zlib stream is damaged.")
        }
    }

    /** Accepts [length] bytes after the zlib stream only as zero padding in the chunk the stream ended in. */
    private fun padding(bytes: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        if (chunkIndex != streamEndChunk || (offset until offset + length).any { bytes[it] != 0.toByte() }) {
            fail("Image data continues after the zlib stream ended.")
        }
    }

    /** Walks [count] inflated bytes of [output] through the scanlines the header calls for. */
    private fun scanlines(count: Int) {
        var index = 0
        while (index < count) {
            if (pass == passes.size) return fail("The image data has more rows than the header calls for.")
            val (rowBytes, rows) = passes[pass]
            if (byteInRow == 0L) {
                if (output[index].toInt() and 0xFF > 4) return fail("A scanline has an invalid filter type.")
                index++
                byteInRow = 1
            } else {
                val taken = minOf((count - index).toLong(), rowBytes - byteInRow)
                index += taken.toInt()
                byteInRow += taken
            }
            if (byteInRow == rowBytes) {
                byteInRow = 0
                if (++rowInPass == rows) {
                    rowInPass = 0
                    pass++
                }
            }
        }
    }

    private fun finish() {
        state = State.Done
        when {
            !sawImageData -> fail("The image has no image data.")
            !inflater.finished() -> fail("The zlib stream ends early.")
            pass != passes.size -> fail("The image data has fewer rows than the header calls for.")
            else -> complete = true
        }
    }

    private fun fail(reason: String) {
        if (problem == null) problem = reason
        state = State.Done
    }

    private fun ByteArray.uint32(offset: Int): Long =
        (0 until 4).fold(0L) { value, index -> value shl 8 or (this[offset + index].toLong() and 0xFF) }

    private companion object {
        val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        const val PALETTE = 3
        const val OUTPUT_BUFFER = 32 * 1024

        /** Start column, start row, column step and row step of each Adam7 pass. */
        val ADAM7 = listOf(
            listOf(0L, 0L, 8L, 8L), listOf(4L, 0L, 8L, 8L), listOf(0L, 4L, 4L, 8L), listOf(2L, 0L, 4L, 4L),
            listOf(0L, 2L, 2L, 4L), listOf(1L, 0L, 2L, 2L), listOf(0L, 1L, 1L, 2L),
        )
    }
}
