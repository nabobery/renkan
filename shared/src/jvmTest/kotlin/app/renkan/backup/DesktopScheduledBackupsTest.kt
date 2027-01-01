package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.singleChapterEdition
import app.renkan.library.storage.withLibrary
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ResourceBudget
import app.renkan.testing.Gate
import app.renkan.ui.text
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.future.await
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout

private const val DAY = 86_400_000L
private const val MIB = 1024L * 1024
private val testLimits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
private val testCapacity = CopyCapacity(testLimits, heapBytes = 1024, recoveryBytes = 200_000, maxFiles = 10)

private fun CoroutineScope.childScope() = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))

/**
 * Runs [action] and waits until every job it launched in this scope has ended, along with the jobs those launched,
 * whether the call made a copy or refused. Only for calls that start no schedule, whose loop would never end.
 */
private suspend fun CoroutineScope.settle(action: () -> Unit) {
    val job = coroutineContext.job
    val before = job.children.toSet()
    action()
    withTimeout(20_000) {
        while (true) {
            val started = job.children.filterNot { it in before }.toList()
            if (started.isEmpty()) break
            started.joinAll()
        }
    }
}

class DesktopScheduledBackupsTest {
    /** With [withRestores] the library is bound to backup restores and the copies share their budget, as in the launcher. */
    private class Desktop(
        databasePath: String,
        data: Path,
        clock: () -> Long,
        budget: ResourceBudget? = null,
        capacity: CopyCapacity = testCapacity,
        free: (() -> Long?)? = { Long.MAX_VALUE },
        withRestores: Boolean = false,
        retryAfter: Long = FAILED_COPY_RETRY_MILLIS,
        documents: LocalDocuments = PathDocuments(),
        sleep: suspend (Long) -> Unit = { delay(it) },
        val channels: LockChannels = LockChannels(),
        openSettings: (Path) -> java.io.InputStream = { Files.newInputStream(it) },
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Holds only the backups' own work, so that [settle] can wait for what one call started. */
        val backupScope = scope.childScope()
        val library = LibraryController(databasePath, PackageFormat.Apk, documents, object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope)
        val restores = if (withRestores) DesktopRestores(library, Path.of("$databasePath.backups"), 736 * MIB, scope) else null
        val memory = restores?.memory ?: budget ?: ResourceBudget(1024)

        @Volatile var picked: Path? = null
        val backups = if (free == null) {
            DesktopScheduledBackups(
                library, data, memory, backupScope, { picked }, capacity, clock, format = { "at $it" }, retryAfter = retryAfter, sleep = sleep,
                openSettingsLock = channels::open, openSettings = openSettings,
            )
        } else {
            DesktopScheduledBackups(
                library, data, memory, backupScope, { picked }, capacity, clock, { free() }, { "at $it" }, retryAfter, sleep,
                openSettingsLock = channels::open, openSettings = openSettings,
            )
        }

        suspend fun await(condition: (ScheduleState) -> Boolean): ScheduleState = withTimeout(20_000) { backups.state.first(condition) }

        suspend fun settle(action: DesktopScheduledBackups.() -> Unit) = backupScope.settle { backups.action() }

        suspend fun close() {
            backups.close()
            restores?.end()
            library.close()
            scope.cancel()
        }
    }

    /** Holds each wait the schedule asks for until the test lets it end, and says when one was cancelled instead. */
    private class HeldSleeps {
        val asked = Channel<Long>(Channel.UNLIMITED)
        val gate = Channel<Unit>()
        val cancelled = Channel<Unit>(Channel.UNLIMITED)

        suspend fun sleep(millis: Long) {
            asked.send(millis)
            try {
                gate.receive()
            } catch (failure: CancellationException) {
                cancelled.trySend(Unit)
                throw failure
            }
        }

        suspend fun nextWait() = withTimeout(20_000) { asked.receive() }

        suspend fun awaitCancelled() = withTimeout(20_000) { cancelled.receive() }
    }

    private fun copies(folder: Path) = Files.list(folder).use { files -> files.filter { it.fileName.toString().endsWith(".rkn") }.count() }

    private fun copyNames(folder: Path) = Files.list(folder).use { files -> files.map { it.fileName.toString() }.filter { it.endsWith(".rkn") }.toList().toSet() }

    private suspend fun Desktop.scheduleTo(folder: Path, kept: Int = 7) {
        picked = folder
        await { it.loaded }
        backups.chooseFolder()
        await { it.folder == folder.toString() }
        backups.turnOn(kept, notes = false, searches = false, acknowledged = true)
        await { it.schedule?.latest == CopyOutcome.Saved && it.schedule?.lastSuccess != null }
    }

    @Test
    fun theWarningBlocksTheFirstScheduleUntilAcknowledged() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.picked = folder
            desktop.await { it.loaded }
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            desktop.await { it.problem == ScheduleProblem.NoFolder }
            desktop.backups.chooseFolder()
            desktop.await { it.folder == folder.toString() && it.problem == null }
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false)
            val refused = desktop.await { it.problem == ScheduleProblem.NeedsAcknowledgement }
            assertNull(refused.schedule)
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
            assertFalse(Files.exists(root.resolve("data/schedules")))
            assertEquals(0, copies(folder))
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            val saved = desktop.await { it.schedule?.lastSuccess != null }
            assertNull(saved.problem)
            assertEquals(1, copies(folder))
            assertEquals(DailySchedule(7, false, false, Moment(DAY, "at $DAY"), Moment(0, "at 0"), CopyOutcome.Saved, false), saved.schedule)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun keptCountsOutsideTwoToThirtyAreRefusedOnSetupAndChange() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.picked = folder
            desktop.await { it.loaded }
            desktop.backups.chooseFolder()
            desktop.await { it.folder != null }
            desktop.backups.turnOn(1, notes = false, searches = false, acknowledged = true)
            desktop.await { it.problem == ScheduleProblem.KeptOutOfRange }
            desktop.backups.turnOn(2, notes = false, searches = false, acknowledged = false)
            desktop.await { it.problem == ScheduleProblem.NeedsAcknowledgement }
            desktop.backups.turnOn(MOST_KEPT_COPIES + 1, notes = false, searches = false, acknowledged = true)
            val refused = desktop.await { it.problem == ScheduleProblem.KeptOutOfRange }
            assertNull(refused.schedule)
            assertEquals(0, copies(folder))
            desktop.backups.turnOn(FEWEST_KEPT_COPIES, notes = false, searches = false, acknowledged = true)
            desktop.await { it.schedule?.kept == 2 && it.schedule?.latest == CopyOutcome.Saved }
            desktop.backups.keep(1)
            assertEquals(2, desktop.await { it.problem == ScheduleProblem.KeptOutOfRange }.schedule?.kept)
            desktop.backups.keep(3)
            desktop.await { it.schedule?.kept == 3 && it.problem == null }
        } finally {
            desktop.close()
        }
    }

    @Test
    fun copiesAreNeverEncryptedAndNotesAndSearchesStartOff() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.scheduleTo(folder)
            val schedule = assertNotNull(desktop.backups.state.value.schedule)
            assertFalse(schedule.notes)
            assertFalse(schedule.searches)
            val file = Files.list(folder).use { it.toList() }.single()
            assertContentEquals("RENKAN\r\n".encodeToByteArray(), Files.readAllBytes(file).copyOf(8))
            val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
            val records = java.util.Properties().apply { Files.newInputStream(journal).use(::load) }
            assertEquals("false", records.getProperty("encrypted"))
            assertNull(records.getProperty("secretId"))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun severalMissedDaysMakeOneCatchUpCopyHoweverManyTriggers() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val first = Desktop(path, root.resolve("data"), { now })
        try {
            first.scheduleTo(folder)
        } finally {
            first.close()
        }
        now = 10 * DAY + 5
        val reopened = Desktop(path, root.resolve("data"), { now })
        try {
            reopened.backups.foreground()
            reopened.backups.foreground()
            reopened.await { it.schedule?.lastSuccess?.epochMillis == 10 * DAY + 5 }
            reopened.backups.foreground()
        } finally {
            reopened.close()
        }
        assertEquals(2, copies(folder))
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single()
        val status = assertNotNull(DesktopBackups(journal, folder, testLimits).status())
        assertEquals(11 * DAY, status.nextDue)
    }

    @Test
    fun aFailureAfterASuccessKeepsBothAcrossRestart() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        var free: Long? = Long.MAX_VALUE
        val first = Desktop(path, root.resolve("data"), { now }, free = { free })
        try {
            first.scheduleTo(folder)
            now = DAY
            free = 0
            first.backups.foreground()
            val failed = first.await { it.schedule?.latest == CopyOutcome.Full }
            assertEquals(Moment(0, "at 0"), failed.schedule?.lastSuccess)
        } finally {
            first.close()
        }
        val reopened = Desktop(path, root.resolve("data"), { now }, free = { free })
        try {
            val shown = reopened.await { it.loaded && it.schedule != null }
            assertEquals(folder.toString(), shown.folder)
            assertEquals(CopyOutcome.Full, shown.schedule?.latest)
            assertEquals(Moment(0, "at 0"), shown.schedule?.lastSuccess)
            assertEquals(1, copies(folder))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun aFailedCopyIsNotTriedAgainOnEveryFocusUntilTheWaitEnds() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val hour = 3_600_000L
        var now = 0L
        var free: Long? = Long.MAX_VALUE
        val checks = AtomicInteger()
        val desktop = Desktop(path, root.resolve("data"), { now }, free = {
            checks.incrementAndGet()
            free
        }, retryAfter = hour)
        try {
            desktop.scheduleTo(folder)
            now = DAY
            free = 0
            desktop.backups.foreground()
            desktop.await { it.schedule?.latest == CopyOutcome.Full }
            val failed = checks.get()
            now = DAY + hour - 1
            desktop.settle { repeat(3) { foreground() } }
            assertEquals(failed, checks.get())
            assertEquals(DAY, desktop.backups.state.value.schedule?.nextDue?.epochMillis)
            now = DAY + hour
            free = Long.MAX_VALUE
            desktop.backups.foreground()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY + hour }
            assertEquals(2, copies(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aRevokedFolderIsReportedInFixedWordsAndKeepsTheLastCopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("private-folder-name"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now }, free = null)
        try {
            desktop.scheduleTo(folder)
            val kept = Files.list(folder).use { it.toList() }.single()
            val bytes = Files.readAllBytes(kept)
            val moved = Files.move(folder, root.resolve("moved"))
            now = DAY
            desktop.backups.foreground()
            val revoked = desktop.await { it.schedule?.latest == CopyOutcome.LostAccess }
            assertEquals(Moment(0, "at 0"), revoked.schedule?.lastSuccess)
            assertContentEquals(bytes, Files.readAllBytes(moved.resolve(kept.fileName)))
            for (outcome in CopyOutcome.entries) {
                assertFalse("private-folder-name" in outcome.text() || "/" in outcome.text() || "\\" in outcome.text(), outcome.name)
            }
            for (problem in RecoveryProblem.entries) assertFalse("/" in problem.text() || "\\" in problem.text(), problem.name)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun turningOffStopsCopiesAndKeepsThemAndANewFolderStartsANewSchedule() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.scheduleTo(folder)
            desktop.backups.turnOff()
            desktop.await { it.schedule == null && it.folder == null && !it.working }
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
            now = 3 * DAY
            desktop.backups.foreground()
            desktop.scheduleTo(other)
            desktop.backups.foreground()
            assertEquals(1, copies(folder))
            desktop.backups.turnOff()
            desktop.await { !it.scheduled && !it.working }
            now = 4 * DAY
            desktop.scheduleTo(folder)
            desktop.backups.foreground()
            desktop.picked = folder
            desktop.backups.findCopies()
            val found = desktop.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            assertEquals(listOf(4 * DAY to 1L, 0L to 1L), found.schedules.map { it.newest.created.epochMillis to it.newest.run })
            assertEquals(listOf(null, null), found.schedules.map { it.fallback })
        } finally {
            desktop.close()
        }
        assertEquals(2, copies(folder))
        assertEquals(1, copies(other))
        val reopened = Desktop(path, root.resolve("data"), { now })
        try {
            assertEquals(folder.toString(), reopened.await { it.loaded && it.schedule != null }.folder)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun aPausedScheduleMakesNoCopiesAcrossRestartAndResumingKeepsItsRecordsAndPruning() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        var kept = emptySet<String>()
        val first = Desktop(path, root.resolve("data"), { now })
        try {
            first.scheduleTo(folder, kept = 2)
            now = DAY
            first.backups.foreground()
            first.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            first.backups.pause()
            val paused = first.await { it.paused && !it.working }
            assertNull(paused.problem)
            assertEquals(2, paused.schedule?.kept)
            now = 3 * DAY
            kept = copyNames(folder)
            assertEquals(2, kept.size)
            first.settle { foreground() }
            assertEquals(kept, copyNames(folder), "A paused schedule wrote a copy and pruned the oldest.")
        } finally {
            first.close()
        }
        val reopened = Desktop(path, root.resolve("data"), { now })
        try {
            val shown = reopened.await { it.loaded && it.schedule != null }
            assertTrue(shown.paused)
            assertEquals(Moment(DAY, "at $DAY"), shown.schedule?.lastSuccess)
            reopened.settle { foreground() }
            assertEquals(kept, copyNames(folder), "A paused schedule wrote a copy after the restart and pruned the oldest.")
            reopened.backups.resume()
            val resumed = reopened.await { !it.paused && it.schedule?.lastSuccess?.epochMillis == 3 * DAY }
            assertEquals(CopyOutcome.Saved, resumed.schedule?.latest)
            reopened.backups.foreground()
            reopened.backups.foreground()
        } finally {
            reopened.close()
        }
        assertEquals(2, copies(folder), "The resumed schedule still prunes its own oldest copy.")
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single()
        val records = Properties().apply { Files.newInputStream(journal.resolve("runs.properties")).use(::load) }
        assertEquals("3", records.getProperty("number"))
        assertEquals(setOf("owned.2", "owned.3"), records.stringPropertyNames().filter { it.startsWith("owned.") }.toSet())
    }

    @Test
    fun aFolderChangeKeepsTheOldCopiesAndGivesNoDeletionRightsInTheNewFolder() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.scheduleTo(folder, kept = 2)
            now = DAY
            desktop.backups.foreground()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            val older = DesktopDestination(folder).scan(RenkanFiles(testLimits), null).scheduled.values.single().single { it.header.run!!.number == 1L }.path
            val planted = Files.copy(older, other.resolve(older.fileName))
            desktop.picked = other
            desktop.backups.changeFolder()
            val changed = desktop.await { it.folder == other.toString() && !it.working }
            assertNull(changed.problem)
            val moved = Files.list(root.resolve("data/schedules")).use { it.toList() }.map { it.resolve("runs.properties") }
                .map { journal -> Properties().apply { Files.newInputStream(journal).use(::load) } }
                .single { it.getProperty("destination") == other.toString() }
            val inherited = moved.stringPropertyNames().filter { key -> listOf("owned.", "digest.", "key.", "protected.").any(key::startsWith) }
            assertEquals(emptyList(), inherited)
            assertEquals("2", moved.getProperty("number"))
            assertEquals(Moment(DAY, "at $DAY"), changed.schedule?.lastSuccess)
            assertEquals(2, changed.schedule?.kept)
            for (day in 2..5) {
                now = day * DAY
                desktop.backups.foreground()
                desktop.await { it.schedule?.lastSuccess?.epochMillis == day * DAY }
            }
            assertTrue(Files.exists(planted))
        } finally {
            desktop.close()
        }
        assertEquals(2, copies(folder))
        assertEquals(3, copies(other), "Two copies of its own and the file that was already there.")
        val runs = DesktopDestination(other).scan(RenkanFiles(testLimits), null).scheduled.values.single()
        assertEquals(listOf(6L, 5L, 1L), runs.map { it.header.run!!.number })
        val reopened = Desktop(path, root.resolve("data"), { now })
        try {
            assertEquals(other.toString(), reopened.await { it.loaded && it.schedule != null }.folder)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun aFolderChangeThatFailsLeavesThePreviousScheduleWorking() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val inside = Files.createDirectories(root.resolve("data/inside"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.scheduleTo(folder)
            desktop.picked = inside
            desktop.backups.changeFolder()
            val refused = desktop.await { it.problem == ScheduleProblem.FolderUnusable }
            assertEquals(folder.toString(), refused.folder)
            assertFalse(refused.working)
            desktop.picked = folder
            desktop.backups.changeFolder()
            desktop.await { it.problem == ScheduleProblem.SameFolder }
            desktop.picked = null
            desktop.backups.changeFolder()
            now = DAY
            desktop.backups.foreground()
            val saved = desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            assertEquals(folder.toString(), saved.folder)
            assertEquals(2, copies(folder))
            assertEquals(0, copies(inside))
            assertEquals(1, Files.list(root.resolve("data/schedules")).use { it.count() })
        } finally {
            desktop.close()
        }
    }

    /** Free space that blocks the next check once [arm] is called, until [release], and then reports [then]. */
    private class BlockingSpace {
        private val gate = CountDownLatch(1)
        private val started = CountDownLatch(1)
        private val armed = AtomicBoolean()
        @Volatile var then: Long? = Long.MAX_VALUE

        fun arm() = armed.set(true)
        fun release() = gate.countDown()
        fun awaitEntered() = check(started.await(20, TimeUnit.SECONDS)) { "No copy checked the free space" }

        fun free(): Long? {
            if (armed.compareAndSet(true, false)) {
                started.countDown()
                check(gate.await(20, TimeUnit.SECONDS))
            }
            return then
        }
    }

    @Test
    fun aCopyThatFailsWhilePausingIsShownAsTheLatestResult() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val space = BlockingSpace()
        val desktop = Desktop(path, root.resolve("data"), { now }, free = space::free)
        try {
            desktop.scheduleTo(folder)
            space.arm()
            now = DAY
            desktop.backups.foreground()
            space.awaitEntered()
            desktop.backups.pause()
            // Windows can't replace a file another handle has open, so the settings are read under the lock they are saved under.
            val lock = ScheduleLock(root.resolve("data/scheduled-backups.lock"))
            withTimeout(20_000) {
                while (lock.holding { savedSettings(root).getProperty("paused") } != "true") {
                    assertNotEquals(ScheduleProblem.SettingsFailed, desktop.backups.state.value.problem, "The pause could not save the settings")
                    delay(10)
                }
            }
            space.then = 0
            space.release()
            val paused = desktop.await { it.paused && !it.working }
            assertEquals(CopyOutcome.Full, paused.schedule?.latest)
        } finally {
            space.release()
            desktop.close()
        }
    }

    @Test
    fun aFolderThatStopsBeingUsableWhileACopyFinishesIsRefused() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val space = BlockingSpace()
        val desktop = Desktop(path, root.resolve("data"), { now }, free = space::free)
        try {
            desktop.scheduleTo(folder)
            space.arm()
            now = DAY
            desktop.backups.foreground()
            space.awaitEntered()
            desktop.picked = other
            desktop.backups.changeFolder()
            desktop.await { it.working }
            Files.delete(other)
            space.release()
            val refused = desktop.await { it.problem != null && !it.working }
            assertEquals(ScheduleProblem.FolderUnusable, refused.problem)
            assertEquals(folder.toString(), refused.folder)
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            assertEquals(1, Files.list(root.resolve("data/schedules")).use { it.count() })
        } finally {
            space.release()
            desktop.close()
        }
        val reopened = Desktop(path, root.resolve("data"), { now })
        try {
            assertEquals(folder.toString(), reopened.await { it.loaded && it.schedule != null }.folder)
        } finally {
            reopened.close()
        }
    }

    private fun savedSettings(root: Path) = Properties().apply { Files.newInputStream(root.resolve("data/scheduled-backups.properties")).use(::load) }

    @Test
    fun aWindowThatMissedAMoveShowsTheScheduleAsItIsInsteadOfUndoingTheMove() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        val third = Files.createDirectory(root.resolve("third"))
        val fourth = Files.createDirectory(root.resolve("fourth"))
        var now = 0L
        val first = Desktop(path, root.resolve("data"), { now })
        try {
            first.scheduleTo(folder)
            var secondPick: Path? = null
            val second = DesktopScheduledBackups(
                first.library, root.resolve("data"), first.memory, first.scope, { secondPick }, testCapacity, { now }, { Long.MAX_VALUE }, { "at $it" },
            )
            suspend fun awaitSecond(condition: (ScheduleState) -> Boolean) = withTimeout(20_000) { second.state.first(condition) }
            try {
                awaitSecond { it.loaded && it.schedule != null }
                first.picked = other
                first.backups.changeFolder()
                first.await { it.folder == other.toString() && !it.working }
                val moved = savedSettings(root)
                second.pause()
                val reloaded = awaitSecond { it.problem == ScheduleProblem.ChangedElsewhere && !it.working }
                assertEquals(other.toString(), reloaded.folder)
                assertFalse(reloaded.paused)
                assertEquals(moved, savedSettings(root), "The stale window leaves the move saved.")
                first.picked = third
                first.backups.changeFolder()
                first.await { it.folder == third.toString() && !it.working }
                val movedAgain = savedSettings(root)
                secondPick = fourth
                second.changeFolder()
                val shown = awaitSecond { it.problem == ScheduleProblem.ChangedElsewhere && !it.working && it.folder == third.toString() }
                assertEquals(movedAgain, savedSettings(root))
                assertEquals(0, copies(fourth))
                assertEquals(third.toString(), shown.folder)
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun aWindowThatMissedAPauseMovesNothingAndShowsTheSchedulePaused() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val first = Desktop(path, root.resolve("data"), { now })
        try {
            first.scheduleTo(folder)
            val second = DesktopScheduledBackups(
                first.library, root.resolve("data"), first.memory, first.scope, { other }, testCapacity, { now }, { Long.MAX_VALUE }, { "at $it" },
            )
            try {
                withTimeout(20_000) { second.state.first { it.loaded && it.schedule != null && !it.paused } }
                first.backups.pause()
                first.await { it.paused && !it.working }
                val paused = savedSettings(root)
                now = DAY
                second.changeFolder()
                val shown = withTimeout(20_000) { second.state.first { it.problem == ScheduleProblem.ChangedElsewhere && !it.working } }
                assertTrue(shown.paused)
                assertEquals(folder.toString(), shown.folder)
                assertEquals(paused, savedSettings(root), "The schedule stays paused in its folder.")
                // Closing joins everything the window started, so no copy it began can land after the counts.
                second.close()
                assertEquals(0, copies(other))
                assertEquals(1, copies(folder))
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun closingWhileAFolderChangeWaitsForACopyLeavesTheFolderAsItWas() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val space = BlockingSpace()
        val desktop = Desktop(path, root.resolve("data"), { now }, free = space::free)
        try {
            desktop.scheduleTo(folder)
            space.arm()
            now = DAY
            desktop.backups.foreground()
            space.awaitEntered()
            desktop.picked = other
            desktop.backups.changeFolder()
            desktop.await { it.working }
            val closing = desktop.scope.async(start = CoroutineStart.UNDISPATCHED) { desktop.backups.close() }
            space.release()
            withTimeout(20_000) { closing.await() }
            assertEquals(folder.toString(), savedSettings(root).getProperty("folder"))
            assertEquals(0, copies(other))
        } finally {
            space.release()
            desktop.close()
        }
    }

    @Test
    fun anotherWindowOnTheSameDataStopsCopyingOnceTheScheduleIsPausedOrMoved() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val first = Desktop(path, root.resolve("data"), { now })
        try {
            first.scheduleTo(folder)
            val secondScope = first.scope.childScope()
            val second = DesktopScheduledBackups(
                first.library, root.resolve("data"), first.memory, secondScope, { null }, testCapacity, { now }, { Long.MAX_VALUE }, { "at $it" },
            )
            try {
                withTimeout(20_000) { second.state.first { it.loaded && it.schedule != null } }
                first.backups.pause()
                first.await { it.paused && !it.working }
                now = DAY
                secondScope.settle { second.foreground() }
                assertEquals(1, copies(folder))
                first.backups.resume()
                first.await { it.schedule?.lastSuccess?.epochMillis == DAY }
                first.picked = other
                first.backups.changeFolder()
                first.await { it.folder == other.toString() && !it.working }
                now = 2 * DAY
                secondScope.settle { second.foreground() }
                assertEquals(2, copies(folder))
                // The moved schedule is due as well, and its own loop may make that copy at any moment, so it is made first.
                first.backups.foreground()
                first.await { it.schedule?.lastSuccess?.epochMillis == 2 * DAY }
                val moved = copies(other)
                secondScope.settle { second.backUpNow() }
                assertEquals(2, copies(folder), "A copy made now goes nowhere once another window moved the schedule.")
                assertNull(second.state.value.problem, "A change another window made is no failure.")
                first.backups.turnOff()
                first.await { !it.scheduled && !it.working }
                secondScope.settle { second.backUpNow() }
                assertEquals(2, copies(folder), "Or once another window turned it off.")
                assertNull(second.state.value.problem, "Turning it off elsewhere is no failure either.")
                assertEquals(moved, copies(other))
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    /**
     * Saves the settings with [paused] by replacing the file, as another process does while it holds the lock. Windows
     * can't replace a file another handle has open, so every read of the settings must wait until this has ended.
     */
    private fun saveSettingsElsewhere(root: Path, paused: Boolean) {
        val data = root.resolve("data")
        val stored = savedSettings(root).apply { setProperty("paused", paused.toString()) }
        val pending = Files.createTempFile(data, "elsewhere-", ".tmp")
        Files.newOutputStream(pending).use { stored.store(it, null) }
        Files.move(pending, data.resolve("scheduled-backups.properties"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** Another process in the middle of a change, holding the schedule's lock and then the settings' lock, as a change takes them. */
    private fun changingElsewhere(root: Path) = holdLocks(root.resolve("data/scheduled-backups.lock"), root.resolve("data/scheduled-backups-settings.lock"))

    /** Completes once a settings lock [channels] opened is about to wait for its lock. */
    private fun waitingOnTheSettings(channels: LockChannels) = CompletableDeferred<Unit>().also { waiting -> channels.beforeLock = { waiting.complete(Unit) } }

    @Test
    fun aWindowStartingWhileAnotherProcessChangesTheSettingsReadsThemOnceSaved() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val first = Desktop(path, root.resolve("data"), { 0L })
        try {
            first.scheduleTo(folder)
        } finally {
            first.close()
        }
        val channels = LockChannels()
        val waiting = waitingOnTheSettings(channels)
        val holder = changingElsewhere(root)
        var starting: Desktop? = null
        endingAfter(
            {
                holder.awaitLocked()
                val window = Desktop(path, root.resolve("data"), { 0L }, channels = channels).also { starting = it }
                val loadedFirst = withTimeout(20_000) {
                    val loaded = async { window.backups.state.first { it.loaded } }
                    select { waiting.onAwait { false }; loaded.onAwait { true } }.also { loaded.cancel() }
                }
                assertFalse(loadedFirst, "The settings were read while another process held the lock")
                saveSettingsElsewhere(root, paused = true)
                holder.outputStream.close()
                withTimeout(20_000) { holder.onExit().await() }
                assertTrue(window.await { it.loaded }.paused, "The window shows the settings saved while it waited")
            },
            { holder.reaped() },
            { starting?.close() },
        )
    }

    @Test
    fun aCopyChecksTheSettingsOnceAnotherProcessHasSavedThem() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { now }, channels = channels)
        var holder: Process? = null
        endingAfter(
            {
                desktop.scheduleTo(folder)
                val waiting = waitingOnTheSettings(channels)
                val changing = changingElsewhere(root).also { holder = it }
                changing.awaitLocked()
                now = DAY
                val checking = desktop.scope.async { desktop.settle { foreground() } }
                val checkedFirst = withTimeout(20_000) { select { waiting.onAwait { false }; checking.onJoin { true } } }
                assertFalse(checkedFirst, "The copy checked the settings while another process held the lock")
                saveSettingsElsewhere(root, paused = true)
                changing.outputStream.close()
                withTimeout(20_000) { changing.onExit().await() }
                withTimeout(20_000) { checking.await() }
                assertEquals(1, copies(folder), "No copy is made once another process paused the schedule")
            },
            { holder?.reaped() },
            { desktop.close() },
        )
    }

    @Test
    fun aMoveWaitingToSaveTheSettingsLeavesTheWindowTakingWork() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, channels = channels)
        val held = Gate("the move's save of the settings")
        val saving = CompletableDeferred<Unit>()
        try {
            desktop.scheduleTo(first)
            // Only a save has its new settings written beside them while it waits for the lock.
            fun saveWaiting() = Files.list(root.resolve("data")).use { files ->
                files.anyMatch { it.fileName.toString().let { name -> name.startsWith("scheduled-backups-") && name.endsWith(".tmp") } }
            }
            channels.beforeLock = {
                if (saveWaiting()) {
                    saving.complete(Unit)
                    held.pass(30.seconds)
                }
            }
            desktop.picked = second
            desktop.backups.changeFolder()
            withTimeout(20_000) { saving.await() }
            // A window's focus handler asks from the UI thread, which must not wait for another process's lock.
            val asked = CompletableFuture.runAsync { desktop.backups.foreground() }
            withTimeout(20_000) { asked.await() }
            held.open()
            desktop.await { it.folder == second.toString() && !it.working }
        } finally {
            held.release()
            desktop.close()
        }
        held.open()
    }

    @Test
    fun aSettingsLockThatCannotBeTakenFailsInsteadOfReadingTheSettingsUnlocked() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { now }, channels = channels)
        try {
            desktop.scheduleTo(folder)
            channels.refusal = denied
            now = DAY
            desktop.settle { foreground() }
            assertEquals(1, copies(folder), "No copy is made while the settings can't be read under their lock")
        } finally {
            desktop.close()
        }
        val settings = savedSettings(root)
        val restarted = Desktop(path, root.resolve("data"), { now }, channels = LockChannels(refusal = denied))
        try {
            val shown = restarted.await { it.loaded }
            assertEquals(ScheduleProblem.SettingsFailed, shown.problem, "Starting says the settings can't be read")
            assertFalse(shown.scheduled)
            assertEquals(settings, savedSettings(root))
        } finally {
            restarted.close()
        }
    }

    @Test
    fun backUpNowWritesACheckedCopyThatPruningNeverDeletes() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.scheduleTo(folder, kept = 2)
            now = DAY / 2
            desktop.backups.backUpNow()
            val saved = desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY / 2 && !it.backingUp }
            assertEquals(CopyOutcome.Saved, saved.schedule?.latest)
            assertEquals(DAY, saved.schedule?.nextDue?.epochMillis, "A copy made now doesn't move the next scheduled one.")
            val manual = DesktopDestination(folder).scan(RenkanFiles(testLimits), null).manual.single()
            for (day in 1..3) {
                now = day * DAY
                desktop.backups.foreground()
                desktop.await { it.schedule?.lastSuccess?.epochMillis == day * DAY }
            }
            assertTrue(Files.exists(manual.path))
            assertEquals(3, copies(folder), "Two scheduled copies kept and the copy made now.")
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aScheduledRunWaitsForBackUpNowAndTwoPressesMakeOneCopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val space = BlockingSpace()
        val desktop = Desktop(path, root.resolve("data"), { now }, free = space::free)
        try {
            desktop.scheduleTo(folder)
            space.arm()
            desktop.backups.backUpNow()
            space.awaitEntered()
            desktop.await { it.backingUp }
            desktop.settle { backUpNow() }
            now = DAY
            // The scheduled run waits for the copy being made, so it can't end before that copy is let go.
            desktop.backups.foreground()
            delay(500)
            assertEquals(1, copies(folder))
            space.release()
            desktop.await { it.schedule?.nextDue?.epochMillis == 2 * DAY && !it.backingUp }
            assertEquals(3, copies(folder), "The first copy, the copy made now and the scheduled one.")
            assertEquals(1, DesktopDestination(folder).scan(RenkanFiles(testLimits), null).manual.size)
        } finally {
            space.release()
            desktop.close()
        }
    }

    @Test
    fun aPressAsSoonAsBackingUpEndsMakesAnotherCopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        val accepted = CompletableDeferred<Boolean>()
        // Unconfined, so the second press runs on the thread that ends the first copy, the moment that copy is shown as
        // ended. Holding that thread until the press is taken up keeps the first copy from finishing anything after that.
        val pressAgain = CoroutineScope(Dispatchers.Unconfined).launch {
            desktop.backups.state.first { it.backingUp }
            desktop.backups.state.first { !it.backingUp }
            now = DAY / 2 + 1
            desktop.backups.backUpNow()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!desktop.backups.state.value.backingUp && System.nanoTime() < deadline) Thread.onSpinWait()
            accepted.complete(desktop.backups.state.value.backingUp)
        }
        try {
            desktop.scheduleTo(folder)
            now = DAY / 2
            desktop.backups.backUpNow()
            assertTrue(withTimeout(20_000) { accepted.await() }, "A press once backing up is shown as ended starts a copy.")
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY / 2 + 1 && !it.backingUp }
            assertEquals(3, copies(folder), "The scheduled copy and both copies made now.")
        } finally {
            pressAgain.cancel()
            desktop.close()
        }
    }

    @Test
    fun backUpNowTriesAgainAfterAFailureThatMakesTheScheduleWait() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        var free: Long? = Long.MAX_VALUE
        val desktop = Desktop(path, root.resolve("data"), { now }, free = { free })
        try {
            desktop.scheduleTo(folder)
            now = DAY
            free = 0
            desktop.backups.foreground()
            desktop.await { it.schedule?.latest == CopyOutcome.Full }
            free = Long.MAX_VALUE
            desktop.backups.backUpNow()
            val saved = desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY && !it.backingUp }
            assertEquals(CopyOutcome.Saved, saved.schedule?.latest)
            assertEquals(DAY, saved.schedule?.nextDue?.epochMillis, "The scheduled copy is still due once its wait ends.")
            now = DAY + FAILED_COPY_RETRY_MILLIS - 1
            desktop.settle { foreground() }
            assertEquals(2, copies(folder), "The schedule still waits after its failed copy.")
            now = DAY + FAILED_COPY_RETRY_MILLIS
            desktop.backups.foreground()
            desktop.await { it.schedule?.nextDue?.epochMillis == 2 * DAY }
            assertEquals(3, copies(folder))
        } finally {
            desktop.close()
        }
    }

    /** The schedule's records of its runs, as saved. */
    private fun runRecords(root: Path): Properties {
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
        return Properties().apply { Files.newInputStream(journal).use(::load) }
    }

    /**
     * Presses Back up now, holding its first read of the settings until the window has shown that it is backing up,
     * and returns the first state shown once it is done, which must show [problem].
     */
    private suspend fun Desktop.backUpNowShowing(problem: ScheduleProblem?): ScheduleState {
        val reading = CompletableDeferred<Unit>()
        val held = Gate("Back up now's first read of the settings")
        val sawBackingUp = CompletableDeferred<Unit>()
        val sawDone = CompletableDeferred<ScheduleState>()
        val opening = channels.beforeOpen
        channels.beforeOpen = {
            if (reading.complete(Unit)) held.pass(30.seconds)
            opening()
        }
        val recording = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            backups.state.collect { shown ->
                if (shown.backingUp) sawBackingUp.complete(Unit) else if (sawBackingUp.isCompleted) sawDone.complete(shown)
            }
        }
        val pressing = scope.async { this@backUpNowShowing.settle { backUpNow() } }
        try {
            withTimeout(20_000) { reading.await() }
            // The press can't end while its read is held, so the window is still backing up and the recorder sees it.
            withTimeout(20_000) { sawBackingUp.await() }
            held.open()
            val done = withTimeout(20_000) { sawDone.await() }
            assertEquals(problem, done.problem, "The first state shown once backing up ended")
            pressing.await()
            return done
        } finally {
            held.release()
            channels.beforeOpen = opening
            recording.cancel()
        }
    }

    /** Whether a copy is staged in the schedules' private folder. */
    private fun staged(root: Path): Boolean {
        val staging = root.resolve("data/staging")
        return Files.exists(staging) && Files.list(staging).use { files -> files.anyMatch { it.fileName.toString().startsWith(StagedSnapshot.SNAPSHOT) } }
    }

    @Test
    fun backUpNowThatCannotTakeTheSettingsLockMakesNothingAndSaysTheSettingsFailed() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, channels = channels)
        try {
            desktop.scheduleTo(folder)
            val before = desktop.backups.state.value
            val records = runRecords(root)
            channels.refusal = denied
            val done = desktop.backUpNowShowing(ScheduleProblem.SettingsFailed)
            assertEquals(1, copies(folder))
            assertEquals(records, runRecords(root), "The schedule's records don't change")
            assertEquals(before.schedule, done.schedule)
            assertNull(done.notice)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun backUpNowThatCannotCheckTheSettingsOnceTheCopyIsStagedDiscardsIt() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, channels = channels)
        try {
            desktop.scheduleTo(folder)
            val before = desktop.backups.state.value
            val records = runRecords(root)
            val refused = AtomicInteger()
            channels.refusal = { file -> if (staged(root)) denied(file).also { refused.incrementAndGet() } else null }
            val done = desktop.backUpNowShowing(ScheduleProblem.SettingsFailed)
            assertTrue(refused.get() > 0, "The check after staging was refused")
            assertFalse(staged(root), "The staged copy is discarded")
            assertEquals(1, copies(folder))
            assertEquals(records, runRecords(root), "The schedule's records keep no attempt")
            assertEquals(before.schedule, done.schedule)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun backUpNowThatCannotReadTheSettingsMakesNothingAndSaysTheSettingsFailed() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val unreadable = AtomicBoolean(false)
        val desktop = Desktop(path, root.resolve("data"), { 0L }, openSettings = { file ->
            if (unreadable.get()) throw java.nio.file.AccessDeniedException(file.toString())
            Files.newInputStream(file)
        })
        try {
            desktop.scheduleTo(folder)
            val records = runRecords(root)
            unreadable.set(true)
            desktop.backUpNowShowing(ScheduleProblem.SettingsFailed)
            assertEquals(1, copies(folder))
            assertEquals(records, runRecords(root))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun backUpNowThatCannotReadTheSettingsOrTheRecordsLeavesTheShownScheduleAlone() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val unreadable = AtomicBoolean(false)
        val desktop = Desktop(path, root.resolve("data"), { 0L }, openSettings = { file ->
            if (unreadable.get()) throw java.nio.file.AccessDeniedException(file.toString())
            Files.newInputStream(file)
        })
        try {
            desktop.scheduleTo(folder)
            desktop.backups.pause()
            desktop.await { it.paused && !it.working }
            val before = desktop.backups.state.value
            val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
            val aside = journal.resolveSibling("runs.aside")
            // The records can't be read either, as while the data folder is out of reach.
            Files.move(journal, aside)
            Files.createDirectory(journal)
            unreadable.set(true)
            try {
                val done = desktop.backUpNowShowing(ScheduleProblem.SettingsFailed)
                assertEquals(before.schedule, done.schedule, "The last copy shown stays as it was")
                assertNull(done.notice)
            } finally {
                Files.delete(journal)
                Files.move(aside, journal)
            }
            assertEquals(1, copies(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun backUpNowThatCouldNotCheckTheSettingsReportsNothingWhenItsAttemptCannotBeCleared() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val armed = AtomicBoolean(false)
        val refused = AtomicBoolean(false)
        lateinit var writerLock: Path
        val desktop = Desktop(path, root.resolve("data"), { 0L }, openSettings = { file ->
            // Once the copy is staged, its check can't read the settings and then the records can't be taken, just once.
            if (armed.get() && staged(root) && refused.compareAndSet(false, true)) {
                Files.delete(writerLock)
                Files.createDirectory(writerLock)
                throw java.nio.file.AccessDeniedException(file.toString())
            }
            Files.newInputStream(file)
        })
        try {
            desktop.scheduleTo(folder)
            writerLock = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("writer.lock")
            val before = desktop.backups.state.value
            armed.set(true)
            val done = desktop.backUpNowShowing(ScheduleProblem.SettingsFailed)
            assertTrue(refused.get(), "The check after staging was refused")
            assertEquals(before.schedule, done.schedule, "Clearing the attempt failed without reporting a copy")
            assertNull(done.notice)
            assertEquals(1, copies(folder))
            Files.delete(writerLock)
            desktop.backUpNowShowing(null)
            assertFalse(runRecords(root).containsKey("attempt"), "The next press checks the attempt left behind")
        } finally {
            desktop.close()
        }
    }

    @Test
    fun backUpNowOnceTheSettingsCanBeReadAgainMakesTheCopyAndClearsTheFailure() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, channels = channels)
        try {
            desktop.scheduleTo(folder)
            channels.refusal = denied
            desktop.backUpNowShowing(ScheduleProblem.SettingsFailed)
            channels.refusal = { null }
            desktop.backUpNowShowing(null)
            assertEquals(2, copies(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun scheduledCopiesThatCannotReadTheSettingsStayQuiet() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val full = AtomicBoolean(false)
        val checkedSpace = AtomicBoolean(false)
        val channels = LockChannels()
        val desktop = Desktop(path, root.resolve("data"), { now }, channels = channels, free = {
            if (full.get()) 0L.also { checkedSpace.set(true) } else Long.MAX_VALUE
        })
        try {
            desktop.scheduleTo(folder)
            val before = desktop.backups.state.value
            val records = runRecords(root)
            now = DAY
            channels.refusal = denied
            desktop.settle { foreground() }
            assertNull(desktop.backups.state.value.problem, "A scheduled copy says nothing")
            assertEquals(1, copies(folder))
            // The copy starts, fails for want of space, and then can't read whether the settings still name it.
            full.set(true)
            channels.refusal = { file -> if (checkedSpace.get()) denied(file) else null }
            desktop.settle { foreground() }
            assertTrue(checkedSpace.get(), "The copy started")
            val shown = desktop.backups.state.value
            assertNull(shown.problem, "A scheduled copy that failed says nothing either")
            assertEquals(before.schedule?.latest, shown.schedule?.latest, "The failure isn't reported")
            assertEquals(records, runRecords(root))
            assertEquals(1, copies(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun backUpNowCopiesWhilePausedAndShowsTheNewCopyBeforeItSaysItIsDone() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val old = BACKUP_GETS_OLD_AFTER_DAYS * DAY
        var now = 0L
        val space = BlockingSpace()
        val desktop = Desktop(path, root.resolve("data"), { now }, free = space::free)
        try {
            desktop.scheduleTo(folder)
            desktop.backups.pause()
            desktop.await { it.paused && !it.working }
            now = old
            desktop.backups.foreground()
            desktop.await { it.notice == BackupNotice.Old }
            space.arm()
            desktop.backups.backUpNow()
            space.awaitEntered()
            desktop.await { it.backingUp }
            space.release()
            val done = desktop.await { !it.backingUp }
            assertEquals(old, done.schedule?.lastSuccess?.epochMillis)
            assertNull(done.notice)
            assertTrue(done.paused)
            assertEquals(2, copies(folder))
            assertEquals(1, DesktopDestination(folder).scan(RenkanFiles(testLimits), null).manual.size)
        } finally {
            space.release()
            desktop.close()
        }
    }

    @Test
    fun aPausedWindowDropsItsNoticeOnceAnotherWindowSavedACopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val old = BACKUP_GETS_OLD_AFTER_DAYS * DAY
        var now = 0L
        val first = Desktop(path, root.resolve("data"), { now })
        try {
            first.scheduleTo(folder)
            first.backups.pause()
            first.await { it.paused && !it.working }
            val second = DesktopScheduledBackups(
                first.library, root.resolve("data"), first.memory, first.scope, { null }, testCapacity, { now }, { Long.MAX_VALUE }, { "at $it" },
            )
            try {
                suspend fun awaitSecond(condition: (ScheduleState) -> Boolean) = withTimeout(20_000) { second.state.first(condition) }
                awaitSecond { it.loaded && it.paused && it.schedule != null }
                now = old
                first.backups.foreground()
                first.await { it.notice == BackupNotice.Old }
                second.foreground()
                awaitSecond { it.notice == BackupNotice.Old }
                first.backups.backUpNow()
                first.await { it.schedule?.lastSuccess?.epochMillis == old && it.notice == null && !it.backingUp }
                second.foreground()
                val shown = awaitSecond { it.notice == null }
                assertEquals(old, shown.schedule?.lastSuccess?.epochMillis)
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun aCopySavedInAnotherWindowEndsThisWindowsFailure() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        var free: Long? = Long.MAX_VALUE
        val first = Desktop(path, root.resolve("data"), { now }, free = { free })
        try {
            first.scheduleTo(folder)
            first.backups.pause()
            first.await { it.paused && !it.working }
            val second = DesktopScheduledBackups(
                first.library, root.resolve("data"), first.memory, first.scope, { null }, testCapacity, { now }, { Long.MAX_VALUE }, { "at $it" },
            )
            try {
                suspend fun awaitSecond(condition: (ScheduleState) -> Boolean) = withTimeout(20_000) { second.state.first(condition) }
                awaitSecond { it.loaded && it.paused && it.schedule != null }
                suspend fun failThenSaveElsewhere(at: Long) {
                    now = at
                    free = 0
                    first.backups.backUpNow()
                    first.await { it.schedule?.latest == CopyOutcome.Full && it.notice == BackupNotice.Failed && !it.backingUp }
                    second.backUpNow()
                    awaitSecond { it.schedule?.lastSuccess?.epochMillis == at && !it.backingUp }
                }

                failThenSaveElsewhere(DAY)
                first.backups.foreground()
                val focused = first.await { it.schedule?.lastSuccess?.epochMillis == DAY }
                assertEquals(CopyOutcome.Saved, focused.schedule?.latest, "The other window's copy is newer than this window's failure.")
                assertNull(focused.notice)

                failThenSaveElsewhere(2 * DAY)
                free = null
                first.backups.backUpNow()
                val waited = first.await {
                    it.schedule?.latest == CopyOutcome.CapacityUnavailable && it.schedule?.lastSuccess?.epochMillis == 2 * DAY && !it.backingUp
                }
                assertNull(waited.notice, "Waiting for other work keeps no failure that a newer copy ended.")
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun theNoticeAppearsOnceTheLastCopyIsOldOrFailedAndGoesAfterACopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val old = BACKUP_GETS_OLD_AFTER_DAYS * DAY
        var now = 0L
        var free: Long? = Long.MAX_VALUE
        val desktop = Desktop(path, root.resolve("data"), { now }, free = { free })
        try {
            assertNull(desktop.await { it.loaded }.notice, "No schedule, no notice.")
            desktop.scheduleTo(folder)
            assertNull(desktop.backups.state.value.notice)
            desktop.backups.pause()
            desktop.await { it.paused && !it.working }
            now = old - 1
            desktop.settle { foreground() }
            assertNull(desktop.backups.state.value.notice)
            now = old
            desktop.backups.foreground()
            desktop.await { it.notice == BackupNotice.Old }
            desktop.backups.resume()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == old && it.notice == null }
            now = old + DAY
            free = 0
            desktop.backups.foreground()
            desktop.await { it.notice == BackupNotice.Failed }
            free = null
            desktop.backups.backUpNow()
            val busy = desktop.await { it.schedule?.latest == CopyOutcome.CapacityUnavailable && !it.backingUp }
            assertEquals(BackupNotice.Failed, busy.notice, "Waiting for other work doesn't end a failure.")
            free = Long.MAX_VALUE
            desktop.backups.backUpNow()
            desktop.await { it.schedule?.latest == CopyOutcome.Saved && it.notice == null && !it.backingUp }
            desktop.backups.turnOff()
            assertNull(desktop.await { !it.scheduled && !it.working }.notice)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aPausedScheduleShowsTheNoticeWhenItsLastCopyGetsOldWithoutMakingACopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val old = BACKUP_GETS_OLD_AFTER_DAYS * DAY
        var now = 0L
        val sleeps = HeldSleeps()
        val desktop = Desktop(path, root.resolve("data"), { now }, sleep = sleeps::sleep)
        try {
            desktop.scheduleTo(folder)
            now = old - 1
            desktop.backups.pause()
            assertNull(desktop.await { it.paused && !it.working }.notice)
            assertEquals(1L, sleeps.nextWait(), "It waits until the last copy gets old.")
            now = old
            sleeps.gate.send(Unit)
            val aged = desktop.await { it.notice == BackupNotice.Old }
            assertTrue(aged.paused)
            assertEquals(1, copies(folder), "Getting old makes no copy while paused.")
            desktop.backups.backUpNow()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == old && it.notice == null && !it.backingUp }
            assertEquals(old, sleeps.nextWait(), "A newer copy moves the wait.")
            desktop.backups.turnOff()
            desktop.await { !it.scheduled && !it.working }
            sleeps.awaitCancelled()
            assertFalse(sleeps.gate.trySend(Unit).isSuccess, "Nothing waits once the schedule is off.")
            assertEquals(2, copies(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun closingStopsWaitingForAPausedCopyToGetOld() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val sleeps = HeldSleeps()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, sleep = sleeps::sleep)
        try {
            desktop.scheduleTo(folder)
            desktop.backups.pause()
            desktop.await { it.paused && !it.working }
            assertEquals(BACKUP_GETS_OLD_AFTER_DAYS * DAY, sleeps.nextWait())
            desktop.backups.close()
            sleeps.awaitCancelled()
            assertFalse(sleeps.gate.trySend(Unit).isSuccess)
            assertNull(desktop.backups.state.value.notice)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aPausedScheduleStaysPausedInItsNewFolder() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.scheduleTo(folder)
            desktop.backups.pause()
            desktop.await { it.paused && !it.working }
            now = DAY
            desktop.picked = other
            desktop.backups.changeFolder()
            val changed = desktop.await { it.folder == other.toString() && !it.working }
            assertTrue(changed.paused)
            desktop.settle { foreground() }
            assertEquals(0, copies(other))
            desktop.backups.resume()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            assertEquals(1, copies(other))
            assertEquals(1, copies(folder))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun turningOffKeepsTheScheduleWhileAnUnfinishedCopyCannotBeChecked() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val settings = root.resolve("data/scheduled-backups.properties")
        val memory = ResourceBudget(testCapacity.heapBytes)
        val first = Desktop(path, root.resolve("data"), { 0L }, memory)
        try {
            first.scheduleTo(folder)
        } finally {
            first.close()
        }
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
        val records = Properties().apply { Files.newInputStream(journal).use(::load) }
        records.setProperty("pruning", "true")
        Files.newOutputStream(journal).use { records.store(it, null) }
        val held = checkNotNull(memory.tryReserve(1))
        val reopened = Desktop(path, root.resolve("data"), { 0L }, memory)
        try {
            reopened.await { it.loaded && it.schedule?.unfinished == true }
            reopened.backups.turnOff()
            val refused = reopened.await { (it.problem != null || !it.scheduled) && !it.working }
            assertEquals(ScheduleProblem.CopyUnfinished, refused.problem)
            assertTrue(refused.scheduled)
            assertEquals(folder.toString(), refused.folder)
            assertNotNull(refused.schedule)
            assertTrue(Files.exists(settings))
            held.release()
            reopened.backups.turnOff()
            val off = reopened.await { !it.scheduled && !it.working }
            assertNull(off.problem)
            assertFalse(Files.exists(settings))
            assertEquals(1, copies(folder))
        } finally {
            held.release()
            reopened.close()
        }
    }

    @Test
    fun aRunJournalThatCannotBeReadKeepsTheScheduleWhenTurningOff() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val settings = root.resolve("data/scheduled-backups.properties")
        val first = Desktop(path, root.resolve("data"), { 0L })
        try {
            first.scheduleTo(folder)
        } finally {
            first.close()
        }
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
        val records = Files.readAllBytes(journal)
        val clockReads = AtomicInteger()
        val timerWaiting = CompletableDeferred<Unit>()
        // The timer reads the clock once before its run and once after reading the journal to plan its wait.
        val reopened = Desktop(path, root.resolve("data"), {
            if (clockReads.incrementAndGet() == 2) timerWaiting.complete(Unit)
            0L
        })
        try {
            reopened.await { it.loaded && it.schedule != null }
            withTimeout(20_000) { timerWaiting.await() }
            Files.delete(journal)
            Files.createDirectory(journal)
            reopened.backups.turnOff()
            val refused = reopened.await { (it.problem != null || !it.scheduled) && !it.working }
            assertEquals(ScheduleProblem.SettingsFailed, refused.problem)
            assertTrue(refused.scheduled)
            assertEquals(folder.toString(), refused.folder)
            assertTrue(Files.exists(settings))
            Files.delete(journal)
            Files.write(journal, records)
            reopened.backups.turnOff()
            val off = reopened.await { !it.scheduled && !it.working }
            assertNull(off.problem)
            assertFalse(Files.exists(settings))
            assertEquals(1, copies(folder))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun aScheduleWhoseFolderCanNoLongerBeUsedTurnsOffWithAnUnfinishedCopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val view = Files.getFileAttributeView(folder, PosixFileAttributeView::class.java) ?: return@libraryTest
        val permissions = view.readAttributes().permissions()
        val settings = root.resolve("data/scheduled-backups.properties")
        val memory = ResourceBudget(testCapacity.heapBytes)
        val first = Desktop(path, root.resolve("data"), { 0L }, memory)
        try {
            first.scheduleTo(folder)
        } finally {
            first.close()
        }
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
        val records = Properties().apply { Files.newInputStream(journal).use(::load) }
        records.setProperty("pruning", "true")
        Files.newOutputStream(journal).use { records.store(it, null) }
        // Holding the heap a copy needs keeps the open schedule from checking the unfinished copy, so only turning off checks it.
        val held = checkNotNull(memory.tryReserve(1))
        val reopened = Desktop(path, root.resolve("data"), { 0L }, memory)
        try {
            reopened.await { it.loaded && it.schedule?.unfinished == true && it.schedule?.latest == CopyOutcome.CapacityUnavailable }
            held.release()
            view.setPermissions(emptySet())
            reopened.backups.turnOff()
            val off = reopened.await { (it.problem != null || !it.scheduled) && !it.working }
            assertNull(off.problem)
            assertFalse(off.scheduled)
            assertFalse(Files.exists(settings))
            val checked = Properties().apply { Files.newInputStream(journal).use(::load) }
            assertNull(checked.getProperty("pruning"))
            assertEquals(CopyResult.CleanupIncomplete.name, checked.getProperty("result"))
        } finally {
            held.release()
            try {
                view.setPermissions(permissions)
            } finally {
                reopened.close()
            }
        }
    }

    @Test
    fun settingsWithoutAFolderOrScheduleAreReportedRatherThanShownAsOff() = libraryTest { path ->
        val root = Path.of(path).parent
        val data = Files.createDirectories(root.resolve("data"))
        for (broken in listOf("schedule=${kotlin.uuid.Uuid.random()}", "folder=${root.resolve("copies")}", "folder=x\nschedule=not-an-id")) {
            Files.writeString(data.resolve("scheduled-backups.properties"), broken)
            val desktop = Desktop(path, data, { 0L })
            try {
                val shown = desktop.await { it.loaded }
                assertEquals(ScheduleProblem.SettingsFailed, shown.problem, broken)
                assertFalse(shown.scheduled)
            } finally {
                desktop.close()
            }
        }
    }

    @Test
    fun anUnreadableScheduleSaysSoAndCanStillBeTurnedOff() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val first = Desktop(path, root.resolve("data"), { 0L })
        try {
            first.scheduleTo(folder)
        } finally {
            first.close()
        }
        val journal = Files.list(root.resolve("data/schedules")).use { it.toList() }.single().resolve("runs.properties")
        Files.writeString(journal, "destination=elsewhere")
        val reopened = Desktop(path, root.resolve("data"), { DAY })
        try {
            val shown = reopened.await { it.loaded && it.scheduled && it.problem == ScheduleProblem.SettingsFailed }
            assertNull(shown.schedule)
            assertEquals(folder.toString(), shown.folder)
            reopened.backups.turnOff()
            reopened.await { !it.scheduled && !it.working }
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
            assertEquals(1, copies(folder))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun aFolderInsideTheAppDataIsRefused() = libraryTest { path ->
        val root = Path.of(path).parent
        val data = Files.createDirectories(root.resolve("data/backups"))
        val link = Files.createSymbolicLink(root.resolve("link"), data)
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.await { it.loaded }
            for (folder in listOf(data, link)) {
                desktop.picked = folder
                desktop.backups.chooseFolder()
                desktop.await { it.folder == folder.toString() && it.problem == null }
                desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
                desktop.await { it.problem == ScheduleProblem.FolderUnusable }
                assertEquals(0, copies(data))
            }
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aCopyAndAPreviewReserveFromOneBudget() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val memory = ResourceBudget(testCapacity.heapBytes)
        val desktop = Desktop(path, root.resolve("data"), { now }, memory)
        try {
            val preview = checkNotNull(memory.tryReserve(1))
            desktop.picked = folder
            desktop.await { it.loaded }
            desktop.backups.chooseFolder()
            desktop.await { it.folder != null }
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            desktop.await { it.schedule?.latest == CopyOutcome.CapacityUnavailable }
            assertEquals(0, copies(folder))
            preview.release()
            desktop.backups.foreground()
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            assertEquals(0L, memory.inUse)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun theLauncherHeapLeavesRoomForACopyInThePreviewBudget() = libraryTest { path ->
        val heap = 1024 * MIB
        val available = heap - ReaderLimits.Desktop.run { inputBytes + tileBytes } - 64 * MIB
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }, NoGrants, scope)
        try {
            val restores = DesktopRestores(library, Path.of("$path.backups"), available, scope)
            assertTrue(restores.memory.capacity >= DESKTOP_COPY_CAPACITY.heapBytes, "${restores.memory.capacity}")
            assertTrue(DESKTOP_COPY_CAPACITY.maxFiles > MOST_KEPT_COPIES * 2)
            restores.end()
        } finally {
            library.close()
            scope.cancel()
        }
    }

    @Test
    fun aLibraryAtTheRowLimitIsSavedAndOneChapterMoreIsReportedTooLarge() = libraryTest { path ->
        val root = Path.of(path).parent
        val rows = 2_000
        val capacity = DESKTOP_COPY_CAPACITY.run { CopyCapacity(limits.copy(snapshot = limits.snapshot.copy(rows = rows)), heapBytes, recoveryBytes, maxFiles) }
        suspend fun remoteLibrary(databasePath: String, chapters: Int): Int {
            val source = SourceLinkFixture.addSources(databasePath, profiles = 1).first()
            return withLibrary(databasePath) { db ->
                db.write { writer ->
                    writer.remote.addEdition(writer.remote.sourceTicket(source), SourceLinkFixture.listing(List(chapters) { "/chapter/$it" }), SourceLinkFixture.at)
                }
                db.backupSnapshot(SnapshotLimits(Int.MAX_VALUE, Long.MAX_VALUE)).size
            }
        }
        val probe = root.resolve("probe/library.db")
        Files.createDirectories(probe.parent)
        val base = remoteLibrary(probe.toString(), 1) - 2
        val fits = (rows - base) / 2
        for ((name, chapters) in listOf("fits" to fits, "beyond" to fits + 1)) {
            val database = root.resolve("$name/library.db")
            Files.createDirectories(database.parent)
            val count = remoteLibrary(database.toString(), chapters)
            assertEquals(name == "fits", count <= rows, "$count rows")
            val folder = Files.createDirectory(root.resolve("$name-copies"))
            val desktop = Desktop(database.toString(), root.resolve("$name-data"), { 0L }, ResourceBudget(capacity.heapBytes), capacity)
            try {
                desktop.picked = folder
                desktop.await { it.loaded }
                desktop.backups.chooseFolder()
                desktop.await { it.folder != null }
                desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
                val expected = if (name == "fits") CopyOutcome.Saved else CopyOutcome.TooLarge
                desktop.await { it.schedule?.latest == expected }
                assertEquals(if (name == "fits") 1 else 0, copies(folder))
            } finally {
                desktop.close()
            }
        }
    }

    @Test
    fun recoveryOffersTheNewestIntactCopyNamesTheFallbackAndRestoresEveryFact() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) } }
        var now = 0L
        val source = Desktop(path, root.resolve("data"), { now })
        try {
            source.scheduleTo(folder)
            for (day in 1..2) {
                source.library.openDatabase().write { it.importEdition(singleChapterEdition("Book $day", "private-$day")) }
                now = day * DAY
                source.backups.foreground()
                source.await { it.schedule?.lastSuccess?.epochMillis == day * DAY }
            }
        } finally {
            source.close()
        }
        val files = RenkanFiles(testLimits)
        val scan = DesktopDestination(folder).scan(files, null)
        val (schedule, runs) = scan.scheduled.entries.single()
        assertEquals(listOf(3L, 2L, 1L), runs.map { it.header.run!!.number })
        val expected = DesktopDestination(folder).readSelected(runs[1], files, null).rows
        Files.write(runs[0].path, byteArrayOf(1, 2, 3))
        Files.writeString(folder.resolve("other.rkn"), "not a copy")

        val occupiedPath = root.resolve("occupied/library.db")
        Files.createDirectories(occupiedPath.parent)
        withLibrary(occupiedPath.toString()) { db -> db.write { it.importEdition(singleChapterEdition("Mine", "mine")) } }
        val occupied = Desktop(occupiedPath.toString(), root.resolve("occupied-data"), { now })
        try {
            occupied.picked = folder
            occupied.await { it.loaded }
            occupied.library.state.first { it.loaded && it.editions.isNotEmpty() }
            occupied.backups.findCopies()
            val found = occupied.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            occupied.backups.recover(found.schedules.first().newest)
            occupied.await { it.recovery == RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty) }
            assertEquals(listOf("Mine"), occupied.library.openDatabase().read { reader -> reader.series().map { it.title } })
        } finally {
            occupied.close()
        }

        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { now }, withRestores = true)
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.library.state.first { it.loaded && it.categoriesCurrent }
            assertNotNull(fresh.library.restoreLifetime)
            fresh.backups.findCopies()
            val found = fresh.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            val offered = FoundCopy(schedule.toString(), 2, Moment(DAY, "at $DAY"))
            assertEquals(listOf(ScheduleCopies(offered, FoundCopy(schedule.toString(), 1, Moment(0, "at 0")))), found.schedules)
            assertEquals(mapOf(CopyFileProblem.Damaged to 2), found.unusable)
            fresh.backups.recover(offered)
            fresh.await { it.recovery == RecoveryState.Recovered }
            withTimeout(10_000) { fresh.library.state.first { it.categoriesCurrent && it.editions.isNotEmpty() } }
            assertEquals(expected, fresh.library.openDatabase().backupSnapshot(testLimits.snapshot))
            fresh.backups.findCopies()
            fresh.await { it.recovery is RecoveryState.Found }
            fresh.backups.recover(offered)
            val retried = fresh.await { it.recovery == RecoveryState.Recovered || it.recovery is RecoveryState.Refused }
            assertEquals(RecoveryState.Recovered, retried.recovery)
            assertEquals(expected, fresh.library.openDatabase().backupSnapshot(testLimits.snapshot))
        } finally {
            fresh.close()
        }
        assertFalse(Files.exists(root.resolve("fresh-data/schedules")))
    }

    private suspend fun scheduledCopies(path: String, root: Path, days: Int): Path {
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val source = Desktop(path, root.resolve("data"), { now })
        try {
            source.scheduleTo(folder)
            for (day in 1..days) {
                source.library.openDatabase().write { it.importEdition(singleChapterEdition("Book $day", "private-$day")) }
                now = day * DAY
                source.backups.foreground()
                source.await { it.schedule?.lastSuccess?.epochMillis == day * DAY }
            }
        } finally {
            source.close()
        }
        return folder
    }

    @Test
    fun twoFilesOfOneRunOfferTheEarlierRunAsTheFallback() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = scheduledCopies(path, root, days = 2)
        val runs = DesktopDestination(folder).scan(RenkanFiles(testLimits), null).scheduled.values.single()
        val schedule = runs.first().header.run!!.schedule.toString()
        Files.copy(runs.first().path, folder.resolve("duplicate.rkn"))
        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { 2 * DAY })
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.backups.findCopies()
            val found = fresh.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            val expected = ScheduleCopies(FoundCopy(schedule, 3, Moment(2 * DAY, "at ${2 * DAY}")), FoundCopy(schedule, 2, Moment(DAY, "at $DAY")))
            assertEquals(listOf(expected), found.schedules)
            assertEquals(emptyMap(), found.unusable)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun aCopyMadeNowIsOfferedForRecoveryApartFromTheSchedulesRuns() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val source = Desktop(path, root.resolve("data"), { now })
        try {
            source.scheduleTo(folder)
            source.library.openDatabase().write { it.importEdition(singleChapterEdition("Made now", "private-now")) }
            now = DAY / 2
            source.backups.backUpNow()
            source.await { it.schedule?.lastSuccess?.epochMillis == DAY / 2 && !it.backingUp }
        } finally {
            source.close()
        }
        val files = RenkanFiles(testLimits)
        val scan = DesktopDestination(folder).scan(files, null)
        val made = scan.manual.single()
        val expected = DesktopDestination(folder).readSelected(made, files, null).rows
        assertTrue("Made now" in expected.joinToString())
        val schedule = scan.scheduled.keys.single().toString()

        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { now }, withRestores = true)
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.library.state.first { it.loaded && it.categoriesCurrent }
            fresh.backups.findCopies()
            val found = fresh.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            val offered = FoundCopy(null, null, Moment(DAY / 2, "at ${DAY / 2}"), made.header.id.toString())
            val run = FoundCopy(schedule, 1, Moment(0, "at 0"))
            assertEquals(listOf(ScheduleCopies(offered, null), ScheduleCopies(run, null)), found.schedules, "The newest copy comes first.")
            fresh.backups.recover(offered)
            fresh.await { it.recovery == RecoveryState.Recovered }
            withTimeout(10_000) { fresh.library.state.first { it.categoriesCurrent && it.editions.isNotEmpty() } }
            assertEquals(expected, fresh.library.openDatabase().backupSnapshot(testLimits.snapshot))
        } finally {
            fresh.close()
        }
    }

    @Test
    fun aFolderOfOnlyCopiesMadeNowOffersTheNewestAndTheOneBefore() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val source = Desktop(path, root.resolve("data"), { now })
        try {
            source.scheduleTo(folder)
            for (at in listOf(DAY / 4, DAY / 2)) {
                now = at
                source.backups.backUpNow()
                source.await { it.schedule?.lastSuccess?.epochMillis == at && !it.backingUp }
            }
        } finally {
            source.close()
        }
        val scan = DesktopDestination(folder).scan(RenkanFiles(testLimits), null)
        scan.scheduled.values.flatten().forEach { Files.delete(it.path) }
        val (newest, earlier) = scan.manual.sortedByDescending { it.header.createdAtMillis }
        Files.copy(newest.path, folder.resolve("duplicate.rkn"))
        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { now })
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.backups.findCopies()
            val found = fresh.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            val expected = ScheduleCopies(
                FoundCopy(null, null, Moment(DAY / 2, "at ${DAY / 2}"), newest.header.id.toString()),
                FoundCopy(null, null, Moment(DAY / 4, "at ${DAY / 4}"), earlier.header.id.toString()),
            )
            assertEquals(RecoveryState.Found(listOf(expected), emptyMap()), found)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun recoveryWorksBeforeTheLibraryListingHasLoaded() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = scheduledCopies(path, root, days = 1)
        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val startUp = CountDownLatch(1)
        val documents = object : LocalDocuments by PathDocuments() {
            override fun discardStagedCopies() = startUp.await()
        }
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { DAY }, documents = documents)
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.backups.findCopies()
            val found = fresh.await { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            assertFalse(fresh.library.state.value.loaded)
            fresh.backups.recover(found.schedules.single().newest)
            val started = fresh.await { it.recovery !is RecoveryState.Found }
            assertFalse(started.recovery is RecoveryState.Refused, "${started.recovery}")
            startUp.countDown()
            fresh.await { it.recovery == RecoveryState.Recovered }
            withTimeout(10_000) { fresh.library.state.first { it.loaded && it.editions.isNotEmpty() } }
        } finally {
            startUp.countDown()
            fresh.close()
        }
    }
}
