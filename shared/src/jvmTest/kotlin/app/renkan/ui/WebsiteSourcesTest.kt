package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.ListedTitle
import app.renkan.source.OpenedTitle
import app.renkan.source.SourceOffer
import app.renkan.source.SourceProblem
import app.renkan.source.SourceStanding
import app.renkan.source.SourcesState
import app.renkan.source.TitleDetails
import app.renkan.source.WebsiteAccess
import app.renkan.source.explanation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalTestApi::class)
class WebsiteSourcesTest {
    private val home = SiteOrigin.of("https://comics.example")!!
    private val mirror = SiteOrigin.of("https://mirror.example")!!
    private val images = SiteOrigin.of("https://images.example")!!
    private val offer = SourceOffer("app.example", SourceOrigin(RepositoryId("r"), Sha256("ab".repeat(32))), SourceId(1), "Comics", "en", listOf(home, mirror))
    private val source = ConfiguredSource(SourceInstanceId("s"), "Comics", "", SourceStanding.Ready, 3, "app.example", WebsiteAccess(listOf(home)))
    private val seed = ListedTitle("/seed", "Seed")

    private fun with(website: WebsiteAccess, browsing: Browsing? = null) = SourcesState(loaded = true, sources = listOf(source.copy(website = website)), browsing = browsing)

    private fun test(state: SourcesState, prepare: SourcesScreenTest.FakeSources.() -> Unit = {}, body: ComposeUiTest.(SourcesScreenTest.FakeSources) -> Unit) {
        val sources = SourcesScreenTest.FakeSources(state).apply(prepare)
        runComposeUiTest {
            setContent { Box(Modifier.size(500.dp, 1200.dp)) { RenkanApp(darkTheme = false, sources = sources) } }
            onNodeWithText("Sources").performClick()
            body(sources)
        }
    }

    private fun ComposeUiTest.button(text: String) = onNode(hasText(text) and hasClickAction())

    @Test
    fun websiteIsSetUpOnlyWithTheSitesChosen() = test(SourcesState(loaded = true, offers = listOf(offer))) { sources ->
        button("Set up Comics (en)").performClick()
        button("https://comics.example").assertIsOn()
        button("https://mirror.example").assertIsOff()
        assertEquals(emptyList(), sources.calls)
        button("https://comics.example").performClick()
        button("Set up").assertIsNotEnabled()
        button("https://mirror.example").performClick()
        button("Set up").assertIsEnabled().performClick()
        assertEquals(listOf("set up Comics [https://mirror.example]"), sources.calls)
    }

    @Test
    fun offersOfOneNameAreToldApartByLanguage() = test(
        SourcesState(loaded = true, offers = listOf(offer, offer.copy(sourceId = SourceId(2), language = "fr", sites = listOf(mirror)))),
    ) {
        button("Set up Comics (en)").assertIsDisplayed()
        button("Set up Comics (fr)").performClick()
        button("https://mirror.example").assertIsOn()
        onAllNodesWithText("https://comics.example").assertCountEquals(0)
    }

    @Test
    fun sitesAreAllowedAndRemovedOneAtATime() = test(with(WebsiteAccess(listOf(home, mirror), asked = listOf(images)))) { sources ->
        onNodeWithText("It asked for 1 site you haven't allowed.").assertIsDisplayed()
        button("Sites…").performClick()
        assertEquals(emptyList(), sources.calls)
        button("Allow https://images.example").performClick()
        button("Remove https://mirror.example").performClick()
        assertEquals(listOf("allow s https://images.example", "remove s https://mirror.example"), sources.calls)
        sources.state.update { it.copy(sources = listOf(source.copy(website = WebsiteAccess(listOf(home, images))))) }
        button("Remove https://images.example").assertIsDisplayed()
        onAllNodesWithText("Allow https://images.example").assertCountEquals(0)
        button("Done").performClick()
        onAllNodesWithText("Remove https://images.example").assertCountEquals(0)
    }

    @Test
    fun signingInAndOutAreOfferedInsteadOfAKey() {
        test(with(WebsiteAccess(listOf(home)))) { sources ->
            onAllNodesWithText("Change key").assertCountEquals(0)
            onAllNodesWithText("Sign out").assertCountEquals(0)
            button("Sign in…").performClick()
            assertEquals(listOf("sign in s"), sources.calls)
        }
        test(with(WebsiteAccess(listOf(home), signedIn = true))) { sources ->
            button("Sign in again…").assertIsDisplayed()
            button("Sign out").performClick()
            assertEquals(listOf("sign out s"), sources.calls)
        }
        test(with(WebsiteAccess(emptyList()))) { onAllNodesWithText("Sign in…").assertCountEquals(0) }
    }

    @Test
    fun refusedSiteIsAllowedWhileBrowsingAndNothingIsAskedAgainByItself() = test(
        with(WebsiteAccess(listOf(home), asked = listOf(images)), Browsing(source.id, problem = SourceProblem.OriginNotApproved)),
    ) { sources ->
        button("Sites…").performClick()
        button("Allow https://images.example").performClick()
        button("Done").performClick()
        sources.state.update { it.copy(sources = listOf(source.copy(website = WebsiteAccess(listOf(home, images))))) }
        onAllNodesWithText("Sites…").assertCountEquals(0)
        assertEquals(listOf("allow s https://images.example"), sources.calls)
        button("Try again").performClick()
        assertEquals("retry", sources.calls.last())
    }

    @Test
    fun expiredSignInIsRenewedWhereItFailed() {
        assertFalse("Change the key" in SourceProblem.SignInNeeded.explanation())
        val failed = Browsing(source.id, opened = OpenedTitle(seed, problem = SourceProblem.SignInNeeded))
        test(with(WebsiteAccess(listOf(home), signedIn = true), failed)) { sources ->
            button("Sign in again…").performClick()
            assertEquals(listOf("sign in s"), sources.calls)
        }
        test(SourcesState(loaded = true, sources = listOf(source.copy(server = "https://library.example", website = null)), browsing = failed)) {
            onAllNodesWithText("Sign in", substring = true).assertCountEquals(0)
        }
    }

    @Test
    fun missingCoverIsAskedForOnceHoweverTheSitesChange() = test(
        with(WebsiteAccess(listOf(home), asked = listOf(images)), Browsing(source.id, titles = listOf(seed.copy(cover = "https://images.example/表紙 1.webp")))),
        prepare = { hasCovers = false },
    ) { sources ->
        waitForIdle()
        assertEquals(1, sources.covers.size)
        for (sites in listOf(listOf(home, mirror), listOf(home, images), listOf(home))) {
            sources.state.update { it.copy(sources = listOf(source.copy(website = WebsiteAccess(sites)))) }
            waitForIdle()
            assertEquals(1, sources.covers.size, "$sites")
        }
    }

    @Test
    fun sitesStayOpenWhenTheDeviceTurns() = runComposeUiTest {
        val sources = SourcesScreenTest.FakeSources(with(WebsiteAccess(listOf(home))))
        var kept by mutableStateOf<SaveableStateRegistry?>(SaveableStateRegistry(null) { true })
        setContent {
            kept?.let { registry ->
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    Box(Modifier.size(500.dp, 1200.dp)) { RenkanApp(darkTheme = false, sources = sources) }
                }
            }
        }
        onNodeWithText("Sources").performClick()
        button("Sites…").performClick()
        button("Remove https://comics.example").assertIsDisplayed()
        val saved = runOnIdle { kept!!.performSave().also { kept = null } }
        runOnIdle { kept = SaveableStateRegistry(saved) { true } }
        button("Remove https://comics.example").assertIsDisplayed()
    }

    @Test
    fun sourceWithoutAnAllowedSiteSaysThatItShowsNothing() = test(with(WebsiteAccess(emptyList()))) {
        button("Sites…").performClick()
        onNodeWithText("None, so this source can't show anything.").assertIsDisplayed()
        onAllNodesWithText("Asked for, not allowed").assertCountEquals(0)
    }

    @Test
    fun pageOfATitleIsOnItsWebsite() = test(
        with(WebsiteAccess(listOf(home)), Browsing(source.id, opened = OpenedTitle(seed, emptyList(), TitleDetails(page = "https://comics.example/seed")))),
    ) {
        button("Open its page on the website").assertIsDisplayed()
    }
}
