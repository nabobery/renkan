package app.renkan.library.downloads

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.annotation.RequiresPermission

internal enum class Transfer { UserInitiated, Expedited, Regular }

internal fun transfer(sdk: Int, person: Boolean, shown: Boolean): Transfer = when {
    sdk >= 34 && person && shown -> Transfer.UserInitiated
    sdk >= 31 -> Transfer.Expedited
    else -> Transfer.Regular
}

@Synchronized
internal fun scheduleTransfer(first: Transfer, cancel: (Int) -> Unit = {}, schedule: (Transfer) -> Boolean): Boolean {
    val initiated = first == Transfer.UserInitiated && try {
        schedule(Transfer.UserInitiated)
    } catch (_: SecurityException) {
        false
    }
    if (!initiated) {
        val expedited = first != Transfer.Regular && schedule(Transfer.Expedited)
        if (!expedited && !schedule(Transfer.Regular)) return false
    }

    cancel(if (initiated) DownloadJobScheduler.JOB_ID else DownloadJobScheduler.PERSON_ID)
    cancel(DownloadJobScheduler.CONTINUATION_ID)
    return true
}

/** Schedule after the requests commit. A notification action always uses [backgroundStarted]. */
class DownloadJobScheduler(context: Context) {
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val service = ComponentName(context, DownloadJobService::class.java)
    private val application = context.applicationContext as HasDownloadJobs

    private fun cancelPending(id: Int) = application.downloadJobs.execution.cancelPending(id, scheduler::cancel)

    @RequiresPermission(Manifest.permission.RUN_USER_INITIATED_JOBS)
    fun personStarted(execution: DownloadExecution, unmeteredOnly: Boolean = true): Boolean =
        scheduleTransfer(transfer(Build.VERSION.SDK_INT, person = true, shown = execution.isShown()), ::cancelPending) {
            if (Build.VERSION.SDK_INT >= 34 && it == Transfer.UserInitiated) {
                submit(builder(PERSON_ID, unmeteredOnly).setUserInitiated(true))
            } else {
                schedule(it, unmeteredOnly)
            }
        }

    fun backgroundStarted(unmeteredOnly: Boolean = true): Boolean =
        scheduleTransfer(transfer(Build.VERSION.SDK_INT, person = false, shown = false), ::cancelPending) { schedule(it, unmeteredOnly) }

    internal fun regular(unmeteredOnly: Boolean) = schedule(Transfer.Regular, unmeteredOnly, CONTINUATION_ID)

    private fun builder(id: Int, unmeteredOnly: Boolean) = JobInfo.Builder(id, service)
        .setRequiredNetworkType(if (unmeteredOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
        .setExtras(PersistableBundle().apply { putBoolean(UNMETERED, unmeteredOnly) })

    private fun schedule(transfer: Transfer, unmeteredOnly: Boolean, id: Int = JOB_ID): Boolean {
        val info = builder(id, unmeteredOnly)
        if (Build.VERSION.SDK_INT >= 31 && transfer == Transfer.Expedited) info.setExpedited(true)
        return submit(info)
    }

    private fun submit(info: JobInfo.Builder) = scheduler.schedule(info.build()) == JobScheduler.RESULT_SUCCESS

    internal companion object {
        const val JOB_ID = 1034
        const val PERSON_ID = 1037
        const val CONTINUATION_ID = 1036
        const val UNMETERED = "unmetered"
    }
}
