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
    private var holds = 0
    private var visible = false

    @Synchronized
    fun shown(value: Boolean) {
        visible = value
        permitted.value = visible || holds > 0
    }

    @Synchronized
    internal fun acquire() {
        holds++
        permitted.value = true
    }

    @Synchronized
    internal fun release() {
        check(holds > 0)
        holds--
        permitted.value = visible || holds > 0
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
            val retry = try {
                run().also { answer ->
                    synchronized(this@DownloadJobStarts) {
                        if (running[id] === coroutineContext[Job]) answers[id] = answer
                    }
                }
            } finally {
                withContext(NonCancellable) { release() }
            }
            synchronized(this@DownloadJobStarts) {
                if (running[id] !== coroutineContext[Job]) return@launch
                running.remove(id)
                execution.release()
                finished(retry)
            }
        }
        synchronized(this) {
            check(id !in running)
            answers.remove(id)
            running[id] = job
            execution.acquire()
        }
        job.start()
        return job
    }

    fun stop(id: Int): Boolean {
        val (job, retry) = synchronized(this) {
            val answer = answers.remove(id)
            val active = running.remove(id) ?: return answer ?: false
            execution.release()
            active to (answer ?: true)
        }
        job.cancel()
        return retry
    }

    fun close() = synchronized(this) { running.keys.toList() }.forEach { stop(it) }
}
