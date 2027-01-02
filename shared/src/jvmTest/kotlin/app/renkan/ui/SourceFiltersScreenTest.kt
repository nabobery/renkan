package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.test.hasScrollToNodeAction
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
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.library.storage.SavedSearch
import app.renkan.library.storage.SavedSearchId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.FilterChoice
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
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
            onNodeWithText("Browse").performClick()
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
    fun unsupportedFiltersKeepChoicesWithoutOfferingAnIneffectiveRetry() = test(
        Browsing(home.id, filters = listOf(chosen), offersProblem = SourceProblem.Unsupported),
    ) {
        onNodeWithText("Filters (1)").performClick()
        onNodeWithText("This source doesn't support loading filters.").assert(polite)
        onNodeWithText("Load the filters again").assertDoesNotExist()
        onNodeWithText("Reset").assertIsEnabled()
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
    fun keyboardReachesTheLastWrappedSavedSearchAtDoubleType() {
        val saved = List(9) {
            val name = if (it % 2 == 0) "Books $it " + "with a long name ".repeat(6) else "Books $it"
            SavedSearch(SavedSearchId("$it"), name, SourceQuery.Search("books $it", listOf(chosen)))
        }
        test(browse(unread).copy(saved = saved), large = true) { sources ->
            onNodeWithText("Filters").performScrollTo().performClick()
            val first = onNodeWithText(saved.first().name).getUnclippedBoundsInRoot()
            val second = onNodeWithText(saved[1].name).getUnclippedBoundsInRoot()
            assertTrue(second.top >= first.bottom + 8.dp)
            onNodeWithText("Search with these").requestFocus().performKeyInput { pressKey(Key.Tab) }
            for (search in saved) {
                val chip = onNodeWithText(search.name).assertIsFocused().assertIsDisplayed()
                val bounds = chip.getUnclippedBoundsInRoot()
                assertTrue(bounds.left >= 0.dp && bounds.right <= 360.dp)
                chip.performKeyInput { pressKey(if (search == saved.last()) Key.Enter else Key.Tab) }
            }
            onNodeWithText("books 8").assertExists()
            assertEquals(listOf("list ${saved.last().query}"), sources.calls)
        }
    }

    @Test
    fun toolbarBackClosesChoicesAndRestoresFocusBeforeLeavingFilters() {
        test(browse(SourceFilter.Select("Type", listOf("Any", "Series"), 0))) { sources ->
            onNodeWithText("Filters").performClick()
            onNodeWithText("Type").performClick()
            onNodeWithText("Series").requestFocus()
            onNodeWithContentDescription("Back to the list").performClick()
            onNodeWithText("Series").assertDoesNotExist()
            onNodeWithText("Type").assertIsFocused()
            onNodeWithText("Search with these").assertIsDisplayed()
            onNodeWithContentDescription("Back to the list").performClick()
            onNodeWithText("Search with these").assertDoesNotExist()
            onNodeWithText("Search this source").assertIsDisplayed()
            assertEquals(emptyList(), sources.calls)
        }
    }

    @Test
    fun systemBackClosesChoicesBeforeLeavingFilters() = runDesktopComposeUiTest {
        val visit = browse(SourceFilter.Select("Type", listOf("Any", "Series"), 0))
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(home), browsing = visit))
        val handlers = mutableListOf<() -> Unit>()
        setContent {
            RenkanApp(darkTheme = false, sources = sources, backHandler = { enabled, action ->
                val current by rememberUpdatedState(action)
                DisposableEffect(enabled) {
                    val back = { current() }
                    if (enabled) handlers.add(back)
                    onDispose { handlers.remove(back) }
                }
            })
        }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        onNodeWithText("Filters").performClick()
        onNodeWithText("Type").performClick()
        onNodeWithText("Series").requestFocus()
        runOnIdle { handlers.last()() }
        onNodeWithText("Series").assertDoesNotExist()
        onNodeWithText("Type").assertIsFocused()
        runOnIdle { handlers.last()() }
        onNodeWithText("Search with these").assertDoesNotExist()
        onNodeWithText("Filters").assertIsDisplayed()
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun choosingAnOptionRestoresFocusToTheParentEvenAfterScrolling() {
        val type = SourceFilter.Select("Type", List(40) { "Series $it" }, 0)
        val old = FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Old")))
        val visit = browse(type, *Array(20) { SourceFilter.Toggle("Later $it", false) }).copy(filters = listOf(old))
        test(visit, large = true) { sources ->
            onNodeWithText("Filters (1)").performScrollTo().performClick()
            onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Type"))
            onNodeWithText("Type").performClick()
            onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Series 39"))
            onNodeWithText("Series 39").requestFocus().assertIsDisplayed()
            onNodeWithText("Type").assertDoesNotExist()
            onNodeWithText("Series 39").performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Type").assertIsDisplayed().assertIsFocused().assert(hasText("Series 39"))
            val choice = FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Series 39")))
            assertEquals(listOf(choice), sources.state.value.browsing!!.filters)
        }
    }

    @Test
    fun replacingTheLastMissingOptionReturnsToTypeWhenSavedSearchesAlsoDisappear() {
        val type = SourceFilter.Select("Type", List(40) { "Series $it" }, 0)
        val old = FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Old")))
        val saved = SavedSearch(SavedSearchId("one"), "Books", SourceQuery.Search("books"))
        val visit = browse(unread, type, *Array(20) { SourceFilter.Toggle("Later $it", false) })
            .copy(filters = listOf(old), saved = listOf(saved))
        test(visit, large = true) { sources ->
            onNodeWithText("Filters (1)").performScrollTo().performClick()
            onNodeWithText("no longer offers: Type", substring = true).assertIsDisplayed()
            val list = onNode(hasScrollToNodeAction())
            list.performScrollToNode(hasText("Type"))
            onNodeWithText("Type").performClick()
            onNodeWithText("Reset").requestFocus()
            list.performScrollToNode(hasText("Series 39"))
            onNodeWithText("Type").assertDoesNotExist()
            mainClock.autoAdvance = false
            onNodeWithText("Series 39").performClick()
            sources.show(sources.state.value.browsing!!.copy(saved = emptyList()))
            mainClock.autoAdvance = true
            assertEquals(listOf(old.copy(value = FilterValue.Option(FilterStep("Series 39")))), sources.state.value.browsing!!.filters)
            onNodeWithText("Search with these").assertIsEnabled()
            onNodeWithText("Type").assertIsFocused().assertIsDisplayed().assert(hasText("Series 39"))
            list.performScrollToNode(hasText("may be missing", substring = true))
            onNodeWithText("no longer offers: Type", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun replacingTheOnlyMissingOptionReturnsToTypeWhenOnlyTheWarningDisappears() {
        val type = SourceFilter.Select("Type", List(40) { "Series $it" }, 0)
        val old = FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Old")))
        val visit = browse(unread, type, *Array(20) { SourceFilter.Toggle("Later $it", false) }).copy(filters = listOf(old))
        test(visit, large = true) { sources ->
            onNodeWithText("Filters (1)").performScrollTo().performClick()
            onNodeWithText("Saved searches").assertDoesNotExist()
            onNodeWithText("no longer offers: Type", substring = true).assertIsDisplayed()
            val list = onNode(hasScrollToNodeAction())
            list.performScrollToNode(hasText("Type"))
            onNodeWithText("Type").performClick()
            onNodeWithText("Reset").requestFocus()
            list.performScrollToNode(hasText("Series 39"))
            onNodeWithText("Type").assertDoesNotExist()
            onNodeWithText("Series 39").performClick()
            assertEquals(listOf(old.copy(value = FilterValue.Option(FilterStep("Series 39")))), sources.state.value.browsing!!.filters)
            onNodeWithText("Search with these").assertIsEnabled()
            onNodeWithText("Type").assertIsFocused().assertIsDisplayed().assert(hasText("Series 39"))
            list.performScrollToNode(hasText("may be missing", substring = true))
            onNodeWithText("no longer offers: Type", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun removedChooserDoesNotConsumeEscape() = test(browse(SourceFilter.Select("Type", listOf("Any", "Series"), 0), unread)) { sources ->
        onNodeWithText("Filters").performClick()
        onNodeWithText("Type").performClick()
        onNodeWithText("Series").assertIsDisplayed()
        sources.show(browse(unread))
        onNodeWithText("Series").assertDoesNotExist()
        onNodeWithText("Unread").requestFocus().performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Search with these").assertDoesNotExist()
        onNodeWithText("Filters").assertIsDisplayed()
    }

    @Test
    fun retryingRejectedFiltersOnlyOffersSaveAfterAcceptanceEvenWithNoResults() {
        val query = SourceQuery.Search("seed", listOf(chosen))
        val visit = browse(unread).copy(query = query, filters = query.filters)
        val rejected = visit.copy(problem = SourceProblem.FiltersChanged)
        test(rejected) { sources ->
            onNodeWithText("Save this search…").assertDoesNotExist()
            onNodeWithText("Search").performClick()
            assertEquals(listOf("list $query"), sources.calls)
            sources.show(visit.copy(loading = true))
            onNodeWithText("Save this search…").assertDoesNotExist()
            sources.show(rejected)
            onNodeWithText("Save this search…").assertDoesNotExist()

            onNodeWithText("Search").performClick()
            assertEquals(listOf("list $query", "list $query"), sources.calls)
            sources.show(visit.copy(loading = true))
            onNodeWithText("Filters (1)").performClick()
            onNodeWithContentDescription("Save this search…").assertDoesNotExist()
            sources.show(visit)
            onNodeWithContentDescription("Save this search…").assertIsDisplayed()
            onNodeWithContentDescription("Back to the list").performClick()
            onNodeWithText("Nothing found.").assertIsDisplayed()
            onNodeWithText("Save this search…").assertIsDisplayed()
        }
    }

    @Test
    fun saveRemainsAvailableWhileLoadingMoreResults() {
        val visit = browse(unread).copy(query = SourceQuery.Search("seed"), loading = true)
        test(visit) { sources ->
            onNodeWithText("Save this search…").assertDoesNotExist()
            val page = visit.copy(titles = listOf(ListedTitle("/seed", "Seed")), loading = false, hasMore = true)
            sources.show(page)
            onNodeWithText("Save this search…").assertIsDisplayed()
            sources.show(page.copy(loading = true))
            onNodeWithText("Save this search…").assertIsDisplayed()
        }
    }

    @Test
    fun refusedSearchAndMissingChoicesCannotBeSavedOnEitherScreen() {
        val query = SourceQuery.Search("seed", listOf(chosen))
        val visit = browse(unread).copy(query = query, filters = query.filters)
        test(visit) { sources ->
            onNodeWithText("Save this search…").assertIsDisplayed()
            for (invalid in listOf(visit.copy(problem = SourceProblem.FiltersChanged), visit.copy(offers = SourceAbilities(false, emptyList())))) {
                sources.show(invalid)
                onNodeWithText("Save this search…").assertDoesNotExist()
                onNodeWithText("Filters (1)").performClick()
                onNodeWithContentDescription("Save this search…").assertDoesNotExist()
                onNodeWithContentDescription("Back to the list").performClick()
                sources.show(visit)
                onNodeWithText("Save this search…").assertIsDisplayed()
            }
            assertEquals(emptyList(), sources.calls)
        }
    }

    @Test
    fun aSaveDialogClosesWhenTheSearchEndsAndStaysClosed() {
        val visit = browse(unread).copy(query = SourceQuery.Search("seed"))
        test(visit) { sources ->
            onNodeWithText("Save this search…").performClick()
            onNodeWithText("Save").assertIsDisplayed()
            sources.show(browse(unread))
            onNodeWithText("Save").assertDoesNotExist()
            sources.show(visit)
            onNodeWithText("Save this search…").assertIsDisplayed()
            onNodeWithText("Save").assertDoesNotExist()
        }
    }

    @Test
    fun theTypedSaveNameSurvivesRotation() = runDesktopComposeUiTest {
        val visit = browse(unread).copy(query = SourceQuery.Search("seed"))
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(home), browsing = visit))
        var kept by mutableStateOf<SaveableStateRegistry?>(SaveableStateRegistry(null) { true })
        setContent {
            kept?.let { registry ->
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    RenkanApp(darkTheme = false, sources = sources)
                }
            }
        }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        onNodeWithText("Save this search…").performClick()
        onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Draft name")
        val saved = runOnIdle { kept!!.performSave().also { kept = null } }
        runOnIdle { kept = SaveableStateRegistry(saved) { true } }
        onNodeWithText("Draft name").assertExists()
        onNodeWithText("Save").performClick()
        assertEquals(listOf("save Draft name"), sources.calls)
    }

    @Test
    fun actionsWrapWithSpaceAtDoubleType() = test(browse(unread).copy(query = SourceQuery.Search("seed")), large = true) {
        onNodeWithText("Filters").performScrollTo().performClick()
        val reset = onNodeWithText("Reset").getUnclippedBoundsInRoot()
        val save = onNodeWithContentDescription("Save this search…").getUnclippedBoundsInRoot()
        val apply = onNodeWithText("Search with these").getUnclippedBoundsInRoot()
        assertTrue(save.left >= reset.right + 8.dp)
        assertTrue(apply.top >= maxOf(reset.bottom, save.bottom) + 4.dp)
        assertTrue(apply.right <= 360.dp)
    }

    @Test
    fun onlySectionsAreHeadings() = test(
        browse(
            SourceFilter.Heading("Options"),
            SourceFilter.Group("Books", listOf(
                SourceFilter.Sort("Order", listOf("Name"), null),
                SourceFilter.Select("Type", listOf("Any"), 0),
                SourceFilter.Include("Read", IncludeRule.Ignore),
            )),
        ),
    ) {
        onNodeWithText("Filters").performClick()
        for (title in listOf("Options", "Books")) onNodeWithText(title).assert(isHeading())
        for (control in listOf("Order", "Type", "Read")) onNodeWithText(control).assert(!isHeading())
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
            onNodeWithText("Type").assertIsFocused().performKeyInput { pressKey(Key.Escape) }
            onNodeWithText("Filters").assertExists()
            onNodeWithText("Search with these").assertDoesNotExist()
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
