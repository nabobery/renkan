package app.renkan.capacity

import java.lang.management.ManagementFactory
import java.lang.management.MemoryPoolMXBean
import java.lang.management.MemoryType
import java.util.concurrent.TimeUnit

/**
 * What this JVM can say about itself: the bytes its heap pools hold, and the resident size that the operating
 * system reports for it. The sampler keeps the highest of each, and reads the resident size on a thread of its
 * own, since that needs a process of its own on this platform. A figure it cannot read is null, which the
 * result records as such.
 */
class DesktopProbe(private val residentProcess: () -> Process = {
    ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString()).redirectErrorStream(true).start()
}) : Probe {

    override val platform = CapacityResult.PLATFORM_DESKTOP

    private val pools: List<MemoryPoolMXBean> = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }

    override fun sample(): MemorySample {
        var used = 0L
        for (pool in pools) used += pool.usage?.used ?: 0L
        return MemorySample(used)
    }

    override fun pages(): Long? = readResident()

    private fun readResident(): Long? {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return null
        var started: Process? = null
        return try {
            started = residentProcess()
            if (!started.waitFor(2, TimeUnit.SECONDS)) return null
            val output = started.inputStream.bufferedReader().use { it.readText() }
            output.trim().lines().firstOrNull()?.trim()?.toLongOrNull()?.let { it * 1024 }
        } catch (_: Exception) {
            null
        } finally {
            started?.let {
                if (it.isAlive) it.destroyForcibly()
                runCatching { it.inputStream.close() }
                runCatching { it.errorStream.close() }
                runCatching { it.outputStream.close() }
            }
        }
    }
}
