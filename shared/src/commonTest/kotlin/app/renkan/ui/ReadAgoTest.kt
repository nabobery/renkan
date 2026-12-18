package app.renkan.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ReadAgoTest {

    private val now = Instant.fromEpochMilliseconds(1_800_000_000_000)

    private fun ago(elapsed: Duration) = readAgo(now - elapsed, now)

    @Test
    fun saysHowLongAgoInTheLargestWholeUnit() {
        assertEquals("Just now", ago(59.seconds))
        assertEquals("1 minute ago", ago(1.minutes))
        assertEquals("59 minutes ago", ago(59.minutes + 59.seconds))
        assertEquals("1 hour ago", ago(1.hours))
        assertEquals("23 hours ago", ago(23.hours + 59.minutes))
        assertEquals("Yesterday", ago(1.days))
        assertEquals("Yesterday", ago(2.days - 1.seconds))
        assertEquals("2 days ago", ago(2.days))
    }

    @Test
    fun onlyTimesAfterNowAreFutureDates() {
        assertEquals("Just now", readAgo(now, now))
        assertEquals("Future date · 2027-01-15 UTC", readAgo(now + 1.nanoseconds, now))
        assertTrue(readAgo(Instant.fromEpochMilliseconds(Long.MAX_VALUE), now).startsWith("Future date"))
    }
}
