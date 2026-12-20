package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.BackupSelection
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

internal data class DailyOptions(
    val retention: Int,
    val encrypted: Boolean = false,
    val selection: BackupSelection = BackupSelection(),
) {
    init {
        require(retention >= 2)
    }

    companion object {
        const val warning = "Anyone with an unencrypted copy can read your library, including hidden titles and reading history."
    }
}

internal data class DailyStatus(
    val id: Uuid,
    val retention: Int?,
    val encrypted: Boolean,
    val selection: BackupSelection,
    val nextDue: Long,
    val lastSuccess: Long?,
    val result: CopyResult,
    val unfinished: Boolean,
    internal val secretId: String?,
)

internal class DesktopCopyCapacity(val limits: CopyLimits, val heapBytes: Long, val recoveryBytes: Long, val maxFiles: Int) {
    init {
        require(heapBytes > 0 && recoveryBytes > 0 && maxFiles > 0)
    }

    val writeBytes = Math.multiplyExact(Math.addExact(limits.totalBytes, encryptedOverhead), 2L)
}

internal class CopyRefused(val reason: CopyResult) : Exception()

internal fun RecoverySecret.identifier() = JavaDecisionHash().apply { add(export().encodeToByteArray()) }.finish().hex

internal class DesktopSchedule(
    state: Path,
    private val folder: Path,
    private val memory: ResourceBudget,
    private val capacity: DesktopCopyCapacity,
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

    private fun checkSpace(path: Path, bytes: Long) {
        val available = space(path) ?: throw CopyRefused(CopyResult.CapacityUnavailable)
        if (available < bytes) throw CopyRefused(CopyResult.Full)
    }

    private suspend fun <T> reserved(block: suspend () -> T): T {
        val lease = memory.tryReserve(capacity.heapBytes) ?: throw CopyRefused(CopyResult.CapacityUnavailable)
        try {
            return block()
        } finally {
            lease.release()
        }
    }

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
                reserved {
                    if (schedule.encrypted != (schedule.secretId != null)) throw CopyRefused(CopyResult.KeyUnavailable)
                    val protection = if (schedule.encrypted) {
                        secret()?.takeIf { it.identifier() == schedule.secretId } ?: throw CopyRefused(CopyResult.KeyUnavailable)
                    } else CopyProtection.Plain
                    if (schedule.unfinished) return@reserved writer.reconcile(protection as? RecoverySecret)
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
        withContext(Dispatchers.IO) { reserved { writer.discover(secret(), capacity.maxFiles) } }
    }

    suspend fun recover(database: LibraryDatabase, target: Path, choice: CheckedCopy, attempt: String) = operations.withLock {
        check(!closed.isCompleted)
        database.checkRecovery(RecoveryAttempt(attempt, Sha256(choice.digest)))?.let { return@withLock it }
        reserved {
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
