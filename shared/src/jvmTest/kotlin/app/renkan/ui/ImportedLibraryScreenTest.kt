package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryController
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryImpact
import app.renkan.library.storage.EditionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ImportedOrigin
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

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
    fun hidingCategoriesWhileOutsideLoadsDiscardsTheLatePage() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            val window = object : LocalLibrary by library {
                override suspend fun outsideTitles(hiddenCategory: CategoryId?, page: Int) =
                    library.outsideTitles(hiddenCategory, page).also {
                        if (hiddenCategory != null) {
                            started.complete(Unit)
                            withContext(NonCancellable) { release.await() }
                            returned.complete(Unit)
                        }
                    }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                val reveal = hasText("Show hidden categories") and hasAnyAncestor(isDialog())
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Nothing here.").fetchSemanticsNodes().isNotEmpty() }
                onNode(reveal).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                try {
                    waitUntil(timeoutMillis = 10_000) { started.isCompleted }
                    onNode(reveal).assertHeightIsAtLeast(48.dp).performClick()
                    waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Nothing here.").fetchSemanticsNodes().isNotEmpty() }
                } finally {
                    release.complete(Unit)
                }
                waitUntil(timeoutMillis = 10_000) { returned.isCompleted }
                onAllNodesWithText("Private", substring = true, useUnmergedTree = true).assertCountEquals(0)
                onNodeWithText("Nothing here.").assertIsDisplayed()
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

    @Test
    fun outsideClosesWhileAPrivacyEditIsLoading() = libraryTest { path ->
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
            val read = withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.visible == 1 } }
            val shown = MutableStateFlow(read)
            val window = object : LocalLibrary by library {
                override val state: StateFlow<LibraryState> = shown
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (1 visible, 0 hidden)").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Close").fetchSemanticsNodes().isNotEmpty() }
                shown.value = read.copy(categoriesCurrent = false, updatingPrivacy = true, listingVersion = read.listingVersion + 1)
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Loading…").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Close").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Loading…").fetchSemanticsNodes().isEmpty() }
                onAllNodesWithText("Outside the library", useUnmergedTree = true).assertCountEquals(0)
                onAllNodesWithText("Close").assertCountEquals(0)
            }
        }
    }

    @Test
    fun addToLibraryFromTheDetailsUsesTheRevealedCategoryAndTheListing() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            val read = withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val hidden = read.categories.single { it.hidden }
            val edition = library.outsideTitles(hidden.id, 0).rows.single().editionId
            val shown = MutableStateFlow(read)
            val calls = mutableListOf<String>()
            val window = object : LocalLibrary by library {
                override val state: StateFlow<LibraryState> = shown

                override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
                    calls += "${editionId.value} ${hiddenCategory?.value} $listingVersion"
                }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").performClick()
                // Back at the titles the revealed category shows.
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onAllNodesWithText("Add to library").assertCountEquals(0)
            }
            assertEquals(listOf("${edition.value} ${hidden.id.value} ${read.listingVersion}"), calls)
        }
    }

    @Test
    fun addToLibraryIsDisabledWhenTheLibraryCannotWrite() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            val read = withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val shown = MutableStateFlow(read.copy(writable = false))
            val window = object : LocalLibrary by library {
                override val state: StateFlow<LibraryState> = shown
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").assertIsNotEnabled()
            }
        }
    }

    @Test
    fun addToLibraryIsDisabledWhileAnActionRuns() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            val read = withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val shown = MutableStateFlow(read.copy(activity = LibraryActivity.Adding))
            val window = object : LocalLibrary by library {
                override val state: StateFlow<LibraryState> = shown
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").assertIsNotEnabled()
            }
        }
    }

    @Test
    fun aPressAfterTheListingChangedAddsNothing() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            val read = withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val shown = MutableStateFlow(read)
            val calls = mutableListOf<String>()
            val window = object : LocalLibrary by library {
                override val state: StateFlow<LibraryState> = shown

                override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
                    calls += "${editionId.value} ${hiddenCategory?.value} $listingVersion"
                }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                val press = onNodeWithText("Add to library").fetchSemanticsNode()
                    .config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
                runOnIdle {
                    shown.value = read.copy(listingVersion = read.listingVersion + 1)
                    press()
                }
            }
            assertEquals(emptyList(), calls)
        }
    }

    /** Closing the window ends the agreement the add was made under, so the add can no longer write. */
    @Test
    fun closingTheOutsideWindowEndsTheAgreementAnAddWasMadeUnder() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val agreements = mutableListOf<Agreement>()
            val window = object : LocalLibrary by library {
                override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
                    agreements += agreement
                }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").performClick()
                // Back at the titles of the revealed category, where the window still stands.
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                assertEquals(true, agreements.single().active)
                onNodeWithText("Close").performClick()
                waitUntil(timeoutMillis = 10_000) { agreements.singleOrNull()?.active == false }
                assertEquals(false, agreements.single().active)
            }
        }
    }

    /** Turning the reveal off ends the agreement the hidden title's add was made under. */
    @Test
    fun turningOffShowHiddenCategoriesEndsTheAgreementAnAddWasMadeUnder() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val agreements = mutableListOf<Agreement>()
            val window = object : LocalLibrary by library {
                override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
                    agreements += agreement
                }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(hasText("Show hidden categories") and hasAnyAncestor(isDialog())).performClick()
                waitUntil(timeoutMillis = 10_000) { agreements.singleOrNull()?.active == false }
                assertEquals(false, agreements.single().active)
            }
        }
    }

    /** Revealing the hidden categories again begins another agreement, and the first stays ended. */
    @Test
    fun revealingHiddenCategoriesAgainBeginsAnotherAgreement() = libraryTest { path ->
        seedPrivateTitle(path)
        withController(path) { library ->
            withTimeout(10_000) { library.state.first { it.categoriesCurrent && it.outside.hidden == 1 } }
            val agreements = mutableListOf<Agreement>()
            val window = object : LocalLibrary by library {
                override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
                    agreements += agreement
                }
            }
            runComposeUiTest {
                val reveal = hasText("Show hidden categories") and hasAnyAncestor(isDialog())
                fun toggleHiddenCategories() {
                    waitUntil(timeoutMillis = 10_000) { onAllNodes(reveal).fetchSemanticsNodes().size == 1 }
                    onNode(reveal).performClick()
                }
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Outside the library (0 visible, 1 hidden)").performScrollTo().performClick()
                toggleHiddenCategories()
                onNode(hasText("Private") and hasAnyAncestor(isDialog())).performClick()
                val row = hasText("Private title") and hasClickAction()
                val hiddenChip = hasText("Private") and hasAnyAncestor(isDialog())
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                toggleHiddenCategories()
                waitUntil(timeoutMillis = 10_000) { agreements.singleOrNull()?.active == false }
                toggleHiddenCategories()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(hiddenChip).fetchSemanticsNodes().size == 1 }
                onNode(hiddenChip).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Add to library").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Add to library").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                assertEquals(2, agreements.size)
                assertNotSame(agreements[0], agreements[1])
                assertEquals(false, agreements[0].active)
                assertEquals(true, agreements[1].active)
            }
        }
    }

    @Test
    fun hidingRenamingAndDeletingACategoryKeepCategoriesOpen() = libraryTest { path ->
        withController(path, archive(path, "Moonlit")) { library ->
            library.categorized("Reading")
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Categories").performClick()
                val before = library.state.value.listingVersion
                onNodeWithContentDescription("Hide Reading").assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.let { it.categoriesCurrent && it.listingVersion >= before + 2 } }
                onNodeWithContentDescription("Unhide Reading").assertIsDisplayed()
                onNodeWithContentDescription("Rename Reading").performClick()
                onNode(hasSetTextAction()).performTextReplacement("Private")
                onNodeWithText("Rename").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(hasContentDescription("Delete Private")).fetchSemanticsNodes().isNotEmpty() }
                onNodeWithContentDescription("Delete Private").performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithText("Titles stay in or outside your library as before.").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Delete").performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.let { it.categoriesCurrent && it.categories.isEmpty() } }
                onAllNodes(hasContentDescription("Hide Private")).assertCountEquals(0)
                onNodeWithText("Done").performClick()
                onNode(hasText("Moonlit") and isHeading()).assertIsDisplayed()
            }
        }
    }

    @Test
    fun confirmingADeleteGoesBackToCategoriesAlsoWhenTheDeleteShowsBeforeTheClickEnds() = libraryTest { path ->
        withController(path, archive(path, "Moonlit")) { library ->
            library.categorized("Reading")
            // The library takes up the delete while the click that confirmed it still runs, as a busy machine allows.
            val window = object : LocalLibrary by library {
                override fun confirmCategoryChange(impact: CategoryImpact, delete: Boolean) {
                    val before = library.state.value.listingVersion
                    library.confirmCategoryChange(impact, delete)
                    runBlocking { withTimeout(10_000) { library.state.first { it.updatingPrivacy || it.listingVersion != before } } }
                }
            }
            runComposeUiTest {
                setContent { RenkanApp(library = window, darkTheme = false) }
                onNodeWithText("Categories").performClick()
                onNodeWithContentDescription("Delete Reading").performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithText("Titles stay in or outside your library as before.").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Delete").performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.let { it.categoriesCurrent && it.categories.isEmpty() } }
                onNodeWithText("Done").performClick()
                onNode(hasText("Moonlit") and isHeading()).assertIsDisplayed()
            }
        }
    }

    @Test
    fun aFailedReadAfterHidingClosesCategoriesAndOffersARetry() = libraryTest { path ->
        withController(path, archive(path, "Moonlit")) { library ->
            library.categorized("Reading")
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Categories").performClick()
                val before = library.state.value.listingVersion
                rawExecute(path, "ALTER TABLE reading_history RENAME TO history_away")
                try {
                    onNodeWithContentDescription("Hide Reading").performClick()
                    waitUntil(timeoutMillis = 10_000) { library.state.value.let { !it.categoriesCurrent && !it.updatingPrivacy && it.listingVersion >= before + 2 } }
                    onAllNodes(hasContentDescription("Hide Reading")).assertCountEquals(0)
                    onAllNodesWithText("Reading", useUnmergedTree = true).assertCountEquals(0)
                    onAllNodesWithText("Moonlit", substring = true, useUnmergedTree = true).assertCountEquals(0)
                    onNodeWithText("Library out of date · Try again").assertIsDisplayed()
                } finally {
                    rawExecute(path, "ALTER TABLE history_away RENAME TO reading_history")
                }
            }
        }
    }

    /** One imported title outside the library, hidden in the category named "Private". */
    private suspend fun seedPrivateTitle(path: String) {
        val title = ImportFixture.title("/private", "0", added = false, mustStayHidden = true, categories = setOf(1), chapters = listOf(ImportFixture.chapter("/one")))
            .copy(shownTitle = "Private title")
        val counts = mapOf(
            ImportRecord.Nonmember to 1, ImportRecord.Chapter to 1, ImportRecord.Category to 2, ImportRecord.Assignment to 1,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(
                    ImportFixture.attempt(),
                    ImportFixture.restore(listOf(title), counts, listOf(ImportFixture.open, ImportFixture.hidden)),
                    ImportFixture.at,
                )
            }
        }
    }

    /** A one-page CBZ named [title] beside the library at [path]. */
    private fun archive(path: String, title: String): Path {
        val file = Paths.get(path).resolveSibling("$title.cbz")
        Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, title), TestZip.DEFLATED))))
        return file
    }

    /** Adds the one archive the picker offers and puts its edition in a new category named [name]. */
    private suspend fun LibraryController.categorized(name: String): LibraryEdition = withTimeout(10_000) {
        state.first { it.loaded && it.activity == null }
        addFile()
        val edition = state.first { it.activity == null && it.editions.isNotEmpty() }.editions.single()
        createCategory(name)
        val category = state.first { it.categoriesCurrent && it.categories.any { c -> c.name == name } }.categories.single()
        setCategoryMember(edition.id, category.id, member = true)
        state.first { it.categoriesCurrent && it.editions.single().categories == setOf(category.id) }.editions.single()
    }

    private suspend fun withController(path: String, archive: Path? = null, block: suspend (LibraryController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val picker = object : ChapterPicker {
            override suspend fun pickArchive(): LocalDocument = archive?.let { PathDocuments.describe(it) } ?: error("Unexpected file request")
            override suspend fun pickFolder() = error("Unexpected folder request")
        }
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope)
        try {
            block(library)
        } finally {
            library.close()
            scope.cancel()
        }
    }

    @Test
    fun choosingAPrivateCategoryWithdrawsThePublicEditionsActions() = runComposeUiTest {
        val fixtures = LibraryScreenTest()
        val category = LibraryCategory(CategoryId("private"), "Private", hidden = true)
        val edition = fixtures.standard.copy(importedFrom = ImportedOrigin("7", "Site"))
        val library = fixtures.libraryForHome(
            LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, categories = listOf(category), editions = listOf(edition)),
        )
        setContent { RenkanApp(library = library) }
        onNodeWithText("Standard").performClick()
        onNodeWithText("Show hidden categories").performClick()
        onNodeWithText("Private").performClick()
        onNodeWithContentDescription("More actions for Standard").assertDoesNotExist()
        onNodeWithText("Standard").assertDoesNotExist()
    }

    @Test
    fun removingOpenEditionShowsUndoWithoutReopeningOnRestore() = libraryTest { path ->
        withController(path, archive(path, "Moonlit")) { library ->
            val edition = library.categorized("Reading")
            runComposeUiTest {
                setContent { RenkanApp(library = library) }
                onNodeWithText("Moonlit").performClick()
                onNodeWithContentDescription("More actions for Moonlit").performClick()
                onNodeWithText("Remove from library").performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.undoableRemoval == edition.id }
                onNodeWithText("Back to editions").assertDoesNotExist()
                onNodeWithContentDescription("More actions for Moonlit").assertDoesNotExist()
                onNodeWithText("Undo").performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.editions.any { it.id == edition.id } }
                onNodeWithText("Moonlit").assertIsDisplayed()
                onNodeWithText("Back to editions").assertDoesNotExist()
            }
        }
    }

    @Test
    fun failedListingWithdrawsOpenEditionEvenAfterRetry() = libraryTest { path ->
        withController(path, archive(path, "Moonlit")) { library ->
            library.categorized("Reading")
            runComposeUiTest {
                setContent { RenkanApp(library = library) }
                onNodeWithText("Moonlit").performClick()
                onNodeWithText("Back to editions").assertIsDisplayed()
                rawExecute(path, "ALTER TABLE reading_history RENAME TO history_away")
                try {
                    library.retryListing()
                    waitUntil(timeoutMillis = 10_000) { !library.state.value.categoriesCurrent }
                    onNodeWithText("Back to editions").assertDoesNotExist()
                    onAllNodesWithText("Moonlit", substring = true, useUnmergedTree = true).assertCountEquals(0)
                } finally {
                    rawExecute(path, "ALTER TABLE history_away RENAME TO reading_history")
                }
                library.retryListing()
                waitUntil(timeoutMillis = 10_000) { library.state.value.categoriesCurrent }
                onNodeWithText("Moonlit").assertIsDisplayed()
                onNodeWithText("Back to editions").assertDoesNotExist()
            }
        }
    }

    @Test
    fun privacyEditSuspendsDetailAndOnlyRestoresAnEligibleEdition() = libraryTest { path ->
        withController(path, archive(path, "Moonlit")) { library ->
            val edition = library.categorized("Reading")
            val category = edition.categories.single()
            val db = library.openDatabase()
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val blocker = async(Dispatchers.Default) {
                    db.read {
                        entered.complete(Unit)
                        check(release.await(30, TimeUnit.SECONDS))
                    }
                }
                try {
                    withTimeout(10_000) { entered.await() }
                    runComposeUiTest {
                        setContent { RenkanApp(library = library) }
                        onNodeWithText("Moonlit").performClick()
                        onNodeWithText("Back to editions").assertIsDisplayed()
                        library.setCategoryMember(edition.id, category, false)
                        waitUntil(timeoutMillis = 10_000) { library.state.value.updatingPrivacy }
                        onNodeWithText("Back to editions").assertDoesNotExist()
                        onNodeWithContentDescription("More actions for Moonlit").assertDoesNotExist()
                        onAllNodesWithText("Moonlit", useUnmergedTree = true).assertCountEquals(0)
                        release.countDown()
                        waitUntil(timeoutMillis = 10_000) { library.state.value.categoriesCurrent }
                        onNodeWithText("Back to editions").assertIsDisplayed()
                        library.setCategoryMember(edition.id, category, true)
                        waitUntil(timeoutMillis = 10_000) { library.state.value.editions.single().categories.contains(category) }
                        library.hideCategory(category)
                        waitUntil(timeoutMillis = 10_000) { library.state.value.categories.single().hidden }
                        onNodeWithText("Back to editions").assertDoesNotExist()
                        onNodeWithText("Show hidden categories").performClick()
                        onNodeWithText("Reading").performClick()
                        onNodeWithText("Moonlit").assertIsDisplayed()
                        onNodeWithText("Back to editions").assertDoesNotExist()
                    }
                } finally {
                    release.countDown()
                    blocker.await()
                }
            }
        }
    }
}
