package app.renkan.library

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap

private const val ALREADY_OPEN = "Renkan is already open. Use your app switcher to find it."
private const val UNAVAILABLE = "Renkan couldn’t open the library folder. Check your access to the folder and open Renkan again."

/** Runs [open] on the launcher thread with the real library directory. Return only after the window and its stores close. */
fun runDesktopLibrary(directory: Path, showMessage: (String) -> Unit, open: (Path) -> Unit) {
    val data: Path
    val owner: FileChannel?
    try {
        data = Files.createDirectories(directory).toRealPath()
        if (!Files.isWritable(data)) throw AccessDeniedException(data.toString())
        owner = tryOwn(data)
    } catch (_: IOException) {
        return showMessage(UNAVAILABLE)
    } catch (_: SecurityException) {
        return showMessage(UNAVAILABLE)
    }
    if (owner == null) return showMessage(ALREADY_OPEN)
    try {
        owner.use { open(data) }
    } finally {
        owned.remove(data)
    }
}

// Closing a second channel to the same file can release the first channel's lock on some systems.
private val owned = ConcurrentHashMap.newKeySet<Path>()

private fun tryOwn(data: Path): FileChannel? {
    if (!owned.add(data)) return null
    var channel: FileChannel? = null
    var locked = false
    try {
        channel = FileChannel.open(data.resolve("library.lock"), CREATE, WRITE)
        locked = channel.tryLock() != null
        return if (locked) channel else null
    } finally {
        if (!locked) {
            try {
                channel?.close()
            } finally {
                owned.remove(data)
            }
        }
    }
}
