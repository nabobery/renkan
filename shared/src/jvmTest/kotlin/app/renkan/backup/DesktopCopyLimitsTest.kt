package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.PageHeavyLibrary
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.uuid.Uuid

/** The desktop's limits admit a copy that reaches them and refuse one just beyond, before anything is written. */
class DesktopCopyLimitsTest {
    private val limits = DESKTOP_COPY_CAPACITY.limits

    @Test
    fun streamingEncryptionHasRoomForEveryChunkAtTheDesktopLimit() {
        assertEquals(256L shl 20, limits.encryptedTotal)
        assertEquals(2 * (limits.totalBytes + 49 + 4096 * 16), DESKTOP_COPY_CAPACITY.writeBytes)
    }

    @Test
    fun legacyCiphertextStillStopsAt64MiBPlusItsTag() = libraryTest { path ->
        RandomAccessFile(path, "rw").use { file ->
            file.writeBytes("RNKENC\r\n")
            file.write(1)
            file.setLength(21L + (64L shl 20) + 16 + 1)
        }
        Files.newInputStream(Path.of(path)).use {
            assertFailsWith<CopyTooLarge> { RenkanFiles(limits).read(it, RecoverySecret.generate()) }
        }
    }

    @Test
    fun aLibraryOneRowBeyondTheLimitIsRefusedBeforeAnythingIsWritten() = libraryTest { path ->
        withLibrary(path) { }
        val rows = limits.snapshot.rows.toLong()
        val shape = generateSequence(PageHeavyLibrary(chapters = (rows / 26).toInt(), pages = 20)) { it.copy(chapters = it.chapters + 1) }
            .takeWhile { it.rows < rows }
            .last()
        shape.fill(path)
        val extra = rows + 1 - shape.rows
        require(extra in 1..10_000) { "The library has ${shape.rows} rows" }
        rawExecute(
            path,
            "INSERT INTO category (id, name) WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < ${extra - 1}) " +
                "SELECT printf('%08x-0000-4000-8000-%012x', 7, i), 'Category ' || i FROM n",
        )
        val root = Path.of(path).parent
        val state = root.resolve("state")
        val folder = Files.createDirectory(root.resolve("copies"))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(DESKTOP_COPY_CAPACITY.heapBytes), DESKTOP_COPY_CAPACITY, { 0L })
        schedule.confirm(DailyOptions(2), 0, acknowledged = true)
        var duringRead = -1L
        val db = LibraryDatabase.open(path, DesktopScheduleTest.Hooked("FROM page r") { duringRead = Files.list(folder).use { it.count() } }, PackageFormat.Apk)
        try {
            assertEquals(CopyResult.TooLarge, schedule.onForeground(db))
            assertEquals(0L, duringRead)
            assertEquals(0L, Files.list(folder).use { it.count() })
            assertEquals(0L, Files.list(state.resolve("staging")).use { it.count() })
            assertFalse(assertNotNull(schedule.status()).unfinished)
            db.write { it.deleteCategory(it.categories().first().id) }
            StagedSnapshot.take(root.resolve("exact"), db, limits, BackupSelection()).use { staged ->
                assertEquals(rows, staged.counts.sumOf { it.toLong() })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun aCopyOneByteBeyondTheLimitIsRefusedAndOneAtItIsNot() {
        fun encode(total: Long) {
            val encoder = RecordEncoder(limits, copyHeaderBytes(scheduled = true)) { }
            var left = total - copyHeaderBytes(scheduled = true) - END_RECORD_BYTES
            val widest = limits.recordBytes - SERIES_PAYLOAD_BYTES
            val title = "t".repeat(widest)
            while (left > 0) {
                val most = left - FRAME_BYTES - SERIES_PAYLOAD_BYTES
                val length = when {
                    most <= widest -> most.toInt()
                    most - widest > FRAME_BYTES + SERIES_PAYLOAD_BYTES -> widest
                    else -> widest - FRAME_BYTES - SERIES_PAYLOAD_BYTES - 1
                }
                encoder.add(BackupRow(BackupTable.Series, listOf(Uuid.random().toString(), title.substring(0, length), null)))
                left -= FRAME_BYTES + SERIES_PAYLOAD_BYTES + length
            }
            check(left == 0L)
            encoder.finish()
        }
        encode(limits.totalBytes)
        assertFailsWith<CopyTooLarge> { encode(limits.totalBytes + 1) }
    }

    private companion object {
        const val FRAME_BYTES = 5
        const val END_RECORD_BYTES = 5 + 29 * 4 + 8 + 32

        /** A series row without its title's text: its ID, the title's length and an absent origin. */
        const val SERIES_PAYLOAD_BYTES = 4 + 36 + 4 + 1
    }
}
