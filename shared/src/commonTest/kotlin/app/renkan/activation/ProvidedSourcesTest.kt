package app.renkan.activation

import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.SourceId
import kotlin.test.Test
import kotlin.test.assertEquals

class ProvidedSourcesTest {

    private fun listing(vararg sources: Pair<Long, String>) = CatalogPackage(
        "Example", "app.example.one", "https://one.example/one.apk", "", "", "1.6", 1, "1.6.1", ContentWarning.Safe,
        sources.map { (id, language) -> CatalogSource(SourceId(id), "Listed", language, "", emptyList(), null) },
    )

    private fun provided(vararg sources: Pair<Long, String>) = sources.map { (id, language) -> ProvidedSource(SourceId(id), "Provided", language) }

    @Test
    fun everyListedSourceWithItsExactIdAndLanguageMatchesInAnyOrder() {
        // Above 2^53, where neighbouring IDs are the same number to a floating point reader.
        val sources = arrayOf(4508733312114627536 to "all", 4508733312114627537 to "en", Long.MIN_VALUE to "pt-BR", Long.MAX_VALUE to "en")

        assertEquals(emptyList(), listing(*sources).differencesFrom(provided(*sources.reversedArray())))
    }

    @Test
    fun anIdThatIsOffByOneIsAnotherSource() {
        val differences = listing(4508733312114627536 to "all").differencesFrom(provided(4508733312114627537 to "all"))

        assertEquals(
            listOf(SourceDifference.NotProvided(SourceId(4508733312114627536)), SourceDifference.NotListed(SourceId(4508733312114627537))),
            differences,
        )
    }

    @Test
    fun eachKindOfDifferenceIsReported() {
        val differences = listing(1L to "en", 2L to "es", 3L to "pt-BR").differencesFrom(provided(1L to "en", 1L to "en", 3L to "pt", 0L to "en"))

        assertEquals(
            listOf(
                SourceDifference.Repeated(SourceId(1)),
                SourceDifference.NotProvided(SourceId(2)),
                SourceDifference.OtherLanguage(SourceId(3), listed = "pt-BR", provided = "pt"),
                SourceDifference.NotListed(SourceId(0)),
            ),
            differences,
        )
    }

    @Test
    fun aFactoryWithoutSourcesProvidesNothingThatIsListed() {
        assertEquals(listOf<SourceDifference>(SourceDifference.NotProvided(SourceId(1))), listing(1L to "en").differencesFrom(emptyList()))
    }

    @Test
    fun theChosenLanguagesLimitWhatIsShownAndNotWhatIsCompared() {
        val sources = provided(1L to "en", 2L to "es", 3L to "all", 4L to "es")

        assertEquals(sources, sources.chosenBy(ContentChoices()))
        assertEquals(listOf(SourceId(2), SourceId(4)), sources.chosenBy(ContentChoices(languages = setOf("es"))).map { it.id })
        assertEquals(emptyList(), sources.chosenBy(ContentChoices(languages = setOf("ES"))))
    }
}
