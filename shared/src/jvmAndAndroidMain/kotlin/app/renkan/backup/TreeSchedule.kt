package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.access.TreeAccess
import app.renkan.library.index.BlockingCalls
import app.renkan.library.index.withBlockingCalls
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.library.storage.SnapshotTooLargeException
import app.renkan.reader.ResourceBudget
import java.io.FileNotFoundException
import java.util.Properties
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class TreeCleanup { Clear, Pending, Unknown }
internal enum class TreeSizeLimit { Folder, Copy }

/** [room] and [cleanup] describe the current listing. [sizeLimit] explains a recorded TooLarge result when known. */
internal data class TreeRetention(
    val schedule: DailyStatus,
    val room: TreeRoom,
    val cleanup: TreeCleanup,
    val sizeLimit: TreeSizeLimit?,
)

internal class TreeSchedule(
    private val access: TreeAccess,
    private val documents: (String, BlockingCalls) -> TreeDocuments,
    private val memory: ResourceBudget,
    private val capacity: CopyCapacity,
    private val recoverySpace: () -> Long?,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val secret: suspend () -> RecoverySecret? = { null },
) {
    private val journal = access.journal

    suspend fun status() = withContext(Dispatchers.IO) { journal.read()?.statusOfSchedule() }

    /** Checks a picked folder under the caller's temporary access, without taking a grant. */
    suspend fun folderRoom(tree: String) = access.operations.withLock { inspect(tree).first }

    suspend fun retention(): TreeRetention? = access.operations.withLock {
        withContext(Dispatchers.IO) {
            val settings = journal.read() ?: return@withContext null
            val schedule = checkNotNull(settings.statusOfSchedule())
            val (room, cleanup) = inspect(settings.getProperty("tree"), settings, schedule.retention)
            val limit = TreeSizeLimit.entries.firstOrNull { it.name == settings.getProperty("sizeLimit") }
            TreeRetention(schedule, room, cleanup, limit)
        }
    }

    private suspend fun inspect(tree: String, settings: Properties? = null, keep: Int? = null): Pair<TreeRoom, TreeCleanup> = try {
        if (settings != null) access.requireAccess(tree)
        capacity.reserved(memory) {
            folder(tree, null) {
                val listing = listing()
                val cleanup = when {
                    settings == null || keep == null -> TreeCleanup.Unknown
                    settings.ownedNumbers(listing.copyIds).drop(keep).any { !settings.containsKey("protected.$it") } -> TreeCleanup.Pending
                    else -> TreeCleanup.Clear
                }
                listing.room to cleanup
            }
        }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        val room = if (failure is CopyRefused && failure.reason == CopyResult.TooLarge) TreeRoom.Blocked else TreeRoom.Unknown
        room to TreeCleanup.Unknown
    }

    suspend fun confirm(tree: String, options: DailyOptions, nextDue: Long, acknowledged: Boolean): Uuid {
        require(acknowledged)
        val keyId = if (options.encrypted) requireNotNull(secret()).identifier() else null
        val saved = access.update { current ->
            if (current != null && current.getProperty("tree") == tree) {
                val previous = checkNotNull(current.statusOfSchedule())
                require(previous.encrypted == options.encrypted && previous.secretId == keyId && previous.selection == options.selection)
                current.apply { setProperty("keep", options.retention.toString()) }
            } else {
                Properties().apply {
                    setProperty("tree", tree)
                    startSchedule(nextDue, options, keyId)
                }
            }
        }
        return checkNotNull(saved?.statusOfSchedule()).id
    }

    suspend fun disable() {
        access.replace(null)
    }

    /** Changes the schedule's retention target. Its folder, access, secret and run numbers stay as they are. */
    suspend fun retain(kept: Int) = access.operations.withLock {
        require(kept in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES)
        withContext(Dispatchers.IO) {
            val settings = checkNotNull(journal.read())
            checkNotNull(settings.statusOfSchedule())
            settings.setProperty("keep", kept.toString())
            journal.save(settings)
        }
    }

    suspend fun protect(number: Long) = access.operations.withLock {
        withContext(Dispatchers.IO) {
            val settings = checkNotNull(journal.read())
            require(settings.containsKey("owned.$number"))
            settings.setProperty("protected.$number", "true")
            journal.save(settings)
        }
    }

    private suspend fun <T> folder(tree: String, key: RecoverySecret?, block: TreeFolder.() -> T) = withBlockingCalls { calls ->
        TreeFolder(tree, documents(tree, calls), calls, capacity, key).block()
    }

    /** The caller's foreground scope owns the timer. Cancellation leaves any unverified attempt for restart. */
    suspend fun runWhileOpen(database: LibraryDatabase, report: (CopyResult) -> Unit) {
        while (true) {
            val result = onForeground(database)
            if (result != CopyResult.NotDue) report(result)
            val next = try {
                status()?.nextDue ?: return
            } catch (failure: Exception) {
                val problem = resultOf(failure)
                if (problem != result) report(problem)
                return
            }
            delay((next - now()).coerceIn(60_000L, 86_400_000L))
        }
    }

    /** Makes a copy when one is due or unfinished. Once the operation lock is held, [admitted] can still decline the run. */
    suspend fun onForeground(database: LibraryDatabase, admitted: () -> Boolean = { true }) = access.operations.withLock {
        if (!admitted()) return@withLock CopyResult.NotDue
        withContext(Dispatchers.IO) {
            try {
                val settings = journal.read() ?: return@withContext CopyResult.NotDue
                val schedule = checkNotNull(settings.statusOfSchedule())
                if (!schedule.unfinished && now() < schedule.nextDue) return@withContext CopyResult.NotDue
                capacity.reserved(memory) { settings.execute(schedule, database) }
            } catch (failure: Exception) {
                val result = resultOf(failure)
                try {
                    journal.read()?.report(result, failure.sizeLimit()) ?: result
                } catch (save: Exception) {
                    if (save is CancellationException) throw save
                    result
                }
            }
        }
    }

    private suspend fun Properties.execute(schedule: DailyStatus, database: LibraryDatabase): CopyResult {
        val tree = getProperty("tree")
        access.requireAccess(tree)
        val key = if (schedule.encrypted) secret() else null
        if (schedule.encrypted != (key != null) || key?.identifier() != schedule.secretId) return report(CopyResult.KeyUnavailable)
        if (containsKey("attempt")) {
            val pending = if (containsKey("expected")) {
                val header = CopyHeader(Uuid.parse(getProperty("attempt")), getProperty("time").toLong(), ScheduledRun(schedule.id, getProperty("number").toLong()))
                TreeCopy(tree, getProperty("document"), header, getProperty("expected"))
            } else null
            if (pending != null && folder(tree, key) { pending.id in children() && matches(pending) }) remember(pending)
            return finish(CopyResult.Interrupted)
        }
        if (containsKey("pruning")) {
            folder(tree, key) { prune(this, schedule) }
            return finish(CopyResult.CleanupIncomplete)
        }

        folder(tree, key) {
            requireSpace()
            val listing = listing()
            listing.requireRoom()
            if (stringPropertyNames().count { it.startsWith("owned.") } >= capacity.maxFiles) {
                if (reconcileOwnership(listing.copyIds).size >= capacity.maxFiles) throw CopyRefused(CopyResult.TooLarge)
                journal.save(this@execute)
            }
        }
        val rows = database.backupSnapshot(capacity.limits.snapshot, schedule.selection)
        access.requireAccess(tree)
        val time = now()
        if (time < schedule.nextDue) return CopyResult.NotDue
        val number = Math.incrementExact(getProperty("number").toLong())
        val header = CopyHeader(Uuid.random(), time, ScheduledRun(schedule.id, number))
        var attemptRecorded = false
        fun begin() {
            setProperty("next", nextDaily(time, schedule.nextDue).toString())
            setProperty("number", number.toString())
            setProperty("attempt", header.id.toString())
            setProperty("time", time.toString())
            journal.save(this)
            attemptRecorded = true
        }
        val checked = try {
            folder(tree, key) {
                write(RenkanCopy(header, rows), ::begin) {
                    setProperty("document", it.id)
                    setProperty("expected", it.digest)
                    journal.save(this@execute)
                }
            }
        } catch (failure: Exception) {
            if (!attemptRecorded) throw failure
            return finish(resultOf(failure), sizeLimit = failure.sizeLimit())
        }
        remember(checked)
        finish(CopyResult.Saved, pruning = true)
        return finish(folder(tree, key) { prune(this, schedule) })
    }

    private fun Properties.remember(copy: TreeCopy) {
        val number = checkNotNull(copy.header.run).number
        setProperty("success", copy.header.createdAtMillis.toString())
        setProperty("owned.$number", copy.id)
        setProperty("id.$number", copy.header.id.toString())
        setProperty("time.$number", copy.header.createdAtMillis.toString())
        setProperty("digest.$number", copy.digest)
    }

    private fun Properties.finish(result: CopyResult, pruning: Boolean = false, sizeLimit: TreeSizeLimit? = null): CopyResult {
        for (key in listOf("attempt", "time", "document", "expected")) remove(key)
        if (pruning) setProperty("pruning", "true") else remove("pruning")
        return report(result, sizeLimit)
    }

    private fun Exception.sizeLimit() = when {
        this is CopyRefused && reason == CopyResult.TooLarge -> TreeSizeLimit.Folder
        this is CopyTooLarge || this is SnapshotTooLargeException -> TreeSizeLimit.Copy
        else -> null
    }

    private fun Properties.report(result: CopyResult, sizeLimit: TreeSizeLimit? = null): CopyResult {
        setProperty("result", result.name)
        if (sizeLimit == null) remove("sizeLimit") else setProperty("sizeLimit", sizeLimit.name)
        try {
            journal.save(this)
        } catch (failure: Exception) {
            if (failure is CancellationException || result == CopyResult.Saved) throw failure
        }
        return result
    }

    private fun Properties.forget(number: Long) {
        for (prefix in listOf("owned", "time", "id", "digest", "protected")) remove("$prefix.$number")
    }

    private fun Properties.reconcileOwnership(children: Set<String>) = ownedNumbers(children, forgetMissing = true)

    private fun Properties.ownedNumbers(children: Set<String>, forgetMissing: Boolean = false) =
        stringPropertyNames().filter { it.startsWith("owned.") }.map { it.substringAfter('.').toLong() }
            .filter { number ->
                val present = getProperty("owned.$number") in children
                if (!present && forgetMissing) forget(number)
                present
            }.sortedDescending()

    private fun Properties.prune(folder: TreeFolder, schedule: DailyStatus): CopyResult {
        val keep = schedule.retention ?: return CopyResult.CleanupIncomplete
        val children = try {
            folder.children()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return CopyResult.CleanupIncomplete
        }
        val numbers = reconcileOwnership(children)
        fun owned(number: Long): TreeCopy {
            val header = CopyHeader(Uuid.parse(getProperty("id.$number")), getProperty("time.$number").toLong(), ScheduledRun(schedule.id, number))
            return TreeCopy(getProperty("tree"), getProperty("owned.$number"), header, getProperty("digest.$number"))
        }
        var outcome = CopyResult.Saved
        for (index in numbers.lastIndex downTo keep) {
            val number = numbers[index]
            if (containsKey("protected.$number")) continue
            try {
                val newer = numbers.asSequence().take(index).map(::owned).filter(folder::matches).take(keep)
                val candidate = owned(number)
                if (newer.count() < keep || !folder.matches(candidate)) {
                    outcome = CopyResult.CleanupIncomplete
                    continue
                }
                if (!folder.remove(candidate)) return CopyResult.CleanupIncomplete
                forget(number)
                journal.save(this)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return CopyResult.CleanupIncomplete
            }
        }
        return outcome
    }

    suspend fun discover(tree: String) = access.operations.withLock {
        capacity.reserved(memory) { folder(tree, secret()) { scan() } }
    }

    suspend fun recover(database: LibraryDatabase, choice: TreeCopy, attemptId: String) = access.operations.withLock {
        val attempt = RecoveryAttempt(attemptId, Sha256(choice.digest))
        database.checkRecovery(attempt)?.let { return@withLock it }
        capacity.reserved(memory) {
            val key = secret()
            val copy = folder(choice.tree, key) {
                requireSpace(recoverySpace(), capacity.recoveryBytes)
                readSelected(choice).also { requireSpace(recoverySpace(), capacity.recoveryBytes) }
            }
            database.recover(attempt, copy, capacity.limits.snapshot, Instant.fromEpochMilliseconds(now()))
        }
    }

    private fun resultOf(failure: Exception) = when (failure) {
        is CancellationException -> throw failure
        is CopyRefused -> failure.reason
        is CopyTooLarge, is SnapshotTooLargeException -> CopyResult.TooLarge
        is InvalidCopy, is UnsupportedCopyVersion, is CopyAuthenticationFailed, is SecretRequired -> CopyResult.Invalid
        is FileNotFoundException, is SecurityException -> CopyResult.LostAccess
        else -> CopyResult.Failed
    }
}
