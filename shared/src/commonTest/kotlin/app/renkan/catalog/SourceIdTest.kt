package app.renkan.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SourceIdTest {

    private val twoTo53 = 1L shl 53

    @Test
    fun idsAreWrittenAsSignedDecimalAndReadBackExactly() {
        val cases = mapOf(
            Long.MIN_VALUE to "-9223372036854775808",
            -1L to "-1",
            0L to "0",
            7L to "7",
            twoTo53 - 1 to "9007199254740991",
            twoTo53 to "9007199254740992",
            twoTo53 + 1 to "9007199254740993",
            twoTo53 + 2 to "9007199254740994",
            4508733312114627536L to "4508733312114627536",
            8074481155021144106L to "8074481155021144106",
            5132811728275817394L to "5132811728275817394",
            Long.MAX_VALUE to "9223372036854775807",
        )
        cases.forEach { (value, text) ->
            assertEquals(text, SourceId(value).toString())
            assertEquals(SourceId(value), SourceId.parse(text), text)
        }
        assertEquals(cases.size, cases.values.mapNotNull(SourceId::parse).toSet().size)
        assertNotEquals(SourceId(twoTo53).toString(), SourceId(twoTo53 + 1).toString())
    }

    @Test
    fun onlyTheWrittenFormIsRead() {
        val rejected = listOf(
            "", "-", "+", "+7", "007", "-07", "00", "-0", " 7", "7 ", "7\n", "\t7", "7_000", "1e3", "0x10", "7.0", "٣", "７",
            "9223372036854775808", "-9223372036854775809", "18446744073709551615", "99999999999999999999",
        )
        rejected.forEach { text -> assertNull(SourceId.parse(text), "'$text' was read") }
    }
}
