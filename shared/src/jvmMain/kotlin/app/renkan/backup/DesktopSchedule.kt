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
    private val space: (Path) -> Long? = { Files.getFileStore(it).usableSpace },
) {
    private val writer = DesktopBackups(state, folder, capacity.limits)

    private val operations = Mutex()
    private val closed = CompletableDeferred<Unit>()

    suspend fun status() = withContext(Dispatchers.IO) { writer.status() }

    suspend fun confirm(options: DailyOptions, nextDue: Long, acknowledged: Boolean): Uuid = operations.withLock {
        check(!closed.isCompleted)
        require(acknowledged)
        val keyId = if (options.encrypted) requireNotNull(secret()).identifier() else null
        withContext(Dispatchers.IO) { writer.enable(nextDue, options, keyId) }
    }

    suspend fun retain(count: Int) = operations.withLock {
        check(!closed.isCompleted)
        withContext(Dispatchers.IO) { writer.retain(count) }
    }

    private fun checkSpace(path: Path, bytes: Long) = requireSpace(space(path), bytes)

    suspend fun onForeground(database: LibraryDatabase): CopyResult = operations.withLock {
        if (closed.isCompleted) return CopyResult.NotDue
        withContext(Dispatchers.IO) {
            val schedule = try {
                writer.status() ?: return@withContext CopyResult.NotDue
            } catch (failure: Exception) {
                return@withContext writer.resultOf(failure)
            }
            if (!schedule.unfinished && now() < schedule.nextDue) return@withContext CopyResult.NotDue
            try {
                capacity.reserved(memory) {
                    if (schedule.unfinished) return@reserved writer.reconcile(secret())
                    if (schedule.encrypted != (schedule.secretId != null)) throw CopyRefused(CopyResult.KeyUnavailable)
                    val protection = if (schedule.encrypted) {
                        secret()?.takeIf { it.identifier() == schedule.secretId } ?: throw CopyRefused(CopyResult.KeyUnavailable)
                    } else CopyProtection.Plain
                    checkSpace(folder, capacity.writeBytes)
                    val rows = database.backupSnapshot(capacity.limits.snapshot, schedule.selection)
                    val context = currentCoroutineContext()
                    writer.due(schedule, now(), protection, rows) {
                        context.ensureActive()
                        checkSpace(folder, capacity.writeBytes)
                    }
                }
            } catch (failure: Exception) {
                writer.report(schedule, writer.resultOf(failure))
            }
        }
    }

    suspend fun runWhileOpen(database: LibraryDatabase, report: (CopyResult) -> Unit) {
        while (!closed.isCompleted) {
            val result = onForeground(database)
            val next = operations.withLock {
                if (closed.isCompleted) return
                if (result != CopyResult.NotDue) report(result)
                if (closed.isCompleted) return
                try {
                    status()?.nextDue ?: return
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
        withContext(Dispatchers.IO) { capacity.reserved(memory) { writer.discover(secret(), capacity.maxFiles) } }
    }

    suspend fun recover(database: LibraryDatabase, target: Path, choice: CheckedCopy, attempt: String) = operations.withLock {
        check(!closed.isCompleted)
        database.checkRecovery(RecoveryAttempt(attempt, Sha256(choice.digest)))?.let { return@withLock it }
        capacity.reserved(memory) {
            writer.recover(database, choice, attempt, secret(), Instant.fromEpochMilliseconds(now())) {
                checkSpace(target, capacity.recoveryBytes)
            }
        }
    }

    suspend fun close() {
        closed.complete(Unit)
        operations.withLock { }
    }
}
