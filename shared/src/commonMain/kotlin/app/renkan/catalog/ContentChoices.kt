package app.renkan.catalog

/** Kinds of content a person chooses to list. Packages declared safe are always listed. */
enum class ContentKind(internal val code: String) {
    Unspecified("unspecified"),
    Mixed("mixed"),
    Nsfw("nsfw"),

    /** A warning this version does not know. */
    Unrecognized("unrecognized"),
    ;

    companion object {
        /** The kind a package with [warning] belongs to, or null when it is declared safe. */
        fun of(warning: ContentWarning): ContentKind? = when (warning) {
            ContentWarning.Safe -> null
            ContentWarning.Unspecified -> Unspecified
            ContentWarning.Mixed -> Mixed
            ContentWarning.Nsfw -> Nsfw
            is ContentWarning.Unrecognized -> Unrecognized
        }

        internal fun fromCode(code: String): ContentKind =
            entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Unknown content kind $code")
    }
}

/**
 * What the person chose to list from every repository. No [languages] means all of them. Only
 * packages declared safe are listed until the person adds other kinds of [content].
 */
data class ContentChoices(val languages: Set<String> = emptySet(), val content: Set<ContentKind> = emptySet())

/**
 * The packages of a catalog that [ContentChoices] list, each with only its sources in a chosen
 * language, in index order. [hiddenByContent] and [hiddenByLanguage] count the packages left out;
 * one left out for both reasons counts as hidden by content.
 */
data class ListedCatalog(val packages: List<ListedPackage>, val hiddenByContent: Int, val hiddenByLanguage: Int)

/** [extension] as published, and the [sources] of it to list. */
data class ListedPackage(val extension: CatalogPackage, val sources: List<CatalogSource>)

fun SourceCatalog.listedBy(choices: ContentChoices): ListedCatalog {
    var hiddenByContent = 0
    var hiddenByLanguage = 0
    val listed = packages.mapNotNull { extension ->
        val kind = ContentKind.of(extension.contentWarning)
        if (kind != null && kind !in choices.content) {
            hiddenByContent++
            return@mapNotNull null
        }
        if (choices.languages.isEmpty()) return@mapNotNull ListedPackage(extension, extension.sources)
        val sources = extension.sources.filter { it.language in choices.languages }
        if (sources.isEmpty()) {
            hiddenByLanguage++
            null
        } else {
            ListedPackage(extension, sources)
        }
    }
    return ListedCatalog(listed, hiddenByContent, hiddenByLanguage)
}
