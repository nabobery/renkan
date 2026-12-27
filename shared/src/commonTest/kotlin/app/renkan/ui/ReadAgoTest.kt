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
    private val zeroOffset: (Instant) -> Duration = { Duration.ZERO }

    private fun ago(elapsed: Duration) = readAgo(now - elapsed, now, zeroOffset)

    @Test
    fun saysHowLongAgoInTheLargestWholeUnit() {
        assertEquals("Just now", ago(59.seconds))
        assertEquals("1 minute ago", ago(1.minutes))
        assertEquals("59 minutes ago", ago(59.minutes + 59.seconds))
        assertEquals("1 hour ago", ago(1.hours))
        assertEquals("23 hours ago", ago(23.hours + 59.minutes))
        assertEquals("Yesterday", ago(1.days))
        assertEquals("1 day ago", ago(2.days - 1.seconds))
        assertEquals("2 days ago", ago(2.days))
    }

    @Test
    fun onlyTimesAfterNowAreFutureDates() {
        assertEquals("Just now", readAgo(now, now, zeroOffset))
        assertEquals("Future date · 2027-01-15", readAgo(now + 1.nanoseconds, now, zeroOffset))
        assertTrue(readAgo(Instant.fromEpochMilliseconds(Long.MAX_VALUE), now, zeroOffset).startsWith("Future date"))
    }

    @Test
    fun eachReadUsesItsOwnOffsetAcrossDaylightSaving() {
        val before = Instant.parse("2026-03-08T07:30:00Z")
        val after = Instant.parse("2026-03-09T07:30:00Z")
        val transition = Instant.parse("2026-03-08T10:00:00Z")
        val offsetAt: (Instant) -> Duration = { if (it < transition) (-8).hours else (-7).hours }
        assertEquals("2026-03-07", before.localDate(offsetAt(before)))
        assertEquals("2026-03-09", after.localDate(offsetAt(after)))
        assertEquals("1 day ago", readAgo(before, after, offsetAt))
        assertEquals("Yesterday", readAgo(before + 1.hours, after + 1.hours, offsetAt))
    }

    @Test
    fun yesterdayCanStartMoreThanTwoElapsedDaysAgoWhenTheClocksGoBack() {
        val read = Instant.parse("2026-11-01T07:10:00Z")
        val now = Instant.parse("2026-11-03T07:40:00Z")
        val transition = Instant.parse("2026-11-01T09:00:00Z")
        assertEquals("Yesterday", readAgo(read, now, { if (it < transition) (-7).hours else (-8).hours }))
    }

    @Test
    fun aFutureInstantCanHaveAnEarlierWallTimeWhenTheClocksGoBack() {
        val first = Instant.parse("2026-11-01T08:55:00Z")
        val second = first + 10.minutes
        assertEquals("Future date · 2026-11-01", readAgo(second, first, { if (it == first) (-7).hours else (-8).hours }))
    }
}
