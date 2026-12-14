package app.renkan.reader

import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.reader.RealImages.bandColor
import app.renkan.reader.RealImages.close
import app.renkan.reader.RealImages.colorAt
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * Run by [DesktopReadingTest] in a small heap. "bands" decodes bands across a 1200 × 30000 striped
 * PNG file the way a reading session does; "whole" decodes the whole image, which must not fit.
 */
object StripMemoryChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val (mode, path) = args
        when (mode) {
            "bands" -> {
                val copy = Files.copy(Path.of(path), Path.of("$path.page"))
                val bytes = PageBytes.InFile(app.renkan.library.access.StagedFile(copy), Files.size(copy))
                val decoder = DesktopPageImaging().open(bytes, CheckedImage(ImageFormat.Png, 1200, 30_000, bytes.size, 0))
                decoder.use {
                    for (sample in listOf(1, 2)) {
                        for (top in listOf(0, 14_000, 29_128, 7_000, 22_000)) {
                            val band = decoder.decode(top, top + 872, sample).image
                            check(band.width == 1200 / sample) { "Band width ${band.width} at sample $sample." }
                            check(close(band.colorAt(band.width / 2, 0), bandColor(top / 1000))) { "Wrong colour at row $top." }
                        }
                    }
                }
                bytes.close()
                println("ok")
            }
            "whole" -> {
                val image = ImageIO.read(File(path))
                println("decoded ${image.width}x${image.height}")
            }
        }
        exitProcess(0)
    }
}
