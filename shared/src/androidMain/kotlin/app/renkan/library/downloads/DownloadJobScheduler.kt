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

    if (initiated) cancel(DownloadJobScheduler.JOB_ID)
    cancel(DownloadJobScheduler.CONTINUATION_ID)
    return true
}

/** Schedule after the requests commit. A notification action always uses [backgroundStarted]. */
class DownloadJobScheduler internal constructor(
    private val sdk: Int,
    private val cancel: (Int) -> Unit,
    private val pendingPersonRule: () -> Boolean? = { null },
    private val submit: (Transfer, id: Int, unmeteredOnly: Boolean) -> Boolean,
) {
    private constructor(jobs: AndroidTransfers) : this(Build.VERSION.SDK_INT, jobs::cancel, jobs::pendingPersonRule, jobs::submit)
    constructor(context: Context) : this(AndroidTransfers(context))

    @RequiresPermission(Manifest.permission.RUN_USER_INITIATED_JOBS)
    fun personStarted(execution: DownloadExecution, unmeteredOnly: Boolean = true): Boolean =
        start(execution, transfer(sdk, person = true, shown = execution.isShown()), unmeteredOnly)

    fun backgroundStarted(execution: DownloadExecution, unmeteredOnly: Boolean = true): Boolean =
        start(execution, transfer(sdk, person = false, shown = false), unmeteredOnly)

    private fun start(execution: DownloadExecution, first: Transfer, unmeteredOnly: Boolean) =
        scheduleTransfer(first, { execution.cancelPending(it, cancel) }) { kind ->
            var pendingOnly = false
            when {
                kind == Transfer.UserInitiated ->
                    execution.requestIfHeld(PERSON_ID, unmeteredOnly) || submit(kind, PERSON_ID, unmeteredOnly)
                execution.requestIfHeld(JOB_ID, unmeteredOnly) -> true
                execution.requestIfHeld(CONTINUATION_ID, unmeteredOnly) ||
                    execution.requestIfHeld(PERSON_ID, unmeteredOnly) {
                        pendingOnly = sdk >= 34 && pendingPersonRule() == unmeteredOnly
                        pendingOnly
                    } -> {
                    // Android can still list a finishing person job after it released its hold.
                    if (!pendingOnly) execution.cancelPending(JOB_ID, cancel)
                    true
                }
                else -> submit(kind, JOB_ID, unmeteredOnly)
            }
        }

    internal fun regular(unmeteredOnly: Boolean) = submit(Transfer.Regular, CONTINUATION_ID, unmeteredOnly)

    private class AndroidTransfers(context: Context) {
        private val scheduler = context.getSystemService(JobScheduler::class.java)
        private val service = ComponentName(context, DownloadJobService::class.java)

        fun cancel(id: Int) = scheduler.cancel(id)

        fun pendingPersonRule(): Boolean? = scheduler.getPendingJob(PERSON_ID)?.extras?.getBoolean(UNMETERED, true)

        @RequiresPermission(Manifest.permission.RUN_USER_INITIATED_JOBS, conditional = true)
        fun submit(transfer: Transfer, id: Int, unmeteredOnly: Boolean): Boolean {
            val info = JobInfo.Builder(id, service)
                .setRequiredNetworkType(if (unmeteredOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .setExtras(PersistableBundle().apply { putBoolean(UNMETERED, unmeteredOnly) })
            if (Build.VERSION.SDK_INT >= 34 && transfer == Transfer.UserInitiated) info.setUserInitiated(true)
            if (Build.VERSION.SDK_INT >= 31 && transfer == Transfer.Expedited) info.setExpedited(true)
            return scheduler.schedule(info.build()) == JobScheduler.RESULT_SUCCESS
        }
    }

    internal companion object {
        const val JOB_ID = 1034
        const val PERSON_ID = 1037
        const val CONTINUATION_ID = 1036
        const val UNMETERED = "unmetered"
    }
}
