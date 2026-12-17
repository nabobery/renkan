package app.renkan.backup

import java.io.Closeable
import java.io.IOException
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Opens files on threads of their own. Opening a file on a disk or share that stopped answering can't be
 * ended, so a cancelled caller leaves it behind, and what still gets opened is closed. A file that is still
 * being opened is waited for instead of opened again, and at most [limit] are opened at a time.
 */
internal class PendingOpens(private val limit: Int) {

    private val pending = HashMap<Path, CompletableDeferred<Unit>>()

    /** Runs [open], which opens [path]. Throws an [IOException] when too many other files are still being opened. */
    suspend fun <T : Closeable> open(path: Path, open: () -> T): T {
        val mine = CompletableDeferred<Unit>()
        while (true) {
            val earlier = synchronized(pending) {
                pending[path] ?: run {
                    if (pending.size >= limit) throw IOException("Too many files are still being opened.")
                    pending[path] = mine
                    null
                }
            } ?: break
            earlier.join()
        }
        return suspendCancellableCoroutine { waiting ->
            thread(isDaemon = true, name = "backup-open") {
                val result = runCatching(open)
                synchronized(pending) { pending.remove(path) }
                mine.complete(Unit)
                result.fold(
                    onSuccess = { waiting.resume(it) { _, late, _ -> closeQuietly(late) } },
                    onFailure = waiting::resumeWithException,
                )
            }
        }
    }

    private fun closeQuietly(late: Closeable) {
        try {
            late.close()
        } catch (_: IOException) {
            // Nothing was read from it, and nobody waits for it.
        }
    }

    companion object {
        val shared = PendingOpens(limit = 4)
    }
}
