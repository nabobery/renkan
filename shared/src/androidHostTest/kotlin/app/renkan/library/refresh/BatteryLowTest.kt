package app.renkan.library.refresh

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Whether the battery is low, from Android's broadcasts and from what it reports when asked again. */
class BatteryLowTest {
    private var reading = BatteryReading(reportedLow = null, level = 10, scale = 100)

    @Test
    fun aLowReadingRecoversWhenAskedAgainWithoutABroadcast() {
        val battery = BatteryLow { reading }
        assertTrue(battery.low.value)

        reading = reading.copy(level = 60)
        battery.recheck()

        assertFalse(battery.low.value)
    }

    @Test
    fun broadcastsChangeItBetweenReadings() {
        reading = reading.copy(level = 60)
        val battery = BatteryLow { reading }
        assertFalse(battery.low.value)

        battery.broadcast(low = true)
        assertTrue(battery.low.value)
        battery.broadcast(low = false)
        assertFalse(battery.low.value)
    }

    @Test
    fun noReadingKeepsWhatTheBroadcastsSaid() {
        val battery = BatteryLow { null }
        assertFalse(battery.low.value)
        battery.broadcast(low = true)

        battery.recheck()

        assertTrue(battery.low.value)
    }
}
