package app.renkan.source

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Starts each desktop helper on Windows through [launcher]'s helper mode, the only mode it asks for. The
 * launcher runs the helper under the lowered LPAC token with read-only scratch and runtime and a protected
 * AC folder, in a job that holds only the helper and ends it when its last handle closes. It relays the
 * helper's two pipes through its own standard input and output, and writes its own lines to standard error.
 *
 * The launcher waits to resume the helper until Renkan holds its own handle to it, opened by the ID the
 * launcher names and checked against the start time it names. So the system itself confirms the helper's
 * exit, even when the launcher is gone. Ending the helper ends the job's only process; the launcher then
 * checks the job, removes the helper's profile and exits. What it concluded is the helper's [HelperVerdict]:
 * its one `helper verdict=` line on standard error, which only the launcher writes since the helper has no
 * standard error and its output is the relayed frames, and its exit status.
 *
 * [canaries] are files and keys below the user's hive that the launcher must find denied to the helper's
 * token, and [environment] is given to the launcher alone. Only the Windows integration test sets them.
 */
internal class WindowsHelperLauncher(
    private val launcher: Path,
    private val canaries: List<String> = emptyList(),
    private val environment: Map<String, String> = emptyMap(),
    private val takeTimeout: Duration = 10.seconds,
) : HelperLauncher {
    /** Every helper this started, with what its launcher said, for tests. */
    val started: List<WindowsHelper> get() = synchronized(runs) { runs.toList() }
    private val runs = ArrayList<WindowsHelper>()

    override fun start(): HelperProcess {
        val builder = ProcessBuilder(launcher.toString(), MODE)
        val inherited = builder.environment()
        val kept = KEPT.mapNotNull { name -> inherited[name]?.let { name to it } }
        inherited.clear()
        inherited += kept
        if (canaries.isNotEmpty()) inherited[CANARIES] = canaries.joinToString("|")
        inherited += environment
        val process = builder.start()
        val lines = LauncherLines(process.errorStream)
        try {
            val (pid, created) = lines.suspended.get(takeTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            val handle = Kernel32.take(pid, created) ?: throw IOException("Could not take the helper ${lines.last()}.")
            try {
                // The launcher holds the helper suspended, and its own handle to it, until it reads this byte.
                process.outputStream.run {
                    write(RESUME.code)
                    flush()
                }
            } catch (failure: IOException) {
                Kernel32.close(handle)
                throw failure
            }
            return WindowsHelper(process, pid.toLong(), handle, lines).also { synchronized(runs) { runs += it } }
        } catch (failure: Exception) {
            process.destroyForcibly()
            throw when (failure) {
                is IOException -> failure
                is TimeoutException -> IOException("The launcher started no helper within $takeTimeout: ${lines.last()}", failure)
                else -> IOException("The launcher started no helper: ${lines.last()}", failure)
            }
        }
    }

    private companion object {
        /** The launcher's one mode that runs extension code, and the only one Renkan asks for. */
        const val MODE = "helper"
        const val RESUME = 'G'
        const val CANARIES = "RENKAN_HELPER_CANARIES"

        /** What the launcher needs of Renkan's environment. The helper gets none of it. */
        val KEPT = listOf("SystemRoot", "SystemDrive", "LOCALAPPDATA", "APPDATA", "USERPROFILE", "TEMP", "TMP")
    }
}

/** One helper the launcher started, and the handle Renkan took to it while it was suspended. */
internal class WindowsHelper(private val launcher: Process, override val pid: Long, handle: Pointer, private val lines: LauncherLines) : HelperProcess {
    /** Guards [handle], [gone] and [waiting], and is never held while waiting, so [killTree] never waits for a wait. */
    private val lock = Any()
    private var handle: Pointer? = handle
    private var gone = false

    /** How many waits use [handle] now, which stays open until the last of them returns. */
    private var waiting = 0

    override val input: InputStream = launcher.inputStream
    override val output: OutputStream = launcher.outputStream

    /** What the launcher wrote on standard error so far. */
    val launcherLines: List<String> get() = lines.all()

    val launcherPid: Long get() = launcher.pid()

    /** The name of the helper's AppContainer profile, which the launcher removes once the helper ended. */
    val session: String? get() = lines.all().firstNotNullOfOrNull { it.removePrefix("helper session=").takeIf { name -> name != it } }

    /** The launcher's exit status once it ended, which is 0 only when every check of the helper passed. */
    val launcherExit: Int? get() = if (launcher.isAlive) null else launcher.exitValue()

    /** Ends the job's only process. The launcher then ends the job and removes the helper's profile. */
    override fun killTree() = synchronized(lock) {
        if (!gone) handle?.let(Kernel32::terminate)
    }

    /** Whether the system says the helper is gone, by the handle taken while it was suspended. The launcher then ends by itself. */
    override fun awaitExit(timeout: Duration): Boolean {
        val held = synchronized(lock) {
            if (gone) return true
            (handle ?: return false).also { waiting++ }
        }
        var exited = false
        try {
            exited = Kernel32.await(held, timeout)
        } finally {
            synchronized(lock) {
                waiting--
                if (exited) gone = true
                if (gone && waiting == 0) handle?.let(Kernel32::close).also { handle = null }
            }
        }
        return exited
    }

    /** Waits for the launcher to finish its checks and remove the helper's profile, and returns its exit status. */
    fun awaitLauncher(timeout: Duration): Int? = if (launcher.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) launcher.exitValue() else null

    /** Waits for the launcher to exit and for all it wrote on standard error to be read, then judges it by both. */
    override fun awaitVerdict(timeout: Duration): HelperVerdict {
        val deadline = TimeSource.Monotonic.markNow() + timeout
        val exit = awaitLauncher(timeout) ?: return HelperVerdict.NONE
        return HelperVerdict(lines.verdict((-deadline.elapsedNow()).coerceAtLeast(Duration.ZERO)), exit)
    }
}

/**
 * Reads the launcher's standard error as lines, keeping a bounded number, and notes when it names the suspended
 * helper. Its verdict lines are kept apart, so no number of other lines can push them out.
 */
internal class LauncherLines(stream: InputStream) {
    private val lines = ArrayList<String>()
    private val verdicts = ArrayList<String>()
    private var dropped = 0
    val suspended = CompletableFuture<Pair<Int, Long>>()

    /** Completes once the stream ended and every line of it was taken, whether it ended or broke. */
    private val drained = CompletableFuture<Unit>()

    init {
        thread(isDaemon = true, name = "Renkan helper launcher") {
            try {
                stream.bufferedReader(Charsets.UTF_8).useLines { all -> all.forEach(::take) }
                drained.complete(Unit)
            } catch (failure: IOException) {
                // The launcher is gone, and what it had still to say is lost.
                drained.completeExceptionally(failure)
            }
            suspended.completeExceptionally(IOException("The launcher ended: ${last()}"))
        }
    }

    private fun take(line: String) {
        synchronized(lines) {
            if (lines.size < MAX_LINES) lines += line.take(MAX_LINE) else dropped++
            if (line.startsWith(VERDICT) && verdicts.size < MAX_VERDICTS) verdicts += line.removePrefix(VERDICT).take(MAX_LINE)
        }
        SUSPENDED.matchEntire(line)?.let { suspended.complete(it.groupValues[1].toInt() to it.groupValues[2].toLong()) }
    }

    fun all(): List<String> = synchronized(lines) { lines.toList() }

    fun last(): String = synchronized(lines) { lines.takeLast(3).joinToString(" / ") }

    /**
     * The launcher's one verdict, once the whole stream was read within [timeout]. Null when the stream did not
     * end whole in time, or it held no verdict line or more than one.
     */
    fun verdict(timeout: Duration): String? {
        try {
            drained.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return null
        } catch (_: ExecutionException) {
            return null
        }
        return synchronized(lines) { verdicts.singleOrNull() }
    }

    private companion object {
        const val MAX_LINES = 4_096
        const val MAX_LINE = 1_024
        const val MAX_VERDICTS = 2
        const val VERDICT = "helper verdict="
        val SUSPENDED = Regex("""helper suspended pid=(\d+) created=(\d+)""")
    }
}

/** The few Windows calls that hold and end a helper by its own handle. */
@Suppress("FunctionName")
private interface Win32 : StdCallLibrary {
    fun OpenProcess(access: Int, inherit: Boolean, pid: Int): Pointer?
    fun GetProcessTimes(process: Pointer, creation: LongByReference, exit: LongByReference, kernel: LongByReference, user: LongByReference): Boolean
    fun WaitForSingleObject(handle: Pointer, millis: Int): Int
    fun TerminateProcess(process: Pointer, code: Int): Boolean
    fun CloseHandle(handle: Pointer): Boolean
}

private object Kernel32 {
    private const val TERMINATE = 0x0001
    private const val QUERY_LIMITED = 0x1000
    private const val SYNCHRONIZE = 0x00100000
    private const val WAIT_OBJECT_0 = 0

    private val win32 by lazy { Native.load("kernel32", Win32::class.java) }

    /** A handle to process [pid] if it started at [created], as the launcher named it. */
    fun take(pid: Int, created: Long): Pointer? {
        val handle = win32.OpenProcess(TERMINATE or QUERY_LIMITED or SYNCHRONIZE, false, pid) ?: return null
        val start = LongByReference()
        if (win32.GetProcessTimes(handle, start, LongByReference(), LongByReference(), LongByReference()) && start.value == created) return handle
        win32.CloseHandle(handle)
        return null
    }

    fun terminate(handle: Pointer) {
        win32.TerminateProcess(handle, 1)
    }

    fun await(handle: Pointer, timeout: Duration): Boolean =
        win32.WaitForSingleObject(handle, timeout.inWholeMilliseconds.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()) == WAIT_OBJECT_0

    fun close(handle: Pointer) {
        win32.CloseHandle(handle)
    }
}
