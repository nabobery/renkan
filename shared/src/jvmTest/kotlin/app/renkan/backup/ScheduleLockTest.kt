package app.renkan.backup

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ScheduleLockTest {
    @Test
    fun aChangeCancelledWhileWaitingReleasesTheLockItThenTakes() = runBlocking {
        val root = Files.createTempDirectory("schedule-lock")
        val file = root.resolve("scheduled-backups.lock")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val holder = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), ScheduleLockHolder::class.java.name, file.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            assertEquals("locked", holder.inputStream.bufferedReader().readLine())
            val lock = ScheduleLock(file)
            val waiting = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { lock.holding { } }
            withTimeout(30.seconds) {
                while (!waitingOnTheFileLock()) kotlinx.coroutines.yield()
            }
            waiting.cancel()
            holder.outputStream.close()
            assertTrue(holder.waitFor(60, TimeUnit.SECONDS))
            waiting.join()
            assertEquals("taken", withTimeout(30.seconds) { lock.holding { "taken" } })
        } finally {
            holder.destroyForcibly().waitFor()
            root.toFile().deleteRecursively()
        }
    }

    private fun waitingOnTheFileLock() = Thread.getAllStackTraces().values.any { stack ->
        stack.any { it.className.endsWith("FileChannelImpl") && it.methodName == "lock" }
    }
}
