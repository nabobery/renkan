package app.renkan.library.downloads

import app.renkan.library.offline.DownloadQueue
import app.renkan.library.offline.DownloadQueueStop
import app.renkan.library.storage.LibraryDatabase
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal val preparingDownloads = DownloadNotice("Downloads", "Preparing downloads", null, true)

/** Counts can already exclude the chapter that the queue still shows as running while it closes its opening. */
internal fun jobNotice(counts: DownloadCounts, hold: DownloadHold?, running: Boolean): DownloadNotice? =
    downloadNotice(counts, hold, running && counts.queued > 0)

internal fun keepNotice(counts: DownloadCounts): Boolean =
    counts.waiting.values.any { it > 0 } || (counts.queued == 0 && counts.failed > 0)

internal data class JobNotice(val content: DownloadNotice, val keep: Boolean)

/** Jobs share a notification. Android applies the policy of the last job to stop. */
internal class JobNotices<P : Any> {
    private val active = mutableMapOf<Int, P>()
    val jobs: Collection<P> get() = active.values
    private var latest = JobNotice(preparingDownloads, false)

    fun start(id: Int, params: P): JobNotice {
        active[id] = params
        return latest
    }

    fun update(notice: JobNotice?): JobNotice? {
        // An empty queue can no longer leave a warning behind.
        val next = notice ?: latest.copy(keep = false)
        if (next == latest) return null
        latest = next
        return next
    }

    /** Whether the service should remove the notification on older Android versions. */
    fun end(id: Int): Boolean {
        if (active.remove(id) == null || active.isNotEmpty()) return false
        val remove = !latest.keep
        latest = JobNotice(preparingDownloads, false)
        return remove
    }
}

internal fun retryDownloads(
    counts: DownloadCounts,
    hold: DownloadHold?,
    retryDue: Boolean,
    stopped: DownloadQueueStop? = null,
): Boolean = counts.queued > 0 && hold != DownloadHold.Paused && (hold != null || retryDue || stopped == DownloadQueueStop.StatusNotSaved)

/** Attaches a job to the same queue the application runs while shown, including on a start without an activity. */
class DownloadJobs(
    internal val execution: DownloadExecution,
    private val queue: suspend () -> DownloadQueue,
    private val database: suspend () -> LibraryDatabase,
    internal val release: suspend () -> Unit,
) {
    internal suspend fun run(id: Int, show: (JobNotice?) -> Unit): Boolean {
        val downloads = queue()
        val db = database()
        suspend fun counts() = db.read { reader -> DownloadCounts.of(reader.downloads.requests().map { it.status }) }
        fun publish(counts: DownloadCounts, hold: DownloadHold?, running: Boolean) {
            show(jobNotice(counts, hold, running)?.let { JobNotice(it, keepNotice(counts)) })
        }
        while (true) {
            val epoch = execution.requestEpoch(id)
            val idle = coroutineScope {
                val notices = launch {
                    downloads.state.collectLatest { state ->
                        publish(counts(), state.hold, state.running != null)
                    }
                }
                val result = downloads.awaitIdle()
                notices.cancelAndJoin()
                result
            }
            val left = counts()
            publish(left, idle.hold, false)
            if (execution.finishIfUnchanged(id, epoch)) {
                return retryDownloads(left, idle.hold, idle.retryDue, idle.stopped)
            }
        }
    }
}
