package app.renkan.capacity

import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.BackupDecoding
import app.renkan.backup.CompressedBackup
import app.renkan.backup.CopyCapacity
import app.renkan.backup.CopyLimits
import app.renkan.backup.CopyResult
import app.renkan.backup.DESKTOP_EXPORT_CAPACITY
import app.renkan.backup.DailyOptions
import app.renkan.backup.DesktopBackupExports
import app.renkan.backup.DesktopRestores
import app.renkan.backup.DesktopSchedule
import app.renkan.backup.ExportCapacity
import app.renkan.backup.ExportRequest
import app.renkan.backup.ExportSource
import app.renkan.backup.ExportStep
import app.renkan.backup.ExportTarget
import app.renkan.backup.androidContents
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestZip
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * Measures a desktop export when asked with `-Prenkan.capacity=export:<chapters>,...`. Each shape and size runs in a
 * fresh 1 GiB JVM, as the desktop app does, with a chapter open and a scheduled copy started beside the export.
 */
class ExportCapacityTest {
    @Test
    fun measureWhenRequested() {
        val request = System.getProperty("renkan.capacity")?.takeIf { it.startsWith("export:") } ?: return
        val out = Files.createDirectories(Path.of("build/capacity/export"))
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val runs = System.getProperty("renkan.capacityRuns", "1").toInt()
        require(runs > 0)
        for (size in request.removePrefix("export:").split(',').map(String::toInt)) for (shape in Shape.entries) repeat(runs) { run ->
            require(size in 1..200_000)
            val log = Files.createTempFile(out, "export-$shape-$size-$run-", ".log")
            val child = ProcessBuilder(
                java.toString(), "-Xmx1g", "-cp", System.getProperty("java.class.path"), ExportTrial::class.java.name, shape.name, size.toString(),
            ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                check(child.waitFor(10, TimeUnit.MINUTES)) { "Trial timed out. See $log" }
                check(child.exitValue() == 0 && Files.readString(log).contains("verified=true")) { "Incomplete trial. See $log" }
            } finally {
                if (child.isAlive) child.destroyForcibly().waitFor()
            }
        }
    }
}

internal object ExportTrial {
    private const val MIB = 1024L * 1024

    @JvmStatic
    fun main(args: Array<String>) = libraryTest { path ->
        val shape = Shape.valueOf(args[0])
        val chapters = args[1].toInt()
        val root = Path.of(path).parent
        val input = root.resolve("input.tachibk")
        writeCapacityBackup(CapacitySpec(shape, chapters, 52), Files.newOutputStream(input))
        val backup = CompressedBackup().decode(AndroidBackupApp.Komikku) { Files.newInputStream(input) }
        seed(path, androidContents(assertIs<BackupDecoding.Decoded>(backup)))
        // The generated keys are opaque. Path-only keys are what an export can write.
        rawExecute(
            path,
            "UPDATE imported_edition SET series_key = '/' || series_key",
            "UPDATE imported_chapter SET chapter_key = '/' || chapter_key",
        )
        val archive = root.resolve("Reading.cbz")
        Files.write(archive, TestZip.archive(List(3) { TestZip.Entry("$it.png", RealImages.stripedPng(800, 1200, first = it), TestZip.DEFLATED) }))
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = PathDocuments.describe(archive)
            override suspend fun pickFolder() = null
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(
            path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope,
            reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), 16 * MIB)), DesktopPageImaging()),
        )
        // The launcher's share: what is left beside an open chapter's budgets and the rest of the app.
        val available = Runtime.getRuntime().maxMemory() - ReaderLimits.Desktop.run { inputBytes + tileBytes } - 64 * MIB
        val restores = DesktopRestores(library, root.resolve("backups"), available, scope)
        // Outside the app's data, where an export may be saved.
        val outside = Files.createTempDirectory("renkan-export-trial")
        val destination = outside.resolve("export.tachibk")
        val measured = DESKTOP_EXPORT_CAPACITY.let { ExportCapacity(Int.MAX_VALUE, it.heapBytes, it.read, it.file) }
        val exports = DesktopBackupExports(library, restores.memory, scope, { destination }, measured)
        val copies = Files.createDirectory(root.resolve("copies"))
        val copyCapacity = CopyCapacity(CopyLimits(64 * MIB, 64 * 1024, SnapshotLimits(1_000_000, 64 * MIB)), 256 * MIB, 128 * MIB, 10)
        val schedule = DesktopSchedule(root.resolve("state"), copies, restores.memory, copyCapacity)
        val probe = DesktopProbe()
        val sampling = AtomicBoolean(true)
        val peak = AtomicLong()
        try {
            withTimeout(120_000) {
                library.state.first { it.loaded && it.activity == null }
                library.addFile()
                val listed = library.state.first { state -> state.activity == null && state.editions.any { e -> e.chapters.any { it.title == "Reading" } } }
                library.openChapter(listed.editions.flatMap { it.chapters }.single { it.title == "Reading" }.id)
                val reader = checkNotNull(library.reader.value)
                reader.setViewport(400, 600)
                reader.view.first { it is ReaderView.Showing && it.pages.isNotEmpty() && it.pages.all { page -> page.tiles.isNotEmpty() } }
            }
            val db = library.openDatabase()
            schedule.confirm(DailyOptions(2, selection = BackupSelection(true, true)), 0, acknowledged = true)
            exports.findSources()
            val collection = exports.state.first { it.loaded }.sources.filterIsInstance<ExportSource.Collection>().single()
            repeat(3) { System.gc() }
            val initial = probe.sample().javaUsed
            val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
            pools.forEach { it.resetPeakUsage() }
            val sampler = thread(name = "export-sampler") {
                while (sampling.get()) {
                    peak.accumulateAndGet(probe.sample().javaUsed, ::maxOf)
                    Thread.sleep(2)
                }
            }
            println("shape=$shape chapters=$chapters heap=${Runtime.getRuntime().maxMemory()} budget=${restores.memory.capacity} initial=$initial")
            val request = ExportRequest(collection, ExportTarget.Komikku, paths = true, notes = true, searches = true, acknowledged = true)
            val copy = scope.async { schedule.onForeground(db) }
            var start = System.nanoTime()
            exports.review(request)
            val reviewed = exports.state.first { it.step is ExportStep.Reviewed || it.step is ExportStep.Refused }.step
            val reviewNanos = System.nanoTime() - start
            val review = assertIs<ExportStep.Reviewed>(reviewed, "$reviewed").review
            val copied = copy.await()
            start = System.nanoTime()
            exports.save()
            val saved = exports.state.first { it.step is ExportStep.Saved || it.step is ExportStep.Refused }.step
            val saveNanos = System.nanoTime() - start
            assertIs<ExportStep.Saved>(saved, "$saved")
            sampling.set(false)
            sampler.join()
            val poolPeaks = pools.sumOf { it.peakUsage.used }
            repeat(3) { System.gc() }
            val after = probe.sample().javaUsed
            val id = db.read { it.imports.collections(10) }.single().id
            start = System.nanoTime()
            db.readExport(ExportScope.Collection(id), measured.read)
            val readNanos = System.nanoTime() - start
            val file = CompressedBackup().decode(AndroidBackupApp.Komikku) { Files.newInputStream(destination) }
            val written = assertIs<BackupDecoding.Decoded>(file).snapshot.series.sumOf { it.chapters.size }
            check(review.chapters == chapters && written == chapters && restores.memory.inUse == 0L && library.reader.value != null)
            println(
                "titles=${review.titles} chapters=${review.chapters} copy=$copied reviewNanos=$reviewNanos saveNanos=$saveNanos " +
                    "readTransactionNanos=$readNanos fileBytes=${Files.size(destination)} peakJavaUsed=${peak.get()} rise=${peak.get() - initial} " +
                    "poolPeakDelta=${poolPeaks - initial} retainedAfter=${after - initial}",
            )
            check(copied == CopyResult.Saved || copied == CopyResult.CapacityUnavailable)
            println("verified=true")
        } finally {
            sampling.set(false)
            schedule.close()
            exports.close()
            restores.end()
            library.close()
            scope.cancel()
            Files.deleteIfExists(destination)
            Files.deleteIfExists(outside)
        }
    }
}
