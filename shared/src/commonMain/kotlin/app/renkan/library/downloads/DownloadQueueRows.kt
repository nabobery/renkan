// Based on DownloadQueueViewModel.kt of Mihon (https://github.com/mihonapp/mihon, commit
// f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan changed it: the sections are built from Renkan's download requests by a pure function instead of a ViewModel.

package app.renkan.library.downloads

import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.SourceInstanceId

/** The pages kept of the chapter downloading now. */
data class DownloadPageProgress(val pagesKept: Int, val pages: Int) {
    init {
        require(pages > 0 && pagesKept in 0..pages) { "Progress keeps between none and all of a chapter's pages." }
    }
}

/** A source of downloads, as the queue screen names it. */
data class DownloadSource(val id: SourceInstanceId, val name: String)

/** One chapter in the download queue. Only the running request, which is queued, has [progress]. */
data class DownloadQueueRow(
    val id: DownloadRequestId,
    val source: DownloadSource,
    val title: String,
    val chapter: String,
    val status: DownloadStatus,
    val progress: DownloadPageProgress? = null,
) {
    init {
        require(progress == null || status is DownloadStatus.Queued) { "Only a queued request runs." }
    }
}

/** The rows of the queue from one source, in queue order. */
data class DownloadQueueSection(val source: DownloadSource, val rows: List<DownloadQueueRow>)

/**
 * What the download queue screen shows: [rows] in queue order, and whether the person paused the queue. Sections
 * follow the order in which their sources first appear in the queue. The state keeps its own copy of the rows it is
 * given, so changing the caller's list afterwards changes nothing here.
 */
class DownloadQueueState(rows: List<DownloadQueueRow> = emptyList(), val paused: Boolean = false) {
    val rows: List<DownloadQueueRow> = rows.toList()

    init {
        val rows = this.rows
        require(rows.distinctBy { it.id }.size == rows.size) { "A request is in the queue once." }
        require(rows.count { it.progress != null } <= 1) { "One request runs at a time." }
        require(rows.groupBy { it.source.id }.values.all { same -> same.distinctBy { it.source.name }.size == 1 }) { "A source has one name." }
    }

    val sections: List<DownloadQueueSection> = this.rows.groupBy { it.source.id }.map { (_, rows) -> DownloadQueueSection(rows.first().source, rows) }

    override fun equals(other: Any?) = other is DownloadQueueState && rows == other.rows && paused == other.paused

    override fun hashCode() = 31 * rows.hashCode() + paused.hashCode()

    override fun toString() = "DownloadQueueState(rows=$rows, paused=$paused)"
}
