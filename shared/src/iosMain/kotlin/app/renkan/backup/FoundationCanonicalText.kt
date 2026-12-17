package app.renkan.backup

import platform.Foundation.NSString
import platform.Foundation.precomposedStringWithCanonicalMapping

object FoundationCanonicalText : CanonicalText {
    @Suppress("CAST_NEVER_SUCCEEDS")
    override fun nfc(text: String): String = (text as NSString).precomposedStringWithCanonicalMapping
}
