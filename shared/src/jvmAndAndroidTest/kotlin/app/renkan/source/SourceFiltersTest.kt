package app.renkan.source

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class SourceFiltersTest {
    private class Select(name: String, vararg options: String) : Filter.Select<String>(name, arrayOf(*options))
    private class Text(name: String) : Filter.Text(name)
    private class Check(name: String, on: Boolean = false) : Filter.CheckBox(name, on)
    private class Tri(name: String) : Filter.TriState(name)
    private class Sort(name: String, vararg options: String, chosen: Selection? = null) : Filter.Sort(name, arrayOf(*options), chosen)
    private class Group(name: String, vararg filters: Any) : Filter.Group<Any>(name, filters.asList())

    private class Offering(val filters: () -> FilterList) : Source {
        override val id = 1L
        override val name = "Offering"
        override val supportsLatest = false
        override fun getFilterList() = filters()
        override suspend fun getPopularManga(page: Int): MangasPage = error("")
        override suspend fun getLatestUpdates(page: Int): MangasPage = error("")
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = error("")
        override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean): SMangaUpdate = error("")
        override suspend fun getPageList(chapter: SChapter): List<Page> = error("")
    }

    private fun list() = FilterList(
        Filter.Header("Narrow"), Filter.Separator(), Select("Type", "Any", "Series"), Text("Year"),
        Sort("Order", "Name", "Date", chosen = Filter.Sort.Selection(1, false)),
        Group("Genres", Check("Drama"), "not a filter", Check("Drama", on = true), Group("More", Tri("Comedy"))),
    )

    private val described = listOf(
        SourceFilter.Heading("Narrow"), SourceFilter.Heading(""), SourceFilter.Select("Type", listOf("Any", "Series"), 0), SourceFilter.Text("Year", ""),
        SourceFilter.Sort("Order", listOf("Name", "Date"), SortOrder(1, false)),
        SourceFilter.Group("Genres", listOf(SourceFilter.Toggle("Drama", false), SourceFilter.Toggle("Drama", true), SourceFilter.Group("More", listOf(SourceFilter.Include("Comedy", IncludeRule.Ignore))))),
    )

    @Test
    fun filtersAreDescribedAsTheSourceNestsThem() = assertEquals(described, SourceFilters.describe(list()))

    @Test
    fun choicesReachTheFiltersTheyNameAndAreTakenBack() = runBlocking {
        val kept = list()
        val choices = listOf(
            FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Series"))),
            FilterChoice(listOf(FilterStep("Year")), FilterValue.Text("1999")),
            FilterChoice(listOf(FilterStep("Order")), FilterValue.Sort(FilterStep("Name"), ascending = true)),
            FilterChoice(listOf(FilterStep("Genres"), FilterStep("Drama", 1, 2)), FilterValue.Toggle(false)),
            FilterChoice(listOf(FilterStep("Genres"), FilterStep("More"), FilterStep("Comedy")), FilterValue.Include(IncludeRule.Exclude)),
        )
        SourceFilters.narrowed(Offering { kept }, choices) { given ->
            assertEquals(
                listOf(
                    described[0], described[1], SourceFilter.Select("Type", listOf("Any", "Series"), 1), SourceFilter.Text("Year", "1999"),
                    SourceFilter.Sort("Order", listOf("Name", "Date"), SortOrder(0, true)),
                    SourceFilter.Group("Genres", listOf(SourceFilter.Toggle("Drama", false), SourceFilter.Toggle("Drama", false), SourceFilter.Group("More", listOf(SourceFilter.Include("Comedy", IncludeRule.Exclude))))),
                ),
                SourceFilters.describe(given),
            )
        }
        assertFailsWith<IllegalStateException> { SourceFilters.narrowed(Offering { kept }, choices) { error("The search failed.") } }
        assertEquals(described, SourceFilters.describe(kept))
    }

    @Test
    fun optionIsFoundByItsNameWhereverItMoved() = runBlocking {
        val choice = listOf(FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Series"))))
        suspend fun chosen(vararg options: String) = SourceFilters.narrowed(Offering { FilterList(Select("Type", *options)) }, choice) { (it.single() as Filter.Select<*>).state }
        assertEquals(3, chosen("Any", "Books", "Comics", "Series"))
        for (options in listOf(arrayOf("Any", "Books"), arrayOf("Any", "Series", "Series"), arrayOf("Series", "Books", "Series"))) {
            assertEquals(SourceProblem.FiltersChanged, assertFailsWith<SourceFailure> { chosen(*options) }.problem)
        }
    }

    @Test
    fun choiceAmongFiltersOfOneNameIsRefusedOnceTheirNumberChanged() = runBlocking {
        val second = listOf(FilterChoice(listOf(FilterStep("Drama", 1, 2)), FilterValue.Toggle(true)))
        val first = listOf(FilterChoice(listOf(FilterStep("Drama", 0, 2)), FilterValue.Toggle(true)))
        assertEquals(listOf(false, true), SourceFilters.narrowed(Offering { FilterList(Check("Drama"), Check("Drama")) }, second) { given -> given.map { it.state } })
        for (choice in listOf(first, second)) {
            for (left in listOf(FilterList(Check("Drama")), FilterList(Check("Drama"), Check("Drama"), Check("Drama")))) {
                assertEquals(SourceProblem.FiltersChanged, assertFailsWith<SourceFailure> { SourceFilters.narrowed(Offering { left }, choice) {} }.problem)
            }
        }
    }

    @Test
    fun choiceIsNeverAppliedToAFilterOfAnotherKind() = runBlocking {
        val wrong = listOf(
            FilterChoice(listOf(FilterStep("Year")), FilterValue.Toggle(true)), FilterChoice(listOf(FilterStep("Genres")), FilterValue.Toggle(true)),
            FilterChoice(listOf(FilterStep("Type"), FilterStep("Series")), FilterValue.Toggle(true)), FilterChoice(listOf(FilterStep("Genres"), FilterStep("Drama", 2, 3)), FilterValue.Toggle(true)),
            FilterChoice(emptyList(), FilterValue.Toggle(true)),
        )
        for (choice in wrong) {
            val failure = assertFailsWith<SourceFailure> { SourceFilters.narrowed(Offering(::list), listOf(choice)) { error("It was searched.") } }
            assertEquals(SourceProblem.FiltersChanged, failure.problem)
        }
    }
}
