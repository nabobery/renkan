package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.reader.ResourceBudget
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class DesktopSchedule(
    state: Path,
    private val folder: Path,
    private val memory: ResourceBudget,
    private val capacity: CopyCapacity,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val secret: suspend () -> RecoverySecret? = { null },
    private val space: (Path) -> Long? = ::copySpace,
    private val retryAfter: Long = FAILED_COPY_RETRY_MILLIS,
    private val owned: () -> Boolean = { true },
    private val selected: () -> Boolean = owned,
    staging: Path = state.resolve("staging"),
) {
    private val writer = DesktopBackups(state, folder, capacity.limits, staging)

    private val operations = Mutex()
    private val closed = CompletableDeferred<Unit>()

    /** Until when a copy that failed waits before it is tried again, while this schedule stays open. Held under [operations]. */
    private var retryAt: Long? = null

    suspend fun status() = withContext(Dispatchers.IO) { writer.status() }

    suspend fun confirm(options: DailyOptions, nextDue: Long, acknowledged: Boolean): Uuid = operations.withLock {
        check(!closed.isCompleted)
        require(acknowledged)
        val keyId = if (options.encrypted) requireNotNull(secret()).identifier() else null
        withContext(Dispatchers.IO) { writer.enable(nextDue, options, keyId) }
    }

    /** Starts these records as [previous]'s schedule continued in this folder, owning none of its copies. */
    suspend fun continueFrom(previous: DesktopSchedule) = operations.withLock {
        check(!closed.isCompleted)
        withContext(Dispatchers.IO) { writer.continueFrom(previous.writer) }
    }

    suspend fun retain(count: Int) = operations.withLock {
        check(!closed.isCompleted)
        withContext(Dispatchers.IO) { writer.retain(count) }
    }

    private fun checkSpace(path: Path, bytes: Long) = requireSpace(space(path), bytes)

    /**
     * Makes the copy that is due, or checks an unfinished one. A copy that failed stays due but isn't tried again for
     * [retryAfter], unless other work held the heap it needs, so that nothing was read. A result other than
     * [CopyResult.NotDue] goes to [report] before another run can start, unless the schedule was closed meanwhile.
     * Nothing is done while [owned] says the saved settings no longer run this schedule, as when another window paused
     * or moved it.
     */
    suspend fun onForeground(database: LibraryDatabase, report: (CopyResult) -> Unit = {}): CopyResult = operations.withLock {
        if (closed.isCompleted) return CopyResult.NotDue
        retryAt?.let { if (now() < it) return CopyResult.NotDue }
        if (!withContext(Dispatchers.IO) { owned() }) return CopyResult.NotDue
        var leased = false
        val result = withContext(Dispatchers.IO) {
            val schedule = try {
                writer.statusForCopy() ?: return@withContext CopyResult.NotDue
            } catch (failure: Exception) {
                return@withContext writer.resultOf(failure)
            }
            if (!schedule.unfinished && now() < schedule.nextDue) return@withContext CopyResult.NotDue
            copy(database, schedule, scheduled = true) { leased = true }
        }
        val waits = result in FAILURES && (leased || result != CopyResult.CapacityUnavailable)
        retryAt = if (waits) Math.addExact(now(), retryAfter) else null
        if (result != CopyResult.NotDue && !closed.isCompleted) report(result)
        result
    }

    /**
     * Makes a copy at once, after any run that has started and before the next, whether or not one is due. It isn't one
     * of the schedule's runs, so the schedule never deletes it, and it doesn't change when the schedule tries again after
     * a failure. An unfinished copy is checked instead. [report] is called as in [onForeground]. Nothing is done while
     * [selected] says the saved settings no longer name this schedule, as when another window moved or turned it off.
     */
    suspend fun backUpNow(
        database: LibraryDatabase,
        selected: () -> Boolean = this.selected,
        report: (CopyResult) -> Unit = {},
    ): CopyResult = operations.withLock {
        if (closed.isCompleted) return CopyResult.NotDue
        if (!withContext(Dispatchers.IO) { selected() }) return CopyResult.NotDue
        val result = withContext(Dispatchers.IO) {
            val schedule = try {
                writer.statusForCopy { !closed.isCompleted && selected() } ?: return@withContext CopyResult.NotDue
            } catch (failure: Exception) {
                return@withContext writer.resultOf(failure)
            }
            if (closed.isCompleted) return@withContext CopyResult.NotDue
            copy(database, schedule, scheduled = false, selected)
        }
        if (result != CopyResult.NotDue && !closed.isCompleted) report(result)
        result
    }

    /**
     * Writes and checks one copy of [schedule], within the heap and free space a copy needs. A copy that fails before
     * writing is reported only while [selected] says the saved settings still name this schedule, paused or not.
     */
    private suspend fun copy(
        database: LibraryDatabase,
        schedule: DailyStatus,
        scheduled: Boolean,
        selected: () -> Boolean = this.selected,
        leased: () -> Unit = {},
    ): CopyResult = try {
        capacity.reserved(memory) {
            leased()
            if (schedule.unfinished) return@reserved writer.reconcile(secret())
            if (schedule.encrypted != (schedule.secretId != null)) throw CopyRefused(CopyResult.KeyUnavailable)
            val protection = if (schedule.encrypted) {
                secret()?.takeIf { it.identifier() == schedule.secretId } ?: throw CopyRefused(CopyResult.KeyUnavailable)
            } else CopyProtection.Plain
            withContext(Dispatchers.IO) { StagedSnapshot.clean(writer.staging) }
            checkSpace(folder, 1)
            checkSpace(writer.staging, 1)
            val context = currentCoroutineContext()
            writer.stage(schedule, selected) { attempt ->
                StagedSnapshot.take(writer.staging, database, capacity.limits, schedule.selection).use { rows ->
                    if (!(if (scheduled) owned() else selected())) return@stage CopyResult.NotDue
                    if (protection is RecoverySecret && copyBytes(rows, scheduled) > capacity.limits.encryptedTotal) throw CopyRefused(CopyResult.TooLarge)
                    writer.publish(attempt, now(), scheduled, protection, rows) {
                        context.ensureActive()
                        checkSpace(folder, capacity.writeBytes(rows, scheduled))
                    }
                }
            }
        }
    } catch (failure: Exception) {
        val result = writer.resultOf(failure)
        if (selected()) writer.report(schedule, result) else CopyResult.NotDue
    }

    suspend fun runWhileOpen(database: LibraryDatabase, report: (CopyResult) -> Unit) {
        while (!closed.isCompleted) {
            val result = onForeground(database, report)
            val next = operations.withLock {
                if (closed.isCompleted) return
                try {
                    val due = status()?.nextDue ?: return
                    maxOf(due, retryAt ?: due)
                } catch (failure: Exception) {
                    val problem = writer.resultOf(failure)
                    if (problem != result) report(problem)
                    return
                }
            }
            val wait = (next - now()).coerceIn(60_000L, 86_400_000L)
            withTimeoutOrNull(wait) { closed.await() }
        }
    }

    suspend fun discover(): CopyScan = operations.withLock {
        check(!closed.isCompleted)
        val context = currentCoroutineContext()
        withContext(Dispatchers.IO) { capacity.reserved(memory) { writer.discover(secret(), capacity.maxFiles) { context.ensureActive() } } }
    }

    suspend fun recover(database: LibraryDatabase, target: Path, choice: CheckedCopy, attempt: String) = operations.withLock {
        check(!closed.isCompleted)
        database.checkRecovery(RecoveryAttempt(attempt, Sha256(choice.digest)))?.let { return@withLock it }
        capacity.reserved(memory) {
            val size = withContext(Dispatchers.IO) { Files.size(choice.path) }
            writer.recover(database, choice, attempt, secret(), Instant.fromEpochMilliseconds(now())) { staged ->
                checkSpace(target, capacity.recoveryBytes)
                if (!staged) checkSpace(writer.staging, size)
            }
        }
    }

    suspend fun close() {
        closed.complete(Unit)
        operations.withLock { }
    }

    private companion object {
        val FAILURES = setOf(
            CopyResult.KeyUnavailable, CopyResult.CapacityUnavailable, CopyResult.TooLarge, CopyResult.Full,
            CopyResult.LostAccess, CopyResult.Invalid, CopyResult.Failed,
        )
    }
}
