package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.catalog.proto
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestZip
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** A chapter that is read while a backup is merged, with the controllers of the application. */
class MergeReaderTest {
    private val first: Fields = {
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f) } }
    }

    private val later: Fields = {
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(4, 1) } }
        series(7, "N") { text(3, "New"); chapter("n") { float(9, 1f) } }
    }

    private class Reading(path: String, root: Path, multipleReaders: Boolean = false) {
        val driver = RestoreDriver().apply { seesMerges = true }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Runs the library and its reader, apart from [scope], so that a test sees when nothing of them runs. */
        val tasks = CountingDispatcher()
        val libraryScope = CoroutineScope(SupervisorJob() + tasks)
        val file: Path = root.resolve("L.cbz").also { file ->
            Files.write(file, TestZip.archive((1..3).map { TestZip.Entry("$it.png", RealImages.stripedPng(800, 1200, band = 1200, first = it), TestZip.DEFLATED) }))
        }
        private val picker = object : ChapterPicker {
            override suspend fun pickArchive(): LocalDocument = PathDocuments.describe(file)
            override suspend fun pickFolder(): LocalDocument? = null
        }
        @Volatile var beforeReading: () -> suspend () -> Unit = { {} }
        private val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val library = LibraryController(
            path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, libraryScope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()),
            beforeReading = { beforeReading() }, open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) }, multipleReaders = multipleReaders,
        )
        val restore = RestoreController(
            library, root.resolve("backups"), 1L shl 30, scope, RestoreCapacity { _, _ -> RestoreSpace(64L shl 20, 1024) }, merge = MergeProbe().policy,
        )

        fun window(fields: Fields) = restore.openWindow { entry ->
            if (!entry.claim()) return@openWindow null
            val bytes = proto(fields)
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (java.io.InputStream, Long?) -> T) = bytes.inputStream().use { block(it, bytes.size.toLong()) }
            }
        }

        suspend fun open(): ChapterReader {
            val chapter = library.state.first { state -> state.loaded && state.editions.any { it.importedFrom == null } }
                .editions.single { it.importedFrom == null }.chapters.single()
            library.openChapter(chapter.id)
            return assertNotNull(library.reader.value).also { it.setViewport(400, 600) }
        }
    }

    /** Ends the controllers, each within its own limit and however [block] ended, before the files are deleted. */
    private fun reading(multipleReaders: Boolean = false, block: suspend Reading.() -> Unit) = libraryTest { path ->
        seed(path, fields = first)
        val root = Files.createTempDirectory("renkan-merge-reading").toRealPath()
        try {
            val reading = Reading(path, root, multipleReaders)
            endingAfter(
                {
                    withTimeout(60_000) {
                        with(reading) {
                            library.state.first { it.loaded && it.categoriesCurrent }
                            restore.status.first { it is RestoreStatus.Imported }
                            library.addFile()
                            library.state.first { state -> state.activity == null && state.editions.size == 2 }
                            block()
                        }
                    }
                },
                { reading.restore.end() },
                { reading.library.close() },
                { reading.scope.cancel() },
                { reading.libraryScope.cancel() },
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun ChapterReader.shown(): ReaderView.Showing = view.first { it is ReaderView.Showing } as ReaderView.Showing

    @Test
    fun aMergeConfirmedWhileChaptersReadInTheirOwnWindowsSaysToCloseThem() = reading(multipleReaders = true) {
        val chapter = library.state.first { state -> state.loaded && state.editions.any { it.importedFrom == null } }
            .editions.single { it.importedFrom == null }.chapters.single()
        val handle = assertNotNull(library.openReader(chapter.id))
        val w = window(later)
        w.choose()
        w.asked()
        w.comparedWith()
        w.reviewedMerge().confirm()
        assertEquals(MergeProblem.ReadersOpen, w.merging { it.problem != null }.problem)
        assertEquals(0, driver.writes)
        handle.close()
        // Once the reader's close has finished, the library is shown again and the comparison with it.
        w.merging { it.isSettled() && it.step == MergeStep.Choosing && it.problem == null }
        // The listing is shown again before the closing reader leaves the library's closings.
        until { tasks.isIdle }
        w.reviewedMerge().confirm()
        w.status.first { it is RestoreStatus.Imported && it.isMerge }
        assertEquals(1, driver.writes)
    }

    @Test
    fun aMergeNeitherWaitsForTheOpenChapterNorLosesItsPlace() = reading {
        val reader = open()
        reader.shown()
        val w = window(later)
        w.choose()
        w.asked()
        w.comparedWith()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforeCommit = {
            driver.beforeCommit = {}
            entered.complete(Unit)
            check(release.await(20, SECONDS))
        }
        try {
            w.reviewedMerge().confirm()
            entered.await()
            reader.scrollBy(900f)
            reader.settle()
        } finally {
            release.countDown()
        }
        val stored = assertIs<RestoreStatus.Imported>(w.mergeResult())
        assertTrue(stored.isMerge)
        assertEquals(reader, library.reader.value)
        library.closeChapter()
        val again = open()
        assertEquals(2, again.shown().pages.first().number)
        library.closeChapter()
        assertEquals(setOf("Shown", "New", "L"), library.state.first { it.categoriesCurrent && it.editions.size == 3 }.editions.map { it.seriesTitle }.toSet())
    }

    @Test
    fun aChapterOpenedDuringTheWriteLoadsAfterIt() = reading {
        val w = window(later)
        w.choose()
        w.asked()
        w.comparedWith()
        // Once the merge committed, the listing is taken before the import can show it, so the import waits after its
        // write and outside SQLite. Whoever takes the listing lets it go once it is freed, even when it is freed first.
        val listing = library.RestoreListing()
        val held = CompletableDeferred<Unit>()
        val free = CompletableDeferred<Unit>()
        driver.afterCommit = {
            driver.afterCommit = {}
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                listing.invalidate()
                try {
                    held.complete(Unit)
                    free.await()
                } finally {
                    listing.release()
                }
            }
        }
        // The work that opening the chapter ends first, and when its loading reaches it.
        val ended = CompletableDeferred<PreviewWork>()
        val reached = CompletableDeferred<Unit>()
        beforeReading = {
            val work = restore.current()
            ended.complete(work)
            suspend {
                reached.complete(Unit)
                work.end()
            }
        }
        val reader = try {
            w.reviewedMerge().confirm()
            held.await()
            assertEquals(RestoreStatus.Finishing, restore.status.value)
            val writing = restore.current()
            val reader = open()
            assertSame(writing, ended.await())
            // Nothing of the library runs, so the loading waits inside the end of the work.
            until { (reached.isCompleted && tasks.isIdle) || reader.view.value != ReaderView.Opening }
            assertTrue(reached.isCompleted && tasks.isIdle)
            assertEquals(ReaderView.Opening, reader.view.value)
            // SQLite is free, so only the import holds the chapter back.
            library.openDatabase().read { }
            assertNull(withTimeoutOrNull(1_000) { reader.view.first { it != ReaderView.Opening } })
            reader
        } finally {
            free.complete(Unit)
        }
        reader.shown()
        assertIs<RestoreStatus.Imported>(restore.status.value)
        library.closeChapter()
    }

    @Test
    fun aChapterOpenedBeforeTheImportIsPromisedEndsTheReview() = reading {
        beforeReading = { restore.current()::end }
        val w = window(later)
        w.choose()
        w.asked()
        w.comparedWith()
        val confirm = w.reviewedMerge()
        val reader = open()
        reader.shown()
        assertEquals(BackupState.Idle(), w.frame.value.state)
        confirm.confirm()
        assertEquals(0L, restore.reservedBytes)
        assertIs<RestoreStatus.Imported>(restore.status.value)
        assertEquals(0, driver.writes)
        library.closeChapter()
    }
}
