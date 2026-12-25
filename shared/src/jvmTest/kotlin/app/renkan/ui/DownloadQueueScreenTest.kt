package app.renkan.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.downloads.DownloadNotice
import app.renkan.library.downloads.DownloadQueueRow
import app.renkan.library.downloads.DownloadQueueState
import app.renkan.library.downloads.DownloadSource
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SourceInstanceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class DownloadQueueScreenTest {
    private val north = DownloadSource(SourceInstanceId("north"), "North")
    private val south = DownloadSource(SourceInstanceId("south"), "South")
    private val calls = mutableListOf<String>()

    private fun id(n: Int) = DownloadRequestId("00000000-0000-4000-8000-${n.toString().padStart(12, '0')}")

    private fun row(n: Int, source: DownloadSource = north, status: DownloadStatus = DownloadStatus.Queued(), progress: DownloadNotice.Progress? = null) =
        DownloadQueueRow(id(n), source, "Title $n", "Chapter $n", status, progress)

    private val waitWords = mapOf(
        DownloadWait.SignInNeeded to "Requires sign-in",
        DownloadWait.SiteNotApproved to "Requires website approval",
        DownloadWait.SourceUnavailable to "Waits for its source",
        DownloadWait.SourceTurnedOff to "Needs its source turned on",
        DownloadWait.RuntimeUnsupported to "Needs a runtime Renkan does not have",
        DownloadWait.AccountChanged to "Needs you to confirm the new account",
    )
    private val pauseWords = mapOf(
        DownloadPause.ByPerson to "Paused",
        DownloadPause.EditionRemoved to "Paused because its title was removed from the library",
    )
    private val failureWords = mapOf(
        DownloadFailure.RetriesExhausted to "Could not be downloaded",
        DownloadFailure.PagesChanged to "Could not be downloaded because the source lists other pages now",
    )

    private fun everyStatus(): List<Pair<DownloadStatus, String>> =
        listOf(DownloadStatus.Queued() to "Queued", DownloadStatus.Queued(Instant.fromEpochMilliseconds(1)) to "Queued to try again") +
            DownloadWait.entries.map { DownloadStatus.Waiting(it) to waitWords.getValue(it) } +
            DownloadPause.entries.map { DownloadStatus.Paused(it) to pauseWords.getValue(it) } +
            DownloadFailure.entries.map { DownloadStatus.Failed(it) to failureWords.getValue(it) }

    private fun androidx.compose.ui.test.ComposeUiTest.show(initial: DownloadQueueState, update: ((DownloadQueueState) -> Unit) -> Unit = {}) {
        var state by mutableStateOf(initial)
        update { state = it }
        setContent {
            DownloadQueueScreen(
                state = state,
                onBack = { calls += "back" },
                onPauseAll = { calls += "pauseAll" },
                onResumeAll = { calls += "resumeAll" },
                onCancel = { calls += "cancel ${it.value}" },
                onRetry = { calls += "retry ${it.value}" },
            )
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.texts(tag: String): List<List<String>> =
        onAllNodesWithTag(tag).fetchSemanticsNodes().map { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    @Test
    fun everyStatusAndReasonShowsItsWords() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState()) { set = it }
        everyStatus().forEachIndexed { n, (status, words) ->
            set(DownloadQueueState(listOf(row(n, status = status))))
            waitForIdle()
            assertEquals(listOf(listOf("Title $n", "Chapter $n", words)), texts(DOWNLOAD_ROW_TAG), "$status")
        }
        set(DownloadQueueState(listOf(row(99, progress = DownloadNotice.Progress(2, 5)))))
        waitForIdle()
        assertEquals(listOf(listOf("Title 99", "2/5", "Chapter 99", "Downloading")), texts(DOWNLOAD_ROW_TAG))
    }

    @Test
    fun rowsAreGroupedBySourceInQueueOrder() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1, south), row(2, north), row(3, south), row(4, north))))
        assertEquals(listOf(listOf("South (2)"), listOf("North (2)")), texts(DOWNLOAD_SECTION_TAG))
        assertEquals(listOf("Title 1", "Title 3", "Title 2", "Title 4"), texts(DOWNLOAD_ROW_TAG).map { it.first() })
        onNodeWithText("4").assertExists()
    }

    @Test
    fun anEmptyQueueSaysSoAndOffersNoQueueActions() = runComposeUiTest {
        show(DownloadQueueState(paused = true))
        onNodeWithText(NO_DOWNLOADS).assertExists()
        onNodeWithText("Pause all").assertDoesNotExist()
        onNodeWithText("Resume all").assertDoesNotExist()
        assertEquals(emptyList(), texts(DOWNLOAD_ROW_TAG))
        onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("back"), calls)
    }

    @Test
    fun theTopBarPausesARunningQueueAndResumesAPausedOne() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState(listOf(row(1)))) { set = it }
        onNodeWithText("Resume all").assertDoesNotExist()
        onNodeWithText("Pause all").performClick()
        set(DownloadQueueState(listOf(row(1)), paused = true))
        waitForIdle()
        onNodeWithText("Pause all").assertDoesNotExist()
        onNodeWithText("Resume all").performClick()
        assertEquals(listOf("pauseAll", "resumeAll"), calls)
    }

    @Test
    fun cancelAndRetryNameTheirRow() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1), row(2, status = DownloadStatus.Failed(DownloadFailure.RetriesExhausted)), row(3, south))))
        onNodeWithContentDescription("More actions for Title 3, Chapter 3 from South").performClick()
        onNodeWithText("Cancel").performClick()
        onNodeWithContentDescription("More actions for Title 2, Chapter 2 from North").performClick()
        onNodeWithText("Retry").performClick()
        onNodeWithContentDescription("More actions for Title 2, Chapter 2 from North").performClick()
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel ${id(3).value}", "retry ${id(2).value}", "cancel ${id(2).value}"), calls)
    }

    @Test
    fun theSameChapterFromTwoSourcesHasItsOwnMenu() = runComposeUiTest {
        val twin = { n: Int, source: DownloadSource -> DownloadQueueRow(id(n), source, "Same title", "Chapter 1", DownloadStatus.Failed(DownloadFailure.RetriesExhausted)) }
        show(DownloadQueueState(listOf(twin(1, north), twin(2, south))))
        onNodeWithContentDescription("More actions for Same title, Chapter 1 from South").performClick()
        onNodeWithText("Retry").performClick()
        onNodeWithContentDescription("More actions for Same title, Chapter 1 from North").performClick()
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf("retry ${id(2).value}", "cancel ${id(1).value}"), calls)
    }

    @Test
    fun onlyAFailedRequestOffersRetry() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState()) { set = it }
        val statuses = everyStatus().map { it.first }
        statuses.forEachIndexed { n, status ->
            set(DownloadQueueState(listOf(row(n, status = status))))
            waitForIdle()
            onNodeWithContentDescription("More actions for Title $n, Chapter $n from North").performClick()
            onNodeWithText("Cancel").assertExists()
            if (status is DownloadStatus.Failed) onNodeWithText("Retry").assertExists() else onNodeWithText("Retry").assertDoesNotExist()
        }
        assertEquals(emptyList(), calls)
    }

    @Test
    fun onlyTheRunningRowShowsProgress() = runComposeUiTest {
        val progressBar = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState(listOf(row(1), row(2, progress = DownloadNotice.Progress(3, 10)), row(3, status = DownloadStatus.Paused(DownloadPause.ByPerson))))) { set = it }
        assertEquals(1, onAllNodes(progressBar).fetchSemanticsNodes().size)
        assertEquals(listOf("Title 2", "3/10", "Chapter 2", "Downloading"), texts(DOWNLOAD_ROW_TAG)[1])
        onNodeWithText("3/10").assertExists()
        set(DownloadQueueState(listOf(row(1), row(2), row(3, status = DownloadStatus.Paused(DownloadPause.ByPerson)))))
        waitForIdle()
        assertEquals(0, onAllNodes(progressBar).fetchSemanticsNodes().size)
        onNodeWithText("3/10").assertDoesNotExist()
    }

    @Test
    fun theProgressBarShowsThePagesKept() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState(listOf(row(1, progress = DownloadNotice.Progress(3, 10))))) { set = it }
        fun shown(): ProgressBarRangeInfo =
            onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        fun assertShows(expected: Float, kept: Int, pages: Int) {
            val info = shown()
            assertEquals(0f..1f, info.range, "a determinate bar for $kept/$pages")
            assertEquals(expected, info.current, 0.000001f, "$kept/$pages")
            if (kept > 0) assertTrue(info.current > 0f, "$kept/$pages shows some progress")
            onNodeWithText("$kept/$pages").assertExists()
        }
        assertShows(0.3f, 3, 10)
        for ((kept, pages) in listOf(7 to 10, 0 to 10, 10 to 10, 1 to 1_000_000, 999_999 to 1_000_000)) {
            set(DownloadQueueState(listOf(row(1, progress = DownloadNotice.Progress(kept, pages)))))
            waitForIdle()
            assertShows(kept.toFloat() / pages, kept, pages)
        }
    }
}
