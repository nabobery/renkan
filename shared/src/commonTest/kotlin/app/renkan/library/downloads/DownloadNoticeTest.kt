package app.renkan.library.downloads

import app.renkan.library.downloads.DownloadNotice.Progress
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.DownloadWait.AccountChanged
import app.renkan.library.storage.DownloadWait.RuntimeUnsupported
import app.renkan.library.storage.DownloadWait.SignInNeeded
import app.renkan.library.storage.DownloadWait.SiteNotApproved
import app.renkan.library.storage.DownloadWait.SourceTurnedOff
import app.renkan.library.storage.DownloadWait.SourceUnavailable
import app.renkan.library.storage.ManifestRevisionId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class DownloadNoticeTest {

    private fun notice(
        queued: Int = 0,
        failed: Int = 0,
        waiting: Map<DownloadWait, Int> = emptyMap(),
        hold: DownloadHold? = null,
        running: Boolean = false,
        progress: Progress? = null,
    ) = downloadNotice(DownloadCounts(queued, failed, waiting), hold, running, progress)

    @Test
    fun nothingLeftToDownloadShowsNothing() {
        assertNull(notice())
        assertNull(notice(waiting = mapOf(SignInNeeded to 0, AccountChanged to 0)))
        for (hold in DownloadHold.entries) {
            assertNull(notice(hold = hold), "$hold")
        }
    }

    @Test
    fun aRunningDownloadCountsTheChaptersLeftAndShowsItsPages() {
        assertEquals(
            DownloadNotice("Downloading chapters", "1 chapter left", Progress(pagesKept = 3, pages = 20), ongoing = true),
            notice(queued = 1, running = true, progress = Progress(pagesKept = 3, pages = 20)),
        )
        assertEquals(
            DownloadNotice("Downloading chapters", "3 chapters left", progress = null, ongoing = true),
            notice(queued = 3, running = true),
        )
    }

    @Test
    fun aQueueThatIsNotRunningSaysItIsQueued() {
        assertEquals(DownloadNotice("Downloads queued", "1 chapter left", null, ongoing = false), notice(queued = 1))
        assertEquals(DownloadNotice("Downloads queued", "2 chapters left", null, ongoing = false), notice(queued = 2))
    }

    @Test
    fun eachNetworkHoldSaysWhatTheQueueWaitsFor() {
        val unmetered = "Waiting for Wi-Fi or another unmetered network"
        val connection = "Waiting for a network connection"
        val expected = mapOf(
            DownloadHold.Metered to unmetered,
            DownloadHold.MeteredForTitle to unmetered,
            DownloadHold.NoNetwork to connection,
            DownloadHold.UnknownNetwork to connection,
        )
        assertEquals(DownloadHold.entries.toSet() - DownloadHold.Paused, expected.keys)
        for ((hold, text) in expected) {
            assertEquals(DownloadNotice("Downloads waiting", text, null, ongoing = false), notice(queued = 2, hold = hold), "$hold")
        }
    }

    @Test
    fun aPausedQueueSaysHowManyChaptersAreLeft() {
        assertEquals(DownloadNotice("Downloads paused", "1 chapter left", null, ongoing = false), notice(queued = 1, hold = DownloadHold.Paused))
        assertEquals(DownloadNotice("Downloads paused", "4 chapters left", null, ongoing = false), notice(queued = 4, hold = DownloadHold.Paused))
    }

    @Test
    fun eachWaitReasonSaysWhatThePersonCanDoInTheSingularAndThePlural() {
        val expected = mapOf(
            SignInNeeded to ("1 needs signing in" to "2 need signing in"),
            SiteNotApproved to ("1 needs a website approved" to "2 need a website approved"),
            SourceUnavailable to ("1 waits for its source" to "2 wait for their sources"),
            SourceTurnedOff to ("1 needs its source turned on" to "2 need their sources turned on"),
            RuntimeUnsupported to ("1 needs a runtime Renkan does not have" to "2 need a runtime Renkan does not have"),
            AccountChanged to ("1 needs you to confirm the new account" to "2 need you to confirm the new account"),
        )
        assertEquals(DownloadWait.entries.toSet(), expected.keys)
        for ((reason, texts) in expected) {
            assertEquals(DownloadNotice("Downloads need you", texts.first, null, ongoing = false), notice(waiting = mapOf(reason to 1)), "$reason")
            assertEquals(DownloadNotice("Downloads need you", texts.second, null, ongoing = false), notice(waiting = mapOf(reason to 2)), "$reason")
        }
    }

    @Test
    fun severalWaitReasonsAreListedInTheOrderOfTheReasons() {
        val notice = notice(waiting = mapOf(AccountChanged to 1, SourceTurnedOff to 0, SignInNeeded to 3, SiteNotApproved to 1))
        assertEquals("3 need signing in, 1 needs a website approved, 1 needs you to confirm the new account", notice?.text)
    }

    @Test
    fun failedChaptersAreToldOnceNothingIsLeftToDownload() {
        assertEquals(DownloadNotice("Downloads finished", "1 chapter could not be downloaded", null, ongoing = false), notice(failed = 1))
        assertEquals(DownloadNotice("Downloads finished", "5 chapters could not be downloaded", null, ongoing = false), notice(failed = 5))
    }

    @Test
    fun needsYouComesFirstThenAHoldThenTheQueueThenFailures() {
        val progress = Progress(pagesKept = 1, pages = 10)
        val everything = notice(queued = 2, failed = 1, waiting = mapOf(SignInNeeded to 1), hold = DownloadHold.Metered, running = true, progress = progress)
        assertEquals(DownloadNotice("Downloads need you", "1 needs signing in", null, ongoing = true), everything)

        val held = notice(queued = 2, failed = 1, hold = DownloadHold.Metered, running = true, progress = progress)
        assertEquals(DownloadNotice("Downloads waiting", "Waiting for Wi-Fi or another unmetered network", null, ongoing = true), held)

        val paused = notice(queued = 2, failed = 1, hold = DownloadHold.Paused)
        assertEquals("Downloads paused", paused?.title)

        val running = notice(queued = 2, failed = 1, running = true, progress = progress)
        assertEquals(DownloadNotice("Downloading chapters", "2 chapters left", progress, ongoing = true), running)

        assertEquals("Downloads queued", notice(queued = 2, failed = 1)?.title)

        assertEquals("Downloads finished", notice(failed = 1, hold = DownloadHold.Paused)?.title)
        assertEquals("Downloads finished", notice(failed = 1, hold = DownloadHold.NoNetwork)?.title)
    }

    @Test
    fun countsComeFromStatusesAndLeavePausedRequestsOut() {
        val statuses = listOf(
            DownloadStatus.Queued(),
            DownloadStatus.Queued(nextAttemptAt = Instant.fromEpochMilliseconds(1_800_000_000_000)),
            DownloadStatus.Waiting(SignInNeeded),
            DownloadStatus.Waiting(SignInNeeded),
            DownloadStatus.Waiting(AccountChanged),
            DownloadStatus.Paused(DownloadPause.ByPerson),
            DownloadStatus.Paused(DownloadPause.EditionRemoved),
            DownloadStatus.Failed(DownloadFailure.RetriesExhausted),
            DownloadStatus.Failed(DownloadFailure.PagesChanged),
        )
        assertEquals(
            DownloadCounts(queued = 2, failed = 2, waiting = mapOf(SignInNeeded to 2, AccountChanged to 1)),
            DownloadCounts.of(statuses),
        )
        assertEquals(DownloadCounts(), DownloadCounts.of(listOf(DownloadStatus.Paused(DownloadPause.ByPerson))))
    }

    @Test
    fun inconsistentInputsAreRefused() {
        assertFailsWith<IllegalArgumentException> { notice(queued = 1, progress = Progress(0, 1)) }
        assertFailsWith<IllegalArgumentException> { notice(running = true) }
        assertFailsWith<IllegalArgumentException> { DownloadCounts(queued = -1) }
        assertFailsWith<IllegalArgumentException> { DownloadCounts(failed = -1) }
        assertFailsWith<IllegalArgumentException> { DownloadCounts(waiting = mapOf(SignInNeeded to -1)) }
        assertFailsWith<IllegalArgumentException> { Progress(pagesKept = 0, pages = 0) }
        assertFailsWith<IllegalArgumentException> { Progress(pagesKept = -1, pages = 3) }
        assertFailsWith<IllegalArgumentException> { Progress(pagesKept = 4, pages = 3) }
        assertEquals(Progress(3, 3), Progress(pagesKept = 3, pages = 3))
    }

    @Test
    fun noticesNameNoTitleChapterOrSource() {
        // These lines stop compiling if either function starts taking anything that can carry a name.
        val word: (DownloadCounts, DownloadHold?, Boolean, Progress?) -> DownloadNotice? = ::downloadNotice
        val count: (Iterable<DownloadStatus>) -> DownloadCounts = DownloadCounts.Companion::of

        val marker = "Moonlit Garden"
        val statuses = listOf(
            DownloadStatus.Queued(),
            DownloadStatus.Queued(),
            DownloadStatus.Waiting(SignInNeeded),
            DownloadStatus.Failed(DownloadFailure.RetriesExhausted),
        )
        val requests = statuses.mapIndexed { position, status ->
            DownloadRequest(
                id = DownloadRequestId.random(),
                chapterId = ChapterId("$marker chapter $position"),
                revisionId = ManifestRevisionId("$marker pages $position"),
                position = position,
                status = status,
                attempts = 0,
                origin = DownloadOrigin.Person,
                requestedAt = Instant.fromEpochMilliseconds(1_800_000_000_000),
            )
        }
        val counts = count(requests.map { it.status })
        val noticed = listOf(
            word(counts, null, true, Progress(2, 9)),
            word(counts.copy(waiting = emptyMap()), null, true, Progress(2, 9)),
            word(counts.copy(waiting = emptyMap()), DownloadHold.Metered, false, null),
            word(counts.copy(waiting = emptyMap(), queued = 0), null, false, null),
        )
        for (maybe in noticed) {
            val notice = assertNotNull(maybe)
            assertFalse(marker in notice.title || marker in notice.text, "$notice")
            assertFalse("Moonlit" in notice.title || "Moonlit" in notice.text, "$notice")
        }
    }

    @Test
    fun everyNoticeIsMadeOfFixedPhrasesAndCounts() {
        val titles = setOf("Downloading chapters", "Downloads queued", "Downloads waiting", "Downloads paused", "Downloads need you", "Downloads finished")
        val fixed = setOf("Waiting for Wi-Fi or another unmetered network", "Waiting for a network connection")
        val counted = listOf(
            "chapter left" to "chapters left",
            "chapter could not be downloaded" to "chapters could not be downloaded",
            "needs signing in" to "need signing in",
            "needs a website approved" to "need a website approved",
            "waits for its source" to "wait for their sources",
            "needs its source turned on" to "need their sources turned on",
            "needs a runtime Renkan does not have" to "need a runtime Renkan does not have",
            "needs you to confirm the new account" to "need you to confirm the new account",
        )
        val waitings = listOf(emptyMap<DownloadWait, Int>()) +
            DownloadWait.entries.flatMap { listOf(mapOf(it to 1), mapOf(it to 12)) } +
            listOf(DownloadWait.entries.associateWith { 2 })
        var seen = 0
        for (queued in listOf(0, 1, 12)) for (failed in listOf(0, 1, 12)) for (waiting in waitings) {
            for (hold in DownloadHold.entries + null) for (running in listOf(false, true)) {
                if (running && queued == 0) continue
                val notice = notice(queued, failed, waiting, hold, running, if (running) Progress(1, 2) else null) ?: continue
                seen++
                assertTrue(notice.title in titles, notice.title)
                for (fragment in notice.text.split(", ")) {
                    if (fragment in fixed) continue
                    val number = assertNotNull(fragment.substringBefore(' ').toIntOrNull(), "'$fragment' in $notice")
                    assertTrue(number > 0, "a count of 0 is left out: $notice")
                    val rest = fragment.substringAfter(' ')
                    val forms = assertNotNull(counted.firstOrNull { rest == it.first || rest == it.second }, "'$fragment' in $notice")
                    assertEquals(if (number == 1) forms.first else forms.second, rest, "agreement in $notice")
                }
            }
        }
        assertTrue(seen > 0)
    }
}
