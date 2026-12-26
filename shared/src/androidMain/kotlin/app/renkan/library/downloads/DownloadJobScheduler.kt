package app.renkan.library.downloads

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle

internal enum class Transfer { UserInitiated, Expedited, Regular }

internal fun transfer(sdk: Int, person: Boolean, shown: Boolean): Transfer = when {
    sdk >= 34 && person && shown -> Transfer.UserInitiated
    sdk >= 31 -> Transfer.Expedited
    else -> Transfer.Regular
}

internal fun scheduleTransfer(first: Transfer, schedule: (Transfer) -> Boolean): Boolean {
    if (schedule(first)) return true
    if (first == Transfer.UserInitiated && schedule(Transfer.Expedited)) return true
    return first != Transfer.Regular && schedule(Transfer.Regular)
}

/** Schedule after the requests commit. A notification action always uses [backgroundStarted]. */
class DownloadJobScheduler(private val context: Context) {
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val service = ComponentName(context, DownloadJobService::class.java)

    fun personStarted(execution: DownloadExecution, unmeteredOnly: Boolean = true): Boolean =
        scheduleTransfer(transfer(Build.VERSION.SDK_INT, person = true, shown = execution.isShown())) {
            schedule(it, unmeteredOnly, if (it == Transfer.UserInitiated) PERSON_ID else JOB_ID)
        }

    fun backgroundStarted(unmeteredOnly: Boolean = true): Boolean =
        scheduleTransfer(transfer(Build.VERSION.SDK_INT, person = false, shown = false)) { schedule(it, unmeteredOnly) }

    internal fun regular(unmeteredOnly: Boolean) = schedule(Transfer.Regular, unmeteredOnly, CONTINUATION_ID)

    private fun schedule(transfer: Transfer, unmeteredOnly: Boolean, id: Int = JOB_ID): Boolean {
        val info = JobInfo.Builder(id, service)
            .setRequiredNetworkType(if (unmeteredOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
            .setExtras(PersistableBundle().apply { putBoolean(UNMETERED, unmeteredOnly) })
        if (Build.VERSION.SDK_INT >= 34 && transfer == Transfer.UserInitiated) {
            if (context.checkSelfPermission(Manifest.permission.RUN_USER_INITIATED_JOBS) != PackageManager.PERMISSION_GRANTED) return false
            info.setUserInitiated(true)
        }
        if (Build.VERSION.SDK_INT >= 31 && transfer == Transfer.Expedited) info.setExpedited(true)
        return scheduler.schedule(info.build()) == JobScheduler.RESULT_SUCCESS
    }

    internal companion object {
        const val JOB_ID = 1034
        const val PERSON_ID = 1037
        const val CONTINUATION_ID = 1036
        const val UNMETERED = "unmetered"
    }
}
