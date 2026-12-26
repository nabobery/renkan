// Based on DownloadQueueViewModel.kt of Mihon (https://github.com/mihonapp/mihon, commit
// f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan changed it: the sections are built from Renkan's download requests by a pure function instead of a ViewModel.

package app.renkan.library.downloads

import app.renkan.library.offline.DownloadQueueStop
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SourceInstanceId

/** A source of downloads, as the queue screen names it. */
data class DownloadSource(val id: SourceInstanceId, val name: String)

/** One chapter in the download queue. Only the running request, which is queued, has [progress]. */
data class DownloadQueueRow(
    val id: DownloadRequestId,
    val source: DownloadSource,
    val title: String,
    val chapter: String,
    val status: DownloadStatus,
    val progress: DownloadNotice.Progress? = null,
    val running: Boolean = progress != null,
) {
    val canPause get() = status is DownloadStatus.Queued || status is DownloadStatus.Waiting && status.reason != DownloadWait.AccountChanged

    init {
        require(progress == null || running)
        require(!running || status is DownloadStatus.Queued) { "Only a queued request runs." }
    }
}

/** The rows of the queue from one source, in queue order. */
data class DownloadQueueSection(val source: DownloadSource, val rows: List<DownloadQueueRow>)

/**
 * The [rows] in queue order, whether the person [paused] the queue and why it [stopped], if it did. Sections
 * follow the order in which their sources first appear in the queue. The state keeps its own copy of the rows it is
 * given, so changing the caller's list afterwards changes nothing here.
 */
class DownloadQueueState(
    rows: List<DownloadQueueRow> = emptyList(),
    val paused: Boolean = false,
    val loading: Boolean = false,
    val stopped: DownloadQueueStop? = null,
) {
    val rows: List<DownloadQueueRow> = rows.toList()

    init {
        val rows = this.rows
        require(rows.distinctBy { it.id }.size == rows.size) { "A request is in the queue once." }
        require(rows.count { it.running } <= 1) { "One request runs at a time." }
        require(rows.groupBy { it.source.id }.values.all { same -> same.distinctBy { it.source.name }.size == 1 }) { "A source has one name." }
    }

    val running = this.rows.count { it.running }
    val queued = this.rows.count { it.status is DownloadStatus.Queued } - running
    val pausedCount = this.rows.count { it.status is DownloadStatus.Paused }
    val failed = this.rows.count { it.status is DownloadStatus.Failed }
    val waiting = this.rows.count { it.status is DownloadStatus.Waiting }
    val canResumeAll = paused || this.rows.any { it.status == DownloadStatus.Paused(DownloadPause.ByPerson) }
    val canPauseAll = !paused && this.rows.any { it.canPause }

    val sections: List<DownloadQueueSection> = this.rows.groupBy { it.source.id }.map { (_, rows) -> DownloadQueueSection(rows.first().source, rows) }

    override fun equals(other: Any?) = other is DownloadQueueState &&
        rows == other.rows && paused == other.paused && loading == other.loading && stopped == other.stopped

    override fun hashCode() = 31 * (31 * (31 * rows.hashCode() + paused.hashCode()) + loading.hashCode()) + stopped.hashCode()

    override fun toString() = "DownloadQueueState(rows=$rows, paused=$paused, loading=$loading, stopped=$stopped)"
}
