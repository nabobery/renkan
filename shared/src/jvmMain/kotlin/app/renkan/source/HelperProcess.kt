package app.renkan.source

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A desktop helper as the platform started it. Whatever confines it belongs to the implementation;
 * the supervisor only needs its streams, its identity and a way to end it that does not ask it.
 */
internal interface HelperProcess {
    val pid: Long

    /** What the helper writes. */
    val input: InputStream

    /** What the helper reads. */
    val output: OutputStream

    /** Ends the helper and every process it started, without waiting. Calling it again does no harm. */
    fun killTree()

    /** Whether the helper and what [killTree] ended are gone within [timeout], as the operating system says. */
    fun awaitExit(timeout: Duration): Boolean
}

internal fun interface HelperLauncher {
    /** Starts one helper, or throws [java.io.IOException]. */
    fun start(): HelperProcess
}

/**
 * Starts [command] as an ordinary child process, which confines nothing. It gets no environment from
 * Renkan beyond what Windows needs to start a process, and what it writes as errors is discarded, so
 * that stream can never fill and stall it.
 */
internal class ChildProcessLauncher(private val command: List<String>, private val directory: File? = null) : HelperLauncher {
    override fun start(): HelperProcess {
        val builder = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
        directory?.let(builder::directory)
        val environment = builder.environment()
        val systemRoot = environment["SystemRoot"]
        environment.clear()
        systemRoot?.let { environment["SystemRoot"] = it }
        return ChildProcess(builder.start())
    }
}

private class ChildProcess(private val process: Process) : HelperProcess {
    /** What [killTree] found the helper had started, which outlives it once the system gives it another parent. */
    private val started = ConcurrentLinkedQueue<ProcessHandle>()

    override val pid: Long = process.pid()
    override val input: InputStream = process.inputStream
    override val output: OutputStream = process.outputStream

    override fun killTree() {
        val tree = process.descendants().toList()
        started += tree
        tree.forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    override fun awaitExit(timeout: Duration): Boolean {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        if (!process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) return false
        return started.all { handle ->
            try {
                handle.onExit().get((-deadline.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                !handle.isAlive
            }
        }
    }
}
