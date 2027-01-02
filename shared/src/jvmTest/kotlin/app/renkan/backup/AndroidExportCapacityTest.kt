package app.renkan.backup

import app.renkan.capacity.CapacitySpec
import app.renkan.capacity.Shape
import app.renkan.capacity.writeCapacityBackup
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.measureTimedValue

/**
 * Desktop observations only. Set RENKAN_EXPORT_CHAPTERS to a comma-separated list of sizes to measure isolated generated
 * libraries, and RENKAN_EXPORT_SAMPLES=1 to keep each file under `build/export/` for recipient restores.
 */
class AndroidExportCapacityTest {
    @Test
    fun measureProjectionThroughVerification() {
        val counts = System.getenv("RENKAN_EXPORT_CHAPTERS")?.split(',')?.map(String::toInt) ?: return
        require(counts.all { it in setOf(1000, 10000, 20000, 200000) } && counts.distinct() == counts) { "Sizes must be distinct supported sizes: $counts" }
        val samples = if (System.getenv("RENKAN_EXPORT_SAMPLES") == "1") {
            Files.createTempDirectory(Files.createDirectories(Path.of("build", "export")), "capacity-")
        } else null
        val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
        for (count in counts) for (shape in Shape.entries) libraryTest { path ->
            val folder = Path.of(path).parent
            val input = folder.resolve("input.tachibk")
            writeCapacityBackup(CapacitySpec(shape, count, 52), Files.newOutputStream(input))
            val backup = CompressedBackup().decode(AndroidBackupApp.Komikku) { Files.newInputStream(input) }
            seed(path, androidContents(assertIs<BackupDecoding.Decoded>(backup)))
            // The capacity fixtures use opaque keys. Give the synthetic library path-only keys before measuring.
            rawExecute(
                path,
                "UPDATE imported_edition SET series_key = '/' || series_key",
                "UPDATE imported_chapter SET chapter_key = '/' || chapter_key",
                "UPDATE imported_chapter SET chapter_key = chapter_key || '?omit' WHERE rowid % 100 = 0",
            )
            withLibrary(path) { db ->
                repeat(3) { System.gc() }
                val before = pools.sumOf { it.usage.used }
                pools.forEach { it.resetPeakUsage() }
                val (projection, read) = measureTimedValue { db.readExport(ExportScope.Collection(someCollection), exportLimits()) }
                val (size, prepare) = measureTimedValue {
                    val export = requireNotNull(projection.prepare(AndroidBackupApp.Komikku, ExportChoices(privatePaths = true, searches = true)))
                    assertEquals(count - count / 100, export.snapshot.series.sumOf { it.chapters.size })
                    export.withVerifiedFile(folder, BackupLimits()) { Files.size(it) }
                }
                val peak = pools.sumOf { it.peakUsage.used } - before
                println("Export $shape chapters=$count read=$read prepareAndVerify=$prepare gzipBytes=$size heapPoolPeakDelta=$peak")
                for (target in AndroidBackupApp.entries) {
                    val export = requireNotNull(projection.prepare(target, ExportChoices(privatePaths = true, searches = true)))
                    val file = export.snapshot
                    val (gzip, inflated) = export.withVerifiedFile(folder, BackupLimits()) { staged ->
                        samples?.let { Files.copy(staged, it.resolve("$target-$shape-$count.tachibk")) }
                        Files.size(staged) to GZIPInputStream(Files.newInputStream(staged)).use { it.transferTo(OutputStream.nullOutputStream()) }
                    }
                    println(
                        "Recipient $target $shape chapters=$count titles=${file.series.size} writtenChapters=${file.series.sumOf { it.chapters.size }} " +
                            "categories=${file.categories.size} searches=${file.savedSearches.size} gzipBytes=$gzip inflatedBytes=$inflated",
                    )
                }
            }
        }
    }
}
