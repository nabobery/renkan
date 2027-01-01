package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidNativeRoomTest {
    @Test
    fun nativeRoomIsWhatIsLeftAboveTheLowMemoryThreshold() {
        val mib = 1024L * 1024
        assertEquals(64 * mib, nativeRoom(320 * mib, 256 * mib, low = false))
        assertEquals(0L, nativeRoom(200 * mib, 256 * mib, low = false))
        assertEquals(0L, nativeRoom(320 * mib, 256 * mib, low = true))
        assertNull(nativeRoom(-1, 256 * mib, low = false))
        assertNull(nativeRoom(320 * mib, -1, low = false))
        assertTrue(NativeRoom({ nativeRoom(256 * mib + ANDROID_NATIVE_RESERVE, 256 * mib, low = false) }).admits())
        assertFalse(NativeRoom({ nativeRoom(256 * mib + ANDROID_NATIVE_RESERVE - 1, 256 * mib, low = false) }).admits())
    }
}
