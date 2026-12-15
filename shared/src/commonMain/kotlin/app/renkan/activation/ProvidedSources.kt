package app.renkan.activation

import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.SourceId

/** A source an extension's code created, as that code describes it. */
data class ProvidedSource(val id: SourceId, val name: String, val language: String)

/** How the sources of an extension's code differ from those its repository lists for the same version. */
sealed interface SourceDifference {
    val id: SourceId

    data class NotProvided(override val id: SourceId) : SourceDifference
    data class NotListed(override val id: SourceId) : SourceDifference
    data class OtherLanguage(override val id: SourceId, val listed: String, val provided: String) : SourceDifference

    /** Several sources have this ID, so it names none of them. */
    data class Repeated(override val id: SourceId) : SourceDifference
}

/**
 * Compares IDs and languages exactly, whatever languages the person chose. Names may differ, because
 * they identify nothing.
 */
fun CatalogPackage.differencesFrom(provided: List<ProvidedSource>): List<SourceDifference> {
    val byId = provided.groupBy { it.id }
    return sources.mapNotNull { listed ->
        val found = byId[listed.id]
        when {
            found == null -> SourceDifference.NotProvided(listed.id)
            found.size > 1 -> SourceDifference.Repeated(listed.id)
            found.single().language != listed.language -> SourceDifference.OtherLanguage(listed.id, listed.language, found.single().language)
            else -> null
        }
    } + (byId.keys - sources.mapTo(HashSet()) { it.id }).map(SourceDifference::NotListed)
}

/** The sources in a language the person chose to list. */
fun List<ProvidedSource>.chosenBy(choices: ContentChoices): List<ProvidedSource> =
    if (choices.languages.isEmpty()) this else filter { it.language in choices.languages }
