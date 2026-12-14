package app.renkan.reader

import androidx.compose.ui.graphics.toComposeImageBitmap
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import java.awt.Rectangle
import java.awt.image.DataBuffer
import java.io.IOException
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.ImageInputStreamImpl

/**
 * Decodes bands of PNG and JPEG pages with the Java runtime's image readers, which read only the
 * rows up to the end of a band and keep only the band. The readers read the page's private bytes
 * directly, without the image cache or any other process-wide image setting.
 *
 * A decoded band exists as the reader's image in the page's own sample format, which takes eight
 * bytes a pixel for 16-bit RGBA, as the four-byte array it is converted through, and as the bitmap
 * that is drawn.
 */
class DesktopPageImaging : PageImaging {

    override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
        val format = when (image.format) {
            ImageFormat.Png -> "png"
            ImageFormat.Jpeg -> "jpeg"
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
            ImageIoDecoder(reader, input, reader.getWidth(0), reader.getHeight(0), decodedBytesPerPixel + CONVERTED_BYTES_PER_PIXEL)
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
        override val width: Int,
        override val height: Int,
        override val extraBytesPerPixel: Int,
    ) : PageDecoder {
        override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
            val parameters = reader.defaultReadParam.apply {
                sourceRegion = Rectangle(0, top, width, bottom - top)
                setSourceSubsampling(sample, sample, 0, 0)
            }
            return DecodedTile(reader.read(0, parameters).toComposeImageBitmap())
        }

        override fun close() {
            try {
                reader.dispose()
            } finally {
                input.close()
            }
        }
    }

    private companion object {
        /** The array of four-byte pixels a band is converted through on its way to the bitmap. */
        const val CONVERTED_BYTES_PER_PIXEL = 4
    }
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
