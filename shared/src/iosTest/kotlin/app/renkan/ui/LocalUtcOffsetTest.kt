package app.renkan.ui

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.Foundation.resetSystemTimeZone
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@OptIn(ExperimentalForeignApi::class)
class LocalUtcOffsetTest {
    @Test
    fun usesTheDeviceZoneAtTheRequestedInstant() {
        val springLastStandard = Instant.parse("2026-03-08T09:59:59Z")
        val springFirstSummer = Instant.parse("2026-03-08T10:00:00Z")
        val original = getenv("TZ")?.toKString()
        try {
            inZone("America/Los_Angeles") {
                assertEquals((-8).hours, localUtcOffset(springLastStandard))
                assertEquals((-7).hours, localUtcOffset(springFirstSummer))
                assertEquals((-7).hours, localUtcOffset(Instant.parse("2026-11-01T08:59:59Z")))
                assertEquals((-8).hours, localUtcOffset(Instant.parse("2026-11-01T09:00:00Z")))
            }
            // The same instants in another zone, so that the simulator's own zone cannot pass by chance.
            inZone("Europe/Berlin") {
                assertEquals(1.hours, localUtcOffset(springLastStandard))
                assertEquals(1.hours, localUtcOffset(springFirstSummer))
                assertEquals(1.hours, localUtcOffset(Instant.parse("2026-03-29T00:59:59Z")))
                assertEquals(2.hours, localUtcOffset(Instant.parse("2026-03-29T01:00:00Z")))
            }
            inZone("Asia/Kolkata") {
                assertEquals(5.hours + 30.minutes, localUtcOffset(springLastStandard))
                assertEquals(5.hours + 30.minutes, localUtcOffset(Instant.parse("2026-07-01T00:00:00Z")))
            }
        } finally {
            if (original == null) unsetenv("TZ") else setenv("TZ", original, 1)
            NSTimeZone.resetSystemTimeZone()
        }
    }

    /** The adapter reads the system zone, which a default zone set in the process does not change, so [name] becomes the system zone. */
    private fun inZone(name: String, block: () -> Unit) {
        setenv("TZ", name, 1)
        NSTimeZone.resetSystemTimeZone()
        assertEquals(name, NSTimeZone.localTimeZone.name)
        block()
    }
}
