package app.renkan.catalog

import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ContentChoicesTest {

    private val catalog = assertIs<CatalogDecoding.Decoded>(
        CatalogDecoder.decode(
            CatalogFixtures.store(
                listOf(
                    extension("safe", listOf(source(1, language = "en"), source(2, language = "ja"))),
                    extension("unspecified", listOf(source(3)), contentWarning = 0),
                    extension("mixed", listOf(source(4)), contentWarning = 2),
                    extension("nsfw", listOf(source(5, language = "ja")), contentWarning = 3),
                    extension("unknown", listOf(source(6)), contentWarning = -8),
                    extension("empty", emptyList()),
                ),
            ),
        ),
    ).catalog

    private fun names(choices: ContentChoices) = catalog.listedBy(choices).packages.map { it.extension.packageName }

    @Test
    fun onlyPackagesDeclaredSafeAreListedAtFirst() {
        assertEquals(listOf("safe", "empty"), names(ContentChoices()))
        assertEquals(4, catalog.listedBy(ContentChoices()).hiddenByContent)
    }

    @Test
    fun eachKindOfContentIsChosenOnItsOwn() {
        val kinds = mapOf(ContentKind.Unspecified to "unspecified", ContentKind.Mixed to "mixed", ContentKind.Nsfw to "nsfw", ContentKind.Unrecognized to "unknown")
        for ((kind, name) in kinds) assertEquals(setOf("safe", name, "empty"), names(ContentChoices(content = setOf(kind))).toSet())
        assertEquals(catalog.packages, catalog.listedBy(ContentChoices(content = ContentKind.entries.toSet())).packages.map { it.extension })
    }

    @Test
    fun chosenLanguagesKeepOnlyTheirSourcesWithoutChangingThePackage() {
        val listed = catalog.listedBy(ContentChoices(languages = setOf("ja")))

        assertEquals(listOf(SourceId(2)), listed.packages.single().sources.map { it.id })
        assertEquals(catalog.packages.first(), listed.packages.single().extension)
        assertEquals(4, listed.hiddenByContent)
        assertEquals(1, listed.hiddenByLanguage)
    }

    @Test
    fun everyWarningKeepsItsNumber() {
        for (code in listOf(0L, 1L, 2L, 3L, 4L, -1L, Long.MIN_VALUE)) assertEquals(code, ContentWarning.of(code).code)
    }
}
