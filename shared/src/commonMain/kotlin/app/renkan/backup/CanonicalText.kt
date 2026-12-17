package app.renkan.backup

/**
 * Finds text that Aidoku treats as equal although it is stored differently, such as both forms of "é".
 * Each platform has its own adapter, because common Kotlin has none.
 */
fun interface CanonicalText {
    /** [text] in Unicode's normalization form C. Case and compatibility forms stay as they are. */
    fun nfc(text: String): String
}
