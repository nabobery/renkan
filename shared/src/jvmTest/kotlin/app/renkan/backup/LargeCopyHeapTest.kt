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
import java.util.Properties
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

    /**
     * An encrypted copy is held in memory while its tag is checked, so it has a byte limit of its own, a quarter of the
     * heap here as on the desktop. One within it is written, checked and recovered, and a larger one is refused before
     * anything reaches the folder.
     */
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun anEncryptedCopyIsCheckedWithinItsOwnLimitAndALargerOneIsRefused() {
        for ((chapters, expected) in listOf("1500" to "verified=true", "3000" to "refused=TooLarge")) {
            val directory = createTempDirectory("encrypted-copy")
            try {
                val lines = runChild(LargeCopyChild::class.java, directory, listOf(directory.toString(), chapters, "100", "encrypted"), "-Xmx64m")
                assertEquals(expected, lines.last(), "$chapters chapters: $lines")
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}

/**
 * Copies a library of about 138,000 rows, which would take well over 64 MiB as rows in memory, and recovers it. A
 * larger library takes its chapters and text length as the second and third arguments. With `encrypted` as the fourth
 * it encrypts the copy within 16 MiB, and reports a copy refused as too large after checking that nothing was written
 * and the refused run never started.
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
        val encrypted = args.getOrNull(3) == "encrypted"
        val capacity = CopyCapacity(if (encrypted) limits.copy(encryptedBytes = 16L shl 20) else limits, heapBytes = 1, recoveryBytes = 1, maxFiles = 10)
        val folder = Files.createDirectory(root.resolve("copies"))
        val key = RecoverySecret.generate()
        val schedule = DesktopSchedule(root.resolve("state"), folder, ResourceBudget(1), capacity, { 0L }, secret = { key })
        val id = schedule.confirm(DailyOptions(2, encrypted = encrypted), 0, acknowledged = true)
        fun runNumber() = Properties().apply { Files.newInputStream(root.resolve("state/runs.properties")).use(::load) }.getProperty("number")
        val number = runNumber()
        val result = withLibrary(path) { schedule.onForeground(it) }
        if (encrypted && result == CopyResult.TooLarge) {
            check(Files.list(folder).use { it.count() } == 0L) { "A refused copy left files in the folder" }
            schedule.close()
            check(runNumber() == number) { "The refused copy started run ${runNumber()}" }
            println("refused=TooLarge")
            return@runBlocking
        }
        check(result == CopyResult.Saved) { "The copy ended $result" }
        val copy = schedule.discover().scheduled.getValue(id).single()
        println("copyBytes=${Files.size(copy.path)}")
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
