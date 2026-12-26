package app.renkan.library.downloads

import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadRequestStaleException
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.SourceInstanceId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

sealed interface ChapterChoice {
    val edition: EditionId

    data class Next(override val edition: EditionId, val count: Int) : ChapterChoice
    data class Selected(override val edition: EditionId, val chapters: List<ChapterId>) : ChapterChoice
}

internal fun ChapterChoice.pick(reader: LibraryReader, source: SourceInstanceId): List<ChapterId> {
    val title = reader.edition(edition)
    if (title == null || !title.added || title.removedAt != null || reader.remote.remoteEdition(edition)?.sourceId != source) {
        throw DownloadRequestStaleException("The title is no longer in the library with this source.")
    }
    val candidates = reader.downloads.candidates(edition)
    return when (this) {
        is ChapterChoice.Next -> NextUnread.pick(candidates, count)
        is ChapterChoice.Selected -> {
            val byId = candidates.associateBy { it.id }
            chapters.distinct().filter { id ->
                val chapter = byId[id] ?: throw DownloadRequestStaleException("The chapter is no longer part of this title.")
                chapter.listed && (chapter.needsDownload || chapter.awaitingAccount)
            }
        }
    }
}

interface Downloads {
    val state: StateFlow<DownloadQueueState>
    val message: StateFlow<String?>
    val canRequest: Boolean
    fun dismissMessage()

    suspend fun account(source: SourceInstanceId): AccountToken?

    /** The chapters this choice would add now, or null if the library could not be checked. */
    fun preview(source: SourceInstanceId, choice: ChapterChoice): Flow<List<ChapterId>?>

    fun start(confirmed: AccountConfirmation, choice: ChapterChoice, shownCount: Int)
    fun pause(id: DownloadRequestId, expected: DownloadState)
    fun pauseAll()
    fun resumeAll()
    fun retry(id: DownloadRequestId)
    fun moveTo(id: DownloadRequestId, expected: DownloadState, position: Int)
    fun cancel(id: DownloadRequestId, expected: DownloadState)
}
