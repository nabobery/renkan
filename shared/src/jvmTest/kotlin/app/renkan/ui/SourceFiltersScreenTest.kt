package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import app.renkan.library.storage.SavedSearch
import app.renkan.library.storage.SavedSearchId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.FilterChoice
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.ListedTitle
import app.renkan.source.SourceAbilities
import app.renkan.source.SourceFilter
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceStanding
import app.renkan.source.SourcesState
import app.renkan.source.explanation
import app.renkan.ui.SourcesScreenTest.FakeSources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalTestApi::class)
class SourceFiltersScreenTest {
    private val home = ConfiguredSource(SourceInstanceId("home"), "Home", "https://library.example", SourceStanding.Ready, 1, "app.example")
    private val work = home.copy(id = SourceInstanceId("work"), name = "Work")
    private val writer = SourceFilter.Text("Writer", "")
    private val unread = SourceFilter.Toggle("Unread", false)
    private val chosen = FilterChoice(listOf(FilterStep("Unread")), FilterValue.Toggle(true))
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private fun browse(vararg filters: SourceFilter) = Browsing(home.id, offers = SourceAbilities(false, filters.toList()))

    private fun test(browsing: Browsing, large: Boolean = false, body: ComposeUiTest.(FakeSources) -> Unit) {
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(home, work), browsing = browsing))
        runDesktopComposeUiTest(width = if (large) 360 else 500, height = if (large) 640 else 1200) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, if (large) 2f else 1f)) {
                    RenkanApp(darkTheme = false, sources = sources)
                }
            }
            onNodeWithText("Sources").performClick()
            body(sources)
        }
    }

    private fun FakeSources.show(browsing: Browsing) = state.update { it.copy(browsing = browsing) }

    @Test
    fun duplicateFiltersKeepTheirOccurrenceWhenAnotherRowAppears() = test(browse(writer, writer)) { sources ->
        onNodeWithText("Filters").performClick()
        onNodeWithText("Writer (2 of 2)").performTextInput("Ann")
        val choice = FilterChoice(listOf(FilterStep("Writer", 1, 2)), FilterValue.Text("Ann"))
        assertEquals(listOf(choice), sources.state.value.browsing!!.filters)
        sources.show(browse(unread, writer, writer).copy(filters = listOf(choice)))
        onNode(hasText("Writer (2 of 2)") and hasText("Ann")).assertIsDisplayed()
        sources.show(browse(unread, writer).copy(filters = listOf(choice)))
        onNodeWithText("no longer offers: Writer", substring = true).assert(polite)
        onNodeWithText("Search with these").assertIsNotEnabled()
    }

    @Test
    fun nestedOptionsKeepBothGroupAndOptionOccurrencesWhenFolded() {
        val order = SourceFilter.Sort("Order", listOf("Date", "Date"), null)
        val group = SourceFilter.Group("More", listOf(SourceFilter.Group("Books", listOf(order))))
        test(browse(SourceFilter.Group("More", emptyList()), group)) { sources ->
            onNodeWithText("Filters").performClick()
            onNodeWithText("Order").performClick()
            onNodeWithText("Date (2 of 2), descending").performClick()
            val path = listOf(FilterStep("More", 1, 2), FilterStep("Books"), FilterStep("Order"))
            val choice = FilterChoice(path, FilterValue.Sort(FilterStep("Date", 1, 2), false))
            assertEquals(listOf(choice), sources.state.value.browsing!!.filters)
            onNodeWithText("More (2 of 2)").assert(isHeading()).performClick()
            onNodeWithText("Order").assertDoesNotExist()
            onNodeWithText("More (2 of 2)").performClick()
            onNodeWithText("Date (2 of 2), descending").assertIsDisplayed()
            onNodeWithText("Search with these").performClick()
            assertEquals("list ${SourceQuery.Search("", listOf(choice))}", sources.calls.last())
        }
    }

    @Test
    fun onlyALoadedListCanEstablishThatAFilterIsGone() = test(Browsing(home.id, filters = listOf(chosen))) { sources ->
        onNodeWithText("Filters (1)").performClick()
        onNodeWithText("Asking the source…").assertIsDisplayed()
        onNodeWithText("no longer offers", substring = true).assertDoesNotExist()
        sources.show(browse().copy(filters = listOf(chosen)))
        onNodeWithText("The source no longer offers: Unread. Reset the filters to search again.").assert(polite)
        onNodeWithText("Search with these").assertIsNotEnabled()
        onNodeWithText("Reset").performClick()
        onNodeWithText("Search with these").assertIsEnabled()
        assertEquals(listOf("choose []"), sources.calls)
    }

    @Test
    fun failedLoadKeepsChoicesAndWaitsForRetry() = test(Browsing(home.id, filters = listOf(chosen), offersProblem = SourceProblem.ServerFailed)) { sources ->
        onNodeWithText("Filters (1)").performClick()
        onNodeWithText(SourceProblem.ServerFailed.explanation(), substring = true).assert(polite)
        onNodeWithText("no longer offers", substring = true).assertDoesNotExist()
        assertEquals(emptyList(), sources.calls)
        onNodeWithText("Load the filters again").performClick()
        assertEquals(listOf("load filters"), sources.calls)
        sources.show(browse(unread).copy(filters = listOf(chosen)))
        onNodeWithText("Unread").assertIsOn()
    }

    @Test
    fun resetRestoresSourceDefaultsAfterLongInput() = test(browse(writer.copy(text = "Any"), unread)) { sources ->
        onNodeWithText("Filters").performClick()
        onNode(hasSetTextAction()).performTextReplacement("W".repeat(501))
        onNodeWithText("W".repeat(500)).assertExists()
        onNodeWithText("Unread").performClick()
        onNodeWithText("Reset").performClick()
        onNodeWithText("Any").assertIsDisplayed()
        onNodeWithText("Unread").assertIsOff()
        onNodeWithText("Reset").assertIsNotEnabled()
        assertEquals(emptyList(), sources.state.value.browsing!!.filters)
    }

    @Test
    fun matchingPathsDoNotHideChangedOptionsOrKinds() {
        val order = FilterChoice(listOf(FilterStep("Order")), FilterValue.Sort(FilterStep("Date", 1, 2), true))
        val type = FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Series")))
        val choices = listOf(chosen, order, type)
        val visit = browse(
            SourceFilter.Text("Unread", ""),
            SourceFilter.Sort("Order", listOf("Date"), null),
            SourceFilter.Select("Type", listOf("Book"), 0),
        )
        test(visit.copy(filters = choices)) { sources ->
            onNodeWithText("Filters (3)").performClick()
            onNodeWithText("no longer offers: Unread, Order, Type", substring = true).assert(polite)
            onNodeWithText("Search with these").assertIsNotEnabled()
            assertEquals(choices, sources.state.value.browsing!!.filters)
            assertEquals(emptyList(), sources.calls)
        }
    }

    @Test
    fun repeatingASavedSearchKeepsTheStaleChoiceUntilExplicitlyReplaced() {
        val old = FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Series")))
        val query = SourceQuery.Search("seed", listOf(old))
        val saved = SavedSearch(SavedSearchId("one"), "My series", query)
        val visit = browse(SourceFilter.Select("Type", listOf("Any", "Book"), 0)).copy(saved = listOf(saved))
        test(visit) { sources ->
            onNodeWithText("Filters").performClick()
            onNodeWithText("Saved searches").assert(isHeading())
            onNodeWithText("My series").performClick()
            assertEquals(listOf("list $query"), sources.calls)
            sources.show(visit.copy(query = query, filters = query.filters, problem = SourceProblem.FiltersChanged))
            onNodeWithText(SourceProblem.FiltersChanged.explanation()).assert(polite)
            onNodeWithText("Filters (1)").performClick()
            onNodeWithText("no longer offers: Type", substring = true).assert(polite)
            onNodeWithText("Series (no longer offered)").assertIsDisplayed()
            onNodeWithText("Search with these").assertIsNotEnabled()
            onNodeWithText("Type").performClick()
            onNodeWithText("Book").performClick()
            onNodeWithText("Search with these").performClick()
            val replacement = old.copy(value = FilterValue.Option(FilterStep("Book")))
            assertEquals("list ${query.copy(filters = listOf(replacement))}", sources.calls.last())
        }
    }

    @Test
    fun filterTextAndSearchSurviveATitleVisit() = test(browse(writer).copy(titles = listOf(ListedTitle("/seed", "Seed")))) { sources ->
        onNode(hasSetTextAction()).performTextInput("seed")
        onNodeWithText("Filters").performClick()
        onNode(hasSetTextAction()).performTextInput("Ann")
        onNodeWithContentDescription("Back to the list").performClick()
        onNodeWithText("Seed").performClick()
        onNodeWithContentDescription("Back to the list").performClick()
        onNodeWithText("seed").assertExists()
        onNodeWithText("Filters (1)").performClick()
        onNodeWithText("Ann").assertExists()
        onNodeWithText("Search with these").performClick()
        assertEquals("list ${SourceQuery.Search("seed", sources.state.value.browsing!!.filters)}", sources.calls.last())
    }

    @Test
    fun changingAccountsDropsTypedTextAndTheOpenSaveDialog() {
        val query = SourceQuery.Search("Private")
        val saved = SavedSearch(SavedSearchId("one"), "My books", SourceQuery.Search("books"))
        test(browse(writer).copy(query = query, saved = listOf(saved))) { sources ->
            onNodeWithText("Save this search…").performClick()
            onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Draft")
            sources.show(browse(writer).copy(source = work.id, query = SourceQuery.Search("Other")))
            onNodeWithText("Draft").assertDoesNotExist()
            onNodeWithText("My books").assertDoesNotExist()
            onNodeWithText("Other").assertExists()
            onNodeWithText("Filters").performClick()
            onNode(hasSetTextAction()).performTextInput("Another writer")
            sources.show(browse(writer))
            onNodeWithText("Private").assertDoesNotExist()
            onNodeWithText("Filters").performClick()
            onNodeWithText("Another writer").assertDoesNotExist()
        }
    }

    @Test
    fun saveOnlyOffersTheSearchThatWasRunAndDeleteUsesItsSavedName() {
        val query = SourceQuery.Search("seed")
        val visit = browse(unread).copy(query = query)
        test(visit) { sources ->
            onNode(hasSetTextAction()).performTextReplacement("draft")
            onNodeWithText("Save this search…").assertDoesNotExist()
            onNodeWithText("Filters").performClick()
            onNodeWithContentDescription("Save this search…").assertDoesNotExist()
            onNodeWithContentDescription("Back to the list").performClick()
            onNode(hasSetTextAction()).performTextReplacement("seed")
            onNodeWithText("Save this search…").assertIsDisplayed()
            val saved = SavedSearch(SavedSearchId("one"), "To read", query)
            sources.show(visit.copy(saved = listOf(saved)))
            onNodeWithText("Filters").performClick()
            onNodeWithText("To read").assertIsSelected()
            onNodeWithContentDescription("Save this search…").assertDoesNotExist()
            onNodeWithText("Delete the saved search “To read”").performClick()
            assertEquals(listOf("delete To read"), sources.calls)
        }
    }

    @Test
    fun savingFromFiltersBoundsTheNameAndWarnsBeforeReplacing() {
        val saved = SavedSearch(SavedSearchId("one"), "Taken", SourceQuery.Search("books"))
        test(browse(unread).copy(query = SourceQuery.Search("x".repeat(250)), saved = listOf(saved))) { sources ->
            onNodeWithText("Filters").performClick()
            onNodeWithContentDescription("Save this search…").performClick()
            onNodeWithText("x".repeat(200)).assertExists()
            onNode(hasSetTextAction()).performTextReplacement(" Taken ")
            onNodeWithText("This replaces the saved search with that name.").assert(polite)
            onNodeWithText("Save").performClick()
            assertEquals("save Taken", sources.calls.last())
            onNodeWithText("Unread").performClick()
            onNodeWithContentDescription("Save this search…").assertDoesNotExist()
        }
    }

    @Test
    fun keyboardClosesOptionsAndSaveWithoutLeavingFilters() {
        val visit = browse(SourceFilter.Select("Type", listOf("Any", "Series"), 0)).copy(query = SourceQuery.Search("seed"))
        test(visit, large = true) { sources ->
            onNodeWithText("Filters").performScrollTo().performClick()
            onNodeWithContentDescription("Save this search…").requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Save").assertIsDisplayed()
            onNodeWithText("Cancel").assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.Escape) }
            onNodeWithText("Save").assertDoesNotExist()
            onNodeWithText("Type").performScrollTo().requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Type").performKeyInput { pressKey(Key.Tab) }
            onNode(isFocused()).assert(hasText("Any")).performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("Series").assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.Escape) }
            onNodeWithText("Series").assertDoesNotExist()
            onNodeWithText("Search with these").assertIsDisplayed()
            assertEquals(emptyList(), sources.calls)
        }
    }

    @Test
    fun keyboardReachesTheLastFilterAndDismissesAtDoubleType() = test(browse(*Array(40) { SourceFilter.Toggle("Choice $it", false) }), large = true) { sources ->
        onNodeWithText("Filters").performScrollTo().performClick()
        onNodeWithText("Search with these").requestFocus().performKeyInput { pressKey(Key.Tab) }
        repeat(39) {
            onNode(isFocused()).assert(hasText("Choice $it")).assertIsDisplayed().performKeyInput { pressKey(Key.Tab) }
        }
        val last = onNodeWithText("Choice 39").assertIsFocused().assertIsDisplayed()
        last.performKeyInput { pressKey(Key.Enter) }
        last.assertIsOn()
        val search = onNodeWithText("Search with these").assertIsDisplayed()
        assertTrue(search.getUnclippedBoundsInRoot().bottom <= last.getUnclippedBoundsInRoot().top)
        last.performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Filters (1)").assertExists()
        assertEquals(listOf(chosen.copy(path = listOf(FilterStep("Choice 39")))), sources.state.value.browsing!!.filters)
    }
}
