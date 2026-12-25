package app.renkan.library.refresh

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The starts of a platform job that run now, each under the key the platform gives it. A start ends either by
 * finishing or by being stopped, never both: whichever comes first takes it, and the other finds it gone. A stop
 * returns the answer the start's [body] last gave through its callback: whether it leaves a run unfinished then.
 */
class RefreshJobStarts<K : Any>(
    private val scope: CoroutineScope,
    private val body: suspend (retry: (Boolean) -> Unit) -> Boolean,
) {
    private class Start {
        @Volatile var retry = false
        var job: Job? = null
    }

    private val lock = Any()
    private val running = HashMap<K, Start>()

    /** Runs a start under [key], and calls [finished] with its answer once it ends, unless it was stopped first. */
    fun start(key: K, finished: (again: Boolean) -> Unit) {
        val start = Start()
        synchronized(lock) {
            running[key] = start
            start.job = scope.launch {
                val again = body { start.retry = it }
                start.retry = again
                synchronized(lock) {
                    if (running[key] !== start) return@launch
                    running.remove(key)
                    finished(again)
                }
            }
        }
    }

    /** Stops the start under [key] and returns whether it should run again. A start that already ended returns false. */
    fun stop(key: K): Boolean {
        val start = synchronized(lock) { running.remove(key) } ?: return false
        start.job?.cancel()
        return start.retry
    }
}
