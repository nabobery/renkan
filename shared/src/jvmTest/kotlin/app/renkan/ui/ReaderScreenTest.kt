package app.renkan.ui

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.LibraryActivity
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import app.renkan.reader.ReaderView
import app.renkan.reader.VisiblePage
import kotlin.test.Test
import kotlin.test.assertEquals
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
        }
        assertEquals(0, reader.scrolls.size)
    }

    private fun libraryActions(calls: MutableList<String>, activity: LibraryActivity? = null) = ReaderLibraryActions(
        activity = activity,
        enabled = activity == null,
        onRescan = { calls += "rescan" },
        onRelink = { calls += "relink" },
        onCancel = { calls += "cancel" },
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
}
