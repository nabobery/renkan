package app.renkan.backup

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.catalog.proto
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.seed
import app.renkan.source.SourcesState
import app.renkan.ui.BackupScreen
import app.renkan.ui.RenkanApp
import app.renkan.ui.RenkanTheme
import app.renkan.ui.SourcesScreenTest
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Capture the installed click itself. The semantics wrapper plays a sound using a node that may have detached. */
internal fun SemanticsNodeInteraction.retainedClick(): () -> Unit {
    val callback = fetchSemanticsNode().layoutInfo.getModifierInfo()
        .mapNotNull { it.modifier as? InspectableValue }
        .flatMap { it.inspectableElements }
        .single { it.name == "onClick" }.value as Function0<*>
    return { callback() }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertOnlyNotice(text: String): Int {
    val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    onAllNodes(live and hasAnyAncestor(hasScrollToNodeAction()), useUnmergedTree = true).assertCountEquals(0)
    val notice = onNode(live, useUnmergedTree = true).fetchSemanticsNode()
    assertEquals(LiveRegionMode.Polite, notice.config.getOrNull(SemanticsProperties.LiveRegion))
    assertEquals(text, notice.config[SemanticsProperties.Text].single().text)
    return notice.id
}

@OptIn(ExperimentalTestApi::class)
class RestoreScreenTest {
    private fun withWindow(block: suspend (RestoreFixture) -> Unit) = libraryTest { path ->
        val f = RestoreFixture(path)
        try {
            f.ready()
            block(f)
        } finally {
            f.end()
        }
    }

    @Test
    fun idleChooseCannotDisplaceAnotherWindowAfterBack() = departedChoice(Departure.Back)

    @Test
    fun idleChooseCannotDisplaceAnotherWindowAfterSharedText() = departedChoice(Departure.Shared)

    @Test
    fun idleChooseStaysRevokedWhenAnotherWindowFinishes() = departedChoice(Departure.Finishing)

    private enum class Departure { Back, Shared, Finishing }

    private fun departedChoice(departure: Departure) = withWindow { f ->
        val picks = java.util.concurrent.atomic.AtomicInteger()
        val observer = f.controller.openWindow { entry ->
            if (entry.claim()) picks.incrementAndGet()
            null
        }
        val owner = f.window(proto { category("Only", 1) })
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var text by mutableStateOf<String?>(null)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            runComposeUiTest {
                setContent {
                    RenkanApp(library = f.library, backups = observer, sources = sources, shared = text, onSharedTaken = { text = null })
                }
                onNodeWithText("Check a backup").performClick()
                val choose = onNodeWithText("Choose a file").retainedClick()
                val before = observer.current()
                owner.choose()
                waitUntil(timeoutMillis = 10_000) { owner.frame.value.canReview }
                if (departure == Departure.Finishing) {
                    val entered = CompletableDeferred<Unit>()
                    f.driver.beforeCommit = {
                        entered.complete(Unit)
                        check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    runBlocking { withTimeout(10_000) { owner.review().confirm() } }
                    waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                    onNodeWithText("Finishing import…").assertExists()
                    runOnIdle { choose() }
                    assertTrue(before === observer.current())
                }
                if (departure == Departure.Shared) {
                    text = "hello"
                    waitUntil(timeoutMillis = 10_000) { text == null }
                    onNodeWithText("hello").assertExists()
                } else {
                    onNodeWithContentDescription("Back to library").performClick()
                    onNodeWithText("Check a backup").assertExists()
                }
                if (departure == Departure.Finishing) {
                    release.countDown()
                    waitUntil(timeoutMillis = 10_000) { owner.status.value is RestoreStatus.Imported }
                    assertEquals(1, f.driver.writes)
                    owner.choose()
                    waitUntil(timeoutMillis = 10_000) { owner.frame.value.state is BackupState.Shown }
                }
                val active = owner.current()
                val frame = owner.frame.value
                runOnIdle { choose() }
                assertTrue(f.controller.current() === active && observer.current() === before && owner.frame.value === frame)
                assertEquals(0, picks.get())
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun oldToolbarBackCannotDismissAnotherVisit() = revisit(platform = false)

    @Test
    fun oldPlatformBackCannotDismissAnotherVisit() = revisit(platform = true)

    private fun revisit(platform: Boolean) = withWindow { f ->
        val w = f.window(proto { category("Only", 1) })
        lateinit var back: () -> Unit
        runComposeUiTest {
            setContent {
                RenkanApp(library = f.library, backups = w, backHandler = { enabled, action -> if (enabled) back = action })
            }
            onNodeWithText("Check a backup").performClick()
            val toolbar = onNodeWithContentDescription("Back to library")
            waitForIdle()
            val old = if (platform) back else toolbar.retainedClick()
            val choose = onNodeWithText("Choose a file").retainedClick()
            val before = w.current()
            runOnIdle { old() }
            onNodeWithText("Check a backup").performClick()
            runOnIdle { old() }
            onNodeWithText("Choose a file").assertExists()
            runOnIdle { choose() }
            assertTrue(w.current() === before)
            onNodeWithText("Choose a file").performClick()
            waitUntil(timeoutMillis = 10_000) { w.frame.value.canReview }
            waitForIdle()
            if (platform) runOnIdle { back() } else toolbar.performClick()
            onNodeWithText("Check a backup").assertExists()
            assertTrue(w.frame.value.state is BackupState.Idle)
        }
    }

    @Test
    fun sharedTextRevokesBackBeforeWaitingForCleanup() = withWindow { f ->
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val w = f.controller.openWindow { entry ->
            check(entry.claim())
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        }
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var text by mutableStateOf<String?>(null)
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w, sources = sources, shared = text, onSharedTaken = { text = null }) }
                onNodeWithText("Check a backup").performClick()
                w.choose()
                waitUntil(timeoutMillis = 10_000) { started.isCompleted }
                w.close()
                val back = onNodeWithContentDescription("Back to library").retainedClick()
                text = "hello"
                onNodeWithText("Closing the backup…").assertExists()
                runOnIdle { back() }
                onNodeWithText("Closing the backup…").assertExists()
                release.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { text == null }
                onNodeWithText("hello").assertExists()
            }
        } finally {
            release.complete(Unit)
        }
    }

    private fun withPreviewNotices(
        check: ComposeUiTest.(BackupState, MutableStateFlow<RestoreFrame>, MutableStateFlow<RestoreOutcome>) -> Unit,
    ) = withWindow { f ->
        val w = f.window(proto { category("Only", 1) })
        w.choose()
        val shown = withTimeout(10_000) { w.shown() }.state
        val visit = w.visit()
        val frames = MutableStateFlow(RestoreFrame(shown))
        val outcomes = MutableStateFlow(RestoreOutcome())
        val window = object : RestoreWindow by w {
            override val frame = frames
            override val outcome = outcomes
        }
        runComposeUiTest {
            setContent { BackupScreen(window, onBack = {}, library = f.library, visit = visit) }
            check(shown, frames, outcomes)
        }
    }

    @Test
    fun anUnknownResultReplacesTheOpenPreviewNotice() = withPreviewNotices { _, _, outcomes ->
        onNodeWithText("What the file holds").assertExists()
        outcomes.value = RestoreOutcome(RestoreStatus.Unknown)
        assertOnlyNotice("The import result could not be read, so no new import can start.")
        onNodeWithText("What the file holds").assertDoesNotExist()
        onNodeWithText("Check again").assertExists()
    }

    @Test
    fun theLastImportNoticeYieldsToPreviewAndFileErrors() = withPreviewNotices { shown, frames, outcomes ->
        val last = RestoreStatus.Imported(kotlin.time.Instant.fromEpochMilliseconds(1), emptySet(), emptyMap(), false, false)
        outcomes.value = RestoreOutcome(last, last)
        frames.value = RestoreFrame()
        assertOnlyNotice("Last import · ${last.at}")
        val receiptHeading = hasText("Last import · ${last.at}") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        onNode(receiptHeading).assertExists()
        frames.value = RestoreFrame(shown)
        assertOnlyNotice("Nothing was imported. Your choice covers 0 titles, reading progress of 0 chapters, 0 last-read times, 0 saved searches.")
        frames.value = RestoreFrame()
        assertOnlyNotice("No backup is open.")
        onNode(receiptHeading).assertExists()
        frames.value = RestoreFrame(BackupState.Idle(PreviewProblem.Unreadable))
        assertOnlyNotice("The file is damaged, incomplete or no backup. Nothing was imported.")
    }

    @Test
    fun theOuterNoticeAnnouncesEachFreshImportStep() = withPreviewNotices { shown, frames, _ ->
        val spinner = hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)
        frames.value = RestoreFrame(shown, RestoreStep.Checking)
        assertOnlyNotice("Checking your selection…")
        onAllNodesWithText("Checking your selection…").assertCountEquals(1)
        onNode(spinner).assertIsDisplayed()
        frames.value = RestoreFrame(shown, RestoreStep.Confirm)
        assertOnlyNotice("Check what would be imported, then confirm the import. Nothing was imported yet.")
        onNode(spinner).assertDoesNotExist()
        frames.value = RestoreFrame(shown, RestoreStep.Preparing)
        assertOnlyNotice("Preparing the import…")
        onNode(spinner).assertIsDisplayed()
        onNodeWithText("Cancel preparation").assertExists()
        frames.value = RestoreFrame(shown, RestoreStep.Refused)
        val refusal = "Import needs a fresh library. Check the library and try again."
        assertOnlyNotice(refusal)
        onAllNodesWithText(refusal).assertCountEquals(1)
        onNode(spinner).assertDoesNotExist()
        frames.value = RestoreFrame(BackupState.Idle(PreviewProblem.Unreadable), RestoreStep.Refused)
        assertOnlyNotice("The file is damaged, incomplete or no backup. Nothing was imported.")
    }

    @Test
    fun theOuterNoticeAnnouncesOnlyTheCurrentOutcome() = withWindow { f ->
        val w = f.window(byteArrayOf())
        val visit = w.visit()
        val outcomes = MutableStateFlow(RestoreOutcome())
        val window = object : RestoreWindow by w {
            override val outcome = outcomes
        }
        val last = RestoreStatus.Imported(kotlin.time.Instant.fromEpochMilliseconds(1), emptySet(), emptyMap(), false, false)
        runComposeUiTest {
            setContent { BackupScreen(window, onBack = {}, library = f.library, visit = visit) }
            assertOnlyNotice("Checking the last import…")
            outcomes.value = RestoreOutcome(last, last)
            assertOnlyNotice("Last import · ${last.at}")
            for ((result, text) in listOf(
                RestoreStatus.NotApplied to "The import was not applied.",
                RestoreStatus.NotMerged(MergeRefusal.Stale) to "Your library changed after the review, so nothing was imported.",
                RestoreStatus.NotMerged(MergeRefusal.TooLarge) to "Your library is now too large to compare with the file on this device, so nothing was imported.",
                RestoreStatus.Conflict to "The recorded import does not match.",
                RestoreStatus.Unavailable to "The library could not be opened.",
                RestoreStatus.Unknown to "The import result could not be read, so no new import can start.",
            )) {
                outcomes.value = RestoreOutcome(result, last)
                onNodeWithText("Earlier import", substring = true).assertExists()
                assertOnlyNotice(text)
            }
        }
    }

    @Test
    fun aPageTurnAndGroupChangeKeepWarningsOutOfLiveRegions() = withWindow { f ->
        f.largestFile = Long.MAX_VALUE
        val w = f.window(proto { repeat(51) { series(7, "title-$it") } }, declared = null)
        w.choose()
        withTimeout(10_000) { w.shown() }
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            val list = onNode(hasScrollToNodeAction())
            fun checkSummary() {
                list.performScrollToIndex(0)
                onNodeWithText("The file may be incomplete.", substring = true).assertExists()
                assertOnlyNotice("Nothing was imported. Your choice covers 51 titles, reading progress of 0 chapters, 0 last-read times, 0 saved searches.")
            }
            checkSummary()
            list.performScrollToNode(hasText("Next titles"))
            onNodeWithText("Next titles").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { (w.frame.value.state as? BackupState.Shown)?.preview?.titles?.index == 1 }
            checkSummary()
            list.performScrollToNode(hasText("Categories"))
            onNodeWithText("Categories").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) {
                val preview = (w.frame.value.state as? BackupState.Shown)?.preview
                preview != null && PreviewGroup.Categories !in preview.selection.groups
            }
            checkSummary()
        }
    }

    @Test
    fun anUnknownResultWithAnEarlierReceiptCanBeCheckedByKeyboardAtDoubleFontSize() = libraryTest { path ->
        seed(path) { series(7, "first") { text(3, "First") } }
        val f = RestoreFixture(path, available = 1L shl 30, merge = MergeProbe().policy)
        try {
            f.driver.seesMerges = true
            val w = withTimeout(10_000) {
                f.ready()
                val window = f.opened { series(7, "second") { text(3, "Second") } }
                window.comparedWith()
                val confirm = window.reviewedMerge()
                f.driver.afterCommit = {
                    f.driver.refuseReceipt = true
                    throw java.io.IOException()
                }
                confirm.confirm()
                window.status.first { it == RestoreStatus.Unknown }
                window
            }
            val visit = w.visit()
            var height by mutableStateOf(640.dp)
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                        RenkanTheme(darkTheme = height == 360.dp) {
                            BackupScreen(w, onBack = {}, modifier = Modifier.size(360.dp, height), library = f.library, visit = visit)
                        }
                    }
                }
                for (size in listOf(640.dp, 360.dp)) {
                    height = size
                    onNodeWithText("Earlier import", substring = true).performScrollTo().assertIsDisplayed()
                    onNodeWithText("close Renkan completely", substring = true).performScrollTo().assertIsDisplayed()
                    val read = CompletableDeferred<Unit>()
                    f.driver.beforeReceipt = { read.complete(Unit) }
                    f.driver.refuseReceipt = size == 640.dp
                    onNodeWithText("Check again").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                        .requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                    waitUntil(timeoutMillis = 10_000) { read.isCompleted && w.status.value != RestoreStatus.Finishing }
                    if (size == 640.dp) assertEquals(RestoreStatus.Unknown, w.status.value)
                    else assertTrue(w.status.value is RestoreStatus.Imported)
                }
                assertEquals(1, f.driver.writes)
            }
        } finally {
            f.end()
        }
    }

    @Test
    fun retryingTheReceiptRequiresACurrentVisit() = withWindow { f ->
        f.driver.afterCommit = {
            f.driver.refuseReceipt = true
            throw java.io.IOException()
        }
        val w = f.window(proto { category("Only", 1) })
        w.choose()
        withTimeout(10_000) {
            w.review().confirm()
            w.status.first { it == RestoreStatus.Unknown }
        }
        f.driver.refuseReceipt = false
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            val reads = AtomicInteger()
            f.driver.beforeReceipt = { reads.incrementAndGet() }
            val retry = onNodeWithText("Check again")
            val old = retry.performScrollTo().retainedClick()
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("Check a backup").performClick()
            runOnIdle { old() }
            assertTrue(w.status.value == RestoreStatus.Unknown)
            assertEquals(0, reads.get())
            retry.performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
            assertTrue(reads.get() > 0)
            assertEquals(1, f.maps)
            assertOnlyNotice("Last import · ${(w.status.value as RestoreStatus.Imported).at}")
            assertEquals(1, f.driver.writes)
        }
    }

    @Test
    fun recoveringAMergeReportsTheRecordedTotalsWhenTheyDiffer() = libraryTest { path ->
        seed(path) { series(7, "first") }
        val f = RestoreFixture(path, available = 1L shl 30, merge = MergeProbe().policy)
        try {
            f.ready()
            f.driver.seesMerges = true
            f.driver.afterCommit = {
                f.driver.refuseReceipt = true
                throw java.io.IOException()
            }
            val w = withTimeout(10_000) { f.opened { series(7, "new") { text(3, "Added") } } }
            withTimeout(10_000) {
                w.comparedWith()
                w.reviewedMerge().confirm()
                w.status.first { it == RestoreStatus.Unknown }
            }
            rawExecute(path, """
                UPDATE import_receipt_count SET count = 7
                WHERE attempt_id = (SELECT attempt_id FROM import_commit ORDER BY sequence DESC LIMIT 1)
                AND record = 'title' AND outcome = 'stored'
            """.trimIndent())
            f.driver.refuseReceipt = false
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("More").performClick()
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Check again").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
                val recorded = w.status.value as RestoreStatus.Imported
                assertTrue(recorded.discrepancy && recorded.isMerge)
                val warning = onNodeWithText("Recorded totals differ from the preview. These are the recorded totals.")
                assertEquals(null, warning.fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
                assertOnlyNotice("Last import · ${recorded.at}")
                onNodeWithText("Titles · 7 stored").performScrollTo().assertIsDisplayed()
                onAllNodesWithText("Earlier import", substring = true).assertCountEquals(0)
            }
            assertEquals(1, f.driver.writes)
        } finally {
            f.end()
        }
    }

    @Test
    fun refreshingTheListingRequiresACurrentVisit() = withWindow { f ->
        val w = f.window(byteArrayOf())
        f.driver.beforeListing = { throw java.io.IOException() }
        f.library.retryListing()
        withTimeout(10_000) { f.library.state.first { !it.categoriesCurrent } }
        val read = CompletableDeferred<Unit>()
        f.driver.beforeListing = { read.complete(Unit) }
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            assertOnlyNotice("No backup is open.")
            val retry = onNodeWithText("Refresh library")
            val old = retry.performScrollTo().retainedClick()
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("Check a backup").performClick()
            runOnIdle { old() }
            assertTrue(runBlocking { kotlinx.coroutines.withTimeoutOrNull(300) { read.await() } } == null)
            retry.performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { read.isCompleted && f.library.state.value.categoriesCurrent }
        }
    }

    @Test
    fun anAmbiguousBackupCanBeCancelledOrConfirmedWithLargeText() = withWindow { f ->
        val w = f.window(proto { series(7, "key") { text(3, "An unusually long title ".repeat(12)); varint(106, 5) } })
        val visit = w.visit()
        var height by mutableStateOf(640.dp)
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    RenkanTheme(darkTheme = height == 360.dp) {
                        BackupScreen(w, onBack = {}, modifier = Modifier.size(360.dp, height), library = f.library, visit = visit)
                    }
                }
            }
            val list = onNode(hasScrollToNodeAction())
            fun reach(text: String): SemanticsNodeInteraction {
                list.performScrollToNode(hasText(text))
                return onNodeWithText(text).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            }
            for (size in listOf(640.dp, 360.dp)) {
                height = size
                waitForIdle()
                reach("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { w.frame.value.state is BackupState.AppNeeded }
                reach("Mihon").assertIsEnabled()
                reach("Komikku").assertIsEnabled()
                val cancel = reach("Cancel")
                if (size == 360.dp) cancel.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                else cancel.performClick()
                waitUntil(timeoutMillis = 10_000) { w.frame.value.state is BackupState.Idle }
            }
            reach("Choose a file").performClick()
            waitUntil(timeoutMillis = 10_000) { w.frame.value.state is BackupState.AppNeeded }
            reach("Mihon").requestFocus().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { w.frame.value.canReview }
            assertEquals(AndroidBackupApp.Mihon, (w.frame.value.state as BackupState.Shown).preview.app)
            onNodeWithText("What the file holds").assertIsFocused().assertIsDisplayed()
            list.performScrollToNode(hasText("An unusually long title", substring = true))
            onNodeWithText("An unusually long title", substring = true).assertIsDisplayed()
            reach("Review import").performClick()
            waitUntil(timeoutMillis = 10_000) { w.frame.value.step == RestoreStep.Confirm }
            for (size in listOf(640.dp, 360.dp)) {
                height = size
                waitForIdle()
                reach("Confirm import").assertIsEnabled()
            }
            assertEquals(0, f.driver.writes)
            reach("Confirm import").requestFocus().performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
            assertEquals(1, f.driver.writes)
        }
    }

    @Test
    fun closingTheWindowDuringAWriteStillRecoversItsReceipt() = withWindow { f ->
        val w = f.window(proto { category("Only", 1) })
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val recovered = CompletableDeferred<Unit>()
        f.driver.beforeCommit = {
            entered.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        f.driver.afterCommit = {
            f.driver.beforeReceipt = { recovered.complete(Unit) }
            throw java.io.IOException()
        }
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { w.frame.value.canReview }
                onNodeWithText("Review import").performClick()
                waitUntil(timeoutMillis = 10_000) { w.frame.value.step == RestoreStep.Confirm }
                onNodeWithText("Confirm import").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                onNodeWithText("Finishing import…").assertExists()
                w.dispose()
                assertEquals(RestoreStatus.Finishing, w.status.value)
            }
        } finally {
            release.countDown()
        }
        withTimeout(10_000) {
            recovered.await()
            f.controller.status.first { it is RestoreStatus.Imported }
        }
        assertEquals(1, f.maps)
        assertEquals(1, f.driver.writes)
        assertEquals(1, f.library.openDatabase().read { it.imports.receipts().size })
    }

    @Test
    fun aRetainedConfirmationCannotImportIntoAnotherWindow() = withWindow { f ->
        val first = f.window(proto { category("First", 1) })
        val second = f.window(proto { category("Second", 1) })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = first) }
            onNodeWithText("Check a backup").performClick()
            first.choose()
            runBlocking { withTimeout(10_000) { first.review() } }
            val confirm = onNodeWithText("Confirm import").performScrollTo().retainedClick()
            second.choose()
            runBlocking { withTimeout(10_000) { second.review() } }
            runOnIdle { confirm() }
            assertEquals(RestoreStep.Confirm, second.frame.value.step)
            assertEquals(0, f.maps)
            assertEquals(0, f.driver.writes)
        }
    }

    @Test
    fun aHeldConfirmationCannotTransferToAnotherFile() = libraryTest { path ->
        val f = RestoreFixture(path)
        try {
            f.ready()
            val w = f.window(proto { category("Only", 1) })
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                val button = onNodeWithText("Confirm import")
                repeat(2) {
                    w.choose()
                    runBlocking { withTimeout(10_000) { w.review() } }
                    button.performScrollTo()
                    if (it == 0) button.performTouchInput { down(center) }
                }
                button.performTouchInput { up() }
                waitForIdle()
                assertEquals(RestoreStep.Confirm, w.frame.value.step)
                assertEquals(0, f.maps)
                assertEquals(0, f.driver.writes)
            }
        } finally {
            f.end()
        }
    }

    @Test
    fun sharedTextJoinsOnlyTheWorkCapturedFromThisWindow() = libraryTest { path ->
        val f = RestoreFixture(path)
        val reading = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            f.ready()
            val w = f.controller.openWindow { entry ->
                if (!entry.claim()) return@openWindow null
                object : PickedBackup {
                    override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T = try {
                        reading.complete(Unit)
                        awaitCancellation()
                    } finally {
                        closing.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                    }
                }
            }
            val later = f.window(proto { category("Later") })
            val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
            var text by mutableStateOf<String?>(null)
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, sources = sources, shared = text, onSharedTaken = { text = null }, backups = w) }
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { reading.isCompleted }
                text = "hello"
                waitUntil(timeoutMillis = 10_000) { closing.isCompleted }
                later.choose()
                assertEquals("hello", text)
                release.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { text == null && later.frame.value.canReview }
                onNodeWithText("hello").assertExists()
            }
        } finally {
            release.complete(Unit)
            f.end()
        }
    }

    @Test
    fun anotherWindowCannotInheritAReveal() = checkReveal(Observer.Paired)

    @Test
    fun unrelatedPickerCannotSupplyTheVisibilityLifetime() = checkReveal(Observer.Unrelated)

    @Test
    fun observerWithoutPickerUsesTheLibraryLifetime() = checkReveal(Observer.None)

    private enum class Observer { Paired, Unrelated, None }

    private fun checkReveal(observer: Observer) = destinations { f, other ->
        val library = f.library
        val category = withTimeout(10_000) {
            library.createCategory("Old")
            val id = library.state.first { it.categories.isNotEmpty() && it.canStartAction }.categories.single().id
            library.hideCategory(id)
            library.state.first { it.categories.singleOrNull()?.hidden == true && it.canStartAction }
            checkNotNull(library.categoryImpact(id))
        }
        val observing = when (observer) {
            Observer.Paired -> f.window(byteArrayOf())
            Observer.Unrelated -> other.window(byteArrayOf())
            Observer.None -> null
        }
        val importing = f.window(proto {
            category("New hidden", 1) { varint(900, 1) }
            series(7, "hidden") {
                text(3, "Hidden title")
                varint(17, 1)
                chapter("private-chapter")
                message(104) { text(1, "private-chapter"); varint(2, 5000) }
            }
        })
        runComposeUiTest {
            setContent { RenkanApp(library = library, backups = observing) }
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Show hidden categories").assertIsSelected()
            mainClock.autoAdvance = false
            runBlocking {
                withTimeout(10_000) {
                    library.confirmCategoryChange(category, delete = true)
                    library.state.first { it.categories.isEmpty() && it.canStartAction }
                    importing.choose()
                    val next = importing.frame.first { it.state is BackupState.AppNeeded || it.state is BackupState.Shown }
                    if (next.state is BackupState.AppNeeded) importing.readAs(AndroidBackupApp.Komikku)
                    importing.review().confirm()
                    val current = library.state.first { it.categoriesCurrent && it.categories.singleOrNull()?.hidden == true }
                    assertEquals(1, current.history.size)
                }
            }
            mainClock.advanceTimeByFrame()
            onAllNodesWithText("New hidden", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText("Hidden title", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithText("private-chapter", substring = true, useUnmergedTree = true).assertCountEquals(0)
            mainClock.autoAdvance = true
            onAllNodesWithText("New hidden", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("New hidden").assertExists()
        }
    }

    private fun destinations(block: suspend (RestoreFixture, RestoreFixture) -> Unit) = libraryTest { path ->
        val a = RestoreFixture(path)
        val b = RestoreFixture("$path.second")
        try {
            a.ready()
            b.ready()
            block(a, b)
        } finally {
            a.end()
            b.end()
        }
    }

    @Test
    fun switchingDestinationWhileMappingCancelsConsent() = duringRestore(Pause.Mapping, switch = true)

    @Test
    fun switchingDestinationDuringFinalProbeCancelsConsent() = duringRestore(Pause.Probe, switch = true)

    @Test
    fun rotatingDuringPreparationKeepsConsent() = duringRestore(Pause.Mapping, switch = false)

    @Test
    fun switchingDestinationCannotCancelPromotedWork() = duringRestore(Pause.Commit, switch = true)

    private enum class Pause { Mapping, Probe, Commit }

    private fun duringRestore(pause: Pause, switch: Boolean) = destinations { a, b ->
        val window = a.window(proto { category("Only", 1) })
        val other = b.window(byteArrayOf())
        var switched by mutableStateOf(false)
        var rotation by mutableStateOf(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun stop() {
            entered.complete(Unit)
            withContext(NonCancellable) { withTimeout(10_000) { release.await() } }
        }
        when (pause) {
            Pause.Mapping -> a.mapping = { stop() }
            Pause.Probe -> a.probe = {
                if (it.phase == RestorePhase.Commit) stop()
                RestoreSpace(64L shl 20, 1024)
            }
            Pause.Commit -> a.driver.beforeCommit = { runBlocking { stop() } }
        }
        try {
            runComposeUiTest {
                setContent {
                    androidx.compose.runtime.key(rotation) {
                        RenkanApp(library = if (switched) b.library else a.library, backups = if (switched) other else window)
                    }
                }
                onNodeWithText("Check a backup").performClick()
                window.choose()
                runBlocking { withTimeout(10_000) { window.review() } }
                onNodeWithText("Confirm import").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                if (switch) switched = true else rotation++
                waitForIdle()
                onNodeWithText("Check a backup").assertExists()
                release.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { a.controller.reservedBytes == 0L }
            }
            a.controller.current().end()
            val expected = if (switch && pause != Pause.Commit) 0 else 1
            assertEquals(expected, a.driver.writes)
            assertEquals(expected, a.library.openDatabase().read { it.imports.receipts().size })
            assertEquals(0, b.driver.writes)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun changingDestinationsRevokesRetainedConfirmationAndNavigation() = destinations { a, b ->
        val window = a.window(proto { category("Only", 1) })
        var library by mutableStateOf(a.library)
        var picker by mutableStateOf(window)
        runComposeUiTest {
            setContent { RenkanApp(library = library, backups = picker) }
            onNodeWithText("Check a backup").performClick()
            window.choose()
            val retained = runBlocking { withTimeout(10_000) { window.review() } }
            val previous = window.frame.value
            val confirm = onNodeWithText("Confirm import").performScrollTo().retainedClick()
            library = b.library
            waitForIdle()
            runOnIdle { confirm() }
            retained.confirm()
            window.actions(previous).confirm()
            assertTrue(window.frame.value.state is BackupState.Idle)
            waitUntil(timeoutMillis = 10_000) { a.controller.reservedBytes == 0L }
            picker = b.window(proto { category("Second") })
            onAllNodesWithText("Choose a file").assertCountEquals(0)
            onNodeWithText("Check a backup").performClick()
            onNodeWithText("Choose a file").assertExists()
        }
        assertEquals(0, a.maps)
        assertEquals(0, a.driver.writes)
        assertEquals(0, b.driver.writes)
    }

    @Test
    fun rotatingTheViewKeepsTheChoiceButRevokesThePreviousActions() = destinations { a, _ ->
        val window = a.window(proto { category("Only", 1) })
        var rotation by mutableStateOf(0)
        runComposeUiTest {
            setContent { androidx.compose.runtime.key(rotation) { RenkanApp(library = a.library, backups = window) } }
            onNodeWithText("Check a backup").performClick()
            window.choose()
            val old = runBlocking { withTimeout(10_000) { window.review() } }
            val confirm = onNodeWithText("Confirm import").performScrollTo().retainedClick()
            rotation++
            waitForIdle()
            old.confirm()
            runOnIdle { confirm() }
            assertEquals(0, a.maps)
            assertEquals(RestoreStep.Confirm, window.frame.value.step)
            onNodeWithText("Check a backup").performClick()
            onNodeWithText("Confirm import").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { window.status.value is RestoreStatus.Imported }
            assertEquals(1, a.maps)
        }
    }

    @Test
    fun switchingDestinationRefusesAQueuedPicker() = pickerAcross(claimed = false, switch = true)

    @Test
    fun switchingDestinationDiscardsAnOpenPickersResult() = pickerAcross(claimed = true, switch = true)

    @Test
    fun rotatingKeepsAQueuedPicker() = pickerAcross(claimed = false, switch = false)

    @Test
    fun rotatingKeepsAnOpenPickersResult() = pickerAcross(claimed = true, switch = false)

    private fun pickerAcross(claimed: Boolean, switch: Boolean) = destinations { a, b ->
        val bytes = proto { category("Only", 1) }
        val queued = CompletableDeferred<() -> Unit>()
        val release = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        val reads = AtomicInteger()
        val window = a.controller.openWindow { entry ->
            queued.complete { if (entry.claim()) opened.incrementAndGet() }
            withContext(NonCancellable) { release.await() }
            object : PickedBackup {
                override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T {
                    reads.incrementAndGet()
                    return bytes.inputStream().use { block(it, bytes.size.toLong()) }
                }
            }
        }
        val other = b.window(byteArrayOf())
        var switched by mutableStateOf(false)
        var rotation by mutableStateOf(0)
        try {
            runComposeUiTest {
                setContent {
                    androidx.compose.runtime.key(rotation) {
                        RenkanApp(library = if (switched) b.library else a.library, backups = if (switched) other else window)
                    }
                }
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").performClick()
                val dispatch = runBlocking { withTimeout(10_000) { queued.await() } }
                if (claimed) java.awt.EventQueue.invokeLater(dispatch)
                if (claimed) waitUntil(timeoutMillis = 10_000) { opened.get() == 1 }
                if (switch) switched = true else rotation++
                waitForIdle()
                if (!claimed) {
                    val dispatched = CompletableDeferred<Unit>()
                    java.awt.EventQueue.invokeLater {
                        dispatch()
                        dispatched.complete(Unit)
                    }
                    runBlocking { withTimeout(10_000) { dispatched.await() } }
                }
                release.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { window.frame.value.state.let { it is BackupState.Idle || it is BackupState.Shown } }
            }
            assertEquals(if (claimed || !switch) 1 else 0, opened.get())
            assertEquals(if (switch) 0 else 1, reads.get())
            assertEquals(!switch, window.frame.value.state is BackupState.Shown)
            window.current().end()
            assertEquals(if (switch) 0 else 1, reads.get())
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun toolbarBackWaitsForTheCleanupOfItsOwnChoice() = backDuringCleanup(platform = false, cancelFirst = false)

    @Test
    fun platformBackWaitsForTheCleanupOfItsOwnChoice() = backDuringCleanup(platform = true, cancelFirst = false)

    @Test
    fun backAfterCancelWaitsForTheSameCleanup() = backDuringCleanup(platform = false, cancelFirst = true)

    /** A window whose provider takes until [release] to let go of the file. */
    private fun RestoreFixture.slow(reading: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) = controller.openWindow { entry ->
        if (!entry.claim()) return@openWindow null
        object : PickedBackup {
            override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T = try {
                reading.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        }
    }

    private fun backDuringCleanup(platform: Boolean, cancelFirst: Boolean) = withWindow { f ->
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val w = f.slow(reading, release)
        val later = f.controller.openWindow { if (it.claim()) awaitCancellation() else null }
        lateinit var system: () -> Unit
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w, backHandler = { enabled, action -> if (enabled) system = action }) }
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { reading.isCompleted }
                val toolbar = onNodeWithContentDescription("Back to library")
                fun back() = if (platform) runOnIdle { system() } else toolbar.performClick()
                if (cancelFirst) {
                    onNodeWithText("Cancel").performClick()
                    onNodeWithText("Choose a file").assertExists()
                }
                val captured = w.current()
                back()
                onNodeWithText("Closing the backup…").assertExists()
                onAllNodesWithText("Choose a file").assertCountEquals(0)
                back()
                assertTrue(w.current() === captured)
                onNodeWithText("Closing the backup…").assertExists()
                later.choose()
                release.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { onAllNodes(hasContentDescription("Back to library")).fetchSemanticsNodes().isEmpty() }
                waitUntil(timeoutMillis = 10_000) { f.controller.current() === later.current() }
                assertEquals(BackupState.Working(PreviewStep.Choosing), later.frame.value.state)
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").assertExists()
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun backLeavesAStartedWriteToFinish() = withWindow { f ->
        val w = f.window(proto { category("Only", 1) })
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        f.driver.beforeCommit = {
            entered.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                w.choose()
                runBlocking { withTimeout(10_000) { w.review().confirm() } }
                waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                onNodeWithContentDescription("Back to library").performClick()
                onAllNodes(hasContentDescription("Back to library")).assertCountEquals(0)
                assertTrue(w.status.value == RestoreStatus.Finishing)
                release.countDown()
                waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
            }
            assertEquals(1, f.driver.writes)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun aFinishingRestoreWithholdsDetailsWithoutOfferingARetry() = backDuringCommit(failedRead = false)

    @Test
    fun aFailedReadAfterARestoreOffersARetry() = backDuringCommit(failedRead = true)

    private fun backDuringCommit(failedRead: Boolean) = withWindow { f ->
        val w = f.window(proto { category("Private", 1) { varint(900, 1) } })
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        f.driver.beforeCommit = {
            entered.complete(Unit)
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            if (failedRead) f.driver.beforeListing = { throw java.io.IOException() }
        }
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                w.choose()
                runBlocking { withTimeout(10_000) { w.review().confirm() } }
                waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                onNodeWithContentDescription("Back to library").performClick()
                onAllNodes(hasContentDescription("Back to library")).assertCountEquals(0)
                assertTrue(w.status.value == RestoreStatus.Finishing)
                f.library.state.value.let { assertTrue(!it.categoriesCurrent && !it.updatingPrivacy) }
                onAllNodesWithText("Show hidden categories").assertCountEquals(0)
                onAllNodesWithText("Library out of date · Try again").assertCountEquals(0)
                release.countDown()
                waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
                waitForIdle()
                onAllNodesWithText("Library out of date · Try again").assertCountEquals(if (failedRead) 1 else 0)
                onAllNodesWithText("Show hidden categories").assertCountEquals(if (failedRead) 0 else 1)
            }
            assertEquals(1, f.driver.writes)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun rotatingWhileBackWaitsDoesNotBringTheScreenBack() = withWindow { f ->
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val w = f.slow(reading, release)
        var attached by mutableStateOf(true)
        try {
            runComposeUiTest {
                setContent {
                    val saved = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                    if (attached) saved.SaveableStateProvider("app") { RenkanApp(library = f.library, backups = w) }
                }
                onNodeWithText("Check a backup").performClick()
                attached = false
                waitForIdle()
                attached = true
                onNodeWithText("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { reading.isCompleted }
                onNodeWithContentDescription("Back to library").performClick()
                onNodeWithText("Closing the backup…").assertExists()
                attached = false
                waitForIdle()
                attached = true
                waitForIdle()
                onAllNodes(hasContentDescription("Back to library")).assertCountEquals(0)
                release.complete(Unit)
                waitForIdle()
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").assertExists()
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun sharedTextTakesOverFromAWaitingBack() = withWindow { f ->
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val w = f.slow(reading, release)
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var text by mutableStateOf<String?>(null)
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = w, sources = sources, shared = text, onSharedTaken = { text = null }) }
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { reading.isCompleted }
                onNodeWithContentDescription("Back to library").performClick()
                text = "hello"
                onNodeWithText("Closing the backup…").assertExists()
                assertEquals("hello", text)
                release.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { text == null }
                onNodeWithText("hello").assertExists()
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun nextTitlesKeepsTheKeyboardFocusAcrossPages() = withWindow { f ->
        val w = f.window(proto { repeat(101) { series(7, "title-$it") } })
        fun page() = (w.frame.value.state as? BackupState.Shown)?.preview?.titles?.index
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            onNodeWithText("Choose a file").performClick()
            waitUntil(timeoutMillis = 10_000) { w.frame.value.canReview }
            onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Next titles"))
            val next = onNodeWithText("Next titles").requestFocus().assertIsFocused()
            val first = next.retainedClick()
            next.performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { page() == 1 }
            next.assertIsFocused().assertIsEnabled()
            val second = w.frame.value
            runOnIdle { first() }
            waitForIdle()
            assertTrue(w.frame.value === second)
            next.performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { page() == 2 }
            next.assertIsNotEnabled()
        }
    }

    @Test
    fun aHeldPageButtonCannotTurnThePageOfAnotherChoice() = withWindow { f ->
        val w = f.window(proto { repeat(101) { series(7, "title-$it") } })
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            val next = onNodeWithText("Next titles")
            repeat(2) {
                w.choose()
                val shown = runBlocking { withTimeout(10_000) { w.frame.first { it.canReview } } }
                waitForIdle()
                onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Next titles"))
                if (it == 0) next.performTouchInput { down(center) } else {
                    next.performTouchInput { up() }
                    waitForIdle()
                    assertTrue(w.frame.value === shown)
                }
            }
        }
    }

    @Test
    fun aStuckConnectionAsksForARestartAndOffersNoImport() = withWindow { f ->
        f.driver.beforeCommit = { throw java.io.IOException() }
        f.driver.refuseRollback = true
        val w = f.window(proto { category("Only", 1) })
        w.choose()
        withTimeout(10_000) {
            w.review().confirm()
            w.status.first { it == RestoreStatus.Unknown }
        }
        val retrying = CompletableDeferred<Unit>()
        f.driver.beforeBegin = { retrying.complete(Unit) }
        runComposeUiTest {
            setContent { RenkanApp(library = f.library, backups = w) }
            onNodeWithText("Check a backup").performClick()
            onNodeWithText("Check again").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { retrying.isCompleted && w.status.value == RestoreStatus.Unknown }
            onNodeWithText("Check again").assertExists()
            onNodeWithText("close Renkan completely and open it again", substring = true).assertExists()
            onAllNodesWithText("Choose a file").assertCountEquals(0)
        }
        assertEquals(1, f.driver.writes)
    }

    @Test
    fun anUnreadableReceiptAfterReopeningStaysUnresolvedUntilItIsRead() = libraryTest { path ->
        val file = proto { category("Only", 1) }
        val first = RestoreFixture(path)
        try {
            withTimeout(10_000) {
                first.ready()
                val w = first.window(file)
                w.choose()
                w.review().confirm()
                w.status.first { it is RestoreStatus.Imported }
            }
        } finally {
            first.end()
        }
        val reopened = RestoreFixture(path, RestoreDriver().apply { refuseReceipt = true })
        try {
            withTimeout(10_000) { reopened.ready() }
            val w = reopened.window(file)
            runComposeUiTest {
                setContent { RenkanApp(library = reopened.library, backups = w) }
                onNodeWithText("Check a backup").performClick()
                fun assertUnresolved() {
                    assertTrue(reopened.library.state.value.loaded && w.status.value == RestoreStatus.Unknown)
                    onAllNodesWithText("not applied", substring = true).assertCountEquals(0)
                    onNodeWithText("Renkan can't tell whether the import was applied", substring = true).assertExists()
                    onNodeWithText("close Renkan completely and open it again", substring = true).assertExists()
                    onAllNodesWithText("Last import", substring = true).assertCountEquals(0)
                    onAllNodesWithText("Choose a file").assertCountEquals(0)
                }
                assertUnresolved()
                val before = w.current()
                w.choose()
                assertTrue(w.current() === before)

                val read = CompletableDeferred<Unit>()
                val release = java.util.concurrent.CountDownLatch(1)
                reopened.driver.beforeReceipt = {
                    read.complete(Unit)
                    check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                }
                try {
                    onNodeWithText("Check again").performScrollTo().performClick()
                    waitUntil(timeoutMillis = 10_000) { read.isCompleted }
                    onNodeWithText("Checking the last import…").assertExists()
                    onNodeWithText("No backup is open.").assertDoesNotExist()
                } finally {
                    release.countDown()
                }
                waitUntil(timeoutMillis = 10_000) { read.isCompleted && w.status.value == RestoreStatus.Unknown }
                waitForIdle()
                assertUnresolved()

                reopened.driver.refuseReceipt = false
                onNodeWithText("Check again").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { w.status.value is RestoreStatus.Imported }
                onNodeWithText("Last import", substring = true).assertExists()
            }
            assertEquals(0, reopened.maps)
            assertEquals(0, reopened.driver.writes)
            assertEquals(1, reopened.library.openDatabase().read { it.imports.receipts().size })
        } finally {
            reopened.end()
        }
    }

    @Test
    fun mismatchedSharedTextCannotCloseOrJoinAnUnrelatedPicker() = destinations { a, b ->
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val wrong = a.controller.openWindow { entry ->
            if (!entry.claim()) return@openWindow null
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        }
        wrong.choose()
        withTimeout(10_000) { entered.await() }
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var text by mutableStateOf<String?>("hello")
        try {
            runComposeUiTest {
                setContent { RenkanApp(library = b.library, sources = sources, shared = text, onSharedTaken = { text = null }, backups = wrong) }
                waitUntil(timeoutMillis = 10_000) { text == null || cancelled.isCompleted }
                assertEquals(null, text)
                assertTrue(!cancelled.isCompleted)
                onNodeWithText("hello").assertExists()
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun resultIsReachableWithoutAVisibleMember() = libraryTest { path ->
        val f = RestoreFixture(path)
        try {
            f.ready()
            val window = f.window(proto {
                category("Empty", 1)
                generatedSearch(8, query = "secret-query")
            })
            runComposeUiTest {
                setContent { RenkanApp(library = f.library, backups = window) }
                onNodeWithText("Check a backup").performClick()
                onNodeWithText("Choose a file").performClick()
                waitUntil(timeoutMillis = 10_000) { window.frame.value.canReview }
                onNodeWithText("Review import").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { window.frame.value.step == RestoreStep.Confirm }
                f.driver.beforeListing = { throw java.io.IOException() }
                onNodeWithText("Confirm import").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { window.status.value is RestoreStatus.Imported }
                runBlocking { withTimeout(10_000) { f.controller.current().end() } }
                onNodeWithText("Last import", substring = true).assertExists()
                f.driver.beforeListing = {}
                onNodeWithText("Refresh library").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { f.library.state.value.categoriesCurrent }
                assertEquals(1, f.driver.writes)
                onNodeWithText("Last import", substring = true).assertExists()
                onAllNodesWithText("secret-query", substring = true, useUnmergedTree = true).assertCountEquals(0)
            }
        } finally {
            f.end()
        }
    }
}
