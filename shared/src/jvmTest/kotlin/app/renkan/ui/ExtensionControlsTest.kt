package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.activation.ApprovalReason
import app.renkan.activation.ExtensionProblem
import app.renkan.activation.ExtensionQuestion
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionStep
import app.renkan.activation.Extensions
import app.renkan.activation.ExtensionsState
import app.renkan.activation.ModuleAnswer
import app.renkan.activation.ModuleGap
import app.renkan.activation.PackageApproval
import app.renkan.activation.ProvidedSource
import app.renkan.activation.RuntimeModule
import app.renkan.activation.RuntimeOffer
import app.renkan.activation.RuntimePackage
import app.renkan.activation.RuntimeStatus
import app.renkan.activation.Sha256
import app.renkan.activation.SourceDifference
import app.renkan.activation.Standing
import app.renkan.activation.TrialOutcome
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OpenedCatalog
import app.renkan.catalog.OriginUse
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryQuestion
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.catalog.SourceRepositories
import app.renkan.catalog.SourceRepository
import app.renkan.library.storage.RepositoryId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalTestApi::class)
class ExtensionControlsTest {

    private val id = RepositoryId("r1")
    private val published = CatalogRepository("One", "ONE", "key-1", "https://site.example", null, "")

    private fun listed(name: String, code: Long = 21, library: String = "1.6") = CatalogPackage(
        name, "app.$name", "https://one.example/$name.apk", "", "", library, code, "1.6.$code", ContentWarning.Safe,
        listOf(CatalogSource(SourceId(code), name, "en", "", emptyList(), null)),
    )

    private inner class Repositories(vararg packages: CatalogPackage) : SourceRepositories {
        private val one = SourceRepository(id, "https://one.example/index.pb", "https://one.example", true, 1, published, null, Clock.System.now(), 1, 1, null)
        private val catalog = SourceCatalog(published, packages.toList(), null)
        override val state = MutableStateFlow(RepositoriesState(loaded = true, repositories = listOf(one)))

        override fun open(id: RepositoryId?) {
            state.value = state.value.copy(opened = id?.let { OpenedCatalog(it, 1, catalog) })
        }

        override fun add(address: String) = Unit
        override fun refresh(id: RepositoryId) = Unit
        override fun cancelRefresh(id: RepositoryId) = Unit
        override fun answer(id: RepositoryId, question: RepositoryQuestion, allow: Boolean) = Unit
        override fun setEnabled(id: RepositoryId, enabled: Boolean) = Unit
        override fun remove(id: RepositoryId) = Unit
        override fun choose(change: (ContentChoices) -> ContentChoices) = Unit
        override fun dismissNotice() = Unit
    }

    private class FakeExtensions : Extensions {
        override val state = MutableStateFlow(ExtensionsState(loaded = true))
        val calls = mutableListOf<String>()

        fun show(vararg statuses: ExtensionStatus) {
            state.value = ExtensionsState(loaded = true, extensions = statuses.toList())
        }

        override fun install(repositoryId: RepositoryId, packageName: String) {
            calls += "install ${repositoryId.value} $packageName"
        }

        override fun answer(packageName: String, question: ExtensionQuestion, allow: Boolean) {
            calls += "answer $packageName $allow"
        }

        override fun check(packageName: String) {
            calls += "check $packageName"
        }

        override fun cancel(packageName: String) {
            calls += "cancel $packageName"
        }

        override fun remove(packageName: String) {
            calls += "remove $packageName"
        }
    }

    private val extensions = FakeExtensions()

    private fun version(code: Long) = PackageApproval(id, "app.Alpha", Sha256("ab".repeat(32)), code, Sha256("cd".repeat(32)))

    private fun catalogOf(vararg packages: CatalogPackage, body: ComposeUiTest.() -> Unit) = catalogOf(Repositories(*packages), body)

    private fun catalogOf(repositories: Repositories, body: ComposeUiTest.() -> Unit) = runComposeUiTest {
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(darkTheme = false, repositories = repositories, extensions = extensions) } }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Extension repositories").performClick()
        click("Show extensions")
        body()
    }

    private fun ComposeUiTest.click(text: String) {
        val button = hasText(text) and hasClickAction()
        onNode(hasScrollToNodeAction()).performScrollToNode(hasAnyDescendant(button) or button)
        onNode(button).performScrollTo().performClick()
    }

    private fun ComposeUiTest.assertShown(text: String) = onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()

    private fun ComposeUiTest.assertAbsent(text: String) = assertEquals(0, onAllNodesWithText(text).fetchSemanticsNodes().size, text)

    @Test
    fun onlyWhatCanBeInstalledOrUpdatedOffersIt() {
        catalogOf(listed("Alpha")) {
            click("Install")
            extensions.show(ExtensionStatus("app.Alpha", active = version(20)))
            click("Update")
            assertShown("Installed: version code 20")
            extensions.show(ExtensionStatus("app.Alpha", active = version(21)))
            waitForIdle()
            assertAbsent("Update")
            assertAbsent("Install")
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), standing = Standing.Damaged))
            assertShown("Its file is damaged or missing")
            click("Install again")
            // An older version than the damaged one would be refused.
            extensions.show(ExtensionStatus("app.Alpha", active = version(22), standing = Standing.Damaged))
            assertShown("lists only an older version. To use that one, remove this extension first")
            assertAbsent("Install again")
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), standing = Standing.Unreadable))
            assertShown("Restart Renkan, or install it again")
            assertAbsent("Check now")
            click("Install again")
            assertEquals(List(4) { "install r1 app.Alpha" }, extensions.calls)
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), problem = ExtensionProblem.NotRead("app.Alpha")))
            assertShown("couldn't read the extension's file")
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), problem = ExtensionProblem.NotRead(RuntimePackage.NAME)))
            assertShown("couldn't read the file of the Keiyoushi Runtime")
        }
        catalogOf(listed("Alpha", library = "1.7")) {
            extensions.show()
            waitForIdle()
            assertAbsent("Install")
        }
    }

    @Test
    fun nothingIsOfferedUntilTheExtensionsWereChecked() = catalogOf(listed("Alpha")) {
        extensions.state.value = ExtensionsState()
        assertShown("Checking the extensions on this device…")
        assertAbsent("Install")
        extensions.state.value = ExtensionsState(loaded = true, available = false)
        assertShown("Renkan can't check the extensions on this device")
        assertAbsent("Install")
        extensions.show()
        click("Install")
        assertAbsent("Checking the extensions on this device…")
    }

    @Test
    fun approvalNamesTheVersionItsSignerAndWhyItIsAsked() = catalogOf(listed("Alpha")) {
        val question = ExtensionQuestion.Approve(id, "One", listed("Alpha"), version(21), listOf(ApprovalReason.NotYetApproved, ApprovalReason.SameVersionRebuilt(21)))
        extensions.show(ExtensionStatus("app.Alpha", active = version(20), question = question))
        assertShown("Approve Alpha 1.6.21 from One?")
        assertShown("You haven't approved this extension from this repository yet.\nIts file differs from the one you have")
        assertShown("can't reach your library, files or network")
        assertShown("Signing key: ${"ab".repeat(32)}")
        assertAbsent("Update")
        click("Don't allow")
        click("Approve and try")
        extensions.show(ExtensionStatus("app.Alpha", question = ExtensionQuestion.ContactOrigin(id, "One", OriginUse.Package, "https://files.example")))
        assertShown("One keeps its extensions on another server, https://files.example.")
        click("Allow server")
        assertEquals(listOf("answer app.Alpha false", "answer app.Alpha true", "answer app.Alpha true"), extensions.calls)
    }

    @Test
    fun aTrialCanBeStoppedAndItsFailureSaysTheInstalledVersionStays() = catalogOf(listed("Alpha")) {
        extensions.show(ExtensionStatus("app.Alpha", active = version(20), step = ExtensionStep.Trying))
        assertShown("Trying the extension…")
        click("Cancel installation")
        extensions.show(ExtensionStatus("app.Alpha", active = version(20), problem = ExtensionProblem.TrialFailed(21, TrialOutcome.Incompatible("some.Library"))))
        assertShown("Version code 21 wasn't installed. It isn't compatible with this version of Renkan, which doesn't provide everything it needs: some.Library")
        assertShown("Installed: version code 20")
        click("Dismiss")
        assertEquals(listOf("cancel app.Alpha", "cancel app.Alpha"), extensions.calls)
    }

    @Test
    fun aFailedCheckSaysTheVersionStaysInstalled() = catalogOf(listed("Alpha")) {
        extensions.show(ExtensionStatus("app.Alpha", active = version(21)))
        click("Check now")
        extensions.show(ExtensionStatus("app.Alpha", active = version(21), step = ExtensionStep.Checking))
        assertShown("Checking the extension…")
        click("Stop checking")
        assertEquals(listOf("check app.Alpha", "cancel app.Alpha"), extensions.calls)
        val differences = listOf(SourceDifference.NotProvided(SourceId(1)), SourceDifference.NotListed(SourceId(2)), SourceDifference.NotListed(SourceId(3)))
        extensions.show(ExtensionStatus("app.Alpha", active = version(21), problem = ExtensionProblem.SourcesDiffer(21, differences)))
        assertShown("Version code 21 stays installed, but failed the check. Its sources aren't the ones the repository lists: 1 source missing, 2 sources not listed.")
        extensions.show(ExtensionStatus("app.Alpha", active = version(20), problem = ExtensionProblem.TrialFailed(21, TrialOutcome.RuntimeFailed(TrialOutcome.TimedOut))))
        assertShown("Version code 21 wasn't installed. The Keiyoushi Runtime it uses failed first. It didn't respond in time.")
        for (standing in listOf(Standing.Damaged, Standing.Revoked)) {
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), standing = standing, problem = ExtensionProblem.TrialFailed(21, TrialOutcome.Died)))
            assertShown("Version code 21 wasn't installed. It ended unexpectedly.")
        }
        extensions.show(ExtensionStatus("app.Alpha", active = version(21), standing = Standing.TurnedOff))
        waitForIdle()
        assertAbsent("Check now")
    }

    @Test
    fun onlySourcesInTheChosenLanguagesAreNamed() {
        val sources = listOf("en", "es", "all", "de", "fr", "it", "").mapIndexed { index, language -> ProvidedSource(SourceId(index.toLong()), "Alpha", language) }
        val repositories = Repositories(listed("Alpha"))
        catalogOf(repositories) {
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), sources = sources))
            assertShown("Sources: Alpha (en), Alpha (es), Alpha (all), Alpha (de), Alpha (fr) and 2 more")
            repositories.state.value = repositories.state.value.copy(choices = ContentChoices(languages = setOf("en", "es")))
            onNodeWithText("Sources in your languages: Alpha (en), Alpha (es)").performScrollTo().assertIsDisplayed()
            extensions.show(ExtensionStatus("app.Alpha", active = version(21), sources = sources.drop(2)))
            assertShown("None of its 5 sources is in a language you chose.")
        }
    }

    @Test
    fun whatAnExtensionLacksOfTheRuntimeIsExplainedWithAWayOut() = catalogOf(listed("Alpha")) {
        fun show(runtime: RuntimeStatus) = extensions.show(ExtensionStatus("app.Alpha", active = version(21), runtime = runtime))
        show(RuntimeStatus.Missing(emptyList()))
        assertShown("Add a repository that lists keiyoushi.runtime to install it.")
        show(RuntimeStatus.Missing(listOf(RuntimeOffer(RepositoryId("r2"), "Two"))))
        click("Install Runtime from Two")
        assertEquals(listOf("install r2 keiyoushi.runtime"), extensions.calls)
        show(RuntimeStatus.Unusable(Standing.TurnedOff))
        assertShown("Turn its repository on to use it.")
        show(RuntimeStatus.NotTried)
        assertShown("Check it to see whether the installed version has what it needs.")
        show(RuntimeStatus.Lacking(listOf(ModuleGap("sound", null, ModuleAnswer.TooOld), ModuleGap("images", 1, ModuleAnswer.TooOld), ModuleGap("video", 2, ModuleAnswer.Unsuitable), ModuleGap("scripts", 1, ModuleAnswer.Unclear))))
        assertShown("has no sound, which this extension needs. Update the Runtime.")
        assertShown("needs a newer images than version 1 of the installed Keiyoushi Runtime. Update the Runtime.")
        assertShown("scripts of the installed Keiyoushi Runtime may not fit this extension. Update both.")
        assertShown("video of the installed Keiyoushi Runtime doesn't fit this extension. Update both.")
        show(RuntimeStatus.Lacking(listOf(ModuleGap("sound", null, ModuleAnswer.TooOld)), ineffective = listOf("webviewpatch")))
        assertShown("has no sound, which this extension needs. Update the Runtime. This extension uses webviewpatch of the Keiyoushi Runtime, which has no effect in Renkan.")
        show(RuntimeStatus.Ineffective(listOf("webviewpatch")))
        assertShown("webviewpatch of the Keiyoushi Runtime, which has no effect in Renkan")
        show(RuntimeStatus.Ready(listOf(RuntimeModule("images", 1, 1))))
        assertShown("The Keiyoushi Runtime has what this extension asked for: images.")
    }

    @Test
    fun anExtensionNoRepositoryListsIsExplainedAndCanBeRemoved() = runComposeUiTest {
        extensions.show(
            ExtensionStatus("app.Alpha", active = version(20).copy(repositoryId = null), standing = Standing.Revoked),
            ExtensionStatus("app.Beta", problem = ExtensionProblem.Interrupted(5)),
        )
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(darkTheme = false, repositories = Repositories(), extensions = extensions) } }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Extension repositories").performClick()
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("app.Beta"))
        assertShown("Renkan stopped while it tried version code 5")
        assertShown("Its repository was removed, so Renkan doesn't use it any more.")
        onNodeWithText("Remove extension").performClick()
        assertEquals(emptyList(), extensions.calls)
        onNodeWithText("Delete extension").performClick()
        assertEquals(listOf("remove app.Alpha"), extensions.calls)
    }
}
