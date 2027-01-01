package app.renkan.backup

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.PathDocuments
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.singleChapterEdition
import app.renkan.reader.ResourceBudget
import app.renkan.testing.Gate
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Android schedule's controller over the real library, folder access, schedule records, copy format and SQLite,
 * with a synthetic document tree, secret store and picker in place of the system's.
 */
class TreeScheduledBackupsTest {
    private val day = 86_400_000L
    private val tree = "content://tree/backups"
    private val limits = CopyLimits(100_000, 10_000, SnapshotLimits(500, 50_000))
    private val capacity = CopyCapacity(limits, heapBytes = 1024, recoveryBytes = 200_000, maxFiles = 6)
    private val memory = ResourceBudget(1024)
    private val grants = TestTrees()
    private val documents = Documents()
    private val keys = Keys()
    private val trees = Trees()
    private val visible = MutableStateFlow(false)
    private val escaped = CopyOnWriteArrayList<Throwable>()
    private var now = 0L

    private class Documents : TreeDocuments {
        val bytes = linkedMapOf<String, ByteArray>()
        val unrelated = mutableMapOf<String, String>()
        @Volatile var unlistable = false
        @Volatile var onClose: () -> Unit = {}
        var created = 0
        @Volatile var supported = true
        @Volatile var gone = false

        /** How many times a folder's eligibility was asked. */
        val checks = MutableStateFlow(0)
        override val supportsCopies: Boolean
            get() {
                checks.update { it + 1 }
                return supported
            }
        override fun available(): Long? = Long.MAX_VALUE
        override fun children(limit: Int): Map<String, String> {
            if (gone) throw FolderGone()
            if (unlistable) throw IOException()
            val entries = synchronized(this) { bytes.keys.associateWith { "copy-$it.rkn" } } + unrelated
            if (entries.size > limit) throw CopyRefused(CopyResult.TooLarge)
            return entries
        }
        override fun create(name: String) = synchronized(this) { (++created).toString().also { bytes[it] = byteArrayOf() } }
        override fun output(id: String) = object : ByteArrayOutputStream() {
            override fun close() {
                onClose()
                synchronized(this@Documents) { bytes[id] = toByteArray() }
            }
        }
        @Volatile var onRead: () -> Unit = {}
        override fun input(id: String): InputStream {
            onRead()
            return synchronized(this) { bytes[id] }?.inputStream() ?: throw FileNotFoundException()
        }
    }

    /** A dedicated in-memory store that never holds a real credential. */
    private class Keys : SecretStore {
        val saved = mutableMapOf<String, String>()
        var failSave = false
        var failDelete = false
        @Volatile var failLoad = false
        var onSave: (String) -> Unit = {}
        var onDelete: (String) -> Unit = {}
        override val available = true
        override fun save(name: String, secret: RecoverySecret) {
            requireStoredName(name)
            onSave(name)
            if (failSave) throw SecretStoreFailed()
            saved[name] = secret.export()
        }
        override fun load(name: String): RecoverySecret? {
            if (failLoad) throw SecretStoreFailed()
            return saved[name]?.let(RecoverySecret::parse)
        }
        override fun delete(name: String) {
            onDelete(name)
            if (failDelete) throw SecretStoreFailed()
            saved.remove(name)
        }
    }

    /** Hands out picks in the order they are asked for, each answered by the test, or fails each with [failure]. */
    private class Trees : BackupTreePicker {
        val asked = MutableStateFlow(emptyList<CompletableDeferred<String?>>())
        @Volatile var failure: Exception? = null
        override suspend fun pickTree(): String? {
            failure?.let { throw it }
            val answer = CompletableDeferred<String?>()
            asked.value += answer
            return answer.await()
        }

        suspend fun answer(index: Int, tree: String?) = withTimeout(10_000) { asked.first { it.size > index } }[index].complete(tree)
    }

    /**
     * The schedule's records at [path], as the library keeps them, except that each of the next [failures] saves fails.
     * Unless [commits] is false, a failing save first commits, and unless [corrupts] is false it then leaves records that
     * can't be read until [restore] puts the committed ones back.
     */
    private class BreakingJournal(private val path: Path) : TreeJournal(path) {
        @Volatile var failures = 0
        @Volatile var commits = true
        @Volatile var corrupts = true
        private var committed: Properties? = null

        override fun save(settings: Properties) {
            if (failures == 0) return super.save(settings)
            failures--
            if (!commits) throw IOException()
            super.save(settings)
            committed = settings
            if (corrupts) Files.writeString(path, "broken=true\n")
            throw IOException()
        }

        fun restore() = super.save(checkNotNull(committed))
    }

    private inner class Opened(val library: LibraryController, val backups: TreeScheduledBackups, val scope: CoroutineScope) {
        suspend fun close() {
            backups.close()
            library.close()
            scope.cancel()
            assertEquals(emptyList(), escaped.toList())
        }
    }

    private suspend fun open(
        path: String,
        removals: Path = Path.of("$path.removals"),
        journal: TreeJournal? = null,
        operations: Mutex = Mutex(),
        beforeAwaitingForeground: suspend () -> Unit = {},
        afterRecovery: suspend () -> Unit = {},
        shown: StateFlow<Boolean> = visible,
    ): Opened {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, failure -> escaped += failure })
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), picker, grants, scope)
        // A separate access doesn't share the library's lock, so the library's own reconciling of grants at start must end first.
        if (journal != null) withTimeout(10_000) { library.state.first { it.loaded } }
        val access = journal?.let { TreeAccess(grants, it, Mutex(), operations) { emptySet() } } ?: checkNotNull(library.backupTrees)
        val backups = TreeScheduledBackups(
            library, access, { _, _ -> documents }, memory, capacity, keys,
            SecretRemovals(keys, removals), trees, shown, scope, recoverySpace = { capacity.recoveryBytes },
            label = { it.substringAfterLast('/') }, now = { now }, format = { "at $it" }, afterRecovery = afterRecovery,
            beforeAwaitingForeground = beforeAwaitingForeground,
        )
        settled(backups) { it.loaded }
        return Opened(library, backups, scope)
    }

    /**
     * [visible] as the schedule sees it, whose collectors hear of nothing while [hold] lasts, as when they haven't run yet,
     * and then only of the value it has once [let] lets them. What a collector may emit is decided under [lock] with
     * [hold], so one that read the value before [hold] emits that value and never one read after it.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class LaggingVisibility : StateFlow<Boolean> {
        private val lock = Any()
        private val open = MutableStateFlow(true)
        @Volatile private var watching = false

        /** Completes once the schedule reads, after [hold], that no window is shown. */
        val readHidden = CompletableDeferred<Unit>()

        override val value: Boolean get() = visible.value.also { if (!it && watching) readHidden.complete(Unit) }
        override val replayCache: List<Boolean> get() = listOf(visible.value)

        override suspend fun collect(collector: FlowCollector<Boolean>): Nothing = visible.collect {
            val seen = synchronized(lock) { if (open.value) visible.value else null }
            collector.emit(seen ?: open.first { it }.let { visible.value })
        }

        fun hold() = synchronized(lock) {
            open.value = false
            watching = true
        }

        fun let() {
            open.value = true
        }
    }

    private suspend fun settled(backups: ScheduledBackups, until: (ScheduleState) -> Boolean): ScheduleState =
        withTimeoutOrNull(10_000) { backups.state.first(until) } ?: throw AssertionError("Still ${backups.state.value}")

    private suspend fun Opened.choose() {
        val asked = trees.asked.value.size
        backups.chooseFolder()
        trees.answer(asked, tree)
        settled(backups) { it.folder == "backups" && !it.working }
    }

    private suspend fun Opened.setUp(kept: Int = 2, encrypted: Boolean = false) {
        choose()
        backups.turnOn(kept, notes = false, searches = false, acknowledged = !encrypted, encrypted = encrypted)
        settled(backups) { it.schedule != null && !it.working }
    }

    /** Waits long enough for an unwanted copy to show up, for assertions that none was made. */
    private suspend fun quiet() = delay(300)

    @Test
    fun oneTimerCopiesOnlyWhileShownAndMakesOneCatchUpAfterMissedDays() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            assertEquals(ManualCleanup.Normal, backups.state.value.manualCleanup)
            assertEquals(emptySet(), backups.offered)
            opened.setUp()
            assertEquals(setOf(tree), grants.writes)
            quiet()
            assertEquals(0, documents.created)

            visible.value = true
            val saved = settled(backups) { it.schedule?.lastSuccess != null }
            assertEquals(CopyOutcome.Saved, saved.schedule!!.latest)
            assertEquals(0L, saved.schedule!!.lastSuccess!!.epochMillis)
            assertEquals(day, saved.schedule!!.nextDue.epochMillis)
            repeat(3) {
                visible.value = false
                visible.value = true
                backups.foreground()
            }
            quiet()
            assertEquals(1, documents.created)

            visible.value = false
            now = 5 * day + 1
            quiet()
            assertEquals(1, documents.created)
            visible.value = true
            backups.foreground()
            backups.foreground()
            val caughtUp = settled(backups) { it.schedule?.lastSuccess?.epochMillis == now }
            assertEquals(now + day, caughtUp.schedule!!.nextDue.epochMillis)
            quiet()
            assertEquals(2, documents.created)
        } finally {
            opened.close()
        }
    }

    @Test
    fun hidingDuringACopyLetsItFinishAndTurningOffIgnoresItsLateResult() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            opened.setUp()
            val writing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            documents.onClose = {
                writing.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
            }
            visible.value = true
            withTimeout(10_000) { writing.await() }
            visible.value = false
            backups.turnOff()
            settled(backups) { it.working }
            release.countDown()
            val off = settled(backups) { !it.working }
            assertFalse(off.scheduled)
            assertNull(off.schedule)
            assertNull(off.problem)
            assertTrue(grants.writes.isEmpty())
            assertEquals(1, documents.bytes.size)
            quiet()
            assertFalse(backups.state.value.scheduled)

            documents.onClose = {}
            visible.value = true
            val again = open("$path-again")
            try {
                again.setUp()
                val copies = settled(again.backups) { it.schedule?.lastSuccess != null }
                assertEquals(0L, copies.schedule!!.lastSuccess!!.epochMillis)
            } finally {
                again.close()
            }
        } finally {
            opened.close()
        }
    }

    @Test
    fun cancelledAndOutdatedPicksChangeNothing() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            backups.chooseFolder()
            trees.answer(0, null)
            quiet()
            assertNull(backups.state.value.folder)

            backups.chooseFolder()
            withTimeout(10_000) { trees.asked.first { it.size == 2 } }
            backups.chooseFolder()
            trees.answer(2, tree)
            settled(backups) { it.folder == "backups" }
            trees.answer(1, "content://tree/other")
            quiet()
            assertEquals("backups", backups.state.value.folder)

            backups.findCopies()
            withTimeout(10_000) { trees.asked.first { it.size == 4 } }
            backups.dismissRecovery()
            trees.answer(3, tree)
            quiet()
            assertEquals(RecoveryState.Idle, backups.state.value.recovery)

            backups.chooseFolder()
            withTimeout(10_000) { trees.asked.first { it.size == 5 } }
            backups.turnOn(2, notes = false, searches = false, acknowledged = true)
            settled(backups) { it.schedule != null }
            backups.chooseFolder()
            backups.pause()
            backups.changeFolder()
            backups.backUpNow()
            quiet()
            assertEquals(5, trees.asked.value.size)
            assertFalse(backups.state.value.paused)
            assertEquals(0, documents.created)

            backups.turnOff()
            settled(backups) { !it.scheduled && !it.working }
            trees.answer(4, "content://tree/other")
            quiet()
            assertNull(backups.state.value.folder)
            backups.turnOn(2, notes = false, searches = false, acknowledged = true)
            assertEquals(ScheduleProblem.NoFolder, settled(backups) { it.problem != null }.problem)

            trees.failure = IOException()
            backups.chooseFolder()
            backups.findCopies()
            quiet()
            assertNull(backups.state.value.folder)
            assertEquals(RecoveryState.Idle, backups.state.value.recovery)
            trees.failure = null
            opened.choose()
        } finally {
            opened.close()
        }
    }

    @Test
    fun aFullFolderRefusesSetupAndOneThatCantBeListedIsNeverShownAsHavingRoom() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            repeat(capacity.maxFiles) { documents.unrelated["other-$it"] = "photo-$it.jpg" }
            backups.chooseFolder()
            trees.answer(0, tree)
            settled(backups) { it.manualCleanup == ManualCleanup.Blocked }
            backups.turnOn(2, notes = false, searches = false, acknowledged = true)
            assertEquals(ScheduleProblem.FolderUnusable, settled(backups) { it.problem != null }.problem)
            assertFalse(backups.state.value.scheduled)
            assertTrue(grants.writes.isEmpty())

            documents.unrelated.clear()
            documents.unlistable = true
            backups.chooseFolder()
            trees.answer(1, tree)
            settled(backups) { it.manualCleanup == ManualCleanup.Unknown && !it.working }
            documents.unlistable = false
            backups.chooseFolder()
            trees.answer(2, tree)
            settled(backups) { it.manualCleanup == ManualCleanup.Normal && !it.working }
        } finally {
            opened.close()
        }
    }

    @Test
    fun aCheckRefusedWhileHiddenIsMadeOnceAWindowIsShownAlsoWhenTheHidingWentUnheard() = libraryTest { path ->
        val shown = LaggingVisibility()
        val opened = open(path, shown = shown)
        val backups = opened.backups
        try {
            opened.setUp()
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            now += day
            shown.hold()
            visible.value = false
            backups.foreground()
            // The check is refused, since no window is shown, and the window is shown before the schedule hears it was hidden.
            withTimeout(10_000) { shown.readHidden.await() }
            visible.value = true
            shown.let()
            assertEquals(now, settled(backups) { it.schedule?.lastSuccess?.epochMillis == now }.schedule!!.lastSuccess!!.epochMillis)
        } finally {
            shown.let()
            opened.close()
        }
    }

    @Test
    fun theFolderLimitAndOlderCopiesStayApartFromTheLastSaveAndTheSameScheduleResumes() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            opened.setUp()
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            repeat(capacity.maxFiles - 1) {
                now += day
                backups.foreground()
                settled(backups) { it.schedule?.lastSuccess?.epochMillis == now }
            }
            val full = settled(backups) { it.manualCleanup == ManualCleanup.Blocked }
            assertEquals(true, full.schedule!!.beyondTarget)
            assertEquals(CopyOutcome.Saved, full.schedule!!.latest)
            assertEquals(now, full.schedule!!.lastSuccess!!.epochMillis)
            val lastSaved = now

            now += day
            backups.foreground()
            val blocked = settled(backups) { it.schedule?.latest == CopyOutcome.TooLarge }
            assertEquals(CopyLimit.FolderFiles, blocked.schedule!!.limit)
            assertEquals(lastSaved, blocked.schedule!!.lastSuccess!!.epochMillis)
            assertEquals(ManualCleanup.Blocked, blocked.manualCleanup)
            assertEquals(capacity.maxFiles, documents.created)

            visible.value = false
            synchronized(documents) { documents.bytes.keys.take(3).toList().forEach(documents.bytes::remove) }
            backups.foreground()
            val cleared = settled(backups) { it.manualCleanup == ManualCleanup.Normal }
            assertEquals(CopyOutcome.TooLarge, cleared.schedule!!.latest)
            assertEquals(CopyLimit.FolderFiles, cleared.schedule!!.limit)
            assertEquals(lastSaved, cleared.schedule!!.lastSuccess!!.epochMillis)
            assertEquals(capacity.maxFiles, documents.created)

            visible.value = true
            val resumed = settled(backups) { it.schedule?.lastSuccess?.epochMillis == now }
            assertNull(resumed.schedule!!.limit)
            assertEquals(CopyOutcome.Saved, resumed.schedule!!.latest)
            assertEquals(true, resumed.schedule!!.beyondTarget)
            assertEquals(capacity.maxFiles + 1, documents.created)
            val scan = checkNotNull(opened.library.backupTrees).journal.read()!!
            assertEquals((capacity.maxFiles + 1).toString(), scan.getProperty("number"))

            backups.keep(3)
            assertEquals(3, settled(backups) { it.schedule?.kept == 3 }.schedule!!.kept)
        } finally {
            opened.close()
        }
    }

    @Test
    fun anEncryptedSecretIsKeptBeforeTheScheduleAndRemovedOnlyAfterTurningOff() = libraryTest { path ->
        val journal = Path.of("$path.backup-tree")
        keys.failSave = true
        var opened = open(path)
        opened.choose()
        opened.backups.turnOn(2, notes = false, searches = false, acknowledged = false, encrypted = true)
        assertEquals(ScheduleProblem.SecretStoreFailed, settled(opened.backups) { it.problem != null }.problem)
        assertFalse(opened.backups.state.value.scheduled)
        assertTrue(keys.saved.isEmpty())
        assertTrue(grants.writes.isEmpty())
        assertNull(checkNotNull(opened.library.backupTrees).journal.read())

        keys.failSave = false
        keys.onSave = { assertNull(checkNotNull(opened.library.backupTrees).journal.read()) }
        opened.backups.turnOn(2, notes = false, searches = false, acknowledged = false, encrypted = true)
        val on = settled(opened.backups) { it.schedule != null && !it.working }
        assertNull(on.problem)
        assertTrue(on.schedule!!.encrypted)
        val shown = checkNotNull(on.recoverySecret).text
        val name = keys.saved.keys.single()
        assertEquals(shown, keys.saved.getValue(name))
        opened.backups.secretSaved()
        assertNull(settled(opened.backups) { it.recoverySecret == null }.recoverySecret)
        assertFalse(Files.readString(journal).contains(shown))
        visible.value = true
        settled(opened.backups) { it.schedule?.latest == CopyOutcome.Saved }
        opened.close()

        opened = open(path)
        try {
            val restarted = settled(opened.backups) { it.schedule != null }
            assertTrue(restarted.schedule!!.encrypted)
            now += day
            opened.backups.foreground()
            settled(opened.backups) { it.schedule?.lastSuccess?.epochMillis == now }
            assertEquals(2, documents.created)

            keys.failDelete = true
            keys.onDelete = { assertNull(checkNotNull(opened.library.backupTrees).journal.read()) }
            opened.backups.turnOff()
            val off = settled(opened.backups) { !it.scheduled && !it.working }
            assertNull(off.problem)
            assertEquals(setOf(name), keys.saved.keys)
            assertTrue(grants.writes.isEmpty())
        } finally {
            opened.close()
        }

        keys.failDelete = false
        opened = open(path)
        try {
            withTimeout(10_000) { while (keys.saved.isNotEmpty()) delay(10) }
        } finally {
            opened.close()
        }

        val fresh = open("$path-fresh")
        try {
            val asked = trees.asked.value.size
            fresh.backups.findCopies()
            trees.answer(asked, tree)
            val locked = settled(fresh.backups) { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            assertTrue(locked.schedules.isEmpty())
            assertEquals(mapOf(CopyFileProblem.Locked to 2), locked.unusable)
            fresh.backups.unlockCopies(RecoverySecret.generate().export())
            assertTrue(settled(fresh.backups) { (it.recovery as? RecoveryState.Found)?.wrongSecret == true }.recovery is RecoveryState.Found)
            fresh.backups.unlockCopies(" $shown ")
            val opened2 = settled(fresh.backups) { (it.recovery as? RecoveryState.Found)?.schedules?.isNotEmpty() == true }
            val copies = (opened2.recovery as RecoveryState.Found).schedules.single()
            assertEquals(2L, copies.newest.run)
            assertEquals(1L, copies.fallback?.run)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun recoveryFillsOnlyAnEmptyLibraryAndRefreshesItsListing() = libraryTest { path ->
        val source = open(path)
        try {
            source.library.openDatabase().write { it.importEdition(singleChapterEdition("Kept title", "private-1")) }
            source.setUp()
            visible.value = true
            settled(source.backups) { it.schedule?.latest == CopyOutcome.Saved }
        } finally {
            source.close()
        }
        visible.value = false

        val occupied = open("$path-occupied")
        try {
            occupied.library.openDatabase().write { it.importEdition(singleChapterEdition("Other title", "private-2")) }
            val asked = trees.asked.value.size
            occupied.backups.findCopies()
            trees.answer(asked, tree)
            val found = settled(occupied.backups) { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            occupied.backups.recover(found.schedules.single().newest)
            assertEquals(RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty), settled(occupied.backups) { it.recovery is RecoveryState.Refused }.recovery)
        } finally {
            occupied.close()
        }

        var answerLost = true
        val empty = open("$path-empty", afterRecovery = { if (answerLost) { answerLost = false; throw IOException() } })
        try {
            assertFalse(empty.backups.state.value.scheduled)
            val asked = trees.asked.value.size
            empty.backups.findCopies()
            trees.answer(asked, tree)
            val earlier = settled(empty.backups) { it.recovery is RecoveryState.Found }.recovery as RecoveryState.Found
            empty.backups.findCopies()
            trees.answer(asked + 1, tree)
            val found = settled(empty.backups) { it.recovery is RecoveryState.Found && it.recovery !== earlier }.recovery as RecoveryState.Found
            assertEquals(earlier.schedules, found.schedules)
            assertTrue(found.offer > earlier.offer)
            empty.backups.recover(earlier.schedules.single().newest)
            quiet()
            assertEquals(found, empty.backups.state.value.recovery)

            val copy = found.schedules.single()
            assertNull(copy.fallback)
            empty.backups.recover(copy.newest)
            settled(empty.backups) { it.recovery == RecoveryState.Recovered }
            assertFalse(answerLost)
            val listed = withTimeout(10_000) { empty.library.state.first { state -> state.editions.isNotEmpty() } }
            assertEquals(1, listed.editions.size)
            empty.backups.recover(copy.newest)
            quiet()
            assertEquals(RecoveryState.Recovered, empty.backups.state.value.recovery)
            assertFalse(empty.library.openDatabase().read { it.imports.isFresh() })
            assertFalse(empty.backups.state.value.scheduled)
            assertTrue(grants.reads.isEmpty())
        } finally {
            empty.close()
        }
    }

    @Test
    fun aCopyThatFinishedWhileHiddenIsShownOnceAWindowIsShownAgain() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            opened.setUp()
            val writing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            documents.onClose = {
                writing.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
            }
            visible.value = true
            withTimeout(10_000) { writing.await() }
            visible.value = false
            release.countDown()
            val operations = checkNotNull(opened.library.backupTrees).operations
            withTimeout(10_000) {
                while (synchronized(documents) { documents.bytes.values.all { it.isEmpty() } } || operations.isLocked) delay(10)
            }
            quiet()
            visible.value = true
            val shown = settled(backups) { it.schedule?.lastSuccess != null }
            assertEquals(CopyOutcome.Saved, shown.schedule!!.latest)
            assertEquals(1, documents.created)
        } finally {
            opened.close()
        }
    }

    @Test
    fun aDatabaseOpenFailureIsReportedWithoutCreatingACopy() = libraryTest { path ->
        Files.createDirectory(Path.of(path))
        val opened = open(path)
        try {
            opened.setUp()
            assertEquals(CopyOutcome.None, opened.backups.state.value.schedule?.latest)
            visible.value = true
            val failed = settled(opened.backups) { it.schedule?.latest == CopyOutcome.Failed }
            assertEquals(BackupNotice.Failed, failed.notice)
            assertNull(failed.schedule?.lastSuccess)
            assertFalse(failed.schedule!!.unfinished)
            assertEquals(0, documents.created)
        } finally {
            opened.close()
        }
    }

    @Test
    fun aCopyWaitingForTheFolderDoesNotStartOnceHidden() = queuedCopy(turnOff = false)

    @Test
    fun aCopyWaitingForTheFolderDoesNotStartOnceTurnedOff() = queuedCopy(turnOff = true)

    private fun queuedCopy(turnOff: Boolean) = libraryTest { path ->
        val gate = Mutex()
        val waiting = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val operations = object : Mutex by gate {
            override suspend fun lock(owner: Any?) {
                if (gate.isLocked) waiting.complete(Unit)
                gate.lock(owner)
            }

            override fun unlock(owner: Any?) {
                gate.unlock(owner)
                if (waiting.isCompleted) finished.complete(Unit)
            }
        }
        val opened = open(path, journal = TreeJournal(Path.of("$path.backup-tree")), operations = operations)
        val backups = opened.backups
        try {
            opened.setUp()
            gate.withLock {
                visible.value = true
                withTimeout(10_000) { waiting.await() }
                if (turnOff) {
                    backups.turnOff()
                    settled(backups) { it.working }
                } else {
                    visible.value = false
                }
            }
            withTimeout(10_000) { finished.await() }
            if (turnOff) {
                val off = settled(backups) { !it.working }
                assertFalse(off.scheduled)
                assertNull(off.problem)
                assertTrue(grants.writes.isEmpty())
            }
            assertEquals(0, documents.created)
        } finally {
            opened.close()
        }
    }

    @Test
    fun aSecretStaysKeptWhileSavingTheScheduleCantBeReadBack() = libraryTest { path ->
        val journal = BreakingJournal(Path.of("$path.backup-tree"))
        val removals = Path.of("$path.removals")
        var opened = open(path, journal = journal)
        try {
            opened.choose()
            journal.failures = 1
            opened.backups.turnOn(2, notes = false, searches = false, acknowledged = false, encrypted = true)
            val unknown = settled(opened.backups) { it.problem != null && !it.working }
            assertEquals(ScheduleProblem.SettingsFailed, unknown.problem)
            assertFalse(unknown.scheduled)
            val name = keys.saved.keys.single()
            assertEquals(keys.saved.getValue(name), checkNotNull(unknown.recoverySecret).text)
            assertTrue(Files.readString(removals).contains(name))

            journal.restore()
            opened.backups.foreground()
            val on = settled(opened.backups) { it.scheduled && it.schedule != null }
            assertNull(on.problem)
            assertTrue(on.schedule!!.encrypted)
            assertEquals(setOf(name), keys.saved.keys)

            journal.failures = 1
            opened.backups.turnOff()
            val failed = settled(opened.backups) { it.problem != null && !it.working }
            assertEquals(ScheduleProblem.SettingsFailed, failed.problem)
            assertTrue(failed.scheduled)
            assertEquals(setOf(name), keys.saved.keys)
            assertTrue(Files.readString(removals).contains(name))

            journal.restore()
            opened.backups.foreground()
            val off = settled(opened.backups) { !it.scheduled }
            assertNull(off.problem)
            assertNull(off.schedule)
            assertTrue(keys.saved.isEmpty())
            assertNull(checkNotNull(opened.library.backupTrees).journal.read())
        } finally {
            opened.close()
        }
    }

    @Test
    fun aTurnOffThatReadsAsOffBeforeItLastsKeepsTheSecretUntilItIsSavedAgain() = libraryTest { path ->
        val journal = BreakingJournal(Path.of("$path.backup-tree"))
        var opened = open(path, journal = journal)
        val name: String
        try {
            opened.setUp(encrypted = true)
            opened.backups.secretSaved()
            name = keys.saved.keys.single()
            journal.corrupts = false
            journal.failures = 2
            opened.backups.turnOff()
            val failed = settled(opened.backups) { it.problem != null && !it.working }
            assertEquals(ScheduleProblem.SettingsFailed, failed.problem)
            assertTrue(failed.scheduled)
            assertNull(journal.read())
            assertEquals(setOf(name), keys.saved.keys)
        } finally {
            opened.close()
        }

        journal.commits = false
        journal.failures = 1
        opened = open(path, journal = journal)
        try {
            assertEquals(ScheduleProblem.SettingsFailed, opened.backups.state.value.problem)
            assertEquals(setOf(name), keys.saved.keys)

            opened.backups.foreground()
            val off = settled(opened.backups) { it.problem == null }
            assertFalse(off.scheduled)
            assertTrue(keys.saved.isEmpty())
            assertTrue(grants.writes.isEmpty())
        } finally {
            opened.close()
        }
    }

    @Test
    fun recordsThatNameTheirSecretMalformedRemoveNoSecret() = libraryTest { path ->
        val records = Path.of("$path.backup-tree")
        var opened = open(path)
        opened.setUp(encrypted = true)
        opened.close()
        val name = keys.saved.keys.single()
        val saved = Properties().apply { Files.newInputStream(records).use(::load) }
        val deletions = CopyOnWriteArrayList<String>()
        keys.onDelete = { deletions.add(it) }
        val id = saved.getProperty("secretId")
        for ((encrypted, malformed) in listOf(true to id.dropLast(1), false to id, true to "", true to "abc", true to null)) {
            val edited = Properties().apply {
                putAll(saved)
                setProperty("encrypted", encrypted.toString())
                if (malformed == null) remove("secretId") else setProperty("secretId", malformed)
            }
            Files.newOutputStream(records).use { edited.store(it, null) }
            assertTrue(SecretRemovals(keys, Path.of("$path.removals")).record(name))
            opened = open(path)
            try {
                assertEquals(setOf(name), keys.saved.keys)
                opened.backups.turnOff()
                val result = settled(opened.backups) { !it.working && (!it.scheduled || it.problem != null) }
                assertTrue(deletions.isEmpty())
                assertEquals(setOf(name), keys.saved.keys)
                assertTrue(result.scheduled)
                assertEquals(ScheduleProblem.SettingsFailed, result.problem)
            } finally {
                opened.close()
            }
        }
    }

    @Test
    fun onlyTheOriginalFolderCanRestoreAccessToAnInterruptedCopy() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        val journal = TreeJournal(Path.of("$path.backup-tree"))
        try {
            opened.setUp(encrypted = true)
            visible.value = true
            settled(backups) { it.schedule?.lastSuccess != null }
            visible.value = false
            val secret = keys.saved.toMap()
            val pending = checkNotNull(opened.library.backupTrees).operations.withLock {
                val records = checkNotNull(journal.read())
                // Reopen the saved document as if verification had been interrupted.
                for ((field, saved) in mapOf("attempt" to "id", "time" to "time", "expected" to "digest", "document" to "owned")) {
                    records[field] = checkNotNull(records.remove("$saved.1"))
                }
                records.remove("success")
                journal.save(records)
                grants.reads.clear()
                grants.writes.clear()
                records
            }
            backups.turnOff()
            val blocked = settled(backups) { it.forgetUnfinished != null && !it.working }
            assertNull(blocked.problem)
            assertEquals(CopyOutcome.LostAccess, blocked.schedule?.latest)
            assertTrue(blocked.schedule!!.unfinished)
            assertTrue(blocked.needsFolderAccess)
            backups.keepChecking()
            settled(backups) { it.forgetUnfinished == null }
            backups.chooseFolder()
            trees.answer(1, "content://other/backups")
            settled(backups) { !it.working && it.problem == ScheduleProblem.RestoreAccessFailed }
            assertTrue(grants.writes.isEmpty())
            assertEquals(pending["attempt"], journal.read()?.get("attempt"))

            backups.chooseFolder()
            trees.answer(2, tree)
            settled(backups) { it.problem == null && !it.working }
            assertEquals(setOf(tree), grants.writes)
            assertEquals(pending["attempt"], journal.read()?.get("attempt"))
            visible.value = true
            val checked = settled(backups) { it.schedule?.unfinished == false }
            assertEquals(0L, checked.schedule?.lastSuccess?.epochMillis)
            assertEquals(pending["schedule"], journal.read()?.get("schedule"))
            assertEquals(secret, keys.saved)
            assertEquals(1, documents.created)
            backups.turnOff()
            settled(backups) { !it.scheduled }
            assertTrue(keys.saved.isEmpty())
        } finally {
            opened.close()
        }
    }

    @Test
    fun renewedAccessStartsTheWaitAfterAFailedCheckAfresh() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        val journal = TreeJournal(Path.of("$path.backup-tree"))
        try {
            opened.setUp()
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            opened.leaveRunOneUnfinished(path) {
                grants.reads.clear()
                grants.writes.clear()
            }
            now += day
            backups.foreground()
            val lost = settled(backups) { it.needsFolderAccess }
            assertEquals(now + FIRST_RETRY_MILLIS, lost.schedule!!.nextDue.epochMillis)
            assertEquals("1", journal.read()?.getProperty("failures"))
            synchronized(documents) { documents.bytes["1"] = byteArrayOf(1) }
            backups.chooseFolder()
            trees.answer(1, tree)
            val checked = settled(backups) { it.schedule?.latest == CopyOutcome.Interrupted }
            assertEquals(now + retryWait(1), checked.schedule!!.nextDue.epochMillis)
            assertEquals("1", journal.read()?.getProperty("failures"))
        } finally {
            opened.close()
        }
    }

    @Test
    fun aFolderWhoseStorageCantReportSpaceIsRefusedWhenChosenAndAtSetup() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            documents.supported = false
            opened.refusesTheUnsupportedFolder()
        } finally {
            opened.close()
        }
    }

    @Test
    fun aFolderWhoseStorageCantReportSpaceIsRefusedWhileAPreviewHoldsTheHeap() = libraryTest { path ->
        val opened = open(path)
        val busy = memory.reserve(1)
        try {
            documents.supported = false
            opened.refusesTheUnsupportedFolder()
        } finally {
            busy.release()
            opened.close()
        }
    }

    private suspend fun Opened.refusesTheUnsupportedFolder() {
        backups.chooseFolder()
        trees.answer(0, tree)
        val chosen = settled(backups) { it.folder == "backups" && !it.working }
        assertEquals(ScheduleProblem.FolderUnsupported, chosen.problem)
        assertEquals(ManualCleanup.Unknown, chosen.manualCleanup)
        val asked = documents.checks.value
        backups.turnOn(2, notes = false, searches = false, acknowledged = true)
        withTimeout(10_000) { documents.checks.first { it > asked } }
        val refused = settled(backups) { !it.working }
        assertEquals(ScheduleProblem.FolderUnsupported, refused.problem)
        assertFalse(refused.scheduled)
        assertTrue(grants.writes.isEmpty())
        assertNull(checkNotNull(library.backupTrees).journal.read())
        assertEquals(0, documents.created)
    }

    /**
     * Turns the saved copy of run 1 back into an attempt that was never checked, keeping the last success. [also] runs
     * under the same lock, so no copy or check sees one change without the other.
     */
    private suspend fun Opened.leaveRunOneUnfinished(path: String, also: () -> Unit = {}) =
        leaveRunOneUnfinished(TreeJournal(Path.of("$path.backup-tree")), checkNotNull(library.backupTrees).operations, also)

    private suspend fun leaveRunOneUnfinished(journal: TreeJournal, operations: Mutex = Mutex(), also: () -> Unit = {}) {
        operations.withLock {
            val records = checkNotNull(journal.read())
            for ((field, saved) in mapOf("attempt" to "id", "time" to "time", "expected" to "digest", "document" to "owned")) {
                records[field] = checkNotNull(records.remove("$saved.1"))
            }
            journal.save(records)
            also()
        }
    }

    @Test
    fun aFolderReadAsGoneKeepsItsUnfinishedCopyAndTheScheduleUntilTheCopyIsCheckedOrForgotten() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            opened.setUp(encrypted = true)
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            val secret = keys.saved.toMap()
            now += day
            // A provider on a mounted volume can answer a temporary I/O failure as a missing folder.
            documents.gone = true
            backups.foreground()
            val gone = settled(backups) { it.schedule?.latest == CopyOutcome.FolderGone }
            assertEquals(0L, gone.schedule!!.lastSuccess!!.epochMillis)
            assertEquals(BackupNotice.Failed, gone.notice)
            assertEquals(day + FIRST_RETRY_MILLIS, gone.schedule!!.nextDue.epochMillis)
            visible.value = false
            opened.leaveRunOneUnfinished(path)
            backups.turnOff()
            val refused = settled(backups) { it.forgetUnfinished != null && !it.working }
            assertTrue(refused.scheduled)
            assertEquals(CopyOutcome.FolderGone, refused.schedule?.latest)
            assertTrue(refused.schedule!!.unfinished)
            assertEquals(secret, keys.saved)
            assertEquals(setOf("1"), documents.bytes.keys)

            documents.gone = false
            backups.turnOff()
            val off = settled(backups) { !it.scheduled && !it.working }
            assertNull(off.problem)
            assertTrue(keys.saved.isEmpty())
            assertTrue(grants.writes.isEmpty())
            assertEquals(1, documents.created)
            assertEquals(setOf("1"), documents.bytes.keys)
        } finally {
            opened.close()
        }
    }

    @Test
    fun aKeyReadAsLostIsToldApartFromOneThatCantBeReadYetAndKeepsItsUnfinishedCopy() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            opened.setUp(encrypted = true)
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            val secret = keys.saved.toMap()
            now += day
            keys.failLoad = true
            backups.foreground()
            val locked = settled(backups) { it.schedule?.latest == CopyOutcome.KeyUnavailable }
            assertEquals(0L, locked.schedule!!.lastSuccess!!.epochMillis)
            keys.failLoad = false
            keys.saved.clear()
            now = locked.schedule!!.nextDue.epochMillis
            backups.foreground()
            val lost = settled(backups) { it.schedule?.latest == CopyOutcome.KeyLost }
            assertEquals(0L, lost.schedule!!.lastSuccess!!.epochMillis)
            assertEquals(BackupNotice.Failed, lost.notice)
            assertEquals(1, documents.created)
            visible.value = false
            opened.leaveRunOneUnfinished(path)
            backups.turnOff()
            val refused = settled(backups) { it.forgetUnfinished != null && !it.working }
            assertTrue(refused.scheduled)
            assertEquals(CopyOutcome.KeyLost, refused.schedule?.latest)
            assertTrue(refused.schedule!!.unfinished)
            assertEquals(setOf("1"), documents.bytes.keys)

            // A store that answered without the key but still holds it lets the copy be checked.
            keys.saved.putAll(secret)
            backups.turnOff()
            val off = settled(backups) { !it.scheduled && !it.working }
            assertNull(off.problem)
            assertTrue(keys.saved.isEmpty())
            assertEquals(setOf("1"), documents.bytes.keys)
        } finally {
            opened.close()
        }
    }

    /** Makes the unfinished copy of run 1 fail its check in one of the ways [turnOff][TreeScheduledBackups.turnOff] can meet. */
    private enum class Failing(val outcome: CopyOutcome) {
        Access(CopyOutcome.LostAccess),
        Folder(CopyOutcome.FolderGone),
        Key(CopyOutcome.KeyLost),
        Store(CopyOutcome.KeyUnavailable),
        Listing(CopyOutcome.Failed),
    }

    private fun Failing.fail(on: Boolean) {
        when (this) {
            Failing.Access -> if (on) {
                grants.reads.clear()
                grants.writes.clear()
            }
            Failing.Folder -> documents.gone = on
            Failing.Key -> if (on) keys.saved.clear()
            Failing.Store -> keys.failLoad = on
            Failing.Listing -> documents.unlistable = on
        }
    }

    @Test
    fun turningOffAsksBeforeItForgetsAnUnfinishedCopyWhateverItsCheckMeets() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        val journal = TreeJournal(Path.of("$path.backup-tree"))
        try {
            for (failing in Failing.entries) {
                opened.setUp(encrypted = true)
                visible.value = true
                settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
                visible.value = false
                val document = synchronized(documents) { documents.bytes.keys.last() }
                opened.leaveRunOneUnfinished(path) { failing.fail(on = true) }
                backups.turnOff()
                val asked = settled(backups) { it.forgetUnfinished != null && !it.working }
                assertEquals(failing.outcome, asked.schedule?.latest, "$failing")
                assertTrue(asked.scheduled)
                assertNull(asked.problem)
                val copy = asked.forgetUnfinished!!
                assertTrue(copy.encrypted)

                backups.forgetUnfinished(copy)
                val off = settled(backups) { !it.scheduled && !it.working }
                assertNull(off.problem)
                assertNull(off.forgetUnfinished)
                assertNull(journal.read())
                assertTrue(keys.saved.isEmpty())
                assertTrue(grants.writes.isEmpty())
                assertTrue(document in synchronized(documents) { documents.bytes.keys })
                failing.fail(on = false)
            }
            assertEquals(Failing.entries.size, documents.created)
        } finally {
            opened.close()
        }
    }

    /** The schedule's records at [path], as the library keeps them, with each save they return from in [saved]. */
    private class WatchedJournal(path: Path) : TreeJournal(path) {
        val saved = MutableStateFlow<Properties?>(null)

        override fun save(settings: Properties) {
            super.save(settings)
            saved.value = settings.clone() as Properties
        }
    }

    @Test
    fun aVerifiedCopyLeftWithItsCleanupReadsAsSavedOnceTheKeyCantBeRead() = libraryTest { path ->
        val journal = WatchedJournal(Path.of("$path.backup-tree"))
        val operations = Mutex()
        val opened = open(path, journal = journal, operations = operations)
        val backups = opened.backups
        try {
            opened.setUp(encrypted = true)
            visible.value = true
            val saved = settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            visible.value = false
            // Records as an earlier version left them when the app stopped after a verified copy, before its cleanup.
            operations.withLock { journal.save(checkNotNull(journal.read()).apply { setProperty("pruning", Uuid.random().toString()) }) }
            keys.failLoad = true
            now += day / 2
            visible.value = true
            val cleared = withTimeoutOrNull(10_000) { journal.saved.first { it != null && !it.containsKey("pruning") } }
                ?: throw AssertionError("Still ${journal.read()}")
            assertEquals(CopyResult.Saved.name, cleared.getProperty("result"))
            // A change of the target reads the records and lists the folder again after the check.
            backups.keep(3)
            val checked = settled(backups) { it.schedule?.kept == 3 && !it.working }
            assertEquals(CopyOutcome.Saved, checked.schedule?.latest)
            assertEquals(saved.schedule?.lastSuccess, checked.schedule?.lastSuccess)
            assertEquals(false, checked.schedule?.unfinished)
            assertNull(checked.notice)
            assertNull(checked.problem)

            backups.turnOff()
            val off = settled(backups) { !it.scheduled && !it.working }
            assertNull(off.forgetUnfinished)
            assertNull(off.problem)
            assertNull(journal.read())
            assertEquals(setOf("1"), synchronized(documents) { documents.bytes.keys })
        } finally {
            opened.close()
        }
    }

    @Test
    fun anAnswerForAnEarlierAttemptOrScheduleForgetsNothing() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        val journal = TreeJournal(Path.of("$path.backup-tree"))
        val operations = checkNotNull(opened.library.backupTrees).operations
        try {
            opened.setUp(encrypted = true)
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            visible.value = false
            val secret = keys.saved.toMap()
            opened.leaveRunOneUnfinished(path) { documents.gone = true }
            backups.turnOff()
            val first = settled(backups) { it.forgetUnfinished != null && !it.working }.forgetUnfinished!!

            // A newer attempt replaces the one the question named before the answer arrives.
            val newer = operations.withLock {
                checkNotNull(journal.read()).apply { setProperty("attempt", Uuid.random().toString()) }.also(journal::save)
            }
            backups.forgetUnfinished(first)
            val refused = settled(backups) { it.problem == ScheduleProblem.UnfinishedCopyChanged && !it.working }
            assertTrue(refused.scheduled)
            assertNull(refused.forgetUnfinished)
            assertEquals(newer.getProperty("attempt"), journal.read()?.getProperty("attempt"))
            assertEquals(secret, keys.saved)

            backups.turnOff()
            val second = settled(backups) { it.forgetUnfinished != null && !it.working }.forgetUnfinished!!
            // Another schedule replaces this one, with an unfinished attempt of the same id.
            operations.withLock {
                journal.save(checkNotNull(journal.read()).apply { setProperty("schedule", Uuid.random().toString()) })
            }
            backups.forgetUnfinished(second)
            settled(backups) { it.problem == ScheduleProblem.UnfinishedCopyChanged && !it.working }
            assertEquals(newer.getProperty("attempt"), journal.read()?.getProperty("attempt"))
            assertTrue(journal.read()?.getProperty("schedule") != newer.getProperty("schedule"))
            assertEquals(secret, keys.saved)
            assertEquals(setOf("1"), synchronized(documents) { documents.bytes.keys })
        } finally {
            opened.close()
        }
    }

    @Test
    fun anAnswerWhileACopyIsCheckedIsRefusedAndTheCheckDecides() = libraryTest { path ->
        val opened = open(path)
        val backups = opened.backups
        try {
            opened.setUp()
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            visible.value = false
            opened.leaveRunOneUnfinished(path) { documents.gone = true }
            backups.turnOff()
            val copy = settled(backups) { it.forgetUnfinished != null && !it.working }.forgetUnfinished!!

            val reading = CompletableDeferred<Unit>()
            val release = Gate("the check's read")
            documents.onRead = {
                reading.complete(Unit)
                release.pass(10.seconds)
            }
            documents.gone = false
            visible.value = true
            try {
                withTimeout(10_000) { reading.await() }
                backups.forgetUnfinished(copy)
                val refused = settled(backups) { it.problem == ScheduleProblem.CopyUnfinished && !it.working }
                assertTrue(refused.scheduled)
                assertEquals(copy, refused.forgetUnfinished)
            } finally {
                documents.onRead = {}
                release.release()
            }
            release.open()
            val checked = settled(backups) { it.schedule?.unfinished == false }
            assertNull(checked.forgetUnfinished)
            assertNull(checked.problem)
            assertTrue(checked.scheduled)
            assertEquals(CopyOutcome.Interrupted, checked.schedule?.latest)
        } finally {
            opened.close()
        }
    }

    @Test
    fun forgettingAnUnfinishedCopyRemovesTheSecretOnlyOnceTheScheduleIsSavedAsOff() = libraryTest { path ->
        val journal = BreakingJournal(Path.of("$path.backup-tree")).apply { commits = false }
        val operations = Mutex()
        val opened = open(path, journal = journal, operations = operations)
        val backups = opened.backups
        try {
            opened.setUp(encrypted = true)
            visible.value = true
            settled(backups) { it.schedule?.latest == CopyOutcome.Saved }
            visible.value = false
            leaveRunOneUnfinished(journal, operations) { documents.gone = true }
            backups.turnOff()
            val copy = settled(backups) { it.forgetUnfinished != null && !it.working }.forgetUnfinished!!
            val recordsAtRemoval = CopyOnWriteArrayList<Properties?>()
            keys.onDelete = { recordsAtRemoval += journal.read() ?: Properties() }
            // The first save of the off records fails without lasting. Only the save after it lets the secret go.
            journal.failures = 1
            backups.forgetUnfinished(copy)
            settled(backups) { !it.scheduled && !it.working }
            assertEquals(0, journal.failures)
            assertEquals(listOf(Properties()), recordsAtRemoval.toList())
            assertTrue(keys.saved.isEmpty())
        } finally {
            opened.close()
        }
    }

    @Test
    fun theTimerKeepsRunningAfterAFailedTurnOff() = libraryTest { path ->
        val records = Path.of("$path.backup-tree")
        val journal = BreakingJournal(records)
        val opened = open(path, journal = journal)
        val backups = opened.backups
        try {
            opened.setUp()
            visible.value = true
            settled(backups) { it.schedule?.lastSuccess != null }

            journal.commits = false
            journal.failures = 2
            backups.turnOff()
            val failed = settled(backups) { it.problem != null && !it.working }
            assertEquals(ScheduleProblem.SettingsFailed, failed.problem)
            assertTrue(failed.scheduled)
            now += day
            backups.foreground()
            assertEquals(ScheduleProblem.SettingsFailed, settled(backups) { it.schedule?.lastSuccess?.epochMillis == now }.problem)
            backups.keep(2)
            settled(backups) { it.problem == null }

            assertEquals(2, documents.created)
        } finally {
            opened.close()
        }
    }

    @Test
    fun aForegroundWakeDuringAFailedTimerReadIsKept() = libraryTest { path ->
        val failedRead = CompletableDeferred<Unit>()
        val resumeTimer = CompletableDeferred<Unit>()
        val opened = open(path, beforeAwaitingForeground = {
            failedRead.complete(Unit)
            resumeTimer.await()
        })
        val backups = opened.backups
        val records = Path.of("$path.backup-tree")
        try {
            opened.setUp()
            val saved = Properties().apply { Files.newInputStream(records).use(::load) }
            Files.writeString(records, "broken=true\n")
            visible.value = true
            withTimeout(10_000) { failedRead.await() }
            assertEquals(ScheduleProblem.SettingsUnreadable, backups.state.value.problem)

            // Only foreground's refresh can read this change while the timer is held, after sending its wake.
            saved.setProperty("keep", "3")
            Files.newOutputStream(records).use { saved.store(it, null) }
            backups.foreground()
            assertNull(settled(backups) { it.schedule?.kept == 3 }.problem)
            assertEquals(0, documents.created)
            resumeTimer.complete(Unit)
            settled(backups) { it.schedule?.lastSuccess?.epochMillis == now }
            assertEquals(1, documents.created)
        } finally {
            resumeTimer.complete(Unit)
            opened.close()
        }
    }

    @Test
    fun recordsThatCantBeReadAreReadAgainWhenAWindowIsShown() = libraryTest { path ->
        val records = Path.of("$path.backup-tree")
        var opened = open(path)
        opened.setUp()
        opened.close()
        val saved = Files.readString(records)
        Files.writeString(records, "broken=true\n")

        opened = open(path)
        try {
            val unknown = opened.backups.state.value
            assertEquals(ScheduleProblem.SettingsFailed, unknown.problem)
            assertFalse(unknown.scheduled)
            opened.backups.turnOn(2, notes = false, searches = false, acknowledged = true)
            quiet()
            assertEquals(ScheduleProblem.SettingsFailed, opened.backups.state.value.problem)
            assertFalse(opened.backups.state.value.scheduled)

            Files.writeString(records, saved)
            visible.value = true
            val copied = settled(opened.backups) { it.schedule?.lastSuccess != null }
            assertNull(copied.problem)
            assertEquals(1, documents.created)
        } finally {
            opened.close()
        }
    }
}
