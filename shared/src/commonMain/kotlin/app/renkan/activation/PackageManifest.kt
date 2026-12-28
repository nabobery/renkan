package app.renkan.activation

import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat

/**
 * What a package file declares about itself, as its platform reads it. [metadata] holds the values of
 * the application's entries with the types they were written in.
 */
class PackageManifest(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val features: Set<String>,
    val metadata: Map<String, Any?>,
) {
    /** Describes the package signed by [signers] whose file has [digest], or returns null when it is not an extension. */
    fun describe(signers: Set<Sha256>, digest: Sha256, format: PackageFormat): InspectedPackage? {
        val entryClasses = entryClasses()
        if (FEATURE !in features || entryClasses.isEmpty()) return null
        return InspectedPackage(packageName, versionCode, extensionLibrary(), signers, digest, contentWarning(), entryClasses, format = format)
    }

    /**
     * One entry names every class, and leaves out the package name of those that start with a dot.
     * Empty when the full names together are longer than [MAX_ENTRY_CLASS_CHARACTERS].
     */
    private fun entryClasses(): List<String> {
        val declared = metadata[SOURCE_CLASS] as? String ?: return emptyList()
        if (declared.length > MAX_ENTRY_CLASS_CHARACTERS) return emptyList()
        val names = declared.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val characters = names.sumOf { it.length.toLong() + if (it.startsWith('.')) packageName.length else 0 }
        if (characters > MAX_ENTRY_CLASS_CHARACTERS) return emptyList()
        return names.map { if (it.startsWith('.')) packageName + it else it }
    }

    /** Older packages name their library only as the start of their version name. */
    private fun extensionLibrary(): String? = when {
        LIBRARY in metadata -> metadata[LIBRARY]?.toString()
        else -> versionName?.substringBeforeLast('.', missingDelimiterValue = "")?.ifEmpty { null }
    }

    /** Packages number their warnings from 0, unlike the catalog, whose 0 means that none is given. */
    private fun contentWarning(): ContentWarning = when {
        WARNING in metadata -> warning(metadata[WARNING], ContentWarning.Safe, ContentWarning.Mixed, ContentWarning.Nsfw)
        OLDER_WARNING in metadata -> warning(metadata[OLDER_WARNING], ContentWarning.Safe, ContentWarning.Nsfw)
        else -> ContentWarning.Unspecified
    }

    private fun warning(value: Any?, vararg known: ContentWarning): ContentWarning =
        (value as? Int).let { number -> known.getOrNull(number ?: -1) ?: ContentWarning.Unrecognized(number?.toLong() ?: -1) }

    private companion object {
        const val FEATURE = "tachiyomi.extension"
        const val SOURCE_CLASS = "tachiyomi.extension.class"
        const val LIBRARY = "tachiyomix.extensionLib"
        const val WARNING = "tachiyomix.contentWarning"
        const val OLDER_WARNING = "tachiyomi.extension.nsfw"

        /** Far above what published extensions declare, and small enough to hand to another process. */
        const val MAX_ENTRY_CLASS_CHARACTERS = 64 * 1024
    }
}
