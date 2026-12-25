package app.renkan.library.refresh

import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.RefreshInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class RefreshDueTest {
    private val finished = Instant.fromEpochMilliseconds(1_800_000_000_000)

    private fun due(
        interval: RefreshInterval = RefreshInterval.Daily,
        lastFinishedAt: Instant? = finished,
        runUnfinished: Boolean = false,
        now: Instant = finished + 30.days,
        network: NetworkKind = NetworkKind.Unmetered,
        unmeteredOnly: Boolean = true,
        batteryLow: Boolean = false,
        batteryNotLow: Boolean = true,
    ) = refreshDue(interval, lastFinishedAt, runUnfinished, now, network, unmeteredOnly, batteryLow, batteryNotLow)

    private val scheduled = RefreshInterval.entries.filter { it != RefreshInterval.Off }

    @Test
    fun anOffScheduleIsOffWhateverElseIsTrue() {
        for (last in listOf(null, finished, finished + 60.days)) {
            for (unfinished in listOf(true, false)) {
                for (network in NetworkKind.entries) {
                    for (low in listOf(true, false)) {
                        assertEquals(
                            RefreshDue.Off,
                            due(RefreshInterval.Off, last, unfinished, network = network, unmeteredOnly = false, batteryLow = low),
                            "last $last, unfinished $unfinished, $network, battery low $low",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun aLibraryNeverRefreshedIsDueNow() {
        for (interval in scheduled) {
            assertEquals(RefreshDue.DueNow, due(interval, lastFinishedAt = null, now = finished), "$interval")
        }
    }

    @Test
    fun eachIntervalIsDueExactlyOneIntervalAfterTheLastFinish() {
        for (interval in scheduled) {
            val at = finished + interval.every!!
            assertEquals(RefreshDue.DueNow, due(interval, now = at), "$interval at the boundary")
            assertEquals(RefreshDue.DueNow, due(interval, now = at + 1.milliseconds), "$interval after the boundary")
            assertEquals(RefreshDue.NotYet(at), due(interval, now = at - 1.milliseconds), "$interval just before")
            assertEquals(RefreshDue.NotYet(at), due(interval, now = finished), "$interval at the finish")
        }
    }

    @Test
    fun aChangedIntervalCountsFromTheLastFinish() {
        val now = finished + 2.days
        assertEquals(RefreshDue.DueNow, due(RefreshInterval.Daily, now = now))
        assertEquals(RefreshDue.NotYet(finished + 3.days), due(RefreshInterval.ThreeDays, now = now))
        assertEquals(RefreshDue.NotYet(finished + 7.days), due(RefreshInterval.Weekly, now = now))
    }

    @Test
    fun aClockSetBackALittleWaitsOneIntervalAfterTheLastFinish() {
        for (interval in scheduled) {
            for (back in listOf(1.milliseconds, 5.seconds, 1.hours)) {
                assertEquals(
                    RefreshDue.NotYet(finished + interval.every!!),
                    due(interval, now = finished - back),
                    "$interval, clock back $back",
                )
            }
        }
    }

    @Test
    fun aClockSetBackByMoreThanOneIntervalIsDueNow() {
        for (interval in scheduled) {
            val every = interval.every!!
            assertEquals(RefreshDue.NotYet(finished + every), due(interval, now = finished - every), "$interval, back one interval")
            assertEquals(RefreshDue.DueNow, due(interval, now = finished - every - 1.milliseconds), "$interval, back one interval and 1 ms")
        }
    }

    @Test
    fun aClockSetBackAYearIsDueNowUnlessAHoldApplies() {
        val now = finished - 365.days
        for (interval in scheduled) {
            assertEquals(RefreshDue.DueNow, due(interval, now = now), "$interval")
        }
        assertEquals(RefreshDue.Waiting(RefreshHold.Metered), due(now = now, network = NetworkKind.Metered))
        assertEquals(RefreshDue.Waiting(RefreshHold.BatteryLow), due(now = now, batteryLow = true))
    }

    @Test
    fun aFinishAtTheEndOfTimeDoesNotOverflow() {
        val last = Instant.fromEpochSeconds(Long.MAX_VALUE)
        assertEquals(RefreshDue.DueNow, due(RefreshInterval.Weekly, lastFinishedAt = last, now = finished))
        assertEquals(RefreshDue.NotYet(last), due(RefreshInterval.Weekly, lastFinishedAt = last, now = last - 1.days))
        assertEquals(RefreshDue.DueNow, due(RefreshInterval.Weekly, lastFinishedAt = last, now = last))
    }

    @Test
    fun anUnfinishedRunIsRunningWhetherOrNotTheScheduleIsDue() {
        assertEquals(RefreshDue.Running, due(runUnfinished = true, now = finished + 1.hours))
        assertEquals(RefreshDue.Running, due(runUnfinished = true, now = finished + 30.days))
        assertEquals(RefreshDue.Running, due(runUnfinished = true, lastFinishedAt = null))
        assertEquals(RefreshDue.Running, due(runUnfinished = true, now = finished - 1.hours))
    }

    @Test
    fun anUnfinishedRunWaitsForTheConditionsLikeANewOne() {
        assertEquals(RefreshDue.Waiting(RefreshHold.Metered), due(runUnfinished = true, network = NetworkKind.Metered))
        assertEquals(RefreshDue.Waiting(RefreshHold.BatteryLow), due(runUnfinished = true, batteryLow = true))
    }

    @Test
    fun noNetworkWaitsWhateverTheSetting() {
        for (unmeteredOnly in listOf(true, false)) {
            assertEquals(
                RefreshDue.Waiting(RefreshHold.NoNetwork),
                due(network = NetworkKind.None, unmeteredOnly = unmeteredOnly),
                "unmetered only $unmeteredOnly",
            )
        }
    }

    @Test
    fun anUnknownNetworkWaitsWhateverTheSetting() {
        for (unmeteredOnly in listOf(true, false)) {
            assertEquals(
                RefreshDue.Waiting(RefreshHold.UnknownNetwork),
                due(network = NetworkKind.Unknown, unmeteredOnly = unmeteredOnly),
                "unmetered only $unmeteredOnly",
            )
        }
    }

    @Test
    fun aMeteredNetworkWaitsOnlyWhenRefreshesAreUnmeteredOnly() {
        assertEquals(RefreshDue.Waiting(RefreshHold.Metered), due(network = NetworkKind.Metered, unmeteredOnly = true))
        assertEquals(RefreshDue.DueNow, due(network = NetworkKind.Metered, unmeteredOnly = false))
    }

    @Test
    fun anUnmeteredNetworkRunsWhateverTheSetting() {
        for (unmeteredOnly in listOf(true, false)) {
            assertEquals(RefreshDue.DueNow, due(network = NetworkKind.Unmetered, unmeteredOnly = unmeteredOnly), "unmetered only $unmeteredOnly")
        }
    }

    @Test
    fun aLowBatteryWaitsOnlyWhileTheSettingIsOn() {
        assertEquals(RefreshDue.Waiting(RefreshHold.BatteryLow), due(batteryLow = true, batteryNotLow = true))
        assertEquals(RefreshDue.DueNow, due(batteryLow = true, batteryNotLow = false))
        assertEquals(RefreshDue.DueNow, due(batteryLow = false, batteryNotLow = true))
        assertEquals(RefreshDue.DueNow, due(batteryLow = false, batteryNotLow = false))
    }

    @Test
    fun theNetworkIsReportedBeforeTheBattery() {
        assertEquals(RefreshDue.Waiting(RefreshHold.NoNetwork), due(network = NetworkKind.None, batteryLow = true))
        assertEquals(RefreshDue.Waiting(RefreshHold.UnknownNetwork), due(network = NetworkKind.Unknown, batteryLow = true))
        assertEquals(RefreshDue.Waiting(RefreshHold.Metered), due(network = NetworkKind.Metered, batteryLow = true))
        assertEquals(
            RefreshDue.Waiting(RefreshHold.BatteryLow),
            due(network = NetworkKind.Metered, unmeteredOnly = false, batteryLow = true),
        )
    }

    @Test
    fun aRefreshNotYetDueSaysWhenEvenWhileItWouldWait() {
        val now = finished + 1.hours
        assertEquals(
            RefreshDue.NotYet(finished + 1.days),
            due(now = now, network = NetworkKind.None, batteryLow = true),
        )
    }
}
