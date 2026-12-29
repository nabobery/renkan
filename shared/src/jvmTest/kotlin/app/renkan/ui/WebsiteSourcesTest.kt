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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.KeyStoreProblem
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
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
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
            onNodeWithText("Browse").performClick()
            onNodeWithText("Sources").performClick()
            body(sources)
        }
    }

    private fun ComposeUiTest.button(text: String) = onNode(hasText(text) and hasClickAction())
    private fun ComposeUiTest.confirmSetup() = onNode(hasText("Set up") and hasClickAction() and hasAnyAncestor(isDialog()))

    @Test
    fun websiteIsSetUpOnlyWithTheSitesChosen() = test(SourcesState(loaded = true, offers = listOf(offer))) { sources ->
        button("Comics (en)").performClick()
        button("https://comics.example").assertIsOn()
        button("https://mirror.example").assertIsOff()
        assertEquals(emptyList(), sources.calls)
        button("https://comics.example").performClick()
        confirmSetup().assertIsNotEnabled()
        button("https://mirror.example").performClick()
        confirmSetup().assertIsEnabled().performClick()
        assertEquals(listOf("set up Comics [https://mirror.example]"), sources.calls)
    }

    @Test
    fun offersOfOneNameAreToldApartByLanguage() = test(
        SourcesState(loaded = true, offers = listOf(offer, offer.copy(sourceId = SourceId(2), language = "fr", sites = listOf(mirror)))),
    ) {
        button("Comics (en)").assertIsDisplayed()
        button("Comics (fr)").performClick()
        button("https://mirror.example").assertIsOn()
        onAllNodesWithText("https://comics.example").assertCountEquals(0)
        button("Cancel").performClick()
        button("Comics (en)").performClick()
        button("https://mirror.example").assertIsOff()
    }

    @Test
    fun configuredLanguagesOpenTheirOwnSourceWithoutSigningInOnCompose() = test(
        SourcesState(
            loaded = true,
            sources = listOf(source.copy(name = "Comics (en)"), source.copy(id = SourceInstanceId("fr"), name = "Comics (fr)")),
        ),
    ) { sources ->
        onNodeWithText("Comics (en)").assertIsDisplayed()
        onNodeWithText("Comics (fr)").assertIsDisplayed()
        sources.state.update { it.copy(notice = "Check the sites") }
        onNodeWithText("Check the sites").assertIsDisplayed()
        assertEquals(emptyList(), sources.calls)
        button("Comics (fr)").performClick()
        assertEquals(listOf("browse fr"), sources.calls)
    }

    @Test
    fun approvingOnePortLeavesAnotherPortAndSubdomainAlone() {
        val alternate = SiteOrigin.of("https://comics.example:8443")!!
        val subdomain = SiteOrigin.of("https://images.comics.example")!!
        test(with(WebsiteAccess(listOf(home), asked = listOf(alternate, subdomain)))) { sources ->
            onNodeWithText("It asked for 2 sites you haven't allowed.").assertIsDisplayed()
            button("Sites…").performClick()
            onNodeWithText("A site you allow can see", substring = true).assertIsDisplayed()
            button("Remove https://comics.example").assertIsDisplayed()
            button("Allow https://images.comics.example").assertIsDisplayed()
            button("Allow https://comics.example:8443").performClick()
            assertEquals(listOf("allow s https://comics.example:8443"), sources.calls)
        }
    }

    @Test
    fun removingTheLastSiteStaysInEffectAfterClosingAndReopeningSites() = test(with(WebsiteAccess(listOf(home)))) { sources ->
        button("Sites…").performClick()
        button("Remove https://comics.example").performClick()
        sources.state.value = with(WebsiteAccess(emptyList()))
        onNodeWithText("None, so this source can't show anything.").assertIsDisplayed()
        button("Done").performClick()
        onNodeWithText("Sign in…").assertDoesNotExist()
        button("Sites…").performClick()
        onNodeWithText("https://comics.example", substring = true).assertDoesNotExist()
        onNodeWithText("None, so this source can't show anything.").assertIsDisplayed()
        assertEquals(listOf("remove s https://comics.example"), sources.calls)
    }

    @Test
    fun aChangedOfferWithdrawsThePreviousSiteChoices() = test(SourcesState(loaded = true, offers = listOf(offer))) { sources ->
        button("Comics (en)").performClick()
        button(mirror.address).performClick()
        sources.state.update { it.copy(offers = listOf(offer.copy(sourceId = SourceId(2), language = "fr"), offer)) }
        button(mirror.address).assertIsOn()
        sources.state.update { it.copy(offers = listOf(offer.copy(sites = listOf(images)))) }
        button("Cancel").assertDoesNotExist()
        button("Comics (en)").performClick()
        button(home.address).assertDoesNotExist()
        button(mirror.address).assertDoesNotExist()
        button(images.address).assertIsOn()
        button("Cancel").performClick()
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun aLongWebsiteNameLeavesSetupAndCancelReachableWithLargeRightToLeftText() = runComposeUiTest {
        val long = offer.copy(name = "قصص مصورة ".repeat(8).trim())
        val state = SourcesState(loaded = true, offers = listOf(long))
        val sources = SourcesScreenTest.FakeSources(state)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f), LocalLayoutDirection provides LayoutDirection.Rtl) {
                RenkanTheme(darkTheme = true) {
                    SourcesScreen(state, sources, onBack = {}, onSearch = {}, modifier = Modifier.size(360.dp))
                }
            }
        }
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText(long.label))
        button(long.label).assertIsDisplayed().performClick()
        onNodeWithText("A site you allow can see", substring = true).performScrollTo().assertIsDisplayed()
        button(home.address).performScrollTo().assertIsDisplayed().assertIsOn()
        confirmSetup().assertIsDisplayed().assertIsEnabled()
        button("Cancel").assertIsDisplayed().performClick()
        button("Cancel").assertDoesNotExist()
        assertEquals(emptyList(), sources.calls)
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
    fun signOutIsOfferedWhileTheStoreCannotSayWhetherASignInIsKept() {
        val unknown = WebsiteAccess(listOf(home), signInUnknown = true)
        val said = mapOf(
            KeyStoreProblem.Locked to "key store is locked",
            KeyStoreProblem.Denied to "same user account",
            KeyStoreProblem.Unavailable to "key store can't be used",
        )
        for ((problem, text) in said) {
            val state = SourcesState(loaded = true, sources = listOf(source.copy(standing = SourceStanding.KeyStoreUnavailable(problem), website = unknown)))
            test(state) { sources ->
                onNode(hasText(text, substring = true)).assertIsDisplayed()
                if (problem == KeyStoreProblem.Locked) onNode(hasText("Unlock it", substring = true)).assertIsDisplayed()
                else onAllNodesWithText("Unlock", substring = true).assertCountEquals(0)
                // No key store Renkan uses has settings that let it in.
                onAllNodesWithText("settings", substring = true).assertCountEquals(0)
                onAllNodesWithText("Sign in…").assertCountEquals(0)
                button("Sign out").performClick()
                assertEquals(listOf("sign out s"), sources.calls)
            }
        }
        test(SourcesState(loaded = true, sources = listOf(source.copy(standing = SourceStanding.Off, website = unknown)))) { sources ->
            button("Sign out").performClick()
            assertEquals(listOf("sign out s"), sources.calls)
        }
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
    fun approvingSitesLeavesThePendingCoverWithTheSourceAndTheListingWaitingForRetry() {
        val cover = CompletableDeferred<Boolean>()
        val listing = Browsing(source.id, titles = listOf(seed.copy(cover = "/cover")), problem = SourceProblem.OriginNotApproved, connection = source.connection)
        test(
            with(WebsiteAccess(listOf(home), asked = listOf(mirror, images)), listing),
            prepare = {
                coverColors["/cover"] = Color.Magenta
                coverAvailable = { _, _ -> cover.await() }
            },
        ) { sources ->
            val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            onNode(polite and hasText("It asked for 2 sites you haven't allowed.")).assertIsDisplayed()
            assertEquals(listOf("/cover"), sources.covers)
            button("Sites…").performClick()
            button("Allow https://mirror.example").performClick()
            sources.state.value = with(WebsiteAccess(listOf(home, mirror), asked = listOf(images)), listing)
            button("Allow https://images.example").performClick()
            button("Done").performClick()
            sources.state.value = with(WebsiteAccess(listOf(home, mirror, images)), listing)
            button("Sites…").assertDoesNotExist()
            assertFalse(showsCover(Color.Magenta))
            cover.complete(true)
            waitForIdle()
            assertTrue(showsCover(Color.Magenta))
            assertEquals(listOf("/cover"), sources.covers)
            assertEquals(listOf("allow s https://mirror.example", "allow s https://images.example"), sources.calls)
            button("Try again").performClick()
            assertEquals("retry", sources.calls.last())
        }
    }

    @Test
    fun missingCoverIsAskedForOnceHoweverTheSitesChange() = test(
        with(WebsiteAccess(listOf(home), asked = listOf(images)), Browsing(source.id, titles = listOf(seed.copy(cover = "https://images.example/表紙 1.webp")))),
        prepare = { coverAvailable = { _, _ -> false } },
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
        onNodeWithText("Browse").performClick()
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
