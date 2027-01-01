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
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Starts each desktop helper on Windows through [launcher]'s helper mode, the only mode it asks for. The
 * launcher runs the helper under the lowered LPAC token with read-only scratch and runtime and a protected
 * AC folder, in a job that holds only the helper and ends it when its last handle closes. It relays the
 * helper's two pipes through its own standard input and output, and writes its own lines to standard error.
 *
 * The launcher waits to resume the helper until Renkan holds its own handle to it, opened by the ID the
 * launcher names and checked against the start time it names. So the system itself confirms the helper's
 * exit, even when the launcher is gone. Ending the helper ends the job's only process; the launcher then
 * checks the job, removes the helper's profile and exits.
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
    private var handle: Pointer? = handle
    private var gone = false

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
    @Synchronized
    override fun killTree() {
        handle?.let(Kernel32::terminate)
    }

    /** Whether the system says the helper is gone, by the handle taken while it was suspended. The launcher then ends by itself. */
    @Synchronized
    override fun awaitExit(timeout: Duration): Boolean {
        if (gone) return true
        val held = handle ?: return false
        if (!Kernel32.await(held, timeout)) return false
        gone = true
        Kernel32.close(held)
        handle = null
        return true
    }

    /** Waits for the launcher to finish its checks and remove the helper's profile, and returns its exit status. */
    fun awaitLauncher(timeout: Duration): Int? = if (launcher.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) launcher.exitValue() else null
}

/** Reads the launcher's standard error as lines, keeping a bounded number, and notes when it names the suspended helper. */
internal class LauncherLines(stream: InputStream) {
    private val lines = ArrayList<String>()
    private var dropped = 0
    val suspended = CompletableFuture<Pair<Int, Long>>()

    init {
        thread(isDaemon = true, name = "Renkan helper launcher") {
            try {
                stream.bufferedReader(Charsets.UTF_8).useLines { all -> all.forEach(::take) }
            } catch (_: IOException) {
                // The launcher is gone.
            }
            suspended.completeExceptionally(IOException("The launcher ended: ${last()}"))
        }
    }

    private fun take(line: String) {
        synchronized(lines) {
            if (lines.size < MAX_LINES) lines += line.take(MAX_LINE) else dropped++
        }
        SUSPENDED.matchEntire(line)?.let { suspended.complete(it.groupValues[1].toInt() to it.groupValues[2].toLong()) }
    }

    fun all(): List<String> = synchronized(lines) { lines.toList() }

    fun last(): String = synchronized(lines) { lines.takeLast(3).joinToString(" / ") }

    private companion object {
        const val MAX_LINES = 4_096
        const val MAX_LINE = 1_024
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
