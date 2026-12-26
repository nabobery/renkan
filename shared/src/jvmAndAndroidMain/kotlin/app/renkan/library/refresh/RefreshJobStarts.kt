package app.renkan.library.refresh

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The starts of a platform job, each under the key the platform gives it. A start ends either by finishing or by
 * being stopped, never both: whichever comes first takes it. A stop returns the answer the start's [body] last gave
 * through its callback: whether it leaves a run unfinished then, and true before it gave one. A start that finished keeps its answer until the
 * key starts again, since the platform may still deliver a stop it queued before it handled the finish, and that
 * stop's answer then decides whether the job runs again.
 */
class RefreshJobStarts<K : Any>(
    private val scope: CoroutineScope,
    private val body: suspend (retry: (Boolean) -> Unit) -> Boolean,
) {
    private class Start {
        /** True until [body] says, since a stop before it read whether a run is unfinished may not lose that run. */
        @Volatile var retry = true
        var job: Job? = null
    }

    private val lock = Any()
    private val running = HashMap<K, Start>()
    private val ended = HashMap<K, Boolean>()

    /** Runs a start under [key], and calls [finished] with its answer once it ends, unless it was stopped first. */
    fun start(key: K, finished: (again: Boolean) -> Unit) {
        val start = Start()
        synchronized(lock) {
            ended.remove(key)
            running[key] = start
            start.job = scope.launch {
                val again = body { start.retry = it }
                start.retry = again
                synchronized(lock) {
                    if (running[key] !== start) return@launch
                    running.remove(key)
                    ended[key] = again
                    finished(again)
                }
            }
        }
    }

    /**
     * Stops the start under [key] and returns whether it should run again. One that already finished returns the
     * answer it finished with, once; with no start under [key] it returns false.
     */
    fun stop(key: K): Boolean {
        val start = synchronized(lock) { running.remove(key) ?: return ended.remove(key) ?: false }
        start.job?.cancel()
        return start.retry
    }
}
