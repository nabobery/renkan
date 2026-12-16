package app.renkan.source

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePages
import app.renkan.library.index.TestImages
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SourceCoversTest {
    @Test
    fun coverAskedForBeforeTheOthersWereForgottenIsNotKept() {
        val root = Files.createTempDirectory("renkan-covers").toRealPath()
        try {
            val covers = SourceCovers(PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root, Long.MAX_VALUE)), DesktopPageImaging()))
            var asked = 0
            fun pages(meanwhile: () -> Unit) = RemotePages(
                ChapterIndexLimits(),
                source = { RemotePageImage(TestImages.png(30, 40).inputStream()).also { asked++ } },
                digests = { _, sha256, _ -> sha256.also { meanwhile() } },
            )
            runBlocking {
                withTimeout(20_000) {
                    covers.cover("key") { pages(meanwhile = covers::forget) }
                    covers.cover("key") { pages {} }
                    assertEquals(2, asked)
                    covers.cover("key") { pages {} }
                    assertEquals(2, asked)
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
