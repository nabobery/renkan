package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentKind
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OpenedCatalog
import app.renkan.catalog.OriginUse
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryQuestion
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.catalog.SourceRepositories
import app.renkan.catalog.SourceRepository
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryFailure
import app.renkan.library.storage.RepositoryId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalTestApi::class)
class RepositoriesScreenTest {

    private class FakeRepositories(state: RepositoriesState, private val catalog: SourceCatalog? = null) : SourceRepositories {
        override val state = MutableStateFlow(state)
        val calls = mutableListOf<String>()

        override fun add(address: String) {
            calls += "add $address"
        }

        override fun refresh(id: RepositoryId) {
            calls += "refresh ${id.value}"
        }

        override fun cancelRefresh(id: RepositoryId) {
            calls += "cancel ${id.value}"
        }

        override fun answer(id: RepositoryId, question: RepositoryQuestion, allow: Boolean) {
            calls += "answer ${id.value} $allow"
        }

        override fun setEnabled(id: RepositoryId, enabled: Boolean) {
            calls += "enable ${id.value} $enabled"
        }

        override fun remove(id: RepositoryId) {
            calls += "remove ${id.value}"
            state.update { it.copy(repositories = it.repositories.filterNot { repository -> repository.id == id }) }
        }

        override fun open(id: RepositoryId?) {
            state.update { it.copy(opened = id?.let { opened -> OpenedCatalog(opened, 1, catalog) }) }
        }

        /** Held back until [applyChoices] while [holdChoices] is set. */
        override fun choose(change: (ContentChoices) -> ContentChoices) {
            choices += change
            if (!holdChoices) applyChoices()
        }

        var holdChoices = false
        private val choices = mutableListOf<(ContentChoices) -> ContentChoices>()

        fun applyChoices() = choices.forEach { change -> state.update { it.copy(choices = change(it.choices)) } }.also { choices.clear() }

        override fun dismissNotice() = state.update { it.copy(notice = null) }
    }

    private val published = CatalogRepository("One", "ONE", "key-1", "https://site.example", "https://chat.example", "https://icon.example")

    private val one = SourceRepository(
        id = RepositoryId("r1"),
        address = "https://one.example/index.pb",
        origin = "https://one.example",
        enabled = true,
        snapshot = 1,
        published = published,
        separateListUrl = "https://lists.example/list.pb",
        refreshedAt = Clock.System.now() - 3.hours,
        packageCount = 4,
        sourceCount = 5,
        failure = null,
    )

    private fun extension(name: String, vararg sources: CatalogSource, warning: ContentWarning = ContentWarning.Safe, library: String = "1.6") =
        CatalogPackage(name, "app.$name", "https://one.example/$name.apk", "", "", library, 1, "1.6.1", warning, sources.toList())

    private fun source(id: Long, name: String, language: String, mirrors: List<String> = emptyList(), message: String? = null) =
        CatalogSource(SourceId(id), name, language, "https://$name.example", mirrors, message)

    private val catalog = SourceCatalog(
        published,
        listOf(
            extension("Alpha", source(9_007_199_254_740_993, "alpha-en", "en", listOf("https://m1.example", "https://m2.example"), "Moved to a new site"), source(2, "alpha-ja", "ja")),
            extension("Future", source(3, "future", "en"), library = "1.7"),
            extension("Grown", source(4, "grown", "en"), warning = ContentWarning.Nsfw),
            extension("Nihongo", source(5, "nihongo", "ja")),
        ),
        one.separateListUrl,
    )

    private fun ui(repositories: SourceRepositories?, body: ComposeUiTest.() -> Unit) = runComposeUiTest {
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(darkTheme = false, repositories = repositories) } }
        body()
    }

    private fun ComposeUiTest.openRepositories() = onNodeWithContentDescription("Extension repositories").performClick()

    private fun ComposeUiTest.scrollTo(text: String) = onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true))

    /** Clicks the button labelled [text], wherever it is in the list. */
    private fun ComposeUiTest.click(text: String) {
        val button = hasText(text) and hasClickAction()
        onNode(hasScrollToNodeAction()).performScrollToNode(hasAnyDescendant(button) or button)
        onNode(button).performScrollTo().performClick()
    }

    private fun ComposeUiTest.assertShown(text: String) {
        scrollTo(text)
        onAllNodesWithText(text, substring = true).onFirst().assertIsDisplayed()
    }

    private fun ComposeUiTest.assertAbsent(text: String) = assertEquals(0, onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size, text)

    @Test
    fun platformsWithoutRepositoriesOfferNone() = ui(null) {
        onNodeWithContentDescription("Extension repositories").assertDoesNotExist()
    }

    @Test
    fun anAddressIsAddedFromTheDialog() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true))
        ui(repositories) {
            openRepositories()
            onNodeWithText("You haven't added a repository.").assertIsDisplayed()
            onNodeWithText("Add repository").performClick()
            onNodeWithText("Add").assertIsNotEnabled()
            onNode(hasSetTextAction()).performTextInput("https://one.example/index.pb")
            onNodeWithText("Add").performClick()
            assertEquals(listOf("add https://one.example/index.pb"), repositories.calls)
            repositories.state.update { it.copy(notice = "You already added this repository.") }
            onNodeWithText("You already added this repository.").assertIsDisplayed()
            onNodeWithText("Dismiss").performClick()
            assertAbsent("You already added")
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("Your library is empty").assertIsDisplayed()
        }
    }

    @Test
    fun originLastRefreshAndFailureAreShownTogether() {
        val failed = one.copy(failure = RepositoryFailure(RefreshProblem.Unreachable, Clock.System.now() - 5.minutes))
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(failed)))) {
            openRepositories()
            assertShown("From https://one.example")
            assertShown("Last refreshed: 3 hours ago · 4 extensions, 5 sources")
            assertShown("Last refresh failed: 5 minutes ago. Renkan couldn't reach the server, or the connection broke off. The last list is still available.")
        }
    }

    @Test
    fun eachRepositoryHasItsOwnActions() {
        val two = one.copy(id = RepositoryId("r2"), origin = "https://two.example", published = null, refreshedAt = null, refreshing = true)
        val off = one.copy(id = RepositoryId("r3"), origin = "https://off.example", enabled = false)
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one, two)))
        ui(repositories) {
            openRepositories()
            click("Refresh")
            click("Cancel refresh")
            assertEquals(1, onAllNodesWithText("Show extensions").fetchSemanticsNodes().size)
            repositories.state.update { it.copy(repositories = listOf(off)) }
            assertShown("Off. Renkan doesn't refresh it, list its extensions or use the ones installed from it.")
            assertAbsent("Show extensions")
            assertAbsent("Refresh")
            click("Turn on")
            assertEquals(listOf("refresh r1", "cancel r2", "enable r3 true"), repositories.calls)
        }
    }

    @Test
    fun removingAsksFirstAndSaysWhatStays() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            onNodeWithText("Show extensions").performClick()
            onNodeWithText("Remove").performClick()
            onNodeWithText("Extensions you installed from it can't be used any more", substring = true).assertIsDisplayed()
            assertEquals(emptyList(), repositories.calls)
            onNodeWithText("Remove repository").performClick()
            assertEquals(listOf("remove r1"), repositories.calls)
            onNodeWithText("You haven't added a repository.").assertIsDisplayed()
        }
    }

    @Test
    fun questionsNameWhatWouldBeAllowed() {
        val origin = RepositoryQuestion.ContactOrigin(OriginUse.PackageList, "https://lists.example")
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one.copy(question = origin))))
        ui(repositories) {
            openRepositories()
            assertShown("keeps its list of extensions on another server, https://lists.example.")
            click("Don't allow")
            click("Allow server")
            repositories.state.update { it.copy(repositories = listOf(one.copy(question = RepositoryQuestion.AcceptSigningKey("old-key", "new-key")))) }
            assertShown("Before: old-key\nNow: new-key")
            click("Accept new key")
            assertEquals(listOf("answer r1 false", "answer r1 true", "answer r1 true"), repositories.calls)
        }
    }

    @Test
    fun theCatalogShowsOnlyChosenContentAndEverythingKnownAboutASource() = ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)) {
        openRepositories()
        onNodeWithText("Show extensions").performClick()
        assertShown("Index: https://one.example/index.pb")
        assertShown("Extension list: https://lists.example/list.pb")
        assertShown("Signing key stated by the repository: key-1")
        assertShown("Showing 3 of 4 extensions. 1 hidden by your content choices.")
        assertShown("Notice for alpha-en: Moved to a new site")
        onNodeWithText("Show 2 sources").performClick()
        assertShown("Notice for alpha-en: Moved to a new site")
        assertShown("ID: 9007199254740993")
        assertShown("Mirrors: https://m1.example, https://m2.example")
        assertShown("Not supported: extension library 1.7")

        scrollTo("Adult content")
        onNodeWithText("Adult content").assertIsNotSelected().performClick().assertIsSelected()
        assertShown("Showing 4 of 4 extensions.")
        assertShown("Grown")
    }

    @Test
    fun choicesMadeBeforeTheFirstIsStoredAreAllKept() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            onNodeWithText("Show extensions").performClick()
            repositories.holdChoices = true
            scrollTo("Adult content")
            onNodeWithText("Adult content").performClick()
            onNodeWithText("Not stated").performClick()
            repositories.applyChoices()
            assertEquals(setOf(ContentKind.Nsfw, ContentKind.Unspecified), repositories.state.value.choices.content)
        }
    }

    @Test
    fun everySourceOfALargeExtensionCanBeShown() {
        val large = SourceCatalog(published, listOf(extension("Large", *Array(1_000) { source(it + 1L, "s${it + 1}", "en") })), null)
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), large)) {
            openRepositories()
            onNodeWithText("Show extensions").performClick()
            scrollTo("Show 1000 sources")
            onNodeWithText("Show 1000 sources").performClick()
            assertShown("Address: https://s1000.example")
        }
    }

    @Test
    fun noticesAreShownOverAnOpenCatalogToo() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            onNodeWithText("Show extensions").performClick()
            scrollTo("Nihongo")
            repositories.state.update { it.copy(notice = "Renkan couldn't update its repositories. Try again.") }
            // Wherever the list was scrolled to.
            onNodeWithText("Renkan couldn't update its repositories.", substring = true).assertIsDisplayed()
            onNodeWithText("Dismiss").performClick()
            assertAbsent("Renkan couldn't update")
        }
    }

    @Test
    fun chosenLanguagesHideOtherSources() = ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)) {
        openRepositories()
        onNodeWithText("Show extensions").performClick()
        scrollTo("Languages: all")
        onNodeWithText("Languages: all").performClick()
        onNodeWithText("ja").performClick()
        onNodeWithText("Done").performClick()
        assertShown("Showing 2 of 4 extensions. 1 hidden by your content choices. 1 hidden by your languages.")
        assertShown("Package: app.Alpha")
        scrollTo("Show 1 source")
        onAllNodesWithText("Show 1 source").onFirst().performClick()
        assertShown("Address: https://alpha-ja.example")
        assertAbsent("alpha-en")
        assertShown("Package: app.Nihongo")
    }

    @Test
    fun turningARepositoryOffWhileItsCatalogIsOpenHidesItsExtensions() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            onNodeWithText("Show extensions").performClick()
            assertShown("Alpha")
            repositories.state.update { it.copy(repositories = listOf(one.copy(enabled = false))) }
            waitForIdle()
            assertAbsent("Alpha")
            onNodeWithContentDescription("Back to repositories").performClick()
            onNodeWithText("Add repository").assertIsDisplayed()
        }
    }

    @Test
    fun anUnavailableLibraryExplainsItself() = ui(FakeRepositories(RepositoriesState(loaded = true, available = false))) {
        openRepositories()
        assertShown("Renkan can't open the library on this device, so repositories aren't available.")
        assertAbsent("Add repository")
    }

    @Test
    fun systemBackLeavesOneLevelAtATime() = runComposeUiTest {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        var back: (() -> Unit)? = null
        setContent {
            back = null
            RenkanApp(darkTheme = false, repositories = repositories, backHandler = { enabled, onBack -> if (enabled) back = onBack })
        }
        openRepositories()
        onNodeWithText("Show extensions").performClick()
        onNodeWithContentDescription("Back to repositories").assertIsDisplayed()
        runOnIdle { checkNotNull(back)() }
        onNodeWithText("Add repository").assertIsDisplayed()
        runOnIdle { checkNotNull(back)() }
        onNodeWithText("Your library is empty").assertIsDisplayed()
    }
}
