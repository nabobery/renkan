package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.LibraryController
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.EditionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import kotlin.test.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalTestApi::class)
class ImportedLibraryScreenTest {
    @Test
    fun onlyTheChosenHiddenTitleRevealsItsSourceAfterRestart() = libraryTest { path ->
        val counts = mapOf(
            ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1, ImportRecord.Reading to 1,
            ImportRecord.Category to 2, ImportRecord.Assignment to 2,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val title = ImportFixture.title(
            "private", added = false, mustStayHidden = true, categories = setOf(0, 1),
            chapters = listOf(ImportFixture.chapter("secret", reading = ImportedReadingFacts(isBookmarked = true))),
        ).copy(shownTitle = "Secret title")
        withLibrary(path) { db ->
            val restore = ImportFixture.restore(listOf(title), counts, listOf(ImportFixture.open, ImportFixture.hidden), mapOf("7" to "Secret source"))
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) }
        }
        rawExecute(path, "INSERT INTO imported_source (collection_id, source_key, label) VALUES ('library-1', '8', 'Unused source')")
        withController(path) { library ->
            withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                val secret = hasText("Secret", substring = true) or hasContentDescription("Secret", substring = true)
                onAllNodes(secret, useUnmergedTree = true).assertCountEquals(0)
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Nothing here.").fetchSemanticsNodes().isNotEmpty() }
                onAllNodes(secret, useUnmergedTree = true).assertCountEquals(0)
                onAllNodesWithText("Unused source", substring = true, useUnmergedTree = true).assertCountEquals(0)
                onNodeWithText("Show hidden categories").performClick()
                onNodeWithText("Private").performClick()
                val hiddenTitle = hasText("Secret title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(hiddenTitle).fetchSemanticsNodes().size == 1 }
                onNodeWithText("Secret title").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Source 7", substring = true).fetchSemanticsNodes().isNotEmpty() }
                // Only hidden titles support the name, so not even the revealed category shows it.
                onAllNodesWithText("Secret source", substring = true, useUnmergedTree = true).assertCountEquals(0)
                onNodeWithText("Bookmarked", substring = true).assertIsDisplayed()
                onAllNodesWithText("Unused source", substring = true, useUnmergedTree = true).assertCountEquals(0)
                onAllNodes(hasText("Name of secret") and hasClickAction()).assertCountEquals(0)
                onNodeWithContentDescription("More actions for Name of secret in Secret title").performClick()
                onAllNodesWithText("Clear imported reading").assertCountEquals(0)
                onNodeWithText("Remove bookmark").performClick()
                val unbookmarked = hasText("Name of secret") and !hasText("Bookmarked", substring = true)
                waitUntil(timeoutMillis = 10_000) { onAllNodes(unbookmarked).fetchSemanticsNodes().size == 1 }
                onNodeWithText("Back").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(hiddenTitle).fetchSemanticsNodes().size == 1 }
                onNodeWithText("Close").performClick()
                onAllNodes(secret, useUnmergedTree = true).assertCountEquals(0)
            }
        }
    }

    @Test
    fun anOpenOutsideDetailRelistsItsSourceLabelOnceItsLastVisibleTitleIsHidden() = libraryTest { path ->
        val witness = ImportFixture.title("witness", "72", categories = setOf(0)).copy(shownTitle = "Witness")
        val outside = ImportFixture.title(
            "outside", "72", added = false, mustStayHidden = true, categories = setOf(1),
            chapters = listOf(ImportFixture.chapter("secret")),
        ).copy(shownTitle = "Outside title")
        val counts = mapOf(
            ImportRecord.Title to 1, ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1,
            ImportRecord.Category to 2, ImportRecord.Assignment to 2,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(path) { db ->
            val restore = ImportFixture.restore(
                listOf(witness, outside), counts, listOf(ImportFixture.open, ImportFixture.hidden), mapOf("72" to "Shared Source"),
            )
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) }
        }
        withController(path) { library ->
            withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val witnessCategory = library.state.value.categories.single { !it.hidden }
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Nothing here.").fetchSemanticsNodes().isNotEmpty() }
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val name = hasText("Outside title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(name).fetchSemanticsNodes().size == 1 }
                onNode(hasText("Outside title") and hasClickAction()).performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithText("From a backup · Shared Source").fetchSemanticsNodes().isNotEmpty()
                }
                runOnIdle { library.hideCategory(witnessCategory.id) }
                waitUntil(timeoutMillis = 10_000) {
                    library.state.value.categoriesCurrent && library.state.value.categories.count { it.hidden } == 2
                }
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithText("From a backup · Source 72").fetchSemanticsNodes().isNotEmpty()
                }
                onAllNodesWithText("Shared Source", substring = true, useUnmergedTree = true).assertCountEquals(0)
                onNodeWithText("Back").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(name).fetchSemanticsNodes().size == 1 }
            }
        }
    }

    @Test
    fun aDetailReadOvertakenByHidingReturnsToTheListWithoutRevealingTheOldReply() = libraryTest { path ->
        val title = ImportFixture.hiddenNonmember.copy(categories = setOf(0), mustStayHidden = false, shownTitle = "Outside")
        val counts = mapOf(
            ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1, ImportRecord.Reading to 1,
            ImportRecord.Category to 1, ImportRecord.Assignment to 1,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(path) { db ->
            val restore = ImportFixture.restore(listOf(title), counts, listOf(ImportFixture.open))
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) }
        }
        withController(path) { library ->
            val category = withTimeout(10_000) { library.state.first { it.categoriesCurrent }.categories.single() }
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            val window = object : LocalLibrary by library {
                override suspend fun outsideDetails(id: EditionId, hiddenCategory: CategoryId?, page: Int) =
                    library.outsideDetails(id, hiddenCategory, page)?.also {
                        started.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        returned.complete(Unit)
                    }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
                waitUntil(timeoutMillis = 5000) { onAllNodesWithText("Outside").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Outside").performClick()
                try {
                    waitUntil(timeoutMillis = 5000) { started.isCompleted }
                    library.hideCategory(category.id)
                    waitUntil(timeoutMillis = 5000) { library.state.value.outside.hidden == 1 }
                } finally {
                    release.complete(Unit)
                }
                waitUntil(timeoutMillis = 5000) { returned.isCompleted }
                waitUntil(timeoutMillis = 5000) { onAllNodesWithText("Nothing here.").fetchSemanticsNodes().isNotEmpty() }
                onAllNodesWithText("Outside", useUnmergedTree = true).assertCountEquals(0)
                onAllNodesWithText("Bookmarked", substring = true, useUnmergedTree = true).assertCountEquals(0)
            }
        }
    }

    private suspend fun withController(path: String, block: suspend (LibraryController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = error("Unexpected file request")
            override suspend fun pickFolder() = error("Unexpected folder request")
        }
        val library = LibraryController(path, PathDocuments(), picker, NoGrants, scope)
        try {
            block(library)
        } finally {
            library.close()
            scope.cancel()
        }
    }
}
