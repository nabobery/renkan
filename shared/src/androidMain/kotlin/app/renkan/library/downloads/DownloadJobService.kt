package app.renkan.library.downloads

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.renkan.library.offline.DownloadQueue
import app.renkan.library.offline.DownloadQueueStop
import app.renkan.library.storage.LibraryDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

interface HasDownloadJobs {
    val downloadJobs: DownloadJobs
}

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

internal fun retryAfterStop(retry: Boolean, expeditedQuotaLost: Boolean, regular: () -> Boolean): Boolean =
    retry && (!expeditedQuotaLost || !regular())

/** Attaches a job to the same queue the application runs while shown, including on a start without an activity. */
class DownloadJobs(
    internal val execution: DownloadExecution,
    private val queue: suspend () -> DownloadQueue,
    private val database: suspend () -> LibraryDatabase,
    internal val release: suspend () -> Unit,
) {
    internal suspend fun run(show: (JobNotice?) -> Unit): Boolean {
        val downloads = queue()
        val db = database()
        suspend fun counts() = db.read { reader -> DownloadCounts.of(reader.downloads.requests().map { it.status }) }
        fun publish(counts: DownloadCounts, hold: DownloadHold?, running: Boolean) {
            show(jobNotice(counts, hold, running)?.let { JobNotice(it, keepNotice(counts)) })
        }
        return coroutineScope {
            val notices = launch {
                downloads.state.collectLatest { state ->
                    publish(counts(), state.hold, state.running != null)
                }
            }
            val idle = downloads.awaitIdle()
            notices.cancelAndJoin()
            val left = counts()
            publish(left, idle.hold, false)
            retryDownloads(left, idle.hold, idle.retryDue, idle.stopped)
        }
    }
}

class DownloadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val jobs by lazy { (application as HasDownloadJobs).downloadJobs }
    private val starts by lazy { DownloadJobStarts(scope, jobs.execution) }
    private val notices = JobNotices<JobParameters>()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onStartJob(params: JobParameters): Boolean {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        show(params, notices.start(params.jobId, params))
        starts.start(params.jobId, {
            try {
                jobs.run { notice ->
                    val update = notices.update(notice) ?: return@run
                    if (Build.VERSION.SDK_INT >= 34) notices.jobs.forEach { show(it, update) } else show(params, update)
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                true
            }
        }, release = {
            try {
                jobs.release()
            } catch (_: Exception) {
                Log.w("RenkanDownloads", "Could not release the download source")
            }
        }) { retry ->
            clear(params)
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val retry = starts.stop(params.jobId)
        clear(params)
        val quota = Build.VERSION.SDK_INT >= 31 && params.isExpeditedJob && params.stopReason == JobParameters.STOP_REASON_QUOTA
        return retryAfterStop(retry, quota) {
            DownloadJobScheduler(this).regular(params.extras.getBoolean(DownloadJobScheduler.UNMETERED, true))
        }
    }

    override fun onDestroy() {
        starts.close()
        notices.jobs.toList().forEach(::clear)
        scope.cancel()
        super.onDestroy()
    }

    private fun show(params: JobParameters, update: JobNotice) {
        val notice = update.content
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(notice.ongoing && !update.keep)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            val policy = if (update.keep) JOB_END_NOTIFICATION_POLICY_DETACH else JOB_END_NOTIFICATION_POLICY_REMOVE
            setNotification(params, DownloadJobScheduler.JOB_ID, notification, policy)
        } else if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            manager.notify(DownloadJobScheduler.JOB_ID, notification)
        }
    }

    private fun clear(params: JobParameters) {
        if (notices.end(params.jobId) && Build.VERSION.SDK_INT < 34) manager.cancel(DownloadJobScheduler.JOB_ID)
    }

    private companion object {
        const val CHANNEL = "downloads"
    }
}
