package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Runs the platform's own adapter. Aidoku's text comparison treats canonically equal text as one. */
class CanonicalTextTest {

    private val canonical = platformCanonicalText()

    @Test
    fun canonicallyEqualTextHasOneForm() {
        mapOf(
            "cafe\u0301" to "caf\u00E9",
            "caf\u00E9" to "caf\u00E9",
            "\u1112\u1161\u11AB" to "\uD55C",
            "a\u0323\u0307" to "\u1EA1\u0307",
            "a\u0307\u0323" to "\u1EA1\u0307",
            "\u212B" to "\u00C5",
            "\u0958" to "\u0915\u093C",
            "a\u0000e\u0301" to "a\u0000\u00E9",
            "\uD834\uDD5E" to "\uD834\uDD57\uD834\uDD65",
        ).forEach { (text, expected) -> assertEquals(expected, canonical.nfc(text)) }
    }

    @Test
    fun caseCompatibilityFormsAndSpacesStayDifferent() {
        listOf("Cafe" to "cafe", "\uFB01" to "fi", "\uFF21" to "A", "\u2460" to "1", "a " to "a", "\u00DF" to "ss")
            .forEach { (one, other) -> assertNotEquals(canonical.nfc(one), canonical.nfc(other)) }
        listOf("", "plain", "\uFB01", "\uFF21", " a ", "\uD83D\uDE00", "a\u0000b").forEach { assertEquals(it, canonical.nfc(it)) }
    }
}
