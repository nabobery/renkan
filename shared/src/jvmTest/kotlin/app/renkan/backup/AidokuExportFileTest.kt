package app.renkan.backup

import app.renkan.catalog.PackageFormat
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
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

private const val HEAP = 1024L * 1024

class AidokuExportFileTest {
    private val date = 1_700_000_000_123L
    private val choices = ExportChoices(privatePaths = true)
    private val collection = ExportScope.Collection(someCollection)
    private val capacity = ExportCapacity(chapters = 100, heapBytes = HEAP, read = exportLimits(), file = BackupLimits())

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

    /** The desktop export, saving Aidoku files to [folder], which holds [other] from before. */
    private class Desktop(
        databasePath: String,
        folder: Path,
        capacity: ExportCapacity,
        val memory: ResourceBudget = ResourceBudget(16 * HEAP),
        now: () -> Long,
        beforePublish: suspend (Path) -> Unit = {},
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope)
        val other: Path = Files.writeString(folder.resolve("other.aib"), "untouched")
        @Volatile var picked: Path? = null
        val suggested: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val exports = DesktopBackupExports(
            library, memory, scope, { name -> suggested += name; picked },
            today = { LocalDate.of(2026, 12, 23) }, beforePublish = beforePublish, aidoku = capacity, now = now,
        )

        suspend fun await(condition: (ExportState) -> Boolean): ExportState = withTimeout(20_000) { exports.state.first(condition) }

        suspend fun ready(): ExportSource.Collection {
            library.state.first { it.loaded && it.categoriesCurrent && it.activity == null }
            exports.findSources()
            return await { it.loaded }.sources.filterIsInstance<ExportSource.Collection>().single()
        }

        suspend fun result(request: ExportRequest): ExportStep {
            if (exports.state.value.step != ExportStep.Idle) {
                exports.dismiss()
                await { it.step == ExportStep.Idle }
            }
            exports.review(request)
            return await { it.step is ExportStep.Reviewed || it.step is ExportStep.Refused }.step
        }

        suspend fun saved(to: Path): ExportStep {
            picked = to
            exports.save()
            return await { it.step is ExportStep.Saved || it.step is ExportStep.Refused }.step
        }

        /** Nothing of the export's own is left, and what was there before is unchanged. */
        fun assertClean(folder: Path, vararg kept: Path) {
            assertEquals(0L, memory.inUse)
            assertEquals((listOf(other) + kept).toSet(), folder.listDirectoryEntries().toSet())
            assertEquals("untouched", Files.readString(other))
        }

        suspend fun close() {
            exports.close()
            library.close()
            scope.cancel()
        }
    }

    /** Runs [block] with the library in a data folder of its own and an empty folder beside it for files. */
    private fun desktopTest(
        capacity: ExportCapacity = this.capacity,
        now: () -> Long = { date },
        beforePublish: suspend (Path) -> Unit = {},
        block: suspend Desktop.(path: String, folder: Path, collection: ExportSource.Collection) -> Unit,
    ) = libraryTest { root ->
        val base = Path.of(root).parent
        val path = Files.createDirectories(base.resolve("data")).resolve("library.db").toString()
        val folder = Files.createDirectory(base.resolve("out"))
        seed(path) { sample() }
        val desktop = Desktop(path, folder, capacity, now = now, beforePublish = beforePublish)
        try {
            desktop.block(path, folder, desktop.ready())
        } finally {
            desktop.close()
        }
    }

    private fun aidoku(source: ExportSource) = ExportRequest(source, ExportTarget.Aidoku, paths = true, acknowledged = true)

    @Test
    fun savesTheReviewedFileOverTheChosenFileAndNothingElse() {
        val clock = AtomicLong(date)
        desktopTest(now = { clock.getAndAdd(1_000) }) { path, folder, collection ->
            val before = libraryRows(path)
            val request = aidoku(collection).copy(notes = true, searches = true)
            val review = assertIs<ExportStep.Reviewed>(result(request)).review
            assertEquals(ExportReview(request, titles = 2, chapters = 3, titlesLeftOut = 0, searches = 0, searchesLeftOut = 0, datesAtRisk = 0), review)
            val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
            assertEquals(ExportStep.Saved(review), saved(chosen))
            assertEquals(listOf("renkan-aidoku-2026-12-23.aib"), suggested)
            val decoded = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(chosen) })
            assertEquals("Renkan 2026-12-23", decoded.snapshot.name)
            // The file holds the time of the review, which the save checked it against.
            assertEquals(date, decoded.snapshot.createdAt.epochMilliseconds)
            assertEquals(2, decoded.snapshot.manga!!.size)
            assertClean(folder, chosen)
            assertEquals(before, libraryRows(path))
        }
    }

    @Test
    fun aSaveLeavesAnotherProcesssStagedFileAlone() = desktopTest { path, folder, collection ->
        val review = assertIs<ExportStep.Reviewed>(result(aidoku(collection))).review
        val staging = Files.createDirectories(Path.of(path).parent.resolve("export-staging"))
        val another = Files.writeString(staging.resolve("renkan-1.aib.part"), "saving elsewhere")
        val chosen = folder.resolve("Library.aib")
        assertEquals(ExportStep.Saved(review), saved(chosen))
        assertEquals("saving elsewhere", Files.readString(another))
        assertClean(folder, chosen)
    }

    @Test
    fun refusesWithoutTheAgreementsOrTheHeapAndBeyondTheLimitsBeforeWriting() {
        desktopTest { _, folder, collection ->
            assertEquals(ExportStep.Refused(ExportProblem.NeedsPathAgreement), result(aidoku(collection).copy(paths = false)))
            assertEquals(ExportStep.Refused(ExportProblem.NeedsAcknowledgement), result(aidoku(collection).copy(acknowledged = false)))
            assertEquals(ExportStep.Refused(ExportProblem.NothingToExport), result(aidoku(ExportSource.Library)))
            val held = memory.reserve(memory.capacity)
            assertEquals(ExportStep.Refused(ExportProblem.CapacityUnavailable), result(aidoku(collection)))
            held.release()
            assertClean(folder)
        }
        val tooLarge = listOf(
            capacity.copy(chapters = 2),
            capacity.copy(read = ExportLimits(exportLimits().read.copy(maxRows = 1), 500_000, 50_000_000)),
            capacity.copy(file = BackupLimits(maxSeries = 1)),
            capacity.copy(file = BackupLimits(maxRecords = 4)),
            capacity.copy(file = BackupLimits(maxInflatedBytes = 64)),
        )
        for (limits in tooLarge) desktopTest(limits) { _, folder, collection ->
            assertEquals(ExportStep.Refused(ExportProblem.TooLarge), result(aidoku(collection)))
            assertClean(folder)
        }
    }

    @Test
    fun aChangeAfterTheReviewIsRefusedWithoutWriting() = desktopTest { path, folder, collection ->
        assertIs<ExportStep.Reviewed>(result(aidoku(collection)))
        rawExecute(path, "DELETE FROM edition_category")
        assertEquals(ExportStep.Refused(ExportProblem.Changed), saved(folder.resolve("Library.aib")))
        assertClean(folder)
    }

    @Test
    fun aFailedOrCancelledSaveLeavesTheChosenFileAsItWas() {
        val staged = CompletableDeferred<Path>()
        desktopTest(beforePublish = { file -> staged.complete(file); awaitCancellation() }) { _, folder, collection ->
            val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
            assertIs<ExportStep.Reviewed>(result(aidoku(collection)))
            picked = chosen
            exports.save()
            assertEquals(folder, withTimeout(20_000) { staged.await() }.parent)
            exports.cancel()
            await { it.step == ExportStep.Idle }
            assertEquals("older", Files.readString(chosen))
            assertClean(folder, chosen)
        }
        desktopTest(beforePublish = { throw IOException("The disk is full") }) { _, folder, collection ->
            val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
            assertIs<ExportStep.Reviewed>(result(aidoku(collection)))
            assertEquals(ExportStep.Refused(ExportProblem.Failed), saved(chosen))
            assertEquals("older", Files.readString(chosen))
            assertClean(folder, chosen)
        }
        desktopTest { _, folder, collection ->
            val occupied = Files.createDirectory(folder.resolve("Library.aib"))
            val inside = Files.writeString(occupied.resolve("kept.txt"), "kept")
            assertIs<ExportStep.Reviewed>(result(aidoku(collection)))
            assertEquals(ExportStep.Refused(ExportProblem.NotABackup), saved(occupied))
            assertEquals("kept", Files.readString(inside))
            val android = Files.writeString(folder.resolve("Library.tachibk"), "android")
            assertIs<ExportStep.Reviewed>(result(aidoku(collection)))
            assertEquals(ExportStep.Refused(ExportProblem.NotABackup), saved(android))
            assertEquals("android", Files.readString(android))
            assertClean(folder, occupied, android)
        }
    }

    @Test
    fun aMovedFileIsSavedEvenWhenItsStagedCopyCannotBeDeleted() {
        val blocked = AtomicReference<Path>()
        desktopTest(beforePublish = { temp -> blocked.set(blockStagedDeletion(temp.parent.resolveSibling("data").resolve("export-staging"))) }) { _, folder, collection ->
            try {
                val review = assertIs<ExportStep.Reviewed>(result(aidoku(collection))).review
                val chosen = Files.writeString(folder.resolve("Library.aib"), "older")
                assertEquals(ExportStep.Saved(review), saved(chosen))
                assertNotNull(blocked.get())
                val decoded = assertIs<BackupDecoding.AidokuDecoded>(BackupFile().decode { Files.newInputStream(chosen) })
                assertEquals(2, decoded.snapshot.manga!!.size)
                assertClean(folder, chosen)
            } finally {
                blocked.get()?.let(::unblock)
            }
        }
    }

    @Test
    fun theDesktopReservationFitsTheSharedBackupBudgetButNotBesideACopy() = desktopTest { path, _, _ ->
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

private fun ExportCapacity.copy(chapters: Int = this.chapters, read: ExportLimits = this.read, file: BackupLimits = this.file) =
    ExportCapacity(chapters, heapBytes, read, file)
