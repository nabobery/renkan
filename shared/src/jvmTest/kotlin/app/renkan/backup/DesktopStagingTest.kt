package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.useThenClose
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val DAY = 86_400_000L

private fun schedule(path: String, now: Long, paused: Boolean = false) = DesktopSchedule(
    Path.of("$path-state"), Path.of("$path-folder"), ResourceBudget(DESKTOP_COPY_CAPACITY.heapBytes),
    DESKTOP_COPY_CAPACITY, { now }, owned = { !paused }, selected = { true },
)

class DesktopStagingTest {
    @Test
    fun aFailedJournalSyncReportsTheFailureWithoutReadingOrLeavingALiveWriter() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val destination = object : DesktopDestination(folder) {
            var fail = false
            override fun syncDirectory(directory: Path) {
                if (fail) {
                    fail = false
                    throw IOException("No space left on device")
                }
                super.syncDirectory(directory)
            }
        }
        val writer = DesktopBackups(state, destination, DESKTOP_COPY_CAPACITY.limits)
        writer.enable(0, 2)
        val before = assertNotNull(writer.status())
        destination.fail = true
        val outcome = writer.stage(before, { true }) { throw AssertionError("Snapshot started without durable intent") }
        assertEquals(CopyResult.Full, outcome)
        assertEquals(before.copy(result = CopyResult.Full), writer.statusForCopy())

        val stale = writer.stage(assertNotNull(writer.status()), { false }) {
            destination.fail = true
            CopyResult.NotDue
        }
        assertEquals(CopyResult.NotDue, stale)
        assertEquals(before.copy(result = CopyResult.Full), writer.status())
    }

    @Test
    fun aTransientFailureBeforeTheIntentIsSavedStillRecordsTheFailure() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val writer = DesktopBackups(state, folder, DESKTOP_COPY_CAPACITY.limits)
        writer.enable(0, 2)
        val before = assertNotNull(writer.status())
        suspend fun failBeforeSave(reconfigure: Boolean): CopyResult {
            val aside = Files.move(state, Path.of("$path-aside"))
            Files.createFile(state)
            return writer.stage(before, {
                Files.delete(state)
                Files.move(aside, state)
                if (reconfigure) writer.retain(3)
                true
            }) { throw AssertionError("Snapshot started without durable intent") }
        }
        assertEquals(CopyResult.NotDue, failBeforeSave(reconfigure = true))
        assertEquals(before.copy(retention = 3), writer.status())
        writer.retain(2)
        assertEquals(CopyResult.Failed, failBeforeSave(reconfigure = false))
        assertEquals(before.copy(result = CopyResult.Failed), writer.status())
    }

    @Test
    fun closingAWindowWhileItWaitsForAnotherCopyDoesNotStartAManualCopy() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(DESKTOP_COPY_CAPACITY.heapBytes)
        val first = DesktopSchedule(state, folder, memory, DESKTOP_COPY_CAPACITY, { 0L })
        first.confirm(DailyOptions(2), 0, true)
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val driver = DesktopScheduleTest.Hooked("FROM manifest_revision r") {
            reading.complete(Unit)
            check(release.await(20, TimeUnit.SECONDS))
        }
        val selected = CompletableDeferred<Unit>()
        val second = DesktopSchedule(state, folder, memory, DESKTOP_COPY_CAPACITY, { DAY }, selected = {
            selected.complete(Unit)
            true
        })
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            withTimeout(20_000) {
                val run = async { first.onForeground(db) }
                val manual = async {
                    reading.await()
                    second.backUpNow(db)
                }
                try {
                    selected.await()
                    launch(start = CoroutineStart.UNDISPATCHED) { second.close() }
                } finally {
                    release.countDown()
                }
                assertEquals(CopyResult.Saved, run.await())
                assertEquals(CopyResult.NotDue, manual.await())
                assertTrue(first.discover().manual.isEmpty())
                assertEquals(0L, memory.inUse)
            }
        }
    }

    @Test
    fun aPausedManualSnapshotIsCheckedWithoutStartingAScheduledRun() = libraryTest { path ->
        Files.createDirectory(Path.of("$path-folder"))
        withLibrary(path) { }
        val first = schedule(path, 0)
        first.confirm(DailyOptions(2), 0, true)
        killChildWhenReady(DesktopSnapshotChild::class.java, "manual", path)
        Files.delete(Files.list(Path.of("$path-state/staging")).use { it.toList().single() })

        val paused = schedule(path, DAY, paused = true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.NotDue, paused.onForeground(db))
            assertEquals(CopyResult.Interrupted, paused.backUpNow(db))
            assertTrue(paused.discover().manual.isEmpty())
            assertEquals(CopyResult.Saved, paused.backUpNow(db))
            assertEquals(1, paused.discover().manual.size)
            assertEquals(0L, paused.status()?.nextDue)
            assertTrue(paused.discover().scheduled.isEmpty())
        }
    }

    @Test
    fun anotherWindowCannotReconcileALiveSnapshotOrPublishItAfterSettingsChange() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(DESKTOP_COPY_CAPACITY.heapBytes)
        val first = DesktopSchedule(Path.of("$path-state"), folder, memory, DESKTOP_COPY_CAPACITY, { 0L })
        first.confirm(DailyOptions(2), 0, true)
        val other = schedule(path, 0)
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val driver = DesktopScheduleTest.Hooked("FROM manifest_revision r") {
            reading.complete(Unit)
            check(release.await(20, TimeUnit.SECONDS))
        }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            withTimeout(20_000) {
                val run = async { first.onForeground(db) }
                reading.await()
                val writer = DesktopBackups(Path.of("$path-state"), folder, DESKTOP_COPY_CAPACITY.limits)
                val waiting = async(Dispatchers.Unconfined) {
                    writer.statusForCopy {
                        assertEquals(0L, memory.inUse, "A waiting window can reserve the same memory when it wakes")
                        true
                    }
                }
                try {
                    assertFalse(waiting.isCompleted)
                    assertTrue(assertNotNull(other.status()).unfinished)
                    assertEquals(CopyResult.NotDue, writer.reconcile())
                    assertEquals(CopyResult.NotDue, other.onForeground(db))
                    assertTrue(assertNotNull(other.status()).unfinished)
                    other.retain(3)
                } finally {
                    release.countDown()
                }
                assertEquals(CopyResult.NotDue, run.await())
                assertEquals(other.status(), waiting.await())
            }
            val status = assertNotNull(other.status())
            assertEquals(3, status.retention)
            assertEquals(CopyResult.NotDue, status.result)
            assertFalse(status.unfinished)
            assertEquals(0L, Files.list(folder).use { it.count() })
            assertEquals(CopyResult.Saved, other.onForeground(db))
        }
    }

    @Test
    fun eitherFullDiskReportsTheSameFailureAndKeepsThePreviousCopy() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val state = Path.of("$path-state")
        val first = schedule(path, 0)
        val id = first.confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, first.onForeground(db))
            val previous = first.discover().scheduled.getValue(id).single()
            val before = assertNotNull(first.status())
            for (full in listOf(state.resolve("staging"), folder)) {
                val copy = DesktopSchedule(
                    state, folder, ResourceBudget(DESKTOP_COPY_CAPACITY.heapBytes), DESKTOP_COPY_CAPACITY,
                    { DAY }, space = { if (it == full) 0L else Long.MAX_VALUE },
                )
                val reports = mutableListOf<CopyOutcome>()
                assertEquals(CopyResult.Full, copy.onForeground(db) { reports += outcomeOf(it) })
                assertEquals(listOf(CopyOutcome.Full), reports)
                assertEquals(before.copy(result = CopyResult.Full), copy.status())
                assertEquals(previous.digest, copy.discover().scheduled.getValue(id).single().digest)
            }
        }
    }

    @Test
    fun killingTheSnapshotReportsInterruptionBeforeTheNextRun() = libraryTest { path ->
        Files.createDirectory(Path.of("$path-folder"))
        val first = schedule(path, 0)
        val id = first.confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            rawExecute(path, "INSERT INTO series (id, title) WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL " +
                "SELECT i + 1 FROM n WHERE i < 10) SELECT 's' || i, hex(zeroblob(4000)) FROM n")
            assertEquals(CopyResult.Saved, first.onForeground(db))
        }
        val before = assertNotNull(first.status())
        val previous = first.discover().scheduled.getValue(id).single()
        val bytes = Files.readAllBytes(previous.path)
        first.close()

        killChildWhenReady(DesktopSnapshotChild::class.java, "scheduled", path)
        val staged = Files.list(Path.of("$path-state/staging")).use { it.toList().single() }
        assertTrue(Files.size(staged) > 0)
        val restart = schedule(path, DAY)
        val reported = mutableListOf<CopyResult>()
        withLibrary(path) { db ->
            assertEquals(CopyResult.Interrupted, restart.onForeground(db) { reported += it })
            assertEquals(listOf(CopyResult.Interrupted), reported)
            assertEquals(before.copy(result = CopyResult.Interrupted), restart.status())
            assertEquals(previous.digest, restart.discover().scheduled.getValue(id).single().digest)
            assertContentEquals(bytes, Files.readAllBytes(previous.path))
            assertEquals(CopyResult.Saved, restart.onForeground(db))
            assertEquals(listOf(2L, 1L), restart.discover().scheduled.getValue(id).map { it.header.run!!.number })
        }
    }
}

object DesktopSnapshotChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val driver = DesktopScheduleTest.Hooked("FROM manifest_revision r") {
            println(READY_TO_BE_KILLED)
            awaitKill()
        }
        val database = LibraryDatabase.open(path, driver, PackageFormat.Apk)
        val schedule = schedule(path, DAY, paused = scenario == "manual")
        if (scenario == "manual") schedule.backUpNow(database) else schedule.onForeground(database)
        error("Snapshot ended before the kill point")
    }
}
