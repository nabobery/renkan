package app.renkan.backup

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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.catalog.proto
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.libraryRows
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.ui.BackupScreen
import app.renkan.ui.RenkanApp
import app.renkan.ui.RenkanTheme
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalTestApi::class)
class MergeScreenTest {
    private val stored: Fields = {
        category("private-Secret", 1) { varint(900, 1) }
        category("Open", 2)
        source(7, "Site")
        series(7, "S") { text(3, "Shown"); chapter("c") { float(9, 1f); varint(5, 1) } }
        series(7, "H") { text(3, "private-Title"); varint(17, 1); chapter("h") }
    }

    private val later: Fields = {
        category("private-Secret", 1) { varint(900, 1) }
        category("Open", 2)
        source(7, "Site")
        source(8, "Second")
        source(9, "private-Source")
        series(7, "S") { text(3, "Renamed"); chapter("c") { float(9, 1f); varint(5, 0); varint(4, 1); varint(6, 2) } }
        series(7, "H") { text(3, "private-Title"); varint(17, 1); chapter("h") { varint(4, 1) } }
        series(8, "N") { text(3, "New") }
        series(9, "P") { text(3, "private-Other"); varint(17, 1) }
    }

    private fun withWindow(before: Fields = stored, probe: MergeProbe = MergeProbe(), rows: Array<String> = emptyArray(), block: suspend (RestoreFixture, String) -> Unit) = libraryTest { path ->
        seed(path, fields = before)
        if (rows.isNotEmpty()) rawExecute(path, *rows)
        val f = RestoreFixture(path, available = 1L shl 30, merge = probe.policy)
        try {
            f.ready()
            block(f, path)
        } finally {
            f.end()
        }
    }

    /**
     * Scrolls to [text], trying again until the screen shows it, since a frame the test waited for may not be composed yet.
     * Reports the last failed scroll once the wait runs out.
     */
    private fun ComposeUiTest.find(text: String): SemanticsNodeInteraction {
        var failure: Throwable? = null
        try {
            waitUntil(timeoutMillis = 10_000) {
                failure = runCatching { onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true)) }.exceptionOrNull()
                failure == null
            }
        } catch (timeout: ComposeTimeoutException) {
            throw failure?.apply { addSuppressed(timeout) } ?: timeout
        }
        return onNodeWithText(text, substring = true)
    }

    private fun ComposeUiTest.await(w: RestoreWindow, isReached: (MergeFrame) -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { w.frame.value.merge?.let(isReached) == true }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
    }

    private fun ComposeUiTest.awaitFocus(text: String) {
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText(text).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.Focused) == true
        }
    }

    private fun ComposeUiTest.pick(w: RestoreWindow) {
        onNodeWithText("Choose a file").performClick()
        waitUntil(timeoutMillis = 10_000) { w.frame.value.state is BackupState.AppNeeded || w.frame.value.merge?.collections != null }
        if (w.frame.value.state is BackupState.AppNeeded) {
            awaitText("Komikku")
            onNodeWithText("Komikku").performClick()
        }
        await(w) { it.collections != null }
    }

    private fun ComposeUiTest.answerAndCompare(w: RestoreWindow) {
        find("Collection 1").performClick()
        find("Yes, from the same library").performClick()
        find("Yes, from the same device").performClick()
        find("Compare").performClick()
        await(w) { it.stage == MergeStage.Compared && it.isSettled() }
    }

    /** Everything a reader of the screen can get, also from what is merged into a parent. */
    private fun ComposeUiTest.allText(): String {
        fun SemanticsNode.texts(): List<String> = listOfNotNull(
            config.getOrNull(SemanticsProperties.Text)?.joinToString(), config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(),
            config.getOrNull(SemanticsProperties.EditableText)?.text, config.getOrNull(SemanticsProperties.StateDescription),
        ) + children.flatMap { it.texts() }
        return onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().flatMap { it.texts() }.joinToString("\n")
    }

    private fun ComposeUiTest.wholeScreen(expected: String, notice: String = "This is only a comparison. Nothing was imported."): String {
        val status = assertOnlyNotice(notice)
        val list = onNode(hasScrollToNodeAction())
        val count = list.fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount
        val text = StringBuilder(allText())
        for (at in 0 until count) {
            list.performScrollToIndex(at)
            assertEquals(status, assertOnlyNotice(notice))
            text.append('\n').append(allText())
        }
        assertTrue(expected in text, expected)
        return text.toString()
    }

    @Test
    fun thePersonAnswersComparesAndChoosesWithoutAWrite() = withWindow { f, path ->
        val before = libraryRows(path)
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            awaitText("Nothing was imported. Say where the file belongs.")
            find("Collection 1").assertIsNotSelected()
            find("A new collection of its own").assertIsNotSelected()
            find("1 source that no listed title uses").assertExists()
            find("Compare").assertIsNotEnabled()
            find("Collection 1").performClick()
            find("Yes, from the same library")
            onAllNodesWithText("No, or I don't know")[0].performClick()
            find("Choose a new collection instead").assertExists()
            find("Compare").assertIsNotEnabled()
            find("Yes, from the same library").performClick()
            find("Compare").assertIsNotEnabled()
            find("Yes, from the same device").performClick()
            find("Compare").assertIsEnabled().performClick()
            await(w) { it.stage == MergeStage.Compared && it.isSettled() }
            awaitText("This is only a comparison. Nothing was imported.")
            awaitFocus("What to include")
            find("Your library would change like this.").assertExists()
            find("Change 1 title hidden here").assertIsOff().performClick()
            await(w) { it.choices.changesHidden && it.isSettled() }
            find("Change 1 title hidden here").assertIsOn()
            find("Use the title in the file: “Renamed”").assertIsOff().performClick()
            await(w) { it.choices.items.isNotEmpty() && it.isSettled() }
            find("Show chapters that differ in Shown").performClick()
            await(w) { it.chapters != null }
            find("Chapter 1: Mark as read in the other app and set the place to page 3").assertIsOff()
            find("Chapter 1: Remove the bookmark").assertIsOff().performClick()
            await(w) { it.choices.items.size == 2 && it.isSettled() }
            find("Chapter 1: Remove the bookmark").assertIsOn()
            find("Chapter 1: Mark as read in the other app and set the place to page 3").assertIsOff()
            assertEquals(setOf<MergeItem>(MergeItem.Title(0, TitleValue.Title), MergeItem.Bookmark(0, 0)), w.frame.value.merge!!.choices.items)
            assertFalse(Q in w.frame.value.merge!!.choices.groups)
            assertFalse("private-" in wholeScreen("Remove the bookmark"))
            find("Review import").assertIsEnabled()
            assertTrue(onAllNodesWithText("Confirm import").fetchSemanticsNodes().isEmpty())
            find("Change these answers").performClick()
            find("Yes, from the same device").assertIsSelected()
            assertTrue(onAllNodesWithText("What would happen").fetchSemanticsNodes().isEmpty())
        }
        assertEquals(before, libraryRows(path))
        assertEquals(0, f.driver.writes)
    }

    @Test
    fun aReviewedImportIsConfirmedOnTheScreenAndItsReceiptShows() = withWindow { f, _ ->
        f.driver.seesMerges = true
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            awaitText("Check what would change, then confirm the import. Nothing was imported yet.")
            find("Keep the file").assertExists()
            find("Go back").performClick()
            await(w) { it.step == MergeStep.Choosing }
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            assertFalse("private-" in wholeScreen("Confirm import", "Check what would change, then confirm the import. Nothing was imported yet."))
            find("Confirm import").performClick()
            waitUntil(timeoutMillis = 10_000) { w.status.value.let { it is RestoreStatus.Imported && it.isMerge } }
            find("Merged into your library.").assertExists()
            find("Titles ·").assertExists()
            assertFalse("private-" in wholeScreen("Merged into your library.", "Last import · ${(w.status.value as RestoreStatus.Imported).at}"))
        }
        assertEquals(1, f.driver.writes)
    }

    @Test
    fun aReviewThatChangesNothingSaysSoAndOffersToLookAgain() = withWindow { f, path ->
        val before = libraryRows(path)
        val w = f.window(proto(stored))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            assertTrue(onAllNodesWithText("Review import").fetchSemanticsNodes().isEmpty())
            find("Check again").performClick()
            await(w) { it.step == MergeStep.Checked }
            awaitText("Your library was checked again. There is nothing to import.")
            find("Check again").assertIsEnabled()
        }
        assertEquals(before, libraryRows(path))
    }

    @Test
    fun anImportTheLibraryTurnedDownSaysWhyAndKeepsTheEarlierOne() = withWindow { f, path ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            app.renkan.library.storage.rawExecute(path, "UPDATE series SET title = 'Other' WHERE title = 'Shown'")
            find("Confirm import").performClick()
            waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.NotMerged }
            assertOnlyNotice("Your library changed after the review, so nothing was imported.")
            find("Earlier import").assertExists()
        }
    }

    @Test
    fun cancellingAFilePickKeepsThePreviousReceiptOutOfTheNotice() = withWindow { f, _ ->
        cancelPickAfter(f, "Last import · ${checkNotNull(f.controller.outcome.value.last).at}")
    }

    @Test
    fun cancellingAFilePickKeepsThePreviousRefusalOutOfTheNotice() = withWindow { f, path ->
        withTimeout(10_000) {
            val w = f.opened(later)
            w.comparedWith()
            val reviewed = w.reviewedMerge()
            rawExecute(path, "UPDATE series SET title = 'Other' WHERE title = 'Shown'")
            reviewed.confirm()
            w.status.first { it is RestoreStatus.NotMerged }
        }
        cancelPickAfter(f, "Your library changed after the review, so nothing was imported.")
    }

    private fun cancelPickAfter(f: RestoreFixture, notice: String) {
        val w = f.controller.openWindow { if (it.claim()) awaitCancellation() else null }
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            assertOnlyNotice(notice)
            onNodeWithText("Choose a file").performClick()
            awaitText("Waiting for a file…")
            onNodeWithText("Cancel").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { w.frame.value.state == BackupState.Idle() }
            assertOnlyNotice("No backup is open.")
            find(notice).assertExists()
        }
    }

    @Test
    fun anUnreadableResultShowsTheEarlierImportApart() = withWindow { f, _ ->
        f.driver.seesMerges = true
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            f.driver.afterCommit = {
                f.driver.refuseReceipt = true
                throw java.io.IOException()
            }
            find("Confirm import").performClick()
            waitUntil(timeoutMillis = 10_000) { w.status.value == RestoreStatus.Unknown }
            find("The import result could not be read.").assertExists()
            val receipt = find("Earlier import").fetchSemanticsNode()
            assertEquals(null, receipt.config.getOrNull(SemanticsProperties.LiveRegion))
            val unresolved = wholeScreen("Earlier import", "The import result could not be read, so no new import can start.")
            assertFalse("Choose a file" in unresolved || "Confirm import" in unresolved || "private-" in unresolved)
            find("This doesn't tell whether the import that was just confirmed was applied.").assertExists()
            f.driver.refuseReceipt = false
            find("Check again").performClick()
            waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
            find("Merged into your library.").assertExists()
            assertEquals(1, f.driver.writes)
        }
    }

    @Test
    fun changingGroupsDuringAPressDropsTheReviewAndNumberedAgreement() {
        val probe = MergeProbe()
        withWindow(probe = probe) { f, _ ->
            f.driver.seesMerges = true
            val w = f.window(proto(later))
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                pick(w)
                answerAndCompare(w)
                find("Change 1 title hidden here").performClick()
                await(w) { it.choices.changesHidden && it.isSettled() }
                find("Review import").performClick()
                await(w) { it.step == MergeStep.Confirm }
                val confirm = find("Confirm import").retainedClick()
                val title = "Use the title in the file: “Renamed”"
                find(title).assertIsOff().performTouchInput { down(center) }
                val release = CompletableDeferred<Unit>()
                probe.plan = {
                    release.await()
                    6L shl 20
                }
                try {
                    act(w) { change(MergeEdit.Group(PreviewGroup.Reading, false)) }
                    await(w) { !it.isSettled() && it.step == MergeStep.Choosing }
                    onRoot().performTouchInput { up() }
                    runOnIdle { confirm() }
                    awaitText("Working out what would change…")
                    val pending = wholeScreen("Use the title in the file", "Working out what would change…")
                    assertFalse("Change 1 title hidden here" in pending)
                    assertFalse("Confirm import" in pending)
                    assertFalse("What would happen" in pending)
                    find(title).assertIsNotEnabled()
                } finally {
                    release.complete(Unit)
                }
                await(w) { it.isSettled() }
                find("Change 1 title hidden here").assertIsOff()
                find(title).assertIsOff()
                find("Review import").assertIsEnabled()
                assertTrue(w.frame.value.merge!!.choices.items.isEmpty())
            }
            assertEquals(0, f.driver.writes)
        }
    }

    @Test
    fun aRetainedConfirmationCannotAcceptAnotherWindowsComparison() = withWindow { f, _ ->
        f.driver.seesMerges = true
        val first = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = first) }
            onNodeWithText("Check a backup").performClick()
            pick(first)
            answerAndCompare(first)
            find("Review import").performClick()
            await(first) { it.step == MergeStep.Confirm }
            val confirm = find("Confirm import").retainedClick()
            val other = runBlocking {
                withTimeout(10_000) {
                    f.opened(later).also {
                        it.comparedWith()
                        it.reviewedMerge()
                    }
                }
            }
            awaitText("Choose a file")
            val reviewed = other.frame.value
            runOnIdle { confirm() }
            assertTrue(other.frame.value === reviewed)
            assertEquals(MergeStep.Confirm, reviewed.merge!!.step)
            assertFalse("Renamed" in allText())
        }
        assertEquals(0, f.driver.writes)
    }

    @Test
    fun reorderingChaptersAfterReviewRequiresAnotherComparison() = withWindow(
        before = { series(7, "S") { text(3, "Shown"); chapter("first"); chapter("second") } },
    ) { f, path ->
        val w = f.window(proto {
            series(7, "S") { text(3, "Shown"); chapter("first"); chapter("second"); chapter("third") }
            series(7, "new") { text(3, "New") }
        })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            val compared = w.frame.value.merge!!.comparison
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            rawExecute(path, "UPDATE imported_chapter SET position = position + 2", "UPDATE imported_chapter SET position = 3 - position")
            val reordered = libraryRows(path)
            val confirm = find("Confirm import").retainedClick()
            runOnIdle { confirm() }
            waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.NotMerged }
            find("Compare the file again.").assertExists()
            assertEquals(reordered, libraryRows(path))
            pick(w)
            answerAndCompare(w)
            assertTrue(w.frame.value.merge!!.comparison != compared)
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            val fresh = w.frame.value
            runOnIdle { confirm() }
            assertTrue(w.frame.value === fresh)
            assertEquals(reordered, libraryRows(path))
        }
    }

    @Test
    fun crossingTheTitleSizeLimitReportsTheRefusalApartFromTheEarlierReceipt() {
        val probe = MergeProbe()
        withWindow(probe = probe) { f, path ->
            val w = f.window(proto(later))
            val earlier = checkNotNull(w.outcome.value.last)
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                pick(w)
                answerAndCompare(w)
                find("Review import").performClick()
                await(w) { it.step == MergeStep.Confirm }
                rawExecute(path, "UPDATE series SET title = hex(zeroblob(${probe.limits.maxTitleBytes / 2 + 1})) WHERE title = 'Shown'")
                val grown = libraryRows(path)
                find("Confirm import").performClick()
                waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.NotMerged }
                assertEquals(MergeRefusal.TooLarge, (w.status.value as RestoreStatus.NotMerged).reason)
                assertOnlyNotice("Your library is now too large to compare with the file on this device, so nothing was imported.")
                val receipt = find("Earlier import · ${earlier.at}").fetchSemanticsNode()
                assertEquals(null, receipt.config.getOrNull(SemanticsProperties.LiveRegion))
                assertTrue(w.outcome.value.last === earlier)
                assertEquals(grown, libraryRows(path))
            }
        }
    }

    @Test
    fun aPageTurnCannotFinishAPressThatStartedOnThePreviousPage() = withWindow { f, _ ->
        val w = f.window(proto { repeat(151) { series(7, "t$it") { text(3, "Title $it") } } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Next titles").performTouchInput { down(center) }
            act(w) { showTitles(1) }
            await(w) { it.preview?.page?.index == 1 }
            onRoot().performTouchInput { up() }
            act(w) { change(MergeEdit.Group(Q, true)) }
            await(w) { Q in it.choices.groups && it.isSettled() }
            assertEquals(1, w.frame.value.merge!!.preview!!.page.index)
        }
    }

    @Test
    fun comparisonAndConfirmationStayReachableWithLargeText() {
        val probe = MergeProbe()
        withWindow(probe = probe) { f, _ ->
            f.driver.seesMerges = true
            val longTitle = "The illustrated adventures of a traveller ".repeat(4)
            val file: Fields = {
                category("private-One", 1) { varint(900, 1) }
                category("private-Two", 2) { varint(900, 1) }
                series(7, "S") { text(3, longTitle) }
                series(7, "private-path") { text(3, "private-Title"); varint(17, 1) }
                series(7, "private-second") { text(3, "private-Other"); varint(17, 2) }
                series(7, "new") { text(3, "New") }
            }
            val w = withTimeout(10_000) { f.opened(file) }
            val visit = w.visit()
            var height by mutableStateOf(360.dp)
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                        RenkanTheme(darkTheme = height == 360.dp) {
                            BackupScreen(w, onBack = {}, modifier = Modifier.size(360.dp, height), library = f.library, visit = visit)
                        }
                    }
                }
                fun reach(text: String) = find(text).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                reach("Collection 1").performClick()
                reach("Yes, from the same library").performClick()
                reach("Yes, from the same device").performClick()
                reach("Compare").requestFocus().performKeyInput { pressKey(Key.Enter) }
                await(w) { it.stage == MergeStage.Compared && it.isSettled() }
                onNode(hasText("What to include") and isHeading()).assertIsFocused().assertIsDisplayed()
                reach("Create 2 hidden categories").assertIsOff()
                reach("Use the title in the file: “The illustrated").assertIsOff()
                assertFalse("private-" in wholeScreen("Create 2 hidden categories"))
                for (size in listOf(640.dp, 360.dp)) {
                    height = size
                    waitForIdle()
                    val entered = CompletableDeferred<Unit>()
                    probe.commit = {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    reach("Review import").performClick()
                    await(w) { it.step == MergeStep.Confirm }
                    reach("Go back").assertIsEnabled()
                    reach("Confirm import").requestFocus().performKeyInput { pressKey(Key.Enter) }
                    waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                    reach("Cancel").performClick()
                    await(w) { it.step == MergeStep.Choosing }
                }
                assertEquals(0, f.driver.writes)
            }
        }
    }

    @Test
    fun aFileThatMayBeIncompleteCanOnlyBeCompared() = withWindow { f, _ ->
        f.largestFile = Long.MAX_VALUE
        val w = f.window(proto(later), declared = null)
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("The file may be incomplete. Choose a fresh gzip backup to import.").assertExists()
            assertTrue(onAllNodesWithText("Review import").fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun theLastCategoryQuestionCanBeReachedAndAnswered() = withWindow(before = { for (at in 1..21) category("Word$at", at.toLong()); series(7, "S") { text(3, "Shown") } }) { f, _ ->
        val w = f.window(proto { for (at in 1..21) category("word$at", at.toLong()); series(7, "S") { text(3, "Shown"); for (at in 1..21) varint(17, at.toLong()) } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("21 category names to settle").assertExists()
            assertEquals(20, w.frame.value.merge!!.preview!!.categories.size)
            val next = find("Next categories")
            next.requestFocus()
            next.performClick()
            await(w) { it.preview?.categoryPage == 1 }
            find("Next categories").assertIsNotEnabled()
            find("Previous categories").assertIsEnabled()
            find("Not settled").assertExists()
            find("Another name for “word21”").performTextInput("Word1")
            find("Use this name").performClick()
            await(w) { it.choices.categories.isNotEmpty() && it.isSettled() }
            find("This name can't be used").assertExists()
            find("Leave out “word21”").performClick()
            await(w) { it.preview?.categories?.singleOrNull()?.isUnanswered == false }
            find("Leave out “word21”").assertIsSelected()
            assertEquals(1, w.frame.value.merge!!.choices.categories.size)
        }
    }

    @Test
    fun thePageButtonKeepsTheFocusAndTheOthersStayWhereTheyAre() = withWindow(before = { for (at in 0..110) series(7, "t$at") { text(3, "Title $at") } }) { f, _ ->
        val w = f.window(proto { for (at in 0..110) series(7, "t$at") { text(3, "Title $at") } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            val next = find("Next titles").requestFocus()
            next.performKeyInput { pressKey(Key.Enter) }
            await(w) { it.preview?.page?.index == 1 }
            find("Titles 51–100 of 111").assertExists()
            find("Next titles")
            awaitFocus("Next titles")
            next.performKeyInput { pressKey(Key.Enter) }
            await(w) { it.preview?.page?.index == 2 }
            find("Titles 101–111 of 111").assertExists()
        }
    }

    @Test
    fun consecutivePageFramesKeepFocusUntilTheButtonIsDisabled() = withWindow { f, _ ->
        val w = f.window(proto { repeat(151) { series(7, "t$it") { text(3, "Title $it") } } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Next titles").requestFocus().assertIsFocused()
            mainClock.autoAdvance = false
            try {
                for (page in 1..2) {
                    w.merge.showTitles(page)
                    runBlocking { withTimeout(10_000) { w.merging { it.preview?.page?.index == page } } }
                    mainClock.advanceTimeByFrame()
                }
            } finally {
                mainClock.autoAdvance = true
            }
            awaitFocus("Next titles")
            onNodeWithText("Next titles").performKeyInput { pressKey(Key.Enter) }
            await(w) { it.preview?.page?.index == 3 }
            find("Next titles").assertIsNotEnabled()
            act(w) { showTitles(2) }
            await(w) { it.preview?.page?.index == 2 }
            find("Next titles").assertIsEnabled().assertIsNotFocused()
        }
    }

    @Test
    fun aTallWindowKeepsTheDestinationAboveTheComparison() = withWindow { f, _ ->
        val w = f.window(proto(later))
        runDesktopComposeUiTest(width = 900, height = 1400) {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            awaitFocus("What to include")
            onNodeWithText("Choose another file").assertIsDisplayed()
            onNodeWithText("Compared with collection 1.").assertIsDisplayed()
        }
    }

    @Test
    fun heldControlsDoNothingAfterBackOrAnotherFrame() = withWindow { f, _ ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("Collection 1").performClick()
            find("Yes, from the same library").performClick()
            find("Yes, from the same device").performClick()
            val compare = find("Compare").retainedClick()
            find("Site").performClick()
            assertEquals(setOf(0), w.frame.value.merge!!.answers.excluded)
            runOnIdle { compare() }
            assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
            find("Compare").performClick()
            await(w) { it.stage == MergeStage.Compared && it.isSettled() }
            val change = find("Change these answers").retainedClick()
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("Check a backup").performClick()
            pick(w)
            val fresh = w.frame.value
            runOnIdle {
                compare()
                change()
            }
            assertTrue(w.frame.value === fresh)
        }
    }

    /** Changes the frame as another part of the screen would, outside the composition. */
    private fun ComposeUiTest.act(w: RestoreWindow, block: MergeActions.(MergeFrame) -> Unit) = runOnIdle {
        val frame = w.frame.value
        w.visit().actions(frame).merge.block(frame.merge!!)
    }

    private fun SemanticsNodeInteraction.retainedSemanticsClick(): () -> Boolean = fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    @Test
    fun aPressHeldOnCompareDoesNothingOnTheNextFrame() = withWindow { f, _ ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("Collection 1").performClick()
            find("Yes, from the same library").performClick()
            find("Yes, from the same device").performClick()
            find("Compare").assertIsEnabled().performTouchInput { down(center) }
            act(w) { answer(it.answers.copy(excluded = setOf(0))) }
            await(w) { it.answers.excluded == setOf(0) }
            onRoot().performTouchInput { up() }
            waitForIdle()
            assertEquals(MergeStage.Asking, w.frame.value.merge!!.stage)
            assertEquals(setOf(0), w.frame.value.merge!!.answers.excluded)
            find("Compare").performClick()
            await(w) { it.stage == MergeStage.Compared && it.isSettled() }
        }
    }

    @Test
    fun aPressHeldOnAnotherComparisonsPageButtonTurnsNoPage() = withWindow(before = { for (at in 0..110) series(7, "t$at") { text(3, "Title $at") } }) { f, _ ->
        val w = f.window(proto { for (at in 0..110) series(7, "t$at") { text(3, "Title $at") } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Next titles").performTouchInput { down(center) }
            val shown = w.frame.value.merge!!
            runOnIdle {
                // Both frames in one go, so that the button stays composed in between.
                w.visit().actions(w.frame.value).merge.reconsider()
                w.visit().actions(w.frame.value).merge.compare()
                runBlocking { withTimeout(10_000) { w.frame.first { it.merge?.let { m -> m !== shown && m.stage == MergeStage.Compared && m.isSettled() } == true } } }
            }
            waitForIdle()
            onRoot().performTouchInput { up() }
            awaitFocus("What to include")
            // A new preview keeps the requested page, including a turn still being processed.
            act(w) { change(MergeEdit.Group(Q, true)) }
            await(w) { Q in it.choices.groups && it.isSettled() }
            assertEquals(0, w.frame.value.merge!!.preview!!.page.index)
            find("Titles 1–50 of 111").assertExists()
        }
    }

    @Test
    fun aPressHeldOnReviewImportDoesNothingOnTheNextFrame() = withWindow { f, _ ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Review import").assertIsEnabled().performTouchInput { down(center) }
            val shown = w.frame.value.merge!!
            runOnIdle {
                // The change and its settled frame in one go, so that the button stays composed and enabled in between.
                w.visit().actions(w.frame.value).merge.change(MergeEdit.Item(MergeItem.Title(0, TitleValue.Title), isAccepted = true))
                runBlocking { withTimeout(10_000) { w.frame.first { it.merge?.let { m -> m !== shown && m.choices.items.isNotEmpty() && m.canReview && m.isSettled() } == true } } }
            }
            waitForIdle()
            onRoot().performTouchInput { up() }
            waitForIdle()
            assertEquals(MergeStep.Choosing, w.frame.value.merge!!.step)
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
        }
        assertEquals(0, f.driver.writes)
    }

    @Test
    fun aPressHeldOnConfirmImportDoesNothingOnTheNextFrame() = withWindow { f, _ ->
        f.driver.seesMerges = true
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Review import").performClick()
            await(w) { it.step == MergeStep.Confirm }
            find("Confirm import").performTouchInput { down(center) }
            val shown = w.frame.value.merge!!
            runOnIdle {
                // Back and a fresh review in one go, so that the button stays composed in between.
                w.visit().actions(w.frame.value).merge.withdraw()
                w.visit().actions(w.frame.value).merge.review()
                runBlocking { withTimeout(10_000) { w.frame.first { it.merge?.let { m -> m !== shown && m.step == MergeStep.Confirm } == true } } }
            }
            waitForIdle()
            onRoot().performTouchInput { up() }
            waitForIdle()
            assertEquals(MergeStep.Confirm, w.frame.value.merge?.step)
            assertEquals(0, f.driver.writes)
            find("Confirm import").performClick()
            waitUntil(timeoutMillis = 10_000) { w.status.value.let { it is RestoreStatus.Imported && it.isMerge } }
        }
        assertEquals(1, f.driver.writes)
    }

    @Test
    fun aLibraryThatChangedUnseenComparesAgainWithoutWhatWasTyped() = withWindow(before = { category("Word", 1); series(7, "S") { text(3, "Shown") } }) { f, path ->
        val w = f.window(proto { category("word", 1); series(7, "S") { text(3, "Shown"); varint(17, 1) } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Leave out “word”").performClick()
            await(w) { it.preview?.categories?.singleOrNull()?.isUnanswered == false && it.isSettled() }
            find("Another name for “word”").performTextInput("typed-stale")
            assertTrue("typed-stale" in allText())
            find("Change these answers").requestFocus().assertIsFocused()
            // Written past the library, so that its listing stays the same.
            app.renkan.library.storage.rawExecute(path, "UPDATE series SET title = 'Other' WHERE title = 'Shown'")
            val before = w.frame.value.merge!!
            val version = w.frame.value.listingVersion
            find("Check again").assertIsEnabled().performClick()
            await(w) { it !== before && it.stage == MergeStage.Compared && it.step == MergeStep.Choosing && it.isSettled() }
            assertEquals(version, w.frame.value.listingVersion)
            awaitFocus("What to include")
            find("Another name for “word”").assertExists()
            assertFalse("typed-stale" in allText())
        }
    }

    @Test
    fun aRetainedClickOfAnOptionOrToggleDoesNothingOnTheNextFrame() = withWindow { f, _ ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("Collection 1").performClick()
            find("Yes, from the same library").performClick()
            val separate = find("A new collection of its own").retainedSemanticsClick()
            val site = find("Site").retainedSemanticsClick()
            act(w) { answer(it.answers.copy(isSameDevice = true)) }
            await(w) { it.answers.isSameDevice == true }
            val shown = w.frame.value
            runOnIdle {
                separate()
                site()
            }
            waitForIdle()
            assertTrue(w.frame.value === shown)
            val answers = checkNotNull(shown.merge).answers
            assertEquals(MergeTarget.Collection(1), answers.target)
            assertEquals(emptySet(), answers.excluded)
            find("Site").performClick()
            assertEquals(setOf(0), w.frame.value.merge!!.answers.excluded)
        }
    }

    @Test
    fun theOtherWindowShowsNothingOfAComparison() = withWindow { f, _ ->
        val owner = f.window(proto(later))
        val observer = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = observer) }
            onNodeWithText("Check a backup").performClick()
            owner.choose()
            waitUntil(timeoutMillis = 10_000) { owner.frame.value.merge?.collections != null || owner.frame.value.state is BackupState.AppNeeded }
            if (owner.frame.value.state is BackupState.AppNeeded) {
                owner.readAs(AndroidBackupApp.Komikku)
                await(owner) { it.collections != null }
            }
            runBlocking { withTimeout(10_000) { owner.answerCollection(1) } }
            owner.merge.compare()
            await(owner) { it.stage == MergeStage.Compared && it.isSettled() }
            assertTrue(owner.frame.value.merge?.preview != null)
            awaitText("Choose a file")
            assertTrue(onAllNodesWithText("Where the file belongs").fetchSemanticsNodes().isEmpty())
            val shown = allText()
            for (text in listOf("What to include", "What would happen", "Shown", "Renamed", "New")) assertFalse(text in shown, text)
            pick(observer)
            assertEquals(null, owner.frame.value.merge)
            find("Where the file belongs").assertExists()
        }
    }

    @Test
    fun anOlderListingOrNoLibraryHidesTheComparisonAtOnce() = withWindow { f, _ ->
        val w = f.window(proto(later))
        var library by mutableStateOf<LocalLibrary?>(f.library)
        val visit = w.visit()
        runComposeUiTest {
            setContent { BackupScreen(w, onBack = {}, library = library, visit = visit) }
            pick(w)
            answerAndCompare(w)
            find("Use the title in the file").assertExists()
            library = null
            awaitText("Reading the backup…")
            assertFalse("Shown" in allText() || "What to include" in allText())
            library = f.library
            find("What to include").assertExists()
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            f.driver.beforeListing = {
                entered.complete(Unit)
                check(release.await(10, SECONDS))
            }
            val before = w.frame.value.listingVersion
            try {
                f.library.hideCategory(f.library.state.value.categories.single { it.name == "Open" }.id)
                waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                awaitText("Reading the backup…")
                assertFalse("Shown" in allText() || "What to include" in allText())
            } finally {
                f.driver.beforeListing = {}
                release.countDown()
            }
            waitUntil(timeoutMillis = 10_000) {
                val frame = w.frame.value
                frame.listingVersion != null && frame.listingVersion != before &&
                    frame.merge?.let { it.stage == MergeStage.Compared && it.isSettled() } == true
            }
            find("What to include").assertExists()
        }
    }

    @Test
    fun eachAgreementStandsAloneAlsoWhereOnlyTheRecordOfACategoryIsMissing() = withWindow(
        before = {
            category("private-Secret", 1) { varint(900, 1) }
            category("Open", 2)
            series(7, "S") { text(3, "Shown"); chapter("c") }
            series(7, "H") { text(3, "private-Title") }
        },
    ) { f, _ ->
        val state = f.library.state.value
        f.library.setCategoryMember(state.editions.single { it.seriesTitle == "private-Title" }.id, state.categories.single { it.hidden }.id, true)
        f.library.state.first { now -> now.categoriesCurrent && now.editions.single { it.seriesTitle == "private-Title" }.categories.isNotEmpty() }
        val w = f.window(
            proto {
                category("private-Secret", 1) { varint(900, 1) }
                category("Open", 2)
                category("private-Fresh", 3) { varint(900, 1) }
                series(7, "S") { text(3, "Shown"); varint(17, 1); chapter("c") { varint(4, 1) } }
                series(7, "H") { text(3, "private-Title"); varint(17, 1) }
                series(7, "N") { text(3, "private-New"); varint(17, 3) }
            },
        )
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            val agreements = listOf<Pair<String, (MergeChoices) -> Boolean>>(
                "Fill in reading progress of chapters here" to { it.fillsMissingReading },
                "File titles that are here already" to { it.filesExistingTitles },
                "Change 1 title hidden here. For some, only a missing record of the category may be added.\nAdd 1 title to categories that are hidden here." to { it.changesHidden },
                "Create 1 hidden category." to { it.createsHiddenCategories },
                "Hide 1 title showing now." to { it.hidesShownTitles },
            )
            val numbers = w.frame.value.merge!!.preview!!.hidden
            for ((text, isGiven) in agreements) {
                find(text).assertIsOff().performClick()
                await(w) { isGiven(it.choices) && it.isSettled() }
                assertEquals(listOf(text), agreements.filter { (_, given) -> given(w.frame.value.merge!!.choices) }.map { it.first })
                assertEquals(numbers, w.frame.value.merge!!.preview!!.hidden)
                find(text).assertIsOn().performClick()
                await(w) { !isGiven(it.choices) && it.isSettled() }
            }
            assertFalse("private-" in wholeScreen("Hide 1 title showing now."))
        }
    }

    @Test
    fun aRecreatedScreenShowsTheComparisonAndSavesNoTextOfIt() = withWindow(before = { category("Word", 1); series(7, "S") { text(3, "Shown") } }) { f, _ ->
        val w = f.window(proto { category("word", 1); series(7, "S") { text(3, "Renamed"); varint(17, 1) } })
        val visit = w.visit()
        var kept by mutableStateOf<SaveableStateRegistry?>(SaveableStateRegistry(null) { true })
        runComposeUiTest {
            setContent {
                kept?.let { registry ->
                    CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { BackupScreen(w, onBack = {}, library = f.library, visit = visit) }
                }
            }
            pick(w)
            answerAndCompare(w)
            find("Another name for “word”").performTextInput("typed-Name")
            val frame = w.frame.value
            val saved = runOnIdle { kept!!.performSave() }
            for (text in listOf("typed-Name", "word", "Shown", "Renamed")) assertFalse(text in saved.toString(), text)
            runOnIdle { kept = null }
            waitForIdle()
            runOnIdle { kept = SaveableStateRegistry(saved) { true } }
            awaitText("This is only a comparison. Nothing was imported.")
            find("Use the title in the file: “Renamed”").assertExists()
            assertTrue(w.frame.value === frame)
            assertFalse("typed-Name" in wholeScreen("Another name for"))
        }
    }

    @Test
    fun aRecreatedScreenLeavesTheFocusWhereItWasMoved() = withWindow(before = { category("Word", 1); series(7, "S") { text(3, "Shown") } }) { f, _ ->
        val w = f.window(proto { category("word", 1); series(7, "S") { text(3, "Renamed"); varint(17, 1) } })
        val visit = w.visit()
        var kept by mutableStateOf<SaveableStateRegistry?>(SaveableStateRegistry(null) { true })
        runComposeUiTest {
            setContent {
                kept?.let { registry ->
                    CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { BackupScreen(w, onBack = {}, library = f.library, visit = visit) }
                }
            }
            pick(w)
            answerAndCompare(w)
            awaitFocus("What to include")
            find("Another name for “word”").performTextInput("typed-Name")
            find("Change these answers").requestFocus().assertIsFocused()
            val saved = runOnIdle { kept!!.performSave() }
            for (text in listOf("typed-Name", "word", "Shown", "Renamed")) assertFalse(text in saved.toString(), text)
            runOnIdle { kept = null }
            waitForIdle()
            runOnIdle { kept = SaveableStateRegistry(saved) { true } }
            find("What to include").assertIsNotFocused()
            find("Change these answers").performClick()
            find("Compare").performClick()
            await(w) { it.stage == MergeStage.Compared && it.isSettled() }
            find("What to include")
            awaitFocus("What to include")
        }
    }

    @Test
    fun whatIsTypedEndsWithTheListingAlsoWhenNothingShowsInBetween() = withWindow(before = { category("Word", 1); category("Open", 2); series(7, "S") { text(3, "Shown") } }) { f, _ ->
        val w = f.window(proto { category("word", 1); series(7, "S") { text(3, "Shown"); varint(17, 1) } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            answerAndCompare(w)
            find("Another name for “word”").performTextInput("typed")
            assertTrue("typed" in allText())
            val shown = w.frame.value
            runOnIdle {
                f.library.hideCategory(f.library.state.value.categories.single { it.name == "Open" }.id)
                runBlocking { withTimeout(10_000) { w.frame.first { it.listingVersion != null && it.listingVersion != shown.listingVersion && it.merge?.isSettled() == true } } }
            }
            find("Another name for “word”").assertExists()
            assertFalse("typed" in allText())
        }
    }

    @Test
    fun theSourcesSayWhatWillBeLeftOut() = withWindow { f, _ ->
        val w = f.window(proto { source(7, "Files on the other device"); series(7, "S") { text(3, "Shown") }; series(0, "/file") { text(3, "File") } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("Files on the other device · 7").assertIsOn()
            find("Collection 1").performClick()
            find("Yes, from the same library").performClick()
            val files = { find("Sources in the file"); onNodeWithText("Files on the other device") }
            files().assertIsOn().assertIsEnabled()
            find("No, or I don't know. Leave such files out.").performClick()
            files().assertIsOff().assertIsNotEnabled()
            find("Yes, from the same device").performClick()
            files().assertIsOn().assertIsEnabled()
        }
    }

    @Test
    fun sourcesOfHiddenTitlesAreCountedAlsoWhenNoOtherIsThere() = withWindow { f, _ ->
        val w = f.window(proto { category("private-Secret", 1) { varint(900, 1) }; source(9, "private-Source"); series(9, "P") { text(3, "private-Other"); varint(17, 1) } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("1 source that no listed title uses").assertExists()
            assertFalse("private-" in wholeScreen("Where the file belongs", "Nothing was imported. Say where the file belongs."))
            answerAndCompare(w)
            val compared = wholeScreen("What would happen")
            assertFalse("private-" in compared)
            find("No titles to list")
            onNode(hasText("No titles to list") and isHeading()).assertExists()
        }
    }

    @Test
    fun aNameIsNotCalledUsableBeforeItIsChecked() {
        val probe = MergeProbe()
        withWindow(before = { category("Word", 1); category("Taken", 2); series(7, "S") { text(3, "Shown") } }, probe) { f, _ ->
            val w = f.window(proto { category("word", 1); series(7, "S") { text(3, "Shown"); varint(17, 1) } })
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                pick(w)
                answerAndCompare(w)
                find("Leave out “word”").performClick()
                await(w) { it.preview?.categories?.singleOrNull()?.isUnanswered == false }
                val release = CompletableDeferred<Unit>()
                probe.plan = {
                    release.await()
                    6L shl 20
                }
                find("Another name for “word”").performTextInput("Taken")
                find("Use this name").performClick()
                await(w) { it.choices.categories.values.single() is CategoryChoice.Rename }
                assertFalse("It would be called" in allText())
                release.complete(Unit)
                await(w) { it.isSettled() }
                find("This name can't be used").assertExists()
            }
        }
    }

    /** Collections 2 to 60 beside the seeded one, so that 51 to 60 are on the second page. */
    private val sixtyCollections = (2..60).toList().let { others ->
        arrayOf(
            "INSERT INTO import_collection SELECT 'c' || value, 'android' FROM json_each('$others')",
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, applied_at) SELECT 'r' || value, 'c' || value, '${"b".repeat(64)}', 1, 5 FROM json_each('$others')",
            "INSERT INTO import_commit SELECT value, 'r' || value FROM json_each('$others')",
        )
    }

    @Test
    fun compareWaitsUntilTheChosenCollectionCanBeListedAgain() = withWindow(rows = sixtyCollections) { f, _ ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("Next collections").performClick()
            await(w) { it.collections?.index == 1 }
            find("Collection 55").performClick()
            find("Yes, from the same library").performClick()
            find("Yes, from the same device").performClick()
            find("Previous collections").performClick()
            await(w) { it.collections?.index == 0 }
            find("You chose collection 55 on another page.").assertExists()
            find("Compare").assertIsEnabled()
            f.driver.beforeShownTitles = { throw IOException() }
            find("Next collections").performClick()
            await(w) { it.collections == null }
            find("Your imported collections can't be listed.").assertExists()
            assertEquals(MergeTarget.Collection(55), w.frame.value.merge!!.answers.target)
            find("Compare").assertIsNotEnabled()
            f.driver.beforeShownTitles = {}
            find("Try again")
            onNodeWithText("Try again").performClick()
            await(w) { it.collections != null }
            assertEquals(1, w.frame.value.merge!!.collections!!.index)
            find("Collection 55").assertIsSelected()
            find("Compare").assertIsEnabled().performClick()
            await(w) { it.stage == MergeStage.Compared && it.isSettled() }
            find("Change these answers").performClick()
            await(w) { it.stage == MergeStage.Asking }
            f.driver.beforeShownTitles = { throw IOException() }
            find("Previous collections").performClick()
            await(w) { it.collections == null }
            find("Compare").assertIsNotEnabled()
            find("A new collection of its own").performClick()
            f.driver.beforeShownTitles = {}
            find("Compare").assertIsEnabled().performClick()
            await(w) { it.stage == MergeStage.Compared && it.isSettled() }
            assertTrue(w.frame.value.merge!!.preview != null)
        }
    }

    @Test
    fun matchedTitlesShowEveryLineThatTellsThemApart() {
        val names = listOf("A\nB\nC\nD1", "A\nB\nC\nD2")
        withWindow(before = { source(7, "Site"); for ((at, name) in names.withIndex()) series(7, "t$at") { text(3, name); text(5, "Before") } }) { f, _ ->
            val w = f.window(proto { source(7, "Site"); for ((at, name) in names.withIndex()) series(7, "t$at") { text(3, name); text(5, "After") } })
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                pick(w)
                answerAndCompare(w)
                assertEquals(names.map { setOf(TitleValue.Author) }, w.frame.value.merge!!.preview!!.page.rows.map { it.offered })
                for (name in names) {
                    onNode(hasScrollToNodeAction()).performScrollToNode(hasText(name))
                    val layouts = ArrayList<TextLayoutResult>()
                    onNodeWithText(name, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
                    val layout = layouts.single()
                    // The width of a layout that semantics reports is the room offered, not the width taken, so only the height tells.
                    assertFalse(layout.didOverflowHeight, name)
                    assertTrue(layout.lineCount >= 4, "$name: ${layout.lineCount}")
                }
            }
        }
    }

    @Test
    fun aComparisonThatFinishesInOneFrameStillShowsAndFocusesWhatToInclude() = withWindow { f, _ ->
        val w = f.window(proto(later))
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            pick(w)
            find("Collection 1").performClick()
            find("Yes, from the same library").performClick()
            find("Yes, from the same device").performClick()
            find("Compare").assertIsEnabled()
            // Settle Comparing -> Compared before Compose renders Comparing, so the list starts scrolled to Compare.
            runOnIdle {
                w.visit().actions(w.frame.value).merge.compare()
                runBlocking { withTimeout(10_000) { w.frame.first { it.merge?.let { m -> m.stage == MergeStage.Compared && m.isSettled() } == true } } }
            }
            awaitFocus("What to include")
        }
    }
}
