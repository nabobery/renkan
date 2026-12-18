package app.renkan.backup

import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Opens files on threads of their own. Opening a file on a disk, share or provider that stopped answering
 * can't always be ended, so a cancelled caller leaves it behind, and what still gets opened is closed. A
 * file that is still being opened is waited for instead of opened again, and at most [limit] are opened at
 * a time.
 */
internal class PendingOpens(private val limit: Int) {

    private val pending = HashMap<Any, CompletableDeferred<Unit>>()

    /** Runs [open], which opens the file named by [key], and closes it quietly when nobody waits for it any more. */
    suspend fun <T : Closeable> open(key: Any, open: () -> T): T = open(key, onCancel = {}, closeLate = ::closeQuietly, open = open)

    /**
     * Runs [open], which opens the file named by [key]. [onCancel] runs when the caller is cancelled, and
     * [closeLate] closes what [open] returns once nobody waits for it. Throws an [IOException] when too many
     * other files are still being opened.
     */
    suspend fun <T> open(key: Any, onCancel: () -> Unit = {}, closeLate: (T) -> Unit, open: () -> T): T {
        val mine = CompletableDeferred<Unit>()
        while (true) {
            val earlier = synchronized(pending) {
                pending[key] ?: run {
                    if (pending.size >= limit) throw IOException("Too many files are still being opened.")
                    pending[key] = mine
                    null
                }
            } ?: break
            earlier.join()
        }
        return suspendCancellableCoroutine { waiting ->
            try {
                waiting.invokeOnCancellation { onCancel() }
                thread(isDaemon = true, name = "backup-open") {
                    val result = try {
                        runCatching(open)
                    } finally {
                        done(key, mine)
                    }
                    result.fold(
                        onSuccess = { waiting.resume(it) { _, late, _ -> closeLate(late) } },
                        onFailure = waiting::resumeWithException,
                    )
                }
            } catch (failure: Throwable) {
                // No thread was started, so nothing else would let the next opening of the file go on.
                done(key, mine)
                throw failure
            }
        }
    }

    private fun done(key: Any, mine: CompletableDeferred<Unit>) {
        synchronized(pending) { pending.remove(key) }
        mine.complete(Unit)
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
