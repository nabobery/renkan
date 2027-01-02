package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import app.renkan.discovery.PageStatus
import app.renkan.discovery.SearchState
import app.renkan.discovery.SourceResults
import app.renkan.library.Agreement
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SavedSearch
import app.renkan.library.storage.SavedSearchId
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkCounts
import app.renkan.library.storage.SourceOrigin
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.FilterChoice
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
import app.renkan.source.KeyStoreProblem
import app.renkan.source.LinkSourceSelection
import app.renkan.source.ListedTitle
import app.renkan.source.MAX_SEARCH_TEXT
import app.renkan.source.MatchLookup
import app.renkan.source.OpenedTitle
import app.renkan.source.PendingSourceLink
import app.renkan.source.SearchedSource
import app.renkan.source.SourceAbilities
import app.renkan.source.SourceFailure
import app.renkan.source.SourceFilter
import app.renkan.source.SourceLinkChoice
import app.renkan.source.SourceLinkMatch
import app.renkan.source.SourceOffer
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceStanding
import app.renkan.source.Sources
import app.renkan.source.SourcesState
import app.renkan.source.TitleDetails
import app.renkan.source.TitleStatus
import app.renkan.source.WebsiteAccess
import app.renkan.source.explanation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.showsCover(color: Color) = onRoot().captureToImage().toPixelMap().let { pixels ->
    (0 until pixels.width).any { x -> (0 until pixels.height).any { y -> pixels[x, y] == color } }
}

@OptIn(ExperimentalTestApi::class)
class SourcesScreenTest {
    internal class FakeSources(state: SourcesState) : Sources {
        override val state = MutableStateFlow(state)
        override val found = MutableStateFlow(SearchState<SearchedSource, ListedTitle>())
        val calls = mutableListOf<String>()

        override fun setUp(offer: SourceOffer, address: String, key: String) {
            calls += "set up ${offer.name} $address $key"
        }

        override fun setUpWebsite(offer: SourceOffer, sites: Set<SiteOrigin>) {
            calls += "set up ${offer.name} $sites"
        }

        override fun approveSite(source: SourceInstanceId, site: SiteOrigin) {
            calls += "allow ${source.value} $site"
        }

        override fun removeSite(source: SourceInstanceId, site: SiteOrigin) {
            calls += "remove ${source.value} $site"
        }

        override fun signIn(source: SourceInstanceId) {
            calls += "sign in ${source.value}"
        }

        override fun signOut(source: SourceInstanceId) {
            calls += "sign out ${source.value}"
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

        override fun choose(filters: List<FilterChoice>) {
            calls += "choose ${filters.map { choice -> choice.path.joinToString("/") { it.name } to choice.value }}"
            state.update { it.copy(browsing = it.browsing?.copy(filters = filters)) }
        }

        override fun loadFilters() {
            calls += "load filters"
        }

        override fun saveSearch(name: String) {
            calls += "save $name"
        }

        override fun deleteSearch(search: SavedSearch) {
            calls += "delete ${search.name}"
        }

        override suspend fun cover(source: SourceInstanceId, address: String, from: Long?, visit: Long): ImageBitmap? {
            covers += address
            coversFrom += from
            coversVisit += visit
            if (!coverAvailable(source, address)) return null
            return ImageBitmap(2, 3).also { cover -> coverColors[address]?.let { color -> Canvas(cover).drawRect(0f, 0f, 2f, 3f, Paint().apply { this.color = color }) } }
        }

        var coverAvailable: suspend (SourceInstanceId, String) -> Boolean = { _, _ -> true }
        val coverColors = mutableMapOf<String, Color>()
        val covers = mutableListOf<String>()
        val coversFrom = mutableListOf<Long?>()
        val coversVisit = mutableListOf<Long>()

        override fun more() {
            calls += "more"
        }

        override fun open(title: ListedTitle?, visit: Long) {
            calls += "open ${title?.key}"
            state.update { it.copy(browsing = it.browsing?.copy(opened = title?.let(::OpenedTitle))?.takeUnless { browsing -> browsing.titleOnly && title == null }) }
        }

        override fun retry(visit: Long) {
            calls += "retry"
        }

        override fun search(text: String) {
            calls += "search $text"
        }

        override fun searchMore(source: SearchedSource) {
            calls += "more of ${source.id.value} at ${source.connection}"
        }

        override fun retrySearch(source: SearchedSource) {
            calls += "retry ${source.id.value} at ${source.connection}"
        }

        override fun pauseSearch() {
            calls += "pause"
        }

        override fun resumeSearch() {
            calls += "resume"
        }

        override fun openFound(source: SearchedSource, title: ListedTitle) {
            calls += "open ${title.key} of ${source.id.value} at ${source.connection}"
            state.update { it.copy(browsing = Browsing(source.id, opened = OpenedTitle(title), titleOnly = true)) }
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

        override fun linkMatch(editionId: EditionId) {
            calls += "link match ${editionId.value}"
        }

        override fun cancelLink() {
            calls += "cancel link"
            state.update { it.copy(link = null) }
        }

        override fun confirmLink() {
            calls += "confirm link"
        }

        override fun keepApart() {
            calls += "keep apart"
            state.update { shown ->
                shown.copy(browsing = shown.browsing?.let { browsing -> browsing.copy(opened = browsing.opened?.copy(keepsApart = true)) })
            }
        }

        override fun refresh(editionId: EditionId) {
            calls += "refresh ${editionId.value}"
        }

        override fun checkKeyStore() {
            calls += "check key store"
        }

        override fun dismissNotice() = state.update { it.copy(notice = null) }
    }

    private val origin = SourceOrigin(RepositoryId("r"), Sha256("ab".repeat(32)))
    private val offer = SourceOffer("app.example", origin, SourceId(1), "Komga", "all")
    private val ready = ConfiguredSource(SourceInstanceId("s"), "Home", "https://library.example", SourceStanding.Ready, 3, "app.example")
    private val seed = ListedTitle("/seed", "Seed")
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private val work = ready.copy(id = SourceInstanceId("w"), name = "Work")
    private fun ConfiguredSource.searched() = SearchedSource(id, connection)

    private fun test(state: SourcesState, body: ComposeUiTest.(FakeSources) -> Unit) {
        val sources = FakeSources(state)
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalUtcOffset provides { (-8).hours }) {
                    Box(Modifier.size(500.dp, 1200.dp)) { RenkanApp(darkTheme = false, sources = sources) }
                }
            }
            onNodeWithText("Browse").performClick()
            onNodeWithText("Sources").performClick()
            body(sources)
        }
    }

    private fun ComposeUiTest.browseHome() = onNode(hasText("Home") and hasText("Browse") and hasClickAction())
    private fun ComposeUiTest.setUpKomga() = onNode(hasText("Komga") and hasText("Set up") and hasClickAction())
    private fun ComposeUiTest.confirmSetup() = onNode(hasText("Set up") and hasClickAction() and hasAnyAncestor(isDialog()))

    @Test
    fun cancellationOffersAnotherAttemptWithoutAnErrorOrAnEmptyResult() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, problem = SourceProblem.Cancelled)),
    ) { sources ->
        onNodeWithText("Nothing found.").assertDoesNotExist()
        onNodeWithText("Asking the source…").assertDoesNotExist()
        onAllNodes(polite).assertCountEquals(0)
        onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry"), sources.calls)
    }

    @Test
    fun searchOffersApprovalForADeniedSiteAndNeverShowsExtensionDetail() {
        val site = SiteOrigin.of("https://images.example")!!
        val website = ready.copy(server = "", website = WebsiteAccess(emptyList(), asked = listOf(site)))
        test(SourcesState(loaded = true, sources = listOf(website))) { sources ->
            onNodeWithText("Search all sources").performClick()
            fun show(status: PageStatus) {
                sources.found.value = SearchState("seed", listOf(SourceResults(ready.searched(), status)))
            }
            show(PageStatus.Failed(SourceFailure(SourceProblem.OriginNotApproved, "private")))
            onNodeWithText(SourceProblem.OriginNotApproved.explanation()).assertIsDisplayed()
            onNodeWithText("private", substring = true).assertDoesNotExist()
            onNodeWithText("Sites…").performClick()
            onNodeWithText("Allow https://images.example").performClick()
            onNodeWithText("Done").performClick()
            assertTrue("allow s https://images.example" in sources.calls)
            show(PageStatus.Failed(SourceFailure(SourceProblem.Unsupported, "private", notStarted = true)))
            onNodeWithText(SourceProblem.HostUnsupported.explanation()).assertIsDisplayed()
            onNodeWithText("private", substring = true).assertDoesNotExist()
            onNodeWithText("Ask Home again").assertDoesNotExist()
            show(PageStatus.Failed(SourceFailure(SourceProblem.RuntimeUnsupported, "private")))
            onNodeWithText(SourceProblem.RuntimeUnsupported.explanation()).assertIsDisplayed()
            onNodeWithText("Ask Home again").assertDoesNotExist()
            show(PageStatus.TimedOut)
            onNodeWithText(SourceProblem.TimedOut.explanation()).assertIsDisplayed()
            onNodeWithText("Ask Home again").assertIsDisplayed()
            show(PageStatus.Cancelled)
            onNodeWithText(SourceProblem.TimedOut.explanation()).assertDoesNotExist()
            onNodeWithText(SourceProblem.RuntimeUnsupported.explanation()).assertDoesNotExist()
            onNodeWithText("Ask Home again").performClick()
            assertEquals("retry s at 3", sources.calls.last())
        }
    }

    @Test
    fun permissionDenialDoesNotSuggestRetryingTheSameRequest() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, problem = SourceProblem.PermissionDenied)),
    ) {
        onNode(polite and hasText(SourceProblem.PermissionDenied.explanation())).assertIsDisplayed()
        onNodeWithText("Try again").assertDoesNotExist()
    }

    @Test
    fun aRuntimeRefusalStaysSpecificOnTheSourceListAndAnOpenTitle() = test(
        SourcesState(loaded = true, sources = listOf(ready.copy(standing = SourceStanding.RuntimeUnsupported))),
    ) { sources ->
        onNodeWithText("Unsupported").assertIsDisplayed()
        sources.state.update { it.copy(browsing = Browsing(ready.id, opened = OpenedTitle(seed))) }
        onNode(polite and hasText("Keiyoushi Runtime", substring = true)).assertIsDisplayed()
        onNodeWithText("Try again").assertDoesNotExist()
    }

    @Test
    fun unavailableAndUnsupportedActionsDoNotOfferBlindRetries() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, problem = SourceProblem.Unavailable)),
    ) { sources ->
        onNodeWithText(SourceProblem.Unavailable.explanation()).assertIsDisplayed()
        onNodeWithText("Try again").assertDoesNotExist()
        sources.state.update { it.copy(browsing = Browsing(ready.id, opened = OpenedTitle(seed, problem = SourceProblem.Unsupported))) }
        onNodeWithText("This source doesn't support listing chapters.").assertIsDisplayed()
        onNodeWithText("Try again").assertDoesNotExist()
    }

    @Test
    fun changingAnotherSourceKeepsTheKeyWithTheChosenAccount() = test(
        SourcesState(loaded = true, sources = listOf(ready, work.copy(standing = SourceStanding.Off))),
    ) { sources ->
        onNodeWithText("Change key").performClick()
        onNodeWithText("Change the key of Home").assertIsDisplayed()
        onNode(hasSetTextAction()).performTextInput("new")
        sources.state.update { it.copy(sources = listOf(work, ready)) }
        onNode(hasText("Change key") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf("key s new"), sources.calls)
    }

    @Test
    fun aSourceTheKeyStoreKeepsFromStartingOffersCheckAgainUntilACheckRuns() {
        val said = mapOf(
            KeyStoreProblem.Locked to "checks again",
            KeyStoreProblem.Denied to "same user account",
            KeyStoreProblem.Unavailable to "can't be used",
            KeyStoreProblem.Unreadable to "password is reset",
        )
        for ((problem, text) in said) {
            val waiting = ready.copy(standing = SourceStanding.KeyStoreUnavailable(problem))
            test(SourcesState(loaded = true, sources = listOf(waiting))) { sources ->
                onNode(hasText(text, substring = true)).assertIsDisplayed()
                onAllNodesWithText("restart", substring = true, ignoreCase = true).assertCountEquals(0)
                onAllNodesWithText("Start over").assertCountEquals(0)
                onNode(hasText("Check again") and hasClickAction()).assertIsEnabled().performClick()
                assertEquals(listOf("check key store"), sources.calls)
                sources.state.update { it.copy(checkingKeyStore = true) }
                onNode(hasText("Check again") and hasClickAction()).assertIsNotEnabled()
            }
        }
        test(SourcesState(loaded = true, sources = listOf(ready))) { onAllNodesWithText("Check again").assertCountEquals(0) }
    }

    @Test
    fun readyAndUnavailableSourcesHaveSeparateHeadingsBeforeSetup() = test(
        SourcesState(loaded = true, sources = listOf(work.copy(standing = SourceStanding.Off), ready), offers = listOf(offer)),
    ) { sources ->
        for (section in listOf("Your sources", "Unavailable", "Set up a source")) {
            onNode(hasText(section) and isHeading()).assertIsDisplayed()
        }
        onAllNodes(isHeading()).assertCountEquals(3)
        val positions = listOf("Your sources", "Home", "Unavailable", "Work", "Set up a source", "Komga").map { label ->
            onNodeWithText(label).assertIsDisplayed().getUnclippedBoundsInRoot().top
        }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
        onNode(hasText("Work") and hasClickAction()).assertDoesNotExist()
        onNode(hasText("Home") and hasText(ready.server) and hasClickAction()).requestFocus().performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf("browse s"), sources.calls)
    }

    @Test
    fun checkingAgainWithdrawsAnOpenSetupAndDoesNotRestoreItsKey() = test(
        SourcesState(loaded = true, sources = listOf(ready), offers = listOf(offer)),
    ) { sources ->
        setUpKomga().performClick()
        onNode(hasSetTextAction() and hasText("API key")).performTextInput("secret")
        sources.state.update { it.copy(loaded = false) }
        onNodeWithText("Checking the extensions on this device…").assertIsDisplayed()
        onNode(hasSetTextAction()).assertDoesNotExist()
        for (text in listOf("Search all sources", "Home", "Set up a source")) onNodeWithText(text).assertDoesNotExist()
        sources.state.update { it.copy(loaded = true) }
        onNode(hasSetTextAction()).assertDoesNotExist()
        setUpKomga().performClick()
        val key = onNode(hasSetTextAction() and hasText("API key"))
        assertEquals("", key.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun aFailedCheckWithStoredSourcesNeverOffersSearchOrSetup() = test(
        SourcesState(loaded = true, available = false, sources = listOf(ready), offers = listOf(offer)),
    ) { sources ->
        onNodeWithText("Renkan couldn't check its extensions", substring = true).assertIsDisplayed()
        onNodeWithText("Unavailable").assertIsDisplayed()
        onNodeWithText("Home").assertIsDisplayed()
        for (text in listOf("Search all sources", "Set up a source", "Browse", "Change key")) onNodeWithText(text).assertDoesNotExist()
        onNodeWithText("Install it from", substring = true).assertDoesNotExist()
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun sourceIsSetUpWithAKeyThatIsNotShownAndNotKeptAfterCancelling() = test(SourcesState(loaded = true, offers = listOf(offer))) { sources ->
        setUpKomga().performClick()
        confirmSetup().assertIsNotEnabled()
        onNode(hasSetTextAction() and hasText("API key")).performTextInput("secret")
        val shown = onNode(hasSetTextAction() and hasText("API key")).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)
        assertFalse("secret" in shown.toString())
        onNodeWithText("Cancel").performClick()
        setUpKomga().performClick()
        onNode(hasSetTextAction() and hasText("Server address")).performTextInput("https://library.example")
        confirmSetup().assertIsNotEnabled()
        onNode(hasSetTextAction() and hasText("API key")).performTextInput("k")
        confirmSetup().performClick()
        assertEquals(listOf("set up Komga https://library.example k"), sources.calls)
    }

    @Test
    fun theTitleKeepsReadingSeparateFromAddingAndReturnsToTheSameSearch() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, titles = listOf(seed))),
    ) { sources ->
        onNode(hasSetTextAction()).performTextInput("seed")
        onNodeWithText("Seed").performClick()
        val chapter = RemoteChapterListing("/one", "Departure", "1", "North")
        sources.state.update { it.copy(browsing = it.browsing!!.copy(opened = OpenedTitle(seed, listOf(chapter)))) }
        onNode(isHeading() and hasText("Seed")).assertIsDisplayed()
        onNodeWithText("Home").assertIsDisplayed()
        onNode(isHeading() and hasText("1 chapter")).assertIsDisplayed()
        val row = onNode(hasText("Departure") and hasText("North") and hasClickAction())
        val semantics = row.fetchSemanticsNode().config
        assertEquals("Read", semantics[SemanticsActions.OnClick].label)
        assertEquals(listOf("Departure", "North"), semantics[SemanticsProperties.Text].map { it.text })
        row.assertHeightIsAtLeast(48.dp).performClick()
        onNodeWithText("Add to library").assertIsDisplayed()
        onNodeWithContentDescription("Back to the list").performClick()
        onNode(hasSetTextAction() and hasText("seed")).assertIsDisplayed()
        onNode(hasText("Seed") and hasClickAction()).assertIsDisplayed()
        assertEquals(listOf("open /seed", "read /one", "open null"), sources.calls)
    }

    @Test
    fun aLongDescriptionKeepsItsKeyboardToggleInReachBeforeTheChapters() = runComposeUiTest {
        val description = "The view from the pass changes every season. ".repeat(50)
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), TitleDetails(description = description, cover = "/cover"))
        val state = SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = opened, connection = ready.connection))
        val sources = FakeSources(state)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                RenkanTheme(darkTheme = false) {
                    SourceTitleScreen(opened, state, sources, onBack = {}, modifier = Modifier.size(360.dp, 640.dp))
                }
            }
        }
        fun press(key: Key) = onRoot().performKeyInput { pressKey(key) }
        fun focused(text: String) = onNodeWithText(text).assertIsFocused().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        onNodeWithContentDescription("Back to the list").requestFocus()
        press(Key.Tab)
        focused("Add to library")
        press(Key.Tab)
        focused("Show the whole description")
        val short = onNodeWithText(description).getUnclippedBoundsInRoot().height
        press(Key.Enter)
        focused("Show less")
        assertTrue(onNodeWithText(description).getUnclippedBoundsInRoot().height > short)
        press(Key.Enter)
        focused("Show the whole description")
        assertEquals(short, onNodeWithText(description).getUnclippedBoundsInRoot().height)
        press(Key.Tab)
        focused("One")
        press(Key.Enter)
        assertEquals(listOf("read /1"), sources.calls)
    }

    @Test
    fun replacingTheConnectionWithdrawsTheTitleAndItsCover() = test(
        SourcesState(loaded = true, sources = listOf(ready)),
    ) { sources ->
        val opened = OpenedTitle(seed.copy(cover = "/cover"), listOf(RemoteChapterListing("/1", "One")))
        val browsing = Browsing(ready.id, opened = opened, connection = ready.connection)
        sources.coverColors["/cover"] = Color.Cyan
        sources.state.update { it.copy(browsing = browsing) }
        onNodeWithText("One").assertIsDisplayed()
        assertTrue(showsCover(Color.Cyan))
        sources.state.update { it.copy(sources = listOf(ready.copy(connection = ready.connection + 1))) }
        onNode(polite and hasText(SourceProblem.Unavailable.explanation())).assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(1)
        sources.state.update { it.copy(notice = "The library changed.") }
        onNode(polite and hasText("The library changed.")).assertIsDisplayed()
        onNodeWithText(SourceProblem.Unavailable.explanation()).assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(1)
        onNodeWithText("One").assertDoesNotExist()
        onNodeWithText("Add to library").assertDoesNotExist()
        assertFalse(showsCover(Color.Cyan))
        assertEquals(listOf<Long?>(ready.connection), sources.coversFrom)
    }

    private fun pendingLink(): SourcesState {
        val choice = SourceLinkChoice(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000), SourceLinkCounts(1, 0, 0))
        val pending = PendingSourceLink(choice.editionId, null, 1, Agreement())
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), link = choice)
        return SourcesState(loaded = true, sources = listOf(ready), link = pending, browsing = Browsing(ready.id, opened = opened, connection = ready.connection))
    }

    @Test
    fun doubleClickingLinkItConfirmsOnlyOnce() = test(pendingLink()) { sources ->
        onNodeWithText("Link to Home").performClick()
        val confirm = onNodeWithText("Link it").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        runOnIdle {
            confirm()
            confirm()
        }
        onNodeWithText("Link it").assertDoesNotExist()
        assertEquals(listOf("confirm link"), sources.calls)
    }

    @Test
    fun backWhileReviewingALinkNeverConfirmsIt() = runComposeUiTest {
        val sources = FakeSources(pendingLink())
        lateinit var back: () -> Unit
        setContent {
            RenkanApp(darkTheme = false, sources = sources, backHandler = { enabled, action -> if (enabled) back = action })
        }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        onNodeWithText("Link to Home").performClick()
        val confirm = onNodeWithText("Link it").assertIsDisplayed().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        runOnIdle {
            back()
            confirm()
        }
        onNodeWithText("Link it").assertDoesNotExist()
        assertEquals(listOf("open null"), sources.calls)
    }

    @Test
    fun aNewListingNeedsItsOwnConfirmationEvenForTheSameImportedTitle() {
        val choice = SourceLinkChoice(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000), SourceLinkCounts(1, 0, 0))
        val pending = PendingSourceLink(choice.editionId, null, 1, Agreement())
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), link = choice)
        val browsing = Browsing(ready.id, opened = opened, connection = ready.connection)
        test(SourcesState(loaded = true, sources = listOf(ready), link = pending, browsing = browsing)) { sources ->
            onNodeWithText("Link to Home").performClick()
            onNodeWithText("Link it").assertIsDisplayed()
            val confirm = onNodeWithText("Link it").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            runOnIdle {
                sources.state.update { it.copy(link = pending.copy(listingVersion = 2, agreement = Agreement())) }
                confirm()
                assertEquals(emptyList(), sources.calls)
            }
            onNodeWithText("Link it").assertDoesNotExist()
            onNodeWithText("Link to Home").performClick()
            onNodeWithText("Link it").assertIsDisplayed()
            sources.state.update { it.copy(browsing = browsing.copy(opened = opened.copy(link = null))) }
            onNodeWithText("Link it").assertDoesNotExist()
            sources.state.update { it.copy(browsing = browsing) }
            onNodeWithText("Link it").assertDoesNotExist()
            onNodeWithText("Link to Home").performClick()
            val oldAction = onNodeWithText("Link it").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            runOnIdle {
                val replacement = opened.copy(title = ListedTitle("/other", "Other"))
                sources.state.update { it.copy(browsing = browsing.copy(opened = replacement)) }
                oldAction()
                assertEquals(emptyList(), sources.calls)
            }
        }
    }

    @Test
    fun anUnreadableExtensionCanKeepTheListingButCannotLink() {
        val choice = SourceLinkChoice(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000), SourceLinkCounts(1, 0, 0))
        val pending = PendingSourceLink(choice.editionId, null, 1, Agreement())
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), link = choice)
        val browsing = Browsing(ready.id, opened = opened, connection = ready.connection)
        test(SourcesState(loaded = true, sources = listOf(ready), link = pending, browsing = browsing)) { sources ->
            onNodeWithText("Link to Home").performClick()
            onNodeWithText("Link it").assertIsDisplayed()
            sources.state.update { it.copy(sources = listOf(ready.copy(standing = SourceStanding.ExtensionUnreadable))) }
            onNodeWithText("One").assertIsDisplayed()
            onNodeWithText("Link to Home").assertDoesNotExist()
            onNodeWithText("Link it").assertDoesNotExist()
            onNodeWithText("Imported title", substring = true, useUnmergedTree = true).assertDoesNotExist()
            assertEquals(emptyList(), sources.calls)
        }
    }

    private val readFailure = SourceProblem.NotFound.explanation()

    private fun afterFailedRead(source: ConfiguredSource = ready, check: ComposeUiTest.(FakeSources) -> Unit) {
        val first = OpenedTitle(ListedTitle("/first", "First"), listOf(RemoteChapterListing("/one", "One")))
        val browsing = Browsing(source.id, titles = listOf(seed), opened = first, connection = source.connection)
        test(SourcesState(loaded = true, sources = listOf(source), browsing = browsing)) { sources ->
            onNodeWithText("One").performClick()
            sources.state.update { it.copy(notice = readFailure) }
            onNodeWithContentDescription("Back to the list").performClick()
            onNodeWithText("Seed").performClick()
            onNode(polite and hasText(readFailure)).assertIsDisplayed()
            check(sources)
        }
    }

    private fun ComposeUiTest.assertAnnouncedWithReadFailure(message: String) {
        onAllNodes(polite).assertCountEquals(1)
        onNode(polite and hasText(readFailure) and hasText(message)).assertIsDisplayed()
        onNodeWithText("Dismiss").performClick()
        onAllNodes(polite).assertCountEquals(1)
        onNode(polite and hasText(message)).assertIsDisplayed()
        onNodeWithText(readFailure).assertDoesNotExist()
    }

    @Test
    fun aTitleNoticeAndAListingFailureShareOneLiveRegion() = afterFailedRead { sources ->
        sources.state.update { it.copy(browsing = it.browsing!!.copy(opened = OpenedTitle(seed, problem = SourceProblem.TimedOut))) }
        assertAnnouncedWithReadFailure(SourceProblem.TimedOut.explanation())
        onNodeWithText("Try again").performClick()
        assertEquals(listOf("read /one", "open null", "open /seed", "retry"), sources.calls)
    }

    @Test
    fun aTitleNoticeAndAnUnavailableSourceShareOneLiveRegion() = afterFailedRead { sources ->
        sources.state.update { it.copy(sources = listOf(ready.copy(connection = ready.connection + 1))) }
        assertAnnouncedWithReadFailure(SourceProblem.Unavailable.explanation())
    }

    @Test
    fun aNewSetOfRefusedSitesIsAnnouncedOnceEvenFarDownTheChapterList() {
        val website = WebsiteAccess(listOf(SiteOrigin.of("https://comics.example")!!))
        val source = ready.copy(server = "", website = website)
        val chapters = (1..50).map { RemoteChapterListing("/$it", "Chapter $it") }
        val browsing = Browsing(source.id, opened = OpenedTitle(seed, chapters), connection = source.connection)
        test(SourcesState(loaded = true, sources = listOf(source), browsing = browsing)) { sources ->
            val list = onNode(hasScrollToNodeAction())
            list.performScrollToNode(hasText("Chapter 50"))
            onAllNodes(polite).assertCountEquals(0)
            val title = onNode(titleBar).fetchSemanticsNode().id
            sources.askedFor(listOf(images))
            onNodeWithText("Chapter 50").assertIsDisplayed()
            onNodeWithText("Sites…").assertDoesNotExist()
            assertTitleAnnouncement(oneSite)
            assertEquals(title, onNode(titleBar).fetchSemanticsNode().id)
            sources.state.update { it.copy(browsing = browsing.copy(opened = browsing.opened!!.copy(added = true))) }
            assertTitleAnnouncement(oneSite)
            list.performScrollToIndex(0)
            onNodeWithText(oneSite).assertIsDisplayed()
            onNodeWithText("Sites…").assertIsDisplayed()
            assertTitleAnnouncement(oneSite)
            list.performScrollToNode(hasText("Chapter 50"))
            assertTitleAnnouncement(oneSite)

            sources.askedFor(listOf(mirror))
            assertTitleAnnouncement("The requested sites changed. $oneSite")
            assertEquals(title, onNode(titleBar).fetchSemanticsNode().id)
            sources.askedFor(listOf(mirror, images))
            assertTitleAnnouncement(twoSites)
            sources.askedFor(listOf(images, mirror))
            assertTitleAnnouncement(twoSites)
            sources.state.update { it.copy(notice = SourceProblem.OriginNotApproved.explanation()) }
            onNodeWithText("Dismiss").assertIsDisplayed()
            onNode(polite and hasText(approval.explanation())).assertIsDisplayed()
            assertTitleAnnouncement(twoSites)
            onNodeWithText("Dismiss").performClick()
            assertTitleAnnouncement(twoSites)
            sources.askedFor(emptyList())
            assertTitleAnnouncement(null)
            assertEquals(title, onNode(titleBar).fetchSemanticsNode().id)
            onAllNodes(polite).assertCountEquals(0)
        }
    }

    @Test
    fun aPinnedApprovalCoversOnlyTheFirstRefusalEvenAfterAllSitesAreAllowed() = websiteTitle(approval) { sources ->
        val failure = onNode(polite and hasText(approval.explanation()))
        val first = failure.assertIsDisplayed().fetchSemanticsNode().id
        sources.askedFor(listOf(images))
        onNodeWithText("Sites…").assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(1)
        assertEquals(first, failure.fetchSemanticsNode().id)
        sources.askedFor(emptyList())
        onNodeWithText("Sites…").assertDoesNotExist()
        sources.askedFor(listOf(mirror))
        onNodeWithText("Sites…").assertIsDisplayed()
        onNode(polite and describes(oneSite)).assertIsDisplayed()
        assertEquals(first, failure.fetchSemanticsNode().id)
    }

    private val images = SiteOrigin.of("https://images.example")!!
    private val mirror = SiteOrigin.of("https://mirror.example")!!
    private val approval = SourceProblem.OriginNotApproved
    private val oneSite = "It asked for 1 site you haven't allowed."
    private val twoSites = "It asked for 2 sites you haven't allowed."
    private val titleBar = hasText("Seed") and !hasAnyAncestor(hasScrollToNodeAction())

    private fun ComposeUiTest.assertTitleAnnouncement(message: String?) {
        val title = onNode(titleBar).assertIsDisplayed().fetchSemanticsNode().config
        assertEquals(message, title.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(message?.let { LiveRegionMode.Polite }, title.getOrNull(SemanticsProperties.LiveRegion))
    }

    private fun describes(message: String) = hasText(message) or hasContentDescription(message) or
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, message)

    private fun websiteTitle(problem: SourceProblem? = null, check: ComposeUiTest.(FakeSources) -> Unit) {
        val source = ready.copy(server = "", website = WebsiteAccess(listOf(SiteOrigin.of("https://comics.example")!!)))
        val browsing = Browsing(source.id, opened = OpenedTitle(seed, problem = problem), connection = source.connection)
        test(SourcesState(loaded = true, sources = listOf(source), browsing = browsing), check)
    }

    private fun FakeSources.askedFor(sites: List<SiteOrigin>) = state.update {
        val source = it.sources.single()
        it.copy(sources = listOf(source.copy(website = source.website!!.copy(asked = sites))))
    }

    private fun FakeSources.showTitle(opened: OpenedTitle) = state.update { it.copy(browsing = it.browsing!!.copy(opened = opened)) }

    @Test
    fun anApprovalFailureAfterARefusalAnnouncesTheFailureWithoutRepeatingTheCount() = websiteTitle { sources ->
        sources.askedFor(listOf(images))
        val count = onNode(polite and describes(oneSite))
        val first = count.assertIsDisplayed().fetchSemanticsNode().id
        sources.showTitle(OpenedTitle(seed, problem = approval))
        onNode(polite and hasText(approval.explanation())).assertIsDisplayed()
        assertEquals(first, count.fetchSemanticsNode().id)
    }

    @Test
    fun aRetryAnnouncesTheSameApprovalFailureAgainWithoutRepeatingTheCount() = websiteTitle(approval) { sources ->
        sources.askedFor(listOf(images))
        val failure = onNode(polite and hasText(approval.explanation()))
        val first = failure.assertIsDisplayed().fetchSemanticsNode().id
        onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry"), sources.calls)
        sources.showTitle(OpenedTitle(seed, loading = true))
        failure.assertDoesNotExist()
        onAllNodes(polite).assertCountEquals(0)
        sources.showTitle(OpenedTitle(seed, problem = approval))
        assertNotEquals(first, failure.assertIsDisplayed().fetchSemanticsNode().id)
        onAllNodes(polite).assertCountEquals(1)
    }

    @Test
    fun anApprovalNoticeStaysSilentAcrossAListingRetry() = websiteTitle(approval) { sources ->
        sources.state.update { it.copy(notice = approval.explanation()) }
        onNodeWithText("Dismiss").assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(1)
        onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry"), sources.calls)
        sources.showTitle(OpenedTitle(seed, loading = true))
        onNodeWithText("Asking the source…").assertIsDisplayed()
        onNodeWithText(approval.explanation()).assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(0)
        sources.showTitle(OpenedTitle(seed, problem = approval))
        onNode(polite and hasText(approval.explanation())).assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(1)
        sources.showTitle(OpenedTitle(seed, loading = true, problem = approval))
        onNodeWithText("Asking the source…").assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(0)
    }

    @Test
    fun allowingOneOfTwoRefusedSitesKeepsTheRemainingCountQuiet() = websiteTitle { sources ->
        sources.askedFor(listOf(images, mirror))
        assertTitleAnnouncement(twoSites)
        onNodeWithText("Sites…").performClick()
        onNodeWithText("Allow https://images.example").performClick()
        assertEquals(listOf("allow s https://images.example"), sources.calls)
        sources.askedFor(listOf(mirror))
        onNodeWithText("Allow https://images.example").assertDoesNotExist()
        assertTitleAnnouncement(null)
        onNodeWithText("Done").performClick()
        onNodeWithText(oneSite).assertIsDisplayed()
        assertTitleAnnouncement(null)
        sources.askedFor(listOf(mirror, images))
        onNodeWithText(twoSites).assertIsDisplayed()
        assertTitleAnnouncement(null)
        sources.askedFor(listOf(mirror, SiteOrigin.of("https://pages.example")!!))
        assertTitleAnnouncement(twoSites)
    }

    @Test
    fun aListingTimeoutAndARefusalAreAnnouncedBySeparateNodes() = websiteTitle { sources ->
        val timeout = SourceProblem.TimedOut
        sources.state.update {
            val source = it.sources.single()
            it.copy(
                sources = listOf(source.copy(website = source.website!!.copy(asked = listOf(images)))),
                browsing = it.browsing!!.copy(opened = OpenedTitle(seed, problem = timeout)),
            )
        }
        onAllNodes(polite).assertCountEquals(2)
        onNode(polite and hasText(timeout.explanation())).assertIsDisplayed()
        assertTitleAnnouncement(oneSite)
        onNodeWithText(oneSite).assertIsDisplayed()
    }

    @Test
    fun aNoticeWhileApprovalIsPinnedDoesNotRepeatTheFailureOnArrivalOrDismissal() = websiteTitle(approval) { sources ->
        sources.askedFor(listOf(images))
        val failure = onNode(polite and hasText(approval.explanation()))
        val first = failure.fetchSemanticsNode().id
        sources.state.update { it.copy(notice = readFailure) }
        onNode(polite and hasText(readFailure)).assertIsDisplayed()
        onNode(polite and hasText(readFailure) and hasText(approval.explanation())).assertDoesNotExist()
        onNodeWithText("Dismiss").performClick()
        assertEquals(first, failure.fetchSemanticsNode().id)
        sources.state.update { it.copy(notice = approval.explanation()) }
        onNodeWithText("Dismiss").assertIsDisplayed()
        onAllNodes(describes(approval.explanation()), useUnmergedTree = true).assertCountEquals(1)
        onNodeWithText("Dismiss").performClick()
        assertEquals(first, failure.fetchSemanticsNode().id)
    }

    @Test
    fun anotherTitleAnnouncesTheSameRefusedSites() = websiteTitle { sources ->
        sources.askedFor(listOf(images))
        val count = onNode(polite and describes(oneSite))
        val first = count.assertIsDisplayed().fetchSemanticsNode().id
        sources.showTitle(OpenedTitle(ListedTitle("/other", "Seed")))
        val other = count.fetchSemanticsNode().id
        assertNotEquals(first, other)
        sources.state.update {
            val next = it.sources.single().copy(connection = ready.connection + 1)
            it.copy(sources = listOf(next), browsing = it.browsing!!.copy(connection = next.connection))
        }
        val reconnected = count.fetchSemanticsNode().id
        assertNotEquals(other, reconnected)
        sources.state.update {
            it.copy(sources = listOf(it.sources.single().copy(id = work.id)), browsing = it.browsing!!.copy(source = work.id))
        }
        assertNotEquals(reconnected, count.fetchSemanticsNode().id)
    }

    @Test
    fun theRefusedCountUsesTheVisibleTitleAndRemainsReadableBesideSites() = websiteTitle { sources ->
        sources.askedFor(listOf(images))
        onNodeWithText("Sites…").assertIsDisplayed()
        assertTitleAnnouncement(oneSite)
        onNodeWithText(oneSite).assertIsDisplayed()
        onAllNodes(polite).assertCountEquals(1)
        onAllNodes(describes(oneSite), useUnmergedTree = true).assertCountEquals(2)
    }

    @Test
    fun refusedSitesScrollAwayWhileTheTitleNoticeStaysPinnedAndAnnounced() {
        val website = WebsiteAccess(listOf(SiteOrigin.of("https://comics.example")!!))
        val source = ready.copy(server = "", website = website)
        afterFailedRead(source) { sources ->
            val chapters = (1..50).map { RemoteChapterListing("/$it", "Chapter $it") }
            sources.state.update { it.copy(browsing = it.browsing!!.copy(opened = OpenedTitle(seed, chapters))) }
            val refused = website.copy(asked = listOf(SiteOrigin.of("https://images.example")!!))
            sources.state.update { it.copy(sources = listOf(source.copy(website = refused))) }
            val message = "It asked for 1 site you haven't allowed."
            onAllNodes(polite).assertCountEquals(2)
            assertTitleAnnouncement(message)
            val sites = onNodeWithText(message).assertIsDisplayed()
            assertTrue(sites.getUnclippedBoundsInRoot().bottom <= onNodeWithText("Home").getUnclippedBoundsInRoot().top)

            onNodeWithText("Dismiss").requestFocus()
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithContentDescription("Back to the list").assertIsFocused()
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("Sites…").assertIsFocused().assertIsDisplayed()
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("Add to library").assertIsFocused()
            onNodeWithText("Dismiss").requestFocus()

            val list = onNode(hasScrollToNodeAction())
            list.performScrollToNode(hasText("Chapter 50"))
            onNodeWithText("Chapter 50").assertIsDisplayed()
            sites.assertDoesNotExist()
            onNodeWithText("Sites…").assertDoesNotExist()
            onNode(polite and hasText(readFailure)).assertIsDisplayed()
            onNodeWithText("Dismiss").performClick()
            list.performScrollToIndex(0)
            onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(1)
            assertTitleAnnouncement(message)
            sites.assertIsDisplayed()
            onNodeWithText("Sites…").assertIsDisplayed()
        }
    }

    @Test
    fun theLinkConfirmationClosesWhenItsOfferIsWithdrawn() {
        val choice = SourceLinkChoice(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000), SourceLinkCounts(1, 0, 0))
        val pending = PendingSourceLink(EditionId("imported"), null, 1, Agreement())
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), link = choice)
        test(SourcesState(loaded = true, sources = listOf(ready), link = pending, browsing = Browsing(ready.id, opened = opened))) { sources ->
            onNodeWithText("Link to Home").performClick()
            onNodeWithText("Link it").assertIsDisplayed()

            // The visit ended under the dialog, so nothing is left to confirm and nothing confirms it.
            sources.state.update { it.copy(link = null, browsing = it.browsing?.copy(opened = opened.copy(link = null))) }
            onAllNodesWithText("Link it").assertCountEquals(0)
            onAllNodesWithText("Link to Home").assertCountEquals(0)
            assertEquals(emptyList(), sources.calls)
        }
    }

    @Test
    fun anAddedTitleDoesNotAskAboutAnOldMatch() {
        val match = SourceLinkMatch(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000))
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), added = true, matchLookup = MatchLookup.Known(listOf(match)))
        test(SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = opened))) {
            onNodeWithText("In your library").assertIsDisplayed()
            onAllNodesWithText("Link an imported title?").assertCountEquals(0)
        }
    }

    @Test
    fun closingTheQuestionLetsReadAndAddAskAgain() {
        val match = SourceLinkMatch(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000))
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), matchLookup = MatchLookup.Known(listOf(match)))
        test(SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = opened))) { sources ->
            onNodeWithText("Close").performClick()
            assertEquals(emptyList(), sources.calls)
            onNodeWithText("Imported title", substring = true, useUnmergedTree = true).assertDoesNotExist()
            onNode(hasText("One") and hasClickAction()).performClick()
            onNodeWithText("Link an imported title?").assertIsDisplayed()
            onNodeWithText("Close").performClick()
            onNodeWithText("Add to library").performClick()
            onNode(hasText("Imported title") and hasText("Collection 1 · first imported 1969-12-31")).performClick()
            val pending = PendingSourceLink(match.editionId, null, 1, Agreement())
            val choice = SourceLinkChoice(match.editionId, match.title, match.collectionNumber, match.firstImported, SourceLinkCounts(1, 0, 0))
            sources.state.update {
                it.copy(link = pending, browsing = it.browsing?.copy(opened = opened.copy(matchLookup = MatchLookup.Known(), link = choice)))
            }
            onNodeWithText("Collection 1 · first imported 1969-12-31").assertExists()
            onNodeWithText("Link it").performClick()
            assertEquals(listOf("read /1", "add false", "link match imported", "confirm link"), sources.calls)
        }
    }

    @Test
    fun checkingACollectionDoesNotOfferSourceChoices() {
        val pending = PendingSourceLink(EditionId("imported"), null, 1, Agreement())
        val state = SourcesState(loaded = true, sources = listOf(ready, work), link = pending, linkSourceSelection = LinkSourceSelection.Checking)
        test(state) { sources ->
            onNodeWithText("Checking this collection's source…").assertIsDisplayed()
            onNodeWithText("Every later link", substring = true).assertDoesNotExist()
            sources.state.value = state.copy(linkSourceSelection = LinkSourceSelection.Choosing)
            onNodeWithText("Choose this collection's source").assertIsDisplayed()
            onNodeWithText("Every later link", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun readAndAddShowThePendingCounts() {
        val choice = SourceLinkChoice(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000), SourceLinkCounts(1, 0, 0))
        val pending = PendingSourceLink(choice.editionId, null, 1, Agreement())
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), link = choice)
        for (action in listOf("One", "Add to library")) {
            test(SourcesState(loaded = true, sources = listOf(ready), link = pending, browsing = Browsing(ready.id, opened = opened))) { sources ->
                onNodeWithText(action).performClick()
                onNodeWithText("Link it").assertHeightIsAtLeast(48.dp).performClick()
                assertEquals(listOf(if (action == "One") "read /1" else "add false", "confirm link"), sources.calls)
            }
        }
    }

    @Test
    fun readOfATitleTheBackupAlsoHasAsksAboutItFirst() {
        val match = SourceLinkMatch(EditionId("imported"), "Imported title", 1, Instant.fromEpochMilliseconds(1_000))
        val opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One")), matchLookup = MatchLookup.Known(listOf(match)))
        // The question comes before anything is read, whether a link is being set up or not.
        test(SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = opened))) { sources ->
            onNodeWithText("Link an imported title?").assertIsDisplayed()
            onNodeWithText("Imported title", substring = true).performClick()
            assertEquals(listOf("link match imported"), sources.calls)
        }
        // Keeping them apart lets Read store the source's edition as usual.
        test(SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = opened))) { sources ->
            onNodeWithText("Keep them apart").performClick()
            onNodeWithText("Link an imported title?").assertDoesNotExist()
            onNodeWithText("One").performClick()
            onNodeWithText("Link an imported title?").assertDoesNotExist()
            assertEquals(listOf("keep apart", "read /1"), sources.calls)
        }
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
    fun changingAKeySaysThatAnotherAccountNeedsItsOwnSource() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        onNodeWithText("Change key").performClick()
        onNodeWithText("another account", substring = true).assertIsDisplayed()
        onNode(hasSetTextAction()).performTextInput("secret")
        onNodeWithText("Cancel").performClick()
        onAllNodesWithText("another account", substring = true).assertCountEquals(0)
        onNodeWithText("Change key").performClick()
        assertEquals("", onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        sources.state.update { it.copy(sources = listOf(ready.copy(connection = 4))) }
        onNode(hasSetTextAction()).assertDoesNotExist()
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun sourceThatCannotBeUsedSaysWhyAndAnotherExtensionIsUsedOnlyOnceConfirmed() {
        val other = SourceStanding.OtherExtension(origin, "https://new.example/index.pb", "https://old.example/index.pb")
        test(SourcesState(loaded = true, sources = listOf(ready.copy(standing = other)))) { sources ->
            onNode(hasText("Home") and hasClickAction()).assertDoesNotExist()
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
    fun sourceWhoseExtensionCannotBeUsedSaysWhatToDoAndOffersNoBrowsing() {
        val said = mapOf(
            SourceStanding.ExtensionMissing to listOf("isn't installed", "turn its repository on"),
            SourceStanding.ExtensionDamaged to listOf("damaged or missing", "Install the extension again"),
            SourceStanding.ExtensionUnreadable to listOf("couldn't read", "Restart Renkan"),
            SourceStanding.RuntimeUnsupported to listOf("uses the Keiyoushi Runtime, which Renkan can't run for reading yet"),
            SourceStanding.ExtensionsUnavailable to listOf("couldn't check its extensions", "Restart Renkan"),
            SourceStanding.OffWithoutExtension to listOf("Off", "isn't installed", "turn its repository on"),
        )
        for ((standing, texts) in said) {
            test(SourcesState(loaded = true, sources = listOf(ready.copy(standing = standing)))) { sources ->
                texts.forEach { onNodeWithText(it, substring = true).assertIsDisplayed() }
                for (absent in listOf("Browse", "Search all sources", "Change key")) onAllNodesWithText(absent).assertCountEquals(0)
                // Installing anything would not make reading with the Runtime work.
                if (standing == SourceStanding.RuntimeUnsupported) for (word in listOf("nstall", "pdate", "epair")) onAllNodes(hasText("Runtime", substring = true) and hasText(word, substring = true)).assertCountEquals(0)
                val off = standing == SourceStanding.OffWithoutExtension
                onAllNodesWithText(if (off) "Turn off" else "Turn on").assertCountEquals(0)
                onNodeWithText(if (off) "Turn on" else "Turn off").performClick()
                assertEquals(listOf("enable s $off"), sources.calls)
            }
        }
    }

    @Test
    fun nothingIsOfferedUntilTheExtensionsWereChecked() = test(SourcesState()) { sources ->
        onNodeWithText("Checking the extensions on this device…").assertIsDisplayed()
        onAllNodesWithText("Set up a source").assertCountEquals(0)
        sources.state.value = SourcesState(loaded = true, sources = listOf(ready))
        onAllNodesWithText("Checking the extensions on this device…").assertCountEquals(0)
        onNodeWithText("Search all sources").performClick()
        sources.found.value = SearchState("seed")
        sources.state.value = SourcesState()
        onNodeWithText("Checking the extensions on this device…").assertIsDisplayed()
        onNodeWithText("No source can be searched now", substring = true).assertDoesNotExist()
        onNode(hasSetTextAction()).performTextInput("seed")
        onNode(hasText("Search") and hasClickAction()).assertIsNotEnabled()
        onNode(hasSetTextAction()).performImeAction()
        assertFalse(sources.calls.any { "seed" in it }, sources.calls.toString())
    }

    @Test
    fun nothingIsSetUpWhileTheExtensionsCouldNotBeChecked() = test(SourcesState(loaded = true, available = false)) { sources ->
        onNodeWithText("Renkan couldn't check its extensions", substring = true).assertIsDisplayed()
        onAllNodesWithText("A source needs an extension", substring = true).assertCountEquals(0)
        sources.state.update { it.copy(offers = listOf(offer)) }
        onAllNodesWithText("Set up", substring = true).assertCountEquals(0)
        sources.state.update { it.copy(available = true) }
        onNodeWithText("Set up a source").assertIsDisplayed()
    }

    @Test
    fun sourcesThatCouldNotBeReadAreNotTakenForNone() = test(SourcesState(loaded = true, unread = true)) { sources ->
        onNodeWithText("Renkan couldn't read its sources", substring = true).assertIsDisplayed()
        for (absent in listOf("A source needs an extension", "Set up a source")) onAllNodesWithText(absent, substring = true).assertCountEquals(0)
        sources.state.update { it.copy(unread = false) }
        onAllNodesWithText("Renkan couldn't read its sources", substring = true).assertCountEquals(0)
        onNodeWithText("Set up a source").assertIsDisplayed()
    }

    @Test
    fun sourceIsBrowsedSearchedAndLeftOneStepAtATime() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        browseHome().performClick()
        sources.state.update { it.copy(browsing = it.browsing!!.copy(titles = listOf(seed, seed), hasMore = true)) }
        onNodeWithText("Show more").performClick()
        onNode(hasSetTextAction()).performTextInput("se ")
        onNode(hasSetTextAction()).performImeAction()
        onAllNodesWithText("Seed").assertCountEquals(2)
        onAllNodesWithText("Seed")[0].performClick()
        sources.state.update { state -> state.copy(browsing = state.browsing!!.copy(opened = OpenedTitle(seed, listOf(RemoteChapterListing("/1", "One"), RemoteChapterListing("/2", null, "2", "Group"))))) }
        onNode(hasText("Chapter 2") and hasText("Group") and hasClickAction()).performClick()
        onNodeWithText("Add to library").performClick()
        sources.state.update { state -> state.copy(browsing = state.browsing!!.copy(opened = state.browsing!!.opened!!.copy(asksSameTitle = true))) }
        onNodeWithText("Add anyway").performClick()
        sources.state.update { state -> state.copy(browsing = state.browsing!!.copy(opened = state.browsing!!.opened!!.copy(asksSameTitle = false, added = true))) }
        onNodeWithText("In your library").assertIsDisplayed()
        onNodeWithContentDescription("Back to the list").performClick()
        onNodeWithContentDescription("Back to sources").performClick()
        onNodeWithContentDescription("Back to Browse").performClick()
        onNodeWithText("Sources").assertIsDisplayed()
        onNodeWithText("Library").performClick()
        onNodeWithText("Your library is empty").assertIsDisplayed()
        assertEquals(
            listOf("browse s", "more", "list Search(text=se, filters=[])", "open /seed", "read /2", "add false", "add true", "open null", "browse null", "pause", "browse null"),
            sources.calls,
        )
    }

    @Test
    fun platformBackLeavesOneLevelAtATimeAndPreservesAnotherWindowsLink() = runComposeUiTest {
        val link = PendingSourceLink(EditionId("linked"), null, 1, Agreement())
        val sources = FakeSources(SourcesState(
            loaded = true, sources = listOf(ready), link = link,
            browsing = Browsing(
                ready.id, opened = OpenedTitle(seed),
                offers = SourceAbilities(true, listOf(SourceFilter.Toggle("Unread", false))),
            ),
        ))
        val handlers = mutableListOf<() -> Unit>()
        fun back() = handlers.last().invoke()
        setContent {
            RenkanApp(sources = sources, backHandler = { enabled, action ->
                if (enabled) DisposableEffect(action) {
                    handlers.add(action)
                    onDispose { handlers.remove(action) }
                }
            })
        }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        onNodeWithContentDescription("Back to the list").assertExists()
        runOnIdle { back() }
        onNodeWithContentDescription("Back to sources").assertExists()
        assertEquals(listOf("open null"), sources.calls)
        onNodeWithText("Filters").performClick()
        onNodeWithText("Search with these").assertExists()
        runOnIdle { back() }
        onNodeWithContentDescription("Back to sources").assertExists()
        assertEquals(listOf("open null"), sources.calls)
        assertTrue(link.agreement.active)
        assertEquals(link, sources.state.value.link)
        runOnIdle { back() }
        onNodeWithContentDescription("Back to Browse").assertExists()
        assertTrue(link.agreement.active)
        assertEquals(link, sources.state.value.link)
        runOnIdle { back() }
        onNodeWithText("Sources").assertExists()
        assertTrue(link.agreement.active)
        assertTrue(sources.state.value.link === link)
        assertEquals(listOf("open null", "browse null", "pause", "browse null"), sources.calls)
        runOnIdle { back() }
        onNodeWithText("Your library is empty").assertExists()
        assertTrue(handlers.isEmpty())
        assertEquals(1, sources.calls.count { it == "pause" })
    }

    @Test
    fun recreatingWhileBrowsingKeepsTheSource() = recreateSources(openTitle = false)

    @Test
    fun recreatingWithATitleOpenKeepsTheTitleAndAnotherWindowsLink() = recreateSources(openTitle = true)

    private fun recreateSources(openTitle: Boolean) = runComposeUiTest {
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(ready)))
        var attached by mutableStateOf(true)
        setContent {
            val saved = rememberSaveableStateHolder()
            if (attached) saved.SaveableStateProvider("app") { RenkanApp(sources = sources) }
        }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        browseHome().performClick()
        sources.state.update { it.copy(browsing = Browsing(ready.id, titles = listOf(seed))) }
        val other = PendingSourceLink(EditionId("other"), null, 1, Agreement())
        if (openTitle) {
            onNodeWithText("Seed").performClick()
            sources.state.update { it.copy(link = other) }
        }
        val back = if (openTitle) "Back to the list" else "Back to sources"
        onNodeWithContentDescription(back).assertExists()
        sources.calls.clear()
        attached = false
        waitForIdle()
        attached = true
        waitForIdle()
        assertEquals(emptyList(), sources.calls)
        if (openTitle) {
            assertTrue(sources.state.value.link === other)
            assertTrue(other.agreement.active)
        }
        onNodeWithContentDescription(back).assertExists()
        val restoredTitle = if (openTitle) isHeading() else hasClickAction()
        onNode(hasText("Seed") and restoredTitle).assertExists()
    }

    @Test
    fun backToLibraryPreservesAnotherWindowsPendingLink() = runComposeUiTest {
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(ready)))
        setContent { RenkanApp(sources = sources) }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        val other = PendingSourceLink(EditionId("other"), null, 1, Agreement())
        sources.state.update { it.copy(link = other) }
        onNodeWithContentDescription("Back to Browse").performClick()
        onNodeWithText("Sources").assertIsDisplayed()
        onNodeWithText("Library").performClick()
        onNodeWithText("Your library is empty").assertIsDisplayed()
        assertTrue(sources.state.value.link === other)
        assertTrue(other.agreement.active)
        assertEquals(listOf("pause", "browse null"), sources.calls)
    }

    @Test
    fun replacingSourcesEndsOnlyTheFormerFlowAndRevokesItsBack() = runComposeUiTest {
        val link = PendingSourceLink(EditionId("old"), null, 1, Agreement())
        val first = FakeSources(SourcesState(loaded = true, sources = listOf(ready), link = link))
        val second = FakeSources(SourcesState(loaded = true, sources = listOf(work)))
        var owner by mutableStateOf(first)
        lateinit var back: () -> Unit
        setContent { RenkanApp(sources = owner, backHandler = { enabled, action -> if (enabled) back = action }) }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        val stale = runOnIdle { back.also { owner = second } }
        onNodeWithText("Work").assertExists()
        runOnIdle { stale() }
        onNodeWithText("Work").assertExists()
        assertEquals(listOf("pause", "browse null"), first.calls)
        assertTrue(first.state.value.link === link)
        assertTrue(link.agreement.active)
        assertEquals(emptyList(), second.calls)
        runOnIdle { back() }
        onNodeWithText("Sources").assertExists()
        assertEquals(listOf("pause", "browse null"), second.calls)
    }

    @Test
    fun aSearchRestoredWithoutSourcesStaysInTheLibraryWhenTheyReturn() = runComposeUiTest {
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(ready)))
        var attached by mutableStateOf(true)
        var available by mutableStateOf(true)
        setContent {
            val saved = rememberSaveableStateHolder()
            if (attached) saved.SaveableStateProvider("app") {
                RenkanApp(sources = sources.takeIf { available })
            }
        }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        onNodeWithText("Search all sources").performClick()
        onNodeWithText("Search").assertExists()
        attached = false
        waitForIdle()
        available = false
        attached = true
        onNodeWithText("Your library is empty").assertExists()
        available = true
        onNodeWithText("Your library is empty").assertExists()
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        browseHome().assertExists()
    }

    @Test
    fun searchIsNarrowedWithNestedFiltersAndSaved() {
        val offers = SourceAbilities(
            latest = false,
            listOf(
                SourceFilter.Toggle("Unread", false),
                SourceFilter.Group("Status", listOf(SourceFilter.Include("Ended", IncludeRule.Ignore), SourceFilter.Text("Writer", ""))),
                SourceFilter.Sort("Order", listOf("Name"), null),
            ),
        )
        test(SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, offers = offers))) { sources ->
            onAllNodesWithText("Latest").assertCountEquals(0)
            onNode(hasSetTextAction()).performTextInput("seed")
            onNodeWithText("Filters").performClick()
            onNodeWithText("may be missing", substring = true).assertIsDisplayed()
            onNodeWithText("Unread").performClick()
            onNodeWithText("Ended").performClick()
            onNodeWithText("Exclude").performClick()
            onNodeWithText("Order").performClick()
            onNodeWithText("Name, descending").performClick()
            onNode(hasSetTextAction()).performTextInput("Ann")
            val chosen = listOf(
                FilterChoice(listOf(FilterStep("Unread")), FilterValue.Toggle(true)),
                FilterChoice(listOf(FilterStep("Status"), FilterStep("Ended")), FilterValue.Include(IncludeRule.Exclude)),
                FilterChoice(listOf(FilterStep("Order")), FilterValue.Sort(FilterStep("Name"), false)),
                FilterChoice(listOf(FilterStep("Status"), FilterStep("Writer")), FilterValue.Text("Ann")),
            )
            assertEquals(chosen, sources.state.value.browsing!!.filters)
            sources.calls.clear()
            onNodeWithText("Search with these").performClick()
            val query = SourceQuery.Search("seed", chosen)
            assertEquals(listOf("list $query"), sources.calls)

            sources.state.update { it.copy(browsing = it.browsing!!.copy(query = query)) }
            onNodeWithText("Save this search…").performClick()
            onNodeWithText("Save").performClick()
            assertEquals("save seed", sources.calls.last())
            val saved = SavedSearch(SavedSearchId("1"), "Mine", query)
            sources.state.update { it.copy(browsing = it.browsing!!.copy(query = SourceQuery.Popular, saved = listOf(saved))) }
            onNodeWithText("Mine").performClick()
            assertEquals("list $query", sources.calls.last())
            sources.state.update { it.copy(browsing = it.browsing!!.copy(query = query.copy(filters = chosen.reversed()))) }
            onNodeWithText("Delete the saved search “Mine”").performClick()
            assertEquals("delete Mine", sources.calls.last())

            onNodeWithText("Filters (4)").performClick()
            onNodeWithText("Reset").performClick()
            assertEquals(emptyList(), sources.state.value.browsing!!.filters)
            onAllNodesWithText("Ann").assertCountEquals(0)
            onNodeWithContentDescription("Back to the list").performClick()
            onNodeWithText("Popular").assertIsDisplayed()
        }
    }

    @Test
    fun filterTheSourceNoLongerOffersIsNamedAndCanBeReset() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, offers = SourceAbilities(true, emptyList()), filters = listOf(FilterChoice(listOf(FilterStep("Old")), FilterValue.Toggle(true))))),
    ) { sources ->
        onNodeWithText("Filters (1)").performClick()
        onNodeWithText("no longer offers: Old", substring = true).assertIsDisplayed()
        onNodeWithText("Reset").performClick()
        assertEquals("choose []", sources.calls.last())
    }

    @Test
    fun filtersThatAreNotLoadedYetAreNotCalledGone() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, filters = listOf(FilterChoice(listOf(FilterStep("Unread")), FilterValue.Toggle(true))))),
    ) { sources ->
        fun assertNotCalledGone() = onAllNodesWithText("no longer offers", substring = true).assertCountEquals(0)
        onNodeWithText("Filters (1)").performClick()
        onNodeWithText("Asking the source…").assertIsDisplayed()
        assertNotCalledGone()
        sources.state.update { it.copy(browsing = it.browsing!!.copy(offersProblem = SourceProblem.ServerFailed)) }
        onNodeWithText(SourceProblem.ServerFailed.explanation(), substring = true).assertIsDisplayed()
        assertNotCalledGone()
        onNodeWithText("Load the filters again").performClick()
        assertEquals("load filters", sources.calls.last())
        sources.state.update { it.copy(browsing = it.browsing!!.copy(offersProblem = null, offers = SourceAbilities(true, listOf(SourceFilter.Toggle("Unread", false))))) }
        onNodeWithText("Unread").assertIsDisplayed()
        onAllNodesWithText("Asking the source…").assertCountEquals(0)
        assertNotCalledGone()
    }

    @Test
    fun absentAndFailedCoversLeaveTheSameSpaceAsALoadedCover() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id)),
    ) { sources ->
        val titles = listOf(seed, ListedTitle("/two", "Two", "/broken"), ListedTitle("/three", "Three", "/ok"))
        sources.coverAvailable = { _, address -> address == "/ok" }
        sources.state.update { it.copy(browsing = it.browsing!!.copy(titles = titles)) }
        val labels = titles.map { onNodeWithText(it.title, useUnmergedTree = true).getUnclippedBoundsInRoot() }
        val rows = titles.map { onNodeWithText(it.title).getUnclippedBoundsInRoot() }
        assertEquals(listOf("/broken", "/ok"), sources.covers)
        assertTrue(labels.all { it.left == labels.last().left })
        assertTrue(rows.all { it.height == rows.last().height && it.height >= 48.dp })
    }

    @Test
    fun changingSourceDropsThePreviousCoverEvenForTheSameAddress() = test(
        SourcesState(loaded = true, sources = listOf(ready, work)),
    ) { sources ->
        val title = seed.copy(cover = "/same")
        val listing = Browsing(ready.id, connection = ready.connection, titles = listOf(title))
        sources.coverColors["/same"] = Color.Magenta
        val asked = mutableListOf<SourceInstanceId>()
        sources.coverAvailable = { source, _ ->
            asked += source
            source == ready.id
        }
        sources.state.update { it.copy(browsing = listing) }
        onNodeWithText("Seed").assertIsDisplayed()
        assertTrue(showsCover(Color.Magenta))
        sources.state.update { it.copy(browsing = listing.copy(source = work.id)) }
        onNodeWithText("Seed").assertIsDisplayed()
        assertFalse(showsCover(Color.Magenta))
        assertEquals(listOf(ready.id, work.id), asked)
    }

    @Test
    fun anotherVisitAsksForTheCoverAtTheSameAddressAgain() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        val listing = Browsing(ready.id, connection = ready.connection, titles = listOf(seed.copy(cover = "/same")), visit = 1)
        sources.coverColors["/same"] = Color.Magenta
        sources.state.update { it.copy(browsing = listing) }
        onNodeWithText("Seed").assertIsDisplayed()
        assertTrue(showsCover(Color.Magenta))
        // The source asks as another account now, whose image at the same address may be another.
        sources.coverColors["/same"] = Color.Cyan
        sources.state.update { it.copy(browsing = listing.copy(visit = 2)) }
        onNodeWithText("Seed").assertIsDisplayed()
        assertTrue(showsCover(Color.Cyan))
        assertFalse(showsCover(Color.Magenta))
        assertEquals(listOf(1L, 2L), sources.coversVisit)
    }

    @Test
    fun anotherVisitOfTheSameSourceStartsWithNothingTyped() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        sources.state.update { it.copy(browsing = Browsing(ready.id, connection = ready.connection, visit = 1)) }
        onNodeWithText("Search this source").performTextInput("secret")
        onNodeWithText("secret").assertIsDisplayed()
        sources.state.update { it.copy(browsing = Browsing(ready.id, connection = ready.connection, visit = 2)) }
        onNodeWithText("Search this source").assertIsDisplayed()
        onNodeWithText("secret").assertDoesNotExist()
    }

    @Test
    fun replacingTheConnectionCancelsTheCoverAndWithdrawsTheOldPage() = test(
        SourcesState(loaded = true, sources = listOf(ready)),
    ) { sources ->
        val cancelled = CompletableDeferred<Unit>()
        sources.coverAvailable = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val listing = Browsing(ready.id, connection = ready.connection, titles = listOf(seed.copy(cover = "/cover")), hasMore = true)
        sources.state.update { it.copy(browsing = listing) }
        onNodeWithText("Seed").assertIsDisplayed()
        waitForIdle()
        assertEquals(listOf<Long?>(ready.connection), sources.coversFrom)
        sources.state.update { it.copy(sources = listOf(ready.copy(connection = ready.connection + 1))) }
        waitForIdle()
        assertTrue(cancelled.isCompleted)
        onNodeWithText("Seed").assertDoesNotExist()
        onNodeWithText("Show more").assertDoesNotExist()
        onNode(polite and hasText(SourceProblem.Unavailable.explanation())).assertIsDisplayed()
        assertEquals(listOf<Long?>(ready.connection), sources.coversFrom)
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun browsingKeepsEarlierRowsWhileLoadingAndAppendingADuplicate() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, loading = true)),
    ) { sources ->
        onNodeWithText("Asking the source…").assertIsDisplayed()
        onNodeWithText("Nothing found.").assertDoesNotExist()
        val first = Browsing(ready.id, titles = listOf(seed), hasMore = true)
        sources.state.update { it.copy(browsing = first) }
        onNodeWithText("Show more").requestFocus().performKeyInput { pressKey(Key.Enter) }
        sources.state.update { it.copy(browsing = first.copy(loading = true)) }
        onNodeWithText("Seed").assertIsDisplayed()
        onNodeWithText("Asking the source…").assertIsDisplayed()
        onNodeWithText("Show more").assertDoesNotExist()
        sources.state.update { it.copy(browsing = first.copy(titles = listOf(seed, seed, ListedTitle("/two", "Two")), hasMore = false)) }
        onAllNodesWithText("Seed").assertCountEquals(2)
        onNodeWithText("Two").assertIsDisplayed()
        onNodeWithText("Show more").assertDoesNotExist()
        assertEquals(listOf("more"), sources.calls)
    }

    @Test
    fun titleShowsItsCoverAndDetails() = test(SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, titles = listOf(seed.copy(cover = "/cover")), connection = ready.connection))) { sources ->
        sources.coverColors += mapOf("/cover" to Color.Magenta, "/large" to Color.Cyan)
        waitForIdle()
        assertEquals(listOf("/cover"), sources.covers)
        assertTrue(showsCover(Color.Magenta))
        onNodeWithText("Seed").performClick()
        val details = TitleDetails(author = "Ann", artist = "Ben", description = "Long. ".repeat(100), genres = listOf("Drama", "Space"), status = TitleStatus.OnHiatus, cover = "/large")
        sources.state.update { it.copy(browsing = it.browsing!!.copy(opened = OpenedTitle(seed, emptyList(), details))) }
        for (text in listOf("Author: Ann", "Artist: Ben", "On hiatus", "Drama, Space", "Show the whole description")) onNodeWithText(text).assertIsDisplayed()
        onAllNodesWithText("Open its page on your server").assertCountEquals(0)
        assertEquals("/large", sources.covers.last())
        assertTrue(showsCover(Color.Cyan))
        assertFalse(showsCover(Color.Magenta))
        assertEquals(setOf<Long?>(ready.connection), sources.coversFrom.toSet())
    }

    @Test
    fun leavingSearchPausesUntilReturningAndNeverResubmitsTheQuery() = test(
        SourcesState(loaded = true, sources = listOf(ready)),
    ) { sources ->
        onNodeWithText("Search all sources").performClick()
        onNode(hasSetTextAction()).performTextInput("seed")
        onNodeWithText("Search").performClick()
        onNodeWithContentDescription("Back to sources").performClick()
        browseHome().assertIsDisplayed()
        assertEquals("pause", sources.calls.last())
        sources.calls.clear()
        sources.found.value = SearchState("seed", listOf(SourceResults(ready.searched(), PageStatus.Stopped)))
        browseHome().performClick()
        onNodeWithContentDescription("Back to sources").performClick()
        browseHome().assertIsDisplayed()
        assertEquals(listOf("browse s", "browse null"), sources.calls)
        onNodeWithText("Search all sources").performClick()
        onNode(hasSetTextAction() and hasText("seed")).assertIsDisplayed()
        assertEquals(listOf("browse s", "browse null", "resume", "resume"), sources.calls)
    }

    @Test
    fun identicalTitlesStayUnderTheirAccountsWithoutRequestingCovers() = test(
        SourcesState(loaded = true, sources = listOf(ready, work.copy(connection = 7))),
    ) { sources ->
        val title = seed.copy(cover = "/cover")
        val home = SourceResults(ready.searched(), PageStatus.Complete, listOf(title))
        val other = home.copy(source = SearchedSource(work.id, 7))
        sources.found.value = SearchState("seed", listOf(home, other))
        onNodeWithText("Search all sources").performClick()
        onAllNodesWithText("Seed").assertCountEquals(2)
        val headings = listOf("Home", "Work").map { onNode(isHeading() and hasText(it)).getUnclippedBoundsInRoot() }
        val rows = onAllNodes(hasText("Seed") and hasClickAction())
        assertTrue(rows[0].getUnclippedBoundsInRoot().top in headings[0].bottom..headings[1].top)
        assertTrue(rows[1].getUnclippedBoundsInRoot().top >= headings[1].bottom)
        assertEquals(emptyList(), sources.covers)
        rows[1].requestFocus().performKeyInput { pressKey(Key.Enter) }
        assertEquals("open /seed of w at 7", sources.calls.last())
        onNodeWithContentDescription("Back to the search").performClick()
        rows[0].performClick()
        assertEquals("open /seed of s at 3", sources.calls.last())
    }

    @Test
    fun repeatedTitlesHaveSeparateVerticalRowsUnderOneHeading() = test(
        SourcesState(loaded = true, sources = listOf(ready)),
    ) { sources ->
        val results = SourceResults(ready.searched(), PageStatus.More, listOf(seed, seed))
        sources.found.value = SearchState("seed", listOf(results))
        onNodeWithText("Search all sources").performClick()
        val heading = onNode(isHeading() and hasText("Home")).getUnclippedBoundsInRoot()
        val rows = onAllNodes(hasClickAction() and hasText("Seed")).assertCountEquals(2)
        val first = rows[0].getUnclippedBoundsInRoot()
        val second = rows[1].getUnclippedBoundsInRoot()
        assertTrue(first.top >= heading.bottom && second.top >= first.bottom)
        assertEquals(onNode(hasSetTextAction()).getUnclippedBoundsInRoot().width, first.width)
        assertTrue(onNodeWithText("Show more from Home").getUnclippedBoundsInRoot().top >= second.bottom)
    }

    @Test
    fun theKeyboardReachesMoreRetryAndTheNextPageWithLargeText() = runComposeUiTest {
        val titles = (1..8).map { ListedTitle("/$it", "The journey across the mountains and the sea, volume $it", "/cover/$it") }
        val state = SourcesState(loaded = true, sources = listOf(ready, work))
        val sources = FakeSources(state)
        val first = SourceResults(ready.searched(), PageStatus.More, titles.take(4), pages = 1)
        val failed = SourceResults<SearchedSource, ListedTitle>(work.searched(), PageStatus.TimedOut)
        var found by mutableStateOf(SearchState("journey", listOf(first, failed)))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                RenkanTheme(darkTheme = false) {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        SourceSearchScreen(found, state, sources, onBack = {}, prefilled = null, onPrefilledTaken = {})
                    }
                }
            }
        }
        fun tabTo(text: String) {
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText(text).assertIsFocused().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        }
        onNodeWithText("Search").requestFocus()
        first.entries.forEach { tabTo(it.title) }
        tabTo("Show more from Home")
        onRoot().performKeyInput { pressKey(Key.Enter) }
        assertEquals("more of s at 3", sources.calls.last())
        tabTo("Ask Work again")
        onRoot().performKeyInput { pressKey(Key.Enter) }
        assertEquals("retry w at 3", sources.calls.last())

        val next = first.copy(status = PageStatus.Complete, entries = titles, pages = 2)
        found = SearchState("journey", listOf(next, failed))
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Search"))
        onNodeWithText("Search").requestFocus()
        titles.forEach { tabTo(it.title) }
        assertEquals(emptyList(), sources.covers)
        onRoot().performKeyInput { pressKey(Key.Enter) }
        assertEquals("open /8 of s at 3", sources.calls.last())
    }

    @Test
    fun aPageBelongsToTheConnectionThatFoundIt() = test(
        SourcesState(loaded = true, sources = listOf(ready, work)),
    ) { sources ->
        val first = SourceResults(ready.searched(), PageStatus.More, listOf(seed), pages = 1)
        val pending = SourceResults<SearchedSource, ListedTitle>(work.searched(), PageStatus.Loading(Job()))
        sources.found.value = SearchState("seed", listOf(first, pending))
        onNodeWithText("Search all sources").performClick()
        onNodeWithText("Asking the source…").assertIsDisplayed()
        onNodeWithText("Nothing found.").assertDoesNotExist()
        onNodeWithText("Show more from Home").performClick()
        sources.found.value = SearchState("seed", listOf(first.copy(status = PageStatus.Loading(Job())), pending))
        onNodeWithText("Seed").assertIsDisplayed()
        onNodeWithText("Show more from Home").assertDoesNotExist()
        val second = first.copy(entries = listOf(seed, ListedTitle("/two", "Two", "/cover")), pages = 2)
        sources.found.value = SearchState("seed", listOf(second, pending))
        onNodeWithText("Two").assertIsDisplayed()
        assertEquals(emptyList(), sources.covers)
        sources.state.update { it.copy(sources = listOf(ready.copy(connection = 4), work)) }
        onNodeWithText("Home").assertDoesNotExist()
        onNodeWithText("Seed").assertDoesNotExist()
        onNodeWithText("Two").assertDoesNotExist()
        onNodeWithText("Show more from Home").assertDoesNotExist()
        onNodeWithText("Work").assertIsDisplayed()
        assertEquals("more of s at 3", sources.calls.last())
    }

    @Test
    fun longTitlesAndRetryStayReachableWithLargeText() = runComposeUiTest {
        val long = ready.copy(name = "My collection of illustrated stories in translation")
        val title = seed.copy(title = "The long journey to the mountain beyond the forest")
        val state = SourcesState(loaded = true, sources = listOf(long))
        val sources = FakeSources(state)
        val failed = PageStatus.TimedOut
        val found = SearchState("forest", listOf(SourceResults(long.searched(), failed, listOf(title))))
        var browse by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                RenkanTheme(darkTheme = true) {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        if (browse) {
                            SourceBrowseScreen(Browsing(long.id, titles = listOf(title)), state, sources, onBack = {})
                        } else {
                            SourceSearchScreen(found, state, sources, onBack = {}, prefilled = null, onPrefilledTaken = {})
                        }
                    }
                }
            }
        }
        fun reach(text: String) {
            onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
            onNodeWithText(text).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        }
        reach(title.title)
        onNodeWithText(title.title).requestFocus().performKeyInput { pressKey(Key.Enter) }
        assertEquals("open /seed", sources.calls.last())
        browse = false
        reach(long.name)
        onNode(hasText(long.name) and isHeading()).assertIsDisplayed()
        reach(title.title)
        reach("Ask ${long.name} again")
        onNodeWithText("Ask ${long.name} again").performClick()
        assertEquals("retry s at 3", sources.calls.last())
    }

    @Test
    fun searchShowsWhatEachSourceFoundAndWhyOneHasNothing() = test(SourcesState(loaded = true, sources = listOf(ready, work))) { sources ->
        onNodeWithText("Search all sources").performClick()
        onNode(hasSetTextAction()).performTextInput("seed")
        onNode(hasSetTextAction()).performImeAction()
        sources.found.value = SearchState(
            "seed",
            listOf(
                SourceResults(ready.searched(), PageStatus.More, listOf(seed), pages = 1),
                SourceResults(work.searched(), PageStatus.Failed(SourceFailure(SourceProblem.ServerFailed))),
            ),
        )
        onNodeWithText("Home").assertIsDisplayed()
        onNodeWithText("Work").assertIsDisplayed()
        onNodeWithText(SourceProblem.ServerFailed.explanation()).assertIsDisplayed()
        onNodeWithText("Ask Work again").performClick()
        onNodeWithText("Show more from Home").performClick()
        onNodeWithText("Seed").performClick()
        onNodeWithContentDescription("Back to the search").performClick()
        onNodeWithText("Show more from Home").assertIsDisplayed()

        sources.found.value = SearchState("seed", listOf(SourceResults(ready.searched(), PageStatus.Complete), SourceResults(work.searched(), PageStatus.Unsupported)))
        onNodeWithText("Nothing found.").assertIsDisplayed()
        onNode(polite and hasText("This source can't be searched.")).assertIsDisplayed()
        onNodeWithContentDescription("Back to sources").performClick()
        browseHome().assertIsDisplayed()
        assertEquals(listOf("resume", "resume", "search seed", "retry w at 3", "more of s at 3", "open /seed of s at 3", "open null", "resume", "pause"), sources.calls)
    }

    @Test
    fun searchIsEnteredWithTheClickAndNotOnlyOnceItsScreenIsDrawn() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithText("Search all sources").performClick()
        assertEquals(listOf("resume"), sources.calls)
    }

    @Test
    fun linkNoSourceKnowsSaysWhichOnesOpen() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        onNodeWithText("Search all sources").performClick()
        sources.found.value = SearchState("https://elsewhere.example/series/1")
        onNode(polite and hasText("to a series on a server you set up", substring = true)).assertIsDisplayed()
        sources.found.value = SearchState("seed")
        onNode(polite and hasText("No source can be searched now", substring = true)).assertIsDisplayed()
    }

    @Test
    fun sourcesThatCannotBeAskedOfferNoSearch() = test(SourcesState(loaded = true, sources = listOf(ready.copy(standing = SourceStanding.Off)))) {
        onAllNodesWithText("Search all sources").assertCountEquals(0)
    }

    @Test
    fun sharedTextSurvivesRecreationBeforeTheSearchFieldTakesIt() = runComposeUiTest {
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(ready)))
        var shared by mutableStateOf<String?>(null)
        var attached by mutableStateOf(true)
        setContent {
            val saved = rememberSaveableStateHolder()
            if (attached) saved.SaveableStateProvider("app") {
                RenkanApp(sources = sources, shared = shared, onSharedTaken = {
                    shared = null
                    attached = false
                })
            }
        }
        onNodeWithText("Your library is empty").assertExists()
        shared = "Seed"
        waitForIdle()
        assertEquals(null, shared)
        assertFalse(attached)
        assertEquals(listOf("browse null", "search ", "resume"), sources.calls)

        attached = true
        onNode(hasSetTextAction() and hasText("Seed")).assertIsDisplayed()
        assertEquals(listOf("search "), sources.calls.filter { it.startsWith("search ") })
    }

    @Test
    fun sharedTextWaitsInTheSearchFieldUntilThePersonSearches() {
        val sources = FakeSources(SourcesState(loaded = true, sources = listOf(ready)))
        runComposeUiTest {
            var shared by mutableStateOf<String?>("https://library.example/series/1")
            setContent { Box(Modifier.size(500.dp, 1200.dp)) { RenkanApp(darkTheme = false, sources = sources, shared = shared, onSharedTaken = { shared = null }) } }
            waitForIdle()
            assertEquals(null, shared)
            onNodeWithText("https://library.example/series/1").assertIsDisplayed()
            // An earlier search ends, so nothing of it is asked again either.
            assertEquals(listOf("browse null", "search "), sources.calls.filter { it != "resume" })
            assertEquals(listOf("browse null", "search ", "resume"), sources.calls.take(3))
            shared = "Another title"
            waitForIdle()
            onNodeWithText("Another title").assertIsDisplayed()
            onNodeWithText("Search").performClick()
            assertEquals("search Another title", sources.calls.last())
            onNodeWithContentDescription("Back to sources").performClick()
            onNodeWithText("Search all sources").performClick()
            waitForIdle()
            assertEquals(1, sources.calls.count { it == "search Another title" })
        }
    }

    @Test
    fun descriptionThatDoesNotFitCanBeExpandedHoweverShortItIs() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = OpenedTitle(seed, emptyList(), TitleDetails(description = "W".repeat(239))))),
    ) {
        fun height() = onNodeWithText("W".repeat(239)).getUnclippedBoundsInRoot().height
        val short = height()
        onNodeWithText("Show the whole description").performClick()
        assertTrue(height() > short)
        onNodeWithText("Show less").performClick()
        onNodeWithText("Show the whole description").assertIsDisplayed()
        assertEquals(short, height())
    }

    @Test
    fun searchTextAndOpenFiltersStayWithATitleAndEndWithTheBrowsingOfTheirSource() = test(SourcesState(loaded = true, sources = listOf(ready))) { sources ->
        fun text() = onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        browseHome().performClick()
        sources.state.update { it.copy(browsing = it.browsing!!.copy(titles = listOf(seed), offers = SourceAbilities(true, listOf(SourceFilter.Toggle("Unread", false))))) }
        onNode(hasSetTextAction()).performTextInput("se")
        onNodeWithText("Seed").performClick()
        onNodeWithContentDescription("Back to the list").performClick()
        assertEquals("se", text())
        onNodeWithText("Filters").performClick()
        onNodeWithText("Search with these").assertIsDisplayed()

        // As another app's text or another key for the source does, whatever is on screen.
        sources.browse(null)
        browseHome().performClick()
        onAllNodesWithText("Search with these").assertCountEquals(0)
        assertEquals("", text())
    }

    @Test
    fun filtersThatFailedToLoadSayWhyAndCanBeAskedForAgain() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, titles = listOf(seed), offersProblem = SourceProblem.TimedOut)),
    ) { sources ->
        onNodeWithText(SourceProblem.TimedOut.explanation(), substring = true).assertIsDisplayed()
        onNodeWithText("Load the filters again").performClick()
        assertEquals(listOf("load filters"), sources.calls)
    }

    @Test
    fun titleWithoutANameIsShownByItsKey() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id, opened = OpenedTitle(ListedTitle("/unnamed", " "), emptyList(), asksSameTitle = true))),
    ) {
        onNode(isHeading() and hasText("/unnamed")).assertExists()
        onNodeWithText("Add another “/unnamed”?").assertIsDisplayed()
    }

    @Test
    fun longerSearchTextThanASourceTakesIsCutAsItIsTyped() = test(
        SourcesState(loaded = true, sources = listOf(ready), browsing = Browsing(ready.id)),
    ) { sources ->
        onNode(hasSetTextAction()).performTextInput("a".repeat(MAX_SEARCH_TEXT + 1))
        onNode(hasSetTextAction()).performImeAction()
        assertEquals("list ${SourceQuery.Search("a".repeat(MAX_SEARCH_TEXT))}", sources.calls.last())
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
