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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.backup.BackupWindows
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryPublications
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.Downloads
import app.renkan.library.offline.DownloadController
import app.renkan.library.offline.QueueFixture
import app.renkan.library.offline.queueTest
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.SourceInstanceId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

private const val NoTitleLayout =
    "No layout is chosen. The next or previous chapter keeps the layout you're reading in. Other chapters open as they were last read, or as a continuous column."

@OptIn(ExperimentalTestApi::class)
class EditionScreenTest {
    private val fixtures = LibraryScreenTest()
    private val first = fixtures.standard.copy(chapters = fixtures.standard.chapters.take(1))
    private val second = first.copy(id = EditionId("second"), chapters = fixtures.standard.chapters.drop(1).take(1))
    private val rows = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, editions = listOf(first))
    private val category = LibraryCategory(CategoryId("private"), "Private", hidden = true)

    @Test
    fun secondIdenticalTitleOpensOnlyItsOwnChapterAndSurvivesReaderReturn() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(first, second)))
        setContent { Box(Modifier.size(400.dp, 640.dp)) { RenkanApp(library = library) } }
        onNodeWithText("Ch. 41").assertDoesNotExist()
        onAllNodesWithText("Standard")[1].performClick()
        onNodeWithText("Ch. 42").performClick()
        onNodeWithContentDescription("Back to library").performClick()
        onNodeWithText("Ch. 42").assertIsDisplayed()
        onNodeWithText("Ch. 41").assertDoesNotExist()
        onNodeWithText("Back to editions").performClick()
        onNodeWithText("Ch. 42").assertDoesNotExist()
        assertEquals(listOf("open c2", "close"), library.calls)
    }

    @Test
    fun titleLayoutIsChosenAndResetByPointerAndKeyboardForThatEditionOnly() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(first, second)))
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(library = library) } }
        onAllNodesWithText("Standard")[0].performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Layout for this title…").performClick()
        onNodeWithText("Layout for this title").assertIsDisplayed()
        onNodeWithText(NoTitleLayout).assertIsDisplayed()
        onNodeWithText("Two pages").assertIsNotSelected()
        onNodeWithText("Right to left").assertIsNotEnabled()
        onNodeWithText("Reset layout").assertIsNotEnabled()

        onNodeWithText("Two pages").performClick()
        onNodeWithText("Two pages").assertIsSelected()
        onNodeWithText("Right to left").assertIsSelected()
        onNodeWithText("Every chapter of this title opens in two pages, right to left, on this device.").assertIsDisplayed()
        onNodeWithText("Left to right").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Left to right").assertIsSelected()
        onNodeWithText("Right to left").assertIsNotSelected()
        onNodeWithText("Reset layout").performClick()
        onNodeWithText("Two pages").assertIsNotSelected()
        onNodeWithText("Left to right").assertIsNotEnabled()
        onNodeWithText("Done").performClick()
        onNodeWithText("Layout for this title").assertDoesNotExist()

        onNodeWithContentDescription("More actions for Standard").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Layout for this title…").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Single page").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Single page").assertIsSelected()
        onNodeWithText("Continuous").performClick()
        onNodeWithText("Continuous").assertIsSelected()
        onNodeWithText("Top to bottom").assertIsNotEnabled()
        onNodeWithText("Reset layout").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Continuous").assertIsNotSelected()
        onNodeWithText("Reset layout").assertIsNotEnabled()
        onNodeWithText("Done").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Layout for this title").assertDoesNotExist()
        onNodeWithText("Ch. 41").assertIsDisplayed()

        assertEquals(
            listOf(
                "layout e1 TwoPages RightToLeft", "layout e1 TwoPages LeftToRight", "layout e1 null",
                "layout e1 SinglePage RightToLeft", "layout e1 Continuous TopToBottom", "layout e1 null",
            ),
            library.calls,
        )
        assertEquals(null, library.state.value.editions.single { it.id == second.id }.readingLayout)
    }

    @Test
    fun eachChoiceBuildsOnTheLastWhileSavingWaitsEvenAfterTheDialogReopens() = runComposeUiTest {
        val start = first.copy(readingLayout = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft))
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(start)))
        val saving = CompletableDeferred<Unit>().also { library.layoutsSaved = it }
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(library = library) } }
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Layout for this title…").performClick()

        onNodeWithText("Two pages").performClick()
        onNodeWithText("Left to right").performClick()
        onNodeWithText("Done").performClick()
        onNodeWithText("Layout for this title").assertDoesNotExist()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Layout for this title…").performClick()
        onNodeWithText("Two pages").assertIsSelected()
        onNodeWithText("Left to right").assertIsSelected()
        assertEquals(null, library.savedLayouts[first.id], "The fake saved a layout while saving was held.")
        saving.complete(Unit)
        waitForIdle()

        assertEquals(ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight), library.state.value.editions.single().readingLayout)
        assertEquals(ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight), library.savedLayouts[first.id])
        assertEquals(listOf("layout e1 TwoPages RightToLeft", "layout e1 TwoPages LeftToRight"), library.calls.filter { it.startsWith("layout") }, "Each choice is one write.")
    }

    @Test
    fun aChoiceMadeAfterLeavingAndReturningToTheTitleBuildsOnTheOneStillBeingSaved() = runComposeUiTest {
        val start = first.copy(readingLayout = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft))
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(start)))
        val saving = CompletableDeferred<Unit>().also { library.layoutsSaved = it }
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(library = library) } }
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Layout for this title…").performClick()
        onNodeWithText("Two pages").performClick()
        onNodeWithText("Done").performClick()

        onNodeWithText("Back to editions").performClick()
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Layout for this title…").performClick()
        onNodeWithText("Two pages").assertIsSelected()
        onNodeWithText("Left to right").performClick()
        saving.complete(Unit)
        waitForIdle()

        assertEquals(ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight), library.state.value.editions.single().readingLayout)
        assertEquals(ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight), library.savedLayouts[first.id])
        assertEquals(listOf("layout e1 TwoPages RightToLeft", "layout e1 TwoPages LeftToRight"), library.calls.filter { it.startsWith("layout") }, "Each choice is one write.")
    }

    @Test
    fun titleLayoutCannotBeChosenWhileTheLibraryCannotBeWritten() = runComposeUiTest {
        val chosen = first.copy(readingLayout = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft))
        val library = fixtures.FakeLibrary(rows.copy(writable = false, editions = listOf(chosen)))
        setContent { Box(Modifier.size(400.dp, 900.dp)) { RenkanApp(library = library) } }
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Layout for this title…").assertIsNotEnabled()
        assertTrue(library.calls.none { it.startsWith("layout") })
    }

    @Test
    fun recreationWhileReadingReturnsToTheSamePublicEditionAndFilter() = recreate(Recreation.Same)

    @Test
    fun recreationInTheSameWindowKeepsHiddenDetailFilterAndReveal() =
        recreate(Recreation.Same, category)

    @Test
    fun recreationChecksHiddenMembershipEvenWhenOpenedThroughAnOpenCategory() {
        val open = LibraryCategory(CategoryId("open"), "Open", hidden = false)
        recreate(Recreation.Same, open)
        recreate(Recreation.MadeHidden, open)
        recreate(Recreation.LostMembership, open)
    }

    @Test
    fun recreationDropsHiddenDetailAndRevealAfterCategoryChanges() {
        recreate(Recreation.MadePublic, category)
        recreate(Recreation.Deleted, category)
        recreate(Recreation.Stale, category)
    }

    @Test
    fun recreationRejectsNewlyHiddenRemovedMissingAndStaleEditions() {
        for (change in listOf(Recreation.Hidden, Recreation.Removed, Recreation.Missing, Recreation.Stale)) recreate(change)
    }

    @Test
    fun recreationRequiresTheSameLibraryWindowAndLifetime() {
        for (change in listOf(Recreation.Library, Recreation.Window, Recreation.Lifetime)) {
            recreate(change)
            recreate(change, category)
        }
    }

    private enum class Recreation {
        Same, Hidden, Removed, Missing, Stale, Library, Window, Lifetime, MadePublic, Deleted, MadeHidden, LostMembership,
    }

    private fun recreate(change: Recreation, filter: LibraryCategory? = null) {
        val other = LibraryCategory(CategoryId("other"), "Other hidden", hidden = true)
        val categories = listOfNotNull(category, other, filter?.takeUnless { it == category })
        val chosen = second.copy(
            id = EditionId("selected-edition"),
            favorite = true,
            editionName = if (filter != null) "Private edition" else null,
            categories = if (filter != null) setOf(category.id, other.id, filter.id) else emptySet(),
        )
        val before = rows.copy(categories = categories, editions = listOf(first.copy(favorite = true), chosen))
        val actions = fixtures.FakeLibrary(before)
        fun library() = object : LocalLibrary by actions {
            override val state = LibraryPublications(before)
        }
        var owner = library()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val windows = BackupWindows(BackupScreenTest.FakeBackups())
        var window = windows.open(scope) {}
        var kept by mutableStateOf<SaveableStateRegistry?>(SaveableStateRegistry(null) { true })
        try {
            runComposeUiTest {
                setContent {
                    kept?.let { registry ->
                        CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                            Box(Modifier.size(400.dp, 720.dp)) { RenkanApp(library = owner, backups = window) }
                        }
                    }
                }
                onNodeWithText("Show hidden categories").performClick()
                onNodeWithText(filter?.name ?: "Favorites").performClick()
                onAllNodesWithText("Standard")[if (filter == null) 1 else 0].performClick()
                onNodeWithText("Ch. 42").performClick()
                onNodeWithContentDescription("Back to library").assertExists()
                val saved = runOnIdle { kept!!.performSave() }
                runOnIdle { kept = null }
                waitForIdle()
                when (change) {
                    Recreation.Library -> owner = library()
                    Recreation.Window -> window = windows.open(scope) {}
                    Recreation.Lifetime -> owner.state.startRestoreLifetime { it }
                    Recreation.Hidden -> owner.state.update { it.copy(editions = listOf(first, chosen.copy(categories = setOf(category.id)))) }
                    Recreation.Removed -> owner.state.update { it.copy(editions = listOf(first, chosen.copy(removedAt = Instant.fromEpochMilliseconds(1)))) }
                    Recreation.Missing -> owner.state.update { it.copy(editions = listOf(first)) }
                    Recreation.Stale -> owner.state.update { it.copy(categoriesCurrent = false, updatingPrivacy = true) }
                    Recreation.MadePublic -> owner.state.update { it.copy(categories = listOf(category.copy(hidden = false), other)) }
                    Recreation.Deleted -> owner.state.update {
                        it.copy(categories = listOf(other), editions = listOf(first, chosen.copy(categories = setOf(other.id))))
                    }
                    Recreation.MadeHidden -> owner.state.update { it.copy(categories = categories.map { c -> c.copy(hidden = true) }) }
                    Recreation.LostMembership -> owner.state.update { it.copy(editions = listOf(first, chosen.copy(categories = setOf(category.id)))) }
                    Recreation.Same -> Unit
                }
                runOnIdle { kept = SaveableStateRegistry(saved) { true } }
                onNodeWithContentDescription("Back to library").assertExists()
                if (change == Recreation.Stale) owner.state.update { before }
                onNodeWithContentDescription("Back to library").performClick()
                onNodeWithText("Ch. 41").assertDoesNotExist()
                if (change == Recreation.Same) {
                    onNodeWithText("Ch. 42").assertIsDisplayed()
                    onNodeWithText("Back to editions").performClick()
                    onNodeWithText(filter?.name ?: "Favorites").assertIsSelected()
                    onNodeWithText("Show hidden categories").assertIsSelected()
                    onNodeWithText(other.name).assertExists()
                } else {
                    onNodeWithText("Back to editions").assertDoesNotExist()
                    onNodeWithText("Ch. 42").assertDoesNotExist()
                    onNodeWithText("All").assertIsSelected()
                    onNodeWithText("Show hidden categories").assertIsNotSelected()
                    onNodeWithText(other.name).assertDoesNotExist()
                    if (filter != null) onNodeWithText("Private edition").assertDoesNotExist()
                    if (change != Recreation.MadePublic) onNodeWithText(category.name).assertDoesNotExist()
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun leavingFavoritesKeepsPublicDetailUntilBack() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(first.copy(favorite = true))))
        setContent { Box(Modifier.size(400.dp, 640.dp)) { RenkanApp(library = library) } }
        onNodeWithText("Favorites").performClick()
        onNodeWithText("Standard").performClick()
        library.state.value = rows
        onNodeWithText("Ch. 41").assertIsDisplayed()
        onNodeWithText("Back to editions").performClick()
        onNodeWithText("Favorites").assertIsSelected()
        onNodeWithText("Standard").assertDoesNotExist()
    }

    @Test
    fun leavingOpenCategoryKeepsPublicDetailAfterPrivacyUpdate() =
        leaveCategory(hidden = false, publishUpdating = true)

    @Test
    fun leavingOpenCategoryKeepsPublicDetailWhenPrivacyUpdateIsConflated() =
        leaveCategory(hidden = false, publishUpdating = false)

    @Test
    fun leavingChosenHiddenCategoryRevokesDetailAfterPrivacyUpdate() =
        leaveCategory(hidden = true, publishUpdating = true)

    @Test
    fun leavingChosenHiddenCategoryRevokesDetailWhenPrivacyUpdateIsConflated() =
        leaveCategory(hidden = true, publishUpdating = false)

    private fun leaveCategory(hidden: Boolean, publishUpdating: Boolean) {
        val chosen = LibraryCategory(CategoryId("chosen"), "Chosen", hidden)
        val remaining = if (hidden) setOf(category.id) else emptySet()
        val before = rows.copy(
            categories = if (hidden) listOf(chosen, category) else listOf(chosen),
            editions = listOf(first.copy(categories = remaining + chosen.id)),
        )
        val after = before.copy(listingVersion = 3, editions = listOf(first.copy(categories = remaining)))
        for (reading in listOf(true, false)) runComposeUiTest {
            val library = fixtures.FakeLibrary(before)
            setContent { Box(Modifier.size(400.dp, 700.dp)) { RenkanApp(library = library) } }
            if (hidden) onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Chosen").performClick()
            onNodeWithText("Standard").performClick()
            onNodeWithText("Back to editions").assertIsDisplayed()
            if (reading) {
                onNodeWithText("Ch. 41").performClick()
                onNodeWithContentDescription("Back to library").assertIsDisplayed()
            }
            if (publishUpdating) {
                library.state.value = before.copy(listingVersion = 2, categoriesCurrent = false, updatingPrivacy = true)
                waitForIdle()
                onNodeWithText("Back to editions").assertDoesNotExist()
            }
            library.state.value = after
            waitForIdle()
            if (hidden) {
                if (!reading) onNodeWithText("Back to editions").assertDoesNotExist()
                library.state.value = before.copy(listingVersion = 4)
                waitForIdle()
            }
            if (reading) onNodeWithContentDescription("Back to library").performClick()
            if (hidden) {
                onNodeWithText("Back to editions").assertDoesNotExist()
                onNodeWithText("Standard").assertIsDisplayed()
            } else {
                onNodeWithText("Ch. 41").assertIsDisplayed()
                onNodeWithText("Back to editions").performClick()
                onNodeWithText("Standard").assertDoesNotExist()
            }
            onNodeWithText("Chosen").assertIsSelected()
        }
    }

    @Test
    fun losingHiddenMembershipInReaderPermanentlyRevokesDetail() = runComposeUiTest {
        val hidden = rows.copy(categories = listOf(category), editions = listOf(first.copy(categories = setOf(category.id))))
        val library = fixtures.FakeLibrary(hidden)
        setContent { RenkanApp(library = library) }
        onNodeWithText("Show hidden categories").performClick()
        onNodeWithText("Private").performClick()
        onNodeWithText("Standard").performClick()
        onNodeWithText("Ch. 41").performClick()
        onNodeWithContentDescription("Back to library").assertExists()
        library.state.value = hidden.copy(editions = emptyList())
        waitForIdle()
        library.state.value = hidden
        onNodeWithContentDescription("Back to library").performClick()
        onNodeWithText("Ch. 41").assertDoesNotExist()
        repeat(2) { onNodeWithText("Show hidden categories").performClick() }
        onNodeWithText("Private").performClick()
        onNodeWithText("Standard").assertExists()
        onNodeWithText("Ch. 41").assertDoesNotExist()
    }

    @Test
    fun publicSelectionCannotBecomeHiddenOrReviveAfterStaleRows() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows)
        setContent { RenkanApp(library = library) }
        onNodeWithText("Standard").performClick()
        library.state.value = rows.copy(categories = listOf(category), editions = listOf(first.copy(categories = setOf(category.id))))
        onNodeWithText("Ch. 41").assertDoesNotExist()
        library.state.value = rows
        onNodeWithText("Ch. 41").assertDoesNotExist()
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        library.state.value = rows.copy(categoriesCurrent = false)
        onNodeWithText("Remove from library").assertDoesNotExist()
        library.state.value = rows
        onNodeWithText("Ch. 41").assertDoesNotExist()
    }

    @Test
    fun removedSelectionWithdrawsMenuAndLeavesUndo() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows)
        setContent { RenkanApp(library = library) }
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        val remove = onNodeWithText("Remove from library").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        runOnIdle {
            library.state.value = rows.copy(editions = listOf(second), notice = "Removed", undoableRemoval = first.id)
            remove()
        }
        onNodeWithText("Undo").assertIsDisplayed()
        onNodeWithText("Remove from library").assertDoesNotExist()
        assertEquals(emptyList(), library.calls)
    }

    @Test
    fun detailKeepsKeyboardFocusAcrossTheBreakpoint() = runComposeUiTest {
        val library = fixtures.FakeLibrary(rows)
        val width = mutableStateOf(839.dp)
        setContent { Box(Modifier.size(width.value, 640.dp)) { LibraryScreen(library) } }
        onNodeWithText("Standard").performClick()
        val menu = onNodeWithContentDescription("More actions for Standard").requestFocus()
        width.value = 841.dp
        onNodeWithText("Favorites").assertIsDisplayed()
        onNodeWithText("Recently read").assertDoesNotExist()
        menu.assertIsFocused()
        width.value = 839.dp
        onNodeWithText("Favorites").assertDoesNotExist()
        menu.assertIsFocused()
    }

    @Test
    fun changingRestoreLifetimeWithIdenticalRowsEndsTheVisit() = runComposeUiTest {
        val library = object : LocalLibrary by fixtures.FakeLibrary(rows) {
            override val state = LibraryPublications(rows)
        }
        library.state.startRestoreLifetime { it }
        setContent { RenkanApp(library = library) }
        onNodeWithText("Standard").performClick()
        onNodeWithText("Ch. 41").assertExists()
        library.state.startRestoreLifetime { it }
        onNodeWithText("Ch. 41").assertDoesNotExist()
    }

    @Test
    fun largeTextKeyboardReturnKeepsTheScrolledEditionInView() = runComposeUiTest {
        val editions = List(30) { first.copy(id = EditionId("e$it"), seriesTitle = "Series $it", chapters = if (it == 29) first.chapters else emptyList()) }
        val library = fixtures.FakeLibrary(rows.copy(editions = editions))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = library) }
            }
        }
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Series 29"))
        onNodeWithText("Series 29").assertHeightIsAtLeast(48.dp).requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Ch. 41"))
        onNodeWithText("Ch. 41").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithContentDescription("Back to library").performClick()
        onNodeWithText("Ch. 41").requestFocus().performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Series 29").assertIsDisplayed()
        onNodeWithText("Ch. 41").assertDoesNotExist()
    }

    private val remote = first.copy(
        sourceName = "North", sourceId = SourceInstanceId("north"),
        chapters = fixtures.standard.chapters.take(2).reversed().map { it.copy(listedBySource = true) },
    )

    private inner class Requests(fixture: QueueFixture) : Downloads by DownloadController(fixture.db, fixture.gateway, fixture.queue, fixture.scope) {
        var token: AccountToken? = AccountToken.random()
        var checking: CompletableDeferred<Unit>? = null
        val eligible = MutableStateFlow(remote.chapters.map { it.id })
        val starts = mutableListOf<Triple<AccountConfirmation, ChapterChoice, Int>>()

        override suspend fun account(source: SourceInstanceId): AccountToken? {
            checking?.await()
            return token
        }

        override fun preview(source: SourceInstanceId, choice: ChapterChoice) = eligible

        override fun start(confirmed: AccountConfirmation, choice: ChapterChoice, shownCount: Int) {
            starts += Triple(confirmed, choice, shownCount)
        }
    }

    private fun ComposeUiTest.selectBoth(requests: Requests): LibraryScreenTest.FakeLibrary {
        val library = fixtures.FakeLibrary(rows.copy(readsSources = true, editions = listOf(remote)))
        setContent { RenkanApp(library = library, downloads = requests) }
        onNodeWithText("Standard").performClick()
        onNodeWithText("Ch. 41").performTouchInput { longClick() }
        onNodeWithText("Ch. 42").performClick()
        onNodeWithText("2 selected").assertExists()
        onNodeWithText("Download selected").performClick()
        return library
    }

    @Test
    fun longPressKeepsRowDetailsAndBackClearsSelectionBeforeLeaving() = queueTest {
        val requests = Requests(this)
        val library = fixtures.FakeLibrary(rows.copy(readsSources = true, editions = listOf(remote)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = requests) }
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 42").performTouchInput { longClick() }
            onNode(hasText("Ch. 42") and hasText("2 can't be shown", substring = true)).assertIsOn()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Download selected").assertDoesNotExist()
            onNodeWithText("Ch. 42").assertExists()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Ch. 42").assertDoesNotExist()
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 42").requestFocus().performKeyInput { pressKey(Key.Enter) }
            assertEquals(listOf("open c2"), library.calls)
        }
    }

    @Test
    fun keyboardSelectsAtLargeTextAndUsesTheDisplayedOrderAndPreviewCountOnce() = queueTest {
        val requests = Requests(this)
        requests.eligible.value = listOf(ChapterId("c1"))
        val library = fixtures.FakeLibrary(rows.copy(readsSources = true, editions = listOf(remote)))
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = library, downloads = requests) }
                }
            }
            onNodeWithText("Standard").performClick()
            val list = onNode(hasScrollToNodeAction())
            val select = hasContentDescription("Select Ch. 41 for download")
            list.performScrollToNode(select)
            onNode(select).assertHeightIsAtLeast(48.dp).requestFocus().performKeyInput { pressKey(Key.Enter) }
            list.performScrollToNode(hasText("Ch. 42"))
            onNodeWithText("Ch. 42").requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("2 selected").assertIsDisplayed()
            onNodeWithText("Download selected").assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Adds 1 chapter").assertIsDisplayed()
            val click = onNodeWithText("Download").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            runOnIdle {
                click()
                click()
            }
            waitForIdle()
            val choice: ChapterChoice = ChapterChoice.Selected(remote.id, remote.chapters.map { it.id })
            assertEquals(listOf(Triple(AccountConfirmation(remote.sourceId!!, checkNotNull(requests.token)), choice, 1)), requests.starts)
            assertTrue(library.calls.isEmpty())
        }
    }

    @Test
    fun noEligibleSelectionExplainsWhyDownloadIsDisabled() = queueTest {
        val requests = Requests(this)
        requests.eligible.value = emptyList()
        runComposeUiTest {
            selectBoth(requests)
            onNodeWithText("No chapters to add").assertIsDisplayed()
            onNodeWithText("Download").assertIsNotEnabled()
            onNodeWithText("Already downloaded, in the queue, or no longer listed.").assertExists()
            assertTrue(requests.starts.isEmpty())
        }
    }

    @Test
    fun checkingAndSignedOutRequireExplicitConfirmationAndKeepSelection() = queueTest {
        val requests = Requests(this)
        val gate = CompletableDeferred<Unit>()
        requests.checking = gate
        requests.token = AccountToken.None
        runComposeUiTest {
            selectBoth(requests)
            onNodeWithText("Checking the source account…").assertIsDisplayed()
            onNodeWithText("Download").assertDoesNotExist()
            onNodeWithText("2 selected").assertExists()
            gate.complete(Unit)
            onNodeWithText("North · Signed out").assertIsDisplayed()
            onNodeWithText("Adds 2 chapters").assertExists()
            onNodeWithText("Download signed out").assertExists()
            onNodeWithText("2 selected").assertExists()
            assertTrue(requests.starts.isEmpty())
        }
    }

    @Test
    fun changingBetweenSignedInAccountsRequiresAnotherConfirmation() = queueTest {
        val requests = Requests(this)
        runComposeUiTest {
            selectBoth(requests)
            onNodeWithText("North · Signed in").assertExists()
            requests.token = AccountToken.random()
            onNodeWithText("Download").performClick()
            onNodeWithText("The account changed. Check it again.").assertIsDisplayed()
            onNodeWithText("2 selected").assertExists()
            assertTrue(requests.starts.isEmpty())
            onNodeWithText("Download").performClick()
            waitForIdle()
            assertEquals(requests.token, requests.starts.single().first.token)
        }
    }

    @Test
    fun aCountChangeInTheClickFrameRequiresAnotherConfirmation() = queueTest {
        val requests = Requests(this)
        runComposeUiTest {
            selectBoth(requests)
            onNodeWithText("Adds 2 chapters").assertExists()
            val click = onNodeWithText("Download").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            runOnIdle {
                requests.eligible.value = listOf(ChapterId("c2"))
                click()
            }
            onNodeWithText("Adds 1 chapter").assertIsDisplayed()
            assertTrue(requests.starts.isEmpty())
            onNodeWithText("Download").performClick()
            waitForIdle()
            assertEquals(1, requests.starts.single().third)
        }
    }

    @Test
    fun removingTheEditionInTheClickFrameWithdrawsTheConfirmation() = queueTest {
        val requests = Requests(this)
        runComposeUiTest {
            val library = selectBoth(requests)
            val click = onNodeWithText("Download").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            runOnIdle {
                library.state.value = rows.copy(editions = emptyList())
                click()
            }
            onNodeWithText("Download chapters?").assertDoesNotExist()
            onNodeWithText("Back to editions").assertDoesNotExist()
            assertTrue(requests.starts.isEmpty())
        }
    }

    @Test
    fun selectingInOneEditionCannotSelectInTheOtherPaneOrAnotherTab() = queueTest {
        val requests = Requests(this)
        val other = remote.copy(id = second.id, seriesTitle = "Other", chapters = listOf(
            remote.chapters.first().copy(id = ChapterId("other"), title = "Other chapter"),
        ))
        val library = fixtures.FakeLibrary(rows.copy(readsSources = true, editions = listOf(remote, other)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = requests) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Select Ch. 41 for download").performClick()
            onNodeWithText("1 selected").assertExists()
            onNodeWithText("Other").performClick()
            onNodeWithText("1 selected").assertDoesNotExist()
            onNodeWithContentDescription("Select Other chapter for download").performClick()
            onNodeWithText("History").performClick()
            onNodeWithText("1 selected").assertDoesNotExist()
            assertTrue(requests.starts.isEmpty())
        }
    }

    @Test
    fun onlyVisibleRowsOfALongListingComposeInSourceOrder() = runComposeUiTest {
        val many = remote.copy(chapters = List(5000) { index ->
            remote.chapters.last().copy(id = ChapterId("id$index"), title = "Part ${5000 - index}", translation = "East")
        })
        val library = fixtures.FakeLibrary(rows.copy(editions = listOf(many)))
        setContent { Box(Modifier.size(400.dp, 640.dp)) { LibraryScreen(library) } }
        onNodeWithText("Standard").performClick()
        val top = onNode(hasText("Part 5000") and hasText("East")).fetchSemanticsNode()
        assertTrue(top.boundsInRoot.top < onNodeWithText("Part 4999").fetchSemanticsNode().boundsInRoot.top)
        assertTrue(onAllNodesWithText("Part ", substring = true).fetchSemanticsNodes().size in 2..12)
        onNode(hasScrollToNodeAction()).performScrollToIndex(5002)
        onNodeWithText("Part 1").assertIsDisplayed()
        onNodeWithText("Part 5000").assertDoesNotExist()
        assertTrue(onAllNodesWithText("Part ", substring = true).fetchSemanticsNodes().size in 1..12)
    }

    @Test
    fun retryAfterAnAccountCheckFailsKeepsSelectionAndRequiresConfirmation() = queueTest {
        val requests = Requests(this)
        runComposeUiTest {
            selectBoth(requests)
            onNodeWithText("Adds 2 chapters").assertExists()
            requests.token = null
            onNodeWithText("Download").performClick()
            onNodeWithText("Could not check the source account. Try again.").assertIsDisplayed()
            onNodeWithText("Download").assertDoesNotExist()
            requests.token = AccountToken.random()
            onNodeWithText("Retry").assertHeightIsAtLeast(48.dp).performClick()
            onNodeWithText("2 selected").assertExists()
            onNodeWithText("North · Signed in").assertExists()
            onNodeWithText("Adds 2 chapters").assertExists()
            assertTrue(requests.starts.isEmpty())
            onNodeWithText("Download").performClick()
            waitForIdle()
            assertEquals(requests.token, requests.starts.single().first.token)
        }
    }

    @Test
    fun staleEditionAtConfirmationExplainsTheRefusalAndKeepsThatChoiceDisabled() = queueTest {
        val requests = Requests(this)
        val actions = ChapterDownloads(requests)
        actions.currentEdition = { remote }
        actions.select(remote, remote.chapters.first().id)
        actions.toggle(remote.chapters.last().id)
        actions.askForSelected()
        runComposeUiTest {
            setContent { DownloadConfirmation(actions) }
            val click = onNodeWithText("Download").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            runOnIdle {
                actions.currentEdition = { null }
                click()
            }
            onNodeWithText("The edition changed. Choose the chapters again.").assertIsDisplayed()
            onNodeWithText("Download").assertIsNotEnabled()
            runOnIdle {
                actions.currentEdition = { remote }
                click()
            }
            onNodeWithText("Download").assertIsNotEnabled()
            requests.eligible.value = listOf(remote.chapters.first().id)
            onNodeWithText("The edition changed. Choose the chapters again.").assertIsDisplayed()
            onNodeWithText("Download").assertIsNotEnabled()
            assertTrue(requests.starts.isEmpty())
        }
    }

    @Test
    fun staleEditionBeforePreviewExplainsWhyTheSelectionCannotBeDownloaded() = queueTest {
        val requests = Requests(this)
        val actions = ChapterDownloads(requests)
        val chapter = remote.chapters.first().id
        actions.select(remote, chapter)
        actions.currentEdition = { second }
        runComposeUiTest {
            setContent {
                SelectionBar(actions)
                DownloadConfirmation(actions)
            }
            onNodeWithText("Download selected").performClick()
            onNodeWithText("The edition changed. Choose the chapters again.").assertIsDisplayed()
            onNodeWithText("Download selected").assertIsNotEnabled()
            onNodeWithText("Download chapters?").assertDoesNotExist()
            runOnIdle {
                actions.currentEdition = { remote }
                actions.select(remote, chapter)
            }
            onNodeWithText("The edition changed. Choose the chapters again.").assertDoesNotExist()
            onNodeWithText("Download selected").performClick()
            onNodeWithText("Download chapters?").assertIsDisplayed()
            assertTrue(requests.starts.isEmpty())
        }
    }
}
