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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface HasDownloadJobs {
    val downloadJobs: DownloadJobs
}

internal fun retryAfterStop(retry: Boolean, expeditedQuotaLost: Boolean, regular: () -> Boolean): Boolean =
    retry && (!expeditedQuotaLost || !regular())

class DownloadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val jobs by lazy { (application as HasDownloadJobs).downloadJobs }
    private val starts by lazy { DownloadJobStarts(scope, jobs.execution) }
    private val notices = JobNotices<JobParameters>()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onStartJob(params: JobParameters): Boolean {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        show(params, notices.start(params.jobId, params))
        val unmeteredOnly = params.extras.getBoolean(DownloadJobScheduler.UNMETERED, true)
        starts.start(params.jobId, {
            try {
                jobs.run(params.jobId, unmeteredOnly) { notice ->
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
        }, unmeteredOnly = unmeteredOnly) { retry ->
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
