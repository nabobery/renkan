package app.renkan.library

import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.RefreshInterval
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class SettingsControllerTest {
    @Test
    fun setupChangesLeaveRefreshAndDownloadsAlone() = libraryTest { path ->
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val notified = mutableListOf<String>()
                val controller = SettingsController(
                    { db }, this,
                    onDownloadSettingsChanged = { notified += "downloads" },
                    onRefreshScheduleChanged = { notified += "refresh" },
                )
                controller.load()
                controller.state.first { it is SettingsState.Ready }
                for (setting in listOf(DeviceSetting.SetupCompleted, DeviceSetting.NotificationsRequested)) {
                    controller.set(setting, true)
                    controller.state.first { it is SettingsState.Ready && it.saving.isEmpty() }
                    assertEquals(true, db.read { it.settings[setting] })
                }
                controller.close()
                assertEquals(emptyList(), notified)
            }
        }
    }

    @Test
    fun aReloadQueuedBeforeAnEditCannotReviveItAfterAWriteFails() = libraryTest { path ->
        withLibrary(path) { db ->
            val category = db.write { writer ->
                writer.createCategory("Private").also { writer.setCategoryHidden(it, true) }
            }
            withTimeout(10_000) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var blockWrite = false
                val controller = SettingsController(
                    database = {
                        if (blockWrite) {
                            blockWrite = false
                            entered.complete(Unit)
                            release.await()
                        }
                        db
                    },
                    scope = this,
                )
                controller.load()
                controller.state.first { it is SettingsState.Ready }
                db.write { it.deleteCategory(category) }
                blockWrite = true
                controller.include(category, true)
                entered.await()
                controller.load()
                controller.set(DeviceSetting.DownloadsPaused, true)
                assertEquals(2, assertIs<SettingsState.Ready>(controller.state.value).saving.size)
                val pending = coroutineContext.job.children.toList()
                release.complete(Unit)
                pending.joinAll()

                val reloaded = assertIs<SettingsState.Ready>(controller.state.value)
                assertEquals(emptyList(), reloaded.hidden)
                assertEquals(emptySet(), reloaded.saving)
                assertFalse(db.read { it.settings[DeviceSetting.DownloadsPaused] })
                assertFalse(reloaded.paused)
                controller.set(DeviceSetting.DownloadsPaused, true)
                controller.state.first { it is SettingsState.Ready && it.paused && it.saving.isEmpty() }
                assertEquals(true, db.read { it.settings[DeviceSetting.DownloadsPaused] })
            }
        }
    }

    @Test
    fun aFailedWriteDiscardsQueuedEditsUntilTheSettingsAreReloaded() = libraryTest { path ->
        withLibrary(path) { db ->
            val category = db.write { writer ->
                writer.createCategory("Private").also { writer.setCategoryHidden(it, true) }
            }
            withTimeout(10_000) {
                val release = CompletableDeferred<Unit>()
                var blockWrites = false
                val controller = SettingsController(
                    database = {
                        if (blockWrites) release.await()
                        db
                    },
                    scope = this,
                )
                controller.load()
                controller.state.first { it is SettingsState.Ready }
                db.write { it.deleteCategory(category) }
                blockWrites = true
                controller.include(category, true)
                controller.set(DeviceSetting.DownloadsPaused, true)
                controller.set(DeviceSetting.RefreshSchedule, RefreshInterval.Weekly)
                assertEquals(3, assertIs<SettingsState.Ready>(controller.state.value).saving.size)
                val edits = coroutineContext.job.children.toList()
                release.complete(Unit)
                edits.joinAll()

                assertEquals(SettingsState.Unavailable, controller.state.value)
                controller.load()
                val reloaded = assertIs<SettingsState.Ready>(controller.state.first { it is SettingsState.Ready })
                assertEquals(emptySet(), reloaded.saving)
                assertEquals(emptyList(), reloaded.hidden)
                db.read {
                    assertEquals(false, it.settings[DeviceSetting.DownloadsPaused])
                    assertEquals(RefreshInterval.Off, it.settings[DeviceSetting.RefreshSchedule])
                    assertEquals(it.settings[DeviceSetting.DownloadsPaused], reloaded.paused)
                    assertEquals(it.settings[DeviceSetting.RefreshSchedule], reloaded.interval)
                }
            }
        }
    }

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
