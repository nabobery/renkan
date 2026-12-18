package app.renkan.capacity

import android.app.ActivityManager
import android.os.Debug
import androidx.test.platform.app.InstrumentationRegistry

/**
 * What an Android device can say about the memory of this app. Its heap and the native bytes it allocated are
 * cheap to read; the pages it holds need the kernel, so the sampler reads those on a thread of its own.
 */
class AndroidProbe : Probe {

    override val platform = CapacityResult.PLATFORM_ANDROID

    override val memoryClasses: MemoryClasses

    init {
        val manager = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ActivityManager::class.java)
        memoryClasses = MemoryClasses(manager.memoryClass.toLong(), manager.largeMemoryClass.toLong())
    }

    override fun sample(): MemorySample = MemorySample(
        Runtime.getRuntime().run { totalMemory() - freeMemory() },
        runCatching { Debug.getNativeHeapAllocatedSize() }.getOrNull(),
    )

    override fun pages(): Long? = runCatching { Debug.getPss() * 1024L }.getOrNull()
}
