package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PublicationDateTest {

    @Test
    fun completeCalendarDatesAreAccepted() {
        assertEquals("2003-02-05", PublicationDate.ofOrNull(2003, 2, 5).toString())
        assertEquals("2024-02-29", PublicationDate.ofOrNull(2024, 2, 29).toString())
        assertEquals("2000-02-29", PublicationDate.ofOrNull(2000, 2, 29).toString())
        assertEquals("0001-01-01", PublicationDate.ofOrNull(1, 1, 1).toString())
        assertEquals("9999-12-31", PublicationDate.ofOrNull(9999, 12, 31).toString())
    }

    @Test
    fun datesOutsideTheCalendarAreRejected() {
        assertNull(PublicationDate.ofOrNull(2023, 2, 29))
        assertNull(PublicationDate.ofOrNull(1900, 2, 29))
        assertNull(PublicationDate.ofOrNull(2024, 4, 31))
        assertNull(PublicationDate.ofOrNull(2024, 13, 1))
        assertNull(PublicationDate.ofOrNull(2024, 0, 1))
        assertNull(PublicationDate.ofOrNull(2024, 1, 0))
        assertNull(PublicationDate.ofOrNull(0, 1, 1))
        assertNull(PublicationDate.ofOrNull(10_000, 1, 1))
        assertNull(PublicationDate.ofOrNull(-1, -1, -1))
        assertFailsWith<IllegalArgumentException> { PublicationDate(2023, 2, 29) }
    }

    @Test
    fun storedTextRoundTrips() {
        val date = PublicationDate(2003, 2, 5)
        assertEquals(date, PublicationDate.parse(date.toString()))
        assertFailsWith<IllegalArgumentException> { PublicationDate.parse("2003-2-5") }
        assertFailsWith<IllegalArgumentException> { PublicationDate.parse("2023-02-29") }
        assertFailsWith<IllegalArgumentException> { PublicationDate.parse("２００３-02-05") }
    }
}
