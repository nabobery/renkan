package app.renkan.library.downloads

import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.SourceInstanceId
import kotlinx.coroutines.flow.StateFlow

sealed interface ChapterChoice {
    data class Next(val edition: EditionId, val count: Int) : ChapterChoice
    data class Selected(val chapters: List<ChapterId>) : ChapterChoice
}

interface Downloads {
    val state: StateFlow<DownloadQueueState>
    val message: StateFlow<String?>
    val canRequest: Boolean
    fun dismissMessage()

    suspend fun account(source: SourceInstanceId): AccountToken?
    fun start(confirmed: AccountConfirmation, choice: ChapterChoice)
    fun pause(id: DownloadRequestId, expected: DownloadState)
    fun pauseAll()
    fun resumeAll()
    fun retry(id: DownloadRequestId)
    fun moveTo(id: DownloadRequestId, expected: DownloadState, position: Int)
    fun cancel(id: DownloadRequestId, expected: DownloadState)
}
