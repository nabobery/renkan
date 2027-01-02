package app.renkan.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.PageHeavyLibrary
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ResourceBudget
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class DesktopScheduleTest {
    private val day = 86_400_000L
    private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
    private val capacity = CopyCapacity(limits, heapBytes = 1024, recoveryBytes = 200_000, maxFiles = 10)

    @Test
    fun theWriteAllowanceIncludesBothStagingAndAnEncryptedFinalCopy() {
        val files = RenkanFiles(limits)
        val copy = RenkanCopy(manual, listOf(seriesRow))
        fun bytes(protection: CopyProtection) = ByteArrayOutputStream().apply { files.write(copy, protection, this) }.size()
        val overhead = bytes(RecoverySecret.generate()) - bytes(CopyProtection.Plain)
        assertEquals(49 + 16, overhead)
        assertEquals(2 * (limits.totalBytes + 49 + 2 * 16), capacity.writeBytes)
        assertFailsWith<ArithmeticException> { CopyCapacity(limits.copy(totalBytes = Long.MAX_VALUE), 1, 1, 1) }
    }

    @Test
    fun encryptedCopiesReserveTwoCompleteFilesIncludingEveryTag() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val key = RecoverySecret.generate()
        val memory = ResourceBudget(1024)
        var available = Long.MAX_VALUE
        val large = CopyCapacity(limits.copy(snapshot = SnapshotLimits(500, 100_000)), 1024, 200_000, 10)
        fun open() = DesktopSchedule(state, folder, memory, large, { 0L }, { key }, space = { available })
        val id = open().confirm(DailyOptions(2, encrypted = true), 0, true)
        withLibrary(path) { db ->
            rawExecute(path, "INSERT INTO series (id, title) WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL " +
                "SELECT i + 1 FROM n WHERE i < 10) SELECT 's' || i, hex(zeroblob(4000)) FROM n")
            val records = RenkanFiles(large.limits).encode(RenkanCopy(manual, db.backupSnapshot(large.limits.snapshot)))
            val size = copyBytes(records) + 49 + 2 * 16
            available = 2 * size - 1
            assertEquals(CopyResult.Full, open().onForeground(db))
            assertEquals(0L, Files.list(folder).use { it.count() })
            available++
            assertEquals(CopyResult.Saved, open().onForeground(db))
            assertEquals(size, Files.size(open().discover().scheduled.getValue(id).single().path))
            assertEquals(0L, memory.inUse)
        }
    }

    @Test
    fun setupNeedsConsentAndKeepsEncryptionNotesAndSearchesIndependent() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            rawExecute(
                path,
                "INSERT INTO imported_source (collection_id, source_key, label) VALUES ('library-1','42','Search only label')",
                "INSERT INTO imported_saved_search VALUES ('search','library-1','42',1,'Secret search','Query','Filters')",
            )
            assertEquals("Anyone with an unencrypted copy can read your library, including hidden titles and reading history.", DailyOptions.warning)
            assertEquals(DailyOptions(2, false, BackupSelection(false, false)), DailyOptions(2))
            assertFailsWith<IllegalArgumentException> { DailyOptions(1) }
            val choices = listOf(false, true)
            for (encrypted in choices) for (notes in choices) for (searches in choices) {
                val folder = Files.createDirectory(Path.of("$path-$encrypted-$notes-$searches"))
                val state = Path.of("$folder-state")
                val secret = if (encrypted) RecoverySecret.generate() else null
                val options = DailyOptions(2, encrypted, BackupSelection(notes, searches))
                fun open(key: RecoverySecret?) = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L }, { key })
                assertFailsWith<IllegalArgumentException> { open(secret).confirm(options, 0, acknowledged = false) }
                assertNull(open(secret).status())
                val id = open(secret).confirm(options, 0, acknowledged = true)
                if (secret != null) {
                    assertEquals(CopyResult.KeyUnavailable, open(null).onForeground(db))
                    assertEquals(CopyResult.KeyUnavailable, open(RecoverySecret.generate()).onForeground(db))
                    assertFalse(Files.readString(state.resolve("runs.properties")).contains(secret.export()))
                    assertEquals(0, Files.list(folder).use { it.count() })
                }
                val status = assertNotNull(open(secret).status())
                assertEquals(options.retention, status.retention)
                assertEquals(options.encrypted, status.encrypted)
                assertEquals(options.selection, status.selection)
                assertEquals(CopyResult.Saved, open(secret).onForeground(db))
                val copy = open(secret).discover().scheduled.getValue(id).single()
                val rows = DesktopDestination(folder).readSelected(copy, RenkanFiles(limits), secret).rows
                assertEquals(db.backupSnapshot(limits.snapshot, options.selection), rows)
                assertEquals(notes, "A note" in rows.joinToString())
                assertEquals(searches, "Secret search" in rows.joinToString())
            }
        }
    }

    @Test
    fun aScheduleThatStopsBeingOwnedWhileTheLibraryIsReadWritesNothing() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val checks = AtomicInteger()
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L }, owned = { checks.incrementAndGet() == 1 })
        schedule.confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.NotDue, schedule.onForeground(db))
        }
        assertEquals(2, checks.get())
        assertEquals(0, Files.list(folder).use { it.count() })
    }

    @Test
    fun anEncryptedCopyMadeNowMayFillItsLimitWithoutRoomForTheRunAScheduledCopyHolds() = libraryTest { path ->
        val root = Path.of("$path-limits")
        fun copies(folder: Path) = Files.list(folder).use { it.toList() }
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            val plainFolder = Files.createDirectories(root.resolve("plain"))
            val plain = DesktopSchedule(root.resolve("plain-state"), plainFolder, ResourceBudget(1024), capacity, { 0L })
            plain.confirm(DailyOptions(2), 0, true)
            assertEquals(CopyResult.Saved, plain.backUpNow(db))
            val made = copies(plainFolder).single()
            assertEquals(CopyResult.Saved, plain.onForeground(db))
            val manualBytes = Files.size(made)
            val scheduledBytes = Files.size(copies(plainFolder).single { it != made })
            assertEquals(24, scheduledBytes - manualBytes)
            plain.close()
            val key = RecoverySecret.generate()
            for ((limit, expected) in listOf(manualBytes to CopyResult.Saved, manualBytes - 1 to CopyResult.TooLarge)) {
                for (scheduled in listOf(false, true)) {
                    val bytes = if (scheduled) limit + scheduledBytes - manualBytes else limit
                    val folder = Files.createDirectories(root.resolve("$scheduled-$bytes"))
                    val limited = CopyCapacity(limits.copy(encryptedBytes = bytes), 1024, 200_000, 10)
                    val schedule = DesktopSchedule(root.resolve("$scheduled-$bytes-state"), folder, ResourceBudget(1024), limited, { 0L }, { key })
                    schedule.confirm(DailyOptions(2, encrypted = true), 0, true)
                    assertEquals(expected, if (scheduled) schedule.onForeground(db) else schedule.backUpNow(db), "scheduled=$scheduled limit=$bytes")
                    assertEquals(if (expected == CopyResult.Saved) 1 else 0, copies(folder).size)
                    schedule.close()
                }
            }
        }
    }

    @Test
    fun aCopyThatFailsAfterTheScheduleStopsBeingItsToMakeReportsNothing() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val tooFewRows = CopyCapacity(limits.copy(snapshot = SnapshotLimits(1, 50_000)), 1024, 200_000, 1)
        val checks = AtomicInteger()
        val stillTheSchedules = { checks.incrementAndGet() == 1 }
        DesktopSchedule(state, folder, ResourceBudget(1024), tooFewRows, { 0L }).confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            val reports = mutableListOf<CopyResult>()
            val manual = DesktopSchedule(state, folder, ResourceBudget(1024), tooFewRows, { 0L }, selected = stillTheSchedules)
            assertEquals(CopyResult.NotDue, manual.backUpNow(db) { reports += it })
            assertEquals(2, checks.get())
            checks.set(0)
            val scheduled = DesktopSchedule(state, folder, ResourceBudget(1024), tooFewRows, { 0L }, owned = stillTheSchedules)
            assertEquals(CopyResult.NotDue, scheduled.onForeground(db) { reports += it })
            assertEquals(2, checks.get())
            assertEquals(emptyList(), reports)
            assertEquals(CopyResult.NotDue, assertNotNull(manual.status()).result)
        }
        assertEquals(0, Files.list(folder).use { it.count() })
    }

    @Test
    fun plainScheduleResumesAfterAnInterruptedEncryptedManualCopy() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(state.resolveSibling("copies"))
        val key = RecoverySecret.parse("A".repeat(43))
        fun open(now: Long) = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { now }, { key })
        val id = open(0).confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, open(0).onForeground(db))
            killChildWhenReady(RenkanWriterChild::class.java, "manualEncrypted", state.toString())
            val locked = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { day })
            assertEquals(CopyResult.KeyUnavailable, locked.onForeground(db))
            val pending = assertNotNull(open(day).status())
            assertTrue(pending.unfinished)
            assertEquals(CopyResult.KeyUnavailable, pending.result)
            assertEquals(0L, pending.lastSuccess)
            assertEquals(CopyResult.Interrupted, open(day).onForeground(db))
            val status = assertNotNull(open(day).status())
            assertFalse(status.unfinished)
            assertEquals(day, status.lastSuccess)
            assertEquals(day, status.nextDue)
            assertEquals(CopyResult.Saved, open(day).onForeground(db))
            val scan = DesktopBackups(state, folder, limits).discover()
            assertEquals(listOf(2L, 1L), scan.scheduled.getValue(id).map { it.header.run!!.number })
            assertEquals(CopyProblem.Locked, scan.problems.values.single())
            assertEquals(1, open(day).discover().manual.size)
        }
    }

    @Test
    fun inconsistentEncryptionSettingsCannotDowngradeAProtectedSchedule() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val key = RecoverySecret.generate()
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L }, { key })
        schedule.confirm(DailyOptions(2, encrypted = true), 0, true)
        val journal = state.resolve("runs.properties")
        val settings = java.util.Properties()
        Files.newInputStream(journal).use(settings::load)
        settings.setProperty("encrypted", "false")
        Files.newOutputStream(journal).use { settings.store(it, null) }
        withLibrary(path) { db ->
            assertEquals(CopyResult.KeyUnavailable, schedule.onForeground(db))
            assertEquals(0, Files.list(folder).use { it.count() })
            assertNull(schedule.status()!!.lastSuccess)
        }
    }

    @Test
    fun timerReportsOneCatchUpAndShutdownWakesItsWait() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 10 * day })
        val id = schedule.confirm(DailyOptions(2), 0, true)
        val saved = CompletableDeferred<CopyResult>()
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val timer = launch { schedule.runWhileOpen(db) { saved.complete(it) } }
                assertEquals(CopyResult.Saved, saved.await())
                schedule.close()
                timer.join()
            }
        }
        val reopened = DesktopSchedule(state, folder, ResourceBudget(1024), capacity)
        assertEquals(11 * day, reopened.status()!!.nextDue)
        assertEquals(1, reopened.discover().scheduled.getValue(id).size)
    }

    @Test
    fun twoWindowsCatchUpOnceAndALaterFailureDoesNotReplaceSuccess() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(2048)
        var now = day * 4
        var available: Long? = Long.MAX_VALUE
        fun open() = DesktopSchedule(state, folder, memory, capacity, { now }, space = { available })
        val id = open().confirm(DailyOptions(2), 0, acknowledged = true)
        withLibrary(path) { db ->
            val outcomes = coroutineScope { List(2) { async { open().onForeground(db) } }.map { it.await() } }
            assertEquals(setOf(CopyResult.NotDue, CopyResult.Saved), outcomes.toSet())
            assertEquals(5 * day, open().status()!!.nextDue)
            assertEquals(1, open().discover().scheduled.getValue(id).size)
            now += day
            available = null
            assertEquals(CopyResult.CapacityUnavailable, open().onForeground(db))
            available = 0
            assertEquals(CopyResult.Full, open().onForeground(db))
            val first = open().discover().scheduled.getValue(id).single().path
            available = 2 * encryptedFileBytes(Files.size(first)) - 1
            assertEquals(CopyResult.Full, open().onForeground(db))
            assertEquals(0, Files.list(state.resolve("staging")).use { it.count() })
            val status = open().status()!!
            assertEquals(CopyResult.Full, status.result)
            assertEquals(day * 4, status.lastSuccess)
            assertEquals(0L, memory.inUse)
            assertEquals(1, open().discover().scheduled.getValue(id).size)
        }
    }

    @Test
    fun checksHeapBeforeSnapshotAndDiskAgainBeforeWritingAndRestoring() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(1024)
        var reads = 0
        var now = 0L
        val schedule = DesktopSchedule(state, folder, memory, capacity, { now }, space = {
            assertEquals(1024, memory.inUse)
            if (++reads == 3) 0L else Long.MAX_VALUE
        })
        val id = schedule.confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            val held = checkNotNull(memory.tryReserve(1))
            assertEquals(CopyResult.CapacityUnavailable, schedule.onForeground(db))
            assertEquals(0, reads)
            held.release()
            assertEquals(CopyResult.Full, schedule.onForeground(db))
            assertEquals(0, Files.list(folder).use { it.count() })
            assertEquals(0L, memory.inUse)
            now = FAILED_COPY_RETRY_MILLIS
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
        }
        val file = schedule.discover().scheduled.getValue(id).single()
        val target = "$path-target"
        withLibrary(target) { db ->
            reads = 0
            assertFailsWith<CopyRefused> { schedule.recover(db, Path.of(target), file, "one") }
            assertEquals(0L, Files.list(state.resolve("staging")).use { it.count() })
            assertNull(db.read { it.series().firstOrNull() })
            assertEquals(0, memory.inUse)
            assertEquals(RecoveryResult.Applied, schedule.recover(db, Path.of(target), file, "one"))
        }
    }

    @Test
    fun aFailedCopyWaitsBeforeReadingTheLibraryAgainAndKeepsItsDueTime() = libraryTest { path ->
        val retry = 3_600_000L
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            val rows = db.backupSnapshot(limits.snapshot).size
            for (failure in listOf(CopyResult.Full, CopyResult.CapacityUnavailable, CopyResult.TooLarge)) {
                val folder = Files.createDirectory(Path.of("$path-$failure-folder"))
                var now = day
                var checks = 0
                var free = when (failure) {
                    CopyResult.Full -> 0L
                    CopyResult.CapacityUnavailable -> null
                    else -> Long.MAX_VALUE
                }
                val limited = CopyCapacity(limits.copy(snapshot = SnapshotLimits(rows - 1, 50_000)), 1024, 200_000, 10)
                val schedule = DesktopSchedule(
                    Path.of("$path-$failure-state"), folder, ResourceBudget(1024), if (failure == CopyResult.TooLarge) limited else capacity, { now },
                    space = {
                        checks++
                        free
                    },
                    retryAfter = retry,
                )
                schedule.confirm(DailyOptions(2), day, true)
                assertEquals(failure, schedule.onForeground(db))
                val first = if (failure == CopyResult.TooLarge) 2 else 1
                assertEquals(first, checks)
                for (later in listOf(day + 1, day + 60_000, day + retry - 1)) {
                    now = later
                    assertEquals(CopyResult.NotDue, schedule.onForeground(db), "$failure at $later")
                }
                assertEquals(first, checks, "$failure")
                val status = assertNotNull(schedule.status())
                assertEquals(day, status.nextDue)
                assertEquals(failure, status.result)
                now = day + retry
                free = Long.MAX_VALUE
                val expected = if (failure == CopyResult.TooLarge) CopyResult.TooLarge else CopyResult.Saved
                assertEquals(expected, schedule.onForeground(db), "$failure")
                assertTrue(checks > 1, "$failure")
                assertEquals(if (failure == CopyResult.TooLarge) 0 else 1, Files.list(folder).use { it.count() })
            }
        }
    }

    @Test
    fun aFullDiskUnderTheAppsDataStopsTheCopyBeforeTheSnapshotAndIsReportedFull() = libraryTest { path ->
        val state = Path.of("$path-state")
        val staging = state.resolve("staging")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val checked = mutableListOf<Path>()
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { day }, space = { at ->
            checked.add(at)
            if (at == staging) 0L else Long.MAX_VALUE
        })
        schedule.confirm(DailyOptions(2), day, true)
        var snapshots = 0
        val database = LibraryDatabase.open(path, Hooked("FROM series r") { snapshots++ }, PackageFormat.Apk)
        try {
            assertEquals(CopyResult.Full, schedule.onForeground(database))
            assertEquals(0, snapshots)
            assertEquals(listOf(folder, staging), checked)
            val roomy = DesktopSchedule(Path.of("$path-roomy"), Files.createDirectory(Path.of("$path-roomy-folder")), ResourceBudget(1024), capacity, { day })
            roomy.confirm(DailyOptions(2), day, true)
            assertEquals(CopyResult.Saved, roomy.onForeground(database))
            assertEquals(1, snapshots)
        } finally {
            database.close()
        }
        assertEquals(0L, Files.list(folder).use { it.count() })
        assertEquals(0L, Files.list(staging).use { it.count() })
        val writer = DesktopBackups(state, folder, limits)
        assertEquals(CopyResult.Full, writer.resultOf(java.io.IOException("There is not enough space on the disk")))
        assertEquals(CopyResult.Full, writer.resultOf(java.io.IOException("No space left on device")))
    }

    @Test
    fun staleFilesAreDeletedBeforeTheSpaceChecksOfACopyAndARecovery() = libraryTest { path ->
        val state = Path.of("$path-state")
        val staging = Files.createDirectories(state.resolve("staging"))
        val folder = Files.createDirectory(Path.of("$path-folder"))
        fun leaveStale(kind: String) = Files.write(staging.resolve("$kind${Long.MAX_VALUE}-left.part"), byteArrayOf(1))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { day }, space = { at ->
            if (at == staging && files(staging) > 0) 0L else Long.MAX_VALUE
        })
        val id = schedule.confirm(DailyOptions(2), day, true)
        leaveStale(StagedSnapshot.SNAPSHOT)
        withLibrary(path) { db -> assertEquals(CopyResult.Saved, schedule.onForeground(db)) }
        val copy = schedule.discover().scheduled.getValue(id).single()
        leaveStale(StagedSnapshot.RECOVERY)
        val target = "$path-target"
        withLibrary(target) { db -> assertEquals(RecoveryResult.Applied, schedule.recover(db, Path.of(target), copy, "one")) }
        assertEquals(0L, files(staging))
    }

    @Test
    fun aFullDiskWhileStagingARecoveryIsReportedFullAndOtherWriteFailuresStayAsTheyAre() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { day }, space = { Long.MAX_VALUE })
        val id = schedule.confirm(DailyOptions(2), day, true)
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
        }
        val copy = schedule.discover().scheduled.getValue(id).single()
        for ((message, full) in listOf("There is not enough space on the disk" to true, "The device is not ready" to false)) {
            val destination = object : DesktopDestination(folder) {
                override fun privateOutput(path: Path): OutputStream = object : OutputStream() {
                    override fun write(b: Int) = throw IOException(message)

                    override fun write(b: ByteArray, off: Int, len: Int) = throw IOException(message)
                }
            }
            val writer = DesktopBackups(state, destination, limits)
            withLibrary("$path-target") { db ->
                val failure = assertFails { writer.recover(db, copy, "one", null, Instant.fromEpochMilliseconds(day)) }
                if (full) assertEquals(CopyResult.Full, assertIs<CopyRefused>(failure).reason, message) else assertIs<IOException>(failure, message)
                assertNull(db.read { it.series().firstOrNull() })
            }
            assertEquals(0L, files(state.resolve("staging")))
        }
    }

    @Test
    fun aWriteThatFailsAfterTheSpaceCheckKeepsItsDueTimeUntilACopyIsSaved() = libraryTest { path ->
        val retry = 3_600_000L
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val aside = Path.of("$path-aside")
        var now = day
        var checks = 0
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { now }, space = {
            if (++checks == 3) Files.move(folder, aside)
            Long.MAX_VALUE
        }, retryAfter = retry)
        val id = schedule.confirm(DailyOptions(2), day, true)
        withLibrary(path) { db ->
            val before = assertNotNull(schedule.status())
            assertEquals(CopyResult.LostAccess, schedule.onForeground(db))
            assertEquals(3, checks)
            Files.move(aside, folder)
            assertEquals(before.copy(result = CopyResult.LostAccess), schedule.status())
            now = day + retry - 1
            assertEquals(CopyResult.NotDue, schedule.onForeground(db))
            now = day + retry
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            val saved = assertNotNull(schedule.status())
            assertEquals(2 * day, saved.nextDue)
            assertEquals(day + retry, saved.lastSuccess)
            assertEquals(listOf(2L), schedule.discover().scheduled.getValue(id).map { it.header.run!!.number })
        }
    }

    @Test
    fun anAcknowledgementRetryNeedsNeitherTheFileNorAnotherMemoryReservation() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(1024)
        val schedule = DesktopSchedule(Path.of("$path-state"), folder, memory, capacity, { 0L })
        val id = schedule.confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
        }
        val file = schedule.discover().scheduled.getValue(id).single()
        val target = "$path-target"
        withLibrary(target) { db ->
            assertEquals(RecoveryResult.Applied, schedule.recover(db, Path.of(target), file, "one"))
            Files.delete(file.path)
            val held = assertNotNull(memory.tryReserve(1024))
            try {
                assertEquals(RecoveryResult.Applied, schedule.recover(db, Path.of(target), file, "one"))
                assertEquals(RecoveryResult.Occupied, schedule.recover(db, Path.of(target), file, "other"))
            } finally {
                held.release()
            }
        }
    }

    @Test
    fun snapshotAndFolderLimitsNeverDropRowsOrReturnPartialResults() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(1024)
        val state = Path.of("$path-state")
        fun open(rows: Int) = DesktopSchedule(
            state, folder, memory, CopyCapacity(limits.copy(snapshot = SnapshotLimits(rows, 50_000)), 1024, 200_000, 1), { 0L },
        )
        val id = open(1).confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
            val count = db.backupSnapshot(limits.snapshot).size
            assertEquals(CopyResult.TooLarge, open(count - 1).onForeground(db))
            assertEquals(0, Files.list(folder).use { it.count() })
            assertEquals(CopyResult.Saved, open(count).onForeground(db))
            val first = open(count).discover().scheduled.getValue(id).single()
            val bytes = Files.readAllBytes(first.path)
            Files.writeString(folder.resolve("second.rkn"), "unreadable")
            assertEquals(CopyResult.TooLarge, assertFailsWith<CopyRefused> { open(count).discover() }.reason)
            assertTrue(bytes.contentEquals(Files.readAllBytes(first.path)))
            assertEquals(0L, memory.inUse)
        }
    }

    @Test
    fun theTimerStopsAfterAStatusFailureWithoutLeakingThePath() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L })
        schedule.confirm(DailyOptions(2), 0, true)
        Files.writeString(state.resolve("runs.properties"), "destination=private-folder")
        val results = mutableListOf<CopyResult>()
        withLibrary(path) { db ->
            withTimeout(5_000) { schedule.runWhileOpen(db) { results.add(it) } }
            assertEquals(listOf(CopyResult.Failed), results)
            assertEquals(0, Files.list(folder).use { it.count() })
        }
    }

    @Test
    fun aRefusalInAnotherWindowDoesNotCancelTheRunHoldingTheOnlyLease() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(capacity.heapBytes)
        val key = RecoverySecret.generate()
        val other = DesktopSchedule(state, folder, memory, capacity, { 0L }, { key })
        val id = other.confirm(DailyOptions(2, encrypted = true), 0, true)
        val reserved = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val first = DesktopSchedule(state, folder, memory, capacity, { 0L }, {
            reserved.complete(Unit)
            resume.await()
            key
        })
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val tick = async { first.onForeground(db) }
                reserved.await()
                assertEquals(CopyResult.CapacityUnavailable, other.onForeground(db))
                resume.complete(Unit)
                assertEquals(CopyResult.Saved, tick.await())
            }
        }
        val status = assertNotNull(other.status())
        assertEquals(day, status.nextDue)
        assertEquals(CopyResult.Saved, status.result)
        assertEquals(1, other.discover().scheduled.getValue(id).size)
    }

    @Test
    fun invalidStoredRetentionDisablesOnlyDeletion() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        var now = 0L
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { now })
        val id = schedule.confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            repeat(3) {
                assertEquals(CopyResult.Saved, schedule.onForeground(db))
                now += day
            }
            fun runs(scan: CopyScan) = scan.scheduled.getValue(id).map { it.header.run!!.number }
            assertEquals(listOf(3L, 2L), runs(schedule.discover()))
            val journal = state.resolve("runs.properties")
            for (bad in listOf("1", "broken")) {
                val settings = java.util.Properties()
                Files.newInputStream(journal).use(settings::load)
                settings.setProperty("keep", bad)
                Files.newOutputStream(journal).use { settings.store(it, null) }
                assertEquals(CopyResult.CleanupIncomplete, schedule.onForeground(db))
                assertNull(schedule.status()!!.retention)
                assertEquals(now, schedule.status()!!.lastSuccess)
                now += day
            }
            assertEquals(listOf(5L, 4L, 3L, 2L), runs(schedule.discover()))
        }
    }

    @Test
    fun encryptionAndKeyIdentityMustAgreeBeforeSavingSettings() = libraryTest { path ->
        val writer = DesktopBackups(Path.of("$path-state"), Files.createDirectory(Path.of("$path-folder")), limits)
        assertFailsWith<IllegalArgumentException> { writer.enable(0L, DailyOptions(2, encrypted = true), null) }
        assertFailsWith<IllegalArgumentException> { writer.enable(0L, DailyOptions(2), "unexpected") }
        assertNull(writer.status())
    }

    @Test
    fun aRunWaitingBehindTheTimerIsShownAfterTheTimersResult() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val checks = AtomicInteger()
        val checking = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L }, space = {
            if (checks.getAndIncrement() == 0) {
                checking.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
                0L
            } else Long.MAX_VALUE
        }, retryAfter = 0)
        schedule.confirm(DailyOptions(2), 0, true)
        val shown = mutableListOf<CopyResult>()
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val timer = launch { schedule.runWhileOpen(db) { shown.add(it) } }
                checking.await()
                val focus = launch(start = CoroutineStart.UNDISPATCHED) { schedule.onForeground(db) { shown.add(it) } }
                release.countDown()
                focus.join()
                assertEquals(listOf(CopyResult.Full, CopyResult.Saved), shown)
                assertEquals(schedule.status()!!.result, shown.last())
                schedule.close()
                timer.join()
            }
        }
    }

    @Test
    fun closingFromTheResultStopsTheTimerBeforeAnotherJournalRead() = libraryTest { path ->
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L })
        schedule.confirm(DailyOptions(2), 0, true)
        val results = mutableListOf<CopyResult>()
        withLibrary(path) { db ->
            withTimeout(10_000) {
                schedule.runWhileOpen(db) {
                    results.add(it)
                    launch(start = CoroutineStart.UNDISPATCHED) { schedule.close() }
                    Files.writeString(state.resolve("runs.properties"), "destination=gone")
                }
            }
        }
        assertEquals(listOf(CopyResult.Saved), results)
    }

    @Test
    fun closeWaitsForAnActiveRunAndRefusesLaterTicks() = libraryTest { path ->
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val memory = ResourceBudget(1024)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val key = RecoverySecret.generate()
        val schedule = DesktopSchedule(Path.of("$path-state"), folder, memory, capacity, { 0L }, {
            entered.complete(Unit)
            resume.await()
            key
        })
        withLibrary(path) { db ->
            withTimeout(15_000) {
                val setup = async { schedule.confirm(DailyOptions(2, encrypted = true), 0, true) }
                entered.await()
                resume.complete(Unit)
                setup.await()
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val running = DesktopSchedule(Path.of("$path-state"), folder, memory, capacity, { 0L }, {
                    started.complete(Unit)
                    release.await()
                    key
                })
                val tick = async { running.onForeground(db) }
                started.await()
                val closing = launch(start = CoroutineStart.UNDISPATCHED) { running.close() }
                assertFalse(closing.isCompleted)
                release.complete(Unit)
                assertEquals(CopyResult.Saved, tick.await())
                closing.join()
                assertEquals(0L, memory.inUse)
                assertEquals(CopyResult.NotDue, running.onForeground(db))
            }
        }
    }

    /** A database that runs [onPrepare] on its own thread whenever a statement containing [marker] is prepared. */
    /** Calls [onPrepare] whenever a statement containing [marker] is prepared. */
    internal class Hooked(private val marker: String, private val onPrepare: () -> Unit) : SQLiteDriver {
        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    if (marker in sql) onPrepare()
                    return db.prepare(sql)
                }
            }
        }
    }

    private fun files(directory: Path) = if (Files.exists(directory)) Files.list(directory).use { it.count() } else 0L

    @Test
    fun aSnapshotThatIsRefusedFailsOrIsCancelledLeavesNoPrivateFile() = libraryTest { path ->
        withLibrary(path) { }
        PageHeavyLibrary(chapters = 4, pages = 3, revisions = 2).fill(path)
        val state = Path.of("$path-state")
        val staging = state.resolve("staging")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val small = CopyCapacity(limits.copy(snapshot = SnapshotLimits(10, 50_000)), 1024, 200_000, 10)
        DesktopSchedule(state, folder, ResourceBudget(1024), small, { 0L }).confirm(DailyOptions(2), 0, true)
        withLibrary(path) { db ->
            assertEquals(CopyResult.TooLarge, DesktopSchedule(state, folder, ResourceBudget(1024), small, { 0L }).onForeground(db))
        }
        assertEquals(0L, files(staging))
        assertEquals(0L, files(folder))
        val run = Job()
        val database = LibraryDatabase.open(path, Hooked("FROM manifest_revision r") { run.cancel() }, PackageFormat.Apk)
        try {
            val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L })
            val tick = CoroutineScope(run).async { schedule.onForeground(database) }
            assertFailsWith<CancellationException> { tick.await() }
            assertEquals(0L, files(staging))
            assertEquals(0L, files(folder))
            assertFalse(assertNotNull(schedule.status()).unfinished)
            Files.createDirectories(staging)
            Files.write(staging.resolve("snapshot-left.part"), byteArrayOf(1))
            Files.write(staging.resolve("recovery-${Long.MAX_VALUE}-left.part"), byteArrayOf(1))
            val live = StagedSnapshot.privateFile(staging, StagedSnapshot.RECOVERY)
            assertEquals(CopyResult.Saved, schedule.onForeground(database))
            assertEquals(listOf(live.fileName), Files.list(staging).use { it.map(Path::getFileName).toList() })
            StagedSnapshot.deletePrivate(live)
            assertEquals(0L, files(staging))
        } finally {
            database.close()
        }
    }

    @Test
    fun aRecoveryRemovesItsPrivateCopyAfterSuccessFailureAndCancellation() = libraryTest { path ->
        withLibrary(path) { }
        PageHeavyLibrary(chapters = 4, pages = 3, revisions = 2).fill(path)
        val state = Path.of("$path-state")
        val folder = Files.createDirectory(Path.of("$path-folder"))
        val schedule = DesktopSchedule(state, folder, ResourceBudget(1024), capacity, { 0L })
        val id = schedule.confirm(DailyOptions(2), 0, true)
        val expected = withLibrary(path) { db ->
            assertEquals(CopyResult.Saved, schedule.onForeground(db))
            db.backupSnapshot(limits.snapshot, BackupSelection())
        }
        val copy = schedule.discover().scheduled.getValue(id).single()
        val staging = state.resolve("staging")
        val target = "$path-target"
        withLibrary(target) { }
        rawExecute(target, "CREATE TRIGGER stop BEFORE INSERT ON recovery_receipt BEGIN SELECT RAISE(ABORT, 'stop'); END")
        withLibrary(target) { db ->
            assertFailsWith<SQLiteException> { schedule.recover(db, Path.of(target), copy, "one") }
            assertNull(db.read { it.series().firstOrNull() })
        }
        assertEquals(0L, files(staging))
        rawExecute(target, "DROP TRIGGER stop")
        val run = Job()
        val cancelling = LibraryDatabase.open(target, Hooked("INSERT INTO recovery_receipt") { run.cancel() }, PackageFormat.Apk)
        try {
            val recovery = CoroutineScope(run).async { schedule.recover(cancelling, Path.of(target), copy, "two") }
            assertFailsWith<CancellationException> { recovery.await() }
            assertNull(cancelling.read { it.series().firstOrNull() })
        } finally {
            cancelling.close()
        }
        assertEquals(0L, files(staging))
        withLibrary(target) { db ->
            assertEquals(RecoveryResult.Applied, schedule.recover(db, Path.of(target), copy, "three"))
            assertEquals(expected, db.backupSnapshot(limits.snapshot, BackupSelection()))
        }
        assertEquals(0L, files(staging))
    }
}
