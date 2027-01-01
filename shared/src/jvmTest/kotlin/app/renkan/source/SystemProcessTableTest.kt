package app.renkan.source

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

internal class SystemProcessTableTest {
    @Test
    fun processThatIsThereButCannotBeReadIsNotReportedGone() {
        assumeTrue("Needs a POSIX shell", !System.getProperty("os.name").startsWith("Windows"))
        // The child exits, and its parent waits for that without reaping it, so it stays in the table as a zombie
        // whose executable the table no longer shows.
        val parent = ProcessBuilder(
            "python3", "-c",
            "import os, sys\np = os.fork()\nif p == 0: os._exit(0)\nos.waitid(os.P_PID, p, os.WEXITED | os.WNOWAIT)\nprint(p, flush=True)\nsys.stdin.read()",
        ).start()
        try {
            val zombie = parent.inputReader().readLine().toLong()
            assertEquals(Observation.Unreadable, SystemProcessTable.observe(zombie))
            val inventory = assertNotNull(SystemProcessTable.running("/nonexistent/owner"))
            assertTrue(inventory.unreadable.any { it.pid == zombie })
        } finally {
            parent.destroyForcibly()
        }
    }
}
