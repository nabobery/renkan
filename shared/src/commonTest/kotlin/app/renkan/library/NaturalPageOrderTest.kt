package app.renkan.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NaturalPageOrderTest {

    private fun sorted(vararg names: String): List<String> = names.toList().sortedWith(NaturalPageOrder)

    @Test
    fun numbersSortByValueRatherThanByCharacter() {
        assertEquals(listOf("1.png", "2.png", "10.png"), sorted("10.png", "2.png", "1.png"))
    }

    @Test
    fun numbersInsideNamesAndFoldersSortByValue() {
        assertEquals(
            listOf("ch2/p9.jpg", "ch2/p10.jpg", "ch10/p1.jpg"),
            sorted("ch10/p1.jpg", "ch2/p10.jpg", "ch2/p9.jpg"),
        )
    }

    @Test
    fun letterCaseDoesNotAffectOrder() {
        assertEquals(listOf("page2.png", "Page10.png"), sorted("Page10.png", "page2.png"))
    }

    @Test
    fun leadingZerosDoNotAffectNumericValue() {
        assertEquals(listOf("1.png", "002.png", "10.png"), sorted("10.png", "002.png", "1.png"))
    }

    @Test
    fun namesEqualAfterNormalizationKeepTheirInputOrder() {
        assertEquals(listOf("01.png", "1.png"), sorted("01.png", "1.png"))
        assertEquals(listOf("1.png", "01.png"), sorted("1.png", "01.png"))
        assertEquals(listOf("A.png", "a.png"), sorted("A.png", "a.png"))
        assertEquals(listOf("a.png", "A.png"), sorted("a.png", "A.png"))
    }

    @Test
    fun numbersLongerThanAnyIntegerTypeCompareByValue() {
        val nines = "9".repeat(40)
        val power = "1" + "0".repeat(40)
        assertEquals(listOf("$nines.png", "$power.png"), sorted("$power.png", "$nines.png"))

        val thousandDigits = "7".repeat(999)
        assertEquals(
            listOf("${thousandDigits}1.png", "${thousandDigits}2.png"),
            sorted("${thousandDigits}2.png", "${thousandDigits}1.png"),
        )
        assertEquals(0, NaturalPageOrder.compare("000$nines.png", "$nines.png"))
    }

    @Test
    fun shorterNameSortsFirstWhenItIsAPrefix() {
        assertEquals(listOf("page", "page1", "page1a"), sorted("page1a", "page", "page1"))
    }

    @Test
    fun comparisonIsAntisymmetricAndTransitive() {
        val names = listOf(
            "", "1", "01", "001a", "1a", "2", "10", "a", "A", "a1", "a01", "a2", "a10",
            "page 9", "page 10", "Page 10", "page-1", "page.png", "${"9".repeat(30)}", "1".repeat(31),
        )
        for (a in names) {
            for (b in names) {
                val ab = NaturalPageOrder.compare(a, b).sign
                assertEquals(-ab, NaturalPageOrder.compare(b, a).sign, "antisymmetry for '$a' and '$b'")
                for (c in names) {
                    if (ab <= 0 && NaturalPageOrder.compare(b, c) <= 0) {
                        assertTrue(NaturalPageOrder.compare(a, c) <= 0, "transitivity for '$a' <= '$b' <= '$c'")
                    }
                }
            }
        }
    }
}

private val Int.sign: Int get() = compareTo(0)
