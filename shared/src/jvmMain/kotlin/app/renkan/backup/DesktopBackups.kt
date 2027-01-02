package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.SnapshotTooLargeException
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Properties
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

private val writers = Any()

// The library lock admits one process. Its windows share these attempts under writers while SQLite reads suspend.
private val liveSnapshots = mutableMapOf<String, Job>()

/** What a schedule keeps when it moves to another destination. Ownership of copies, results and attempts stay behind. */
private val CONTINUED = listOf("schedule", "encrypted", "secretId", "notes", "searches", "next", "keep", "number", "success")

/**
 * [state] is a private, per-destination directory outside the folder containing the copies. Snapshots and recoveries
 * are staged privately in [staging], which is also outside that folder.
 */
internal class DesktopBackups(
    private val state: Path,
    private val destination: DesktopDestination,
    private val limits: CopyLimits,
    val staging: Path = state.resolve("staging"),
) {
    constructor(state: Path, folder: Path, limits: CopyLimits, staging: Path = state.resolve("staging")) :
        this(state, DesktopDestination(folder), limits, staging)

    private val files = RenkanFiles(limits)
    private val journal = state.resolve("runs.properties")
    private val folder = destination.folder.toAbsolutePath().normalize().toString()

    fun enable(nextDue: Long, retention: Int, secret: RecoverySecret? = null): Uuid =
        enable(nextDue, DailyOptions(retention, encrypted = secret != null), secret?.identifier())

    fun enable(nextDue: Long, options: DailyOptions, keyId: String?): Uuid {
        return locked {
            check(getProperty("schedule") == null)
            val id = startSchedule(nextDue, options, keyId)
            save()
            id
        }
    }

    /**
     * Starts these records as [previous]'s schedule continued at this destination: the same schedule, settings, next due
     * time, last success and run numbers, with no copy here that it may delete. [previous] must have nothing unfinished.
     */
    fun continueFrom(previous: DesktopBackups) {
        val carried = previous.locked {
            check(getProperty("schedule") != null && !unfinished)
            CONTINUED.mapNotNull { key -> getProperty(key)?.let { key to it } }
        }
        locked {
            check(getProperty("schedule") == null)
            for ((key, value) in carried) setProperty(key, value)
            save()
        }
    }

    fun status(): DailyStatus? = locked { statusOfSchedule() }

    suspend fun statusForCopy(waitWhileSelected: (() -> Boolean)? = null): DailyStatus? {
        while (true) {
            val (status, active) = locked { statusOfSchedule() to liveSnapshots[getProperty("attempt")] }
            if (active == null) return status
            if (waitWhileSelected == null) return null
            active.join()
            if (!waitWhileSelected()) return null
        }
    }

    fun report(expected: DailyStatus, result: CopyResult) = reportFailures {
        locked {
            if (expected != statusOfSchedule()) return@locked CopyResult.NotDue
            setProperty("result", result.name)
            save()
            result
        }
    }

    fun retain(count: Int) {
        require(count >= 2)
        locked {
            check(getProperty("schedule") != null)
            setProperty("keep", count.toString())
            save()
        }
    }

    fun protect(number: Long) {
        locked {
            require(containsKey("owned.$number"))
            setProperty("protected.$number", "true")
            save()
        }
    }

    fun discover(secret: RecoverySecret? = null, maxFiles: Int = Int.MAX_VALUE, active: () -> Unit = {}) =
        destination.scan(files, secret, maxFiles, active)

    /**
     * Copies the chosen file privately while checking it, then recovers it in one write that reads only that private
     * copy. The private copy is deleted afterwards, whatever happened, or left for the next private file in [staging]
     * if it can't be deleted yet.
     */
    suspend fun recover(
        database: LibraryDatabase,
        copy: CheckedCopy,
        attemptId: String,
        secret: RecoverySecret?,
        at: Instant,
        checkCapacity: (staged: Boolean) -> Unit = {},
    ): RecoveryResult {
        val attempt = RecoveryAttempt(attemptId, Sha256(copy.digest))
        database.checkRecovery(attempt)?.let { return it }
        var staged: Path? = null
        val context = currentCoroutineContext()
        val active = { context.ensureActive() }
        try {
            val file = withContext(Dispatchers.IO) {
                StagedSnapshot.clean(staging)
                checkCapacity(false)
                StagedSnapshot.privateFile(staging, StagedSnapshot.RECOVERY).also { staged = it }.also { file ->
                    destination.stageSelected(copy, files, secret, file, active)
                    checkCapacity(true)
                }
            }
            return database.recover(attempt, limits.snapshot, at, ::JavaDecisionHash) { visit ->
                val digest = MessageDigest.getInstance("SHA-256")
                val header = DigestInputStream(Files.newInputStream(file).buffered(1 shl 16), digest).use { files.read(it, secret, active, visit) }
                valid(header == copy.header && digest.digest().toHexString() == copy.digest)
            }
        } finally {
            staged?.let { withContext(NonCancellable + Dispatchers.IO) { StagedSnapshot.deletePrivate(it) } }
        }
    }

    /** Leaves the file unowned if the key needed to check an interrupted attempt is no longer available. */
    fun abandonInterruptedAttempt() = reportFailures {
        locked {
            check(containsKey("attempt") && getProperty("attempt") !in liveSnapshots)
            finish(getProperty("pendingResult")?.let(CopyResult::valueOf) ?: CopyResult.Interrupted)
        }
    }

    fun lastSuccess(): Long? = locked { getProperty("success")?.toLong() }

    fun reconcile(secret: RecoverySecret? = null) = reportFailures { locked { recover(secret) } }

    fun due(now: Long, protection: CopyProtection, snapshot: () -> List<BackupRow>) = run(now, protection, inMemory(snapshot), scheduled = true)

    fun manual(now: Long, protection: CopyProtection, snapshot: () -> List<BackupRow>) = run(now, protection, inMemory(snapshot), scheduled = false)

    private fun inMemory(snapshot: () -> List<BackupRow>): (CopyHeader) -> CopyRecords = { header -> files.encode(RenkanCopy(header, snapshot())) }

    class SnapshotAttempt(val schedule: DailyStatus) {
        val id = Uuid.random()
    }

    /**
     * Records an attempt before reading SQLite. Only publication assigns a time and a scheduled run number.
     * Call in the scope of one copy so waiting windows join it through release of its memory reservation.
     */
    suspend fun stage(expected: DailyStatus, selected: () -> Boolean, block: suspend (SnapshotAttempt) -> CopyResult): CopyResult {
        val attempt = SnapshotAttempt(expected)
        val key = attempt.id.toString()
        val copy = currentCoroutineContext().job
        var started = false
        try {
            val result = try {
                started = locked {
                    if (unfinished || !matches(expected)) return@locked false
                    liveSnapshots[key] = copy
                    setProperty("attempt", key)
                    save()
                    true
                }
                if (!started) return CopyResult.NotDue
                block(attempt)
            } catch (failure: CancellationException) {
                runCatching { endSnapshot(attempt, CopyResult.NotDue, started) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            } catch (failure: Exception) {
                if (selected()) resultOf(failure) else CopyResult.NotDue
            }
            if (result == CopyResult.Saved || result == CopyResult.CleanupIncomplete) return result
            return try {
                endSnapshot(attempt, result, started)
            } catch (failure: Exception) {
                val reason = resultOf(failure)
                if (selected()) reason else CopyResult.NotDue
            }
        } finally {
            synchronized(writers) { liveSnapshots.remove(key) }
        }
    }

    private fun Properties.matches(expected: DailyStatus) = expected == statusOfSchedule()?.copy(result = expected.result)

    private fun endSnapshot(attempt: SnapshotAttempt, result: CopyResult, started: Boolean) = locked {
        if (getProperty("attempt") == attempt.id.toString() && !containsKey("time")) {
            remove("attempt")
        } else if (started || result == CopyResult.NotDue) {
            return@locked result
        } else if (statusOfSchedule() != attempt.schedule) {
            return@locked CopyResult.NotDue
        }
        val outcome = if (matches(attempt.schedule)) result else CopyResult.NotDue
        if (outcome != CopyResult.NotDue) setProperty("result", outcome.name)
        save()
        outcome
    }

    fun publish(
        attempt: SnapshotAttempt,
        now: Long,
        scheduled: Boolean,
        protection: CopyProtection,
        rows: CopyRecords,
        checkCapacity: () -> Unit,
    ) = run(now, protection, { rows }, scheduled, attempt, checkCapacity)

    private fun run(
        now: Long,
        protection: CopyProtection,
        records: (CopyHeader) -> CopyRecords,
        scheduled: Boolean,
        snapshot: SnapshotAttempt? = null,
        checkCapacity: () -> Unit = {},
    ) = reportFailures {
        locked {
            val secret = protection as? RecoverySecret
            if (snapshot != null) {
                if (getProperty("attempt") != snapshot.id.toString() || containsKey("time")) return@locked CopyResult.NotDue
                remove("attempt")
                if (unfinished || !matches(snapshot.schedule)) return@locked CopyResult.NotDue
            } else if (unfinished) return@locked recover(secret)
            val run = if (scheduled) {
                val due = getProperty("next")?.toLong() ?: return@locked CopyResult.NotDue
                if (now < due) return@locked CopyResult.NotDue
                val secretId = getProperty("secretId")
                if (getProperty("encrypted")?.toBooleanStrictOrNull() != (secret != null) ||
                    secretId != secret?.identifier()
                ) {
                    return@locked finish(CopyResult.KeyUnavailable)
                }
                try {
                    checkCapacity()
                } catch (failure: Exception) {
                    return@locked finish(resultOf(failure))
                }
                val number = Math.incrementExact(getProperty("number").toLong())
                setProperty("number", number.toString())
                ScheduledRun(Uuid.parse(getProperty("schedule")), number)
            } else {
                try {
                    checkCapacity()
                } catch (failure: Exception) {
                    return@locked finish(resultOf(failure))
                }
                null
            }
            val header = CopyHeader(snapshot?.id ?: Uuid.random(), now, run)
            val cleanup = Uuid.random()
            setProperty("cleanup", cleanup.toString())
            setProperty("attempt", header.id.toString())
            setProperty("time", now.toString())
            if (run != null) setProperty("run", run.number.toString())
            save()
            val checked = try {
                destination.write(files, header, records(header), protection, cleanup, staged = { key ->
                    setProperty("stagingIdentity", key)
                    save()
                }) {
                    setProperty("expected", it.digest)
                    if (it.path != destination.path(header.id)) setProperty("size", Files.size(it.path).toString())
                    remove("identity")
                    it.identity?.let { key -> setProperty("identity", key) }
                    save()
                }
            } catch (publication: FailedPublication) {
                val result = resultOf(publication.failure)
                setProperty("failedPublication", publication.identity)
                setProperty("pendingResult", result.name)
                save()
                return@locked finish(result)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                return@locked finish(resultOf(failure))
            }
            val result = success(checked)
            if (run != null && result == CopyResult.Saved) prune(secret) else result
        }
    }

    private fun Properties.recover(secret: RecoverySecret?): CopyResult {
        if (getProperty("attempt") in liveSnapshots) return CopyResult.NotDue
        val result = reportFailures { recoverPending(secret) }
        if (unfinished && getProperty("result") != result.name) {
            setProperty("result", result.name)
            save()
        }
        return result
    }

    private fun Properties.recoverPending(secret: RecoverySecret?): CopyResult {
        getProperty("pendingResult")?.let { return finish(CopyResult.valueOf(it)) }
        val attempt = getProperty("attempt")
        if (attempt != null) {
            val id = Uuid.parse(attempt)
            val expected = getProperty("expected") ?: return finish(CopyResult.Interrupted)
            val size = getProperty("size")?.toLongOrNull()?.takeIf { it > 0 } ?: return finish(CopyResult.Interrupted)
            val identity = getProperty("identity") ?: return finish(CopyResult.Interrupted)
            val path = destination.path(id)
            val copy = try {
                if (destination.identity(path) != identity) return finish(CopyResult.Interrupted)
                destination.checkFile(path, files, secret)
            } catch (failure: Exception) {
                if (failure is SecretRequired || failure is CopyAuthenticationFailed) {
                    if (!destination.matches(path, expected, size)) return finish(CopyResult.Interrupted)
                    return CopyResult.KeyUnavailable
                }
                when (failure) {
                    is InvalidCopy, is CopyTooLarge, is NoSuchFileException, is NonRegularCopy, is UnsupportedCopyVersion -> null
                    else -> throw failure
                }
            }
            val run = getProperty("run")?.let { ScheduledRun(Uuid.parse(getProperty("schedule")), it.toLong()) }
            if (copy != null && copy.digest == expected && copy.header == CopyHeader(id, getProperty("time").toLong(), run) &&
                copy.identity == identity
            ) {
                destination.syncDirectory()
                return success(copy, interrupted = true)
            }
            return finish(CopyResult.Interrupted)
        }
        if (containsKey("pruning")) {
            val deleting = getProperty("deleting")?.toLong()
            if (deleting != null) {
                val id = Uuid.parse(getProperty("owned.$deleting"))
                val target = destination.path(id)
                val cleanup = getProperty("cleanup")
                if (cleanup != null) {
                    val restored = cleanupResult {
                        destination.reconcileCleanup(
                            Uuid.parse(cleanup), id, staging = null, published = getProperty("key.$deleting"), restorePublished = true,
                        )
                    }
                    if (restored == CleanupResult.Retry) return retryCleanup()
                }
                if (Files.notExists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) forget(deleting)
            }
            return finish(CopyResult.CleanupIncomplete)
        }
        return getProperty("result")?.let(CopyResult::valueOf) ?: CopyResult.NotDue
    }

    private fun Properties.success(checked: CheckedCopy, interrupted: Boolean = false): CopyResult {
        val run = checked.header.run
        val last = getProperty("success")?.toLong()
        if (last == null || last < checked.header.createdAtMillis) setProperty("success", checked.header.createdAtMillis.toString())
        if (run != null) {
            setProperty("next", nextDaily(checked.header.createdAtMillis, getProperty("next").toLong()).toString())
            val key = "owned.${run.number}"
            setProperty(key, checked.header.id.toString())
            setProperty("digest.${run.number}", checked.digest)
            checked.identity?.let { setProperty("key.${run.number}", it) }
        }
        return finish(if (interrupted) CopyResult.Interrupted else CopyResult.Saved, pruning = run != null && !interrupted)
    }

    private fun Properties.retryCleanup(): CopyResult {
        setProperty("result", CopyResult.CleanupIncomplete.name)
        save()
        return CopyResult.CleanupIncomplete
    }

    private fun cleanupResult(block: () -> CleanupResult) = try {
        block()
    } catch (_: IOException) {
        CleanupResult.Retry
    } catch (_: SecurityException) {
        CleanupResult.Retry
    } catch (_: UnsupportedOperationException) {
        CleanupResult.Retry
    } catch (_: java.nio.file.DirectoryIteratorException) {
        CleanupResult.Retry
    }

    private fun Properties.finish(result: CopyResult, pruning: Boolean = false): CopyResult {
        val cleaned = cleanupResult { cleanAttempt() }
        if (cleaned == CleanupResult.Retry) {
            setProperty("pendingResult", result.name)
            return retryCleanup()
        }
        val outcome = if (cleaned == CleanupResult.Replaced) CopyResult.CleanupIncomplete else result
        val keys = listOf(
            "attempt", "time", "run", "expected", "identity", "stagingIdentity", "size",
            "deleting", "cleanup", "pendingResult", "failedPublication",
        )
        for (key in keys) remove(key)
        if (pruning && outcome == CopyResult.Saved) setProperty("pruning", "true") else remove("pruning")
        setProperty("result", outcome.name)
        save()
        return outcome
    }

    private fun Properties.cleanAttempt(): CleanupResult {
        val staging = getProperty("stagingIdentity")
        val failed = getProperty("failedPublication")
        if (staging == null && failed == null) return CleanupResult.Complete
        val id = Uuid.parse(getProperty("attempt"))
        val cleanup = getProperty("cleanup")?.let(Uuid::parse) ?: Uuid.random().also {
            setProperty("cleanup", it.toString())
            save()
        }
        val reconciled = destination.reconcileCleanup(cleanup, id, staging, failed ?: getProperty("identity"))
        if (reconciled == CleanupResult.Retry) return reconciled
        if (destination.discardAttempt(id, staging, failed, cleanup) == CleanupResult.Retry) return CleanupResult.Retry
        return reconciled
    }

    private fun Properties.forget(number: Long) {
        remove("owned.$number")
        remove("digest.$number")
        remove("key.$number")
        remove("deleting")
        remove("cleanup")
    }

    private fun Properties.prune(secret: RecoverySecret?): CopyResult {
        val keep = getProperty("keep")?.toIntOrNull()
        if (keep == null || keep < 2) return finish(CopyResult.CleanupIncomplete)
        val numbers = stringPropertyNames().filter { it.startsWith("owned.") }.map { it.substringAfter('.').toLong() }.sortedDescending()
        var result = CopyResult.Saved
        for (i in numbers.lastIndex downTo keep) {
            val number = numbers[i]
            try {
                if (containsKey("protected.$number")) continue
                var intact = 0
                for (index in 0 until i) {
                    if (owned(numbers[index], secret) != null) intact++
                    if (intact == keep) break
                }
                val candidate = owned(number, secret)
                if (candidate == null || intact < keep) {
                    result = CopyResult.CleanupIncomplete
                    continue
                }
                val cleanup = Uuid.random()
                setProperty("cleanup", cleanup.toString())
                setProperty("deleting", number.toString())
                save()
                if (!destination.remove(candidate, cleanup)) return retryCleanup()
                forget(number)
                save()
            } catch (_: IOException) {
                return retryCleanup()
            } catch (_: SecurityException) {
                return retryCleanup()
            }
        }
        return finish(result)
    }

    private fun Properties.owned(number: Long, secret: RecoverySecret?): CheckedCopy? {
        val id = Uuid.parse(getProperty("owned.$number"))
        val copy = try {
            destination.checkFile(destination.path(id), files, secret)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return null
        }
        return copy.takeIf {
            it.header.id == id && it.header.run == ScheduledRun(Uuid.parse(getProperty("schedule")), number) &&
                it.identity != null && it.identity == getProperty("key.$number") && it.digest == getProperty("digest.$number")
        }
    }

    private fun <T> locked(block: Properties.() -> T): T = synchronized(writers) {
        Files.createDirectories(state)
        FileChannel.open(state.resolve("writer.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use {
                val records = Properties()
                try {
                    Files.newInputStream(journal).use(records::load)
                    check(records.getProperty("destination") == folder)
                } catch (_: NoSuchFileException) {
                    state.toAbsolutePath().parent?.let(destination::syncDirectory)
                    records.setProperty("destination", folder)
                }
                records.block()
            }
        }
    }

    private fun Properties.save() {
        val pending = Files.createTempFile(state, "runs-", ".tmp")
        try {
            Files.newOutputStream(pending).use { store(it, null) }
            FileChannel.open(pending, WRITE).use { it.force(true) }
            Files.move(pending, journal, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(pending) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        destination.syncDirectory(state)
    }

    private fun reportFailures(block: () -> CopyResult) = try {
        block()
    } catch (failure: Exception) {
        resultOf(failure)
    }

    fun resultOf(failure: Exception) = when (failure) {
        is CancellationException -> throw failure
        is CopyRefused -> failure.reason
        is CopyTooLarge, is SnapshotTooLargeException -> CopyResult.TooLarge
        is InvalidCopy, is UnsupportedCopyVersion, is CopyAuthenticationFailed -> CopyResult.Invalid
        is AccessDeniedException, is SecurityException, is NoSuchFileException -> CopyResult.LostAccess
        is IOException -> if (diskFull(failure, destination.folder, staging)) CopyResult.Full else CopyResult.Failed
        else -> CopyResult.Failed
    }
}

/** Whether [failure] says a disk is full, or one of [stores] has no free space left. */
internal fun diskFull(failure: IOException, vararg stores: Path): Boolean {
    val reason = (failure as? FileSystemException)?.reason ?: failure.message
    return reason == "No space left on device" || reason == "There is not enough space on the disk" ||
        reason == "There is not enough space on the disk." ||
        stores.any { runCatching { Files.getFileStore(it).usableSpace == 0L }.getOrDefault(false) }
}
