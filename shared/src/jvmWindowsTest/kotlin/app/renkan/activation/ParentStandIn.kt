package app.renkan.activation

import app.renkan.source.HelperSupervisor
import app.renkan.source.WindowsHelperLauncher
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.io.path.Path
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Stands in for Renkan in a JVM of its own, which the Windows integration test kills. It starts one helper
 * through the launcher its first argument names, says which processes and profile that made, and waits.
 *
 * With `blocked` as its second argument it first makes both of the launcher's relays wait on the helper: it
 * suspends the helper, so it writes nothing and reads nothing, then writes to the launcher's input until the
 * launcher stops taking it. Only the launcher's own watch of this process can then see it die.
 *
 * With `stalled-scan` it asks the launcher to hold each scan back for half a minute and waits until the launcher began
 * the first, so this process dies while the launcher waits for a scan. Only the launcher built with its test hooks
 * reads that request, so the test names that launcher.
 */
internal object ParentStandIn {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val stalled = args.getOrNull(1) == "stalled-scan"
        val launcher = WindowsHelperLauncher(Path(args.first()), environment = if (stalled) mapOf("RENKAN_HELPER_SCAN_STALL_MILLIS" to "30000") else emptyMap())
        val helper = if (stalled) {
            // The launcher holds the helper's hello back until its first scan finished, so this does not wait for it.
            launch { runCatching { HelperSupervisor(launcher).start() } }
            // The launcher's lines carry no signal of their own.
            withTimeout(60.seconds) {
                while (launcher.started.isEmpty() || "helper scan stalling" !in launcher.started.single().launcherLines) delay(20)
            }
            launcher.started.single()
        } else {
            HelperSupervisor(launcher).start()
            launcher.started.single()
        }
        if (args.getOrNull(1) == "blocked") {
            freeze(helper.pid)
            val written = AtomicLong()
            // Far more than the launcher's relay and both pipes can hold while the helper reads nothing.
            val writer = thread(isDaemon = true, name = "stand-in input") {
                val chunk = ByteArray(4_096)
                runCatching {
                    repeat(4_096) {
                        helper.output.write(chunk)
                        helper.output.flush()
                        written.addAndGet(chunk.size.toLong())
                    }
                }
            }
            // No signal says the relay is stuck, so this polls until a write stays blocked: the launcher then takes
            // nothing from its input, since its forward relay waits to write to the suspended helper.
            withTimeout(60.seconds) {
                var seen = -1L
                var still = TimeSource.Monotonic.markNow()
                while (true) {
                    check(writer.isAlive) { "The launcher took everything, or its input broke." }
                    val now = written.get()
                    if (now != seen) {
                        seen = now
                        still = TimeSource.Monotonic.markNow()
                    } else if (now > 0 && still.elapsedNow() >= 1.seconds) {
                        break
                    }
                    delay(50)
                }
            }
        }
        println("helper=${helper.pid} launcher=${helper.launcherPid} session=${helper.session}")
        System.out.flush()
        awaitCancellation()
    }

    @Suppress("FunctionName")
    private interface Native32 : StdCallLibrary {
        fun OpenProcess(access: Int, inherit: Boolean, pid: Int): Pointer?
        fun CloseHandle(handle: Pointer): Boolean
    }

    @Suppress("FunctionName")
    private interface NtDll : StdCallLibrary {
        fun NtSuspendProcess(process: Pointer): Int
    }

    private fun freeze(pid: Long) {
        val kernel = Native.load("kernel32", Native32::class.java)
        val handle = checkNotNull(kernel.OpenProcess(PROCESS_SUSPEND_RESUME, false, pid.toInt())) { "Could not open the helper to suspend it." }
        try {
            check(Native.load("ntdll", NtDll::class.java).NtSuspendProcess(handle) == 0) { "Could not suspend the helper." }
        } finally {
            kernel.CloseHandle(handle)
        }
    }

    private const val PROCESS_SUSPEND_RESUME = 0x0800
}
