package app.renkan.backup

import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryMigrationTest
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingHistoryEntry
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.ReadingProgress
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.query
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class DesktopScheduledRecoveryTest {
    @Test
    fun aScheduledCopyOfAnUpgradedLibraryRestoresReadingFactsWithoutDeviceState() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of(path).resolveSibling("copies"))
        val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
        val capacity = CopyCapacity(limits, heapBytes = 1024, recoveryBytes = 200_000, maxFiles = 10)
        fun schedule(state: String) = DesktopSchedule(
            folder.resolveSibling(state), folder, ResourceBudget(capacity.heapBytes), capacity, now = { 0L },
        )

        val edition = EditionId("e1")
        val layout = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight)
        val chapter = ChapterId("c42a")
        val revision = ManifestRevisionId("r42a")
        val resume = ReadingPosition(PageAnchor(PageId("p42a1"), 0.125), ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        val readAt = 1_700_000_000_000L
        val time = Instant.fromEpochMilliseconds(readAt)
        rawExecute(
            path, *LibraryMigrationTest().version23.toTypedArray(),
            "INSERT INTO reading_history VALUES ('c41', $readAt), ('c42b', $readAt)",
        )
        val writer = schedule("original")
        val id = writer.confirm(DailyOptions(retention = 2), nextDue = 0, acknowledged = true)
        val expected = withLibrary(path) { db ->
            db.write {
                it.saveReadingPosition(ReadingPositionUpdate(chapter, 0, revision, resume, readAt = time))
                it.setReadingLayout(edition, layout)
            }
            assertEquals(layout, db.read { it.readingLayout(edition) })
            assertEquals(listOf("1"), query(path, "SELECT rereading FROM chapter_completion WHERE chapter_id = 'c41' AND generation = 1"))
            val rows = db.backupSnapshot(limits.snapshot)
            assertEquals(CopyResult.Saved, writer.onForeground(db))
            rows
        }
        writer.close()

        val fresh = schedule("fresh")
        val copy = fresh.discover().scheduled.getValue(id).single()
        val contents = Files.readAllBytes(copy.path).decodeToString()
        for (privateValue in listOf("local/Standard", "grant:1", "https://library.example", "last:2")) {
            assertFalse(privateValue in contents, privateValue)
        }
        val target = "$path-recovered"
        withLibrary(target) { db ->
            assertEquals(RecoveryResult.Applied, fresh.recover(db, Path.of(target), copy, "recover"))
        }
        fresh.close()

        withLibrary(target) { db ->
            db.read { reader ->
                assertEquals(
                    ReadingProgress(chapter, 0, revision, resume, PageAnchor(PageId("p42a2"), 0.75), completed = true),
                    reader.readingProgress(chapter),
                )
                assertEquals(
                    ReadingProgress(ChapterId("c41"), 1, null, null, null, completed = true),
                    reader.readingProgress(ChapterId("c41")),
                )
                assertTrue(reader.isBookmarked(ChapterId("c42b")))
                assertEquals(
                    listOf("c42b", "c41", "c42a").map { ReadingHistoryEntry(ChapterId(it), time) },
                    reader.readingHistory(limit = 10),
                )
                assertEquals(ReadingProgress(ChapterId("c-v"), 1, null, null, null), reader.readingProgress(ChapterId("c-v")))
                assertNull(reader.readingLayout(edition))
            }
            assertEquals(expected, db.backupSnapshot(limits.snapshot, BackupSelection(notes = true, searches = true)))
        }
        assertEquals(
            listOf("0|r41|0", "1|r41|0"),
            query(target, "SELECT generation, manifest_revision_id, rereading FROM chapter_completion WHERE chapter_id = 'c41' ORDER BY generation"),
        )
        assertEquals(
            listOf("0|1|3"),
            query(target, "SELECT generation, read, last_page FROM disconnected_imported_chapter WHERE chapter_id = 'c-v'"),
        )
        for (table in listOf("local_file_binding", "source_instance", "offline_copy", "offline_page", "device_setting")) {
            assertEquals(emptyList(), query(target, "SELECT 1 FROM $table"), table)
        }
        assertEquals(emptyList(), integrityProblems(target))
    }
}
