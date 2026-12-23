package app.renkan.backup

import app.renkan.catalog.ProtoWriter
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.ExportLimits
import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

class AidokuExportFileTest {
    private val date = 1_700_000_000_123L
    private val choices = ExportChoices(privatePaths = true)
    private val collection = ExportScope.Collection(someCollection)
    private val capacity = AidokuExportCapacity(exportLimits(), BackupLimits(), heapBytes = 1024)

    private fun ProtoWriter.sample() {
        category("Reading", 4)
        category("Caf\u00e9", 5)
        series(7, "/books/1") {
            text(3, "漫画"); varint(13, date); varint(17, 4); varint(17, 5)
            chapter("/one", "Chapter 1") { varint(4, 1); varint(6, 34); float(9, 1.5f); varint(10, 1) }
            chapter("/two", "Chapter 2") { varint(6, 3); varint(10, 0) }
            message(104) { text(1, "/one"); varint(2, date + 1000) }
        }
        series(8, "/outside") { text(3, "Outside"); varint(100, 0); chapter("/seen", "Seen") { varint(6, 0); varint(10, 0) }; message(104) { text(1, "/seen"); varint(2, date) } }
    }

    @Test
    fun libraryRoundTripsThroughTheAidokuDecoderWithPagesFromOne() = libraryTest { path ->
        seed(path) { sample() }
        val plan = requireNotNull(withLibrary(path) { it.readExport(collection, exportLimits()) }.prepareAidoku(choices, JavaCanonicalText, BackupLimits(), "Renkan", date))
        val directory = Files.createTempDirectory("aidoku-export")
        try {
            AidokuBackupEncoder(directory, ResourceBudget(1024), BackupLimits()).stage(plan.export) { file, _ ->
                val decoded = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(file) })
                val snapshot = decoded.snapshot
                assertTrue(decoded.report.ambiguities.isEmpty())
                assertEquals("Renkan", snapshot.name)
                val keys = listOf(ImportedSeriesKey(ImportedSourceKey.Scoped("7"), "/books/1"), ImportedSeriesKey(ImportedSourceKey.Scoped("8"), "/outside"))
                assertEquals(keys, snapshot.manga!!.map { it.key })
                assertEquals(listOf("漫画", "Outside"), snapshot.manga.map { it.title })
                assertEquals(listOf("Reading", "Caf\u00e9"), snapshot.categories!!.map { it.title })
                val membership = snapshot.library!!.single()
                assertEquals(keys.first(), membership.series)
                assertEquals(listOf("Reading", "Caf\u00e9"), membership.categories)
                assertEquals(date, membership.addedAt.epochMilliseconds)
                assertNull(membership.openedAt?.epochMilliseconds)
                val chapters = snapshot.chapters!!
                assertEquals(listOf("/two", "/one", "/seen"), chapters.map { it.key })
                assertEquals(listOf(0L, 1L, 0L), chapters.map { it.order })
                assertEquals(listOf(null, 1.5f, null), chapters.map { it.number })
                val history = snapshot.history!!.associateBy { it.chapterKey }
                assertEquals(ImportedPage(35, PageBase.Unknown), history.getValue("/one").progress)
                assertTrue(history.getValue("/one").isCompleted)
                assertEquals(date + 1000, history.getValue("/one").lastReadAt.epochMilliseconds)
                assertEquals(ImportedPage(4, PageBase.Unknown), history.getValue("/two").progress)
                assertNull(history.getValue("/two").lastReadAt.epochMilliseconds)
                assertEquals(ImportedPage(1, PageBase.Unknown), history.getValue("/seen").progress)
                assertNull(snapshot.trackers)
                assertNull(snapshot.sources)
            }
            assertTrue(directory.listDirectoryEntries().isEmpty())
        } finally {
            Files.delete(directory)
        }
    }

    private class Desktop(databasePath: String, val capacity: AidokuExportCapacity, now: () -> Long = { 1L }) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(databasePath, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope)
        val staging: Path = Files.createTempDirectory("aidoku-staging")
        val folder: Path = Files.createTempDirectory("aidoku-chosen")
        val other: Path = Files.writeString(folder.resolve("other.aib"), "untouched")
        val memory = ResourceBudget(capacity.heapBytes)
        val export = DesktopAidokuExport(library, staging, memory, capacity, JavaCanonicalText, now)

        /** Nothing of the export's own is left, and what was there before is unchanged. */
        fun assertClean(vararg kept: Path) {
            assertEquals(0L, memory.inUse)
            assertTrue(staging.listDirectoryEntries().isEmpty())
            assertEquals((listOf(other) + kept).toSet(), folder.listDirectoryEntries().toSet())
            assertEquals("untouched", Files.readString(other))
        }

        suspend fun close() {
            library.close()
            scope.cancel()
            staging.toFile().deleteRecursively()
            folder.toFile().deleteRecursively()
        }
    }

    private suspend fun desktop(path: String, capacity: AidokuExportCapacity = this.capacity, now: () -> Long = { date }, block: suspend Desktop.() -> Unit) {
        val desktop = Desktop(path, capacity, now)
        try {
            desktop.block()
        } finally {
            desktop.close()
        }
    }

    @Test
    fun writesAVerifiedBackupOverTheChosenFileAndNothingElse() = libraryTest { path ->
        seed(path) { sample() }
        val before = libraryRows(path)
        desktop(path) {
            val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
            val saved = assertIs<AidokuExportResult.Saved>(export.export(collection, choices, "Renkan", chosen))
            assertEquals(2, saved.titles)
            assertEquals(Files.size(chosen), saved.bytes)
            val decoded = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(chosen) })
            assertEquals(date, decoded.snapshot.createdAt.epochMilliseconds)
            assertEquals(2, decoded.snapshot.manga!!.size)
            assertClean(chosen)
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun refusesWithoutConsentWithoutTheHeapAndBeyondTheLimitsBeforeWriting() = libraryTest { path ->
        seed(path) { sample() }
        desktop(path) {
            val chosen = folder.resolve("Library.aib")
            assertEquals(AidokuExportResult.ConsentNeeded, export.export(collection, ExportChoices(), "Renkan", chosen))
            val held = memory.reserve(1)
            assertEquals(AidokuExportResult.CapacityUnavailable, export.export(collection, choices, "Renkan", chosen))
            held.release()
            assertClean()
        }
        val tooLarge = listOf(
            capacity.copy(read = ExportLimits(exportLimits().read.copy(maxRows = 1), 500_000, 50_000_000)),
            capacity.copy(file = BackupLimits(maxSeries = 1)),
            capacity.copy(file = BackupLimits(maxInflatedBytes = 64)),
        )
        for (limits in tooLarge) desktop(path, limits) {
            val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
            assertEquals(AidokuExportResult.TooLarge, export.export(collection, choices, "Renkan", chosen))
            assertEquals("older", Files.readString(chosen))
            assertClean(chosen)
        }
        desktop(path) {
            assertEquals(AidokuExportResult.NothingToExport, export.export(ExportScope.Library(), choices, "Renkan", folder.resolve("Library.aib")))
            assertClean()
        }
    }

    @Test
    fun aFailedMoveRemovesThePartialCopyAndAStaleStagedCopyIsSwept() = libraryTest { path ->
        seed(path) { sample() }
        desktop(path) {
            Files.writeString(staging.resolve("renkan-123.aib"), "left by an interrupted export")
            val occupied = Files.createDirectory(folder.resolve("Library.aib"))
            val inside = Files.writeString(occupied.resolve("kept.txt"), "kept")
            assertFailsWith<IOException> { export.export(collection, choices, "Renkan", occupied) }
            assertEquals("kept", Files.readString(inside))
            assertClean(occupied)
        }
    }

    @Test
    fun aNameAidokuCannotHoldIsRefusedBeforeAnythingIsReserved() = libraryTest { path ->
        desktop(path) {
            for (name in listOf(" ", "Name \uD800", "a\u0000")) {
                assertFailsWith<IllegalArgumentException> { export.export(collection, choices, name, folder.resolve("Library.aib")) }
                assertEquals(0L, memory.peak)
            }
            assertClean()
        }
    }

    @Test
    fun theDesktopReservationFitsTheSharedBackupBudgetButNotBesideACopy() = libraryTest { path ->
        desktop(path) {
            val restores = DesktopRestores(library, Path.of("$path.backups"), 736L * 1024 * 1024, scope)
            try {
                val shared = restores.memory.capacity
                assertTrue(DESKTOP_AIDOKU_CAPACITY.heapBytes <= shared)
                assertTrue(DESKTOP_AIDOKU_CAPACITY.heapBytes + DESKTOP_COPY_CAPACITY.heapBytes > shared)
            } finally {
                restores.end()
            }
        }
    }

    @Test
    fun cancellationAndAFailedCopyLeaveTheChosenFileAsItWas() = libraryTest { path ->
        seed(path) { sample() }
        lateinit var job: Job
        desktop(path, now = { job.cancel(); date }) {
            val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
            val running = scope.async {
                job = currentCoroutineContext().job
                export.export(collection, choices, "Renkan", chosen)
            }
            assertFailsWith<CancellationException> { running.await() }
            assertEquals("older", Files.readString(chosen))
            assertClean(chosen)
        }
        desktop(path) {
            val missing = folder.resolve("gone").resolve("Library.aib")
            assertFailsWith<IOException> { export.export(collection, choices, "Renkan", missing) }
            assertClean()
        }
    }
}

private fun AidokuExportCapacity.copy(read: ExportLimits = this.read, file: BackupLimits = this.file) = AidokuExportCapacity(read, file, heapBytes)
