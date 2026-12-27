package app.renkan.ui

import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class LocalUtcOffsetTest {
    @Test
    fun usesTheDeviceZoneAtTheRequestedInstant() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals((-8).hours, localUtcOffset(Instant.parse("2026-03-08T09:59:59Z")))
            assertEquals((-7).hours, localUtcOffset(Instant.parse("2026-03-08T10:00:00Z")))
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
