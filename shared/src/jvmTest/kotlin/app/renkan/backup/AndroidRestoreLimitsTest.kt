package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.catalog.proto
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val MIB = 1024L * 1024

/** The budget the phone's restores and merges were measured with: 112/192 of its 256 MiB class. */
private const val PHONE_BUDGET = 256 * MIB * 112 / 192

class AndroidRestoreLimitsTest {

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

    /** [chapters] chapters over titles of at most 500 each, so that no limit of one title is reached first. */
    private fun chaptersOf(chapters: Int): Fields = {
        source(7, "Site")
        for (title in 0 until (chapters + 499) / 500) {
            series(7, "t$title") {
                text(3, "T$title")
                for (at in title * 500 until minOf(chapters, (title + 1) * 500)) chapter("c$at") { float(9, at.toFloat()) }
            }
        }
    }

    private class Phone(path: String, freeSpace: (Path) -> Long, nativeRoom: () -> Long?, budget: Long = PHONE_BUDGET) {
        val driver = RestoreDriver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope, LocalChapterIndexer(), {}, null, open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) })
        val restores = androidRestores(library, Path.of("$path.backups"), budget, scope, freeSpace, nativeRoom)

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

    private fun phone(
        before: Fields? = null,
        freeSpace: (Path) -> Long = { ANDROID_WRITE_SPACE },
        nativeRoom: () -> Long? = { ANDROID_NATIVE_RESERVE },
        budget: Long = PHONE_BUDGET,
        block: suspend Phone.(String) -> Unit,
    ) = libraryTest { path ->
        if (before != null) seed(path, fields = before)
        val phone = Phone(path, freeSpace, nativeRoom, budget)
        withTimeout(60_000) {
            try {
                phone.library.state.first { it.loaded && it.categoriesCurrent }
                phone.restores.openWindow { null }.let { it as RestoreWindow }.status.first { it !is RestoreStatus.Loading }
                phone.block(path)
            } finally {
                phone.end()
            }
        }
    }

    private suspend fun Phone.receipts(): Int = library.openDatabase().read { it.imports.receipts().size }

    /** Chooses [bytes] and names the app when asked, and returns the first frame that shows or refuses it. */
    private suspend fun Phone.chosen(bytes: ByteArray): Pair<RestoreWindow, RestoreFrame> {
        val w = window(bytes)
        w.choose()
        fun settled(frame: RestoreFrame) =
            frame.step == RestoreStep.Refused || frame.merge != null || frame.state is BackupState.Shown || frame.state is BackupState.AppNeeded
        if (w.frame.first(::settled).state is BackupState.AppNeeded) w.readAs(AndroidBackupApp.Komikku)
        return w to w.frame.first { settled(it) && it.state !is BackupState.AppNeeded }
    }

    @Test
    fun aPhoneWithNoHeapLeftForBackupsRefusesAFileWithoutOfferingAMerge() {
        // A heap of 64 MiB leaves less than nothing once an open chapter and the native reserve are set aside.
        for (budget in listOf(0L, -16 * MIB)) phone(before = content, budget = budget) { path ->
            driver.seesMerges = true
            val rows = libraryRows(path)
            val (w, refused) = chosen(proto(later))
            assertEquals(RestoreStep.Refused, refused.step, "budget $budget")
            assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), refused.state, "budget $budget")
            assertNull(refused.merge, "budget $budget")
            w.current().end()
            assertEquals(0, driver.writes, "budget $budget")
            assertEquals(rows, libraryRows(path))
        }
    }

    @Test
    fun theLimitsAreTheOnesThePhoneMeasurementsSupport() {
        assertEquals(20_000, ANDROID_RESTORE_CHAPTER_CAP)
        assertEquals(15_000, ANDROID_MERGE_CHAPTER_CAP)
        assertEquals(72 * MIB, ANDROID_WRITE_SPACE)
        assertEquals(32 * MIB, ANDROID_NATIVE_RESERVE)
    }

    @Test
    fun aBackupAtTheRestoreCapIsRestoredWithExactlyTheRoomItNeeds() = phone {
        val (w, shown) = chosen(proto(chaptersOf(ANDROID_RESTORE_CHAPTER_CAP)))
        assertIs<BackupState.Shown>(shown.state)
        w.actions(w.frame.first { it.canReview }).review()
        val reviewed = w.frame.first { it.step == RestoreStep.Confirm || it.step == RestoreStep.Refused }
        assertEquals(RestoreStep.Confirm, reviewed.step, "${reviewed.state}")
        w.actions(reviewed).confirm()
        assertEquals(false, assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported }).isMerge)
        assertEquals(1, receipts())
    }

    @Test
    fun aBackupPastTheRestoreCapIsRefusedBeforeAnythingIsWritten() {
        for (before in listOf(null, content)) phone(before = before) { path ->
            val rows = libraryRows(path)
            val (w, refused) = chosen(proto(chaptersOf(ANDROID_RESTORE_CHAPTER_CAP + 1)))
            assertEquals(RestoreStep.Refused, refused.step, "with content: ${before != null}")
            assertEquals(BackupState.Idle(PreviewProblem.TooLarge), refused.state)
            w.current().end()
            assertEquals(0, driver.writes)
            assertEquals(rows, libraryRows(path))
        }
    }

    @Test
    fun aRestoreWaitsForFreeSpaceOnTheLibrarysDisk() {
        val full: () -> (Path) -> Long = { { ANDROID_WRITE_SPACE - 1 } }
        val unreadable: () -> (Path) -> Long = { { throw IOException("no file store") } }
        // Enough when it is prepared, and too little when it is written.
        val fillsBeforeWriting: () -> (Path) -> Long = {
            val checked = AtomicBoolean()
            val check: (Path) -> Long = { if (checked.getAndSet(true)) ANDROID_WRITE_SPACE - 1 else ANDROID_WRITE_SPACE }
            check
        }
        for (freeSpace in listOf(full, unreadable, fillsBeforeWriting)) phone(freeSpace = freeSpace()) { path ->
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
    fun aRestoreNeedsTheNativeReserveBesideTheHeap() {
        val short: () -> Pair<(Path) -> Long, () -> Long?> = { { _: Path -> ANDROID_WRITE_SPACE } to { ANDROID_NATIVE_RESERVE - 1 } }
        val unknown: () -> Pair<(Path) -> Long, () -> Long?> = { { _: Path -> ANDROID_WRITE_SPACE } to { null } }
        val unreadable: () -> Pair<(Path) -> Long, () -> Long?> = { { _: Path -> ANDROID_WRITE_SPACE } to { throw IllegalStateException() } }
        // Enough while the file is read and prepared, and too little once the write is about to start.
        val shrinksBeforeWriting: () -> Pair<(Path) -> Long, () -> Long?> = {
            val prepared = AtomicBoolean()
            val disk: (Path) -> Long = { prepared.set(true); ANDROID_WRITE_SPACE }
            disk to { if (prepared.get()) ANDROID_NATIVE_RESERVE - 1 else ANDROID_NATIVE_RESERVE }
        }
        for ((name, room) in listOf("short" to short, "unknown" to unknown, "unreadable" to unreadable)) {
            val (disk, native) = room()
            phone(freeSpace = disk, nativeRoom = native) { path ->
                val rows = libraryRows(path)
                val (w, refused) = chosen(proto(content))
                assertEquals(RestoreStep.Refused, refused.step, name)
                assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), refused.state, name)
                w.current().end()
                assertEquals(0, driver.writes, name)
                assertEquals(rows, libraryRows(path), name)
            }
        }
        val (disk, native) = shrinksBeforeWriting()
        phone(freeSpace = disk, nativeRoom = native) { path ->
            val rows = libraryRows(path)
            val (w, shown) = chosen(proto(content))
            assertIs<BackupState.Shown>(shown.state)
            w.review().confirm()
            assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), w.frame.first { it.step == RestoreStep.Refused }.state)
            w.current().end()
            assertEquals(0, driver.writes)
            assertEquals(rows, libraryRows(path))
        }
    }

    @Test
    fun aMergeWaitsForFreeSpaceAndTheNativeReserve() {
        for (shortOf in listOf("space", "native")) {
            val free = AtomicLong(ANDROID_WRITE_SPACE)
            val native = AtomicLong(ANDROID_NATIVE_RESERVE)
            phone(before = content, freeSpace = { free.get() }, nativeRoom = { native.get() }) { path ->
                val rows = libraryRows(path)
                val (w, _) = chosen(proto(later))
                w.asked()
                w.answerCollection(1)
                w.merge.compare()
                w.compared()
                w.merge.review()
                w.merging { it.step == MergeStep.Confirm }
                if (shortOf == "space") free.set(ANDROID_WRITE_SPACE - 1) else native.set(ANDROID_NATIVE_RESERVE - 1)
                w.merge.confirm()
                if (shortOf == "space") {
                    val refused = w.merging { it.problem == MergeProblem.NotEnoughSpace }
                    assertEquals(MergeStage.Compared, refused.stage)
                    assertTrue(refused.preview != null)
                } else {
                    // The write checks the file's own admission first, and a file that no longer fits is dropped.
                    assertEquals(BackupState.Idle(PreviewProblem.NotEnoughMemory), w.frame.first { it.step == RestoreStep.Refused }.state)
                }
                w.close()
                w.current().end()
                assertEquals(1, receipts(), shortOf)
                assertEquals(rows, libraryRows(path), shortOf)
            }
        }
    }

    @Test
    fun aBackupAtTheMergeCapIsMerged() = phone(before = content) {
        val (w, _) = chosen(proto(chaptersOf(ANDROID_MERGE_CHAPTER_CAP)))
        val prior = w.status.value
        w.asked()
        w.answerCollection(1)
        w.merge.compare()
        w.compared()
        w.merge.review()
        w.merging { it.step == MergeStep.Confirm }
        w.merge.confirm()
        assertTrue(assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported && it !== prior }).isMerge)
        assertEquals(2, receipts())
    }

    @Test
    fun aBackupPastTheMergeCapIsRestoredIntoAnEmptyLibraryButNotMerged() {
        val bytes = proto(chaptersOf(ANDROID_MERGE_CHAPTER_CAP + 1))
        phone {
            val (w, shown) = chosen(bytes)
            assertIs<BackupState.Shown>(shown.state)
            w.review().confirm()
            assertEquals(false, assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported }).isMerge)
        }
        phone(before = content) { path ->
            val rows = libraryRows(path)
            val (w, _) = chosen(bytes)
            w.asked()
            w.answerCollection(1)
            driver.seesMerges = true
            val begun = AtomicInteger()
            driver.beforeBegin = { begun.incrementAndGet() }
            w.merge.compare()
            assertEquals(MergeProblem.TooLarge, w.refused())
            // The size alone refuses it, before the comparison reads the library or a write begins.
            assertEquals(0 to 0, begun.get() to driver.writes, "transactions begun and merges attempted")
            driver.beforeBegin = {}
            w.close()
            w.current().end()
            assertEquals(1, receipts())
            assertEquals(rows, libraryRows(path))
        }
    }

    @Test
    fun aMergeWithRoomIsWritten() = phone(before = content) {
        val (w, _) = chosen(proto(later))
        val prior = w.status.value
        w.asked()
        w.answerCollection(1)
        w.merge.compare()
        w.compared()
        w.merge.review()
        w.merging { it.step == MergeStep.Confirm }
        w.merge.confirm()
        assertTrue(assertIs<RestoreStatus.Imported>(w.status.first { it is RestoreStatus.Imported && it !== prior }).isMerge)
        assertEquals(2, receipts())
    }

    @Test
    fun aMergeAdmitsNothingInAnyPhaseWithoutTheNativeReserve() = runBlocking {
        val limits = MergeLimits(100_000, 1_000_000, 10_000_000, 1L shl 20, 4L shl 20)
        val target = RestoreTarget(Path.of("library.db").toAbsolutePath(), Path.of("staging").toAbsolutePath())
        val disk = DatabaseSpace({ Long.MAX_VALUE }, ANDROID_WRITE_SPACE)
        for (phase in MergePhase.entries) {
            val usage = MergeUsage(phase, RestoreUsage(RestorePhase.Preview, 1), limits)
            assertEquals(null, AndroidMergeCapacity(disk, NativeRoom({ ANDROID_NATIVE_RESERVE - 1 })).admit(target, usage), "$phase")
            assertEquals(usage.leastBytes(), AndroidMergeCapacity(disk, NativeRoom({ ANDROID_NATIVE_RESERVE })).admit(target, usage), "$phase")
        }
    }

    @Test
    fun aMergeAdmitsNothingInAnyPhaseForAFilePastItsCap() = runBlocking {
        val limits = MergeLimits(100_000, 1_000_000, 10_000_000, 1L shl 20, 4L shl 20)
        val target = RestoreTarget(Path.of("library.db").toAbsolutePath(), Path.of("staging").toAbsolutePath())
        val capacity = AndroidMergeCapacity(DatabaseSpace({ Long.MAX_VALUE }, ANDROID_WRITE_SPACE), NativeRoom({ ANDROID_NATIVE_RESERVE }))
        for (phase in MergePhase.entries) {
            val atCap = MergeUsage(phase, RestoreUsage(RestorePhase.Preview, 1, chapters = ANDROID_MERGE_CHAPTER_CAP.toLong()), limits)
            assertEquals(atCap.leastBytes(), capacity.admit(target, atCap), "$phase")
            val past = atCap.copy(file = atCap.file.copy(chapters = ANDROID_MERGE_CHAPTER_CAP + 1L))
            assertFailsWith<MergeSizeRefusal>("$phase") { capacity.admit(target, past) }
        }
    }
}
