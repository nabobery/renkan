package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.LibraryController
import app.renkan.library.access.TreeAccess
import app.renkan.library.index.BlockingCalls
import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotTooLargeException
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.IdentityHashMap
import java.util.Properties
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Asks the person for a document tree from the window in front. Null when they cancel or no window can ask. */
fun interface BackupTreePicker {
    suspend fun pickTree(): String?
}

/**
 * Daily copies of the [library] to a document tree while one of the app's windows is [visible], and recovery of an
 * empty library from a tree of copies. The schedule's records and folder access are [access], the library's own, and a
 * copy reserves its heap from [memory], the budget backup previews use, so the two never hold the same heap.
 *
 * Only setup, retention, turning off and recovery are offered: the schedule can't be paused, moved or asked for a copy
 * at once. A document provider can't delete a file only while it still matches the verified copy, so older copies are
 * never removed and the person moves them, as [ScheduleState.manualCleanup] explains.
 *
 * An encrypted schedule's recovery secret is kept in [keys] under a name taken from the secret's identifier, which the
 * schedule's records hold, and [removals] records each name before a step that can't be undone stops using it. While a
 * save's outcome can't be read back, the name stays recorded and kept, and the records are read again when a window is
 * shown, [foreground] runs or setup is asked for.
 *
 * [afterRecovery] runs once a recovery's commit has returned, before the result is shown.
 */
internal class TreeScheduledBackups(
    private val library: LibraryController,
    private val access: TreeAccess,
    private val documents: (String, BlockingCalls) -> TreeDocuments,
    private val memory: ResourceBudget,
    private val capacity: CopyCapacity,
    private val keys: SecretStore,
    private val removals: SecretRemovals,
    private val trees: BackupTreePicker,
    private val visible: StateFlow<Boolean>,
    scope: CoroutineScope,
    private val recoverySpace: () -> Long?,
    private val label: (String) -> String,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val format: (Long) -> String = ::treeTime,
    private val afterRecovery: suspend () -> Unit = {},
    private val beforeAwaitingForeground: suspend () -> Unit = {},
) : ScheduledBackups {
    override val rowLimit = capacity.limits.snapshot.rows
    override val offered = emptySet<ScheduleControl>()

    private val mutableState = MutableStateFlow(ScheduleState(manualCleanup = ManualCleanup.Normal))
    override val state: StateFlow<ScheduleState> = mutableState.asStateFlow()

    private val work = SupervisorJob(scope.coroutineContext[Job])
    private val jobs = CoroutineScope(scope.coroutineContext + work)

    /** The secret of an encrypted schedule being set up, until its records hold its identifier. */
    @Volatile private var settingUp: RecoverySecret? = null
    private val schedule = TreeSchedule(access, documents, memory, capacity, recoverySpace, now) { settingUp ?: storedSecret() }

    /** The epoch of the schedule whose timer runs while a window is shown, or null while none is on. */
    private val active = MutableStateFlow<Long?>(null)
    private val running get() = active.value != null

    /** Asks the timer to check at once whether a copy is due. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Serializes loading, choosing a folder, setup, retention and turning off. */
    private val changes = Mutex()
    private val refreshing = Mutex()

    /** Serializes looking for copies and recovering one. */
    private val recoveries = Mutex()

    /** Changes whenever a schedule starts or stops, so that a result or reading of an earlier one is dropped. */
    @Volatile private var epoch = 0L

    /** The latest folder pick asked for. A pick answered after a later one, or after setup, changes nothing. */
    private var choosing = 0L
    private var chosen: String? = null

    /** Counts the offers of copies, so that each one differs from the one before. */
    private var offers = 0L

    /** The latest search for copies asked for. Dismissing or a later search makes an earlier pick change nothing. */
    private var finding = 0L
    private var scan: Scan? = null

    /** Whether the schedule's records couldn't be read the last time this controller needed them. */
    @Volatile private var settingsUnknown = true

    /** One attempt per copy, so that a retry after an unknown commit finds its receipt. */
    private val attempts = HashMap<String, String>()

    /** A search's copies. Each copy offered is one [FoundCopy] object, and only that object recovers it. */
    private inner class Scan(val tree: String, val copies: TreeScan, val reader: TreeSchedule) {
        val choices = IdentityHashMap<FoundCopy, TreeCopy>()
        val found = offer(copies, choices).copy(offer = ++offers)
    }

    /** A result [outcome] reported while the last copy saved, as far as this controller knew, was the one at [after]. */
    private class Reported(val outcome: CopyOutcome, val after: Long?)

    @Volatile private var reported: Reported? = null
    @Volatile private var closed = false

    init {
        jobs.launch {
            changes.withLock {
                try {
                    reload()
                } finally {
                    mutableState.update { it.copy(loaded = true) }
                }
            }
        }
        jobs.launch {
            visible.collect { shown -> if (shown && settingsUnknown) changes.withLock { reload() } }
        }
        jobs.launch {
            combine(visible, active) { shown, current -> current?.takeIf { shown } }.distinctUntilChanged()
                .collectLatest { current -> if (current != null) runWhileShown(current) }
        }
    }

    /** Reads the records again when they couldn't be read before. The caller holds [changes]. */
    private suspend fun reload() {
        if (!settingsUnknown) return
        try {
            load()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            settingsUnknown = true
            mutableState.update { it.copy(problem = ScheduleProblem.SettingsFailed) }
        }
    }

    private suspend fun load() {
        val encryption = withContext(Dispatchers.IO) { runCatching { keys.available }.getOrDefault(false) }
        mutableState.update { it.copy(encryptionAvailable = encryption) }
        val settings = withContext(Dispatchers.IO) { access.journal.read() }
        retryRemovals(settings)
        settingsUnknown = false
        mutableState.update { if (it.problem == ScheduleProblem.SettingsFailed) it.copy(problem = null) else it }
        // A turn-off whose result couldn't be read back.
        if (settings == null && mutableState.value.scheduled) {
            stopTimer()
            showOff()
        }
        val tree = settings?.getProperty("tree") ?: return
        start(tree)
    }

    private suspend fun start(tree: String) {
        val current = ++epoch
        choosing++
        chosen = null
        mutableState.update { it.copy(folder = label(tree), scheduled = true) }
        refresh()
        active.value = current
    }

    /** Starts the timer again under a new epoch, which a result of the one before can't be reported under. */
    private fun startTimer() {
        active.value = ++epoch
    }

    private fun stopTimer() {
        epoch++
        active.value = null
    }

    /** The name a secret is kept under. Its identifier isn't secret: the schedule's records hold it. */
    private fun keyName(identifier: String) = identifier.take(32)

    /**
     * The secret the records name, or null while the store can't be read. Throws [SecretLost] when the store answers
     * and holds none under that name, since then no wait brings it back.
     */
    private suspend fun storedSecret(): RecoverySecret? = withContext(Dispatchers.IO) {
        val identifier = access.journal.read()?.getProperty("secretId") ?: return@withContext null
        val secret = try {
            keys.load(keyName(identifier))
        } catch (_: SecretStoreFailed) {
            return@withContext null
        }
        secret ?: throw SecretLost()
    }

    /**
     * Removes recorded secrets other than the one [settings] name. Tries nothing when they couldn't be read, or when they
     * name a schedule without saying which secret it uses. Records that read as off are saved again first, since a failed
     * save can be readable before it lasts, and a secret is removed only once a save of them has returned.
     */
    private suspend fun retryRemovals(settings: Properties?) {
        if (settings != null && owner(settings) == null) return
        if (settings == null && withContext(Dispatchers.IO) { removals.pending() }) schedule.disable()
        withContext(Dispatchers.IO) { removals.retry(setOfNotNull(settings?.getProperty("secretId")?.let(::keyName))) }
    }

    /** Only encrypted schedules may name a secret, and they must name a valid one. */
    private fun owner(settings: Properties): DailyStatus? = try {
        settings.treeStatus()?.takeIf { status -> status.encrypted == (status.secretId?.let(::Sha256) != null) }
    } catch (_: RuntimeException) {
        null
    }

    /**
     * Checks whether a copy is due as soon as a window is shown, and again when the next one is due or [foreground] asks.
     * Hiding every window stops the timer, but a copy that has started finishes, so that it isn't left unverified in a
     * folder where it can't be removed.
     */
    private suspend fun runWhileShown(current: Long) {
        var database: LibraryDatabase? = null
        var first = true
        while (true) {
            val opened = database ?: try {
                library.openDatabase().also { database = it }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                null
            }
            var hidden = false
            val result = if (opened == null) CopyResult.Failed else withContext(NonCancellable) {
                try {
                    schedule.onForeground(opened) {
                        val shown = visible.value
                        hidden = !shown
                        admitted(current, shown)
                    }
                } catch (_: Exception) {
                    CopyResult.Failed
                }
            }
            // A reading cancelled when every window was hidden is made again once one is shown.
            if ((result != CopyResult.NotDue && report(current, result)) || first) refresh()
            first = false
            // A window can be shown again before this loop hears that every one was hidden, which then goes unnoticed,
            // so a check refused while hidden is made again once one is shown.
            if (hidden) {
                visible.first { it }
                continue
            }
            val next = try {
                schedule.status()?.nextDue
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                refresh()
                null
            }
            // Without a time a copy is due, the timer waits until foreground asks again. A wake sent meanwhile is kept.
            if (next == null) {
                beforeAwaitingForeground()
                wake.receive()
            } else {
                withTimeoutOrNull((next - now()).coerceIn(MIN_WAIT_MILLIS, MAX_WAIT_MILLIS)) { wake.receive() }
            }
        }
    }

    /** Whether a copy may still start for the schedule started at [current] while a window is [shown], once the operation lock is held. */
    private fun admitted(current: Long, shown: Boolean) = !closed && shown && active.value == current

    /** A tree the person picked. A picker that fails counts as one they cancelled. */
    private suspend fun pick(): String? = try {
        trees.pickTree()
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        null
    }

    /**
     * Remembers a result of the schedule started at [current], which the next refresh shows with what the records say
     * about it, such as which limit a copy reached, or alone when they can't be read. False for an earlier schedule.
     */
    private fun report(current: Long, result: CopyResult): Boolean {
        if (epoch != current) return false
        reported = Reported(outcomeOf(result), mutableState.value.schedule?.lastSuccess?.epochMillis)
        return true
    }

    /** Reads the records and lists the folder again. Each reading follows the one before, and one of an earlier schedule is dropped. */
    private suspend fun refresh() = refreshing.withLock {
        val current = epoch
        val retention = try {
            Result.success(schedule.retention())
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            Result.failure(failure)
        }
        mutableState.update { state ->
            if (epoch != current || !state.scheduled) return@update state
            val read = retention.getOrElse {
                return@update state.copy(
                    schedule = state.schedule?.copy(latest = reported?.outcome ?: CopyOutcome.Failed),
                    problem = state.problem ?: ScheduleProblem.SettingsUnreadable,
                ).noticed(state)
            } ?: return@update state
            state.copy(
                schedule = describe(read),
                manualCleanup = read.room.cleanup(),
                // A refusal while a copy was checked holds only until that check ends.
                problem = state.problem.takeUnless {
                    it == ScheduleProblem.SettingsUnreadable || (it == ScheduleProblem.CopyUnfinished && !schedule.writing)
                },
                forgetUnfinished = state.forgetUnfinished.takeIf { read.schedule.unfinished },
            ).noticed(state)
        }
    }

    private fun ScheduleState.noticed(before: ScheduleState) = copy(notice = if (scheduled) backupNotice(schedule, now(), before) else null)

    private fun describe(retention: TreeRetention): DailySchedule {
        val status = retention.schedule
        return DailySchedule(
            kept = status.retention,
            notes = status.selection.notes,
            searches = status.selection.searches,
            nextDue = moment(status.nextDue),
            lastSuccess = status.lastSuccess?.let(::moment),
            latest = reported?.takeIf { it.after == status.lastSuccess }?.outcome ?: outcomeOf(status.result),
            unfinished = status.unfinished,
            encrypted = status.encrypted,
            limit = when (retention.sizeLimit) {
                TreeSizeLimit.Folder -> CopyLimit.FolderFiles
                TreeSizeLimit.Copy -> CopyLimit.CopySize
                null -> null
            },
            beyondTarget = when (retention.cleanup) {
                TreeCleanup.Pending -> true
                TreeCleanup.Clear -> false
                TreeCleanup.Unknown -> null
            },
        )
    }

    private fun moment(epochMillis: Long) = Moment(epochMillis, format(epochMillis))

    private fun refuse(problem: ScheduleProblem) = mutableState.update { it.copy(problem = problem, working = false) }

    private fun background(block: suspend CoroutineScope.() -> Unit) {
        if (!closed) jobs.launch(block = block)
    }

    override fun chooseFolder() = background {
        val ticket = changes.withLock {
            if (running && !state.value.needsFolderAccess) return@background
            ++choosing
        }
        val tree = pick() ?: return@background
        changes.withLock {
            if (ticket != choosing) return@background
            if (running) {
                if (state.value.needsFolderAccess) restoreAccess(tree)
                return@background
            }
            mutableState.update { it.copy(working = true, problem = null) }
            val room = schedule.folderRoom(tree)
            chosen = tree
            val problem = ScheduleProblem.FolderUnsupported.takeIf { room == TreeRoom.Unsupported }
            mutableState.update { it.copy(folder = label(tree), manualCleanup = room.cleanup(), working = false, problem = problem) }
        }
    }

    private suspend fun restoreAccess(tree: String) {
        mutableState.update { it.copy(working = true, problem = null) }
        try {
            access.update { settings ->
                requireNotNull(settings)
                require(settings.getProperty("tree") == tree && owner(settings)?.unfinished == true)
                // Renewed access is the person's answer to a failure, so the check it wakes needn't wait.
                settings.apply {
                    remove("retry")
                    remove("failures")
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return refuse(ScheduleProblem.RestoreAccessFailed)
        }
        mutableState.update { it.copy(working = false) }
        wake.trySend(Unit)
    }

    override fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean, encrypted: Boolean) = background {
        changes.withLock {
            reload()
            if (settingsUnknown) return@background refuse(ScheduleProblem.SettingsFailed)
            if (running) return@background
            if (!acknowledged && !encrypted) return@background refuse(ScheduleProblem.NeedsAcknowledgement)
            if (kept !in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES) return@background refuse(ScheduleProblem.KeptOutOfRange)
            val tree = chosen ?: return@background refuse(ScheduleProblem.NoFolder)
            mutableState.update { it.copy(working = true, problem = null) }
            val room = schedule.folderRoom(tree)
            if (room == TreeRoom.Unsupported) return@background refuse(ScheduleProblem.FolderUnsupported)
            if (room == TreeRoom.Blocked) {
                mutableState.update { it.copy(manualCleanup = ManualCleanup.Blocked) }
                return@background refuse(ScheduleProblem.FolderUnusable)
            }
            val problem = try {
                setUp(tree, DailyOptions(kept, encrypted, BackupSelection(notes, searches)))
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                ScheduleProblem.SettingsFailed
            }
            if (problem != null) return@background refuse(problem)
            reported = null
            start(tree)
            mutableState.update { it.copy(working = false) }
        }
    }

    /**
     * Keeps an encrypted schedule's secret under a new name, and reads it back, before the records that name it are saved.
     * The name is recorded first, so that the secret is removed later if those records never are. When a failed save can't
     * be read back, the secret stays kept and recorded, and is shown, since the schedule may be on with it.
     */
    private suspend fun setUp(tree: String, options: DailyOptions): ScheduleProblem? {
        val settings = withContext(Dispatchers.IO) { access.journal.read() }
        if (settings != null) return ScheduleProblem.SettingsFailed
        retryRemovals(null)
        val secret = if (options.encrypted) RecoverySecret.generate() else null
        val name = secret?.let { keyName(it.identifier()) }
        if (name != null) {
            val kept = withContext(Dispatchers.IO) {
                when {
                    !runCatching { keys.available }.getOrDefault(false) -> ScheduleProblem.SecretStoreFailed
                    !removals.record(name) -> ScheduleProblem.SettingsFailed
                    !keys.keep(name, secret, removals::remove) -> ScheduleProblem.SecretStoreFailed
                    else -> null
                }
            }
            if (kept != null) return kept
        }
        settingUp = secret
        val saved: Boolean? = try {
            schedule.confirm(tree, options, now(), acknowledged = true)
            true
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // A save can fail after it committed, so the records decide, and records that can't be read decide nothing.
            try {
                val settings = withContext(Dispatchers.IO) { access.journal.read() }
                if (settings == null) false
                else owner(settings)?.let { it.secretId == secret?.identifier() && settings.getProperty("tree") == tree }
            } catch (reread: Exception) {
                if (reread is CancellationException) throw reread
                null
            }
        } finally {
            settingUp = null
        }
        if (name != null) {
            withContext(Dispatchers.IO + NonCancellable) {
                when (saved) {
                    true -> removals.drop(name)
                    false -> removals.remove(name)
                    null -> Unit
                }
            }
        }
        if (saved != false) secret?.let { shown -> mutableState.update { it.copy(recoverySecret = RecoverySecretText(shown.export())) } }
        if (saved == null) settingsUnknown = true
        return if (saved == true) null else ScheduleProblem.SettingsFailed
    }

    override fun secretSaved() = mutableState.update { it.copy(recoverySecret = null) }

    override fun keep(kept: Int) = background {
        changes.withLock {
            if (!running) return@background
            if (kept !in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES) return@background refuse(ScheduleProblem.KeptOutOfRange)
            try {
                schedule.retain(kept)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return@background refuse(ScheduleProblem.SettingsFailed)
            }
            mutableState.update { it.copy(problem = null) }
            refresh()
        }
    }

    /**
     * Stops the timer, checks an attempt left unfinished, then saves that the schedule is off before its secret is removed.
     * While an unfinished copy can't be checked, the schedule stays on and [ScheduleState.forgetUnfinished] asks whether
     * to forget it, as [ScheduledBackups.turnOff] says.
     */
    override fun turnOff() = background {
        changes.withLock {
            val shown = mutableState.value
            if (!shown.scheduled) return@background
            stopTimer()
            choosing++
            mutableState.update { it.copy(working = true, problem = null, forgetUnfinished = null) }
            // A copy that started, or holds the lock to start, finishes or declines before the schedule is checked.
            access.operations.withLock {}
            val problem = try {
                // A folder or key read as missing can be a temporary failure, so only the person lets the copy go.
                checkUnfinished()?.let { copy ->
                    // Asked before the timer starts again, so that a reading which finds the copy checked drops it.
                    mutableState.update { it.copy(forgetUnfinished = copy) }
                    keepOn()
                    return@background mutableState.update { it.copy(working = false) }
                }
                stop()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                ScheduleProblem.SettingsFailed
            }
            if (problem == null) return@background showOff()
            keepOn()
            refuse(problem)
        }
    }

    override fun forgetUnfinished(copy: UnfinishedCopy) = background {
        changes.withLock {
            val shown = mutableState.value
            if (!shown.scheduled || shown.forgetUnfinished != copy) return@background
            // A copy being made or checked now can finish or replace the attempt, so the answer waits for it to end. The
            // refusal is shown only while that check still runs, since a reading after it clears the refusal.
            if (schedule.writing) {
                return@background mutableState.update { if (schedule.writing) it.copy(problem = ScheduleProblem.CopyUnfinished) else it }
            }
            stopTimer()
            choosing++
            mutableState.update { it.copy(working = true, problem = null) }
            val problem = try {
                stop(abandoning = copy)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                ScheduleProblem.SettingsFailed
            }
            if (problem == null) return@background showOff()
            mutableState.update { it.copy(forgetUnfinished = null) }
            keepOn()
            refuse(problem)
        }
    }

    override fun keepChecking() = background {
        changes.withLock { mutableState.update { it.copy(forgetUnfinished = null) } }
    }

    /** Shows the schedule again, with its timer, after it stayed on. */
    private suspend fun keepOn() {
        val tree = readSettings().getOrNull()?.getProperty("tree")
        if (tree != null) {
            start(tree)
        } else {
            // Whether the schedule is off isn't known: it stays shown, its timer reads the records before a copy, and
            // they are read again, and a turn-off saved again, when a window is shown or foreground runs.
            settingsUnknown = true
            startTimer()
        }
    }

    private fun showOff() {
        reported = null
        mutableState.update {
            it.copy(
                folder = null, scheduled = false, schedule = null, working = false, problem = null, notice = null,
                manualCleanup = ManualCleanup.Normal, forgetUnfinished = null,
            )
        }
    }

    private suspend fun readSettings(): Result<Properties?> = withContext(Dispatchers.IO) {
        try {
            Result.success(access.journal.read())
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            Result.failure(failure)
        }
    }

    /**
     * Checks a copy the records leave unfinished and returns the question turning off asks while one still is. Throws
     * when the records can't be read or name no well-formed schedule.
     */
    private suspend fun checkUnfinished(): UnfinishedCopy? {
        val settings = withContext(Dispatchers.IO) { access.journal.read() } ?: return null
        checkNotNull(owner(settings))
        if (settings.unfinishedAttempt() == null) return null
        report(epoch, schedule.onForeground(library.openDatabase()))
        val after = withContext(Dispatchers.IO) { access.journal.read() } ?: return null
        val status = checkNotNull(owner(after))
        val attempt = after.unfinishedAttempt() ?: return null
        return UnfinishedCopy(encrypted = status.encrypted, attempt = attempt)
    }

    /**
     * Saves that the schedule is off, then removes its secret. With [abandoning], the unfinished copy it names is
     * forgotten, and only while the records still name it. Its file stays in the folder.
     */
    private suspend fun stop(abandoning: UnfinishedCopy? = null): ScheduleProblem? {
        val settings = withContext(Dispatchers.IO) { access.journal.read() }
        val current = settings?.let { owner(it) ?: return ScheduleProblem.SettingsFailed }
        if (abandoning != null && settings?.unfinishedAttempt() != abandoning.attempt) return ScheduleProblem.UnfinishedCopyChanged
        val name = current?.secretId?.let(::keyName)
        if (name != null && !withContext(Dispatchers.IO) { removals.record(name) }) return ScheduleProblem.SettingsFailed
        val disable: suspend () -> Unit = if (abandoning == null) ({ schedule.disable() }) else ({ schedule.abandon(abandoning.attempt) })
        try {
            disable()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (failure is UnfinishedCopyChanged) {
                if (name != null) withContext(Dispatchers.IO) { removals.drop(name) }
                return ScheduleProblem.UnfinishedCopyChanged
            }
            // A failed save can be readable before it lasts, so only a save that returns lets the secret go.
            val saved = try {
                disable()
                true
            } catch (again: Exception) {
                if (again is CancellationException) throw again
                false
            }
            if (!saved) {
                // While the records can't be read, or read as off without a save that lasted, the secret stays recorded.
                readSettings().getOrElse { return ScheduleProblem.SettingsFailed } ?: return ScheduleProblem.SettingsFailed
                if (name != null) withContext(Dispatchers.IO) { removals.drop(name) }
                return ScheduleProblem.SettingsFailed
            }
        }
        if (name != null) withContext(Dispatchers.IO + NonCancellable) { removals.remove(name) }
        return null
    }

    /** This device doesn't offer pausing: see [offered]. */
    override fun pause() = Unit

    /** This device doesn't offer pausing: see [offered]. */
    override fun resume() = Unit

    /** This device doesn't offer moving a schedule: see [offered]. */
    override fun changeFolder() = Unit

    /** This device doesn't offer a copy at once: see [offered]. */
    override fun backUpNow() = Unit

    override fun foreground() = background {
        changes.withLock { reload() }
        wake.trySend(Unit)
        refresh()
    }

    override fun findCopies() = background {
        val ticket = recoveries.withLock { ++finding }
        val tree = pick() ?: return@background
        recoveries.withLock {
            if (ticket != finding) return@background
            mutableState.update { it.copy(recovery = RecoveryState.Checking) }
            scan = null
            val reader = reader(null)
            val found = try {
                reader.discover(tree)
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            val next = Scan(tree, found, reader)
            scan = next
            mutableState.update { it.copy(recovery = next.found) }
        }
    }

    /** Reads copies with [key], the secret the person typed, and never the store's. */
    private fun reader(key: RecoverySecret?) = TreeSchedule(access, documents, memory, capacity, recoverySpace, now) { key }

    override fun unlockCopies(secret: String) = background {
        recoveries.withLock {
            val found = scan ?: return@background
            val ticket = finding
            val key = typedSecret(secret) ?: return@background mutableState.update { it.copy(recovery = found.found.copy(wrongSecret = true)) }
            mutableState.update { it.copy(recovery = RecoveryState.Checking) }
            val reader = reader(key)
            val opened = try {
                reader.discover(found.tree)
            } catch (failure: Exception) {
                return@background refused(failure)
            }
            if (ticket != finding) return@background
            val locked = found.copies.problems.filterValues { it == CopyProblem.Locked }.keys
            if ((opened.scheduled.values.flatten() + opened.manual).none { it.id in locked }) {
                return@background mutableState.update { it.copy(recovery = found.found.copy(wrongSecret = true)) }
            }
            val next = Scan(found.tree, opened, reader)
            scan = next
            mutableState.update { it.copy(recovery = next.found) }
        }
    }

    override fun recover(copy: FoundCopy) = background {
        recoveries.withLock {
            val found = scan ?: return@background
            val checked = found.choices[copy] ?: return@background
            mutableState.update { it.copy(recovery = RecoveryState.Recovering(copy)) }
            val attempt = attempts.getOrPut(checked.digest) { Uuid.random().toString() }
            // The database looks up this attempt's receipt before it checks that the library is empty.
            val shown = try {
                val result = found.reader.recover(library.openDatabase(), checked, attempt)
                afterRecovery()
                when (result) {
                    RecoveryResult.Applied -> RecoveryState.Recovered
                    RecoveryResult.Occupied -> RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty)
                    RecoveryResult.Conflict -> RecoveryState.Refused(RecoveryProblem.Failed)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                // A commit can succeed before its answer is lost, so this attempt's receipt decides.
                if (receipt(attempt, checked) != RecoveryResult.Applied) return@background refused(failure)
                RecoveryState.Recovered
            }
            if (shown == RecoveryState.Recovered) {
                scan = null
                // The recovery committed. Showing the library is separate, and a failure to show it can't undo that.
                try {
                    library.showStored(null)
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                }
            }
            mutableState.update { it.copy(recovery = shown) }
        }
    }

    private suspend fun receipt(attempt: String, copy: TreeCopy): RecoveryResult? = try {
        library.openDatabase().recoveryResult(RecoveryAttempt(attempt, Sha256(copy.digest)))
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        null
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
            finding++
            scan = null
            mutableState.update { it.copy(recovery = RecoveryState.Idle) }
        }
    }

    private fun offer(copies: TreeScan, choices: MutableMap<FoundCopy, TreeCopy>): RecoveryState.Found {
        fun choice(shown: FoundCopy, copy: TreeCopy) = shown.also { choices[it] = copy }
        val schedules = copies.scheduled.entries.map { (id, runs) ->
            val found = runs.distinctBy { it.header.run!!.number }.take(2).map { choice(FoundCopy(id.toString(), it.header.run!!.number, moment(it.header.createdAtMillis)), it) }
            ScheduleCopies(found[0], found.getOrNull(1))
        }
        val madeNow = copies.manual.sortedWith(compareByDescending<TreeCopy> { it.header.createdAtMillis }.thenBy { it.header.id.toString() })
            .distinctBy { it.header.id }.take(2).map { choice(FoundCopy(null, null, moment(it.header.createdAtMillis), it.header.id.toString()), it) }
        val offered = schedules + listOfNotNull(madeNow.firstOrNull()?.let { ScheduleCopies(it, madeNow.getOrNull(1)) })
        return RecoveryState.Found(
            offered.sortedByDescending { it.newest.created.epochMillis },
            copies.problems.values.groupingBy(::fileProblem).eachCount(),
        )
    }

    /** Stops the timer and waits for work that has started, including a copy, before the library closes. */
    suspend fun close() {
        closed = true
        active.value = null
        work.cancelAndJoin()
    }

    private companion object {
        const val MIN_WAIT_MILLIS = 60_000L
        const val MAX_WAIT_MILLIS = 86_400_000L
    }
}

/** How a listing's room reads where old copies are removed by hand. A listing that failed never reads as room. */
internal fun TreeRoom.cleanup() = when (this) {
    TreeRoom.Available -> ManualCleanup.Normal
    TreeRoom.OneLeft -> ManualCleanup.NearLimit
    TreeRoom.Blocked -> ManualCleanup.Blocked
    TreeRoom.Unknown, TreeRoom.Unsupported -> ManualCleanup.Unknown
}

private val treeTimes = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

internal fun treeTime(epochMillis: Long): String = treeTimes.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
