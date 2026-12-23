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
                writer.status() ?: return@withContext CopyResult.NotDue
            } catch (failure: Exception) {
                return@withContext writer.resultOf(failure)
            }
            if (!schedule.unfinished && now() < schedule.nextDue) return@withContext CopyResult.NotDue
            try {
                capacity.reserved(memory) {
                    leased = true
                    if (schedule.unfinished) return@reserved writer.reconcile(secret())
                    if (schedule.encrypted != (schedule.secretId != null)) throw CopyRefused(CopyResult.KeyUnavailable)
                    val protection = if (schedule.encrypted) {
                        secret()?.takeIf { it.identifier() == schedule.secretId } ?: throw CopyRefused(CopyResult.KeyUnavailable)
                    } else CopyProtection.Plain
                    withContext(Dispatchers.IO) { StagedSnapshot.clean(writer.staging) }
                    checkSpace(folder, 1)
                    checkSpace(writer.staging, 1)
                    val context = currentCoroutineContext()
                    StagedSnapshot.take(writer.staging, database, capacity.limits, schedule.selection).use { rows ->
                        if (!owned()) return@reserved CopyResult.NotDue
                        writer.due(schedule, now(), protection, rows) {
                            context.ensureActive()
                            checkSpace(folder, capacity.writeBytes(rows))
                        }
                    }
                }
            } catch (failure: Exception) {
                writer.report(schedule, writer.resultOf(failure))
            }
        }
        val waits = result in FAILURES && (leased || result != CopyResult.CapacityUnavailable)
        retryAt = if (waits) Math.addExact(now(), retryAfter) else null
        if (result != CopyResult.NotDue && !closed.isCompleted) report(result)
        result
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
