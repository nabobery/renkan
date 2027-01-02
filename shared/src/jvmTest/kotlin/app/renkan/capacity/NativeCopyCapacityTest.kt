package app.renkan.capacity

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.backup.CopyCapacity
import app.renkan.backup.CopyResult
import app.renkan.backup.DESKTOP_COPY_CAPACITY
import app.renkan.backup.DailyOptions
import app.renkan.backup.DesktopRestores
import app.renkan.backup.DesktopSchedule
import app.renkan.backup.RecoverySecret
import app.renkan.backup.StagedSnapshot
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestZip
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageHeavyLibrary
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import app.renkan.reader.ResourceBudget
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class NativeCopyCapacityTest {
    @Test
    fun measureWhenRequested() {
        val request = System.getProperty("renkan.capacity")?.takeIf { it.startsWith("native:") } ?: return
        val out = Files.createDirectories(Path.of("build/capacity/native"))
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val runs = System.getProperty("renkan.capacityRuns", "1").toInt()
        val heap = System.getProperty("renkan.capacityHeaps", "1g")
        val encrypted = System.getProperty("renkan.capacityEncrypted", "false").toBooleanStrict()
        require(runs > 0 && heap.matches(Regex("[0-9]+[mg]")))
        for (shape in request.removePrefix("native:").split(',')) repeat(runs) { run ->
            val (chapters, pages, revisions) = shape.split('x').map(String::toInt).also { require(it.size == 3) }
            require(chapters in 1..200_000 && pages in 1..200 && revisions in 1..10)
            val log = Files.createTempFile(out, "copy-$shape-$heap-$run-", ".log")
            val child = ProcessBuilder(
                java.toString(), "-Xmx$heap", "-cp", System.getProperty("java.class.path"), NativeCopyTrial::class.java.name,
                chapters.toString(), pages.toString(), revisions.toString(), encrypted.toString(),
            ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                check(child.waitFor(30, TimeUnit.MINUTES)) { "Trial timed out. See $log" }
                check(child.exitValue() == 0 && Files.readString(log).contains("verified=true")) { "Incomplete trial. See $log" }
            } finally {
                if (child.isAlive) child.destroyForcibly().waitFor()
            }
        }
    }
}

/**
 * Copies a library of local chapters with pages on a schedule while a chapter is open, into a folder that already holds
 * the schedule's two previous copies, then recovers the newest copy into an empty library. Encrypted trials use
 * a fresh in-memory secret and desktop limits. A JVM capped at the copy reservation runs without a preview budget.
 */
internal object NativeCopyTrial {
    private const val MIB = 1024L * 1024
    private const val DAY = 86_400_000L

    /** The heap the desktop launcher leaves for the rest of the app, as in desktopApp's Main.kt. */
    private const val OTHER_HEAP_BYTES = 64 * MIB

    @JvmStatic
    fun main(args: Array<String>) = libraryTest { path ->
        val (chapters, pages, revisions) = args.take(3).map(String::toInt)
        val encrypted = args.getOrNull(3).toBoolean()
        val shape = PageHeavyLibrary(chapters, pages, revisions, textLength = 200)
        withLibrary(path) { }
        val filling = System.nanoTime()
        shape.fill(path)
        if (encrypted) {
            rawExecute(path, "UPDATE page SET entry_name = 'Collected Editions/English/High Resolution/' || entry_name")
        }
        println("library rows=${shape.rows} fillNanos=${System.nanoTime() - filling} databaseBytes=${Files.size(Path.of(path))}")
        val root = Path.of(path).parent
        val archive = root.resolve("Reading.cbz")
        Files.write(archive, TestZip.archive(List(3) {
            TestZip.Entry("$it.png", RealImages.stripedPng(800, 1200, first = it), TestZip.DEFLATED)
        }))
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = PathDocuments.describe(archive)
            override suspend fun pickFolder() = null
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val driver = SnapshotDriver()
        val library = LibraryController(
            path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {},
            PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), 16 * MIB)), DesktopPageImaging()),
            open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) },
        )
        val target = root.resolve("target.db")
        val destination = LibraryController(target.toString(), PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope)
        val folder = Files.createDirectory(root.resolve("copies"))
        val probe = DesktopProbe()
        val sampler = Sampler(probe, target, folder)
        val available = Runtime.getRuntime().maxMemory() - ReaderLimits.Desktop.run { inputBytes + tileBytes } - OTHER_HEAP_BYTES
        val constrained = Runtime.getRuntime().maxMemory() == DESKTOP_COPY_CAPACITY.heapBytes
        val restores = if (constrained) null else DesktopRestores(library, root.resolve("backups"), available, scope)
        val memory = restores?.memory ?: ResourceBudget(DESKTOP_COPY_CAPACITY.heapBytes)
        val times = linkedMapOf<String, Long>()
        val endHeap = linkedMapOf<String, Long>()
        val liveHeap = linkedMapOf<String, Long>()
        val key = if (encrypted) RecoverySecret.generate() else null
        suspend fun <T> measure(phase: String, block: suspend () -> T): T {
            sampler.at(phase)
            val start = System.nanoTime()
            return block().also {
                times[phase] = System.nanoTime() - start
                endHeap[phase] = probe.sample().javaUsed
            }
        }
        fun live(phase: String) {
            System.gc()
            liveHeap[phase] = probe.sample().javaUsed
        }
        try {
            withTimeout(600_000) {
                library.state.first { it.loaded && it.activity == null }
                destination.state.first { it.loaded && it.categoriesCurrent }
                library.addFile()
                val listed = library.state.first { it.activity == null && it.editions.any { edition -> edition.chapters.any { it.title == "Reading" } } }
                val chapter = listed.editions.flatMap { it.chapters }.single { it.title == "Reading" }
                library.openChapter(chapter.id)
                val reader = checkNotNull(library.reader.value)
                reader.setViewport(400, 600)
                reader.view.first { it is ReaderView.Showing && it.pages.isNotEmpty() && it.pages.all { page -> page.tiles.isNotEmpty() } }
            }
            val db = library.openDatabase()
            val chapter = checkNotNull(library.reader.value).chapterId
            val revision = db.read { it.manifestRevisions(chapter).single() }
            val position = ReadingPosition(PageAnchor(revision.pages[1].id, 0.25), ReadingMode.SinglePage, ReadingDirection.RightToLeft)
            val update = ReadingPositionUpdate(chapter, 0, revision.id, position, readAt = SourceLinkFixture.at)
            lateinit var save: Deferred<Long>
            val capacity = if (encrypted) DESKTOP_COPY_CAPACITY else with(DESKTOP_COPY_CAPACITY) {
                val trial = limits.copy(totalBytes = 4096 * MIB, snapshot = SnapshotLimits(10_000_000, 4096 * MIB))
                CopyCapacity(trial, heapBytes, recoveryBytes, maxFiles)
            }
            var now = 0L
            val schedule = DesktopSchedule(root.resolve("state"), folder, memory, capacity, { now }, secret = { key })
            val id = schedule.confirm(DailyOptions(2, encrypted = encrypted), 0, acknowledged = true)
            for (earlier in 0 until 2) {
                now = earlier * DAY
                check(schedule.onForeground(db) == CopyResult.Saved)
            }
            now = 2 * DAY
            val recovered = destination.openDatabase()
            rawExecute(target.toString(), "CREATE TRIGGER rollback_copy BEFORE INSERT ON recovery_receipt BEGIN SELECT RAISE(ABORT, 'stop'); END")
            live("initial")
            println("chapters=$chapters pages=$pages revisions=$revisions encrypted=$encrypted heap=${Runtime.getRuntime().maxMemory()} budget=${memory.capacity} initial=${liveHeap["initial"]}")
            sampler.start()
            var read = 0
            measure("readOnly") { db.backupSnapshot(capacity.limits.snapshot, BackupSelection()) { read++ } }
            driver.onSnapshot = {
                val start = System.nanoTime()
                save = scope.async(start = CoroutineStart.UNDISPATCHED) {
                    db.write { it.saveReadingPosition(update) }
                    System.nanoTime() - start
                }
            }
            val staged = measure("snapshot") {
                StagedSnapshot.take(root.resolve("trial-staging"), db, capacity.limits, BackupSelection()).use { it.counts.sum() }
            }
            times["competingSave"] = save.await()
            live("snapshot")
            check(measure("writeAndReadBack") { schedule.onForeground(db) } == CopyResult.Saved)
            live("writeAndReadBack")
            val scan = measure("folderScan") { schedule.discover() }
            val copies = scan.scheduled.getValue(id)
            check(copies.size == 2 && scan.problems.isEmpty()) { "Found ${copies.size} copies and ${scan.problems.size} problems" }
            val file = copies.first()
            if (encrypted) {
                Files.newInputStream(file.path).use { input ->
                    val header = DataInputStream(input)
                    check(header.readLong() == 0x524e4b454e430d0aL && header.readUnsignedByte() == 2)
                    header.readFully(ByteArray(32))
                    val plain = header.readLong()
                    check(plain in 1..capacity.limits.totalBytes)
                    check(Files.size(file.path) == 49 + plain + 16 * ((plain + 65535) / 65536))
                    println("plainBytes=$plain")
                }
            }
            live("folderScan")
            measure("rollback") { assertFailsWith<SQLiteException> { schedule.recover(recovered, target, file, "attempt") } }
            check(recovered.read { it.imports.isFresh() })
            rawExecute(target.toString(), "DROP TRIGGER rollback_copy")
            check(measure("recovery") { schedule.recover(recovered, target, file, "attempt") } == RecoveryResult.Applied)
            live("recovery")
            measure("listing") { destination.showStored(null) }
            check(destination.state.value.editions.sumOf { it.chapters.size } == chapters + 1)
            check(recovered.read { it.readingProgress(chapter).position } == position)
            check(memory.inUse == 0L && library.reader.value != null)
            check(Files.list(root.resolve("state").resolve("staging")).use { it.count() } == 0L)
            schedule.close()
            check(read == staged)
            println("rows=$staged file=${Files.size(file.path)} folderBytes=${Files.list(folder).use { s -> s.mapToLong(Files::size).sum() }}")
            println("elapsedNanos=$times")
            println("endHeap=$endHeap liveHeap=$liveHeap databaseBytes=${Files.size(target)}")
            println("verified=true")
        } finally {
            sampler.stop()
            println("peaks=${sampler.peaks()} disk=${sampler.disk()}")
            restores?.end()
            destination.close()
            library.close()
            scope.cancel()
        }
    }

    private class SnapshotDriver : SQLiteDriver {
        @Volatile var onSnapshot: (() -> Unit)? = null

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    if ("FROM series r " in sql) onSnapshot?.let {
                        onSnapshot = null
                        it()
                    }
                    return db.prepare(sql)
                }
            }
        }
    }
}
