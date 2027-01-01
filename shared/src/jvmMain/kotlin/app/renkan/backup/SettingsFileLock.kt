package app.renkan.backup

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps each read, replace and delete of a file apart from the others, between windows and processes on one data
 * folder, since Windows can't replace a file that another handle has open. Held only around the one file operation,
 * so a read never waits behind the other work of a [ScheduleLock] holder, such as the secret store. A file lock belongs
 * to the whole JVM, so windows in one process also share a monitor for the same [file], which [open] opens for writing.
 */
internal class SettingsFileLock(file: Path, private val open: (Path) -> FileChannel = ::openLockFile) {
    private val file = file.toAbsolutePath().normalize()
    private val monitor = monitors.computeIfAbsent(this.file) { Any() }

    /**
     * Runs [block] holding the lock, waiting for whoever holds it. Throws [IOException] without running [block] when the
     * lock can't be taken, including when the wait is interrupted. On Windows the thread that interrupts the wait is held
     * until the wait ends, when whoever holds the lock lets go. What [block] returned is kept when letting go fails.
     */
    fun <T> holding(block: () -> T): T = synchronized(monitor) {
        Files.createDirectories(file.parent)
        val channel = open(file)
        try {
            val lock = channel.lock()
            try {
                block()
            } finally {
                // Closing the channel below lets go of the lock too.
                try {
                    lock.release()
                } catch (_: IOException) {
                }
            }
        } finally {
            runCatching { channel.close() }
        }
    }

    private companion object {
        val monitors = ConcurrentHashMap<Path, Any>()
    }
}

internal fun openLockFile(path: Path): FileChannel = FileChannel.open(path, CREATE, WRITE)
