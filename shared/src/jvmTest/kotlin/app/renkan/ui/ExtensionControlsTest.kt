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
import app.renkan.activation.PackageApproval
import app.renkan.activation.Sha256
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

        override fun cancel(packageName: String) {
            calls += "cancel $packageName"
        }

        override fun remove(packageName: String) {
            calls += "remove $packageName"
        }
    }

    private val extensions = FakeExtensions()

    private fun version(code: Long) = PackageApproval(id, "app.Alpha", Sha256("ab".repeat(32)), code, Sha256("cd".repeat(32)))

    private fun catalogOf(vararg packages: CatalogPackage, body: ComposeUiTest.() -> Unit) = runComposeUiTest {
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(darkTheme = false, repositories = Repositories(*packages), extensions = extensions) } }
        onNodeWithContentDescription("Extension repositories").performClick()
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
            waitForIdle()
            assertAbsent("Install again")
            assertEquals(List(3) { "install r1 app.Alpha" }, extensions.calls)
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
    fun anExtensionNoRepositoryListsIsExplainedAndCanBeRemoved() = runComposeUiTest {
        extensions.show(
            ExtensionStatus("app.Alpha", active = version(20).copy(repositoryId = null), standing = Standing.Revoked),
            ExtensionStatus("app.Beta", problem = ExtensionProblem.Interrupted(5)),
        )
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(darkTheme = false, repositories = Repositories(), extensions = extensions) } }
        onNodeWithContentDescription("Extension repositories").performClick()
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("app.Beta"))
        assertShown("Renkan stopped while it tried version code 5")
        assertShown("Its repository was removed, so Renkan doesn't use it any more.")
        onNodeWithText("Remove extension").performClick()
        assertEquals(emptyList(), extensions.calls)
        onNodeWithText("Delete extension").performClick()
        assertEquals(listOf("remove app.Alpha"), extensions.calls)
    }
}
