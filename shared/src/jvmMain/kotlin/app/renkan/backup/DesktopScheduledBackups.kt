package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.SnapshotTooLargeException
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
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
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Daily unencrypted copies of the desktop [library] to a folder the person chooses, while the app is open, and
 * recovery of an empty library from a folder of copies. The chosen folder and the schedule's records are kept in
 * [data], apart from the temporary copies a backup preview makes. A copy reserves its heap from the [restores]'
 * budget, so a copy and a preview never hold the same heap.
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
    private val space: (Path) -> Long? = { Files.getFileStore(it).usableSpace },
    private val format: (Long) -> String = ::localTime,
) : ScheduledBackups {
    constructor(library: LibraryController, data: Path, restores: DesktopRestores, scope: CoroutineScope, folders: BackupFolderPicker) :
        this(library, data, restores.memory, scope, folders)

    private val data = data.toAbsolutePath().normalize()
    private val settings = this.data.resolve("scheduled-backups.properties")
    private val schedules = this.data.resolve("schedules")

    private class Active(val folder: Path, val schedule: DesktopSchedule, val loop: Job)
    private class Scan(val schedule: DesktopSchedule, val copies: CopyScan)

    private val mutableState = MutableStateFlow(ScheduleState())
    override val state: StateFlow<ScheduleState> = mutableState.asStateFlow()

    /** Serializes setup, changes, turning off and closing. */
    private val changes = Mutex()

    private val refreshing = Mutex()

    /** Serializes looking for copies and recovering one. */
    private val recoveries = Mutex()

    @Volatile private var active: Active? = null
    @Volatile private var closed = false
    private var chosen: Path? = null
    private var scan: Scan? = null

    /** The latest result reported while open, which stays shown when the schedule's records could not save it. */
    @Volatile private var reported: CopyOutcome? = null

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
        val stored = withContext(Dispatchers.IO) { readSettings() } ?: return
        val (folder, id) = stored
        start(folder, schedules.resolve(id))
    }

    private suspend fun start(folder: Path, state: Path) {
        if (closed) return
        val schedule = DesktopSchedule(state, folder, memory, capacity, now, space = space)
        val database = library.openDatabase()
        val started = Job()
        val loop = scope.launch {
            started.join()
            schedule.runWhileOpen(database) { result ->
                show(result)
                background { refresh() }
            }
        }
        active = Active(folder, schedule, loop)
        mutableState.update { it.copy(folder = folder.toString(), scheduled = true) }
        try {
            refresh()
        } finally {
            started.complete()
        }
    }

    private fun show(result: CopyResult) {
        if (result == CopyResult.NotDue) return
        val outcome = outcomeOf(result)
        reported = outcome
        mutableState.update { state -> state.copy(schedule = state.schedule?.copy(latest = outcome)) }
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
                state.copy(schedule = state.schedule?.copy(latest = reported ?: CopyOutcome.Failed), problem = ScheduleProblem.SettingsFailed)
            } else {
                state.copy(schedule = describe(status))
            }
        }
    }

    private fun describe(status: DailyStatus) = DailySchedule(
        kept = status.retention,
        notes = status.selection.notes,
        searches = status.selection.searches,
        nextDue = moment(status.nextDue),
        lastSuccess = status.lastSuccess?.let(::moment),
        latest = reported ?: outcomeOf(status.result),
        unfinished = status.unfinished,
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

    override fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean) = background {
        changes.withLock {
            if (closed || active != null) return@background
            if (!acknowledged) return@background refuse(ScheduleProblem.NeedsAcknowledgement)
            if (kept !in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES) return@background refuse(ScheduleProblem.KeptOutOfRange)
            val folder = chosen ?: return@background refuse(ScheduleProblem.NoFolder)
            if (!withContext(Dispatchers.IO) { usable(folder) }) return@background refuse(ScheduleProblem.FolderUnusable)
            mutableState.update { it.copy(working = true, problem = null) }
            val id = Uuid.random().toString()
            val state = schedules.resolve(id)
            try {
                val options = DailyOptions(kept, encrypted = false, selection = BackupSelection(notes, searches))
                DesktopSchedule(state, folder, memory, capacity, now, space = space).confirm(options, now(), acknowledged)
                withContext(Dispatchers.IO) { saveSettings(folder, id) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return@background refuse(ScheduleProblem.SettingsFailed)
            }
            reported = null
            chosen = null
            start(folder, state)
            mutableState.update { it.copy(working = false) }
        }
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
            val unfinished = try {
                current.schedule.status()?.unfinished == true
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                false
            }
            try {
                // An attempt left by a stopped app is checked now, so that no partial file outlives the schedule.
                if (unfinished) current.schedule.onForeground(library.openDatabase())
                withContext(Dispatchers.IO) { Files.deleteIfExists(settings) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return@background refuse(ScheduleProblem.SettingsFailed)
            }
            stop(current)
            reported = null
            mutableState.update { it.copy(folder = null, scheduled = false, schedule = null, working = false, problem = null) }
        }
    }

    private suspend fun stop(current: Active) {
        active = null
        current.schedule.close()
        current.loop.join()
    }

    override fun foreground() = background {
        val current = active ?: return@background
        val result = current.schedule.onForeground(library.openDatabase())
        if (result != CopyResult.NotDue && active === current) {
            show(result)
            refresh()
        }
    }

    override fun findCopies() = background {
        recoveries.withLock {
            if (closed) return@background
            val folder = folders.pickFolder()?.toAbsolutePath()?.normalize() ?: return@background
            mutableState.update { it.copy(recovery = RecoveryState.Checking) }
            scan = null
            val schedule = DesktopSchedule(schedules.resolve("recovery"), folder, memory, capacity, now, space = space)
            val found = try {
                Scan(schedule, schedule.discover())
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            scan = found
            mutableState.update { it.copy(recovery = offer(found.copies)) }
        }
    }

    private fun offer(copies: CopyScan): RecoveryState.Found {
        val schedules = copies.scheduled.entries.sortedByDescending { (_, runs) -> runs.first().header.createdAtMillis }.map { (id, runs) ->
            val found = runs.take(2).map { FoundCopy(id.toString(), it.header.run!!.number, moment(it.header.createdAtMillis)) }
            ScheduleCopies(found[0], found.getOrNull(1))
        }
        return RecoveryState.Found(schedules, copies.problems.values.groupingBy(::fileProblem).eachCount())
    }

    override fun recover(copy: FoundCopy) = background {
        recoveries.withLock {
            val found = scan?.takeUnless { closed } ?: return@background
            val checked = found.copies.scheduled.entries.firstOrNull { it.key.toString() == copy.schedule }?.value
                ?.firstOrNull { it.header.run?.number == copy.run } ?: return@background
            val listing = library.state.value
            if (!listing.loaded || listing.editions.isNotEmpty() || listing.categories.isNotEmpty() || listing.removed.isNotEmpty()) {
                return@background mutableState.update { it.copy(recovery = RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty)) }
            }
            mutableState.update { it.copy(recovery = RecoveryState.Recovering(copy)) }
            val attempt = attempts.getOrPut(checked.digest) { Uuid.random().toString() }
            val result = try {
                val database = library.openDatabase()
                found.schedule.recover(database, Path.of(library.databasePath).toAbsolutePath().parent, checked, attempt)
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            val shown = when (result) {
                RecoveryResult.Applied -> {
                    library.showStored(null)
                    RecoveryState.Recovered
                }
                RecoveryResult.Occupied -> RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty)
                RecoveryResult.Conflict -> RecoveryState.Refused(RecoveryProblem.Failed)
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

    /** A folder can hold copies when it is a writable directory outside the app's own data. */
    private fun usable(folder: Path): Boolean =
        !folder.startsWith(data) && Files.isDirectory(folder) && Files.isWritable(folder)

    private fun readSettings(): Pair<Path, String>? {
        val stored = Properties()
        try {
            Files.newInputStream(settings).use(stored::load)
        } catch (_: NoSuchFileException) {
            return null
        }
        val folder = stored.getProperty("folder") ?: return null
        val id = stored.getProperty("schedule")?.let(Uuid::parse) ?: return null
        return Path.of(folder) to id.toString()
    }

    private fun saveSettings(folder: Path, id: String) {
        Files.createDirectories(data)
        val stored = Properties().apply {
            setProperty("folder", folder.toString())
            setProperty("schedule", id)
        }
        val pending = Files.createTempFile(data, "scheduled-backups-", ".tmp")
        try {
            Files.newOutputStream(pending).use { stored.store(it, null) }
            FileChannel.open(pending, WRITE).use { it.force(true) }
            Files.move(pending, settings, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(pending) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}

/**
 * The desktop's limits for one copy, which stay within the largest measured snapshot and are described in
 * docs/capacity/scheduled-copies.md. That snapshot held 50,010 rows in a 5.11 MiB copy, and the heap of the whole process
 * rose 121 MiB above its start with a chapter open. Every page is a row, so a library with many pages reaches the row
 * limit with far fewer chapters.
 */
internal val DESKTOP_COPY_CAPACITY = CopyCapacity(
    limits = CopyLimits(totalBytes = 6L * 1024 * 1024, recordBytes = 64 * 1024, snapshot = SnapshotLimits(rows = 50_000, textBytes = 6L * 1024 * 1024)),
    heapBytes = 256L * 1024 * 1024,
    recoveryBytes = 128L * 1024 * 1024,
    maxFiles = 100,
)

internal fun outcomeOf(result: CopyResult) = when (result) {
    CopyResult.NotDue -> CopyOutcome.None
    CopyResult.Saved -> CopyOutcome.Saved
    CopyResult.CleanupIncomplete -> CopyOutcome.CleanupIncomplete
    CopyResult.Interrupted -> CopyOutcome.Interrupted
    CopyResult.KeyUnavailable -> CopyOutcome.KeyUnavailable
    CopyResult.CapacityUnavailable -> CopyOutcome.CapacityUnavailable
    CopyResult.TooLarge -> CopyOutcome.TooLarge
    CopyResult.Full -> CopyOutcome.Full
    CopyResult.LostAccess -> CopyOutcome.LostAccess
    CopyResult.Invalid -> CopyOutcome.Invalid
    CopyResult.Failed -> CopyOutcome.Failed
}

private fun fileProblem(problem: CopyProblem) = when (problem) {
    CopyProblem.Damaged -> CopyFileProblem.Damaged
    CopyProblem.Unsupported -> CopyFileProblem.Unsupported
    CopyProblem.Unreadable -> CopyFileProblem.Unreadable
    CopyProblem.Locked -> CopyFileProblem.Locked
}

private val shownTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

private fun localTime(epochMillis: Long): String = shownTime.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
