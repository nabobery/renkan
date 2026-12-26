package app.renkan.library.offline

import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.DownloadNotice
import app.renkan.library.downloads.DownloadQueueRow
import app.renkan.library.downloads.DownloadQueueState as QueueRows
import app.renkan.library.downloads.DownloadSource as ShownSource
import app.renkan.library.downloads.Downloads
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.AccountChangedException
import app.renkan.source.DownloadSource
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private val hiddenSource = ShownSource(SourceInstanceId("hidden"), "Hidden source")
private val unknownSource = ShownSource(SourceInstanceId(""), "No source")

class DownloadController(
    private val library: LibraryDatabase,
    private val source: DownloadSource,
    val queue: DownloadQueue,
    private val scope: CoroutineScope,
    override val canRequest: Boolean = true,
    private val onPersonRequested: (suspend (unmeteredOnly: Boolean) -> Unit)? = null,
) : Downloads {
    private val notice = MutableStateFlow<String?>(null)
    override val message = notice.asStateFlow()

    override fun dismissMessage() {
        notice.value = null
    }

    override val state = combine(library.changes, queue.state) { _, current ->
        try {
            rows(current)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            notice.value = "Could not read the download queue."
            QueueRows(stopped = current.stopped)
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), QueueRows(loading = true))

    private suspend fun rows(current: DownloadQueueState) = library.read { reader ->
        val running = current.running
        val requests = reader.downloads.requests()
        if (requests.isEmpty()) return@read QueueRows(stopped = current.stopped)
        val sources = reader.remote.sources().associate { it.id to ShownSource(it.id, it.displayName) }
        val details = reader.display.downloadDetails(running)
        QueueRows(requests.map { request ->
            val item = details.getValue(request.id)
            val active = request.id == running && request.status is DownloadStatus.Queued
            val progress = if (active && item.pages > 0) DownloadNotice.Progress(item.kept, item.pages) else null
            DownloadQueueRow(
                request.id, if (item.hidden) hiddenSource else item.source?.let(sources::get) ?: unknownSource,
                item.title, item.chapter, request.status, progress, active,
            )
        }, stopped = current.stopped)
    }

    override suspend fun account(source: SourceInstanceId): AccountToken? = try {
        this.source.account(source)
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        null
    }

    internal suspend fun personRequested() {
        queue.wake()
        val schedule = onPersonRequested ?: return
        try {
            schedule(library.read { it.settings[DeviceSetting.UnmeteredOnly] })
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // The request is committed and can still run in the foreground.
        }
    }

    override fun start(confirmed: AccountConfirmation, choice: ChapterChoice) = change {
        val requests = when (choice) {
            is ChapterChoice.Next -> queue.enqueueNext(confirmed.source, confirmed.token, choice.edition, choice.count)
            is ChapterChoice.Selected -> queue.enqueue(confirmed.source, confirmed.token, choice.chapters)
        }
        if (requests.isNotEmpty()) personRequested()
        notice.value = when (requests.size) {
            0 -> "No unread chapters left to download."
            1 -> "Requested a download for 1 chapter."
            else -> "Requested downloads for ${requests.size} chapters."
        }
        true
    }

    override fun pause(id: DownloadRequestId, expected: DownloadState) = change { queue.pause(id, expected) }
    override fun pauseAll() = change { queue.pauseAll() > 0 }
    override fun resumeAll() = change { (queue.resumeAll() > 0).also { if (it) personRequested() } }
    override fun retry(id: DownloadRequestId) = change { queue.retry(id).also { if (it) personRequested() } }
    override fun moveTo(id: DownloadRequestId, expected: DownloadState, position: Int) = change { queue.moveTo(id, expected, position) }
    override fun cancel(id: DownloadRequestId, expected: DownloadState) = change { queue.cancel(id, expected) }

    private fun change(action: suspend () -> Boolean) {
        scope.launch {
            notice.value = null
            try {
                if (!action()) notice.value = "The request changed or is unavailable. Check the queue."
            } catch (failure: Exception) {
                notice.value = when (failure) {
                    is CancellationException -> throw failure
                    is AccountChangedException -> "The source account changed. Choose the chapters again."
                    is LibraryStaleStateException -> "The library changed. Choose the chapters again."
                    else -> "Could not update the download queue."
                }
            }
        }
    }
}
