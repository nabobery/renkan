package app.renkan.capacity

import android.app.ActivityManager
import android.os.Debug
import androidx.test.platform.app.InstrumentationRegistry

/**
 * What an Android device can say about the memory of this app. The native heap and the pages it holds are
 * read no faster than the cheaper figures, since a reading of them is slow.
 */
class AndroidProbe : Probe {

    override val platform = CapacityResult.PLATFORM_ANDROID

    override val memoryClasses: MemoryClasses

    init {
        val manager = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ActivityManager::class.java)
        memoryClasses = MemoryClasses(manager.memoryClass.toLong(), manager.largeMemoryClass.toLong())
    }

    @Volatile
    private var lastSlowRead = 0L

    @Volatile
    private var pages: Long? = null

    override fun sample(): MemorySample {
        val used = Runtime.getRuntime().run { totalMemory() - freeMemory() }
        val now = System.nanoTime()
        if (now - lastSlowRead >= SLOW_READ_NANOS) {
            lastSlowRead = now
            pages = runCatching { Debug.getPss() * 1024L }.getOrNull()
        }
        return MemorySample(used, runCatching { Debug.getNativeHeapAllocatedSize() }.getOrNull(), pages)
    }

    private companion object {
        /** A reading of the pages needs the kernel, so it is made no faster than this. */
        const val SLOW_READ_NANOS = 250_000_000L
    }
}
