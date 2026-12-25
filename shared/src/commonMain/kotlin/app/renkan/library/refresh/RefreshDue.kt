package app.renkan.library.refresh

import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.RefreshInterval
import kotlin.time.Instant

/** Whether a scheduled refresh may start now. See ADR 0035. */
sealed interface RefreshDue {
    /** The schedule is off. */
    data object Off : RefreshDue

    /** A run is unfinished: join or resume it rather than starting another. */
    data object Running : RefreshDue

    data object DueNow : RefreshDue

    /** Not due before [at], which is after the time asked about. */
    data class NotYet(val at: Instant) : RefreshDue

    /** A run is due or unfinished, but waits for [reason] to clear. */
    data class Waiting(val reason: RefreshHold) : RefreshDue
}

/** Why a scheduled refresh waits. A refresh the person asks for never waits for these. */
enum class RefreshHold {
    NoNetwork,
    UnknownNetwork,

    /** Scheduled refreshes run on unmetered networks only. */
    Metered,

    /** The battery is low and scheduled refreshes wait for it. */
    BatteryLow,
}

/**
 * Decides whether a scheduled refresh may start at [now].
 *
 * [lastFinishedAt] is when the latest finished run of any trigger finished, or null when none has. The next run is
 * due one [interval] after it, so a changed interval counts from the same finish. A clock set back by up to one
 * [interval] before it still waits until then, so the wait is never longer than two intervals. A clock set back by
 * more can't be trusted, and a refresh is due now. With no finished run, a refresh is due now.
 *
 * While the schedule is on, an unfinished run skips the check of the interval, and is [RefreshDue.Running] once no
 * hold applies.
 * A due or unfinished run waits for the first [RefreshHold], in its order: with no network or an unknown one
 * whatever [unmeteredOnly] says, on a metered network while [unmeteredOnly], and while [batteryLow] if
 * [batteryNotLow]. A run not yet due reports [RefreshDue.NotYet] before any hold, so its caller knows when to ask
 * again.
 */
fun refreshDue(
    interval: RefreshInterval,
    lastFinishedAt: Instant?,
    runUnfinished: Boolean,
    now: Instant,
    network: NetworkKind,
    unmeteredOnly: Boolean,
    batteryLow: Boolean,
    batteryNotLow: Boolean,
): RefreshDue {
    val every = interval.every ?: return RefreshDue.Off
    if (!runUnfinished && lastFinishedAt != null && now + every >= lastFinishedAt) {
        val dueAt = lastFinishedAt + every
        if (now < dueAt) return RefreshDue.NotYet(dueAt)
    }
    val hold = when {
        network == NetworkKind.None -> RefreshHold.NoNetwork
        network == NetworkKind.Unknown -> RefreshHold.UnknownNetwork
        network == NetworkKind.Metered && unmeteredOnly -> RefreshHold.Metered
        batteryLow && batteryNotLow -> RefreshHold.BatteryLow
        else -> null
    }
    return when {
        hold != null -> RefreshDue.Waiting(hold)
        runUnfinished -> RefreshDue.Running
        else -> RefreshDue.DueNow
    }
}
