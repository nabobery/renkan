package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.ListedTitle
import app.renkan.source.MAX_SEARCH_TEXT
import app.renkan.source.OpenedTitle
import app.renkan.source.SourceOffer
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceStanding
import app.renkan.source.Sources
import app.renkan.source.SourcesState
import app.renkan.source.explanation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalTestApi::class)
class SourcesScreenTest {
    private class FakeSources(state: SourcesState) : Sources {
        override val state = MutableStateFlow(state)
        val calls = mutableListOf<String>()

        override fun setUp(offer: SourceOffer, address: String, key: String) {
            calls += "set up ${offer.name} $address $key"
        }

        override fun changeKey(source: SourceInstanceId, key: String) {
            calls += "key ${source.value} $key"
        }

        override fun setEnabled(source: SourceInstanceId, enabled: Boolean) {
            calls += "enable ${source.value} $enabled"
        }

        override fun reconnect(source: ConfiguredSource) {
            calls += "reconnect ${source.id.value} ${source.connection}"
        }

        override fun browse(source: SourceInstanceId?) {
            calls += "browse ${source?.value}"
            state.update { it.copy(browsing = source?.let(::Browsing)) }
        }

        override fun list(query: SourceQuery) {
            calls += "list $query"
        }

        override fun more() {
            calls += "more"
        }

        override fun open(title: ListedTitle?) {
            calls += "open ${title?.key}"
            state.update { it.copy(browsing = it.browsing?.copy(opened = title?.let(::OpenedTitle))) }
        }

        override fun retry() {
            calls += "retry"
        }

        override fun add(allowSameTitle: Boolean) {
            calls += "add $allowSameTitle"
        }

        override fun declineSameTitle() {
            calls += "decline"
        }

        override fun read(chapterKey: String) {
            calls += "read $chapterKey"
        }

        override fun refresh(editionId: EditionId) {
            calls += "refresh ${editionId.value}"
        }

        override fun dismissNotice() = state.update { it.copy(notice = null) }
    }

    private val origin = SourceOrigin(RepositoryId("r"), Sha256("ab".repeat(32)))
    private val offer = SourceOffer("app.example", origin, SourceId(1), "Komga", "all")
    private val ready = ConfiguredSource(SourceInstanceId("s"), "Home", "https://library.example", SourceStanding.Ready, 3)
    private val seed = ListedTitle("/seed", "Seed")

    private fun test(state: SourcesState, body: ComposeUiTest.(FakeSources) -> Unit) {
        val sources = FakeSources(state)
        runComposeUiTest {
            setContent { Box(Modifier.size(500.dp, 1200.dp)) { RenkanApp(darkTheme = false, sources = sources) } }
            onNodeWithText("Sources").performClick()
            body(sources)
        }
    }

    @Test
    fun sourceIsSetUpWithAKeyThatIsNotShownAndNotKeptAfterCancelling() = test(SourcesState(loaded = true, offers = listOf(offer))) { sources ->
        onNodeWithText("Set up Komga").performClick()
        onNode(hasText("Set up") and hasClickAction()).assertIsNotEnabled()
        onNode(hasSetTextAction() and hasText("API key")).performTextInput("secret")
        val shown = onNode(hasSetTextAction() and hasText("API key")).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)
        assertFalse("secret" in shown.toString())
        onNodeWithText("Cancel").performClick()
        onNodeWithText("Set up Komga").performClick()
        onNode(hasSetTextAction() and hasText("Server address")).performTextInput("https://library.example")
        onNode(hasText("Set up") and hasClickAction()).assertIsNotEnabled()
        onNode(hasSetTextAction() and hasText("API key")).performTextInput("k")
        onNode(hasText("Set up") and hasClickAction()).performClick()
        assertEquals(listOf("set up Komga https://library.example k"), sources.calls)
    }

    @Test
    fun withoutAnExtensionItSaysWhatToInstall() = test(SourcesState(loaded = true)) {
        onNodeWithText("Install it from an extension repository first", substring = true).assertIsDisplayed()
    }

    @Test
    fun outdatedExtensionAsksForItsUpdateInsteadOfAnInstall() = test(SourcesState(loaded = true, needingUpdate = listOf("Komga"))) {
        onNodeWithText("Update Komga", substring = true).assertIsDisplayed()
        onAllNodesWithText("Install it from an extension repository first", substring = true).assertCountEquals(0)
    }

    @Test
    fun changingAKeySaysThatAnotherAccountNeedsItsOwnSource() = test(SourcesState(loaded = true, sources = listOf(ready))) {
        onNodeWithText("Change key").performClick()
        onNodeWithText("another account", substring = true).assertIsDisplayed()
        onNodeWithText("Cancel").performClick()
        onAllNodesWithText("another account", substring = true).assertCountEquals(0)
    }

    @Test
    fun sourceThatCannotBeUsedSaysWhyAndAnotherExtensionIsUsedOnlyOnceConfirmed() {
        val other = SourceStanding.OtherExtension(origin, "https://new.example/index.pb", "https://old.example/index.pb")
        test(SourcesState(loaded = true, sources = listOf(ready.copy(standing = other)))) { sources ->
            onAllNodesWithText("Browse Home").assertCountEquals(0)
            onNodeWithText("Use the installed extension…").performClick()
            onNodeWithText("https://old.example/index.pb", substring = true).assertIsDisplayed()
            assertEquals(emptyList(), sources.calls)
            onNodeWithText("Use it").performClick()
            assertEquals(listOf("reconnect s 3"), sources.calls)
        }
        test(SourcesState(loaded = true, sources = listOf(ready.copy(standing = SourceStanding.Off)))) { sources ->
            onNodeWithText("Turn on").performClick()
            assertEquals(listOf("enable s true"), sources.calls)
        }
    }

    @Test
    fun sourceIsBrowsedSearchedAndLeftOneStepAtATime() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        onNodeWithText("Browse Home").performClick()
        sources.state.update { it.copy(browsing = it.browsing!!.copy(titles = listOf(seed, seed), hasMore = true)) }
        onNodeWithText("Show more").performClick()
        onNode(hasSetTextAction()).performTextInput("se ")
        onNode(hasSetTextAction()).performImeAction()
        onAllNodesWithText("Seed").assertCountEquals(2)
        onAllNodesWithText("Seed")[0].performClick()
        sources.state.update { state -> state.copy(browsing = state.browsing!!.copy(opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One"), RemoteChapterListing("/2", null, "2", "Group"))))) }
        onNodeWithText("Chapter 2 · Group").performClick()
        onNodeWithText("Add to library").performClick()
        sources.state.update { state -> state.copy(browsing = state.browsing!!.copy(opened = state.browsing!!.opened!!.copy(asksSameTitle = true))) }
        onNodeWithText("Add anyway").performClick()
        sources.state.update { state -> state.copy(browsing = state.browsing!!.copy(opened = state.browsing!!.opened!!.copy(asksSameTitle = false, added = true))) }
        onNodeWithText("In your library").assertIsDisplayed()
        onNodeWithContentDescription("Back to the list").performClick()
        onNodeWithContentDescription("Back to sources").performClick()
        onNodeWithContentDescription("Back to library").performClick()
        onNodeWithText("Your library is empty").assertIsDisplayed()
        assertEquals(
            listOf("browse s", "more", "list Search(text=se)", "open /seed", "read /2", "add false", "add true", "open null", "browse null"),
            sources.calls,
        )
    }

    @Test
    fun longerSearchTextThanASourceTakesIsCutAsItIsTyped() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id)),
    ) { sources ->
        onNode(hasSetTextAction()).performTextInput("a".repeat(MAX_SEARCH_TEXT + 1))
        onNode(hasSetTextAction()).performImeAction()
        assertEquals(listOf("list Search(text=${"a".repeat(MAX_SEARCH_TEXT)})"), sources.calls)
    }

    @Test
    fun failedListingSaysWhyAndCanBeTriedAgain() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, titles = listOf(seed), problem = SourceProblem.TimedOut)),
    ) { sources ->
        onNodeWithText("Seed").assertIsDisplayed()
        onNodeWithText(SourceProblem.TimedOut.explanation()).assertIsDisplayed()
        onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry"), sources.calls)
    }
}
