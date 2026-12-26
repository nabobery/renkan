package app.renkan.library

import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.RefreshInterval
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SettingsControllerTest {
    @Test
    fun closeDrainsAcceptedWritesAndListenersAndRejectsLaterChanges() = libraryTest { path ->
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val notified = mutableListOf<String>()
                val controller = SettingsController(
                    { db }, this,
                    onDownloadSettingsChanged = {
                        entered.complete(Unit)
                        release.await()
                        notified += "downloads"
                    },
                    onRefreshScheduleChanged = { notified += "refresh" },
                )
                controller.load()
                controller.state.first { it is SettingsState.Ready }
                controller.set(DeviceSetting.DownloadsPaused, true)
                entered.await()
                controller.set(DeviceSetting.RefreshSchedule, RefreshInterval.Weekly)
                val closing = async(start = CoroutineStart.UNDISPATCHED) { controller.close() }
                assertFalse(closing.isCompleted)
                controller.set(DeviceSetting.UnmeteredOnly, false)
                release.complete(Unit)
                closing.await()
                controller.set(DeviceSetting.RefreshBatteryNotLow, false)
                controller.close()
                assertEquals(listOf("downloads", "refresh"), notified)
                db.read {
                    assertEquals(true, it.settings[DeviceSetting.DownloadsPaused])
                    assertEquals(RefreshInterval.Weekly, it.settings[DeviceSetting.RefreshSchedule])
                    assertEquals(true, it.settings[DeviceSetting.UnmeteredOnly])
                    assertEquals(true, it.settings[DeviceSetting.RefreshBatteryNotLow])
                }
            }
        }
    }
}
