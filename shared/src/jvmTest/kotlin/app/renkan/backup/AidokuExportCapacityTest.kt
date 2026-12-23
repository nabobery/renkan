package app.renkan.backup

import app.renkan.capacity.CapacitySpec
import app.renkan.capacity.Shape
import app.renkan.capacity.writeCapacityBackup
import app.renkan.library.storage.ExportLimits
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.MergeTooLargeException
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.measureTimedValue

/**
 * Desktop observations only. Set RENKAN_AIDOKU_EXPORT_CHAPTERS to measure an isolated generated library, read with the
 * desktop's limits, in a test JVM with the desktop app's 1 GiB heap.
 */
class AidokuExportCapacityTest {
    @Test
    fun measureProjectionThroughVerification() {
        val count = System.getenv("RENKAN_AIDOKU_EXPORT_CHAPTERS")?.toInt() ?: return
        require(count in setOf(1000, 20000, 25000, 200000))
        val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
        val capacity = DESKTOP_AIDOKU_CAPACITY
        // Read past the desktop's limits, so that every size is measured and the smallest limits it needs are found.
        val probe = ExportLimits(MergeLimits(10_000_000, 100_000_000, 1L shl 32, 1L shl 32, 1L shl 32), 50_000_000, 5_000_000_000)
        println("Aidoku export maxHeap=${Runtime.getRuntime().maxMemory()}")
        for (shape in Shape.entries) libraryTest { path ->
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
                val (projection, read) = measureTimedValue { db.readExport(ExportScope.Collection(someCollection), probe) }
                val (prepared, prepare) = measureTimedValue {
                    projection.prepareAidoku(ExportChoices(privatePaths = true), JavaCanonicalText, BackupLimits(), "Capacity", 1_700_000_000_000L)
                }
                val plan = prepared ?: return@withLibrary println("Aidoku export $shape chapters=$count prepare=$prepare noTitleFits")
                // Aidoku numbers chapters in 16 bits, so a title with more than 32,768 stays out.
                val eligible = projection.titles.map { title -> title.chapters.count { !it.key.endsWith("?omit") } }
                assertEquals(eligible.filter { it <= Short.MAX_VALUE + 1 }.sum(), plan.export.books.sumOf { it.chapters.size })
                val (size, stage) = measureTimedValue {
                    AidokuBackupEncoder(folder, ResourceBudget(capacity.heapBytes), BackupLimits()).stage(plan.export) { _, bytes -> bytes }
                }
                val peak = pools.sumOf { it.peakUsage.used } - before
                val books = plan.export.books
                val records = plan.export.categories.size + books.sumOf { book ->
                    1 + (if (book.inLibrary) 1 + book.categories.size else 0) + book.chapters.size + book.chapters.count { it.history != null }
                }
                println("Aidoku export $shape chapters=$count read=$read prepare=$prepare stageAndVerify=$stage jsonBytes=$size heapPoolPeakDelta=$peak titles=${books.size} chapters=${books.sumOf { it.chapters.size }} records=$records")
                val generous = probe.read
                val needed = listOf<Pair<String, (Long) -> MergeLimits>>(
                    "maxQueries" to { generous.copy(maxQueries = it) },
                    "maxRows" to { generous.copy(maxRows = it) },
                    "maxTextBytes" to { generous.copy(maxTextBytes = it) },
                    "maxTitleBytes" to { generous.copy(maxTitleBytes = it) },
                    "maxKeptBytes" to { generous.copy(maxKeptBytes = it) },
                ).map { (name, limit) ->
                    name to smallest { value ->
                        try {
                            db.readExport(ExportScope.Collection(someCollection), ExportLimits(limit(value), probe.maxPatternNodes, probe.maxScanSteps))
                            true
                        } catch (_: MergeTooLargeException) {
                            false
                        }
                    }
                }
                println("Aidoku export $shape chapters=$count smallestReadLimits=$needed")
                val admitted = try {
                    val limited = db.readExport(ExportScope.Collection(someCollection), capacity.read)
                        .prepareAidoku(ExportChoices(privatePaths = true), JavaCanonicalText, capacity.file, "Capacity", 1_700_000_000_000L)
                    limited != null && AidokuBackupEncoder(folder, ResourceBudget(capacity.heapBytes), capacity.file).stage(limited.export) { _, _ -> true }
                } catch (_: MergeTooLargeException) {
                    false
                } catch (_: AidokuExportTooLargeException) {
                    false
                }
                println("Aidoku export $shape chapters=$count desktopLimitsAdmit=$admitted")
            }
        }
    }
}

/** The smallest value that [fits], which holds for every larger value. */
private suspend fun smallest(fits: suspend (Long) -> Boolean): Long {
    var high = 1L
    while (!fits(high)) high *= 2
    var low = high / 2
    while (low + 1 < high) {
        val middle = (low + high) / 2
        if (fits(middle)) high = middle else low = middle
    }
    return high
}
