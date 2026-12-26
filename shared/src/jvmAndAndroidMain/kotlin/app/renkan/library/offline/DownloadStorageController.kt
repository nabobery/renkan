package app.renkan.library.offline

import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Runs retention against the launcher’s store. A failed cleanup never fails a reader save. */
internal class DownloadStorageController(
    private val offlineStore: suspend () -> OfflineStore?,
    scope: CoroutineScope,
    private val database: suspend () -> LibraryDatabase,
    private val onReleased: suspend () -> Unit = {},
    private val open: () -> Set<ChapterId>,
) : DownloadStorage {
    private val passes = Channel<Unit>(Channel.CONFLATED).apply { trySend(Unit) }
    private val access = Mutex()
    private var closed = false
    private val worker = scope.launch {
        try {
            for (signal in passes) {
                try {
                    use { run(onReleased = onReleased) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The next pass retries the store and any unmarked copies.
                }
            }
        } finally {
            withContext(NonCancellable) {
                access.withLock { closed = true }
            }
        }
    }

    fun schedule() {
        passes.trySend(Unit)
    }

    private suspend fun <T> use(block: suspend RetentionPass.() -> T): T = access.withLock {
        check(!closed)
        val db = database()
        val files = checkNotNull(offlineStore()) { "Downloads are unavailable." }
        RetentionPass(db, files, open).block()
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
