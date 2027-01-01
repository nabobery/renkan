package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.library.NotificationStatus
import app.renkan.library.offline.DownloadController
import app.renkan.library.offline.DownloadQueueStop
import app.renkan.library.offline.QueueFixture
import app.renkan.library.offline.queueTest
import app.renkan.library.downloads.DownloadNotice
import app.renkan.library.downloads.DownloadQueueRow
import app.renkan.library.downloads.DownloadQueueState
import app.renkan.library.downloads.DownloadSource
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.rawExecute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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

    private fun androidx.compose.ui.test.ComposeUiTest.show(
        initial: DownloadQueueState,
        notificationStatus: NotificationStatus = NotificationStatus.NotApplicable,
        modifier: Modifier = Modifier,
        update: ((DownloadQueueState) -> Unit) -> Unit = {},
    ) {
        var state by mutableStateOf(initial)
        update { state = it }
        setContent {
            DownloadQueueScreen(
                state = state,
                notificationStatus = notificationStatus,
                modifier = modifier,
                onBack = { calls += "back" },
                onPauseAll = { calls += "pauseAll" },
                onResumeAll = { calls += "resumeAll" },
                onCancel = { id, expected -> calls += "cancel ${id.value} $expected" },
                onPause = { id, expected -> calls += "pause ${id.value} $expected" },
                onMove = { id, expected, position -> calls += "move ${id.value} $expected $position" },
                onRetry = { calls += "retry ${it.value}" },
            )
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.texts(tag: String): List<List<String>> =
        onAllNodesWithTag(tag).fetchSemanticsNodes().map { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    @Test
    fun storedRequestsCanBeCancelledButNotRestartedWithoutSources() = queueTest {
        val (one, two) = chapters(source())
        val (failed, paused) = enqueue(one, two)
        db.write {
            it.downloads.finish(failed.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted))
            it.downloads.pause(paused.id, DownloadState.Queued)
        }
        val downloads = DownloadController(db, gateway, queue, scope, canRequest = false)
        runComposeUiTest {
            setContent { RenkanApp(downloads = downloads) }
            onNodeWithContentDescription("Download queue").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 2 }
            onNodeWithText("Resume all").assertDoesNotExist()
            onNodeWithText("Sources aren't available on this device.").assertIsDisplayed()
            val row = downloads.state.value.rows.first { it.id == failed.id }
            onNodeWithContentDescription("More actions for ${row.title}, ${row.chapter} from ${row.source.name}").performClick()
            onNodeWithText("Retry").assertDoesNotExist()
            onNodeWithText("Cancel").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.singleOrNull()?.id == paused.id }
        }
    }

    @Test
    fun notificationSettingsFollowTheStatusWithoutBlockingTheQueue() = queueTest {
        enqueue(chapters(source()).first())
        val downloads = DownloadController(db, gateway, queue, scope)
        val status = MutableStateFlow(NotificationStatus.Off)
        var settingsOpened = 0
        runComposeUiTest {
            setContent {
                RenkanApp(downloads = downloads, notificationStatus = status, onOpenNotificationSettings = { settingsOpened++ })
            }
            onNodeWithContentDescription("Download queue").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 1 }
            onNodeWithText("Download notifications are off").assertIsDisplayed()
            onNodeWithText("Download progress won't show outside the app.").assertIsDisplayed()
            onNodeWithText("Open settings").performClick()
            assertEquals(1, settingsOpened)
            onNodeWithText("Pause all").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.pausedCount == 1 }
            onNodeWithText("Resume all").assertIsDisplayed()

            for (hidden in listOf(NotificationStatus.On, NotificationStatus.RefreshOff, NotificationStatus.NotApplicable)) {
                status.value = NotificationStatus.DownloadsOff
                waitForIdle()
                onNodeWithText("Download notifications are off").assertIsDisplayed()
                status.value = hidden
                waitForIdle()
                onNodeWithText("Download notifications are off").assertDoesNotExist()
                onNodeWithText("Open settings").assertDoesNotExist()
            }
        }
    }

    @Test
    fun theDefaultLauncherShowsNoNotificationSettings() = queueTest {
        enqueue(chapters(source()).first())
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(downloads = downloads) }
            onNodeWithContentDescription("Download queue").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 1 }
            onNodeWithText("Pause all").assertIsDisplayed()
            onNodeWithText("Download notifications are off").assertDoesNotExist()
            onNodeWithText("Open settings").assertDoesNotExist()
        }
    }

    @Test
    fun notificationWarningStaysAtTheTopWhileOnlyTheQueueMessageIsCentred() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState(loading = true), NotificationStatus.Off, Modifier.size(400.dp, 700.dp)) { set = it }
        fun checkLayout(message: String?) {
            waitForIdle()
            val viewport = onNode(hasScrollAction()).getBoundsInRoot()
            val warning = onNodeWithText("Download notifications are off").assertIsDisplayed().getBoundsInRoot()
            assertTrue(warning.top - viewport.top in 0.dp..24.dp, "Warning at ${warning.top}, list at ${viewport.top}")
            if (message != null) {
                val button = onNodeWithText("Open settings").getBoundsInRoot()
                val expected = (maxOf(warning.bottom, button.bottom) + viewport.bottom) / 2
                val text = onNodeWithText(message).getBoundsInRoot()
                val center = (text.top + text.bottom) / 2
                assertTrue(center in (expected - 4.dp)..(expected + 4.dp), "Message at $center, expected near $expected")
            }
        }
        checkLayout("Loading downloads…")
        set(DownloadQueueState())
        checkLayout(NO_DOWNLOADS)
        set(DownloadQueueState(listOf(row(1))))
        checkLayout(null)
    }

    @Test
    fun aShortEmptyQueueCanScrollPastTheWarningAndBack() = runComposeUiTest {
        show(DownloadQueueState(), NotificationStatus.Off, Modifier.size(320.dp, 120.dp))
        onNodeWithText(NO_DOWNLOADS).performScrollTo().assertIsDisplayed()
        onNodeWithText("Open settings").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun largeTextKeepsTheExplanationTogetherAboveTheSettingsButton() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.size(360.dp, 480.dp)) { NotificationsOffRow {} }
            }
        }
        val explanation = onNode(hasText("Download notifications are off") and hasText("Download progress won't show outside the app."))
            .assertIsDisplayed().getBoundsInRoot()
        val button = onNodeWithText("Open settings").assertIsDisplayed().getBoundsInRoot()
        assertTrue(button.top >= explanation.bottom + 8.dp)
    }

    @Test
    fun chapterActionsStayReachableInAShortWindowWithNotificationsOff() = queueTest {
        enqueue(chapters(source()).first())
        val downloads = DownloadController(db, gateway, queue, scope)
        var status by mutableStateOf(NotificationStatus.On)
        runComposeUiTest {
            setContent {
                Box(Modifier.size(400.dp, 190.dp)) {
                    DownloadQueueScreen(downloads, onBack = {}, notificationStatus = status)
                }
            }
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 1 }
            onNodeWithText("Pause all").assertIsDisplayed()
            status = NotificationStatus.DownloadsOff
            waitForIdle()
            onNodeWithText("Download notifications are off").assertIsDisplayed()
            val menu = hasContentDescription("More actions for Seed, 1 from Komga")
            onNode(hasScrollToNodeAction()).assertIsDisplayed().performScrollToNode(hasAnyDescendant(menu) or menu)
            onNode(menu).assertIsDisplayed().performClick()
            onNodeWithText("Cancel").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.isEmpty() }
            onNodeWithText(NO_DOWNLOADS).assertIsDisplayed()
            onNodeWithText("Open settings").assertIsDisplayed()
        }
    }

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
        onNodeWithText("Open settings").assertDoesNotExist()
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
        assertEquals(listOf("cancel ${id(3).value} Queued", "retry ${id(2).value}", "cancel ${id(2).value} Failed"), calls)
    }

    @Test
    fun theSameChapterFromTwoSourcesHasItsOwnMenu() = runComposeUiTest {
        val twin = { n: Int, source: DownloadSource -> DownloadQueueRow(id(n), source, "Same title", "Chapter 1", DownloadStatus.Failed(DownloadFailure.RetriesExhausted)) }
        show(DownloadQueueState(listOf(twin(1, north), twin(2, south))))
        onNodeWithContentDescription("More actions for Same title, Chapter 1 from South").performClick()
        onNodeWithText("Retry").performClick()
        onNodeWithContentDescription("More actions for Same title, Chapter 1 from North").performClick()
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf("retry ${id(2).value}", "cancel ${id(1).value} Failed"), calls)
    }

    @Test
    fun onlyAnExhaustedRequestOffersRetry() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState()) { set = it }
        val statuses = everyStatus().map { it.first }
        statuses.forEachIndexed { n, status ->
            set(DownloadQueueState(listOf(row(n, status = status))))
            waitForIdle()
            onNodeWithContentDescription("More actions for Title $n, Chapter $n from North").performClick()
            onNodeWithText("Cancel").assertExists()
            if (status == DownloadStatus.Failed(DownloadFailure.RetriesExhausted)) onNodeWithText("Retry").assertExists() else onNodeWithText("Retry").assertDoesNotExist()
        }
        assertEquals(emptyList(), calls)
    }

    @Test
    fun aFullDeviceExplainsWhyDownloadsStopped() = stoppedQueue(
        DownloadQueueStop.StorageFull, "Downloads stopped because the device is full.",
    ) { files.free = QueueFixture.HEADROOM }

    @Test
    fun unavailableStorageExplainsWhyDownloadsStopped() = stoppedQueue(
        DownloadQueueStop.StorageUnavailable, "Downloads stopped because the device could not store the pages.",
    ) { files.corrupt = true }

    @Test
    fun anUnsavedOutcomeExplainsWhyDownloadsStopped() = stoppedQueue(
        DownloadQueueStop.StatusNotSaved, "Downloads stopped because Renkan could not save the queue status.",
    ) {
        rawExecute(path, "CREATE TRIGGER refuse_finish BEFORE DELETE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
    }

    private fun stoppedQueue(reason: DownloadQueueStop, message: String, prepare: QueueFixture.() -> Unit) = queueTest {
        enqueue(chapters(source()).first())
        prepare()
        val downloads = DownloadController(db, gateway, queue, scope)
        start()
        queue.state.first { it.stopped == reason && it.running == null }
        runComposeUiTest {
            setContent { DownloadQueueScreen(downloads, onBack = {}) }
            // A queue stopped for its device tries again once it is asked to check the device, as its start may ask after the stop.
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.let { it.rows.size == 1 && it.stopped == reason } }
            onNodeWithText(message).assertExists()
        }
    }

    @Test
    fun openingTheQueueDoesNotSayItIsEmptyBeforeReadingIt() = queueTest {
        enqueue(chapters(source()).first())
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            show(downloads.state.value)
            onNodeWithText(NO_DOWNLOADS).assertDoesNotExist()
            onNodeWithText("Loading downloads…").assertExists()
        }
    }

    @Test
    fun downloadingIsShownBeforePageCountsAreAvailable() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1).copy(running = true))))
        onNodeWithText("0 queued · 1 running · 0 paused · 0 failed").assertExists()
        onNodeWithText("Downloading").assertExists()
        assertEquals(0, onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).fetchSemanticsNodes().size)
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

    @Test
    fun countsSeparateTheRunningRequestAndBothBulkActionsWorkInAMixedQueue() = runComposeUiTest {
        show(DownloadQueueState(listOf(
            row(1), row(2, progress = DownloadNotice.Progress(1, 2)),
            row(3, status = DownloadStatus.Paused(DownloadPause.ByPerson)),
            row(4, status = DownloadStatus.Failed(DownloadFailure.RetriesExhausted)),
            row(5, status = DownloadStatus.Waiting(DownloadWait.AccountChanged)),
        )))
        onNodeWithText("1 queued · 1 running · 1 paused · 1 failed · 1 waiting").assertExists()
        onNodeWithText("Pause all").performClick()
        onNodeWithText("Resume all").performClick()
        onNodeWithContentDescription("More actions for Title 2, Chapter 2 from North").performClick()
        onNodeWithText("Pause").performClick()
        onNodeWithContentDescription("More actions for Title 5, Chapter 5 from North").performClick()
        onNodeWithText("Pause").assertDoesNotExist()
        assertEquals(listOf("pauseAll", "resumeAll", "pause ${id(2).value} Queued"), calls)
    }

    @Test
    fun cancellingFromAnOpenMenuStillNamesTheRequestAsItStartsRunning() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState(listOf(row(1), row(2)))) { set = it }
        onNodeWithContentDescription("More actions for Title 2, Chapter 2 from North").performClick()
        set(DownloadQueueState(listOf(row(2, progress = DownloadNotice.Progress(0, 3)))))
        waitForIdle()
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel ${id(2).value} Queued"), calls)
    }

    @Test
    fun dragTargetsAQueuePositionEvenWithAnInterveningSource() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1), row(2, south), row(3))))
        val from = onNodeWithContentDescription("Reorder Title 1, Chapter 1 from North")
        val to = onNodeWithContentDescription("Reorder Title 3, Chapter 3 from North")
        val distance = to.fetchSemanticsNode().boundsInRoot.center.y - from.fetchSemanticsNode().boundsInRoot.center.y
        from.performTouchInput { swipe(center, center + Offset(0f, distance)) }
        assertEquals(listOf("move ${id(1).value} Queued 2"), calls)
    }

    @Test
    fun aDragUsesTheCurrentSectionWhenPositionsStayTheSame() = runComposeUiTest {
        var set: (DownloadQueueState) -> Unit = {}
        show(DownloadQueueState(listOf(row(1), row(2, south), row(3)))) { set = it }
        val from = onNodeWithContentDescription("Reorder Title 1, Chapter 1 from North")
        from.performTouchInput { down(center) }
        set(DownloadQueueState(listOf(row(1), row(2), row(3))))
        waitForIdle()
        val to = onNodeWithContentDescription("Reorder Title 2, Chapter 2 from North")
        val distance = to.fetchSemanticsNode().boundsInRoot.center.y - from.fetchSemanticsNode().boundsInRoot.center.y
        from.performTouchInput {
            moveBy(Offset(0f, distance))
            up()
        }
        assertEquals(listOf("move ${id(1).value} Queued 1"), calls)
    }

    @Test
    fun moveOnePlaceSkipsInterveningSources() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1), row(2, south), row(3), row(4, south), row(5))))
        onNodeWithContentDescription("More actions for Title 3, Chapter 3 from North").performClick()
        onNodeWithText("Move up").performClick()
        onNodeWithContentDescription("More actions for Title 3, Chapter 3 from North").performClick()
        onNodeWithText("Move down").performClick()
        assertEquals(listOf("move ${id(3).value} Queued 0", "move ${id(3).value} Queued 4"), calls)
    }

    @Test
    fun adjacentMovesToTheEndsAreOfferedOnlyOnce() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1), row(2), row(3))))
        onNodeWithContentDescription("More actions for Title 2, Chapter 2 from North").performClick()
        onNodeWithText("Move up").assertExists()
        onNodeWithText("Move down").assertExists()
        onNodeWithText("Move to top").assertDoesNotExist()
        onNodeWithText("Move to bottom").assertDoesNotExist()
    }

    @Test
    fun theMenuCanMoveOnePlaceInEitherDirection() = runComposeUiTest {
        show(DownloadQueueState((1..5).map { row(it) }))
        onNodeWithContentDescription("More actions for Title 3, Chapter 3 from North").performClick()
        onNodeWithText("Move up").performClick()
        onNodeWithContentDescription("More actions for Title 3, Chapter 3 from North").performClick()
        onNodeWithText("Move down").performClick()
        assertEquals(listOf("move ${id(3).value} Queued 1", "move ${id(3).value} Queued 3"), calls)
    }

    @Test
    fun theMenuMovesBetweenSourcesAndDoesNotOfferToMovePastTheEnds() = runComposeUiTest {
        show(DownloadQueueState(listOf(row(1), row(2, south))))
        onNodeWithContentDescription("More actions for Title 2, Chapter 2 from South").performClick()
        onNodeWithText("Move to bottom").assertDoesNotExist()
        onNodeWithText("Move to top").performClick()
        onNodeWithContentDescription("More actions for Title 1, Chapter 1 from North").performClick()
        onNodeWithText("Move to top").assertDoesNotExist()
        onNodeWithText("Move to bottom").performClick()
        assertEquals(listOf("move ${id(2).value} Queued 0", "move ${id(1).value} Queued 1"), calls)
    }

    @Test
    fun cancelFromTheMenuEndsARunningPageAndRemovesTheRequest() = queueTest {
        val (chapter) = chapters(source())
        val body = stalled(0)
        respond = { _, _ -> body.image(QueueFixture.IMAGES[0].size.toLong()) }
        enqueue(chapter)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { DownloadQueueScreen(downloads, onBack = {}) }
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 1 }
            onNodeWithContentDescription("More actions for Seed, 1 from Komga").performClick()
            start()
            waitUntil(timeoutMillis = 5_000) { body.stalled.isCompleted && downloads.state.value.rows.singleOrNull()?.progress != null }
            onNodeWithText("Cancel").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.isEmpty() }
            onNodeWithText(NO_DOWNLOADS).assertExists()
        }
        assertTrue(body.closed.isCompleted)
        assertNull(request(chapter))
        assertNull(queue.state.value.running)
        assertTrue(kept(chapter).isEmpty())
    }
}
