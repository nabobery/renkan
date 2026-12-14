package app.renkan.library.index

import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.ImageTooLarge
import app.renkan.library.storage.PageFailure.UnsupportedFormat

enum class ImageFormat { Png, Jpeg }

sealed interface PageImageResult {
    data class Valid(val format: ImageFormat, val width: Int, val height: Int) : PageImageResult
    data class Failed(val failure: PageFailure) : PageImageResult
}

/**
 * Checks the structure of a PNG or JPEG file as its bytes stream past, without decoding pixels.
 * Memory use does not depend on the file size.
 *
 * A PNG needs its signature, a valid header chunk first, intact chunk checksums, image data chunks
 * holding at least one byte in total and an end chunk. A JPEG needs a start marker, well-formed
 * segments, one frame header before its first scan, frame and scan headers whose lengths match
 * their component counts, entropy-coded data in every scan, and an end marker after a scan. A
 * stuffed `FF 00` counts as data, while restart markers and fill bytes do not. A second frame, as
 * in hierarchical JPEG, is an unsupported format. Bytes after the end are ignored. Dimensions beyond
 * [ChapterIndexLimits.maxImageSide] or [ChapterIndexLimits.maxImagePixels] fail the image.
 */
internal class PageImageCheck(private val limits: ChapterIndexLimits) {

    private enum class State {
        Sniff,
        PngChunkHeader, PngChunkData, PngChunkCrc,
        JpegMarkerPrefix, JpegMarkerCode, JpegLengthHigh, JpegLengthLow, JpegSegment, JpegEntropy, JpegEntropyPrefix,
        Done,
    }

    /**
     * Bytes a decoder may need for the whole image, whatever region it decodes: 0 for images it can
     * decode row by row, and an upper estimate for an interlaced PNG or a progressive JPEG, whose
     * later passes refine rows decoded before. Set once the header was read.
     */
    var wholeImageBytes = 0L
        private set

    private var state = State.Sniff
    private var failure: PageFailure? = null
    private var valid: PageImageResult.Valid? = null
    private var format: ImageFormat? = null
    private var width = 0
    private var height = 0

    private val sniffed = ByteArray(PNG_SIGNATURE.size)
    private var sniffedCount = 0

    private val chunkHeader = ByteArray(8)
    private var chunkHeaderCount = 0
    private var chunkType = ""
    private var chunkIndex = 0
    private var chunkLength = 0L
    private var chunkRemaining = 0L
    private var chunkCrc = Crc32()
    private var storedCrc = 0L
    private var storedCrcCount = 0
    private val header = ByteArray(13)
    private var sawImageData = false

    private var marker = 0
    private var segmentLength = 0
    private var segmentRemaining = 0
    private var segmentIndex = 0

    /** The first bytes of a segment: precision, height, width and component count of a frame, or the component count of a scan. */
    private val segmentStart = ByteArray(6)
    private var frameComponents = 0
    private var sawFrame = false
    private var sawScan = false
    private var scanHasData = false

    fun update(bytes: ByteArray, offset: Int, length: Int) {
        for (index in offset until offset + length) {
            if (state == State.Done) return
            feed(bytes[index].toInt() and 0xFF)
        }
    }

    /** Whether the bytes so far already fail the check. */
    val failed: Boolean get() = failure != null

    fun result(): PageImageResult {
        failure?.let { return PageImageResult.Failed(it) }
        valid?.let { return it }
        return PageImageResult.Failed(if (format == null) UnsupportedFormat else DamagedImage)
    }

    private fun feed(byte: Int) {
        when (state) {
            State.Sniff -> sniff(byte)
            State.PngChunkHeader -> pngChunkHeader(byte)
            State.PngChunkData -> pngChunkData(byte)
            State.PngChunkCrc -> pngChunkCrc(byte)
            State.JpegMarkerPrefix -> if (byte == 0xFF) state = State.JpegMarkerCode else fail(DamagedImage)
            State.JpegMarkerCode -> jpegMarker(byte)
            State.JpegLengthHigh -> {
                segmentRemaining = byte shl 8
                state = State.JpegLengthLow
            }
            State.JpegLengthLow -> jpegSegmentLength(segmentRemaining or byte)
            State.JpegSegment -> jpegSegment(byte)
            State.JpegEntropy -> if (byte == 0xFF) state = State.JpegEntropyPrefix else scanHasData = true
            State.JpegEntropyPrefix -> when (byte) {
                0x00 -> {
                    scanHasData = true
                    state = State.JpegEntropy
                }
                in 0xD0..0xD7 -> state = State.JpegEntropy
                0xFF -> Unit
                else -> if (scanHasData) jpegMarker(byte) else fail(DamagedImage)
            }
            State.Done -> Unit
        }
    }

    private fun sniff(byte: Int) {
        sniffed[sniffedCount++] = byte.toByte()
        val startsLikeJpeg = sniffed[0] == 0xFF.toByte()
        val startsLikePng = (0 until sniffedCount).all { sniffed[it] == PNG_SIGNATURE[it] }
        if (startsLikeJpeg && sniffedCount == 2 && byte == 0xD8) {
            format = ImageFormat.Jpeg
            state = State.JpegMarkerPrefix
        } else if (!startsLikePng && !(startsLikeJpeg && sniffedCount == 1)) {
            fail(UnsupportedFormat)
        } else if (sniffedCount == PNG_SIGNATURE.size) {
            format = ImageFormat.Png
            state = State.PngChunkHeader
        }
    }

    private fun pngChunkHeader(byte: Int) {
        chunkHeader[chunkHeaderCount++] = byte.toByte()
        if (chunkHeaderCount < chunkHeader.size) return
        chunkHeaderCount = 0
        chunkLength = chunkHeader.uint32(0)
        chunkRemaining = chunkLength
        chunkType = chunkHeader.decodeToString(4, 8)
        val first = chunkIndex == 0
        when {
            chunkRemaining > Int.MAX_VALUE -> return fail(DamagedImage)
            !chunkType.all { it in 'A'..'Z' || it in 'a'..'z' } -> return fail(DamagedImage)
            first != (chunkType == "IHDR") -> return fail(DamagedImage)
            first && chunkRemaining != header.size.toLong() -> return fail(DamagedImage)
        }
        chunkCrc = Crc32().apply { update(chunkHeader, 4, 4) }
        storedCrc = 0
        storedCrcCount = 0
        state = if (chunkRemaining == 0L) State.PngChunkCrc else State.PngChunkData
    }

    private fun pngChunkData(byte: Int) {
        chunkCrc.update(byte)
        if (chunkIndex == 0) header[header.size - chunkRemaining.toInt()] = byte.toByte()
        if (--chunkRemaining == 0L) state = State.PngChunkCrc
    }

    private fun pngChunkCrc(byte: Int) {
        storedCrc = storedCrc shl 8 or byte.toLong()
        if (++storedCrcCount < 4) return
        if (storedCrc != chunkCrc.value) return fail(DamagedImage)
        state = State.PngChunkHeader
        chunkIndex++
        when (chunkType) {
            "IHDR" -> pngHeader()
            "IDAT" -> if (chunkLength > 0) sawImageData = true
            "IEND" -> if (sawImageData) complete() else fail(DamagedImage)
        }
    }

    private fun pngHeader() {
        val width = header.uint32(0)
        val height = header.uint32(4)
        val bitDepth = header[8].toInt()
        val validDepths = when (header[9].toInt()) {
            0 -> setOf(1, 2, 4, 8, 16)
            3 -> setOf(1, 2, 4, 8)
            2, 4, 6 -> setOf(8, 16)
            else -> emptySet()
        }
        val supportedMethods = header[10].toInt() == 0 && header[11].toInt() == 0 && header[12].toInt() in 0..1
        if (width !in 1..Int.MAX_VALUE || height !in 1..Int.MAX_VALUE || bitDepth !in validDepths || !supportedMethods) {
            return fail(DamagedImage)
        }
        dimensions(width, height)
        if (failure == null && header[12].toInt() == 1) {
            wholeImageBytes = width * height * (if (bitDepth == 16) 8 else 4)
        }
    }

    private fun jpegMarker(byte: Int) {
        when (byte) {
            0xFF -> state = State.JpegMarkerCode
            0x00, 0xD8 -> fail(DamagedImage)
            0xD9 -> if (sawScan) complete() else fail(DamagedImage)
            0x01, in 0xD0..0xD7 -> state = State.JpegMarkerPrefix
            else -> {
                marker = byte
                state = State.JpegLengthHigh
            }
        }
    }

    private fun jpegSegmentLength(length: Int) {
        if (length < 2) return fail(DamagedImage)
        if (marker.isFrameMarker() && sawFrame) return fail(UnsupportedFormat)
        if (marker == SOS && !sawFrame) return fail(DamagedImage)
        segmentLength = length
        segmentRemaining = length - 2
        segmentIndex = 0
        if (segmentRemaining == 0) endJpegSegment() else state = State.JpegSegment
    }

    private fun jpegSegment(byte: Int) {
        if (segmentIndex < segmentStart.size) segmentStart[segmentIndex] = byte.toByte()
        segmentIndex++
        if (--segmentRemaining == 0) endJpegSegment()
    }

    private fun endJpegSegment() {
        state = if (marker == SOS) State.JpegEntropy else State.JpegMarkerPrefix
        val dataLength = segmentLength - 2
        if (marker.isFrameMarker()) {
            // Six bytes, then an identifier, sampling factors and table for each component.
            frameComponents = if (dataLength >= 6) segmentStart[5].toInt() and 0xFF else 0
            if (frameComponents == 0 || dataLength != 6 + 3 * frameComponents) return fail(DamagedImage)
            sawFrame = true
            val height = segmentStart.uint16(1)
            val width = segmentStart.uint16(3)
            if (width == 0 || height == 0) return fail(DamagedImage)
            dimensions(width.toLong(), height.toLong())
            if (failure == null && marker in PROGRESSIVE_FRAMES) {
                // Two bytes for each coefficient of every 8 × 8 block of every component.
                wholeImageBytes = (width + 7L) / 8 * ((height + 7L) / 8) * 64 * 2 * frameComponents
            }
        } else if (marker == SOS) {
            // The count, a selector and tables for each of at most four components, then three bytes.
            val components = if (dataLength >= 1) segmentStart[0].toInt() and 0xFF else 0
            if (components !in 1..minOf(MAX_SCAN_COMPONENTS, frameComponents) || dataLength != 4 + 2 * components) return fail(DamagedImage)
            sawScan = true
            scanHasData = false
        }
    }

    private fun dimensions(width: Long, height: Long) {
        if (width > limits.maxImageSide || height > limits.maxImageSide || width * height > limits.maxImagePixels) {
            return fail(ImageTooLarge)
        }
        this.width = width.toInt()
        this.height = height.toInt()
    }

    private fun complete() {
        valid = PageImageResult.Valid(format!!, width, height)
        state = State.Done
    }

    private fun fail(failure: PageFailure) {
        this.failure = failure
        state = State.Done
    }

    private fun Int.isFrameMarker(): Boolean = this in 0xC0..0xCF && this != 0xC4 && this != 0xC8 && this != 0xCC

    private fun ByteArray.uint16(offset: Int): Int = (this[offset].toInt() and 0xFF shl 8) or (this[offset + 1].toInt() and 0xFF)

    private fun ByteArray.uint32(offset: Int): Long =
        (uint16(offset).toLong() shl 16) or uint16(offset + 2).toLong()

    private companion object {
        val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        const val SOS = 0xDA
        val PROGRESSIVE_FRAMES = setOf(0xC2, 0xC6, 0xCA, 0xCE)
        const val MAX_SCAN_COMPONENTS = 4
    }
}

/** The CRC-32 used by ZIP and PNG. */
internal class Crc32 {

    private var register = -1

    val value: Long get() = register.inv().toLong() and 0xFFFF_FFFFL

    fun update(byte: Int) {
        register = TABLE[(register xor byte) and 0xFF] xor (register ushr 8)
    }

    fun update(bytes: ByteArray, offset: Int, length: Int) {
        for (index in offset until offset + length) update(bytes[index].toInt())
    }

    companion object {
        private val TABLE = IntArray(256) { index ->
            var crc = index
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1 }
            crc
        }

        fun of(bytes: ByteArray): Long = Crc32().apply { update(bytes, 0, bytes.size) }.value
    }
}
