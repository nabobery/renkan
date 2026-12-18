package app.renkan.backup

import java.text.Normalizer

object JavaCanonicalText : CanonicalText {
    override fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
}
