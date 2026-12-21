package app.renkan.backup

import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Set RENKAN_EXPORT_SAMPLES=1 to keep synthetic files for recipient restore and replay checks. */
class AndroidExportSampleTest {
    @Test
    fun addDateVariantsWithOneSearchAfterNormalization() {
        val samples = if (System.getenv("RENKAN_EXPORT_SAMPLES") == "1") {
            Files.createTempDirectory(Files.createDirectories(Path.of("build", "export")), "samples-")
        } else null
        for ((name, date) in listOf("newer" to 1700000000000L, "older" to 1500000000000L, "absent" to null)) libraryTest { path ->
            seed(path) {
                source(42, "Sample source")
                category("Sample shelf", 1) { varint(100, 2) }
                series(42, "/series/sample") {
                    text(3, "Sample title")
                    date?.let { varint(13, it) }
                    varint(17, 1)
                    varint(101, 4)
                    varint(103, 2)
                    chapter("/chapter/1", "Chapter 1") {
                        varint(5, 1)
                        varint(6, 9)
                        float(9, 1f)
                    }
                }
                generatedSearch(42, "sample")
                generatedSearch(42, "sample", "[]")
            }
            val projection = withLibrary(path) { it.readExport(ExportScope.Collection(someCollection), exportLimits()) }
            for (target in AndroidBackupApp.entries) {
                val export = requireNotNull(projection.prepare(target, ExportChoices(privatePaths = true, searches = true)))
                val expected = export.snapshot
                assertEquals(date, expected.series.single().addedAt.let { if (it.isWritten) it.value.raw else null })
                assertEquals(if (target == AndroidBackupApp.Komikku) 1 else 0, expected.savedSearches.size)
                export.withVerifiedFile(Path.of(path).parent, BackupLimits()) { file ->
                    assertTrue(Files.size(file) > 0)
                    if (samples != null) Files.copy(file, samples.resolve("$target-$name.tachibk"))
                }
            }
        }
    }
}
