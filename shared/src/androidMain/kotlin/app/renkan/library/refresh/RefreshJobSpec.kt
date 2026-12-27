package app.renkan.library.refresh

import app.renkan.library.storage.RefreshInterval
import kotlin.time.Duration

/** The network the periodic job waits for. */
enum class RefreshJobNetwork { Unmetered, Any }

/** What the periodic refresh job asks of Android: how often it runs and what it waits for. */
data class RefreshJobSpec(val every: Duration, val network: RefreshJobNetwork, val batteryNotLow: Boolean)

/**
 * The periodic job for the schedule, or null when the schedule is off and there is no job. Android treats its
 * conditions as hints, so [RefreshJob] checks them again before each title.
 */
fun refreshJobSpec(interval: RefreshInterval, unmeteredOnly: Boolean, batteryNotLow: Boolean): RefreshJobSpec? {
    val every = interval.every ?: return null
    return RefreshJobSpec(every, if (unmeteredOnly) RefreshJobNetwork.Unmetered else RefreshJobNetwork.Any, batteryNotLow)
}

/**
 * Whether the battery is low, as Android's latest battery broadcast says: its own word when it has one, and
 * otherwise at most [LOW_PERCENT] percent. A broadcast without a level says it is not.
 */
fun batteryLow(reportedLow: Boolean?, level: Int, scale: Int): Boolean {
    if (reportedLow != null) return reportedLow
    if (level < 0 || scale <= 0) return false
    return level * 100 <= LOW_PERCENT * scale
}

/** Android's own threshold for a low battery, used where it does not say. */
private const val LOW_PERCENT = 15

/** What keeping the periodic job as the settings say did. None of them names anything of the library. */
enum class RefreshJobSync {
    /** The schedule is off, and the job was cancelled. */
    Cancelled,

    /** The job was already as the settings say, and was left alone so that its period does not start over. */
    Unchanged,

    /** The job was scheduled anew. */
    Scheduled,

    /** The system refused to schedule the job. */
    Rejected,

    /** The settings could not be read, or the system could not be asked. */
    Failed,
}

/** Settings keeps the saved choice and shows a warning if its listener throws. */
fun refreshScheduleListener(sync: suspend () -> RefreshJobSync): suspend () -> Unit = {
    when (sync()) {
        RefreshJobSync.Scheduled, RefreshJobSync.Unchanged, RefreshJobSync.Cancelled -> Unit
        RefreshJobSync.Rejected, RefreshJobSync.Failed -> error("Could not update the refresh schedule")
    }
}

/**
 * Keeps the job as [wanted] says, given the [pending] one: cancels it when [wanted] is null, leaves it when it
 * matches, and otherwise schedules [wanted], which [schedule] says the system accepted.
 */
fun syncRefreshJob(wanted: RefreshJobSpec?, pending: RefreshJobSpec?, schedule: (RefreshJobSpec) -> Boolean, cancel: () -> Unit): RefreshJobSync = when {
    wanted == null -> RefreshJobSync.Cancelled.also { cancel() }
    pending == wanted -> RefreshJobSync.Unchanged
    schedule(wanted) -> RefreshJobSync.Scheduled
    else -> RefreshJobSync.Rejected
}
