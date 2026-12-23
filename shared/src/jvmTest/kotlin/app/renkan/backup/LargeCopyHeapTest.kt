package app.renkan.backup

import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.PageHeavyLibrary
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.runChild
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.ExperimentalPathApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** A copy's memory doesn't grow with the rows it holds, so a heap far smaller than the rows still copies them. */
class LargeCopyHeapTest {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun aCopyLargerThanTheHeapIsWrittenCheckedAndRecovered() {
        val directory = createTempDirectory("large-copy")
        try {
            val lines = runChild(LargeCopyChild::class.java, directory, listOf(directory.toString()), "-Xmx64m")
            assertEquals("verified=true", lines.last())
        } finally {
            directory.deleteRecursively()
        }
    }
}

/**
 * Copies a library of about 138,000 rows, which would take well over 64 MiB as rows in memory, and recovers it. A
 * larger library takes its chapters and text length as the second and third arguments.
 */
internal object LargeCopyChild {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val root = Path.of(args[0])
        val chapters = args.getOrNull(1)?.toInt() ?: 3_000
        val library = PageHeavyLibrary(chapters = chapters, pages = 20, revisions = 2, textLength = args.getOrNull(2)?.toInt() ?: 100)
        val path = root.resolve("library.db").toString()
        withLibrary(path) { }
        library.fill(path)
        val limits = CopyLimits(1L shl 30, 64 shl 10, SnapshotLimits(rows = 4_000_000, textBytes = 1L shl 30))
        val capacity = CopyCapacity(limits, heapBytes = 1, recoveryBytes = 1, maxFiles = 10)
        val folder = Files.createDirectory(root.resolve("copies"))
        val schedule = DesktopSchedule(root.resolve("state"), folder, ResourceBudget(1), capacity, { 0L })
        val id = schedule.confirm(DailyOptions(2), 0, acknowledged = true)
        withLibrary(path) { schedule.onForeground(it).let { result -> check(result == CopyResult.Saved) { "The copy ended $result" } } }
        val copy = schedule.discover().scheduled.getValue(id).single()
        val target = root.resolve("target.db")
        withLibrary(target.toString()) { db ->
            check(schedule.recover(db, root, copy, "attempt") == RecoveryResult.Applied)
            var rows = 0L
            db.backupSnapshot(limits.snapshot, BackupSelection()) { rows++ }
            check(rows == library.rows) { "Recovered $rows of ${library.rows} rows" }
        }
        schedule.close()
        println("verified=true")
    }
}
