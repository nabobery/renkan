package app.renkan.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

class DownloadVisibilityTest {
    @Test
    fun storageIsRecheckedOncePerForegroundEntryAcrossOverlappingActivities() {
        val visibility = DownloadVisibility()
        var rechecks = 0
        visibility.onShown = {
            assertTrue(visibility.mayRun.value)
            rechecks++
        }
        visibility.shown(true)
        assertEquals(1, rechecks)
        visibility.shown(true)
        visibility.shown(false)
        visibility.shown(true)
        visibility.shown(false)
        visibility.shown(false)
        assertEquals(1, rechecks)
        visibility.shown(true)
        assertEquals(2, rechecks)
    }

    @Test
    fun anExtraStopCannotHideTheNextActivityOrExposeMutableState() {
        val visibility = DownloadVisibility()
        assertFalse(visibility.mayRun is MutableStateFlow<*>)
        visibility.shown(false)
        assertFalse(visibility.mayRun.value)
        visibility.shown(true)
        assertTrue(visibility.mayRun.value)
        visibility.shown(true)
        visibility.shown(false)
        assertTrue(visibility.mayRun.value)
        visibility.shown(false)
        assertFalse(visibility.mayRun.value)
    }
}
