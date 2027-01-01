package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.SnapshotTooLargeException
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Asks the person for a folder on this device, owned by the window that asked. Null when they cancel. */
fun interface BackupFolderPicker {
    suspend fun pickFolder(): Path?
}

/**
 * Daily copies of the desktop [library] to a folder the person chooses, while the app is open, and recovery of an
 * empty library from a folder of copies. The chosen folder and the schedule's records are kept in [data], apart from
 * the temporary copies a backup preview makes. A copy reserves its heap from the [restores]' budget, so a copy and a
 * preview never hold the same heap. The recovery secret of an encrypted schedule is kept only in the device's
 * [SecretStore].
 *
 * Copies are limited to [DESKTOP_COPY_CAPACITY]. A larger library is refused before anything is written, and so is a
 * copy while the folder's disk has too little free space or its free space can't be read.
 */
class DesktopScheduledBackups internal constructor(
    private val library: LibraryController,
    data: Path,
    private val memory: ResourceBudget,
    private val scope: CoroutineScope,
    private val folders: BackupFolderPicker,
    private val capacity: CopyCapacity = DESKTOP_COPY_CAPACITY,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val space: (Path) -> Long? = ::copySpace,
    private val format: (Long) -> String = ::localTime,
    private val retryAfter: Long = FAILED_COPY_RETRY_MILLIS,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val keys: SecretStore = platformSecretStore(data),
    openSettingsLock: (Path) -> FileChannel = ::openLockFile,
    private val openSettings: (Path) -> InputStream = { Files.newInputStream(it) },
) : ScheduledBackups {
    constructor(library: LibraryController, data: Path, restores: DesktopRestores, scope: CoroutineScope, folders: BackupFolderPicker) :
        this(library, data, restores.memory, scope, folders)

    override val rowLimit = capacity.limits.snapshot.rows

    private val data = data.toAbsolutePath().normalize()
    private val settings = this.data.resolve("scheduled-backups.properties")
    private val schedules = this.data.resolve("schedules")

    /** Names a secret's schedule stops using are recorded first, so that a removal that fails is tried again later. */
    private val removals = SecretRemovals(keys, this.data.resolve("secret-removals.txt"))

    /** Held while the settings, the record of removals and the store change together, by every window and process. */
    private val lock = ScheduleLock(this.data.resolve("scheduled-backups.lock"))

    /** Held while the settings are read, replaced or deleted, by every window and process, whether or not they hold [lock]. */
    private val settingsFile = SettingsFileLock(this.data.resolve("scheduled-backups-settings.lock"), openSettingsLock)

    /** Where every schedule and recovery stages its private files, apart from the schedules' records. */
    private val staging = this.data.resolve("staging")

    /** A paused schedule has no [loop], so it makes no copies. It has [aging] instead, which shows when its last copy gets old. */
    private class Active(val folder: Path, val state: Path, val schedule: DesktopSchedule, val loop: Job?, val aging: Job?) {
        val paused get() = loop == null
        val id get() = state.fileName.toString()
    }

    private class Settings(val folder: Path, val id: String, val paused: Boolean)

    /** A result [outcome] reported while the last copy saved, as far as this window knew, was the one at [after]. */
    private class Reported(val outcome: CopyOutcome, val after: Long?)
    private class Scan(val schedule: DesktopSchedule, val copies: CopyScan, val folder: Path)

    private val mutableState = MutableStateFlow(ScheduleState())
    override val state: StateFlow<ScheduleState> = mutableState.asStateFlow()

    /** Serializes setup, changes, pausing, moving, turning off and closing. */
    private val changes = Mutex()

    private val refreshing = Mutex()

    /** Serializes looking for copies and recovering one. */
    private val recoveries = Mutex()

    @Volatile private var active: Active? = null
    @Volatile private var closed = false
    private var chosen: Path? = null
    private var scan: Scan? = null

    /**
     * The latest result reported while open, which stays shown when the schedule's records could not save it, until the
     * records hold a copy saved after it, as another window may have made.
     */
    @Volatile private var reported: Reported? = null

    /** One attempt per copy, so that a retry after an unknown commit finds its receipt. */
    private val attempts = HashMap<String, String>()
    private val work = mutableListOf<Job>()

    init {
        background {
            changes.withLock {
                try {
                    load()
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    mutableState.update { it.copy(problem = ScheduleProblem.SettingsFailed) }
                } finally {
                    mutableState.update { it.copy(loaded = true) }
                }
            }
        }
    }

    private fun background(block: suspend CoroutineScope.() -> Unit) {
        synchronized(work) {
            if (closed) return
            work.removeAll { it.isCompleted }
            work.add(scope.launch(block = block))
        }
    }

    private suspend fun load() {
        val encryption = withContext(Dispatchers.IO) { runCatching { keys.available }.getOrDefault(false) }
        mutableState.update { it.copy(encryptionAvailable = encryption) }
        retryRemovals()
        val stored = withContext(Dispatchers.IO) { readSettings() } ?: return
        start(stored.folder, schedules.resolve(stored.id), stored.paused)
    }

    /** A schedule's secret is kept in [keys] under the name of its records' directory. */
    private fun schedule(
        state: Path,
        folder: Path,
        owned: () -> Boolean = { true },
        selected: () -> Boolean = owned,
        secret: suspend () -> RecoverySecret? = storedSecret(state.fileName.toString()),
    ) = DesktopSchedule(state, folder, memory, capacity, now, secret, space, retryAfter, owned, selected, staging)

    /**
     * Never removes the secret of the schedule the saved settings or this window run, and skips settings it can't read.
     * Skips at once while another window holds the lock, which may be waiting on the store.
     */
    private suspend fun retryRemovals() {
        lock.tryHolding {
            withContext(Dispatchers.IO) {
                val inUse = try {
                    setOfNotNull(readSettings()?.id, active?.id)
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    return@withContext
                }
                removals.retry(inUse)
            }
        }
    }

    private fun storedSecret(name: String): suspend () -> RecoverySecret? = { withContext(Dispatchers.IO) { keys.loadOrNull(name) } }

    /**
     * Whether the saved settings still name the schedule kept in [state], and unless [whilePaused], that it isn't paused.
     * Another window may have paused, moved or turned it off. False when the settings can't be read, after calling
     * [onReadFailure].
     */
    private fun running(state: Path, whilePaused: Boolean = false, onReadFailure: () -> Unit = {}): Boolean = try {
        readSettings()?.let { it.id == state.fileName.toString() && (whilePaused || !it.paused) } == true
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        onReadFailure()
        false
    }

    private suspend fun start(folder: Path, state: Path, paused: Boolean) {
        if (closed) return
        val schedule = schedule(state, folder, owned = { running(state) }, selected = { running(state, whilePaused = true) })
        val database = library.openDatabase()
        val started = Job()
        val loop = if (paused) null else scope.launch {
            started.join()
            schedule.runWhileOpen(database) { show(schedule, it) }
        }
        val aging = if (!paused) null else scope.launch {
            started.join()
            age(schedule)
        }
        active = Active(folder, state, schedule, loop, aging)
        mutableState.update { it.copy(folder = folder.toString(), scheduled = true, paused = paused) }
        try {
            refresh()
        } finally {
            started.complete()
        }
    }

    /** Shows a result of [schedule] while it is the active one. Called before another run can start, so later results win. */
    private fun show(schedule: DesktopSchedule, result: CopyResult) {
        if (active?.schedule !== schedule) return
        val outcome = outcomeOf(result)
        reported = Reported(outcome, mutableState.value.schedule?.lastSuccess?.epochMillis)
        mutableState.update { state -> state.copy(schedule = state.schedule?.copy(latest = outcome)).noticed(state) }
        background { refresh() }
    }

    /**
     * Reads the records again once the last copy saved gets old, since a paused [schedule] reports no result that would
     * show the notice. A newer copy moves the wait. Makes no copy.
     */
    private suspend fun age(schedule: DesktopSchedule) {
        mutableState.map { it.schedule?.lastSuccess?.epochMillis }.distinctUntilChanged().collectLatest { last ->
            if (last == null) return@collectLatest
            val old = backupGetsOldAt(last)
            while (true) {
                val left = old - now()
                if (left <= 0) break
                sleep(left)
            }
            if (active?.schedule === schedule) refresh()
        }
    }

    /** Each refresh reads the records after the one before it, so an older reading never replaces a newer one. */
    private suspend fun refresh() = refreshing.withLock {
        val current = active ?: return@withLock
        val status = try {
            current.schedule.status()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }
        mutableState.update { state ->
            if (active !== current) return@update state
            if (status == null) {
                state.copy(schedule = state.schedule?.copy(latest = reported?.outcome ?: CopyOutcome.Failed), problem = ScheduleProblem.SettingsFailed)
                    .noticed(state)
            } else {
                state.copy(schedule = describe(status)).noticed(state)
            }
        }
    }

    /** The notice for the schedule as shown now, after the one shown [before]. None without a schedule. */
    private fun ScheduleState.noticed(before: ScheduleState) = copy(notice = if (scheduled) backupNotice(schedule, now(), before) else null)

    private fun describe(status: DailyStatus) = DailySchedule(
        kept = status.retention,
        notes = status.selection.notes,
        searches = status.selection.searches,
        nextDue = moment(status.nextDue),
        lastSuccess = status.lastSuccess?.let(::moment),
        latest = reported?.takeIf { it.after == status.lastSuccess }?.outcome ?: outcomeOf(status.result),
        unfinished = status.unfinished,
        encrypted = status.encrypted,
    )

    private fun moment(epochMillis: Long) = Moment(epochMillis, format(epochMillis))

    private fun refuse(problem: ScheduleProblem) = mutableState.update { it.copy(problem = problem, working = false) }

    override fun chooseFolder() = background {
        changes.withLock {
            if (closed || active != null) return@background
            val folder = folders.pickFolder()?.toAbsolutePath()?.normalize() ?: return@background
            chosen = folder
            mutableState.update { it.copy(folder = folder.toString(), problem = null) }
        }
    }

    override fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean, encrypted: Boolean) = background {
        changes.withLock {
            if (closed || active != null) return@background
            if (!acknowledged && !encrypted) return@background refuse(ScheduleProblem.NeedsAcknowledgement)
            if (kept !in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES) return@background refuse(ScheduleProblem.KeptOutOfRange)
            val folder = chosen ?: return@background refuse(ScheduleProblem.NoFolder)
            if (!withContext(Dispatchers.IO) { usable(folder) }) return@background refuse(ScheduleProblem.FolderUnusable)
            mutableState.update { it.copy(working = true, problem = null) }
            retryRemovals()
            val id = Uuid.random().toString()
            val state = schedules.resolve(id)
            val secret = if (encrypted) RecoverySecret.generate() else null
            try {
                if (secret != null && !withContext(Dispatchers.IO) { runCatching { keys.available }.getOrDefault(false) }) {
                    return@background refuse(ScheduleProblem.SecretStoreFailed)
                }
                val options = DailyOptions(kept, encrypted = encrypted, selection = BackupSelection(notes, searches))
                // Choosing encryption and setting up is the consent an encrypted schedule needs; it has no warning to confirm.
                // The new records are unused until the settings name them, so they are written before the lock is taken.
                schedule(state, folder, secret = { secret }).confirm(options, now(), acknowledged = acknowledged || encrypted)
                val problem = lock.holding { withContext(Dispatchers.IO) { setUp(folder, id, secret) } }
                if (problem != null) {
                    if (problem == ScheduleProblem.ChangedElsewhere) load()
                    return@background refuse(problem)
                }
                reported = null
                secret?.let { shown -> mutableState.update { it.copy(recoverySecret = RecoverySecretText(shown.export())) } }
                start(folder, state, paused = false)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return@background refuse(ScheduleProblem.SettingsFailed)
            }
            chosen = null
            mutableState.update { it.copy(working = false) }
        }
    }

    /**
     * Saves the settings of a new schedule under [id], with its [secret] recorded, kept and read back first. Called
     * holding the lock, so another window's retry can't remove the secret before the settings name it. Refuses when
     * another window set up a schedule first.
     */
    private fun setUp(folder: Path, id: String, secret: RecoverySecret?): ScheduleProblem? {
        // Settings that don't parse name no schedule, so they are replaced. Settings or a lock that can't be read may name one.
        val saved = settingsFile.holding {
            try {
                settingsInFile()
            } catch (_: MalformedSettings) {
                null
            }
        }
        if (saved != null) return ScheduleProblem.ChangedElsewhere
        if (secret != null) {
            if (!removals.record(id)) return ScheduleProblem.SettingsFailed
            if (!keys.keep(id, secret, removals::remove)) return ScheduleProblem.SecretStoreFailed
        }
        try {
            saveSettings(Settings(folder, id, paused = false))
        } catch (failure: Throwable) {
            if (secret != null) removals.remove(id)
            throw failure
        }
        if (secret != null) removals.drop(id)
        return null
    }

    override fun keep(kept: Int) = background {
        changes.withLock {
            val current = active ?: return@background
            if (kept !in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES) return@background refuse(ScheduleProblem.KeptOutOfRange)
            try {
                current.schedule.retain(kept)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return@background refuse(ScheduleProblem.SettingsFailed)
            }
            mutableState.update { it.copy(problem = null) }
            refresh()
        }
    }

    override fun turnOff() = background {
        changes.withLock {
            val current = active ?: return@background
            mutableState.update { it.copy(working = true, problem = null) }
            retryRemovals()
            stop(current)
            // A schedule whose records can't be read may be encrypted, so its secret is removed too.
            val encrypted = mutableState.value.schedule?.encrypted != false
            val problem = try {
                if (checkUnfinished(current)) {
                    ScheduleProblem.CopyUnfinished
                } else {
                    lock.holding {
                        withContext(Dispatchers.IO) {
                            if (readSettings()?.id != current.id) return@withContext ScheduleProblem.ChangedElsewhere
                            // The settings still name the schedule until they are deleted, so a recorded name keeps its secret till then.
                            if (encrypted && !removals.record(current.id)) return@withContext ScheduleProblem.SettingsFailed
                            settingsFile.holding { Files.deleteIfExists(settings) }
                            if (encrypted) removals.remove(current.id)
                            null
                        }
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                ScheduleProblem.SettingsFailed
            }
            if (problem == ScheduleProblem.ChangedElsewhere) return@background showChanged(current)
            if (problem != null) {
                startAgain(current)
                return@background refuse(problem)
            }
            reported = null
            mutableState.update {
                it.copy(folder = null, scheduled = false, paused = false, schedule = null, working = false, problem = null, notice = null)
            }
        }
    }

    /**
     * Checks an attempt left unfinished, once the schedule has stopped, so that no partial file outlives the schedule.
     * True while one is still unfinished. Damaged records hold nothing more to check. Records that can't be read may
     * still hold an attempt, so that failure is thrown and the schedule stays on.
     */
    private suspend fun checkUnfinished(current: Active): Boolean {
        val checking = schedule(current.state, current.folder)
        val unfinished = try {
            checking.status()?.unfinished == true
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is IOException || failure is SecurityException) throw failure
            false
        }
        if (!unfinished) return false
        checking.onForeground(library.openDatabase())
        return checking.status()?.unfinished == true
    }

    private suspend fun stop(current: Active) {
        active = null
        current.aging?.cancelAndJoin()
        current.schedule.close()
        current.loop?.join()
    }

    override fun pause() = background {
        changes.withLock {
            val current = active?.takeUnless { it.paused } ?: return@background
            restart(current, paused = true)
        }
    }

    override fun resume() = background {
        changes.withLock {
            val current = active?.takeIf { it.paused } ?: return@background
            restart(current, paused = false)
        }
    }

    /** Saves whether the schedule is paused before it changes, so that a failed save leaves the schedule as it was. */
    private suspend fun restart(current: Active, paused: Boolean) {
        mutableState.update { it.copy(working = true, problem = null) }
        try {
            val changed = lock.holding {
                withContext(Dispatchers.IO) {
                    changedElsewhere(current).also { if (!it) saveSettings(Settings(current.folder, current.id, paused)) }
                }
            }
            if (changed) return showChanged(current)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return refuse(ScheduleProblem.SettingsFailed)
        }
        stop(current)
        startAgain(current, paused)
        mutableState.update { it.copy(working = false) }
    }

    /** Whether another window saved settings other than [current]'s, as when it paused, resumed, moved or turned off the schedule. */
    private fun changedElsewhere(current: Active) = readSettings()?.let { it.id != current.id || it.paused != current.paused } ?: true

    /** Stops [current] and shows the schedule as the saved settings hold it, since another window changed them first. */
    private suspend fun showChanged(current: Active) {
        stop(current)
        reported = null
        mutableState.update { it.copy(folder = null, scheduled = false, paused = false, schedule = null, notice = null) }
        try {
            load()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return refuse(ScheduleProblem.SettingsFailed)
        }
        refuse(ScheduleProblem.ChangedElsewhere)
    }

    /**
     * Starts [current]'s schedule again after it stopped. A result reached while it stopped was saved in its records but
     * not shown, so the records say how the latest copy ended.
     */
    private suspend fun startAgain(current: Active, paused: Boolean = current.paused) {
        reported = null
        start(current.folder, current.state, paused)
    }

    /**
     * Moves the schedule to a new folder with new records that continue its settings and run numbers but own no copy, so
     * that it never deletes a file already in either folder. The current schedule keeps running until the new folder has
     * been checked, and runs on as it was when the move fails.
     */
    override fun changeFolder() = background {
        changes.withLock {
            val current = active?.takeUnless { closed } ?: return@background
            val folder = folders.pickFolder()?.toAbsolutePath()?.normalize() ?: return@background
            if (closed) return@background
            suspend fun refusal() = withContext(Dispatchers.IO) {
                when {
                    same(folder, current.folder) -> ScheduleProblem.SameFolder
                    !usable(folder) -> ScheduleProblem.FolderUnusable
                    else -> null
                }
            }
            refusal()?.let { return@background refuse(it) }
            mutableState.update { it.copy(working = true, problem = null) }
            retryRemovals()
            stop(current)
            val id = Uuid.random().toString()
            val state = schedules.resolve(id)
            val encrypted = mutableState.value.schedule?.encrypted == true
            var changed = false
            var saved = false
            val problem = try {
                when {
                    checkUnfinished(current) -> ScheduleProblem.CopyUnfinished
                    // Waiting for a running copy, or checking an unfinished one, can outlast the folder's first check.
                    else -> refusal() ?: run {
                        if (closed) return@background
                        // The new records are unused until the settings name them, so they are written before the lock is
                        // taken, and continuing them never waits on another window's copy while holding it.
                        schedule(state, folder).continueFrom(schedule(current.state, current.folder))
                        lock.holding {
                            // The flags are set on the IO thread, before a cancelled withContext could throw on its way back.
                            withContext(Dispatchers.IO) {
                                if (changedElsewhere(current)) {
                                    changed = true
                                    return@withContext null
                                }
                                move(current, folder, id, encrypted) { saved = true }
                            }
                        }
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                ScheduleProblem.SettingsFailed
            }
            if (changed) return@background showChanged(current)
            if (problem == null && !saved) return@background
            if (problem != null) {
                startAgain(current)
                return@background refuse(problem)
            }
            reported = null
            mutableState.update { it.copy(notice = null) }
            start(folder, state, current.paused)
            mutableState.update { it.copy(working = false) }
        }
    }

    /**
     * Keeps [current]'s secret under the new [id] and saves the settings that move the schedule to [folder], then removes
     * the secret from whichever name ends up unused. Called holding the lock. Saves nothing once closing has started,
     * and calls [onSaved] once the settings are saved.
     */
    private fun move(current: Active, folder: Path, id: String, encrypted: Boolean, onSaved: () -> Unit): ScheduleProblem? {
        fun save() = saveSettings(Settings(folder, id, current.paused), unlessClosed = true).also { if (it) onSaved() }
        // A key that is missing stays missing, but a store that fails to read it refuses the move.
        val key = if (!encrypted) null else try {
            keys.load(current.id)
        } catch (_: SecretStoreFailed) {
            return ScheduleProblem.SecretStoreFailed
        }
        if (key == null) {
            save()
            return null
        }
        // Both names are recorded before the new one is stored, so whichever ends up unused is removed later.
        if (!removals.record(current.id, id)) return ScheduleProblem.SettingsFailed
        var kept = false
        var saved = false
        try {
            kept = keys.keep(id, key, removals::remove)
            if (!kept) return ScheduleProblem.SecretStoreFailed
            saved = save()
        } finally {
            // Once the move is saved the old name holds nothing, and until then the new one doesn't.
            if (saved) {
                removals.remove(current.id)
                removals.drop(id)
            } else {
                if (kept) removals.remove(id)
                removals.drop(current.id)
            }
        }
        return null
    }

    /** Reads the records again first, so that the notice also counts a copy another window saved, while paused too. */
    override fun foreground() = background {
        refresh()
        val current = active?.takeUnless { it.paused } ?: return@background
        current.schedule.onForeground(library.openDatabase()) { show(current.schedule, it) }
    }

    /**
     * Makes a copy at once. When the saved settings can't be read, at any of the copy's checks that they still name the
     * schedule, it makes nothing and shows the settings failure, leaving the schedule's records and the schedule shown as
     * they were. Every later check in the same press then fails too, so nothing after it is reported. Settings another
     * window changed still make nothing without a message.
     */
    override fun backUpNow() = background {
        val current = active ?: return@background
        // The shown state is the only guard, so a press is ignored exactly while it says a copy is being made.
        val before = mutableState.getAndUpdate {
            if (it.backingUp) it else it.copy(backingUp = true, problem = it.problem.takeUnless { problem -> problem == ScheduleProblem.SettingsFailed })
        }
        if (before.backingUp) return@background
        val unreadable = AtomicBoolean(false)
        val selected = { !unreadable.get() && running(current.state, whilePaused = true, onReadFailure = { unreadable.set(true) }) }
        try {
            current.schedule.backUpNow(library.openDatabase(), selected) { show(current.schedule, it) }
            if (!unreadable.get()) refresh()
        } finally {
            mutableState.update {
                val failed = unreadable.get() && active === current && !closed
                it.copy(backingUp = false, problem = if (failed) ScheduleProblem.SettingsFailed else it.problem)
            }
        }
    }

    override fun findCopies() = background {
        recoveries.withLock {
            if (closed) return@background
            val folder = folders.pickFolder()?.toAbsolutePath()?.normalize() ?: return@background
            mutableState.update { it.copy(recovery = RecoveryState.Checking) }
            scan = null
            val schedule = schedule(schedules.resolve("recovery"), folder, secret = { null })
            val found = try {
                Scan(schedule, schedule.discover(), folder)
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            scan = found
            mutableState.update { it.copy(recovery = offer(found.copies)) }
        }
    }

    override fun unlockCopies(secret: String) = background {
        recoveries.withLock {
            val found = scan?.takeUnless { closed } ?: return@background
            val key = typedSecret(secret) ?: return@background mutableState.update { it.copy(recovery = offer(found.copies, wrongSecret = true)) }
            mutableState.update { it.copy(recovery = RecoveryState.Checking) }
            val schedule = schedule(schedules.resolve("recovery"), found.folder, secret = { key })
            val opened = try {
                Scan(schedule, schedule.discover(), found.folder)
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            if (!opened.copies.opened(found.copies)) {
                return@background mutableState.update { it.copy(recovery = offer(found.copies, wrongSecret = true)) }
            }
            scan = opened
            mutableState.update { it.copy(recovery = offer(opened.copies)) }
        }
    }

    override fun secretSaved() = mutableState.update { it.copy(recoverySecret = null) }

    private fun offer(copies: CopyScan, wrongSecret: Boolean = false): RecoveryState.Found {
        val schedules = copies.scheduled.entries.map { (id, runs) ->
            val found = runs.distinctBy { it.header.run!!.number }.take(2).map { FoundCopy(id.toString(), it.header.run!!.number, moment(it.header.createdAtMillis)) }
            ScheduleCopies(found[0], found.getOrNull(1))
        }
        val madeNow = copies.manual.sortedWith(compareByDescending<CheckedCopy> { it.header.createdAtMillis }.thenBy { it.header.id.toString() })
            .distinctBy { it.header.id }.take(2).map { FoundCopy(null, null, moment(it.header.createdAtMillis), it.header.id.toString()) }
        val offered = schedules + listOfNotNull(madeNow.firstOrNull()?.let { ScheduleCopies(it, madeNow.getOrNull(1)) })
        return RecoveryState.Found(
            offered.sortedByDescending { it.newest.created.epochMillis },
            copies.problems.values.groupingBy(::fileProblem).eachCount(),
            wrongSecret,
        )
    }

    override fun recover(copy: FoundCopy) = background {
        recoveries.withLock {
            val found = scan?.takeUnless { closed } ?: return@background
            val checked = if (copy.run == null) {
                found.copies.manual.firstOrNull { it.header.id.toString() == copy.copy }
            } else {
                found.copies.scheduled.entries.firstOrNull { it.key.toString() == copy.schedule }?.value?.firstOrNull { it.header.run?.number == copy.run }
            } ?: return@background
            mutableState.update { it.copy(recovery = RecoveryState.Recovering(copy)) }
            val attempt = attempts.getOrPut(checked.digest) { Uuid.random().toString() }
            // The database looks up this attempt's receipt before it checks that the library is empty.
            val shown = try {
                val database = library.openDatabase()
                when (found.schedule.recover(database, Path.of(library.databasePath).toAbsolutePath().parent, checked, attempt)) {
                    RecoveryResult.Applied -> {
                        scan = null
                        library.showStored(null)
                        RecoveryState.Recovered
                    }
                    RecoveryResult.Occupied -> RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty)
                    RecoveryResult.Conflict -> RecoveryState.Refused(RecoveryProblem.Failed)
                }
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            mutableState.update { it.copy(recovery = shown) }
        }
    }

    private fun refused(failure: Exception) {
        val reason = when (failure) {
            is CancellationException -> throw failure
            is CopyRefused -> when (failure.reason) {
                CopyResult.TooLarge -> RecoveryProblem.TooManyFiles
                CopyResult.Full -> RecoveryProblem.NotEnoughSpace
                CopyResult.CapacityUnavailable -> RecoveryProblem.CapacityUnavailable
                else -> RecoveryProblem.Failed
            }
            is CopyTooLarge, is SnapshotTooLargeException -> RecoveryProblem.TooLarge
            is InvalidCopy -> RecoveryProblem.Damaged
            is UnsupportedCopyVersion -> RecoveryProblem.Unsupported
            is SecretRequired, is CopyAuthenticationFailed -> RecoveryProblem.Locked
            is IOException, is SecurityException -> RecoveryProblem.LostAccess
            else -> RecoveryProblem.Failed
        }
        mutableState.update { it.copy(recovery = RecoveryState.Refused(reason)) }
    }

    override fun dismissRecovery() = background {
        recoveries.withLock {
            scan = null
            mutableState.update { it.copy(recovery = RecoveryState.Idle) }
        }
    }

    /** Stops the schedule, waiting for a copy or recovery that has started, before the library closes. */
    suspend fun close() {
        val running = synchronized(work) {
            closed = true
            work.toList()
        }
        changes.withLock { active?.let { stop(it) } }
        recoveries.withLock { }
        running.forEach { it.join() }
    }

    /** A folder can hold copies when it is a writable directory outside the app's own data, after following links. */
    private fun usable(folder: Path): Boolean = try {
        Files.isDirectory(folder) && Files.isWritable(folder) && !real(folder).startsWith(real(data))
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun same(folder: Path, other: Path): Boolean = folder == other || try {
        Files.isSameFile(folder, other)
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** [path] with its links followed, as far as it exists. */
    private fun real(path: Path): Path {
        var existing = path
        while (Files.notExists(existing)) existing = existing.parent ?: return path
        return existing.toRealPath().resolve(existing.relativize(path))
    }

    private fun readSettings(): Settings? = settingsFile.holding { settingsInFile() }

    /**
     * The settings saved in their file, or null when there is none. Throws [MalformedSettings] when the file holds no
     * settings Renkan saves. Called holding [settingsFile].
     */
    private fun settingsInFile(): Settings? {
        val stored = Properties()
        try {
            openSettings(settings).use { input ->
                try {
                    stored.load(input)
                } catch (failure: IllegalArgumentException) {
                    throw MalformedSettings("The settings hold a malformed escape", failure)
                }
            }
        } catch (_: NoSuchFileException) {
            return null
        }
        val folder = stored.getProperty("folder") ?: throw MalformedSettings("The settings name no folder")
        val id = stored.getProperty("schedule")?.let(Uuid::parseOrNull) ?: throw MalformedSettings("The settings name no schedule")
        val paused = when (stored.getProperty("paused")) {
            null, "false" -> false
            "true" -> true
            else -> throw MalformedSettings("The settings say neither paused nor running")
        }
        val path = try {
            Path.of(folder)
        } catch (failure: InvalidPathException) {
            throw MalformedSettings("The settings name a folder that isn't a path", failure)
        }
        return Settings(path, id.toString(), paused)
    }

    /** The settings file holds something other than settings Renkan saves, so it names no schedule. */
    private class MalformedSettings(message: String, cause: Throwable? = null) : Exception(message, cause)

    /**
     * Saves [saved] in place of the settings. With [unlessClosed], saves nothing once closing has started, deciding that
     * and replacing the settings together while closing waits, and returns whether it saved. The lock is taken first, so
     * that closing and new work never wait for another process.
     */
    private fun saveSettings(saved: Settings, unlessClosed: Boolean = false): Boolean {
        Files.createDirectories(data)
        val stored = Properties().apply {
            setProperty("folder", saved.folder.toString())
            setProperty("schedule", saved.id)
            setProperty("paused", saved.paused.toString())
        }
        val pending = Files.createTempFile(data, "scheduled-backups-", ".tmp")
        try {
            Files.newOutputStream(pending).use { stored.store(it, null) }
            FileChannel.open(pending, WRITE).use { it.force(true) }
            val replaced = settingsFile.holding {
                fun replace() = Files.move(pending, settings, ATOMIC_MOVE, REPLACE_EXISTING)
                if (!unlessClosed) true.also { replace() } else synchronized(work) { (!closed).also { if (it) replace() } }
            }
            if (!replaced) runCatching { Files.deleteIfExists(pending) }
            return replaced
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(pending) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}

/**
 * The desktop's limits for one copy, taken from the measurements in docs/capacity/scheduled-copies.md. A page-heavy
 * library of 1,015,080 rows made a 230 MB copy and stayed verified on a 1 GiB heap with a chapter open, and twice that
 * library also copied and recovered. The row limit keeps the single read, which saves wait behind, near six seconds.
 */
internal val DESKTOP_COPY_CAPACITY = CopyCapacity(
    limits = CopyLimits(
        totalBytes = 256L * 1024 * 1024,
        recordBytes = 64 * 1024,
        snapshot = SnapshotLimits(rows = 1_000_000, textBytes = 256L * 1024 * 1024),
    ),
    heapBytes = 256L * 1024 * 1024,
    recoveryBytes = 512L * 1024 * 1024,
    maxFiles = 100,
)

/** How long a schedule waits after a copy failed before it tries again while the app stays open. */
internal const val FAILED_COPY_RETRY_MILLIS = 60 * 60 * 1000L

/**
 * The free space at [path], or null when it can't be read. A folder that is gone or refused stays an error, so that
 * the copy reports the lost folder rather than waiting.
 */
internal fun copySpace(path: Path): Long? = try {
    Files.getFileStore(path).usableSpace
} catch (failure: NoSuchFileException) {
    throw failure
} catch (failure: AccessDeniedException) {
    throw failure
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

private val shownTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

internal fun localTime(epochMillis: Long): String = shownTime.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
