package app.renkan.backup

import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException

class AndroidExportFileTest {
    @Test
    fun verifiesGzipAndCleansUpEvenOnRefusalOrCancellation() = libraryTest { path ->
        seed(path) {
            source(7, "Sample")
            series(7, "/series") {
                text(3, "Sample"); text(6, "漫画".repeat(5000))
                chapter("/first") { varint(5, 1); varint(6, 42) }
            }
        }
        val projection = withLibrary(path) { it.readExport(ExportScope.Collection(someCollection), exportLimits()) }
        val export = requireNotNull(projection.prepare(AndroidBackupApp.Mihon, ExportChoices(privatePaths = true)))
        val directory = Files.createTempDirectory("export")
        try {
            val bytes = export.withVerifiedFile(directory, BackupLimits()) { file ->
                val decoded = assertIs<BackupDecoding.Decoded>(CompressedBackup().decode(AndroidBackupApp.Mihon) { Files.newInputStream(file) })
                assertEquals(BackupEncoding.VerifiedGzip, decoded.encoding)
                assertEquals(export.snapshot, decoded.snapshot)
                Files.readAllBytes(file)
            }
            val exact = BackupLimits(maxCompressedBytes = bytes.size.toLong())
            assertFailsWith<CancellationException> {
                export.withVerifiedFile(directory, exact) {
                    assertContentEquals(bytes, Files.readAllBytes(it))
                    throw CancellationException()
                }
            }
            assertFailsWith<IllegalArgumentException> {
                export.withVerifiedFile(directory, exact.copy(maxCompressedBytes = bytes.size - 1L)) { error("Oversized output") }
            }
            assertTrue(Files.newDirectoryStream(directory).use { !it.iterator().hasNext() })
        } finally {
            Files.delete(directory)
        }
    }
}
