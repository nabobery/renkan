package app.renkan.source

import app.renkan.library.storage.SourceServer

/**
 * How an extension that reads from a person's own server is told about it, and how Renkan signs in
 * there. The extension gets the address, and [PLACEHOLDER] where it expects the key. Renkan adds
 * the key itself to each request for that server. A title's web page there and its key in the
 * extension differ only in what comes before its ID.
 *
 * Only extensions listed here can be set up, because which of an extension's settings is a secret
 * cannot be told from the extension alone.
 */
enum class ServerSignIn(val packageName: String, private val addressSetting: String, private val keySetting: String, val header: String, private val titlePage: String, private val titleKey: String) {
    Komga("eu.kanade.tachiyomi.extension.all.komga", "Address", "API key", "X-API-Key", titlePage = "/series/", titleKey = "/api/v1/series/"),
    ;

    fun settings(address: String): Map<String, String> = mapOf(addressSetting to address, keySetting to PLACEHOLDER)

    /** The key of the title that [link] names on the server at [address], or null when it names none there. */
    fun titleKey(address: String, link: String): String? {
        val page = SourceServer.parse(link.substringBefore('#').substringBefore('?'))?.address ?: return null
        val id = page.removePrefix(address + titlePage)
        return if (id != page && id.isNotEmpty() && id.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' }) address + titleKey + id else null
    }

    companion object {
        const val PLACEHOLDER = "kept-by-renkan"

        fun of(packageName: String): ServerSignIn? = entries.firstOrNull { it.packageName == packageName }
    }
}

/** The first web address in [text], such as what another app shared, without the punctuation around it, or null without one. */
fun linkIn(text: String): String? = webAddress.find(text)?.value?.trimEnd { it in ".,;:!?'*_)]}" }

private val webAddress = Regex("\\bhttps?://[^\\s<>\"“”‘’«»]+", RegexOption.IGNORE_CASE)
