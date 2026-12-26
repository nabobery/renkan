package app.renkan.library.offline

import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Runs retention against the launcher’s store. A failed cleanup never fails a reader save. */
internal class DownloadStorageController(
    offlineStore: suspend () -> OfflineStore?,
    scope: CoroutineScope,
    database: suspend () -> LibraryDatabase,
    open: () -> Set<ChapterId>,
) : DownloadStorage {
    private val passes = Channel<Unit>(Channel.CONFLATED).apply { trySend(Unit) }
    private val ready = CompletableDeferred<RetentionPass>()
    private val access = Mutex()
    private var closed = false
    private val worker = scope.launch {
        try {
            val db = database()
            val store = checkNotNull(offlineStore()) { "Downloads are unavailable." }
            try {
                store.onCompleted = ::schedule
                val retention = RetentionPass(db, store, open)
                ready.complete(retention)
                for (signal in passes) {
                    try {
                        access.withLock { retention.run() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The next pass retries unmarked copies. Startup finishes committed deletions.
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    access.withLock {
                        closed = true
                        store.onCompleted = {}
                    }
                }
            }
        } catch (failure: Exception) {
            ready.completeExceptionally(failure)
            if (failure is CancellationException) throw failure
        }
    }.also { it.invokeOnCompletion { ready.cancel() } }

    fun schedule() {
        passes.trySend(Unit)
    }

    private suspend fun <T> use(block: suspend RetentionPass.() -> T): T {
        val retention = ready.await()
        return access.withLock {
            check(!closed)
            retention.block()
        }
    }

    override suspend fun usage() = use { usage() }
    override suspend fun preview(rule: Retention) = use { preview(rule) }
    override suspend fun apply(preview: RetentionPreview) = use { apply(preview) }
    override suspend fun keep(id: OfflineCopyId, kept: Boolean) = use { keep(id, kept) }
    override suspend fun delete(download: StoredDownload) = use { delete(download) }

    suspend fun close() {
        passes.close()
        worker.join()
    }
}
