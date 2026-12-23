package app.renkan.capacity

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.backup.BackupController
import app.renkan.backup.BackupFiles
import app.renkan.backup.CopyCapacity
import app.renkan.backup.CopyLimits
import app.renkan.backup.CopyResult
import app.renkan.backup.DailyOptions
import app.renkan.backup.DESKTOP_COPY_CAPACITY
import app.renkan.backup.DesktopSchedule
import app.renkan.backup.RecoverySecret
import app.renkan.backup.forget
import app.renkan.backup.keep
import app.renkan.backup.loadOrNull
import app.renkan.backup.platformSecretStore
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
        val request = System.getProperty("renkan.capacity")?.takeIf { it.startsWith("native:") || it.startsWith("desktop:") } ?: return
        val mode = request.substringBefore(':')
        val out = Files.createDirectories(Path.of("build/capacity/native"))
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val runs = System.getProperty("renkan.capacityRuns", "1").toInt()
        require(runs > 0)
        for (size in request.substringAfter(':').split(',').map(String::toInt)) repeat(runs) { run ->
            require(size in 1..100_000)
            val log = Files.createTempFile(out, "copy-$size-$run-", ".log")
            val child = ProcessBuilder(
                java.toString(), "-Xmx512m", "-cp", System.getProperty("java.class.path"), NativeCopyTrial::class.java.name, size.toString(), mode,
            ).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                check(child.waitFor(5, TimeUnit.MINUTES)) { "Trial timed out. See $log" }
                check(child.exitValue() == 0 && Files.readString(log).contains("verified=true")) { "Incomplete trial. See $log" }
            } finally {
                if (child.isAlive) child.destroyForcibly().waitFor()
            }
        }
    }
}

internal object NativeCopyTrial {
    private const val MIB = 1024L * 1024

    @JvmStatic
    fun main(args: Array<String>) = libraryTest { path ->
        val chapters = args[0].toInt()
        val desktop = args.getOrNull(1) == "desktop"
        val source = SourceLinkFixture.addSources(path).first()
        withLibrary(path) { database ->
            database.write { writer ->
                val listing = SourceLinkFixture.listing(List(chapters) { "/chapter/$it" })
                writer.remote.addEdition(writer.remote.sourceTicket(source), listing, SourceLinkFixture.at)
            }
        }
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
            path, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {},
            PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), 16 * MIB)), DesktopPageImaging()),
            open = { LibraryDatabase.open(it, driver) },
        )
        val target = root.resolve("target.db")
        val destination = LibraryController(target.toString(), PathDocuments(), picker, NoGrants, scope)
        val folder = Files.createDirectory(root.resolve("copies"))
        val probe = DesktopProbe()
        val sampler = Sampler(probe, target, folder)
        val previews = BackupController(BackupFiles { null }, root.resolve("previews"), library.state, 256 * MIB, scope)
        val times = linkedMapOf<String, Long>()
        val endHeap = linkedMapOf<String, Long>()
        // With the desktop limits the secret goes through this system's store, under the trial's own folder and a name
        // of its own, which is removed however the trial ends.
        val store = platformSecretStore(root.resolve("data"))
        val trialSecret = "renkan-trial-${kotlin.uuid.Uuid.random()}"
        suspend fun <T> measure(phase: String, block: suspend () -> T): T {
            sampler.at(phase)
            val start = System.nanoTime()
            return block().also {
                times[phase] = System.nanoTime() - start
                endHeap[phase] = probe.sample().javaUsed
            }
        }
        try {
            withTimeout(60_000) {
                library.state.first { it.loaded && it.activity == null }
                destination.state.first { it.loaded && it.categoriesCurrent }
                library.addFile()
                val listed = library.state.first { it.editions.size == 2 && it.activity == null }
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
            driver.onSnapshot = {
                val start = System.nanoTime()
                save = scope.async(start = CoroutineStart.UNDISPATCHED) {
                    db.write { it.saveReadingPosition(update) }
                    System.nanoTime() - start
                }
            }
            val selection = BackupSelection(true, true)
            val memory = previews.memory
            val capacity = if (desktop) {
                DESKTOP_COPY_CAPACITY
            } else {
                CopyCapacity(CopyLimits(32 * MIB, 64 * 1024, SnapshotLimits(300_000, 24 * MIB)), memory.capacity, 128 * MIB, 10)
            }
            val limits = capacity.limits
            val key = RecoverySecret.generate()
            if (desktop) check(store.keep(trialSecret, key))
            val schedule = DesktopSchedule(root.resolve("state"), folder, memory, capacity, secret = { if (desktop) store.loadOrNull(trialSecret) else key })
            val id = schedule.confirm(DailyOptions(2, true, selection), 0, acknowledged = true)
            val recovered = destination.openDatabase()
            rawExecute(target.toString(), "CREATE TRIGGER rollback_copy BEFORE INSERT ON recovery_receipt BEGIN SELECT RAISE(ABORT, 'stop'); END")
            println("chapters=$chapters heap=${Runtime.getRuntime().maxMemory()} initial=${probe.sample().javaUsed}")
            sampler.start()
            val count = measure("snapshot") { db.backupSnapshot(limits.snapshot, selection).size }
            times["competingSave"] = save.await()
            check(measure("writeAndReadBack") { schedule.onForeground(db) } == CopyResult.Saved)
            val file = measure("verify") { schedule.discover().scheduled.getValue(id).single() }
            measure("rollback") { assertFailsWith<SQLiteException> { schedule.recover(recovered, target, file, "attempt") } }
            check(recovered.read { it.imports.isFresh() })
            rawExecute(target.toString(), "DROP TRIGGER rollback_copy")
            check(measure("recovery") { schedule.recover(recovered, target, file, "attempt") } == RecoveryResult.Applied)
            measure("listing") { destination.showStored(null) }
            check(destination.state.value.editions.sumOf { it.chapters.size } == chapters + 1)
            check(recovered.read { it.readingProgress(chapter).position } == position)
            check(memory.inUse == 0L && library.reader.value != null)
            schedule.close()
            println("rows=$count file=${Files.size(file.path)} elapsedNanos=$times")
            println("endHeap=$endHeap databaseBytes=${Files.size(target)}")
            println("verified=true")
        } finally {
            if (desktop) store.forget(trialSecret)
            sampler.stop()
            println("peaks=${sampler.peaks()} disk=${sampler.disk()}")
            previews.end()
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
