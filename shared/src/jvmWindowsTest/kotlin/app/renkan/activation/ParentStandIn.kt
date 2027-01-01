package app.renkan.activation

import app.renkan.source.HelperSupervisor
import app.renkan.source.WindowsHelperLauncher
import kotlin.io.path.Path
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

/**
 * Stands in for Renkan in a JVM of its own, which the Windows integration test kills. It starts one helper
 * through the launcher its argument names, says which processes and profile that made, and waits.
 */
internal object ParentStandIn {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val launcher = WindowsHelperLauncher(Path(args.single()))
        HelperSupervisor(launcher).start()
        val helper = launcher.started.single()
        println("helper=${helper.pid} launcher=${helper.launcherPid} session=${helper.session}")
        System.out.flush()
        awaitCancellation()
    }
}
