package app.renkan.library.refresh

import app.renkan.library.storage.RefreshInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** What the periodic job asks of Android, from the schedule and its conditions. */
class RefreshJobSpecTest {
    @Test
    fun anOffScheduleHasNoJob() {
        assertNull(refreshJobSpec(RefreshInterval.Off, unmeteredOnly = true, batteryNotLow = true))
        assertNull(refreshJobSpec(RefreshInterval.Off, unmeteredOnly = false, batteryNotLow = false))
    }

    @Test
    fun everyIntervalRunsAsOftenAsTheScheduleSays() {
        val periods = RefreshInterval.entries.associateWith { refreshJobSpec(it, unmeteredOnly = true, batteryNotLow = true)?.every }
        assertEquals(
            mapOf(
                RefreshInterval.Off to null,
                RefreshInterval.TwelveHours to 12.hours,
                RefreshInterval.Daily to 1.days,
                RefreshInterval.TwoDays to 2.days,
                RefreshInterval.ThreeDays to 3.days,
                RefreshInterval.Weekly to 7.days,
            ),
            periods,
        )
    }

    @Test
    fun theNetworkItWaitsForFollowsTheRefreshSettingAlone() {
        assertEquals(RefreshJobNetwork.Unmetered, refreshJobSpec(RefreshInterval.Daily, unmeteredOnly = true, batteryNotLow = true)!!.network)
        assertEquals(RefreshJobNetwork.Any, refreshJobSpec(RefreshInterval.Daily, unmeteredOnly = false, batteryNotLow = true)!!.network)
    }

    @Test
    fun itWaitsForTheBatteryOnlyWhileTheSettingIsOn() {
        assertTrue(refreshJobSpec(RefreshInterval.Daily, unmeteredOnly = true, batteryNotLow = true)!!.batteryNotLow)
        assertFalse(refreshJobSpec(RefreshInterval.Daily, unmeteredOnly = true, batteryNotLow = false)!!.batteryNotLow)
    }

    @Test
    fun theBatteryIsLowAsAndroidSaysOrBelowItsThresholdWhenItSaysNothing() {
        assertTrue(batteryLow(reportedLow = true, level = 90, scale = 100))
        assertFalse(batteryLow(reportedLow = false, level = 5, scale = 100))
        assertTrue(batteryLow(reportedLow = null, level = 15, scale = 100))
        assertFalse(batteryLow(reportedLow = null, level = 16, scale = 100))
        assertTrue(batteryLow(reportedLow = null, level = 1, scale = 10))
        assertFalse(batteryLow(reportedLow = null, level = -1, scale = -1))
    }
}
