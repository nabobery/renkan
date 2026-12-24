package app.renkan.backup

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Serializes changes to the schedule's settings and secrets between windows and processes on one data folder. A file
 * lock belongs to the whole JVM, so windows in one process also share a mutex for the same [file].
 */
internal class ScheduleLock(file: Path) {
    private val file = file.toAbsolutePath().normalize()
    private val mutex = mutexes.computeIfAbsent(this.file) { Mutex() }

    /** Runs [block] holding the lock, waiting for whoever holds it. Throws [IOException] when it can't be taken. */
    suspend fun <T> holding(block: suspend () -> T): T {
        mutex.lock()
        var held: Held? = null
        try {
            // Kept outside the result, which a cancelled withContext drops after the lock is taken.
            withContext(Dispatchers.IO) { held = checkNotNull(open { it.lock() }) }
            return block()
        } finally {
            // Returning from the release can throw in a cancelled coroutine, after it has run.
            try {
                release(held)
            } finally {
                mutex.unlock()
            }
        }
    }

    /** Runs [block] holding the lock, or returns null at once when another holds it or it can't be taken. */
    suspend fun <T : Any> tryHolding(block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        var held: Held? = null
        try {
            withContext(Dispatchers.IO) {
                held = try {
                    open { it.tryLock() }
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
            if (held == null) return null
            return block()
        } finally {
            // Returning from the release can throw in a cancelled coroutine, after it has run.
            try {
                release(held)
            } finally {
                mutex.unlock()
            }
        }
    }

    private class Held(val channel: FileChannel, val lock: FileLock)

    /** Opens the file and takes its lock with [take], or null when [take] finds it held. */
    private fun open(take: (FileChannel) -> FileLock?): Held? {
        Files.createDirectories(file.parent)
        val channel = FileChannel.open(file, CREATE, WRITE)
        val lock = try {
            take(channel)
        } catch (failure: Throwable) {
            runCatching { channel.close() }
            throw failure
        }
        if (lock == null) channel.close()
        return lock?.let { Held(channel, it) }
    }

    private suspend fun release(held: Held?) {
        if (held == null) return
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                held.lock.release()
            } catch (_: IOException) {
            } finally {
                runCatching { held.channel.close() }
            }
        }
    }

    private companion object {
        val mutexes = ConcurrentHashMap<Path, Mutex>()
    }
}
