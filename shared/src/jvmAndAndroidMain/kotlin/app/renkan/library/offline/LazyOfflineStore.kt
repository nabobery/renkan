package app.renkan.library.offline

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The launcher's shared store. An unsuccessful open leaves the next caller free to try again. */
class LazyOfflineStore(private val open: suspend () -> OfflineStore) {
    private val lock = Mutex()
    private var store: OfflineStore? = null
    private var closed = false

    suspend fun get(): OfflineStore? = lock.withLock {
        if (closed) return null
        store?.let { return it }
        try {
            open().also { store = it }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        lock.withLock {
            closed = true
            store?.close()
            store = null
        }
    }
}
