package app.renkan.library.downloads

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    internal fun requestIfHeld(id: Int, unmeteredOnly: Boolean): Boolean {
        val hold = holds[id] ?: return false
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
