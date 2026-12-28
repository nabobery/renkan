package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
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
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.activation.ApprovalReason
import app.renkan.activation.ExtensionProblem
import app.renkan.activation.ExtensionQuestion
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionStep
import app.renkan.activation.Extensions
import app.renkan.activation.ExtensionsState
import app.renkan.activation.PackageApproval
import app.renkan.activation.Sha256
import app.renkan.activation.Standing
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentKind
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OpenedCatalog
import app.renkan.catalog.OriginUse
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.PackageHost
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
import kotlin.test.assertNotEquals
import kotlin.time.Duration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalTestApi::class)
class RepositoriesScreenTest {

    internal class FakeRepositories(
        state: RepositoriesState,
        private val catalog: SourceCatalog? = null,
        override val host: PackageHost = PackageHost.Android,
    ) : SourceRepositories {
        override val state = MutableStateFlow(state)
        val calls = mutableListOf<String>()
        val answers = mutableListOf<Pair<RepositoryId, RepositoryQuestion>>()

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
            answers += id to question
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

    private class FakeExtensions(initial: ExtensionsState) : Extensions {
        override val state = MutableStateFlow(initial)
        override fun install(repositoryId: RepositoryId, packageName: String) = error("Unexpected install")
        val answers = mutableListOf<Pair<ExtensionQuestion, Boolean>>()
        override fun answer(packageName: String, question: ExtensionQuestion, allow: Boolean) {
            answers += question to allow
        }
        override fun check(packageName: String) = error("Unexpected check")
        override fun cancel(packageName: String) = error("Unexpected cancellation")
        override fun remove(packageName: String) = error("Unexpected removal")
    }

    private val collapsed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")
    private val expanded = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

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

    private fun ui(repositories: SourceRepositories?, extensions: Extensions? = null, body: ComposeUiTest.() -> Unit) = runComposeUiTest {
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(darkTheme = false, repositories = repositories, extensions = extensions) } }
        body()
    }

    private fun ComposeUiTest.openRepositories() {
        onNodeWithText("Browse").performClick()
        onNodeWithText("Extension repositories").performClick()
    }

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
        onNodeWithText("Browse").assertDoesNotExist()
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
            onNodeWithContentDescription("Back to Browse").performClick()
            onNodeWithText("Extension repositories").assertIsDisplayed()
            onNodeWithText("Library").performClick()
            onNodeWithText("Your library is empty").assertIsDisplayed()
        }
    }

    @Test
    fun originLastRefreshAndFailureAreShownTogether() {
        val failed = one.copy(failure = RepositoryFailure(RefreshProblem.Unreachable, Clock.System.now() - 5.minutes))
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(failed)))) {
            openRepositories()
            assertShown("From https://one.example")
            assertShown("Last good list: 3 hours ago · 4 extensions, 5 sources")
            assertShown("Last refresh failed. Renkan couldn't reach the server, or the connection broke off. The last list is still available.")
            assertShown("Failed: 5 minutes ago")
        }
    }

    @Test
    fun aStandingFailureIsAnnouncedOnceWhileItsTimeKeepsTicking() = runComposeUiTest {
        val start = Instant.parse("2026-03-09T07:30:00Z")
        val clock = object : Clock {
            var time = start
            override fun now() = time
        }
        val unreachable = "Last refresh failed. Renkan couldn't reach the server, or the connection broke off. The last list is still available."
        var repository by mutableStateOf(one.copy(refreshedAt = start - 3.hours, failure = RepositoryFailure(RefreshProblem.Unreachable, start - 5.minutes)))
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(repository)))
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { Duration.ZERO }) {
                RepositoryCard(repository, repositories, onOpen = null, clock = clock)
            }
        }
        fun announcement() = onNode(polite).fetchSemanticsNode().let { it.id to it.config[SemanticsProperties.Text].joinToString() }
        val first = announcement()
        assertEquals(unreachable, first.second)
        onNodeWithText("Failed: 5 minutes ago").assertIsDisplayed()

        repeat(3) {
            clock.time += 1.minutes
            mainClock.advanceTimeBy(60_000)
        }
        onNodeWithText("Failed: 8 minutes ago").assertIsDisplayed()
        assertEquals(first, announcement())
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(1)

        repository = repository.copy(failure = RepositoryFailure(RefreshProblem.Unreachable, clock.time))
        onNodeWithText("Failed: Just now").assertIsDisplayed()
        val repeated = announcement()
        assertNotEquals(first.first, repeated.first)
        assertEquals(unreachable, repeated.second)

        repository = repository.copy(failure = RepositoryFailure(RefreshProblem.TimedOut, clock.time))
        assertEquals("Last refresh failed. The server took too long to answer. The last list is still available.", announcement().second)
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(1)
    }

    @Test
    fun aFailureBetweenMinuteTicksIsJustNowAndAFutureOneStaysAFutureDate() = runComposeUiTest {
        val start = Instant.parse("2026-03-09T07:30:00Z")
        val clock = object : Clock {
            var time = start
            override fun now() = time
        }
        var repository by mutableStateOf(one.copy(refreshedAt = start - 3.hours))
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(repository)))
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { Duration.ZERO }) {
                RepositoryCard(repository, repositories, onOpen = null, clock = clock)
            }
        }
        onNodeWithText("Last good list: 3 hours ago", substring = true).assertIsDisplayed()
        clock.time += 10.seconds
        repository = repository.copy(failure = RepositoryFailure(RefreshProblem.Unreachable, clock.time))
        onNodeWithText("Failed: Just now").assertIsDisplayed()
        clock.time += 10.seconds
        repository = repository.copy(refreshedAt = clock.time)
        onNodeWithText("Last good list: Just now", substring = true).assertIsDisplayed()
        repository = repository.copy(failure = RepositoryFailure(RefreshProblem.Unreachable, clock.time + 1.days))
        onNodeWithText("Failed: Future date · 2026-03-10").assertIsDisplayed()
    }

    @Test
    fun futureRefreshesShowTheLocalDate() = runComposeUiTest {
        val at = Instant.parse("2999-02-03T04:05:06Z")
        val failed = one.copy(refreshedAt = at, failure = RepositoryFailure(RefreshProblem.Unreachable, at))
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(failed)))
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { (-8).hours }) {
                RenkanApp(repositories = repositories)
            }
        }
        openRepositories()
        assertShown("Last good list: Future date · 2999-02-02 ·")
        assertShown("Failed: Future date · 2999-02-02")
    }

    @Test
    fun eachRepositoryHasItsOwnActions() {
        val two = one.copy(id = RepositoryId("r2"), origin = "https://two.example", published = null, refreshedAt = null, refreshing = true)
        val off = one.copy(id = RepositoryId("r3"), origin = "https://off.example", enabled = false)
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one, two)))
        ui(repositories) {
            openRepositories()
            onNode(heading and hasText("Enabled repositories")).assertIsDisplayed()
            click("Refresh")
            click("Cancel refresh")
            assertEquals(1, onAllNodesWithText("Show extensions").fetchSemanticsNodes().size)
            repositories.state.update { it.copy(repositories = listOf(off)) }
            onNode(heading and hasText("Disabled repositories")).assertIsDisplayed()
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
    fun theListHidesRefreshUntilTheServerQuestionIsAnswered() {
        val question = RepositoryQuestion.ContactOrigin(OriginUse.PackageList, "https://lists.example")
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one.copy(question = question))))
        ui(repositories) {
            openRepositories()
            onNode(hasText("Allow server") and hasClickAction()).performScrollTo().assertIsDisplayed()
            onNode(hasText("Don't allow") and hasClickAction()).performScrollTo().assertIsDisplayed()
            onNodeWithText("Refresh").assertDoesNotExist()
            click("Don't allow")
            assertEquals(listOf("answer r1 false"), repositories.calls)
            repositories.state.update { it.copy(repositories = listOf(one)) }
            click("Refresh")
            assertEquals(listOf("answer r1 false", "refresh r1"), repositories.calls)
        }
    }

    @Test
    fun theCatalogHidesRefreshWhileAcceptingANewKeyAndRetrying() {
        val question = RepositoryQuestion.AcceptSigningKey("key-1", "key-2")
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            repositories.state.update { it.copy(repositories = listOf(one.copy(question = question))) }
            onNode(hasText("Accept new key") and hasClickAction()).performScrollTo().assertIsDisplayed()
            onNode(hasText("Keep the last list") and hasClickAction()).performScrollTo().assertIsDisplayed()
            onNodeWithText("Refresh").assertDoesNotExist()
            click("Accept new key")
            assertEquals(listOf("answer r1 true"), repositories.calls)
            repositories.state.update { it.copy(repositories = listOf(one.copy(refreshing = true))) }
            onNode(hasText("Cancel refresh") and hasClickAction()).performScrollTo().assertIsDisplayed()
            onNodeWithText("Refresh").assertDoesNotExist()
            repositories.state.update { it.copy(repositories = listOf(one)) }
            click("Refresh")
            assertEquals(listOf("answer r1 true", "refresh r1"), repositories.calls)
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
        click("Repository details")
        assertShown("Index: https://one.example/index.pb")
        assertShown("Extension list: https://lists.example/list.pb")
        assertShown("Signing key stated by the repository: key-1")
        click("Hide details")
        assertShown("Showing 3 of 4 extensions. 1 hidden by your content choices.")
        assertShown("Notice for alpha-en: Moved to a new site")
        click("Show 2 sources")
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
        onNode(polite and hasText("Renkan can't open the library", substring = true)).assertDoesNotExist()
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
        onNodeWithText("Extension repositories").assertIsDisplayed()
        runOnIdle { checkNotNull(back)() }
        onNodeWithText("Your library is empty").assertIsDisplayed()
    }

    @Test
    fun loadingRepositoriesDoesNotClaimTheListIsEmpty() = ui(FakeRepositories(RepositoriesState())) {
        openRepositories()
        assertAbsent("You haven't added a repository.")
        assertAbsent("Add repository")
        assertShown("Loading repositories…")
    }

    @Test
    fun aFailedRefreshKeepsTheLastListAvailableDuringRetry() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            click("Refresh")
            val failed = one.copy(failure = RepositoryFailure(RefreshProblem.TimedOut, Clock.System.now() - 5.minutes))
            repositories.state.update { it.copy(repositories = listOf(failed)) }
            assertShown("The server took too long to answer. The last list is still available.")
            onNode(polite and hasText("Last refresh failed", substring = true)).assertIsDisplayed()
            assertShown("Package: app.Alpha")
            repositories.state.update { it.copy(repositories = listOf(failed.copy(refreshing = true))) }
            assertShown("Refreshing…")
            assertShown("Last refresh failed")
            assertShown("Package: app.Alpha")
        }
    }

    @Test
    fun aNewOriginReplacesTheQuestionAndTurningOffEndsApproval() {
        val first = RepositoryQuestion.ContactOrigin(OriginUse.Redirect, "https://first.example")
        val next: RepositoryQuestion = RepositoryQuestion.ContactOrigin(OriginUse.PackageList, "https://second.example:9443")
        val asked = one.copy(question = first, failure = RepositoryFailure(RefreshProblem.NeedsApproval, Clock.System.now()))
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(asked)))
        ui(repositories) {
            openRepositories()
            assertShown("https://one.example sends Renkan to another server, https://first.example.")
            repositories.state.update { it.copy(repositories = listOf(asked.copy(question = next))) }
            assertShown("https://one.example keeps its list of extensions on another server, https://second.example:9443.")
            assertAbsent("first.example")
            assertAbsent("Refresh to see the question again")
            click("Allow server")
            assertEquals(one.id to next, repositories.answers.single())
            repositories.state.update { it.copy(repositories = listOf(asked.copy(enabled = false))) }
            assertShown("Turn on")
            assertAbsent("Allow server")
            assertAbsent("Don't allow")
            assertAbsent("Show extensions")
            assertAbsent("Refresh to see the question again")
        }
    }

    @Test
    fun cancelKeepsTheRepositoryAndConfirmationRemovesOnlyItsId() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)))
        ui(repositories) {
            openRepositories()
            click("Remove")
            onNodeWithText("Renkan forgets https://one.example", substring = true).assertIsDisplayed()
            onNodeWithText("Cancel").performClick()
            assertEquals(emptyList(), repositories.calls)
            click("Remove")
            val other = one.copy(id = RepositoryId("other"), origin = "https://other.example", address = "https://other.example/index.pb")
            repositories.state.update { it.copy(repositories = listOf(other, one)) }
            onNodeWithText("Remove repository").performClick()
            assertEquals(listOf("remove r1"), repositories.calls)
            assertShown("From https://other.example")
        }
    }

    @Test
    fun onlyTheHostsArtifactIsGroupedUnderExtensions() {
        val apk = extension("Phone", source(1, "phone", "en"))
        val jar = extension("Computer", source(2, "computer", "en")).copy(apkUrl = "", jarUrl = "https://one.example/a.jar")
        for ((host, supported, unsupported) in listOf(
            Triple(PackageHost.Android, apk, jar),
            Triple(PackageHost.Desktop, jar, apk),
        )) {
            val list = catalog.copy(packages = listOf(unsupported, supported))
            val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), list, host)
            ui(repositories) {
                openRepositories()
                click("Show extensions")
                scrollTo("Unsupported extensions")
                val rows = listOf("Extensions", supported.name, "Unsupported extensions", unsupported.name)
                val positions = rows.map { onNode(heading and hasText(it)).fetchSemanticsNode().positionInRoot.y }
                assertEquals(positions.sorted(), positions, host.name)
            }
        }
    }

    @Test
    fun refreshingTheListingHidesThePendingConsentBeforeExtensionStateCatchesUp() = withCatalogActions { repositories ->
        repositories.state.update { state ->
            val refreshed = checkNotNull(state.opened).copy(snapshot = 2)
            state.copy(repositories = listOf(one.copy(snapshot = 2)), opened = refreshed)
        }
        assertShown("Package: app.Pending")
        assertAbsent("Approve and try")
    }

    @Test
    fun unsupportedListingsKeepAllReasonsAndSourceDetails() {
        val unsupported = extension("Future", source(0, "reserved", "en"), library = "1.7").copy(apkUrl = "")
        val list = catalog.copy(packages = listOf(unsupported))
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), list)) {
            openRepositories()
            click("Show extensions")
            assertShown("Showing 1 of 1 extension.")
            assertShown("Not supported: extension library 1.7; no Android package; reserved source ID 0")
            onNode(polite and hasText("Not supported:", substring = true)).assertDoesNotExist()
            click("Show 1 source")
            assertShown("ID: 0")
            assertShown("Unsupported extensions")
            onNode(heading and hasText("Unsupported extensions")).assertIsDisplayed()
        }
    }

    @Test
    fun unknownWarningsNeedTheirOwnChoiceAndKeepTheirCode() {
        val list = catalog.copy(packages = listOf(
            extension("Unknown", source(Long.MIN_VALUE, "unknown", "en"), warning = ContentWarning.Unrecognized(77)),
            extension("Unspecified", source(2, "omitted", "en"), warning = ContentWarning.Unspecified),
        ))
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), list)) {
            openRepositories()
            click("Show extensions")
            assertShown("Showing 0 of 2 extensions. 2 hidden by your content choices.")
            click("Unknown warning")
            assertShown("Showing 1 of 2 extensions. 1 hidden by your content choices.")
            assertShown("Package: app.Unknown")
            assertShown("Content: Unknown warning")
            assertShown("Not supported: unknown content warning 77")
            click("Show 1 source")
            assertShown("ID: -9223372036854775808")
            click("Unknown warning")
            assertShown("Showing 0 of 2 extensions.")
        }
    }

    @Test
    fun aLanguageChangeWhileLoadingAppliesToTheNewSnapshot() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            assertShown("Package: app.Alpha")
            repositories.state.update { it.copy(repositories = listOf(one.copy(snapshot = 2))) }
            assertShown("Loading extensions…")
            assertAbsent("Showing 0")
            assertAbsent("Package: app.Alpha")
            repositories.state.update { it.copy(opened = OpenedCatalog(RepositoryId("elsewhere"), 2, catalog)) }
            assertShown("Loading extensions…")
            assertAbsent("Package: app.Alpha")
            repositories.choose { it.copy(languages = setOf("ja")) }
            repositories.state.update { it.copy(opened = OpenedCatalog(one.id, 2, catalog)) }
            assertShown("Languages: ja")
            assertShown("Showing 2 of 4 extensions. 1 hidden by your content choices. 1 hidden by your languages.")
            assertShown("Package: app.Nihongo")
            assertAbsent("Loading extensions…")
        }
    }

    @Test
    fun aLanguageChosenDuringRefreshCanBeClearedEvenWhenItDisappears() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one.copy(refreshing = true))), catalog)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            click("Languages: all")
            onNodeWithText("ja").performClick().assertIsSelected()
            val english = catalog.copy(packages = listOf(extension("English", source(1, "english", "en"))))
            repositories.state.update {
                it.copy(repositories = listOf(one.copy(snapshot = 2, packageCount = 1, sourceCount = 1)), opened = OpenedCatalog(one.id, 2, english))
            }
            onNodeWithText("ja").assertIsSelected()
            onNodeWithText("Done").performClick()
            assertShown("Showing 0 of 1 extension. 1 hidden by your languages.")
            click("Languages: ja")
            onNodeWithText("All languages").performClick()
            onNodeWithText("Done").performClick()
            assertShown("Package: app.English")
        }
    }

    @Test
    fun removingAnOpenRepositoryClosesItsCatalogEvenIfAnotherHasTheSameName() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            click("Show 2 sources")
            assertShown("ID: 9007199254740993")
            val other = one.copy(id = RepositoryId("other"), origin = "https://other.example", address = "https://other.example/index.pb")
            repositories.state.update { it.copy(repositories = listOf(other)) }
            onNodeWithContentDescription("Back to Browse").assertIsDisplayed()
            assertShown("From https://other.example")
            onNodeWithContentDescription("Back to repositories").assertDoesNotExist()
            assertEquals(null, repositories.state.value.opened)
        }
    }

    @Test
    fun toolbarBackLeavesOneLevelEvenWithSourcesExpanded() = ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)) {
        openRepositories()
        click("Show extensions")
        click("Show 2 sources")
        onNodeWithContentDescription("Back to repositories").performClick()
        onNodeWithText("Add repository").assertIsDisplayed()
        onNodeWithContentDescription("Back to Browse").performClick()
        onNodeWithText("Extension repositories").assertIsDisplayed()
        onNodeWithText("Library").performClick()
        onNodeWithText("Your library is empty").assertIsDisplayed()
    }

    @Test
    fun anUnavailableLibraryExplainsWhyTheOpenCatalogIsGone() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            assertShown("Package: app.Alpha")
            repositories.state.update { it.copy(available = false) }
            assertShown("Renkan can't open the library on this device, so repositories aren't available.")
            assertAbsent("Package: app.Alpha")
            assertAbsent("Refresh")
        }
    }

    @Test
    fun extensionStatusMessagesAreQuietInBothLists() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, available = false))
        ui(repositories, extensions) {
            val unavailable = "Renkan can't check the extensions on this device"
            openRepositories()
            assertShown(unavailable)
            onNode(polite and hasText(unavailable, substring = true)).assertDoesNotExist()
            click("Show extensions")
            assertShown(unavailable)
            onNode(polite and hasText(unavailable, substring = true)).assertDoesNotExist()
        }
    }

    @Test
    fun aDisabledRepositoryKeepsTheApprovalFailureWithoutSuggestingRefresh() {
        val failure = RepositoryFailure(RefreshProblem.NeedsApproval, Clock.System.now() - 5.minutes)
        val off = one.copy(enabled = false, failure = failure)
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(off)))) {
            openRepositories()
            onNode(polite and hasText("Last refresh failed. It needed your approval.")).assertIsDisplayed()
            assertShown("Failed: 5 minutes ago")
            assertAbsent("Refresh to see the question again")
            assertAbsent("The last list is still available")
        }
    }

    @Test
    fun theLastListStaysWhileApprovalIsPendingAndAfterDeclining() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val question = RepositoryQuestion.AcceptSigningKey("key-1", "key-2")
        val failure = RepositoryFailure(RefreshProblem.NeedsApproval, Clock.System.now() - 5.minutes)
        ui(repositories) {
            openRepositories()
            click("Show extensions")
            assertShown("Package: app.Alpha")
            repositories.state.update { it.copy(repositories = listOf(one.copy(failure = failure, question = question))) }
            assertShown("Before: key-1")
            onNode(polite and hasText("Now: key-2", substring = true)).assertIsDisplayed()
            assertAbsent("Refresh to see the question again")
            assertShown("Package: app.Alpha")
            click("Keep the last list")
            assertEquals(listOf("answer r1 false"), repositories.calls)
            repositories.state.update { it.copy(repositories = listOf(one.copy(failure = failure))) }
            assertShown("It needed your approval. Refresh to see the question again. The last list is still available.")
            assertAbsent("Accept new key")
            assertShown("Package: app.Alpha")
        }
    }

    private val active = PackageApproval(one.id, "app.Nihongo", Sha256("ab".repeat(32)), 1, Sha256("cd".repeat(32)), PackageFormat.Apk)
    private val installed = ExtensionStatus(active.packageName, active = active)

    private fun ComposeUiTest.assertOnlyAnnouncement(text: String) {
        assertShown(text)
        onNode(polite and hasText(text, substring = true)).assertIsDisplayed()
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(1)
    }

    @Test
    fun onlyPackagesInTheFilteredCatalogCanAnnounceProblems() {
        val state = RepositoriesState(loaded = true, repositories = listOf(one), choices = ContentChoices(languages = setOf("en")))
        val repositories = FakeRepositories(state, catalog)
        val shown = ExtensionStatus("app.Future", problem = ExtensionProblem.NotSaved)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(shown)))
        ui(repositories, extensions) {
            openRepositories()
            click("Show extensions")
            for (name in listOf("app.Nihongo", "app.Grown", "app.Elsewhere")) {
                val hidden = ExtensionStatus(name, problem = ExtensionProblem.NotOffered)
                extensions.state.update { it.copy(extensions = listOf(hidden, shown)) }
                assertOnlyAnnouncement("Renkan couldn't save that change.")
            }
        }
    }

    @Test
    fun suppressedCatalogQuestionsDoNotTakeTheAnnouncement() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val question = ExtensionQuestion.ContactOrigin(one.id, "One", OriginUse.Package, "https://files.example", one.snapshot)
        val problem = installed.copy(problem = ExtensionProblem.NotSaved)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(problem)))
        ui(repositories, extensions) {
            openRepositories()
            click("Show extensions")
            for (stale in listOf(question.copy(snapshot = 0), question.copy(repositoryId = RepositoryId("other")))) {
                val asked = ExtensionStatus("app.Alpha", question = stale)
                extensions.state.update { it.copy(extensions = listOf(asked, problem)) }
                assertOnlyAnnouncement("Renkan couldn't save that change.")
                extensions.state.update { it.copy(extensions = listOf(asked.copy(problem = ExtensionProblem.NotOffered), problem)) }
                assertOnlyAnnouncement("The repository changed meanwhile.")
            }
        }
    }

    @Test
    fun theCatalogAnnouncesStandingFailuresUnlessTheCardHasAHigherPriorityMessage() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val extensions = FakeExtensions(ExtensionsState(loaded = true))
        ui(repositories, extensions) {
            openRepositories()
            click("Show extensions")
            fun show(status: ExtensionStatus) = extensions.state.update { it.copy(extensions = listOf(status)) }
            show(installed.copy(standing = Standing.TurnedOff))
            assertShown("Its repository is turned off")
            onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(0)
            val damaged = installed.copy(standing = Standing.Damaged)
            show(damaged)
            assertOnlyAnnouncement("Its file is damaged or missing")
            show(installed.copy(standing = Standing.Unreadable))
            assertOnlyAnnouncement("Renkan couldn't read its file when it started")
            show(installed.copy(standing = Standing.Revoked))
            assertOnlyAnnouncement("Its repository was removed")
            val failed = damaged.copy(problem = ExtensionProblem.NotSaved)
            show(failed)
            assertOnlyAnnouncement("Renkan couldn't save that change.")
            val asked = failed.copy(question = ExtensionQuestion.ContactOrigin(one.id, "One", OriginUse.Package, "https://files.example", one.snapshot))
            show(asked)
            assertOnlyAnnouncement("One keeps its extensions on another server")
            show(asked.copy(step = ExtensionStep.Downloading))
            assertOnlyAnnouncement("Downloading and checking…")
        }
    }

    @Test
    fun aMessageOnALaterExtensionTakesTheAnnouncementFromAnEarlierStandingFailure() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true))
        val revoked = ExtensionStatus("app.One", active = active.copy(packageName = "app.One"), standing = Standing.Revoked)
        val failed = ExtensionStatus("app.Two", problem = ExtensionProblem.NotSaved)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(revoked, failed)))
        ui(repositories, extensions) {
            openRepositories()
            assertShown("Its repository was removed")
            assertOnlyAnnouncement("Renkan couldn't save that change.")
        }
    }

    @Test
    fun yourExtensionsAnnouncesOnlyTheFirstProblemAndYieldsToANotice() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true))
        val first = ExtensionStatus("app.One", problem = ExtensionProblem.NotSaved)
        val second = ExtensionStatus("app.Two", problem = ExtensionProblem.NotOffered)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(first)))
        ui(repositories, extensions) {
            openRepositories()
            assertOnlyAnnouncement("Renkan couldn't save that change.")
            extensions.state.update { it.copy(extensions = listOf(first, second)) }
            assertShown("The repository changed meanwhile.")
            assertOnlyAnnouncement("Renkan couldn't save that change.")
            repositories.state.update { it.copy(notice = "Check the repository address.") }
            onNode(polite and hasText("Check the repository address.")).assertIsDisplayed()
            onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(1)
            repositories.dismissNotice()
            extensions.state.update { it.copy(extensions = listOf(second, first)) }
            assertOnlyAnnouncement("The repository changed meanwhile.")
        }
    }

    @Test
    fun turningOffARepositoryKeepsTheInstalledCardBeforeExtensionStatusUpdates() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(installed)))
        ui(repositories, extensions) {
            openRepositories()
            assertShown("Installed: version code 1")
            assertShown("Remove extension")
            click("Turn off")
            assertEquals(listOf("enable r1 false"), repositories.calls)
            repositories.state.update { it.copy(repositories = listOf(one.copy(enabled = false))) }
            assertShown("Turn on")
            assertShown("Installed: version code 1")
            assertShown("Remove extension")

            val off = installed.copy(standing = Standing.TurnedOff)
            extensions.state.value = ExtensionsState(loaded = true, extensions = listOf(off))
            assertShown("Its repository is turned off")
            assertShown("Remove extension")
            assertAbsent("Check now")
        }
    }

    @Test
    fun removingARepositoryKeepsTheExtensionRemovalDialogOpen() {
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(installed)))
        ui(repositories, extensions) {
            openRepositories()
            click("Remove extension")
            onNodeWithText("Remove this extension?").assertIsDisplayed()
            repositories.remove(one.id)
            onNodeWithText("Remove this extension?").assertIsDisplayed()
            onNodeWithText("Cancel").performClick()
            val revoked = installed.copy(active = active.copy(repositoryId = null), standing = Standing.Revoked)
            extensions.state.value = ExtensionsState(loaded = true, extensions = listOf(revoked))
            assertShown("Its repository was removed")
            assertShown("Remove extension")
            assertAbsent("Check now")
        }
    }

    @Test
    fun disablingTheOpenRepositoryHidesInstallAndCheckImmediately() = withCatalogActions { repositories ->
        repositories.state.update { it.copy(repositories = listOf(one.copy(enabled = false))) }
        assertShown("Turn on")
        assertAbsent("Install")
        assertAbsent("Check now")
        assertAbsent("Approve and try")
    }

    @Test
    fun removingTheOpenRepositoryHidesInstallAndCheckImmediately() = withCatalogActions { repositories ->
        repositories.remove(one.id)
        assertAbsent("Install")
        assertAbsent("Check now")
        assertAbsent("Approve and try")
    }

    private fun withCatalogActions(body: ComposeUiTest.(FakeRepositories) -> Unit) = runComposeUiTest {
        val pending = extension("Pending", source(6, "pending", "ja"))
        val list = catalog.copy(packages = catalog.packages + pending)
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), list)
        val question = ExtensionQuestion.Approve(
            one.id, published.name, pending, active.copy(packageName = pending.packageName), listOf(ApprovalReason.NotYetApproved), 1, ContentWarning.Safe, null,
        )
        val asked = ExtensionStatus(pending.packageName, question = question)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(installed, asked)))
        repositories.open(one.id)
        setContent {
            RenkanTheme(darkTheme = false) {
                RepositoryCatalogScreen(one.id, repositories, onBack = {}, extensions = extensions)
            }
        }
        scrollTo("Install")
        onNodeWithText("Install").performScrollTo().assertIsDisplayed()
        assertShown("Check now")
        assertShown("Approve and try")
        body(repositories)
    }

    @Test
    fun repositoryDetailsExposeTheirStateAndMeetTheMinimumHeight() = ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)))) {
        openRepositories()
        onNode(collapsed and hasText("Repository details")).assertHeightIsAtLeast(48.dp).performClick()
        onNode(expanded and hasText("Hide details")).performClick()
        onNode(collapsed and hasText("Repository details")).assertIsDisplayed()
    }

    @Test
    fun sourceDisclosureWorksWithEnterAndExposesItsState() {
        val list = catalog.copy(packages = catalog.packages.takeLast(1))
        ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), list)) {
            openRepositories()
            click("Show extensions")
            scrollTo("Show 1 source")
            onNode(collapsed and hasText("Show 1 source")).performScrollTo().assertHeightIsAtLeast(48.dp)
                .requestFocus().performKeyInput { pressKey(Key.Enter) }
            assertShown("ID: 5")
            onNode(expanded and hasText("Hide sources")).performScrollTo().performClick()
            onNode(collapsed and hasText("Show 1 source")).assertIsDisplayed()
        }
    }

    @Test
    fun contentAndLanguageChoicesMeetTheMinimumHeight() = ui(FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)) {
        openRepositories()
        click("Show extensions")
        for (label in listOf("Not stated", "Some adult content", "Adult content", "Unknown warning")) {
            scrollTo(label)
            onNodeWithText(label).performScrollTo().assertHeightIsAtLeast(48.dp)
        }
        click("Languages: all")
        for (label in listOf("All languages", "en", "ja")) {
            onNodeWithText(label).assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun consentAndCancellationAreReachableAtLargeTextSize() = runComposeUiTest {
        val pending = catalog.packages.last()
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(one)), catalog)
        val question = ExtensionQuestion.Approve(one.id, published.name, pending, active, listOf(ApprovalReason.NotYetApproved), 1, ContentWarning.Safe, null)
        val asked = ExtensionStatus(pending.packageName, question = question)
        val extensions = FakeExtensions(ExtensionsState(loaded = true, extensions = listOf(asked)))
        repositories.open(one.id)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                RenkanTheme(darkTheme = true) {
                    RepositoryCatalogScreen(one.id, repositories, onBack = {}, modifier = Modifier.size(360.dp, 640.dp), extensions = extensions)
                }
            }
        }
        assertShown("Signing key: ${active.signer}")
        assertShown("Package format: APK")
        onAllNodes(polite).assertCountEquals(1)
        for (label in listOf("Cancel", "Approve and try")) {
            scrollTo(label)
            onNodeWithText(label).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                .requestFocus().performKeyInput { pressKey(Key.Enter) }
        }
        assertEquals(listOf<Pair<ExtensionQuestion, Boolean>>(question to false, question to true), extensions.answers)
    }

    @Test
    fun longNamesAndDetailsAreReachableWithLargeTextAndAKeyboard() = runComposeUiTest {
        val longName = "Long repository name ".repeat(8).trim()
        val key = "abcdef0123456789".repeat(8)
        val entry = one.copy(published = published.copy(name = longName, signingKey = key), packageCount = 1, sourceCount = 1)
        val repositories = FakeRepositories(RepositoriesState(loaded = true, repositories = listOf(entry)), catalog.copy(packages = catalog.packages.takeLast(1)))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(darkTheme = true, repositories = repositories) }
            }
        }
        openRepositories()
        assertShown(longName)
        assertShown("1 extension, 1 source")
        click("Show extensions")
        scrollTo("Repository details")
        onNodeWithText("Repository details").performScrollTo().assertHeightIsAtLeast(48.dp).requestFocus().performKeyInput { pressKey(Key.Enter) }
        assertShown("Signing key stated by the repository: $key")
        click("Hide details")
        click("Show 1 source")
        assertShown("Address: https://nihongo.example")
        click("Remove")
        onNodeWithText("Cancel").performClick()
        assertEquals(emptyList(), repositories.calls)
    }
}
