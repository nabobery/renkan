package app.renkan.library.downloads

import app.renkan.library.offline.DownloadQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The application passes [mayRun] to its one queue and reports activity visibility through [shown]. */
class DownloadExecution {
    private val permitted = MutableStateFlow(false)
    val mayRun: StateFlow<Boolean> = permitted.asStateFlow()
    private class Hold(val unmeteredOnly: Boolean) {
        var epoch = 0L
        var accepting = true
    }

    private val holds = mutableMapOf<Int, Hold>()
    private var visible = false

    /** Set to the queue's storage recheck once it has been built. */
    @Volatile var onShown: () -> Unit = {}

    fun shown(value: Boolean) {
        val entered = synchronized(this) {
            val entered = value && !visible
            visible = value
            permitted.value = visible || holds.isNotEmpty()
            entered
        }
        if (entered) onShown()
    }

    @Synchronized
    internal fun acquire(id: Int, unmeteredOnly: Boolean = true) {
        check(id !in holds)
        holds[id] = Hold(unmeteredOnly)
        permitted.value = true
    }

    @Synchronized
    internal fun requestIfHeld(id: Int, unmeteredOnly: Boolean, pending: () -> Boolean = { false }): Boolean {
        // Android can still report a job as pending while its hold is closing.
        val hold = holds[id] ?: return pending()
        if (!hold.accepting || hold.unmeteredOnly != unmeteredOnly) return false
        hold.epoch++
        return true
    }

    @Synchronized
    internal fun requestEpoch(id: Int): Long = holds.getValue(id).epoch

    /** Close the hold to new requests in the same step that accepts the last idle check. */
    @Synchronized
    internal fun finishIfUnchanged(id: Int, epoch: Long): Boolean {
        val hold = holds.getValue(id)
        if (hold.epoch != epoch) return false
        hold.accepting = false
        return true
    }

    /** The last stop cancels the queue's attempt asynchronously. Give it time to close its source lease. */
    suspend fun releaseAfterStop(queue: DownloadQueue?, release: suspend () -> Unit) {
        if (queue != null && !mayRun.value && queue.state.value.running != null) {
            withTimeoutOrNull(2_000) {
                queue.state.combine(mayRun) { state, allowed -> state.running == null || allowed }.first { it }
            }
        }
        release()
    }

    @Synchronized
    internal fun release(id: Int) {
        check(holds.remove(id) != null)
        permitted.value = visible || holds.isNotEmpty()
    }

    @Synchronized
    internal fun cancelPending(id: Int, cancel: (Int) -> Unit) {
        if (id !in holds) cancel(id)
    }

    @Synchronized
    internal fun isShown() = visible
}
