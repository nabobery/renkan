package app.renkan.library.downloads

import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait

/**
 * What the downloads notification says. Its words are fixed and its numbers are counts of chapters, so it never names
 * a title, a chapter or a source. [ongoing] is true while a download runs.
 */
data class DownloadNotice(val title: String, val text: String, val progress: Progress?, val ongoing: Boolean) {
    /** The pages kept of the chapter downloading now. */
    data class Progress(val pagesKept: Int, val pages: Int) {
        init {
            require(pages > 0 && pagesKept in 0..pages) { "Progress keeps between none and all of a chapter's pages." }
        }
    }
}

/** How many download requests are queued, failed and waiting for each reason. Paused requests are the person's choice and are not counted. */
data class DownloadCounts(val queued: Int = 0, val failed: Int = 0, val waiting: Map<DownloadWait, Int> = emptyMap()) {
    init {
        require(queued >= 0 && failed >= 0 && waiting.values.all { it >= 0 }) { "Counts are not negative." }
    }

    companion object {
        fun of(statuses: Iterable<DownloadStatus>): DownloadCounts {
            var queued = 0
            var failed = 0
            val waiting = mutableMapOf<DownloadWait, Int>()
            for (status in statuses) {
                when (status) {
                    is DownloadStatus.Queued -> queued++
                    is DownloadStatus.Failed -> failed++
                    is DownloadStatus.Waiting -> waiting[status.reason] = (waiting[status.reason] ?: 0) + 1
                    is DownloadStatus.Paused -> Unit
                }
            }
            return DownloadCounts(queued, failed, waiting)
        }
    }
}

/**
 * Gives the words of the downloads notification, or null when there is nothing to show. [counts] include the request that
 * is running, which is queued. [hold] is why the queue may not run now, as [NetworkPolicy.hold] gives it.
 *
 * The first that applies is told: chapters waiting for the person, listed in the order of [DownloadWait]; then a
 * hold on a queue with chapters left; then the chapters left, with [progress] when a download runs; then the
 * chapters that failed, once none is left.
 *
 * @throws IllegalArgumentException when [progress] is given while nothing runs, or a download runs with nothing queued.
 */
fun downloadNotice(counts: DownloadCounts, hold: DownloadHold?, running: Boolean, progress: DownloadNotice.Progress? = null): DownloadNotice? {
    require(progress == null || running) { "Only a running download has progress." }
    require(!running || counts.queued > 0) { "A running download is queued." }
    val waits = DownloadWait.entries.mapNotNull { reason -> counts.waiting[reason]?.takeIf { it > 0 }?.let { waitPhrase(reason, it) } }
    val left = counted(counts.queued, "chapter left", "chapters left")
    return when {
        waits.isNotEmpty() -> DownloadNotice("Downloads need you", waits.joinToString(", "), null, running)
        counts.queued > 0 && hold == DownloadHold.Paused -> DownloadNotice("Downloads paused", left, null, running)
        counts.queued > 0 && hold != null -> DownloadNotice("Downloads waiting", holdPhrase(hold), null, running)
        running -> DownloadNotice("Downloading chapters", left, progress, ongoing = true)
        counts.queued > 0 -> DownloadNotice("Downloads queued", left, null, ongoing = false)
        counts.failed > 0 -> DownloadNotice("Downloads finished", counted(counts.failed, "chapter could not be downloaded", "chapters could not be downloaded"), null, ongoing = false)
        else -> null
    }
}

private fun holdPhrase(hold: DownloadHold): String = when (hold) {
    DownloadHold.Metered, DownloadHold.MeteredForTitle -> "Waiting for Wi-Fi or another unmetered network"
    DownloadHold.NoNetwork, DownloadHold.UnknownNetwork -> "Waiting for a network connection"
    DownloadHold.Paused -> error("A paused queue is not waiting for a network.")
}

private fun waitPhrase(reason: DownloadWait, count: Int): String = when (reason) {
    DownloadWait.SignInNeeded -> counted(count, "requires sign-in", "require sign-in")
    DownloadWait.SiteNotApproved -> counted(count, "requires website approval", "require website approval")
    DownloadWait.SourceUnavailable -> counted(count, "waits for its source", "wait for their sources")
    DownloadWait.SourceTurnedOff -> counted(count, "needs its source turned on", "need their sources turned on")
    DownloadWait.RuntimeUnsupported -> counted(count, "needs a runtime Renkan does not have", "need a runtime Renkan does not have")
    DownloadWait.AccountChanged -> counted(count, "needs you to confirm the new account", "need you to confirm the new account")
}

private fun counted(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"
