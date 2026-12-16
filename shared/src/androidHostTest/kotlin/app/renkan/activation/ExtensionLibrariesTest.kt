package app.renkan.activation

import kotlin.test.Test
import kotlin.test.assertSame

/** The libraries only the Android app carries for extensions. */
class ExtensionLibrariesTest {
    @Test
    fun extensionsShareTheLibrariesOfTheApp() {
        val own = javaClass.classLoader!!
        val library = ExtensionLibrary(own, Any::class.java.classLoader)
        for (name in listOf("org.jsoup.Jsoup", "org.jsoup.nodes.Document", "okhttp3.OkHttpClient", "kotlinx.serialization.json.Json")) assertSame(own.loadClass(name), library.loadClass(name))
    }
}
