package app.renkan.library.index

import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.ImageTooLarge
import app.renkan.library.storage.PageFailure.UnsupportedFormat
import app.renkan.library.storage.PageOrientation

/**
 * Checks the structure of a still WebP file as the bytes after its `RIFF` identifier stream past,
 * without decoding pixels and in memory that does not depend on the file's size.
 *
 * The file must end exactly where its header says, every chunk must lie inside it, and padding must
 * be zero. It is either one `VP8 ` or `VP8L` chunk, or a `VP8X` header followed by one image of the
 * size that header states. A color profile comes before the image. An `ALPH` chunk comes right
 * before a `VP8 ` one, and only when the header announces it. Metadata and chunks of unknown types
 * may stand elsewhere in a file with that header. Animations are an unsupported format.
 *
 * Of the image data this reads the headers, and for lossless data everything [LosslessStart] covers.
 * Damage further on is found only by decoding.
 */
internal class WebpCheck(private val limits: ChapterIndexLimits) {

    private enum class State { FileSize, FileType, ChunkHeader, ChunkData, Padding }

    private enum class Kind { Extended, Profile, Alpha, Lossy, Lossless, Exif, Other }

    var failure: PageFailure? = null
        private set

    /** The stored size, or 0 until a header gives it. */
    var width = 0
        private set
    var height = 0
        private set
    var orientation = PageOrientation.Normal
        private set

    /** As in [PageImageCheck.wholeImageBytes]. */
    var wholeImageBytes = 0L
        private set

    /** Whether the bytes so far are a whole file. */
    val complete: Boolean get() = failure == null && state == State.ChunkHeader && headerCount == 0 && remaining == 0L && sawImage

    private var state = State.FileSize
    private val header = ByteArray(8)
    private var headerCount = 0

    /** Bytes of the file that are still to come, by the size its header states. */
    private var remaining = 0L

    private var kind = Kind.Other
    private var chunkSize = 0L
    private var chunkRead = 0L

    /** The first bytes of a chunk that describes the image. */
    private val start = ByteArray(LOSSY_HEADER_BYTES)
    private var lossless: LosslessStart? = null
    private var exif: ByteArray? = null

    private var first = true
    private var extended = false
    private var announcesAlpha = false
    private var sawProfile = false
    private var sawAlpha = false
    private var sawImage = false
    private var sawExif = false

    fun feed(byte: Int) {
        if (failure != null) return
        if (state != State.FileSize) {
            if (remaining == 0L) return fail(DamagedImage)
            remaining--
        }
        when (state) {
            State.FileSize -> if (header(byte, 4)) {
                val size = header.uint32(0)
                // The identifier of the type and at least one chunk header.
                if (size % 2 != 0L || size < 12) return fail(DamagedImage)
                remaining = size
                state = State.FileType
            }
            State.FileType -> if (header(byte, 4)) state = State.ChunkHeader
            State.ChunkHeader -> if (header(byte, 8)) startChunk(header.decodeToString(0, 4), header.uint32(4))
            State.ChunkData -> {
                chunkData(byte)
                if (++chunkRead == chunkSize && failure == null) endChunk()
            }
            State.Padding -> if (byte == 0) state = State.ChunkHeader else return fail(DamagedImage)
        }
        val ended = state != State.FileSize && remaining == 0L
        if (ended && failure == null && !complete) fail(DamagedImage)
    }

    private fun header(byte: Int, size: Int): Boolean {
        header[headerCount++] = byte.toByte()
        if (headerCount < size) return false
        headerCount = 0
        return true
    }

    private fun startChunk(type: String, size: Long) {
        if (size + size % 2 > remaining) return fail(DamagedImage)
        if (type == "ANIM" || type == "ANMF") return fail(UnsupportedFormat)
        kind = when (type) {
            "VP8X" -> Kind.Extended
            "ICCP" -> Kind.Profile
            "ALPH" -> Kind.Alpha
            "VP8 " -> Kind.Lossy
            "VP8L" -> Kind.Lossless
            "EXIF" -> Kind.Exif
            else -> Kind.Other
        }
        val inOrder = when (kind) {
            Kind.Extended -> first && size == EXTENDED_HEADER_BYTES.toLong()
            Kind.Profile -> extended && !sawProfile && !sawAlpha && !sawImage
            Kind.Alpha -> extended && announcesAlpha && !sawAlpha && !sawImage
            Kind.Lossy -> (first || extended) && !sawImage
            Kind.Lossless -> (first || extended) && !sawImage && !sawAlpha
            Kind.Exif, Kind.Other -> extended && (!sawAlpha || sawImage)
        }
        if (!inOrder) return fail(DamagedImage)
        first = false
        chunkSize = size
        chunkRead = 0
        wholeImageBytes += CHUNK_RECORD_BYTES + if (kind == Kind.Profile) PROFILE_STATE_BYTES_PER_BYTE * size else 0
        when (kind) {
            Kind.Extended -> extended = true
            Kind.Profile -> sawProfile = true
            Kind.Alpha -> sawAlpha = true
            Kind.Lossy, Kind.Lossless -> sawImage = true
            Kind.Exif -> if (!sawExif) {
                sawExif = true
                exif = ByteArray(minOf(size, MAX_EXIF_BYTES.toLong()).toInt())
            }
            Kind.Other -> Unit
        }
        if (size == 0L) endChunk() else state = State.ChunkData
    }

    private fun chunkData(byte: Int) {
        if (chunkRead < start.size) start[chunkRead.toInt()] = byte.toByte()
        val count = chunkRead + 1
        when (kind) {
            Kind.Extended -> if (count == EXTENDED_HEADER_BYTES.toLong()) extendedHeader()
            Kind.Alpha -> if (count == 1L) alphaHeader(byte) else lossless?.feed(byte)
            Kind.Lossy -> if (count == LOSSY_HEADER_BYTES.toLong()) lossyHeader()
            Kind.Lossless -> if (count == LOSSLESS_HEADER_BYTES.toLong()) losslessHeader() else lossless?.feed(byte)
            Kind.Exif -> exif?.let { if (chunkRead < it.size) it[chunkRead.toInt()] = byte.toByte() }
            Kind.Profile, Kind.Other -> Unit
        }
        if (lossless?.invalid == true) fail(DamagedImage)
    }

    private fun endChunk() {
        when (kind) {
            Kind.Lossy -> if (chunkSize < LOSSY_HEADER_BYTES) return fail(DamagedImage)
            Kind.Lossless -> if (!endLossless()) return fail(DamagedImage)
            Kind.Alpha -> {
                val stored = width.toLong() * height
                if (chunkSize < 2 || (if (lossless == null) chunkSize - 1 != stored else !endLossless())) return fail(DamagedImage)
                // The whole plane, and as much again that older decoders set aside beside it.
                wholeImageBytes += 2 * stored
            }
            Kind.Exif -> exif?.let { data ->
                orientation = exifOrientation(if (data.startsWith(EXIF_IDENTIFIER)) data.copyOfRange(EXIF_IDENTIFIER.size, data.size) else data)
                exif = null
            }
            Kind.Extended, Kind.Profile, Kind.Other -> Unit
        }
        state = if (chunkSize % 2 == 1L) State.Padding else State.ChunkHeader
    }

    /** Whether the lossless data that ended was whole up to the prefix codes of its pixels. What a decoder keeps for them is then counted. */
    private fun endLossless(): Boolean {
        wholeImageBytes += lossless?.takeIf { it.complete }?.wholeImageBytes ?: return false
        lossless = null
        return true
    }

    private fun extendedHeader() {
        val flags = start[0].toInt()
        if (flags and ANIMATION_FLAG != 0) return fail(UnsupportedFormat)
        announcesAlpha = flags and ALPHA_FLAG != 0
        size(start.uint24(4) + 1, start.uint24(7) + 1)
    }

    private fun lossyHeader() {
        val tag = start.uint24(0)
        val firstPartition = tag ushr 5
        val keyFrame = tag and 1 == 0
        val knownProfile = (tag ushr 1 and 7) <= 3
        val shown = tag ushr 4 and 1 == 1
        val startCode = start[3] == 0x9D.toByte() && start[4] == 0x01.toByte() && start[5] == 0x2A.toByte()
        // At least one partition with the pixels' coefficients follows the first.
        val partitionsFit = firstPartition > 0 && firstPartition < chunkSize - LOSSY_HEADER_BYTES
        if (!keyFrame || !knownProfile || !shown || !startCode || !partitionsFit) return fail(DamagedImage)
        // The upper two bits of each size ask for scaling on display, which no decoder applies.
        size(start.uint16(6) and 0x3FFF, start.uint16(8) and 0x3FFF)
    }

    private fun losslessHeader() {
        val bits = start.uint32(1)
        if (start[0] != LOSSLESS_SIGNATURE || bits ushr 29 != 0L) return fail(DamagedImage)
        size((bits and 0x3FFF).toInt() + 1, (bits ushr 14 and 0x3FFF).toInt() + 1)
        if (failure == null) lossless = LosslessStart(width, height)
    }

    private fun alphaHeader(byte: Int) {
        val compression = byte and 3
        val preprocessing = byte ushr 4 and 3
        if (compression > 1 || preprocessing > 1 || byte ushr 6 != 0) return fail(DamagedImage)
        if (compression == 1) lossless = LosslessStart(width, height)
    }

    /** Takes the size a header states, which must be the same in every header of the file. */
    private fun size(width: Int, height: Int) {
        if (width == 0 || height == 0) return fail(DamagedImage)
        if (width > limits.maxImageSide || height > limits.maxImageSide || width.toLong() * height > limits.maxImagePixels) return fail(ImageTooLarge)
        if (this.width == 0) {
            this.width = width
            this.height = height
            wholeImageBytes += DECODER_BYTES + ROW_STATE_BYTES_PER_COLUMN * width
        } else if (this.width != width || this.height != height) {
            fail(DamagedImage)
        }
    }

    private fun fail(failure: PageFailure) {
        this.failure = failure
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun ByteArray.uint16(at: Int): Int = (this[at].toInt() and 0xFF) or (this[at + 1].toInt() and 0xFF shl 8)

    private fun ByteArray.uint24(at: Int): Int = uint16(at) or (this[at + 2].toInt() and 0xFF shl 16)

    private fun ByteArray.uint32(at: Int): Long = uint16(at).toLong() or (uint16(at + 2).toLong() shl 16)

    private companion object {
        const val EXTENDED_HEADER_BYTES = 10
        const val LOSSY_HEADER_BYTES = 10
        const val LOSSLESS_HEADER_BYTES = 5
        const val LOSSLESS_SIGNATURE: Byte = 0x2F
        const val ANIMATION_FLAG = 0x02
        const val ALPHA_FLAG = 0x10

        /** As much as a JPEG can hold. The orientation stands near the start. */
        const val MAX_EXIF_BYTES = 65_536

        /** What a decoder keeps for an image of any size. */
        const val DECODER_BYTES = 64L * 1024

        /** What a decoder notes of each chunk, which takes more than the eight bytes of an empty one. */
        const val CHUNK_RECORD_BYTES = 64L

        /** Copies of a color profile and the tables a decoder may expand it to, although pages are shown without it. */
        const val PROFILE_STATE_BYTES_PER_BYTE = 16L

        /** The rows being decoded, filtered and scaled, for each pixel of the width. */
        const val ROW_STATE_BYTES_PER_COLUMN = 256L
    }
}
