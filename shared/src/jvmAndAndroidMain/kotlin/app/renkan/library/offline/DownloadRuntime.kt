package app.renkan.library.offline

import app.renkan.library.RemoteChapters
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.LibraryDatabase
import app.renkan.source.DownloadSource
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Close the queue before closing the shared store and library. */
class DownloadRuntime(
    private val database: suspend () -> LibraryDatabase,
    private val store: suspend () -> OfflineStore?,
    private val source: DownloadSource,
    private val visible: StateFlow<Boolean>,
    private val network: CurrentNetwork,
    scope: CoroutineScope,
    private val canRequest: Boolean = true,
    remote: RemoteChapters? = null,
    private val onBackgroundRequested: (suspend (unmeteredOnly: Boolean) -> Unit)? = null,
    private val onPersonRequested: (suspend (unmeteredOnly: Boolean) -> Unit)? = null,
) {
    private val owner = Job(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + owner + Dispatchers.IO)
    private val opening = Mutex()
    private val scheduling = Mutex()
    private val current = MutableStateFlow<DownloadController?>(null)
    val controller = current.asStateFlow()
    val queue get() = current.value?.queue
    val readerRequests = Downloads(database, store, remote, onRequested = {
        open()?.personRequested() ?: schedule(onPersonRequested)
    })

    init {
        owner.invokeOnCompletion { current.value = null }
    }

    fun shown() {
        work.launch { initialize()?.queue?.shown() }
    }

    /** The rule captured by the refresh write may already have changed when its signal arrives. */
    val ruleDownloadsQueued: suspend (Boolean) -> Unit = {
        queue?.wake()
        scheduleBackground()
    }

    /** Recheck a running queue and schedule stored work even if the queue hasn't opened yet. */
    suspend fun settingsChanged() {
        if (!owner.isActive) return
        opening.withLock { queue }?.settingsChanged()
        scheduleBackground()
    }

    suspend fun scheduleBackground() = schedule(onBackgroundRequested)

    private suspend fun schedule(request: (suspend (Boolean) -> Unit)?) = scheduling.withLock {
        if (request == null || !owner.isActive) return@withLock
        val unmeteredOnly = database().read { reader ->
            if (reader.settings[DeviceSetting.DownloadsPaused]) return@read null
            if (reader.downloads.requests().none { it.status is DownloadStatus.Queued }) return@read null
            reader.settings[DeviceSetting.UnmeteredOnly]
        }
        if (unmeteredOnly != null) request(unmeteredOnly)
    }

    /** Returns null after shutdown or if the store could not be opened. A later access retries a failed open. */
    suspend fun open(): DownloadController? {
        if (!owner.isActive) return null
        return try {
            work.async { initialize() }.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private suspend fun initialize(): DownloadController? = opening.withLock {
        current.value?.let { return@withLock it }
        try {
            val db = database()
            val files = store() ?: return@withLock null
            val queue = DownloadQueue(
                db, source, ChapterDownloader(source, files, db), files, visible, network,
                onRunnableAgain = { schedule(onPersonRequested) },
            )
            val controls = DownloadController(db, source, queue, work, canRequest) { schedule(onPersonRequested) }
            queue.start(work)
            current.value = controls
            controls
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }
    }

    suspend fun close() = owner.cancelAndJoin()
}
