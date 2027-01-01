package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.singleChapterEdition
import app.renkan.reader.ResourceBudget
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import app.renkan.testing.Gate

private const val DAY = 86_400_000L
private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
private val capacity = CopyCapacity(limits, heapBytes = 1024, recoveryBytes = 200_000, maxFiles = 10)

/** Keeps secrets in memory, and can act as a missing or failing store, or one that fails only to remove them. */
internal class MemorySecretStore(@Volatile var isAvailable: Boolean = true) : SecretStore {
    val entries = ConcurrentHashMap<String, String>()
    val calls = AtomicInteger()
    @Volatile var failing = false
    @Volatile var failingDeletes = false

    override val available get() = isAvailable

    private fun check() {
        calls.incrementAndGet()
        if (failing || !isAvailable) throw SecretStoreFailed()
    }

    override fun save(name: String, secret: RecoverySecret) {
        check()
        entries[name] = secret.export()
    }

    override fun load(name: String): RecoverySecret? {
        check()
        return entries[name]?.let(RecoverySecret::parse)
    }

    override fun delete(name: String) {
        check()
        if (failingDeletes) throw SecretStoreFailed()
        entries.remove(name)
    }
}

/** Holds the lock of each file it is given, taken in that order, until its standard input closes. */
internal object ScheduleLockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val held = args.map { java.nio.channels.FileChannel.open(Path.of(it), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE) }
        held.forEach { it.lock() }
        println("locked")
        System.out.flush()
        System.`in`.read()
        held.forEach { it.close() }
    }
}

/** Starts a [ScheduleLockHolder] on [files] in a process of its own. */
internal fun holdLocks(vararg files: Path): Process {
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    return ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), ScheduleLockHolder::class.java.name) + files.map { it.toString() })
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
}

/** Kills this process and waits for it to end, which lets go of every lock it held. The caller bounds the wait. */
internal suspend fun Process.reaped() {
    destroyForcibly()
    onExit().await()
}

/** Waits for a [ScheduleLockHolder] to say it holds the lock, failing instead of hanging if it never does. */
internal fun Process.awaitLocked() {
    val line = java.util.concurrent.CompletableFuture.supplyAsync { inputStream.bufferedReader().readLine() }
    kotlin.test.assertEquals("locked", line.get(30, TimeUnit.SECONDS))
}

class DesktopEncryptedBackupsTest {
    private class Desktop(
        databasePath: String,
        data: Path,
        clock: () -> Long,
        val keys: MemorySecretStore = MemorySecretStore(),
        store: SecretStore = keys,
        channels: LockChannels = LockChannels(),
        openSettings: (Path) -> java.io.InputStream = { Files.newInputStream(it) },
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected archive")
            override suspend fun pickFolder() = error("Unexpected folder")
        }, NoGrants, scope)

        @Volatile var picked: Path? = null
        val backups = DesktopScheduledBackups(
            library, data, ResourceBudget(1024), scope, { picked }, capacity, clock, { Long.MAX_VALUE }, { "at $it" }, retryAfter = 0, keys = store,
            openSettingsLock = channels::open, openSettings = openSettings,
        )

        suspend fun await(condition: (ScheduleState) -> Boolean): ScheduleState =
            withTimeoutOrNull(20_000) { backups.state.first(condition) } ?: fail("Still ${backups.state.value}")

        suspend fun choose(folder: Path) {
            picked = folder
            await { it.loaded }
            backups.chooseFolder()
            await { it.folder == folder.toString() }
        }

        suspend fun close() {
            library.state.first { it.loaded }
            backups.close()
            library.close()
            scope.cancel()
        }
    }

    private fun files(folder: Path) = Files.list(folder).use { it.toList() }.filter { it.fileName.toString().endsWith(".rkn") }

    private fun removals(root: Path): List<String> = root.resolve("data/secret-removals.txt").let { if (Files.exists(it)) Files.readAllLines(it) else emptyList() }

    /** Keeps the record of secrets to remove from being written, as a full disk would. */
    private fun blockRemovals(root: Path) {
        val blocked = Files.createDirectories(root.resolve("data/secret-removals.txt"))
        Files.writeString(blocked.resolve("keeps-the-name-taken"), "")
    }

    private fun everyFile(root: Path) = Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).toList() }

    private fun ByteArray.holds(text: String): Boolean {
        val needle = text.encodeToByteArray()
        return (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
    }

    private fun assertEncrypted(folder: Path) {
        for (file in files(folder)) assertContentEquals("RNKENC\r\n".encodeToByteArray(), Files.readAllBytes(file).copyOf(8), "$file")
    }

    @Test
    fun anEncryptedScheduleWritesNoReadableTextAndRecoversOnAFreshInstallWithOnlyTheFileAndTheSecret() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val source = Desktop(path, root.resolve("data"), { 0L })
        val secret: String
        val expected = try {
            source.library.openDatabase().write { it.importEdition(singleChapterEdition("Private Moonlit Title", "private-entry")) }
            source.choose(folder)
            assertTrue(source.await { it.loaded }.encryptionAvailable)
            source.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val saved = source.await { it.schedule?.latest == CopyOutcome.Saved }
            assertEquals(true, saved.schedule?.encrypted)
            secret = assertNotNull(saved.recoverySecret).text
            assertFalse(secret in saved.toString())
            assertEquals(listOf(secret), source.keys.entries.values.toList())
            source.backups.secretSaved()
            assertNull(source.await { it.recoverySecret == null }.recoverySecret)
            source.library.openDatabase().backupSnapshot(limits.snapshot)
        } finally {
            source.close()
        }
        val copy = files(folder).single()
        assertEncrypted(folder)
        val bytes = Files.readAllBytes(copy)
        assertFalse(bytes.holds("Private Moonlit Title"))
        assertFalse(bytes.holds("private-entry"))
        assertFalse(bytes.holds("RENKAN"))
        for (file in everyFile(root.resolve("data")) + everyFile(folder)) assertFalse(Files.readAllBytes(file).holds(secret), "$file")

        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { DAY })
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.backups.findCopies()
            val locked = fresh.await { it.recovery is RecoveryState.Found }.recovery
            assertEquals(RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 1)), locked)
            for (wrong in listOf("not a secret", RecoverySecret.generate().export())) {
                fresh.backups.unlockCopies(wrong)
                val refused = fresh.await { (it.recovery as? RecoveryState.Found)?.wrongSecret == true }.recovery
                assertEquals(RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 1), wrongSecret = true), refused)
                fresh.backups.dismissRecovery()
                fresh.await { it.recovery == RecoveryState.Idle }
                fresh.backups.findCopies()
                fresh.await { it.recovery is RecoveryState.Found }
            }
            assertTrue(fresh.library.openDatabase().read { it.imports.isFresh() })
            fresh.backups.unlockCopies("  $secret\n")
            val found = fresh.await { (it.recovery as? RecoveryState.Found)?.schedules?.isNotEmpty() == true }.recovery as RecoveryState.Found
            assertEquals(emptyMap(), found.unusable)
            assertFalse(found.wrongSecret)
            fresh.backups.recover(found.schedules.single().newest)
            fresh.await { it.recovery == RecoveryState.Recovered }
            assertEquals(expected, fresh.library.openDatabase().backupSnapshot(limits.snapshot))
            assertEquals(0, fresh.keys.calls.get())
        } finally {
            fresh.close()
        }
        assertFalse(Files.exists(root.resolve("fresh-data/schedules")))
    }

    @Test
    fun aMissingOrUnreadableSecretFailsTheRunAndNeverWritesAnUnencryptedCopy() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            val stored = desktop.keys.entries.toMap()
            desktop.keys.entries.clear()
            now = DAY
            desktop.backups.foreground()
            desktop.await { it.schedule?.latest == CopyOutcome.KeyUnavailable }
            assertEquals(1, files(folder).size)
            desktop.keys.entries.putAll(stored)
            desktop.keys.failing = true
            now = DAY + 1
            val asked = desktop.keys.calls.get()
            desktop.backups.foreground()
            withTimeout(20_000) { while (desktop.keys.calls.get() == asked) kotlinx.coroutines.yield() }
            desktop.await { it.schedule?.latest == CopyOutcome.KeyUnavailable && it.schedule?.nextDue?.epochMillis == DAY }
            delay(500)
            assertEquals(1, files(folder).size)
            desktop.keys.failing = false
            now = DAY + 2
            desktop.backups.foreground()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY + 2 }
            assertEquals(2, files(folder).size)
            assertEncrypted(folder)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun withoutASecretStoreTheScreenStateSaysSoAndOnlyUnencryptedCopiesAreSetUp() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val desktop = Desktop(path, root.resolve("data"), { 0L }, MemorySecretStore(isAvailable = false))
        try {
            desktop.choose(folder)
            assertFalse(desktop.backups.state.value.encryptionAvailable)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true, encrypted = true)
            val refused = desktop.await { it.problem == ScheduleProblem.SecretStoreFailed && !it.working }
            assertNull(refused.schedule)
            assertNull(refused.recoverySecret)
            assertEquals(0, files(folder).size)
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false)
            desktop.await { it.problem == ScheduleProblem.NeedsAcknowledgement }
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            assertEquals(false, desktop.await { it.schedule?.latest == CopyOutcome.Saved }.schedule?.encrypted)
            assertContentEquals("RENKAN\r\n".encodeToByteArray(), Files.readAllBytes(files(folder).single()).copyOf(8))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aStoreThatCannotKeepTheSecretSetsUpNothing() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore().apply { failing = true }
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys)
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val refused = desktop.await { it.problem == ScheduleProblem.SecretStoreFailed && !it.working }
            assertFalse(refused.scheduled)
            assertNull(refused.recoverySecret)
            assertEquals(0, files(folder).size)
            assertTrue(keys.entries.isEmpty())
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aMovedScheduleKeepsItsKeyAndItsCopiesMadeNowAreEncryptedAndOfferedOnceUnlocked() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val source = Desktop(path, root.resolve("data"), { 0L })
        val secret = try {
            source.choose(first)
            source.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val shown = assertNotNull(source.await { it.schedule?.latest == CopyOutcome.Saved }.recoverySecret).text
            val before = source.keys.entries.keys.single()
            source.backups.pause()
            source.await { it.paused && !it.working }
            assertEquals(mapOf(before to shown), source.keys.entries.toMap())
            source.picked = second
            source.backups.changeFolder()
            source.await { it.folder == second.toString() && !it.working }
            assertEquals(listOf(shown), source.keys.entries.values.toList())
            assertFalse(source.keys.entries.containsKey(before))
            source.backups.backUpNow()
            source.await { !it.backingUp && it.schedule?.latest == CopyOutcome.Saved && files(second).size == 1 }
            shown
        } finally {
            source.close()
        }
        assertEncrypted(second)
        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { DAY })
        try {
            fresh.picked = second
            fresh.await { it.loaded }
            fresh.backups.findCopies()
            assertEquals(RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 1)), fresh.await { it.recovery is RecoveryState.Found }.recovery)
            fresh.backups.unlockCopies(secret)
            val opened = fresh.await { (it.recovery as? RecoveryState.Found)?.schedules?.isNotEmpty() == true }.recovery as RecoveryState.Found
            assertFalse(opened.wrongSecret)
            assertEquals(emptyMap(), opened.unusable)
            val made = opened.schedules.single().newest
            assertNull(made.run)
            fresh.backups.recover(made)
            fresh.await { it.recovery == RecoveryState.Recovered }
        } finally {
            fresh.close()
        }
    }

    private fun savedSchedule(root: Path): String =
        java.util.Properties().apply { Files.newInputStream(root.resolve("data/scheduled-backups.properties")).use(::load) }.getProperty("schedule")

    @Test
    fun aSetupSavedWhileLettingGoOfTheSettingsLockFailsKeepsItsSecret() = libraryTest { path ->
        for (failing in listOf(LettingGo.FailingToUnlock, LettingGo.FailingToClose)) {
            val root = Files.createDirectories(Path.of(path).parent.resolve("$failing"))
            val folder = Files.createDirectory(root.resolve("copies"))
            val desktop = Desktop(root.resolve("library.db").toString(), root.resolve("data"), { 0L }, channels = LockChannels(failing))
            try {
                desktop.choose(folder)
                desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
                val shown = desktop.await { !it.working && (it.problem != null || it.schedule?.latest == CopyOutcome.Saved) }
                assertNull(shown.problem, "$failing")
                assertEquals(setOf(savedSchedule(root)), desktop.keys.entries.keys, "$failing")
                assertEquals(emptyList(), removals(root), "$failing")
            } finally {
                desktop.close()
            }
        }
    }

    @Test
    fun aMoveSavedWhileLettingGoOfTheSettingsLockFailsKeepsItsSecret() = libraryTest { path ->
        for (failing in listOf(LettingGo.FailingToUnlock, LettingGo.FailingToClose)) {
            val root = Files.createDirectories(Path.of(path).parent.resolve("$failing"))
            val first = Files.createDirectory(root.resolve("first"))
            val second = Files.createDirectory(root.resolve("second"))
            val channels = LockChannels()
            val desktop = Desktop(root.resolve("library.db").toString(), root.resolve("data"), { 0L }, channels = channels)
            try {
                desktop.choose(first)
                desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
                desktop.await { it.schedule?.latest == CopyOutcome.Saved }
                val secret = desktop.keys.entries.values.single()
                channels.lettingGo = failing
                desktop.picked = second
                desktop.backups.changeFolder()
                val shown = desktop.await { !it.working && (it.problem != null || it.folder == second.toString()) }
                assertNull(shown.problem, "$failing")
                assertEquals(second.toString(), shown.folder, "$failing")
                assertEquals(mapOf(savedSchedule(root) to secret), desktop.keys.entries.toMap(), "$failing")
                assertEquals(emptyList(), removals(root), "$failing")
            } finally {
                desktop.close()
            }
        }
    }

    @Test
    fun aStoreThatFailsWhileMovingKeepsTheScheduleInItsFolder() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.choose(first)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            val kept = desktop.keys.entries.toMap()
            desktop.keys.failing = true
            desktop.picked = second
            desktop.backups.changeFolder()
            val refused = desktop.await { it.problem == ScheduleProblem.SecretStoreFailed && !it.working }
            assertEquals(first.toString(), refused.folder)
            desktop.keys.failing = false
            assertEquals(kept, desktop.keys.entries.toMap())
            assertTrue(files(second).isEmpty())
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aWrongSecretStaysWrongWhenAnEncryptedFileGoesAwayBeforeItIsTried() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val source = Desktop(path, root.resolve("data"), { 0L })
        try {
            source.choose(folder)
            source.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            source.await { it.schedule?.latest == CopyOutcome.Saved }
        } finally {
            source.close()
        }
        val copy = files(folder).single()
        Files.copy(copy, folder.resolve("second.rkn"))
        val freshPath = root.resolve("fresh/library.db")
        Files.createDirectories(freshPath.parent)
        val fresh = Desktop(freshPath.toString(), root.resolve("fresh-data"), { DAY })
        try {
            fresh.picked = folder
            fresh.await { it.loaded }
            fresh.backups.findCopies()
            assertEquals(RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 2)), fresh.await { it.recovery is RecoveryState.Found }.recovery)
            Files.delete(copy)
            fresh.backups.unlockCopies(RecoverySecret.generate().export())
            val refused = fresh.await { (it.recovery as? RecoveryState.Found)?.wrongSecret == true }.recovery
            assertEquals(RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 2), wrongSecret = true), refused)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun aSecretKeptForASetupThatFailsIsRemoved() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore()
        // Saving the settings fails once the setup has kept its secret.
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys, channels = LockChannels(refusal = { if (keys.entries.isEmpty()) null else denied(it) }))
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            // The settings failure can be shown before the setup used the store, so wait for the store to have been used as well.
            val refused = desktop.await { it.problem == ScheduleProblem.SettingsFailed && !it.working && desktop.keys.calls.get() > 0 }
            assertNull(refused.recoverySecret)
            assertTrue(desktop.keys.entries.isEmpty())
            assertEquals(0, files(folder).size)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun unencryptedSchedulesNeverAskTheStoreAndTurningOffAnEncryptedOneRemovesItsSecret() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            now = DAY
            desktop.backups.foreground()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            desktop.backups.turnOff()
            desktop.await { !it.scheduled && !it.working }
            assertEquals(0, desktop.keys.calls.get())
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.encrypted == true && it.schedule?.latest == CopyOutcome.Saved }
            assertEquals(1, desktop.keys.entries.size)
            desktop.backups.turnOff()
            desktop.await { !it.scheduled && !it.working }
            assertTrue(desktop.keys.entries.isEmpty())
            assertEquals(3, files(folder).size)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aSecretTheStoreFailsToRemoveWhenTurnedOffIsRecordedAndRemovedLater() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys)
        val first = try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val secret = assertNotNull(desktop.await { it.schedule?.latest == CopyOutcome.Saved }.recoverySecret).text
            val name = keys.entries.keys.single()
            keys.failingDeletes = true
            desktop.backups.turnOff()
            desktop.await { !it.scheduled && !it.working }
            assertNull(desktop.backups.state.value.problem)
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
            assertEquals(listOf(name), keys.entries.keys.toList())
            assertEquals(listOf(name), removals(root))
            assertFalse(secret in Files.readString(root.resolve("data/secret-removals.txt")))
            keys.failingDeletes = false
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            assertTrue(keys.entries.isEmpty())
            assertEquals(emptyList(), removals(root))
            keys.failingDeletes = true
            desktop.backups.turnOff()
            desktop.await { !it.scheduled && !it.working }
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.encrypted == true && it.schedule?.latest == CopyOutcome.Saved }
            keys.entries.keys.single()
        } finally {
            desktop.close()
        }
        assertEquals(emptyList(), removals(root))
        keys.failingDeletes = true
        val again = Desktop(path, root.resolve("data"), { DAY }, keys)
        try {
            again.await { it.loaded && it.scheduled }
            again.backups.turnOff()
            again.await { !it.scheduled && !it.working }
            assertEquals(listOf(first), removals(root))
        } finally {
            again.close()
        }
        keys.failingDeletes = false
        val restarted = Desktop(path, root.resolve("data"), { DAY }, keys)
        try {
            restarted.await { it.loaded }
            assertTrue(keys.entries.isEmpty())
            assertEquals(emptyList(), removals(root))
        } finally {
            restarted.close()
        }
    }

    @Test
    fun anOldSecretTheStoreFailsToRemoveAfterAMoveIsRemovedAtTheNextStart() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val keys = MemorySecretStore()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys)
        val (before, after) = try {
            desktop.choose(first)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            val before = keys.entries.keys.single()
            keys.failingDeletes = true
            desktop.picked = second
            desktop.backups.changeFolder()
            desktop.await { it.folder == second.toString() && !it.working }
            assertNull(desktop.backups.state.value.problem)
            assertEquals(listOf(before), removals(root))
            before to keys.entries.keys.single { it != before }
        } finally {
            desktop.close()
        }
        keys.failingDeletes = false
        val restarted = Desktop(path, root.resolve("data"), { DAY }, keys)
        try {
            restarted.await { it.loaded && it.folder == second.toString() }
            assertEquals(setOf(after), keys.entries.keys.toSet())
            assertFalse(keys.entries.containsKey(before))
            assertEquals(emptyList(), removals(root))
        } finally {
            restarted.close()
        }
    }

    @Test
    fun aSecretTheStoreFailsToRemoveAfterAFailedSetupIsRemovedByTheNextOne() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore().apply { failingDeletes = true }
        // Saving the settings fails once the setup has kept its secret.
        val channels = LockChannels(refusal = { if (keys.entries.isEmpty()) null else denied(it) })
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys, channels = channels)
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.problem == ScheduleProblem.SettingsFailed && !it.working && keys.calls.get() > 0 }
            val name = keys.entries.keys.single()
            assertEquals(listOf(name), removals(root))
            channels.refusal = { null }
            keys.failingDeletes = false
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            assertTrue(keys.entries.isEmpty())
            assertEquals(emptyList(), removals(root))
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aMoveIsRefusedWhenTheSecretServiceFailsToReadTheOldSecret() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val tool = FakeSecretTool()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, store = SecretServiceStore(tool, foundTools))
        try {
            desktop.choose(first)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            val kept = tool.stored.toMap()
            tool.lookupFails = true
            desktop.picked = second
            desktop.backups.changeFolder()
            val refused = desktop.await { it.problem == ScheduleProblem.SecretStoreFailed && !it.working }
            assertEquals(first.toString(), refused.folder)
            assertTrue(Files.readString(root.resolve("data/scheduled-backups.properties")).contains(kept.keys.single()))
            assertEquals(kept, tool.stored.toMap())
            assertTrue(files(second).isEmpty())
        } finally {
            desktop.close()
        }
    }

    @Test
    fun turningOffIsRefusedWhileTheSecretCannotBeRecordedForRemoval() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        var now = 0L
        val desktop = Desktop(path, root.resolve("data"), { now })
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            val kept = desktop.keys.entries.toMap()
            blockRemovals(root)
            desktop.keys.failingDeletes = true
            desktop.backups.turnOff()
            val refused = desktop.await { it.problem == ScheduleProblem.SettingsFailed && !it.working }
            assertTrue(refused.scheduled)
            assertTrue(Files.exists(root.resolve("data/scheduled-backups.properties")))
            assertEquals(kept, desktop.keys.entries.toMap())
            now = DAY
            desktop.backups.foreground()
            desktop.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            assertEquals(2, files(folder).size)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun anEncryptedSetupIsRefusedBeforeStoringASecretThatCannotBeRecordedForRemoval() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        blockRemovals(root)
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val refused = desktop.await { it.problem == ScheduleProblem.SettingsFailed && !it.working }
            assertFalse(refused.scheduled)
            assertNull(refused.recoverySecret)
            assertEquals(0, desktop.keys.calls.get())
            assertTrue(desktop.keys.entries.isEmpty())
            assertFalse(Files.exists(root.resolve("data/scheduled-backups.properties")))
            assertEquals(0, files(folder).size)
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aMoveIsRefusedBeforeKeepingASecretThatCannotBeRecordedForRemoval() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val desktop = Desktop(path, root.resolve("data"), { 0L })
        try {
            desktop.choose(first)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            val kept = desktop.keys.entries.toMap()
            val settings = Files.readString(root.resolve("data/scheduled-backups.properties"))
            blockRemovals(root)
            desktop.picked = second
            desktop.backups.changeFolder()
            val refused = desktop.await { it.problem == ScheduleProblem.SettingsFailed && !it.working }
            assertEquals(first.toString(), refused.folder)
            assertEquals(kept, desktop.keys.entries.toMap())
            assertEquals(settings, Files.readString(root.resolve("data/scheduled-backups.properties")))
            assertTrue(files(second).isEmpty())
        } finally {
            desktop.close()
        }
    }

    @Test
    fun aRecordedNameTheSettingsStillHoldKeepsItsSecretUntilTheScheduleIsTurnedOff() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys)
        val name = try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            assertEquals(emptyList(), removals(root))
            keys.entries.keys.single()
        } finally {
            desktop.close()
        }
        // As if turning off had recorded the name and then failed to delete the settings.
        Files.write(root.resolve("data/secret-removals.txt"), listOf(name))
        var now = DAY
        val restarted = Desktop(path, root.resolve("data"), { now }, keys)
        try {
            restarted.await { it.loaded && it.scheduled }
            assertTrue(keys.entries.containsKey(name))
            assertEquals(listOf(name), removals(root))
            restarted.backups.foreground()
            restarted.await { it.schedule?.lastSuccess?.epochMillis == DAY }
            now = 2 * DAY
            restarted.backups.turnOff()
            restarted.await { !it.scheduled && !it.working }
            assertNull(restarted.backups.state.value.problem)
            assertTrue(keys.entries.isEmpty())
            assertEquals(emptyList(), removals(root))
        } finally {
            restarted.close()
        }
    }

    @Test
    fun aRecordedSecretTheSettingsStillNameSurvivesASettingsLockThatWasNotFound() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore()
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys)
        val name = try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            keys.entries.keys.single()
        } finally {
            desktop.close()
        }
        // As if turning off had recorded the name and then failed to delete the settings.
        Files.write(root.resolve("data/secret-removals.txt"), listOf(name))
        // Opening the lock file through a link to a folder that is gone says no such file, though the settings are there.
        val gone = LockChannels(refusal = { java.nio.file.NoSuchFileException(it.toString()) })
        val restarted = Desktop(path, root.resolve("data"), { DAY }, keys, channels = gone)
        try {
            val shown = restarted.await { it.loaded }
            assertEquals(setOf(name), keys.entries.keys, "The secret the settings name stays")
            assertEquals(listOf(name), removals(root))
            assertEquals(ScheduleProblem.SettingsFailed, shown.problem, "Starting says the settings can't be read")
        } finally {
            restarted.close()
        }
    }

    @Test
    fun aSetupThatCannotCheckTheSettingsStoresNothingAndLeavesAnotherWindowsSchedule() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        val keys = MemorySecretStore()
        val channels = LockChannels()
        val otherPath = Files.createDirectories(root.resolve("second")).resolve("library.db")
        val late = Desktop(otherPath.toString(), root.resolve("data"), { 0L }, keys, channels = channels)
        try {
            late.choose(other)
            val first = Desktop(path, root.resolve("data"), { 0L }, keys)
            try {
                first.choose(folder)
                first.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
                first.await { it.schedule?.latest == CopyOutcome.Saved }
            } finally {
                first.close()
            }
            val kept = keys.entries.toMap()
            val calls = keys.calls.get()
            val settings = Files.readString(root.resolve("data/scheduled-backups.properties"))
            // The lock can't be taken until another secret is stored, so a setup that stores one can then save over the schedule.
            channels.refusal = { file -> if (keys.entries.keys == kept.keys) denied(file) else null }
            late.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val shown = late.await { !it.working && (it.problem != null || it.scheduled) }
            assertEquals(calls, keys.calls.get(), "The setup stopped before it used the store")
            assertEquals(ScheduleProblem.SettingsFailed, shown.problem)
            assertFalse(shown.scheduled)
            assertEquals(kept, keys.entries.toMap())
            assertEquals(settings, Files.readString(root.resolve("data/scheduled-backups.properties")))
        } finally {
            late.close()
        }
    }

    @Test
    fun aSetupThatCannotReadTheSettingsStoresNothingAndLeavesThemAsTheyAre() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val other = Files.createDirectory(root.resolve("other"))
        val keys = MemorySecretStore()
        val otherPath = Files.createDirectories(root.resolve("second")).resolve("library.db")
        // Once the settings are saved, this window may not read them, as when their permissions refuse it.
        val unreadable = AtomicBoolean(false)
        val late = Desktop(otherPath.toString(), root.resolve("data"), { 0L }, keys, openSettings = { file ->
            if (unreadable.get()) throw java.nio.file.AccessDeniedException(file.toString())
            Files.newInputStream(file)
        })
        try {
            late.choose(other)
            val first = Desktop(path, root.resolve("data"), { 0L }, keys)
            try {
                first.choose(folder)
                first.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
                first.await { it.schedule?.latest == CopyOutcome.Saved }
            } finally {
                first.close()
            }
            val settings = root.resolve("data/scheduled-backups.properties")
            val saved = Files.readString(settings)
            val kept = keys.entries.toMap()
            val calls = keys.calls.get()
            unreadable.set(true)
            late.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            val shown = late.await { !it.working && (it.problem != null || it.scheduled) }
            assertEquals(calls, keys.calls.get(), "The setup stopped before it used the store")
            assertEquals(kept, keys.entries.toMap())
            assertEquals(ScheduleProblem.SettingsFailed, shown.problem)
            assertFalse(shown.scheduled)
            assertEquals(emptyList(), removals(root))
            assertEquals(saved, Files.readString(settings))
        } finally {
            late.close()
        }
    }

    @Test
    fun anotherWindowsRetryLeavesTheSecretASetupHasJustKept() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val keys = MemorySecretStore()
        val kept = CompletableDeferred<Unit>()
        val release = Gate("the paused secret store")
        val pausing = AtomicBoolean(true)
        val pausingAfterKeeping = object : SecretStore by keys {
            override fun load(name: String): RecoverySecret? = keys.load(name).also {
                if (it != null && pausing.compareAndSet(true, false)) {
                    kept.complete(Unit)
                    release.pass(30.seconds)
                }
            }
        }
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys, pausingAfterKeeping)
        try {
            desktop.choose(folder)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            withTimeout(20_000) { kept.await() }
            val name = keys.entries.keys.single()
            val otherPath = Files.createDirectories(root.resolve("other")).resolve("library.db")
            val other = Desktop(otherPath.toString(), root.resolve("data"), { 0L }, keys)
            try {
                other.await { it.loaded }
            } finally {
                other.close()
            }
            assertTrue(keys.entries.containsKey(name))
            release.open()
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            assertEquals(listOf(name), keys.entries.keys.toList())
        } finally {
            release.release()
            desktop.close()
        }
    }

    @Test
    fun whileAnotherProcessHoldsTheLockRetrySkipsAndSetupWaits() = libraryTest { path ->
        val root = Path.of(path).parent
        val folder = Files.createDirectory(root.resolve("copies"))
        val data = Files.createDirectories(root.resolve("data"))
        val keys = MemorySecretStore()
        val stale = "0b0c2e7e-4c43-4f1e-9d55-5c7b0c1f9a10"
        keys.save(stale, RecoverySecret.generate())
        Files.write(data.resolve("secret-removals.txt"), listOf(stale))
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val holder = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), ScheduleLockHolder::class.java.name, data.resolve("scheduled-backups.lock").toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            holder.awaitLocked()
            val desktop = Desktop(path, data, { 0L }, keys)
            try {
                desktop.choose(folder)
                assertTrue(keys.entries.containsKey(stale))
                assertEquals(listOf(stale), removals(root))
                desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = true)
                desktop.await { it.working }
                delay(1_000)
                assertFalse(desktop.backups.state.value.scheduled)
                assertFalse(Files.exists(data.resolve("scheduled-backups.properties")))
                holder.outputStream.close()
                assertTrue(holder.waitFor(60, TimeUnit.SECONDS))
                desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            } finally {
                desktop.close()
            }
        } finally {
            holder.destroyForcibly().waitFor()
        }
    }

    @Test
    fun withoutTheLockEveryChangeIsRefusedAndStartupStillLoads() = libraryTest { path ->
        val root = Path.of(path).parent
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        val keys = MemorySecretStore()
        val lock = root.resolve("data/scheduled-backups.lock")
        fun blockLock() {
            Files.deleteIfExists(lock)
            Files.writeString(Files.createDirectories(lock).resolve("keeps-the-name-taken"), "")
        }
        val desktop = Desktop(path, root.resolve("data"), { 0L }, keys)
        try {
            desktop.choose(first)
            desktop.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            desktop.await { it.schedule?.latest == CopyOutcome.Saved }
            blockLock()
        } finally {
            desktop.close()
        }
        val kept = keys.entries.toMap()
        val settings = Files.readString(root.resolve("data/scheduled-backups.properties"))
        val changes = listOf<suspend (Desktop) -> Unit>(
            { it.backups.pause() },
            {
                it.picked = second
                it.backups.changeFolder()
            },
            { it.backups.turnOff() },
        )
        for (change in changes) {
            val restarted = Desktop(path, root.resolve("data"), { 0L }, keys)
            try {
                restarted.await { it.loaded && it.schedule != null }
                change(restarted)
                val refused = restarted.await { it.problem == ScheduleProblem.SettingsFailed && !it.working && it.schedule != null }
                assertEquals(first.toString(), refused.folder)
                assertFalse(refused.paused)
                assertEquals(kept, keys.entries.toMap())
                assertEquals(settings, Files.readString(root.resolve("data/scheduled-backups.properties")))
            } finally {
                restarted.close()
            }
        }
        val fresh = Files.createDirectories(root.resolve("fresh")).resolve("library.db")
        val elsewhere = root.resolve("fresh-data/scheduled-backups.lock")
        Files.writeString(Files.createDirectories(elsewhere).resolve("keeps-the-name-taken"), "")
        val setup = Desktop(fresh.toString(), root.resolve("fresh-data"), { 0L })
        try {
            setup.choose(first)
            setup.backups.turnOn(7, notes = false, searches = false, acknowledged = false, encrypted = true)
            assertFalse(setup.await { it.problem == ScheduleProblem.SettingsFailed && !it.working }.scheduled)
            assertEquals(0, setup.keys.calls.get())
        } finally {
            setup.close()
        }
    }
}
