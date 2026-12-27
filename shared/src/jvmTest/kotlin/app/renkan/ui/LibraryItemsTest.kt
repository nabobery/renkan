package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.library.ChapterDownload
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryPublications
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class LibraryItemsTest {
    private val fixtures = LibraryScreenTest()
    private val first = fixtures.standard.copy(editionName = "North")
    private val second = first.copy(id = EditionId("second"), editionName = "South", chapters = emptyList())
    private val rows = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, editions = listOf(first, second))

    @Test
    fun changingRestoreLifetimeKeepsTheGridChoiceInTheSameWindow() = runComposeUiTest {
        val library = object : LocalLibrary by fixtures.FakeLibrary(rows) {
            override val state = LibraryPublications(rows)
        }
        library.state.startRestoreLifetime { it }
        setContent { Box(Modifier.size(540.dp, 720.dp)) { RenkanApp(library = library) } }
        onNodeWithContentDescription("Show as grid").performClick()
        onNodeWithContentDescription("Show as list").assertIsDisplayed()
        library.state.startRestoreLifetime { it }
        onNodeWithContentDescription("Show as list").assertIsDisplayed()
        val north = onNodeWithText("North").getUnclippedBoundsInRoot()
        val south = onNodeWithText("South").getUnclippedBoundsInRoot()
        assertTrue(north.right <= south.left)
    }

    @Test
    fun selectedEditionKeepsItsNodeAndFocusAcrossInsertReorderAndLayoutChanges() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows)
        setContent { Box(Modifier.size(1000.dp, 800.dp)) { LibraryScreen(library) } }
        val north = onNode(hasText("North") and hasClickAction())
        north.performClick()
        onNodeWithText("Ch. 41").assertIsDisplayed()
        val id = north.requestFocus().fetchSemanticsNode().id
        fun checkSelection() {
            assertEquals(id, north.assertIsFocused().assertIsSelected().fetchSemanticsNode().id)
            onNodeWithText("Ch. 41").assertIsDisplayed()
        }
        val third = second.copy(id = EditionId("third"), editionName = "West")
        library.state.value = rows.copy(editions = listOf(third, first, second))
        checkSelection()
        library.state.value = rows.copy(editions = listOf(second, third, first))
        checkSelection()
        onNodeWithContentDescription("Show as grid").performClick()
        checkSelection()
        onNodeWithContentDescription("Show as list").performClick()
        checkSelection()
    }

    @Test
    fun rowsAndTilesShowTheEditionFavoriteAndOnlyCompleteDownloads() = runComposeUiTest {
        val edition = first.copy(favorite = true, chapters = listOf(
            first.chapters[0].copy(download = ChapterDownload.Complete),
            first.chapters[1].copy(download = ChapterDownload.Partial),
        ))
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(edition, second)))
        setContent { Box(Modifier.size(540.dp, 720.dp)) { LibraryScreen(library) } }
        val north = onNode(hasText("Standard") and hasText("North") and hasText("Favorite") and hasText("2 chapters") and hasText("1 downloaded"))
        val south = onNodeWithText("South")
        val row = north.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(row.bottom <= south.getUnclippedBoundsInRoot().top)
        onNodeWithContentDescription("Show as grid").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        val tile = north.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(tile.right <= south.getUnclippedBoundsInRoot().left)
        assertEquals(tile.top, south.getUnclippedBoundsInRoot().top)
        library.state.value = rows
        onNodeWithText("Favorite").assertDoesNotExist()
        onNodeWithText("1 downloaded").assertDoesNotExist()
    }

    @Test
    fun onlyNearbyEditionsAreComposedAndChaptersStayInDetail() = runComposeUiTest {
        val chapters = List(3000) { first.chapters.first().copy(id = ChapterId("c$it"), title = "Part $it") }
        val editions = List(2000) { first.copy(id = EditionId("e$it"), seriesTitle = "Title $it", chapters = chapters) }
        val library = fixtures.FakeLibrary(rows.copy(editions = editions))
        setContent { Box(Modifier.size(540.dp, 640.dp)) { LibraryScreen(library) } }
        fun checkWindow(title: String) {
            onNodeWithText(title).assertIsDisplayed()
            assertTrue(onAllNodes(hasText("Title ", substring = true)).fetchSemanticsNodes().size in 1..30)
            onNodeWithText("Part ", substring = true).assertDoesNotExist()
        }
        checkWindow("Title 0")
        onNodeWithContentDescription("Show as grid").performClick()
        checkWindow("Title 0")
        onNode(hasScrollToNodeAction()).performScrollToKey("edition:${editions.last().id.value}")
        checkWindow("Title 1999")
        onNodeWithText("Title 0").assertDoesNotExist()
        onNodeWithText("Title 1999").performClick()
        onNodeWithText("Part 0").assertIsDisplayed()
        onNodeWithText("Part 2999").assertDoesNotExist()
    }

    @Test
    fun hidingAndRemovingScrolledTilesWithdrawsTheirLabelsCountsAndActionsDuringReflow() = runComposeUiTest {
        val category = LibraryCategory(CategoryId("private"), "Private", hidden = true)
        val others = List(50) { second.copy(id = EditionId("public$it"), seriesTitle = "Public $it", editionName = null) }
        val secret = first.copy(seriesTitle = "Secret", favorite = true)
        val removed = second.copy(seriesTitle = "Gone", chapters = first.chapters.take(1))
        val library = fixtures.FakeLibrary(rows.copy(editions = others + secret + removed))
        val width = mutableStateOf(520.dp)
        setContent { Box(Modifier.size(width.value, 640.dp)) { LibraryScreen(library) } }
        onNodeWithContentDescription("Show as grid").performClick()
        onNode(hasScrollToNodeAction()).performScrollToKey("edition:${secret.id.value}")
        val open = onNodeWithText("Secret").assertIsDisplayed().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        onNodeWithText("Gone").assertIsDisplayed()
        runOnIdle {
            library.state.value = rows.copy(
                categories = listOf(category),
                editions = others + secret.copy(categories = setOf(category.id)) + removed.copy(removedAt = Instant.parse("2026-12-01T00:00:00Z")),
                listingVersion = 2,
            )
            width.value = 300.dp
            open()
        }
        for (widthDp in listOf(300, 520)) {
            width.value = widthDp.dp
            onNode(hasScrollToNodeAction()).performScrollToKey("edition:public49")
            onNodeWithText("Public 49").assertIsDisplayed()
            for (text in listOf("Secret", "Gone", "North", "South", "Favorite", "4 chapters", "1 chapter", "Ch. 41", "Private")) {
                onNode(hasText(text) or hasContentDescription(text, substring = true), useUnmergedTree = true).assertDoesNotExist()
            }
        }
    }

    @Test
    fun privacyEditWithholdsTheOldGridUntilMembershipIsCurrent() = runComposeUiTest {
        val category = LibraryCategory(CategoryId("reading"), "Reading", hidden = false)
        val member = first.copy(categories = setOf(category.id))
        val current = rows.copy(categories = listOf(category), editions = listOf(member, second))
        val library = fixtures.FakeLibrary(current)
        setContent { Box(Modifier.size(540.dp, 640.dp)) { LibraryScreen(library) } }
        onNodeWithContentDescription("Show as grid").performClick()
        onNodeWithText("North").assertIsDisplayed()
        library.state.value = current.copy(categoriesCurrent = false, updatingPrivacy = true, listingVersion = 2)
        onNodeWithText("North").assertDoesNotExist()
        onNodeWithText("4 chapters").assertDoesNotExist()
        library.state.value = current.copy(categories = listOf(category.copy(hidden = true)), listingVersion = 3)
        onNodeWithText("North").assertDoesNotExist()
        onNodeWithText("South").assertIsDisplayed()
        onNodeWithContentDescription("Show as list").assertIsDisplayed()
    }

    @Test
    fun losingTheLayoutButtonAfterListingFailureMovesFocusToAnEnabledControl() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows.copy(categoriesCurrent = false, writable = false))
        val width = mutableStateOf(540.dp)
        setContent { Box(Modifier.size(width.value, 720.dp)) { LibraryScreen(library) } }
        onNodeWithText("North").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithContentDescription("Show as grid").requestFocus().assertIsFocused()
        width.value = 300.dp
        onNodeWithContentDescription("Show as grid").assertDoesNotExist()
        onNode(isFocused() and hasClickAction()).assertIsEnabled().assertIsDisplayed()
    }

    @Test
    fun losingTheFocusedLayoutButtonMovesKeyboardTraversalIntoTheEditions() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows)
        val width = mutableStateOf(540.dp)
        val scale = mutableStateOf(1f)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                Box(Modifier.size(width.value, 720.dp)) { LibraryScreen(library) }
            }
        }
        fun checkTraversal() {
            onNodeWithText("North").assertIsFocused().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("South").assertIsFocused().assertIsDisplayed()
        }
        onNodeWithContentDescription("Show as grid").requestFocus().assertIsFocused()
        width.value = 300.dp
        onNodeWithContentDescription("Show as grid").assertDoesNotExist()
        checkTraversal()

        width.value = 540.dp
        onNodeWithContentDescription("Show as grid").performClick()
        onNodeWithContentDescription("Show as list").requestFocus().assertIsFocused()
        scale.value = 2f
        onNodeWithContentDescription("Show as list").assertDoesNotExist()
        checkTraversal()
    }

    @Test
    fun narrowOrLargeTextReflowsToKeyboardReachableRowsWithoutForgettingTheGrid() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows)
        val width = mutableStateOf(540.dp)
        val scale = mutableStateOf(1f)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                Box(Modifier.size(width.value, 640.dp)) { LibraryScreen(library) }
            }
        }
        onNodeWithContentDescription("Show as grid").requestFocus().performKeyInput { pressKey(Key.Enter) }
        val north = onNodeWithText("North")
        val south = onNodeWithText("South")
        fun checkGrid() {
            assertTrue(north.getUnclippedBoundsInRoot().right <= south.getUnclippedBoundsInRoot().left)
        }
        checkGrid()
        width.value = 300.dp
        assertTrue(north.getUnclippedBoundsInRoot().bottom <= south.getUnclippedBoundsInRoot().top)
        width.value = 540.dp
        checkGrid()
        scale.value = 2f
        assertTrue(north.getUnclippedBoundsInRoot().bottom <= south.getUnclippedBoundsInRoot().top)
        width.value = 360.dp
        north.assertWidthIsAtLeast(300.dp).assertHeightIsAtLeast(48.dp).requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Back to editions").requestFocus().performKeyInput { pressKey(Key.Escape) }
        north.assertIsDisplayed()
        scale.value = 1f
        width.value = 540.dp
        checkGrid()
    }
}
