package app.renkan.capacity

import java.lang.management.ManagementFactory
import java.lang.management.MemoryPoolMXBean
import java.lang.management.MemoryType
import java.util.concurrent.TimeUnit

/**
 * What this JVM can say about itself: the bytes its heap pools hold, and the resident size that the operating
 * system reports for it. The sampler keeps the highest of each. A figure this platform cannot read is null,
 * which the result records as such.
 */
class DesktopProbe : Probe {

    override val platform = CapacityResult.PLATFORM_DESKTOP

    private val pools: List<MemoryPoolMXBean> = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
    private var lastRead = 0L
    private var resident: Long? = null

    override fun sample(): MemorySample {
        var used = 0L
        for (pool in pools) used += pool.usage?.used ?: 0L
        return MemorySample(used, null, residentSize())
    }

    /** Reads the resident size at most every quarter second, since it needs a process of its own on this platform. */
    private fun residentSize(): Long? {
        val now = System.nanoTime()
        if (now - lastRead < READ_EVERY_NANOS) return resident
        lastRead = now
        resident = readResident()
        return resident
    }

    private fun readResident(): Long? {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return null
        val process = ProcessHandle.current()
        return try {
            val started = ProcessBuilder("ps", "-o", "rss=", "-p", process.pid().toString()).redirectErrorStream(true).start()
            val output = started.inputStream.bufferedReader().use { it.readText() }
            if (!started.waitFor(2, TimeUnit.SECONDS)) {
                started.destroyForcibly()
                return null
            }
            output.trim().lines().firstOrNull()?.trim()?.toLongOrNull()?.let { it * 1024 }
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        /** The resident size needs a process, so it is read less often than the heap. */
        const val READ_EVERY_NANOS = 250_000_000L
    }
}
