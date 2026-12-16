package app.renkan.library.index

internal enum class EntryRole { Page, Metadata, Ignored }

/**
 * Rules for entry names inside a chapter archive or folder. Names are compared and stored, never
 * used as paths. Both `/` and `\` separate components, as some archivers write either.
 */
internal object EntryNames {

    private val pageExtensions = setOf("png", "jpg", "jpeg", "webp")

    /** False for names that would leave a root if extracted: absolute, drive, control or `..` names. */
    fun isSafe(name: String): Boolean {
        if (name.isEmpty() || name.any { it < ' ' || it == '\u007f' }) return false
        if (name[0] == '/' || name[0] == '\\') return false
        val components = name.split('/', '\\')
        val first = components.first()
        if (first.length >= 2 && first[1] == ':' && first[0].lowercaseChar() in 'a'..'z') return false
        return components.none { it == ".." }
    }

    /** A name that is safe and a single component, so a folder's file can be opened again by it. */
    fun isFileName(name: String): Boolean = isSafe(name) && '/' !in name && '\\' !in name

    /**
     * PNG, JPEG and WebP names in any folder are pages, judged by extension. `ComicInfo.xml` at the root
     * is metadata. Folders and the AppleDouble files that macOS adds are ignored.
     */
    fun role(name: String): EntryRole {
        val components = name.split('/', '\\')
        val fileName = components.last()
        if (fileName.isEmpty() || components.first() == "__MACOSX" || fileName.startsWith("._")) return EntryRole.Ignored
        if (components.size == 1 && fileName.equals("ComicInfo.xml", ignoreCase = true)) return EntryRole.Metadata
        val extension = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return if (extension in pageExtensions) EntryRole.Page else EntryRole.Ignored
    }
}
