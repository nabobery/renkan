package app.renkan.library.offline

import app.renkan.library.RemoteChapters
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.storage.LibraryDatabase
import app.renkan.source.DownloadSource
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One owner of the queue and its files. Close it before closing the library. */
class DownloadRuntime(
    private val database: suspend () -> LibraryDatabase,
    private val root: Path,
    private val source: DownloadSource,
    private val visible: StateFlow<Boolean>,
    private val network: CurrentNetwork,
    scope: CoroutineScope,
    private val canRequest: Boolean = true,
    remote: RemoteChapters? = null,
) {
    private val owner = Job(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + owner + Dispatchers.IO)
    private val opening = Mutex()
    private val current = MutableStateFlow<DownloadController?>(null)
    val controller = current.asStateFlow()
    val queue get() = current.value?.queue
    val readerRequests = Downloads(database, ::openStore, remote, onRequested = { open()?.personRequested() })

    @Volatile
    var store: OfflineStore? = null
        private set

    init {
        owner.invokeOnCompletion {
            current.value = null
            val files = store
            store = null
            files?.close()
        }
    }

    fun shown() {
        work.launch { initialize()?.queue?.shown() }
    }

    /** Returns null if the store could not be opened. The next access tries again. */
    suspend fun open(): DownloadController? = work.async { initialize() }.await()

    suspend fun openStore(): OfflineStore? = open()?.let { store }

    private suspend fun initialize(): DownloadController? = opening.withLock {
        current.value?.let { return@withLock it }
        var files: OfflineStore? = null
        try {
            val db = database()
            files = OfflineStore.open(root, db)
            val queue = DownloadQueue(db, source, ChapterDownloader(source, files, db), files, visible, network)
            val controls = DownloadController(db, source, queue, work, canRequest)
            queue.start(work)
            store = files
            current.value = controls
            controls
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        } finally {
            if (current.value == null) files?.close()
        }
    }

    suspend fun close() = owner.cancelAndJoin()
}
