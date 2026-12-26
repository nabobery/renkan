package app.renkan.library.downloads

import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SourceInstanceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class DownloadQueueRowsTest {
    private val north = DownloadSource(SourceInstanceId("north"), "North")
    private val south = DownloadSource(SourceInstanceId("south"), "South")

    private fun row(n: Int, source: DownloadSource, status: DownloadStatus = DownloadStatus.Queued(), progress: DownloadNotice.Progress? = null) =
        DownloadQueueRow(DownloadRequestId("00000000-0000-4000-8000-${n.toString().padStart(12, '0')}"), source, "Title $n", "Chapter $n", status, progress)

    @Test
    fun sectionsFollowTheFirstAppearanceOfEachSourceAndKeepQueueOrder() {
        val rows = listOf(row(1, south), row(2, north), row(3, south), row(4, north), row(5, south))
        val sections = DownloadQueueState(rows).sections
        assertEquals(listOf(south, north), sections.map { it.source })
        assertEquals(listOf(listOf(1, 3, 5), listOf(2, 4)), sections.map { section -> section.rows.map { rows.indexOf(it) + 1 } })
    }

    @Test
    fun theStateKeepsItsOwnRowsWhenTheCallersListChanges() {
        val given = mutableListOf(row(1, south), row(2, north))
        val state = DownloadQueueState(given, paused = true)
        given += row(3, south)
        given[0] = row(4, north, progress = DownloadNotice.Progress(1, 2))
        given += row(5, north, progress = DownloadNotice.Progress(1, 2))
        assertEquals(listOf(row(1, south), row(2, north)), state.rows)
        assertEquals(listOf(DownloadQueueSection(south, listOf(row(1, south))), DownloadQueueSection(north, listOf(row(2, north)))), state.sections)
        assertEquals(DownloadQueueState(listOf(row(1, south), row(2, north)), paused = true), state)
    }

    @Test
    fun anEmptyQueueHasNoSections() {
        assertEquals(emptyList(), DownloadQueueState().sections)
    }

    @Test
    fun aRunningRequestIsCountedBeforeItsPageCountIsKnown() {
        val running = row(1, north).copy(running = true)
        val state = DownloadQueueState(listOf(running, row(2, south)))
        assertEquals(1, state.running)
        assertEquals(1, state.queued)
        assertFailsWith<IllegalArgumentException> { DownloadQueueState(listOf(running, row(2, south).copy(running = true))) }
    }

    @Test
    fun onlyOneQueuedRequestRuns() {
        val progress = DownloadNotice.Progress(1, 4)
        for (status in listOf(DownloadStatus.Waiting(DownloadWait.SignInNeeded), DownloadStatus.Paused(DownloadPause.ByPerson), DownloadStatus.Failed(DownloadFailure.PagesChanged))) {
            assertFailsWith<IllegalArgumentException> { row(1, north, status, progress) }
        }
        row(1, north, DownloadStatus.Queued(Instant.fromEpochMilliseconds(1)), progress)
        assertFailsWith<IllegalArgumentException> { DownloadQueueState(listOf(row(1, north, progress = progress), row(2, north, progress = progress))) }
    }

    @Test
    fun aRequestIsListedOnceAndASourceHasOneName() {
        assertFailsWith<IllegalArgumentException> { DownloadQueueState(listOf(row(1, north), row(1, south))) }
        assertFailsWith<IllegalArgumentException> { DownloadQueueState(listOf(row(1, north), row(2, north.copy(name = "Other")))) }
    }

    @Test
    fun everyStatusHasItsOwnWords() {
        val statuses = listOf(DownloadStatus.Queued(), DownloadStatus.Queued(Instant.fromEpochMilliseconds(1))) +
            DownloadWait.entries.map { DownloadStatus.Waiting(it) } +
            DownloadPause.entries.map { DownloadStatus.Paused(it) } +
            DownloadFailure.entries.map { DownloadStatus.Failed(it) }
        val words = statuses.map { it.words() } + DOWNLOADING_WORDS
        assertEquals(words.size, words.toSet().size, "$words")
    }

    @Test
    fun aWaitingRowSaysWhatTheNoticeSaysOfOneChapter() {
        for (reason in DownloadWait.entries) {
            val notice = downloadNotice(DownloadCounts(waiting = mapOf(reason to 1)), hold = null, running = false)
            assertEquals("1 " + DownloadStatus.Waiting(reason).words().replaceFirstChar { it.lowercaseChar() }, notice?.text, "$reason")
        }
        val failed = downloadNotice(DownloadCounts(failed = 1), hold = null, running = false)
        assertEquals("1 chapter " + DownloadStatus.Failed(DownloadFailure.RetriesExhausted).words().replaceFirstChar { it.lowercaseChar() }, failed?.text)
    }
}
