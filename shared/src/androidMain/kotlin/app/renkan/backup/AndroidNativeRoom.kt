package app.renkan.backup

import android.app.ActivityManager
import android.content.Context

/**
 * Reads the native memory the system can still give this process before it reports low memory, for [NativeRoom]. Null
 * when the system can't say.
 */
internal fun androidNativeRoom(context: Context): () -> Long? = {
    context.getSystemService(ActivityManager::class.java)?.let { manager ->
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        nativeRoom(info.availMem, info.threshold, info.lowMemory)
    }
}

/** What is left above the system's low-memory [threshold]: none while memory is already [low], and null for readings that can't be right. */
internal fun nativeRoom(available: Long, threshold: Long, low: Boolean): Long? = when {
    available < 0 || threshold < 0 -> null
    low -> 0
    else -> maxOf(0, available - threshold)
}
