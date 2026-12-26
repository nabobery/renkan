package app.renkan.library.offline

import app.renkan.library.storage.LibraryDatabase
import app.renkan.source.DownloadSource
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One owner of the queue and its files. Close it before closing the library. */
class DownloadRuntime(
    database: suspend () -> LibraryDatabase,
    root: Path,
    source: DownloadSource,
    visible: StateFlow<Boolean>,
    scope: CoroutineScope,
    canRequest: Boolean = true,
) {
    private val current = MutableStateFlow<DownloadController?>(null)
    val controller = current.asStateFlow()
    val queue get() = current.value?.queue

    @Volatile
    var store: OfflineStore? = null
        private set

    private val owner = scope.launch(Dispatchers.IO) {
        val db: LibraryDatabase
        val files = try {
            db = database()
            OfflineStore.open(root, db)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return@launch
        }
        files.use {
            store = files
            try {
                coroutineScope {
                    val queue = DownloadQueue(db, source, ChapterDownloader(source, files, db), files, visible)
                    queue.start(this)
                    current.value = DownloadController(db, source, queue, this, canRequest)
                }
            } finally {
                current.value = null
                store = null
            }
        }
    }

    suspend fun close() = owner.cancelAndJoin()
}
