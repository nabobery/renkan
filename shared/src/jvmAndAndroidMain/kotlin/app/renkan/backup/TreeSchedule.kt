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

/** After a copy that didn't save, the first wait before the schedule tries again. It doubles after each failure in a row, up to a day. */
internal const val FIRST_RETRY_MILLIS = 60 * 60 * 1000L

/**
 * When a copy may be tried again after a result. [Cleared] follows a saved copy. [Soon] follows a refusal that wrote
 * nothing and that the person clears in the folder, or other work holding the heap, so the next check of the timer tries
 * again. [Later] follows every other failure, a full folder or file limit found after a document was created included,
 * and waits [retryWait], since each such try can leave a file behind.
 */
private enum class NextTry { Cleared, Soon, Later }

private const val DAY_MILLIS = 86_400_000L

/** How long the schedule waits after [failures] failures in a row. */
internal fun retryWait(failures: Int): Long = minOf(FIRST_RETRY_MILLIS shl (failures.coerceIn(1, 6) - 1), DAY_MILLIS)

/** The schedule as its records say, due no earlier than a wait after a failure allows. */
private fun Properties.treeStatus(): DailyStatus? {
    val status = statusOfSchedule() ?: return null
    val retry = getProperty("retry")?.toLongOrNull() ?: return status
    return if (retry > status.nextDue) status.copy(nextDue = retry) else status
}

/**
 * What names the copy these records leave unfinished: the schedule with its attempt, or with the cleanup left after a
 * verified copy, which has an id of its own. Null when they leave none.
 */
internal fun Properties.unfinishedAttempt(): String? {
    val status = statusOfSchedule()?.takeIf { it.unfinished } ?: return null
    return "${status.id}/${getProperty("attempt") ?: "cleanup/${getProperty("pruning")}"}"
}

/** The records no longer name the unfinished copy a person agreed to forget. */
internal class UnfinishedCopyChanged : Exception()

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

    suspend fun status() = withContext(Dispatchers.IO) { journal.read()?.treeStatus() }

    /** Checks a picked folder under the caller's temporary access, without taking a grant. */
    suspend fun folderRoom(tree: String) = access.operations.withLock { inspect(tree).first }

    suspend fun retention(): TreeRetention? = access.operations.withLock {
        withContext(Dispatchers.IO) {
            val settings = journal.read() ?: return@withContext null
            val schedule = checkNotNull(settings.treeStatus())
            val (room, cleanup) = inspect(settings.getProperty("tree"), settings, schedule.retention)
            val limit = TreeSizeLimit.entries.firstOrNull { it.name == settings.getProperty("sizeLimit") }
            TreeRetention(schedule, room, cleanup, limit)
        }
    }

    /** A folder that can't take copies reads as [TreeRoom.Unsupported] without the heap, which other work may hold. */
    private suspend fun inspect(tree: String, settings: Properties? = null, keep: Int? = null): Pair<TreeRoom, TreeCleanup> = try {
        if (settings != null) access.requireAccess(tree)
        if (!folder(tree, null) { supportsCopies }) {
            TreeRoom.Unsupported to TreeCleanup.Unknown
        } else capacity.reserved(memory) {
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
                // Renewed access is the person's answer to a failure, so the next copy needn't wait.
                current.apply {
                    setProperty("keep", options.retention.toString())
                    remove("retry")
                    remove("failures")
                }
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

    /**
     * Turns the schedule off and forgets the unfinished copy [attempt] names, as [disable] does, only while the records
     * still name it or already read as off. Every file stays in the folder. Throws [UnfinishedCopyChanged] otherwise.
     */
    suspend fun abandon(attempt: String) {
        access.update { current ->
            if (current != null && current.unfinishedAttempt() != attempt) throw UnfinishedCopyChanged()
            null
        }
    }

    /** Whether a copy is being made or checked, which can finish or replace an unfinished attempt. */
    @Volatile var writing = false
        private set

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

    /**
     * Makes a copy when one is due or unfinished. Once the operation lock is held, [admitted] can still decline the run.
     * A copy that didn't save stays due, and waits [retryWait] before it is tried again, unless it waited for the heap or
     * for room the person makes in the folder. An unfinished copy is checked whenever this runs.
     */
    suspend fun onForeground(database: LibraryDatabase, admitted: () -> Boolean = { true }) = access.operations.withLock {
        if (!admitted()) return@withLock CopyResult.NotDue
        writing = true
        try {
            copyIfDue(database)
        } finally {
            writing = false
        }
    }

    private suspend fun copyIfDue(database: LibraryDatabase) = withContext(Dispatchers.IO) {
        var leased = false
        try {
            val settings = journal.read() ?: return@withContext CopyResult.NotDue
            val schedule = checkNotNull(settings.treeStatus())
            if (!schedule.unfinished && now() < schedule.nextDue) return@withContext CopyResult.NotDue
            capacity.reserved(memory) {
                leased = true
                settings.execute(schedule, database)
            }
        } catch (failure: Exception) {
            val result = resultOf(failure)
            val limit = failure.sizeLimit()
            val byHand = result == CopyResult.Full || limit == TreeSizeLimit.Folder
            try {
                journal.read()?.report(result, limit, if (!leased || byHand) NextTry.Soon else NextTry.Later) ?: result
            } catch (save: Exception) {
                if (save is CancellationException) throw save
                result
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
            if (pending != null && folder(tree, key) { pending.id in children() && matches(pending) }) {
                remember(pending)
                return finish(CopyResult.Interrupted, next = NextTry.Cleared)
            }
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
        var documentCreated = false
        fun begin() {
            setProperty("number", number.toString())
            setProperty("attempt", header.id.toString())
            setProperty("time", time.toString())
            journal.save(this)
            attemptRecorded = true
        }
        val checked = try {
            folder(tree, key) {
                write(RenkanCopy(header, rows), ::begin, creating = { documentCreated = true }) {
                    setProperty("document", it.id)
                    setProperty("expected", it.digest)
                    journal.save(this@execute)
                }
            }
        } catch (failure: Exception) {
            if (!attemptRecorded) throw failure
            val result = resultOf(failure)
            val limit = failure.sizeLimit()
            val byHand = !documentCreated && (result == CopyResult.Full || limit == TreeSizeLimit.Folder)
            return finish(result, sizeLimit = limit, next = if (byHand) NextTry.Soon else NextTry.Later)
        }
        remember(checked)
        finish(CopyResult.Saved, pruning = true)
        return finish(folder(tree, key) { prune(this, schedule) })
    }

    /** Records [copy] as verified, which makes the next copy due a day after [copy] was made. */
    private fun Properties.remember(copy: TreeCopy) {
        val number = checkNotNull(copy.header.run).number
        setProperty("next", Math.addExact(copy.header.createdAtMillis, DAY_MILLIS).toString())
        setProperty("success", copy.header.createdAtMillis.toString())
        setProperty("owned.$number", copy.id)
        setProperty("id.$number", copy.header.id.toString())
        setProperty("time.$number", copy.header.createdAtMillis.toString())
        setProperty("digest.$number", copy.digest)
    }

    private fun Properties.finish(
        result: CopyResult,
        pruning: Boolean = false,
        sizeLimit: TreeSizeLimit? = null,
        next: NextTry = nextTryAfter(result),
    ): CopyResult {
        for (key in listOf("attempt", "time", "document", "expected")) remove(key)
        if (pruning) setProperty("pruning", Uuid.random().toString()) else remove("pruning")
        return report(result, sizeLimit, next)
    }

    /** Pruning runs only once a copy is saved, so its results clear the wait too. */
    private fun nextTryAfter(result: CopyResult) =
        if (result == CopyResult.Saved || result == CopyResult.CleanupIncomplete) NextTry.Cleared else NextTry.Later

    private fun Exception.sizeLimit() = when {
        this is CopyRefused && reason == CopyResult.TooLarge -> TreeSizeLimit.Folder
        this is CopyTooLarge || this is SnapshotTooLargeException -> TreeSizeLimit.Copy
        else -> null
    }

    private fun Properties.report(result: CopyResult, sizeLimit: TreeSizeLimit? = null, next: NextTry = nextTryAfter(result)): CopyResult {
        setProperty("result", result.name)
        if (sizeLimit == null) remove("sizeLimit") else setProperty("sizeLimit", sizeLimit.name)
        when (next) {
            NextTry.Cleared -> {
                remove("retry")
                remove("failures")
            }
            NextTry.Soon -> remove("retry")
            NextTry.Later -> {
                val failures = ((getProperty("failures")?.toIntOrNull() ?: 0).coerceIn(0, 31)) + 1
                setProperty("failures", failures.toString())
                setProperty("retry", Math.addExact(now(), retryWait(failures)).toString())
            }
        }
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

    /** Forgets the copies no longer in [children], except one a claim moved out, whose records stay until it is settled. */
    private fun Properties.reconcileOwnership(children: Set<String>) = ownedNumbers(children, forgetMissing = true)

    private fun Properties.ownedNumbers(children: Set<String>, forgetMissing: Boolean = false): List<Long> {
        val claimed = getProperty("claim.number")?.toLongOrNull()
        return stringPropertyNames().filter { it.startsWith("owned.") }.map { it.substringAfter('.').toLong() }
            .filter { number ->
                val present = getProperty("owned.$number") in children
                if (!present && forgetMissing && number != claimed) forget(number)
                present
            }.sortedDescending()
    }

    /**
     * Deletes verified copies beyond the count kept, oldest first. Each one is claimed: the claim is recorded, the copy
     * is moved into the claim folder, the id the move returns is recorded, and only that document is deleted, once it
     * reads as the copy and, checked just before, newer intact copies still make up the count. A claim an earlier
     * cleanup left is settled first, while its copy's records, protection included, are still kept.
     */
    private fun Properties.prune(folder: TreeFolder, schedule: DailyStatus): CopyResult {
        val keep = schedule.retention ?: return CopyResult.CleanupIncomplete
        val children = try {
            folder.cleanupCopies()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return CopyResult.CleanupIncomplete
        }
        fun owned(number: Long): TreeCopy {
            val header = CopyHeader(Uuid.parse(getProperty("id.$number")), getProperty("time.$number").toLong(), ScheduledRun(schedule.id, number))
            return TreeCopy(getProperty("tree"), getProperty("owned.$number"), header, getProperty("digest.$number"))
        }
        var numbers = ownedNumbers(children)
        /** Whether [keep] intact copies newer than run [number] remain. */
        fun retained(number: Long) = numbers.asSequence().filter { it > number }.map(::owned).filter(folder::matches).take(keep).count() >= keep
        var outcome = CopyResult.Saved
        try {
            if (containsKey("claim")) {
                when (settleClaim(folder, ::owned, ::retained)) {
                    Claim.Waiting -> return CopyResult.CleanupIncomplete
                    Claim.Kept -> outcome = CopyResult.CleanupIncomplete
                    Claim.Deleted, Claim.Unclaimed -> {}
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return CopyResult.CleanupIncomplete
        }
        numbers = reconcileOwnership(children)
        for (index in numbers.lastIndex downTo keep) {
            val number = numbers[index]
            if (containsKey("protected.$number")) continue
            try {
                val candidate = owned(number)
                if (!retained(number) || !folder.matches(candidate)) {
                    outcome = CopyResult.CleanupIncomplete
                    continue
                }
                if (!folder.claimable(candidate)) return CopyResult.CleanupIncomplete
                setProperty("claim", Uuid.random().toString())
                setProperty("claim.number", number.toString())
                journal.save(this)
                val claims = folder.claimFolder(getProperty("cleanupFolder")) {
                    setProperty("cleanupFolder", it)
                    journal.save(this)
                }
                val result = if (claims == null) Claim.Unclaimed else folder.move(candidate, claims)?.let { moved ->
                    setProperty("claim.moved", moved)
                    journal.save(this)
                    folder.settle(moved, candidate.digest) { retained(number) }
                } ?: folder.unmoved(candidate)
                if (result == Claim.Waiting) return CopyResult.CleanupIncomplete
                resolve(number, result)
                if (result != Claim.Deleted) return CopyResult.CleanupIncomplete
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return CopyResult.CleanupIncomplete
            }
        }
        return outcome
    }

    /**
     * Settles the claim an earlier cleanup recorded. Without the moved document's id, nothing is deleted. A copy the
     * person protected after it was moved stays in the claim folder.
     */
    private fun Properties.settleClaim(folder: TreeFolder, owned: (Long) -> TreeCopy, retained: (Long) -> Boolean): Claim {
        val number = getProperty("claim.number")?.toLongOrNull()?.takeIf { containsKey("owned.$it") }
        if (number == null) {
            unclaim()
            return Claim.Kept
        }
        val copy = owned(number)
        val moved = getProperty("claim.moved")
        val result = when {
            moved == null -> folder.unmoved(copy)
            containsKey("protected.$number") -> Claim.Kept
            else -> folder.settle(moved, copy.digest) { retained(number) }
        }
        if (result != Claim.Waiting) resolve(number, result)
        return result
    }

    /** Saves what became of the claimed run [number]. Its records go unless it is still at the top of the tree. */
    private fun Properties.resolve(number: Long, result: Claim) {
        if (result != Claim.Unclaimed) forget(number)
        unclaim()
    }

    /** Saves that no copy is claimed. */
    private fun Properties.unclaim() {
        for (key in listOf("claim", "claim.number", "claim.moved")) remove(key)
        journal.save(this)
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
        is FolderGone -> CopyResult.FolderGone
        is SecretLost -> CopyResult.KeyLost
        is FileNotFoundException, is SecurityException -> CopyResult.LostAccess
        else -> CopyResult.Failed
    }
}
