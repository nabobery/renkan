package app.renkan.backup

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
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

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

    private class Reading(path: String, root: Path) {
        val driver = RestoreDriver().apply { seesMerges = true }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            path, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()),
            beforeReading = { beforeReading() }, open = { LibraryDatabase.open(it, driver) },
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

    private fun reading(block: suspend Reading.() -> Unit) = libraryTest { path ->
        seed(path, fields = first)
        val root = Files.createTempDirectory("renkan-merge-reading").toRealPath()
        val reading = Reading(path, root)
        try {
            withTimeout(60_000) {
                with(reading) {
                    library.state.first { it.loaded && it.categoriesCurrent }
                    restore.status.first { it is RestoreStatus.Imported }
                    library.addFile()
                    library.state.first { state -> state.activity == null && state.editions.size == 2 }
                    block()
                    restore.end()
                    library.close()
                }
            }
        } finally {
            reading.scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun ChapterReader.shown(): ReaderView.Showing = view.first { it is ReaderView.Showing } as ReaderView.Showing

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
        w.reviewedMerge().confirm()
        entered.await()
        reader.scrollBy(900f)
        reader.settle()
        release.countDown()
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
        beforeReading = { restore.current()::end }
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
        w.reviewedMerge().confirm()
        entered.await()
        val reader = open()
        delay(200)
        assertEquals(ReaderView.Opening, reader.view.value)
        release.countDown()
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
