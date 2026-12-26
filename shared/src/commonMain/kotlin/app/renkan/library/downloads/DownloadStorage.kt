package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState

data class StoredDownload(
    val id: OfflineCopyId,
    val edition: EditionId,
    val chapter: ChapterId,
    val title: String,
    val name: String,
    val revision: Int,
    val current: Boolean,
    val state: OfflineCopyState,
    val kept: Boolean,
    val bytes: Long,
    val removed: Boolean = false,
)

class DownloadUsage(val rule: Retention, val copies: List<StoredDownload>) {
    val byTitle = copies.groupBy { it.edition }
    val bytes = copies.sumOf { it.bytes }
}

data class RetentionPreview(val rule: Retention, val copies: List<StoredDownload>)

interface DownloadStorage {
    suspend fun usage(): DownloadUsage
    suspend fun preview(rule: Retention): RetentionPreview

    /** Returns false without changing the rule if the copies to release have changed. */
    suspend fun apply(preview: RetentionPreview): Boolean

    suspend fun keep(id: OfflineCopyId, kept: Boolean)
    suspend fun delete(download: StoredDownload)
}
