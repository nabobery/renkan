package app.renkan.library.downloads

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The application passes [mayRun] to its one queue and reports activity visibility through [shown]. */
class DownloadExecution {
    private val permitted = MutableStateFlow(false)
    val mayRun: StateFlow<Boolean> = permitted.asStateFlow()
    private val holds = mutableSetOf<Int>()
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
    internal fun acquire(id: Int) {
        check(holds.add(id))
        permitted.value = true
    }

    @Synchronized
    internal fun release(id: Int) {
        check(holds.remove(id))
        permitted.value = visible || holds.isNotEmpty()
    }

    @Synchronized
    internal fun cancelPending(id: Int, cancel: (Int) -> Unit) {
        if (id !in holds) cancel(id)
    }

    @Synchronized
    internal fun isShown() = visible
}
