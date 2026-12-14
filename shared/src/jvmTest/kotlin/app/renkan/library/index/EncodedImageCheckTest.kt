package app.renkan.library.index

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals

/** Checks files written by the JDK's own encoders, so the structure rules match real images. */
class EncodedImageCheckTest {

    private fun image(type: Int) = BufferedImage(37, 23, type).apply {
        for (x in 0 until width) for (y in 0 until height) setRGB(x, y, (x * 7 shl 16) or (y * 11 shl 8) or (x + y))
    }

    private fun jpeg(image: BufferedImage, progressive: Boolean): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(out).use { stream ->
            writer.output = stream
            val parameters = writer.defaultWriteParam
            if (progressive) parameters.progressiveMode = ImageWriteParam.MODE_DEFAULT
            writer.write(null, IIOImage(image, null, null), parameters)
        }
        writer.dispose()
        return out.toByteArray()
    }

    private fun png(image: BufferedImage) = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

    private fun check(file: ByteArray): PageImageResult =
        PageImageCheck(ChapterIndexLimits()).apply { update(file, 0, file.size) }.result()

    @Test
    fun baselineAndProgressiveJpegAndPngFromTheJdkAreValid() {
        for (type in listOf(BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_BYTE_GRAY)) {
            val image = image(type)
            for (progressive in listOf(false, true)) {
                assertEquals(PageImageResult.Valid(ImageFormat.Jpeg, 37, 23), check(jpeg(image, progressive)), "type $type, progressive $progressive")
            }
            assertEquals(PageImageResult.Valid(ImageFormat.Png, 37, 23), check(png(image)), "type $type")
        }
    }
}
