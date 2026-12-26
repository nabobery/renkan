package app.renkan.library.refresh

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryReader
import kotlin.time.Duration.Companion.milliseconds

/** Keeps the one periodic job of [RefreshJobService] as the schedule says. The job survives a restart of the device, which needs the permission this library's manifest asks for. */
class RefreshJobScheduler(private val context: Context) {
    private val scheduler = context.getSystemService(JobScheduler::class.java)

    /**
     * Schedules the job for [spec], or cancels it when [spec] is null. A job that is already as [spec] says is left
     * alone, since scheduling it again would start its period over.
     */
    fun apply(spec: RefreshJobSpec?): RefreshJobSync = syncRefreshJob(
        wanted = spec,
        pending = scheduler.getPendingJob(JOB_ID)?.toSpec(),
        schedule = { scheduler.schedule(jobInfo(it)) == JobScheduler.RESULT_SUCCESS },
        cancel = { scheduler.cancel(JOB_ID) },
    )

    private fun jobInfo(spec: RefreshJobSpec): JobInfo = JobInfo.Builder(JOB_ID, ComponentName(context, RefreshJobService::class.java))
        .setPeriodic(spec.every.inWholeMilliseconds)
        .setRequiredNetworkType(
            when (spec.network) {
                RefreshJobNetwork.Unmetered -> JobInfo.NETWORK_TYPE_UNMETERED
                RefreshJobNetwork.Any -> JobInfo.NETWORK_TYPE_ANY
            },
        )
        .setRequiresBatteryNotLow(spec.batteryNotLow)
        .setPersisted(true)
        .build()

    /** The spec this job was scheduled with, or null when it is not one [jobInfo] makes. */
    @Suppress("DEPRECATION")
    private fun JobInfo.toSpec(): RefreshJobSpec? {
        if (service != ComponentName(context, RefreshJobService::class.java) || !isPeriodic || !isPersisted) return null
        val network = when (networkType) {
            JobInfo.NETWORK_TYPE_UNMETERED -> RefreshJobNetwork.Unmetered
            JobInfo.NETWORK_TYPE_ANY -> RefreshJobNetwork.Any
            else -> return null
        }
        return RefreshJobSpec(intervalMillis.milliseconds, network, isRequireBatteryNotLow)
    }

    companion object {
        /** The ID of the job. Other jobs of the app use other IDs. */
        const val JOB_ID = 1_035

        /** The job [reader]'s settings ask for. */
        fun specOf(reader: LibraryReader): RefreshJobSpec? = refreshJobSpec(
            reader.settings[DeviceSetting.RefreshSchedule],
            reader.settings[DeviceSetting.RefreshUnmeteredOnly],
            reader.settings[DeviceSetting.RefreshBatteryNotLow],
        )
    }
}
