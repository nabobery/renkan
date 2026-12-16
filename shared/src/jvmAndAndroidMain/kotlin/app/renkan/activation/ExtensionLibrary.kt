package app.renkan.activation

/**
 * Finds the classes extensions are built for but do not contain: first those of [system], then the
 * ones [own] has of these libraries. Every package loaded with the same instance shares them, which
 * is what lets an extension call the Runtime.
 *
 * This keeps extensions from depending on other code of Renkan's. It is no protection: what the code
 * can reach is decided by the process it runs in.
 */
internal class ExtensionLibrary(private val own: ClassLoader, system: ClassLoader?) : ClassLoader(system) {

    override fun findClass(name: String): Class<*> =
        if (PACKAGES.any(name::startsWith)) own.loadClass(name) else throw ClassNotFoundException(name)

    private companion object {
        val PACKAGES = listOf(
            "androidx.preference.", "com.squareup.zstd.", "eu.kanade.tachiyomi.", "kotlin.", "kotlinx.coroutines.", "kotlinx.serialization.", "okhttp3.", "okio.",
            "org.jsoup.", "uy.kohesive.injekt.",
        )
    }
}
