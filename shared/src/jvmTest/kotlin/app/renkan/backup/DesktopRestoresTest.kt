package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.catalog.proto
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.query
import app.renkan.library.storage.seed
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val MIB = 1024L * 1024

/** What the desktop launcher would leave for backups on a 512 MiB heap, half the heap the app runs with. */
private const val SMALL_DESKTOP = 512 * MIB - 288 * MIB

class DesktopRestoresTest {

    private val content: Fields = {
        category("Open", 2)
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(5, 1) } }
        series(7, "K") { text(3, "Kept") }
    }

    private val later: Fields = {
        source(7, "Site")
        source(8, "Second")
        series(7, "S") { text(3, "Renamed"); varint(17, 2); chapter("c") { float(9, 1f); varint(5, 0); varint(4, 1); varint(6, 3) } }
        series(7, "K") { text(3, "Kept") }
        series(8, "N") { text(3, "New") }
    }

    /** [chapters] chapters over titles of at most 1,000 each, so that no limit of one title is reached first. */
    private fun chaptersOf(chapters: Int): Fields = {
        source(7, "Site")
        for (title in 0 until (chapters + 999) / 1_000) {
            series(7, "t$title") {
                text(3, "T$title")
                for (at in title * 1_000 until minOf(chapters, (title + 1) * 1_000)) chapter("c$at") { float(9, at.toFloat()) }
            }
        }
    }

    private class Desktop(path: String, available: Long, freeSpace: ((Path) -> Long)?) {
        val driver = RestoreDriver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope, LocalChapterIndexer(), {}, null, open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) })
        val restores = if (freeSpace == null) DesktopRestores(library, Path.of("$path.backups"), available, scope)
        else DesktopRestores(library, Path.of("$path.backups"), available, scope, freeSpace)

        fun window(bytes: ByteArray) = restores.openWindow { entry ->
            if (!entry.claim()) return@openWindow null
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T) = bytes.inputStream().use { block(it, bytes.size.toLong()) }
            }
        } as RestoreWindow

        suspend fun end() = withContext(NonCancellable) {
            try {
                withTimeout(5_000) { restores.end() }
            } finally {
                try {
                    withTimeout(5_000) { library.close() }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    private fun desktop(
        available: Long = SMALL_DESKTOP,
        before: Fields? = null,
        freeSpace: ((Path) -> Long)? = null,
        block: suspend Desktop.(String) -> Unit,
    ) = libraryTest { path ->
        if (before != null) seed(path, fields = before)
        val desktop = Desktop(path, available, freeSpace)
        withTimeout(60_000) {
            try {
                desktop.library.state.first { it.loaded && it.categoriesCurrent }
                desktop.restores.openWindow { null }.let { it as RestoreWindow }.status.first { it !is RestoreStatus.Loading }
                desktop.block(path)
            } finally {
                desktop.end()
            }
        }
    }

    /** Each imported title with its key, followed by each of its chapters with the bits of its number. */
    private fun imported(path: String): List<String> = query(
        path,
        """
        SELECT s.title, e.series_key, c.chapter_key, c.number_bits FROM imported_edition e
        JOIN edition d ON d.id = e.edition_id JOIN series s ON s.id = d.series_id
        LEFT JOIN imported_chapter c ON c.edition_id = e.edition_id ORDER BY e.series_key, c.chapter_key
        """,
    )

    private suspend fun Desktop.receipts(): Int = library.openDatabase().read { it.imports.receipts().size }

    /** Chooses [bytes] and names the app when asked, and returns the first frame that shows or refuses it. */
    private suspend fun Desktop.chosen(bytes: ByteArray): Pair<RestoreWindow, RestoreFrame> {
        val w = window(bytes)
        w.choose()
        fun settled(frame: RestoreFrame) =
            frame.step == RestoreStep.Refused || frame.merge != null || frame.state is BackupState.Shown || frame.state is BackupState.AppNeeded
        if (w.frame.first(::settled).state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
        return w to w.frame.first { settled(it) && it.state !is BackupState.AppNeeded }
    }

    @Test
    fun aBackupIsRestoredIntoAnEmptyLibrary() = desktop {
        val (w, shown) = chosen(proto(content))
        assertIs<BackupState.Shown>(shown.state)
        w.review().confirm()
        val imported = assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported })
        assertEquals(false, imported.isMerge)
        assertEquals(1, receipts())
        assertEquals(listOf("Kept|K|NULL|NULL", "Shown|S|c|${1f.toRawBits()}"), imported(it))
    }

    @Test
    fun aBackupIsMergedIntoALibraryWithContent() = desktop(before = content) {
        val (w, _) = chosen(proto(later))
        val prior = w.status.value
        w.asked()
        w.answerCollection(1)
        w.merge.compare()
        w.compared()
        w.merge.review()
        w.merging { it.step == MergeStep.Confirm }
        w.merge.confirm()
        val imported = assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported && it !== prior })
        assertTrue(imported.isMerge)
        assertEquals(2, receipts())
        assertEquals(listOf("Kept|K|NULL|NULL", "New|N|NULL|NULL", "Shown|S|c|${1f.toRawBits()}"), imported(it))
    }

    @Test
    fun aBackupAtTheChapterCapIsShown() = desktop {
        val (w, shown) = chosen(proto(chaptersOf(DESKTOP_CHAPTER_CAP)))
        assertIs<BackupState.Shown>(shown.state)
        w.close()
        w.current().end()
    }

    @Test
    fun aBackupPastTheChapterCapIsRefusedBeforeAnythingIsWritten() {
        for (before in listOf(null, content)) desktop(before = before) { path ->
            val rows = libraryRows(path)
            val (w, refused) = chosen(proto(chaptersOf(DESKTOP_CHAPTER_CAP + 1)))
            assertEquals(RestoreStep.Refused, refused.step, "with content: ${before != null}")
            assertEquals(BackupState.Idle(PreviewProblem.TooLarge), refused.state)
            w.current().end()
            assertEquals(0, driver.writes)
            assertEquals(rows, libraryRows(path))
        }
    }

    @Test
    fun aRestoreWaitsForFreeSpaceOnTheLibrarysDisk() {
        val full: () -> (Path) -> Long = { { DESKTOP_WRITE_SPACE - 1 } }
        val unreadable: () -> (Path) -> Long = { { throw IOException("no file store") } }
        // Enough when it is prepared, and too little when it is written.
        val fillsBeforeWriting: () -> (Path) -> Long = {
            val checks = AtomicInteger()
            val check: (Path) -> Long = { if (checks.getAndIncrement() == 0) DESKTOP_WRITE_SPACE else DESKTOP_WRITE_SPACE - 1 }
            check
        }
        for (freeSpace in listOf(full, unreadable, fillsBeforeWriting)) desktop(freeSpace = freeSpace()) { path ->
            val rows = libraryRows(path)
            val (w, shown) = chosen(proto(content))
            assertIs<BackupState.Shown>(shown.state)
            w.review().confirm()
            assertEquals(BackupState.Idle(PreviewProblem.NotEnoughSpace), w.frame.first { it.step == RestoreStep.Refused }.state)
            w.current().end()
            assertEquals(0, driver.writes)
            assertEquals(rows, libraryRows(path))
        }
    }

    @Test
    fun aRestoreTakesExactlyTheFreeSpaceItNeeds() = desktop(freeSpace = { DESKTOP_WRITE_SPACE }) {
        val (w, _) = chosen(proto(content))
        w.review().confirm()
        assertEquals(false, assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported }).isMerge)
        assertEquals(1, receipts())
    }

    @Test
    fun aMergeWaitsForFreeSpaceOnTheLibrarysDisk() {
        for (fillsAfterReview in listOf(false, true)) {
            val free = AtomicLong(if (fillsAfterReview) DESKTOP_WRITE_SPACE else DESKTOP_WRITE_SPACE - 1)
            desktop(before = content, freeSpace = { free.get() }) { path ->
                val rows = libraryRows(path)
                val (w, _) = chosen(proto(later))
                w.asked()
                w.answerCollection(1)
                w.merge.compare()
                w.compared()
                w.merge.review()
                if (fillsAfterReview) {
                    w.merging { it.step == MergeStep.Confirm }
                    free.set(DESKTOP_WRITE_SPACE - 1)
                    w.merge.confirm()
                }
                val refused = w.merging { it.problem == MergeProblem.NotEnoughSpace }
                assertEquals(MergeStage.Compared, refused.stage)
                assertTrue(refused.preview != null)
                w.close()
                w.current().end()
                assertEquals(1, receipts(), "fills after review: $fillsAfterReview")
                assertEquals(rows, libraryRows(path))
            }
        }
    }

    @Test
    fun aSmallDesktopHeapStillLeavesAShareForAMerge() {
        val shares = BackupShares.within(SMALL_DESKTOP, merging = true)
        assertTrue(shares.mergeLimits != null && shares.mergeBytes >= 16 * MIB, "${shares.mergeBytes}")
        assertTrue(shares.preview.backup.maxRecords > 2 * 28_000, "${shares.preview.backup.maxRecords}")
    }
}
