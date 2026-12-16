package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.storage.PageOrientation
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.awt.image.DataBuffer
import java.io.IOException
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.ImageInputStreamImpl
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.ImageInfo

/**
 * Decodes bands of PNG and JPEG pages with the Java runtime's image readers, which read only the
 * rows up to the end of a band and keep only the band. The readers read the page's private bytes
 * directly, without the image cache or any other process-wide image setting.
 *
 * A decoded band exists as the reader's image in the page's own sample format, which takes eight
 * bytes a pixel for 16-bit RGBA, as the four-byte array it is converted through, and as the bitmap
 * that is drawn. The reader decodes the stored pixels that hold the band, and the conversion
 * writes them into the array where the page's orientation shows them, so orienting a band takes no
 * more memory.
 *
 * The Java runtime has no WebP reader. [WebpDecoder] uses the one of the bundled Skia library.
 */
class DesktopPageImaging : PageImaging {

    override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
        val format = when (image.format) {
            ImageFormat.Png -> "png"
            ImageFormat.Jpeg -> "jpeg"
            ImageFormat.WebP -> return WebpDecoder(bytes, image)
        }
        val reader = ImageIO.getImageReadersByFormatName(format).asSequence().firstOrNull()
            ?: throw IOException("This runtime has no $format decoder.")
        val input: ImageInputStream = try {
            when (bytes) {
                is PageBytes.InMemory -> ByteArrayImageInputStream(bytes.bytes)
                is PageBytes.InFile -> FileImageInputStream(bytes.path.toFile())
            }
        } catch (failure: Throwable) {
            reader.dispose()
            throw failure
        }
        return try {
            reader.setInput(input, false, true)
            val decoded = reader.getImageTypes(0).next().sampleModel
            val decodedBytesPerPixel = decoded.numDataElements * DataBuffer.getDataTypeSize(decoded.dataType) / 8
            ImageIoDecoder(reader, input, image.orientation, reader.getWidth(0), reader.getHeight(0), decodedBytesPerPixel + CONVERTED_BYTES_PER_PIXEL)
        } catch (failure: Throwable) {
            try {
                reader.dispose()
            } finally {
                input.close()
            }
            throw failure
        }
    }

    private class ImageIoDecoder(
        private val reader: ImageReader,
        private val input: ImageInputStream,
        private val orientation: PageOrientation,
        private val storedWidth: Int,
        private val storedHeight: Int,
        override val extraBytesPerPixel: Int,
    ) : PageDecoder {
        override val width: Int = orientation.displayedWidth(storedWidth, storedHeight)
        override val height: Int = orientation.displayedHeight(storedWidth, storedHeight)

        override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
            val region = orientation.storedRegion(top, bottom, storedWidth, storedHeight)
            val parameters = reader.defaultReadParam.apply {
                sourceRegion = Rectangle(region.x, region.y, region.width, region.height)
                setSourceSubsampling(sample, sample, 0, 0)
            }
            return DecodedTile(reader.read(0, parameters).toOrientedBitmap(orientation))
        }

        override fun close() {
            try {
                reader.dispose()
            } finally {
                input.close()
            }
        }
    }

    /**
     * Decodes a WebP page whole for each band, because Skia's decoder offers no part of it alone,
     * and keeps only the band. It fails when the page's data ends early.
     */
    private class WebpDecoder(private val bytes: PageBytes, private val image: CheckedImage) : PageDecoder {
        private val orientation = image.orientation
        override val width: Int = orientation.displayedWidth(image.width, image.height)
        override val height: Int = orientation.displayedHeight(image.width, image.height)

        // The stored pixels of the band, then the array they are converted through.
        override val extraBytesPerPixel: Int = DECODED_BYTES_PER_PIXEL + CONVERTED_BYTES_PER_PIXEL

        // Every pixel of the page, the decoder's copy of its file, and the array a file is read into for it.
        override val extraBytesPerDecode: Long =
            image.width.toLong() * image.height * DECODED_BYTES_PER_PIXEL + bytes.size * (if (bytes is PageBytes.InFile) 2 else 1)

        override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
            val file = when (bytes) {
                is PageBytes.InMemory -> bytes.bytes
                is PageBytes.InFile -> Files.readAllBytes(bytes.path)
            }
            val region = orientation.storedRegion(top, bottom, image.width, image.height)
            val stored = BufferedImage((region.width + sample - 1) / sample, (region.height + sample - 1) / sample, BufferedImage.TYPE_INT_ARGB)
            Data.makeFromBytes(file).use { data ->
                Codec.makeFromData(data).use { codec ->
                    if (codec.width != image.width || codec.height != image.height) throw IOException("The page decodes to another size than it records.")
                    Bitmap().use { page ->
                        if (!page.allocPixels(ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL, ColorSpace.sRGB))) {
                            throw IOException("There is no memory for the page.")
                        }
                        codec.readPixels(page)
                        val row = ImageInfo(region.width, 1, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL, ColorSpace.sRGB)
                        for (y in 0 until stored.height) {
                            val pixels = page.readPixels(row, row.minRowBytes, region.x, region.y + y * sample) ?: throw IOException("The page cannot be decoded.")
                            for (x in 0 until stored.width) stored.setRGB(x, y, pixels.argb(x * sample * DECODED_BYTES_PER_PIXEL))
                        }
                    }
                }
            }
            return DecodedTile(stored.toOrientedBitmap(orientation))
        }

        private fun ByteArray.argb(at: Int): Int =
            (this[at].toInt() and 0xFF) or (this[at + 1].toInt() and 0xFF shl 8) or (this[at + 2].toInt() and 0xFF shl 16) or (this[at + 3].toInt() shl 24)

        override fun close() = Unit
    }

    private companion object {
        const val DECODED_BYTES_PER_PIXEL = 4

        /** The array of four-byte pixels a band is converted through on its way to the bitmap. */
        const val CONVERTED_BYTES_PER_PIXEL = 4
    }
}

/**
 * This image as [orientation] shows it, converted through one array of four-byte unpremultiplied
 * pixels that is copied once into the bitmap's native pixels.
 */
private fun BufferedImage.toOrientedBitmap(orientation: PageOrientation): ImageBitmap {
    val shownWidth = orientation.displayedWidth(width, height)
    val shownHeight = orientation.displayedHeight(width, height)
    val pixels = ByteArray(shownWidth * shownHeight * 4)
    var offset = 0
    for (y in 0 until shownHeight) {
        for (x in 0 until shownWidth) {
            val index = orientation.storedIndex(x, y, width, height)
            val argb = getRGB(index % width, index / width)
            pixels[offset++] = argb.toByte()
            pixels[offset++] = (argb shr 8).toByte()
            pixels[offset++] = (argb shr 16).toByte()
            pixels[offset++] = (argb ushr 24).toByte()
        }
    }
    val info = ImageInfo.makeS32(shownWidth, shownHeight, ColorAlphaType.UNPREMUL)
    val bitmap = Bitmap()
    // Copies the array into the bitmap's only native pixels; allocating them first would hold a second copy until replaced.
    check(bitmap.installPixels(info, pixels, info.minRowBytes)) { "The band's pixels could not be installed." }
    return bitmap.asComposeImageBitmap()
}

/** An image input stream over bytes already in memory, so the reader needs no copy or cache of them. */
private class ByteArrayImageInputStream(private val bytes: ByteArray) : ImageInputStreamImpl() {

    override fun read(): Int {
        checkClosed()
        bitOffset = 0
        return if (streamPos >= bytes.size) -1 else bytes[streamPos++.toInt()].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        checkClosed()
        bitOffset = 0
        if (length == 0) return 0
        val available = bytes.size - streamPos
        if (available <= 0) return -1
        val count = minOf(length.toLong(), available).toInt()
        bytes.copyInto(buffer, offset, streamPos.toInt(), streamPos.toInt() + count)
        streamPos += count
        return count
    }

    override fun length(): Long = bytes.size.toLong()
}
