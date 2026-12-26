package app.renkan.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

class DownloadVisibilityTest {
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
