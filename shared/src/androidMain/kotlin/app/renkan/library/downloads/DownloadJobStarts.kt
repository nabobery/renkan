package app.renkan.library.downloads

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/** Android can deliver a stop after jobFinished was sent. Keep the answer until that stop or the next start. */
internal class DownloadJobStarts(private val scope: CoroutineScope, private val execution: DownloadExecution) {
    private val running = mutableMapOf<Int, Job>()
    private val answers = mutableMapOf<Int, Boolean>()

    fun start(id: Int, run: suspend () -> Boolean, release: suspend () -> Unit = {}, finished: (Boolean) -> Unit): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            try {
                val retry = run()
                synchronized(this@DownloadJobStarts) {
                    if (running[id] === owner) answers[id] = retry
                }
            } finally {
                try {
                    withContext(NonCancellable) { release() }
                } finally {
                    synchronized(this@DownloadJobStarts) {
                        if (running[id] === owner) {
                            running.remove(id)
                            execution.release(id)
                            finished(answers.getOrPut(id) { true })
                        }
                    }
                }
            }
        }
        synchronized(this) {
            check(id !in running)
            answers.remove(id)
            running[id] = job
            execution.acquire(id)
        }
        job.start()
        return job
    }

    fun stop(id: Int): Boolean {
        val (job, retry) = synchronized(this) {
            val answer = answers.remove(id)
            val active = running.remove(id) ?: return answer ?: false
            execution.release(id)
            active to (answer ?: true)
        }
        job.cancel()
        return retry
    }

    fun close() = synchronized(this) { running.keys.toList() }.forEach { stop(it) }
}
