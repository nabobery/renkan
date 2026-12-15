package app.renkan.source

/**
 * How an extension that reads from a person's own server is told about it, and how Renkan signs in
 * there. The extension gets the address, and [PLACEHOLDER] where it expects the key. Renkan adds
 * the key itself to each request for that server.
 *
 * Only extensions listed here can be set up, because which of an extension's settings is a secret
 * cannot be told from the extension alone.
 */
enum class ServerSignIn(val packageName: String, private val addressSetting: String, private val keySetting: String, val header: String) {
    Komga("eu.kanade.tachiyomi.extension.all.komga", "Address", "API key", "X-API-Key"),
    ;

    fun settings(address: String): Map<String, String> = mapOf(addressSetting to address, keySetting to PLACEHOLDER)

    companion object {
        const val PLACEHOLDER = "kept-by-renkan"

        fun of(packageName: String): ServerSignIn? = entries.firstOrNull { it.packageName == packageName }
    }
}
