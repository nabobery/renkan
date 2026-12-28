package app.renkan.library

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private const val ALREADY_OPEN = "Renkan is already open. Use your app switcher to find it."
private const val UNAVAILABLE = "Renkan couldn’t open the library folder. Check your access to the folder and open Renkan again."

/** Attempts each close in order, even on cancellation. Calls [exit] before propagating cancellation. */
suspend fun quitDesktopLibrary(
    vararg close: suspend () -> Unit,
    report: (Throwable) -> Unit = { it.printStackTrace() },
    exit: () -> Unit,
) {
    var cancellation: CancellationException? = null
    try {
        withContext(NonCancellable) {
            for (step in close) {
                try {
                    step()
                } catch (cancelled: CancellationException) {
                    if (cancellation == null) cancellation = cancelled
                } catch (failure: Throwable) {
                    report(failure)
                }
            }
        }
    } finally {
        exit()
    }
    cancellation?.let { throw it }
}

/** Runs [open] on the launcher thread with the real library directory. Return only after the window and its stores close. */
fun runDesktopLibrary(directory: Path, showMessage: (String) -> Unit, open: (Path) -> Unit) {
    val data: Path
    val file: Path
    val owner: FileChannel?
    try {
        data = Files.createDirectories(directory).toRealPath()
        if (!Files.isWritable(data)) throw AccessDeniedException(data.toString())
        file = data.resolve("library.lock")
        owner = tryOwn(file)
    } catch (_: IOException) {
        return showMessage(UNAVAILABLE)
    } catch (_: SecurityException) {
        return showMessage(UNAVAILABLE)
    }
    if (owner == null) return showMessage(ALREADY_OPEN)
    try {
        owner.use { open(data) }
    } finally {
        synchronized(owned) { owned.remove(file) }
    }
}

// Closing a second channel to the same file can release the first channel's lock on some systems.
private val owned = HashSet<Path>()

private fun tryOwn(file: Path): FileChannel? = synchronized(owned) {
    if (file in owned) return null
    if (Files.isRegularFile(file, NOFOLLOW_LINKS) && owned.any { Files.isSameFile(file, it) }) return null
    val channel = FileChannel.open(file, CREATE, WRITE, NOFOLLOW_LINKS)
    try {
        if (channel.tryLock() == null) return null
        owned.add(file)
        channel
    } catch (_: OverlappingFileLockException) {
        null
    } finally {
        if (file !in owned) channel.close()
    }
}
