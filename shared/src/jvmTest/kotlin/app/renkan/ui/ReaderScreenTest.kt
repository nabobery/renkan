package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryQuestion
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.reader.PageTurn
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import app.renkan.reader.ReaderView
import app.renkan.reader.VisiblePage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReaderScreenTest {

    private val showing = ReaderView.Showing(
        pages = listOf(
            VisiblePage(number = 3, top = -500f, height = 900f, tiles = emptyList(), failure = null),
            VisiblePage(number = 4, top = 400f, height = 300f, tiles = emptyList(), failure = "This page can't be read."),
        ),
        notice = "Your place couldn't be saved.",
    )

    @Test
    fun swipingMovesThroughTheChapterAndSettlesOnceTheGestureEnds() {
        val reader = FakeReader("Ch. 7", showing)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            val settledBefore = reader.settles

            onNodeWithContentDescription("Page 3").performTouchInput { swipeUp() }
            waitForIdle()

            assertTrue(reader.scrolls.isNotEmpty() && reader.scrolls.all { it > 0 }, "Swiping up moves forward: ${reader.scrolls}")
            assertTrue(reader.settles > settledBefore)
            val forward = reader.scrolls.size
            onNodeWithContentDescription("Page 3").performTouchInput { swipeDown() }
            waitForIdle()
            assertTrue(reader.scrolls.drop(forward).all { it < 0 }, "Swiping down moves back: ${reader.scrolls}")
        }
        assertTrue(reader.viewports.isNotEmpty() && reader.viewports.last().first > 0)
    }

    @Test
    fun minimizingDuringAContinuousFlingStopsMovementAndSettlementAfterRestore() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithContentDescription("Page 3").performTouchInput { swipeUp(durationMillis = 150) }
        mainClock.advanceTimeBy(64)
        val moved = reader.scrolls.size
        mainClock.advanceTimeByFrame()
        assertTrue(reader.scrolls.size > moved, "The fling was not moving.")
        assertEquals(0, reader.settles)

        val restored = reader.scrolls.size
        reader.view.value = showing.copy(hides = 1)
        mainClock.advanceTimeBy(2_000)
        assertEquals(restored, reader.scrolls.size, "The old fling moved the restored window.")
        assertEquals(0, reader.settles, "The old fling settled after the minimize.")

        mainClock.autoAdvance = true
        onNodeWithContentDescription("Page 3").performTouchInput { swipeUp() }
        waitForIdle()
        assertTrue(reader.scrolls.size > restored)
        assertTrue(reader.settles > 0)
    }

    @Test
    fun mouseWheelMovesThroughTheChapterAndSettlesAfterwards() {
        val reader = FakeReader("Ch. 7", showing)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            val settledBefore = reader.settles

            onNodeWithContentDescription("Page 3").performMouseInput { moveTo(center); scroll(3f) }
            waitForIdle()
            val forward = reader.scrolls.toList()
            val settledAfterForward = reader.settles
            onNodeWithContentDescription("Page 3").performMouseInput { moveTo(center); scroll(-3f) }
            waitForIdle()

            assertTrue(forward.isNotEmpty() && forward.all { it > 0 }, "Scrolling the wheel down moves forward: $forward")
            assertTrue(settledAfterForward > settledBefore, "The wheel's movement was not settled.")
            assertTrue(reader.scrolls.drop(forward.size).let { back -> back.isNotEmpty() && back.all { it < 0 } }, "Scrolling up moves back: ${reader.scrolls}")
            assertTrue(reader.settles > settledAfterForward)
        }
    }

    @Test
    fun aShortNoticeLetsWheelAndDragInputReachTheContinuousChapter() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        val notice = onNodeWithText("Your place couldn't be saved.")
        notice.performMouseInput { moveTo(center); scroll(3f) }
        waitForIdle()
        assertTrue(reader.scrolls.any { it > 0f }, "The notice intercepted the wheel.")
        val beforeDrag = reader.scrolls.size
        notice.performTouchInput {
            down(center)
            repeat(8) { moveBy(Offset(0f, -10f)) }
            up()
        }
        waitForIdle()
        assertTrue(reader.scrolls.drop(beforeDrag).any { it > 0f }, "The notice intercepted the drag.")
        reader.view.value = showing.copy(notice = null, offersReadMark = true)
        val beforeOffer = reader.scrolls.size
        onNodeWithText("Not every page was read in this visit, so this chapter stays unread.").performMouseInput {
            moveTo(center)
            scroll(-3f)
        }
        waitForIdle()
        assertTrue(reader.scrolls.drop(beforeOffer).any { it < 0f })
        assertEquals(0, reader.readMarks)
        onNodeWithText("Mark as read").performClick()
        assertEquals(1, reader.readMarks)
    }

    @Test
    fun aMouseDragCannotMoveOrSettleTheRestoredViewBeforeRecomposition() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        val pages = onNodeWithContentDescription("Page 3")
        pages.performMouseInput { moveTo(center); press(); moveBy(Offset(0f, -40f)) }
        waitForIdle()
        val moved = reader.scrolls.size
        assertTrue(moved > 0)
        mainClock.autoAdvance = false
        reader.view.value = showing.copy(hides = 1)
        pages.performMouseInput { moveBy(Offset(0f, -10f), 0); release() }
        assertEquals(moved, reader.scrolls.size, "The old drag moved the restored view.")
        assertEquals(0, reader.settles, "Releasing the old drag settled the restored view.")
    }

    @Test
    fun closingTheReaderInTheMiddleOfADragSettlesNothing() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        var open by mutableStateOf(true)
        setContent { RenkanTheme(darkTheme = false) { if (open) ReaderScreen(reader, onBack = {}) } }
        val settledBefore = reader.settles
        onNodeWithContentDescription("Page 3").performMouseInput {
            moveTo(center)
            press()
            repeat(4) { moveBy(Offset(0f, -10f), 40) }
        }
        waitForIdle()
        assertTrue(reader.scrolls.any { it > 0f }, "The drag did not move the chapter.")
        open = false
        waitForIdle()
        assertEquals(settledBefore, reader.settles, "Closing mid-drag settled movement the person never let go of.")
    }

    @Test
    fun closingTheReaderInTheMiddleOfASwipeSettlesNothing() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        var open by mutableStateOf(true)
        setContent { RenkanTheme(darkTheme = false) { if (open) ReaderScreen(reader, onBack = {}) } }
        val settledBefore = reader.settles
        val moved = reader.scrolls.size
        onNodeWithContentDescription("Page 3").performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(0f, -20f), 40) }
        }
        waitForIdle()
        assertTrue(reader.scrolls.size > moved, "The swipe did not move the chapter.")
        open = false
        waitForIdle()
        assertEquals(settledBefore, reader.settles, "Closing mid-swipe settled movement the person never let go of.")
    }

    @Test
    fun showingTheReaderAgainInTheMiddleOfASwipeSettlesNothing() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        var open by mutableStateOf(true)
        setContent { RenkanTheme(darkTheme = false) { if (open) ReaderScreen(reader, onBack = {}) } }
        waitForIdle()
        assertEquals(0, reader.settles, "Showing the reader settled scrolling that never happened.")
        val moved = reader.scrolls.size
        onNodeWithContentDescription("Page 3").performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(0f, -20f), 40) }
        }
        waitForIdle()
        assertTrue(reader.scrolls.size > moved, "The swipe did not move the chapter.")
        open = false
        waitForIdle()
        open = true
        waitForIdle()
        assertEquals(0, reader.settles, "Showing the reader again settled a swipe the person never let go of.")
    }

    @Test
    fun draggingWithTheMouseMovesThroughTheChapterBothWaysAndSettlesOnRelease() {
        val reader = FakeReader("Ch. 7", showing)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            val page = onNodeWithContentDescription("Page 3")
            val settledBefore = reader.settles

            page.performMouseInput {
                moveTo(center)
                press()
                repeat(8) { moveBy(Offset(0f, -10f), 40) }
                release()
            }
            waitForIdle()
            val forward = reader.scrolls.toList()
            val settledAfterForward = reader.settles
            page.performMouseInput {
                moveTo(center)
                press()
                repeat(5) { moveBy(Offset(0f, 12f), 40) }
                release()
            }
            waitForIdle()

            assertTrue(forward.isNotEmpty() && forward.all { it > 0 }, "Dragging up moves forward: $forward")
            assertEquals(80f, forward.sum(), "Dragging up 80 pixels moves 80 pixels: $forward")
            assertEquals(settledBefore + 1, settledAfterForward, "Releasing the button settles once.")
            val back = reader.scrolls.drop(forward.size)
            assertTrue(back.isNotEmpty() && back.all { it < 0 }, "Dragging down moves back: $back")
            assertEquals(-60f, back.sum(), "Dragging down 60 pixels moves back 60 pixels: $back")
            assertEquals(settledAfterForward + 1, reader.settles)
        }
    }

    @Test
    fun clickingOrDraggingWithAnotherMouseButtonLeavesTheChapterWhereItIs() {
        val reader = FakeReader("Ch. 7", showing)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            val page = onNodeWithContentDescription("Page 3")
            val settledBefore = reader.settles

            page.performMouseInput { click(center) }
            page.performMouseInput {
                moveTo(center)
                press(MouseButton.Secondary)
                repeat(8) { moveBy(Offset(0f, -10f), 40) }
                release(MouseButton.Secondary)
            }
            waitForIdle()

            assertEquals(emptyList(), reader.scrolls)
            assertEquals(settledBefore, reader.settles)
        }
    }

    @Test
    fun pagesFailuresAndNoticesAreShownWithAWayBack() {
        val reader = FakeReader("Ch. 7", showing)
        var back = 0
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = true) { ReaderScreen(reader, onBack = { back++ }) } }

            onNodeWithText("Ch. 7").assertIsDisplayed()
            onNodeWithContentDescription("Page 3").assertIsDisplayed()
            onNodeWithText("This page can't be read.").assertIsDisplayed()
            onNodeWithText("Your place couldn't be saved.").assertIsDisplayed()
            onNodeWithContentDescription("Back to library").performClick()
        }
        assertEquals(1, back)
    }

    @Test
    fun escapeReturnsToTheLibrary() {
        val reader = FakeReader("Ch. 7", showing)
        var back = 0
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = { back++ }) } }
            waitForIdle()

            onRoot().performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
        }
        assertEquals(1, back)
    }

    @Test
    fun failureAndLoadingOfAPageOpenFarIntoItStayInTheView() {
        val failing = VisiblePage(number = 3, top = -20_000f, height = 30_000f, tiles = emptyList(), failure = "This page changed since it was added.")
        val reader = FakeReader("Ch. 7", ReaderView.Showing(listOf(failing), notice = null))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }

            onNodeWithText("This page changed since it was added.").assertIsDisplayed()
            onNodeWithContentDescription("Page 3").assertIsDisplayed()

            reader.view.value = ReaderView.Showing(listOf(failing.copy(failure = null)), notice = null)
            waitForIdle()

            onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        }
    }

    @Test
    fun chapterThatCannotBeOpenedSaysWhy() {
        val reader = FakeReader("Ch. 7", ReaderView.Failed("Renkan can't open this chapter's file."))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }

            onNodeWithText("Renkan can't open this chapter's file.").assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        }
        assertEquals(0, reader.scrolls.size)
    }

    private fun libraryActions(calls: MutableList<String>, activity: LibraryActivity? = null) = ReaderLibraryActions(
        activity = activity,
        enabled = activity == null,
        onRescan = { calls += "rescan" },
        onRelink = { calls += "relink" },
        onCancel = { calls += "cancel" },
        onUseNewPages = { calls += "new pages" },
    )

    @Test
    fun pagesThatChangedAtTheirSourceAreReplacedOnlyWhenChosen() {
        val problem = ReaderProblem("This chapter's pages changed at their source.", setOf(ReaderAction.Retry, ReaderAction.UseNewPages))
        val reader = FakeReader("Ch. 7", showing.copy(notice = null, problem = problem))
        val calls = mutableListOf<String>()
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}, library = libraryActions(calls)) } }

            assertEquals(emptyList(), calls)
            onNodeWithText("Use new pages").performClick()
        }
        assertEquals(listOf("new pages"), calls)
    }

    @Test
    fun downloadAgainSaysItIsBeingAskedForAndThenWhatCameOfItAndIsTakenOnce() {
        val problem = ReaderProblem("Page 2: This downloaded page is damaged. Download it again to read it.", setOf(ReaderAction.DownloadAgain, ReaderAction.Retry))
        val reader = FakeReader("Ch. 7", showing.copy(notice = null, problem = problem))
        val calls = mutableListOf<String>()
        var pending by mutableStateOf(false)
        var outcome by mutableStateOf<String?>(null)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    ReaderScreen(
                        reader, onBack = {},
                        library = libraryActions(calls).copyWith(onDownloadAgain = { calls += "download again" }, downloadingAgain = pending, downloadAgainOutcome = outcome),
                    )
                }
            }

            onNodeWithText("Download again").performClick()
            pending = true
            onNodeWithText("Asking for the damaged pages…").assertIsDisplayed()
            onNodeWithText("Download again").assertIsNotEnabled()
            pending = false
            outcome = "The damaged pages are queued to download again."
            onNodeWithText("The damaged pages are queued to download again.").assertIsDisplayed()
            onAllNodesWithText("Asking for the damaged pages…").assertCountEquals(0)
        }
        assertEquals(listOf("download again"), calls)
    }

    private fun ReaderLibraryActions.copyWith(onDownloadAgain: () -> Unit, downloadingAgain: Boolean, downloadAgainOutcome: String?) = ReaderLibraryActions(
        activity, enabled, onRescan, onRelink, onCancel, onPreviousChapter, onNextChapter, questionOpen, onUseNewPages,
        onDownloadAgain = onDownloadAgain, downloadingAgain = downloadingAgain, downloadAgainOutcome = downloadAgainOutcome,
    )

    @Test
    fun problemWithPagesOutsideTheViewOffersWhatCanBeDoneFromTheKeyboardToo() {
        val problem = ReaderProblem("Page 9: Renkan couldn't read this page.", setOf(ReaderAction.Retry, ReaderAction.Relink, ReaderAction.Rescan))
        val reader = FakeReader("Ch. 7", showing.copy(notice = null, problem = problem, frame = 5))
        val calls = mutableListOf<String>()
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}, library = libraryActions(calls)) } }

            onNodeWithText("Page 9: Renkan couldn't read this page.").assertIsDisplayed()
            onNodeWithText("Retry").performClick()
            onNodeWithText("Rescan").performClick()
            onNodeWithText("Relink").requestFocus().performKeyInput { pressKey(Key.Enter) }
        }
        assertEquals(1, reader.retries)
        assertEquals(listOf("rescan", "relink"), calls)
        assertTrue(5L in reader.frames, "The drawn frame was not reported: ${reader.frames}")
    }

    @Test
    fun libraryActionInProgressCanBeCancelledAndHoldsBackOtherLibraryActions() {
        val problem = ReaderProblem("Renkan can't open this chapter's file.", setOf(ReaderAction.Retry, ReaderAction.Relink, ReaderAction.Rescan))
        val reader = FakeReader("Ch. 7", showing.copy(notice = null, problem = problem))
        val calls = mutableListOf<String>()
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = true) { ReaderScreen(reader, onBack = {}, library = libraryActions(calls, LibraryActivity.Checking)) } }

            onNodeWithText("Checking files…").assertIsDisplayed()
            onNodeWithText("Rescan").assertIsNotEnabled()
            onNodeWithText("Relink").assertIsNotEnabled()
            onNodeWithText("Cancel").performClick()
        }
        assertEquals(listOf("cancel"), calls)
    }

    @Test
    fun chapterThatCannotBeOpenedOffersARetryAndARelink() {
        val reader = FakeReader("Ch. 7", ReaderView.Failed("Renkan can't open this chapter's file.", setOf(ReaderAction.Retry, ReaderAction.Relink)))
        val calls = mutableListOf<String>()
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}, library = libraryActions(calls)) } }

            onNodeWithText("Retry").performClick()
            onNodeWithText("Relink").performClick()
            onAllNodesWithText("Rescan").assertCountEquals(0)
        }
        assertEquals(1, reader.retries)
        assertEquals(listOf("relink"), calls)
    }

    private fun paged(direction: ReadingDirection, mode: ReadingMode = ReadingMode.SinglePage) = ReaderView.Showing(
        pages = listOf(VisiblePage(number = 4, top = 0f, height = 600f, tiles = emptyList(), failure = null, left = 100f, width = 400f)),
        notice = null,
        mode = mode,
        direction = direction,
    )

    private fun chapterActions(calls: MutableList<String>, previous: Boolean = true, next: Boolean = true) = ReaderLibraryActions(
        activity = null,
        enabled = true,
        onRescan = { calls += "rescan" },
        onRelink = { calls += "relink" },
        onCancel = { calls += "cancel" },
        onPreviousChapter = if (previous) ({ calls += "previous" }) else null,
        onNextChapter = if (next) ({ calls += "next" }) else null,
    )

    @Test
    fun arrowKeysTurnPagesTheWayTheyAreReadAndPageKeysTurnForward() {
        val expected = mapOf(
            ReadingDirection.RightToLeft to listOf(true, false, true, false, true, true, false),
            ReadingDirection.LeftToRight to listOf(false, true, true, false, true, true, false),
            ReadingDirection.TopToBottom to listOf(true, false, true, true, false),
        )
        for ((direction, turns) in expected) {
            val reader = FakeReader("Ch. 7", paged(direction))
            runComposeUiTest {
                setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
                waitForIdle()
                val keys = if (direction == ReadingDirection.TopToBottom) {
                    listOf(Key.DirectionDown, Key.DirectionUp, Key.PageDown, Key.Spacebar, Key.PageUp)
                } else {
                    listOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionDown, Key.DirectionUp, Key.PageDown, Key.Spacebar, Key.PageUp)
                }
                for (key in keys) onRoot().performKeyInput { pressKey(key) }
                waitForIdle()
            }
            assertEquals(turns, reader.turns, "$direction")
            assertEquals(emptyList(), reader.scrolls, "$direction pages do not scroll.")
        }
    }

    @Test
    fun tappingTheOuterThirdsAndSwipingTurnPagesTheWayTheyAreRead() {
        for (direction in listOf(ReadingDirection.RightToLeft, ReadingDirection.LeftToRight, ReadingDirection.TopToBottom)) {
            val reader = FakeReader("Ch. 7", paged(direction))
            runComposeUiTest {
                setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
                val pages = onNodeWithContentDescription("Page 4").onParent()
                pages.performTouchInput { click(if (direction == ReadingDirection.TopToBottom) Offset(centerX, height * 0.9f) else Offset(width * 0.1f, centerY)) }
                pages.performTouchInput { click(center) }
                pages.performTouchInput { click(if (direction == ReadingDirection.TopToBottom) Offset(centerX, height * 0.1f) else Offset(width * 0.9f, centerY)) }
                waitForIdle()
                val tapped = reader.turns.toList()
                when (direction) {
                    ReadingDirection.RightToLeft -> pages.performTouchInput { swipeRight() }
                    ReadingDirection.LeftToRight -> pages.performTouchInput { swipeLeft() }
                    ReadingDirection.TopToBottom -> pages.performTouchInput { swipeUp() }
                }
                waitForIdle()
                assertEquals(
                    when (direction) {
                        ReadingDirection.RightToLeft -> listOf(true, false)
                        ReadingDirection.LeftToRight -> listOf(false, true)
                        ReadingDirection.TopToBottom -> listOf(true, false)
                    },
                    tapped,
                    "$direction taps",
                )
                assertEquals(listOf(true), reader.turns.drop(tapped.size), "$direction swipe")
            }
            assertEquals(emptyList(), reader.scrolls)
        }
    }

    @Test
    fun wheelTurnsOnceEachNotchAfterAPause() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            val pages = onNodeWithContentDescription("Page 4").onParent()

            pages.performMouseInput { moveTo(center); scroll(0.4f) }
            waitForIdle()
            assertEquals(emptyList(), reader.turns, "Part of a notch does not turn.")
            pages.performMouseInput { scroll(0.7f); scroll(1f); scroll(1f) }
            waitForIdle()
            assertEquals(listOf(true), reader.turns, "A burst of wheel movement turns once.")
            pages.performMouseInput { advanceEventTime(1_000); scroll(-1f) }
            waitForIdle()
            assertEquals(listOf(true, false), reader.turns)
        }
        assertEquals(emptyList(), reader.scrolls)
    }

    @Test
    fun aPartialNotchCannotTurnTheRestoredViewBeforeRecomposition() = runComposeUiTest {
        val view = paged(ReadingDirection.TopToBottom)
        val reader = FakeReader("Ch. 7", view)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        val pages = onNodeWithContentDescription("Page 4").onParent()
        pages.performMouseInput { moveTo(center); scroll(0.4f) }
        waitForIdle()
        mainClock.autoAdvance = false
        reader.view.value = view.copy(hides = 1)
        pages.performMouseInput { scroll(0.7f) }
        assertEquals(emptyList(), reader.turns, "The old wheel handler turned the restored view.")
    }

    @Test
    fun partOfANotchWhileHiddenDoesNotCountAfterTheRestore() = runComposeUiTest {
        val hidden = paged(ReadingDirection.TopToBottom).copy(hides = 1, hidden = true)
        val reader = FakeReader("Ch. 7", hidden)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        val pages = onNodeWithContentDescription("Page 4").onParent()

        pages.performMouseInput { moveTo(center); scroll(0.4f) }
        waitForIdle()
        reader.view.value = hidden.copy(hidden = false)
        waitForIdle()
        pages.performMouseInput { scroll(0.7f) }
        waitForIdle()
        assertEquals(emptyList(), reader.turns, "Part of a notch gathered while hidden turned the page.")
        pages.performMouseInput { scroll(0.4f) }
        waitForIdle()
        assertEquals(listOf(true), reader.turns)
    }

    @Test
    fun aSwipeStartedWhileHiddenCannotTurnBeforeRestoreRecomposition() = runComposeUiTest {
        val hidden = paged(ReadingDirection.TopToBottom).copy(hides = 1, hidden = true)
        val reader = FakeReader("Ch. 7", hidden)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        val pages = onNodeWithContentDescription("Page 4").onParent()

        pages.performTouchInput { down(center); moveBy(Offset(0f, -height * 0.2f)) }
        waitForIdle()
        mainClock.autoAdvance = false
        reader.view.value = hidden.copy(hidden = false)
        pages.performTouchInput { moveBy(Offset(0f, -height * 0.2f)); up() }
        assertEquals(emptyList(), reader.turns, "A swipe begun while hidden turned the page.")
    }

    @Test
    fun partOfANotchOrASwipeBeforeAMinimizeDoesNotCountAfterTheRestore() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.TopToBottom))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            val pages = onNodeWithContentDescription("Page 4").onParent()

            pages.performMouseInput { moveTo(center); scroll(0.4f) }
            waitForIdle()
            reader.view.value = paged(ReadingDirection.TopToBottom).copy(hides = 1)
            waitForIdle()
            pages.performMouseInput { scroll(0.7f) }
            waitForIdle()
            assertEquals(emptyList(), reader.turns, "Part of a notch from before the minimize turned the page.")
            pages.performMouseInput { scroll(0.4f) }
            waitForIdle()
            assertEquals(listOf(true), reader.turns, "A whole notch after the restore did not turn.")

            pages.performTouchInput { down(center); moveBy(Offset(0f, -height * 0.2f)) }
            waitForIdle()
            reader.view.value = paged(ReadingDirection.TopToBottom).copy(hides = 2)
            waitForIdle()
            pages.performTouchInput { moveBy(Offset(0f, -height * 0.2f)); up() }
            waitForIdle()
            assertEquals(listOf(true), reader.turns, "A swipe begun before the minimize turned the page.")
        }
        assertEquals(emptyList(), reader.scrolls)
    }

    @Test
    fun turningPastEitherEndOpensTheNeighbouringChapter() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.LeftToRight)).apply {
            turnResults += listOf(PageTurn.PastEnd, PageTurn.PastStart, PageTurn.Arrived)
        }
        val calls = mutableListOf<String>()
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}, library = chapterActions(calls)) } }
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
            onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
        }
        assertEquals(listOf("next", "previous"), calls)
    }

    @Test
    fun chapterButtonsOpenTheNeighbouringChaptersAndKeysStillTurnAfterwards() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft))
        val calls = mutableListOf<String>()
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}, library = chapterActions(calls, previous = false)) } }

            onNodeWithContentDescription("Previous chapter").assertIsNotEnabled()
            onNodeWithContentDescription("Next chapter").performClick()
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
            waitForIdle()
        }
        assertEquals(listOf("next"), calls)
        assertEquals(listOf(true), reader.turns, "The pages lost the keyboard after the button.")
    }

    @Test
    fun dismissingReadingModeKeepsTheViewportAndReturnsInputWithoutMovingOrSettling() {
        for (view in listOf(showing, paged(ReadingDirection.RightToLeft))) {
            val reader = FakeReader("Ch. 7", view.copy(frame = 37))
            val calls = mutableListOf<String>()
            runComposeUiTest {
                setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, { calls += "back" }, library = chapterActions(calls)) } }
                waitForIdle()
                val viewports = reader.viewports.toList()
                val settles = reader.settles
                assertTrue(viewports.isNotEmpty())
                val pages = onNodeWithContentDescription("Page ${view.pages.first().number}").onParent()
                repeat(3) { attempt ->
                    onNodeWithContentDescription("Reading mode").requestFocus().performKeyInput { pressKey(Key.Enter) }
                    onNodeWithText("Layout").assertIsDisplayed()
                    onNodeWithText("Reading direction").assertIsDisplayed()
                    val close = onNodeWithText("Close")
                    when (attempt) {
                        0 -> close.performClick()
                        1 -> onNode(isDialog()).performTouchInput { click(Offset(width * 0.1f, height * 0.25f)) }
                        else -> close.assertIsFocused().performKeyInput {
                            pressKey(Key.PageDown)
                            pressKey(Key.PageUp)
                            pressKey(Key.Escape)
                        }
                    }
                    onNodeWithText("Layout").assertDoesNotExist()
                    pages.assertIsFocused()
                    assertEquals(viewports, reader.viewports)
                    assertEquals(settles, reader.settles)
                    assertEquals(emptyList(), reader.scrolls)
                    assertEquals(emptyList(), reader.turns)
                    assertEquals(emptyList(), reader.layouts)
                    assertEquals(emptyList(), calls)
                    assertEquals(setOf(37L), reader.frames.toSet())
                }
                onRoot().performKeyInput { pressKey(Key.PageDown) }
                waitForIdle()
                if (view.mode == ReadingMode.Continuous) {
                    assertEquals(listOf(viewports.last().second * 0.9f), reader.scrolls)
                } else {
                    assertEquals(listOf(true), reader.turns)
                }
            }
        }
    }

    @Test
    fun aLibraryQuestionReplacesTheSheetAndReturnsFocusWhenCancelled() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft))
        val answers = mutableListOf<Boolean>()
        var asking by mutableStateOf(false)
        setContent {
            RenkanTheme(darkTheme = false) {
                ReaderScreen(reader, {}, library = ReaderLibraryActions(null, true, {}, {}, {}, questionOpen = asking))
                if (asking) {
                    QuestionDialog(LibraryQuestion("Update chapters?", "The files changed.", "Update", "Cancel") {
                        answers += it
                        asking = false
                    })
                }
            }
        }
        val mode = onNodeWithContentDescription("Reading mode")
        val next = onNodeWithContentDescription("Next chapter")
        val bounds = next.getBoundsInRoot()
        mode.performClick()
        onNodeWithText("Layout").assertIsDisplayed()
        asking = true
        onNodeWithText("Layout").assertDoesNotExist()
        mode.assertIsNotEnabled()
        assertEquals(bounds, next.getBoundsInRoot())
        onNodeWithText("Cancel").performClick()
        mode.assertIsEnabled()
        onNodeWithText("Layout").assertDoesNotExist()
        onNodeWithContentDescription("Page 4").onParent().assertIsFocused()
        assertEquals(listOf(false), answers)
        assertEquals(emptyList(), reader.layouts)
        assertEquals(emptyList(), reader.turns)
    }

    @Test
    fun controlsCannotReportAFrameWhenTheReaderHasNotBeenDrawn() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.LeftToRight).copy(frame = 42))
        var draw by mutableStateOf(false)
        setContent {
            RenkanTheme(darkTheme = true) {
                ReaderScreen(reader, {}, Modifier.drawWithContent { if (draw) drawContent() })
            }
        }
        onNodeWithContentDescription("Reading mode").performClick()
        onNodeWithText("Close").performClick()
        waitForIdle()
        assertEquals(emptyList(), reader.frames)
        draw = true
        waitForIdle()
        assertEquals(setOf(42L), reader.frames.toSet())
    }

    @Test
    fun continuousKeysKeepTheirStepsAndSettleEachMove() = runComposeUiTest {
        val reader = FakeReader("Ch. 7", showing)
        setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
        waitForIdle()
        val settles = reader.settles
        val height = reader.viewports.last().second
        for (key in listOf(Key.DirectionDown, Key.DirectionUp, Key.PageDown, Key.PageUp, Key.Spacebar)) {
            onRoot().performKeyInput { pressKey(key) }
        }
        waitForIdle()
        assertEquals(listOf(0.1f, -0.1f, 0.9f, -0.9f, 0.9f).map { it * height }, reader.scrolls)
        assertEquals(settles + 5, reader.settles)
    }

    @Test
    fun theTopBarShowsOnlyTheVisiblePagesWithoutResizingTheReader() {
        for (screen in listOf(Density(1f), Density(2.625f, 2f))) {
            val reader = FakeReader("Ch. 7")
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalDensity provides screen) {
                        RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) }
                    }
                }
                waitForIdle()
                val viewport = reader.viewports.toList()
                assertTrue(viewport.isNotEmpty())
                reader.view.value = showing
                onNodeWithText("Pages 3–4").assertIsDisplayed()
                reader.view.value = paged(ReadingDirection.LeftToRight)
                onNodeWithText("Page 4").assertIsDisplayed()
                onNodeWithText("Pages 3–4").assertDoesNotExist()
                assertEquals(viewport, reader.viewports, "Page numbers changed the viewport at $screen")
            }
        }
    }

    @Test
    fun pageNumbersFitAtTripleTextSizeAndTheChapterTitleRemainsAccessible() = runDesktopComposeUiTest(width = 360, height = 664) {
        val reader = FakeReader("Ch. 7", showing)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 3f)) {
                RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}, library = chapterActions(mutableListOf())) }
            }
        }
        val indicator = onNodeWithText("Pages 3–4").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        indicator.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        val layout = layouts.single()
        assertFalse(layout.hasVisualOverflow, "Page numbers overflowed ${layout.size} at ${layout.layoutInput.style.fontSize}")
        assertFalse(layout.isLineEllipsized(0))
        indicator.assertHeightIsAtLeast(42.dp)
        onNodeWithContentDescription(reader.title).assertIsDisplayed()
        onNodeWithText(reader.title).assertDoesNotExist()
        assertEquals(listOf(360 to 600), reader.viewports)
    }

    @Test
    fun largeTypeKeepsTheSheetAndStackedRecoveryActionsReachable() = runDesktopComposeUiTest(width = 360, height = 360) {
        val problem = ReaderProblem("The downloaded page is damaged.", setOf(ReaderAction.Retry, ReaderAction.DownloadAgain))
        val reader = FakeReader("A long chapter title ".repeat(8))
        val calls = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f), LocalLayoutDirection provides LayoutDirection.Rtl) {
                RenkanTheme(darkTheme = true) {
                    ReaderScreen(reader, {}, library = libraryActions(calls, LibraryActivity.Checking))
                }
            }
        }
        waitForIdle()
        val viewport = reader.viewports.toList()
        assertTrue(viewport.isNotEmpty())
        reader.view.value = showing.copy(
            pages = showing.pages.map { it.copy(top = it.top - 200f, bottom = it.bottom - 200f) },
            problem = problem,
            offersReadMark = true,
            claimedPage = 3,
        )
        onNodeWithText("Pages 3–4").assertIsDisplayed()
        assertEquals(viewport, reader.viewports)
        onNodeWithContentDescription("Reading mode").performClick()
        onNodeWithText("Top to bottom").performScrollTo().assertIsDisplayed().assertIsSelected()
        onNodeWithText("Close").performClick()
        val overlay = onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyDescendant(hasText(problem.message)),
        )
        fun scrollOffset() = overlay.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scrollOffset()
        onNodeWithText(problem.message).performMouseInput { moveTo(center); scroll(3f) }
        waitForIdle()
        assertTrue(scrollOffset() > before)
        assertEquals(emptyList(), reader.scrolls)
        for (label in listOf("Retry", "Download again", "Mark as read", "Not now", "Your place couldn't be saved.", "Cancel")) {
            onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        onNodeWithText("Go to page 3").assertDoesNotExist()
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel"), calls)
    }

    @Test
    fun readingModeSheetChoosesTheLayoutAndDirectionAndGivesTheKeyboardBackToThePages() {
        val reader = FakeReader("Ch. 7", showing)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }

            onNodeWithContentDescription("Reading mode").performClick()
            onNodeWithText("Continuous").assertIsSelected()
            onNodeWithText("Top to bottom").assertIsSelected()
            onNodeWithText("Right to left").assertIsNotEnabled()
            onNodeWithText("Two pages").performClick()
            waitForIdle()
            reader.view.value = paged(ReadingDirection.RightToLeft, ReadingMode.TwoPages)
            waitForIdle()

            onNodeWithContentDescription("Reading mode").performClick()
            onNodeWithText("Two pages").assertIsSelected()
            onNodeWithText("Right to left").assertIsSelected()
            onNodeWithText("Left to right").performClick()
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
            waitForIdle()

            onNodeWithContentDescription("Reading mode").performClick()
            onNodeWithText("Continuous").performClick()
            waitForIdle()
        }
        assertEquals(
            listOf(
                ReadingMode.TwoPages to ReadingDirection.RightToLeft,
                ReadingMode.TwoPages to ReadingDirection.LeftToRight,
                ReadingMode.Continuous to ReadingDirection.TopToBottom,
            ),
            reader.layouts,
        )
        assertEquals(listOf(true), reader.turns, "The pages lost the keyboard after the sheet.")
    }

    @Test
    fun retryGivesTheKeyboardBackToThePages() {
        val problem = ReaderProblem("Page 9: Renkan couldn't read this page.", setOf(ReaderAction.Retry))
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft).copy(problem = problem))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            onNodeWithText("Retry").performClick()
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
        }
        assertEquals(1, reader.retries)
        assertEquals(listOf(true), reader.turns)
    }

    @Test
    fun readMarkIsOfferedWithoutHoldingUpReadingAndGivesTheKeyboardBackToThePages() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            onAllNodesWithText("Mark as read").assertCountEquals(0)

            reader.view.value = paged(ReadingDirection.RightToLeft).copy(offersReadMark = true, frame = 1)
            onNodeWithText("Mark as read").assertIsDisplayed()
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
            assertEquals(listOf(true), reader.turns)
            assertEquals(0, reader.readMarks)

            onNodeWithText("Mark as read").performClick()
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
        }
        assertEquals(1, reader.readMarks)
        assertEquals(listOf(true, true), reader.turns)
    }

    @Test
    fun readMarkOfferIsReachedByKeyboardAndDismissingItGivesTheKeyboardBackToThePages() {
        val offered = paged(ReadingDirection.TopToBottom).copy(offersReadMark = true)
        val reader = FakeReader("Ch. 7", offered)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText("Mark as read").assertIsFocused()

            onNodeWithText("Not now").performClick()
            waitForIdle()
            assertEquals(1, reader.declinedReadMarks)
            reader.view.value = offered.copy(offersReadMark = false, frame = 1)
            onAllNodesWithText("Mark as read").assertCountEquals(0)
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
            assertEquals(listOf(true), reader.turns)
        }
        assertEquals(0, reader.readMarks)
    }

    @Test
    fun thePlaceTheOtherAppStoppedOnIsOfferedAtTheStartOfAChapter() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft).copy(claimedPage = 6))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            waitForIdle()
            onNodeWithText("The other app stopped on page 6.").assertIsDisplayed()
            onNodeWithText("Go to page 6").assertIsDisplayed()
            onNodeWithText("Not now").assertIsDisplayed()
        }
        assertEquals(0, reader.claimedGoes)
        assertEquals(0, reader.declinedClaimedPlaces)
    }

    @Test
    fun goingToTheClaimedPageGoesThereAndGivesTheKeyboardBackToThePages() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.RightToLeft).copy(claimedPage = 6))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            waitForIdle()
            onNodeWithText("Go to page 6").performClick()
            waitForIdle()
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
        }
        assertEquals(1, reader.claimedGoes)
        assertEquals(0, reader.declinedClaimedPlaces)
        assertEquals(listOf(true), reader.turns)
    }

    @Test
    fun decliningTheClaimedPageTakesTheOfferAwayAndGivesTheKeyboardBackToThePages() {
        val offered = paged(ReadingDirection.TopToBottom).copy(claimedPage = 6)
        val reader = FakeReader("Ch. 7", offered)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            waitForIdle()
            onNodeWithText("Not now").performClick()
            waitForIdle()
            assertEquals(1, reader.declinedClaimedPlaces)
            reader.view.value = offered.copy(claimedPage = null, frame = 1)
            onAllNodesWithText("The other app stopped on page 6.").assertCountEquals(0)
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
        }
        assertEquals(0, reader.claimedGoes)
        assertEquals(listOf(true), reader.turns)
    }

    @Test
    fun aChapterWithoutAClaimedPageOffersNothingOfTheSort() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.TopToBottom))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            waitForIdle()
            onAllNodesWithText("The other app stopped on page 6.").assertCountEquals(0)
            onAllNodesWithText("Go to page 6").assertCountEquals(0)
            onAllNodesWithText("Not now").assertCountEquals(0)
        }
    }

    @Test
    fun theReadMarkOfferWinsWhenTheClaimedPageCouldBeOfferedToo() {
        val reader = FakeReader("Ch. 7", paged(ReadingDirection.TopToBottom).copy(offersReadMark = true, claimedPage = 6))
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) } }
            waitForIdle()
            onNodeWithText("Mark as read").assertIsDisplayed()
            onAllNodesWithText("The other app stopped on page 6.").assertCountEquals(0)
            onAllNodesWithText("Go to page 6").assertCountEquals(0)
        }
    }

    @Test
    fun labelsOfASpreadSitOverTheirOwnPagesInAnInterfaceReadRightToLeft() {
        for (direction in listOf(ReadingDirection.RightToLeft, ReadingDirection.LeftToRight)) {
            val spread = ReaderView.Showing(
                pages = listOf(
                    VisiblePage(number = 5, top = 0f, height = 300f, tiles = emptyList(), failure = "Page five can't be read.", left = 300f, width = 300f),
                    VisiblePage(number = 6, top = 0f, height = 300f, tiles = emptyList(), failure = "Page six can't be read.", left = 0f, width = 300f),
                ),
                notice = null,
                mode = ReadingMode.TwoPages,
                direction = direction,
            )
            val reader = FakeReader("Ch. 7", spread)
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        RenkanTheme(darkTheme = false) { ReaderScreen(reader, onBack = {}) }
                    }
                }
                waitForIdle()
                fun leftAndRight(node: androidx.compose.ui.test.SemanticsNodeInteraction) = node.getBoundsInRoot().let { bounds ->
                    with(density) { bounds.left.toPx() to bounds.right.toPx() }
                }
                onNodeWithText("Pages 5–6").assertIsDisplayed()
                val (fiveLeft, fiveRight) = leftAndRight(onNodeWithContentDescription("Page 5"))
                val (sixLeft, sixRight) = leftAndRight(onNodeWithContentDescription("Page 6"))
                val (textLeft, textRight) = leftAndRight(onNodeWithText("Page five can't be read."))

                assertTrue(kotlin.math.abs(fiveLeft - 300f) <= 1 && kotlin.math.abs(fiveRight - 600f) <= 1, "$direction: page 5 is labelled at $fiveLeft to $fiveRight")
                assertTrue(kotlin.math.abs(sixLeft) <= 1 && kotlin.math.abs(sixRight - 300f) <= 1, "$direction: page 6 is labelled at $sixLeft to $sixRight")
                assertTrue(textLeft >= 299f && textRight <= 601f, "$direction: page 5's message is at $textLeft to $textRight")
            }
        }
    }
}
