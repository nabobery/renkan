package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.NotificationStatus
import app.renkan.library.SettingsController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RefreshInterval
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class SettingsScreenTest {
    private val calls = CopyOnWriteArrayList<String>()
    private val downloadValues = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
    private val intervals = CopyOnWriteArrayList<RefreshInterval>()
    private val showingApp = mutableStateOf(true)
    private lateinit var databasePath: String
    private val downloadNetwork = "Download on unmetered networks only"
    private val pause = "Pause downloads"
    private val schedule = "Scheduled refresh"
    private val refreshNetwork = "Only on unmetered networks"
    private val battery = "Only when the battery isn't low"
    private val refreshNotificationsOff = "Refresh notifications are off"
    private val openNotificationSettings = "Open settings"

    private fun withSettings(
        pauseOnly: Boolean = false,
        fontScale: Float = 1f,
        notificationStatus: MutableStateFlow<NotificationStatus>? = null,
        onOpenNotificationSettings: () -> Unit = {},
        beforeAccess: suspend () -> Unit = {},
        onDownload: suspend () -> Unit = {},
        onRefresh: suspend () -> Unit = {},
        prepare: suspend (LibraryDatabase) -> Unit = {},
        check: ComposeUiTest.(LibraryDatabase) -> Unit,
    ) = libraryTest { path ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope)
        try {
            val db = library.openDatabase()
            prepare(db)
            databasePath = path
            val settings = SettingsController(
                { beforeAccess(); library.openDatabase() }, scope, pauseOnly,
                onDownloadSettingsChanged = {
                    downloadValues += db.read { it.settings[DeviceSetting.UnmeteredOnly] to it.settings[DeviceSetting.DownloadsPaused] }
                    calls += "downloads"
                    onDownload()
                },
                onRefreshScheduleChanged = {
                    intervals += db.read { it.settings[DeviceSetting.RefreshSchedule] }
                    calls += "refresh"
                    onRefresh()
                },
            )
            runComposeUiTest {
                setContent {
                    val saved = rememberSaveableStateHolder()
                    if (showingApp.value) saved.SaveableStateProvider("app") {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                            RenkanApp(
                                library = library,
                                settings = settings,
                                notificationStatus = notificationStatus,
                                onOpenNotificationSettings = onOpenNotificationSettings,
                            )
                        }
                    }
                }
                waitUntil(timeoutMillis = 10_000) { library.state.value.loaded }
                onNodeWithText("More").performClick()
                openSettings()
                check(db)
            }
        } finally {
            library.close()
            scope.cancel()
        }
    }

    private fun ComposeUiTest.openSettings() {
        onNodeWithText("Settings").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(pause).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun <T> LibraryDatabase.readSetting(setting: DeviceSetting<T>) = runBlocking { read { it.settings[setting] } }

    @Test
    fun preferenceRowsKeepTheirTouchTargetWithSmallText() = withSettings(fontScale = 0.5f, prepare = { db ->
        db.write { it.setCategoryHidden(it.createCategory("Private"), true) }
    }) {
        toggle(schedule, true)
        onNodeWithText("Refresh interval").assertHeightIsAtLeast(48.dp)
        onNodeWithText("Hidden categories").assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun aFreshLibraryShowsTheDeviceDefaults() = withSettings { db ->
        onNodeWithText(downloadNetwork).assertIsOn()
        onNodeWithText(pause).assertIsOff()
        onNodeWithText(schedule).assertIsOff()
        onNodeWithText(refreshNetwork).assertIsOn()
        onNodeWithText(battery).assertIsOn()
        onNodeWithText("Hidden categories").assertDoesNotExist()
        assertEquals(true, db.readSetting(DeviceSetting.UnmeteredOnly))
        assertEquals(false, db.readSetting(DeviceSetting.DownloadsPaused))
        assertEquals(RefreshInterval.Off, db.readSetting(DeviceSetting.RefreshSchedule))
        assertEquals(true, db.readSetting(DeviceSetting.RefreshUnmeteredOnly))
        assertEquals(true, db.readSetting(DeviceSetting.RefreshBatteryNotLow))
        assertEquals(emptyList(), calls)
        onNodeWithContentDescription("Back").performClick()
        onNodeWithText("Settings").assertExists()
    }

    private fun ComposeUiTest.toggle(label: String, enabled: Boolean) {
        onNodeWithText(label).performClick()
        val changed = hasText(label) and if (enabled) isOn() else isOff()
        waitUntil(timeoutMillis = 10_000) { onAllNodes(changed and isEnabled()).fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun eachSwitchCommitsItsOwnSettingAndCallsOnlyItsListener() = withSettings { db ->
        toggle(downloadNetwork, false)
        assertEquals(false, db.readSetting(DeviceSetting.UnmeteredOnly))
        assertEquals(true, db.readSetting(DeviceSetting.RefreshUnmeteredOnly))
        assertEquals(listOf("downloads"), calls)

        toggle(pause, true)
        assertEquals(true, db.readSetting(DeviceSetting.DownloadsPaused))
        assertEquals(listOf("downloads", "downloads"), calls)
        assertEquals(listOf(false to false, false to true), downloadValues)

        toggle(refreshNetwork, false)
        assertEquals(false, db.readSetting(DeviceSetting.RefreshUnmeteredOnly))
        assertEquals(true, db.readSetting(DeviceSetting.RefreshBatteryNotLow))
        assertEquals(listOf("downloads", "downloads", "refresh"), calls)

        toggle(battery, false)
        assertEquals(false, db.readSetting(DeviceSetting.RefreshBatteryNotLow))
        assertEquals(listOf("downloads", "downloads", "refresh", "refresh"), calls)
        onNodeWithContentDescription("Back").performClick()
        runBlocking { db.write { it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Weekly } }
        openSettings()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Weekly").fetchSemanticsNodes().size == 1 }
        onNodeWithText(downloadNetwork).assertIsOff()
        onNodeWithText(pause).assertIsOn()
        onNodeWithText(refreshNetwork).assertIsOff()
        onNodeWithText(battery).assertIsOff()
        assertEquals(4, calls.size)
    }

    @Test
    fun aSwitchAlreadyChangedByAnotherWriterDoesNotNotifyTwice() = withSettings { db ->
        onNodeWithText(pause).assertIsOff()
        runBlocking { db.write { it.settings[DeviceSetting.DownloadsPaused] = true } }
        toggle(pause, true)
        assertEquals(emptyList(), calls)
    }

    @Test
    fun enablingStartsDailyAndEveryIntervalPersists() = withSettings { db ->
        var changes = 0
        fun stored(interval: RefreshInterval) {
            assertEquals(interval, db.readSetting(DeviceSetting.RefreshSchedule))
            changes++
            assertEquals(interval, intervals.last())
            assertEquals(List(changes) { "refresh" }, calls)
        }
        toggle(schedule, true)
        onNodeWithText("Daily").assertExists()
        stored(RefreshInterval.Daily)
        for ((label, interval) in listOf(
            "Every 12 hours" to RefreshInterval.TwelveHours,
            "Daily" to RefreshInterval.Daily,
            "Every 2 days" to RefreshInterval.TwoDays,
            "Every 3 days" to RefreshInterval.ThreeDays,
            "Weekly" to RefreshInterval.Weekly,
        )) {
            onNodeWithText("Refresh interval").performClick()
            onNodeWithText(label).performClick()
            val selected = hasText("Refresh interval") and hasText(label) and isEnabled()
            waitUntil(timeoutMillis = 10_000) { onAllNodes(selected).fetchSemanticsNodes().size == 1 }
            stored(interval)
        }
        toggle(schedule, false)
        stored(RefreshInterval.Off)
        toggle(schedule, true)
        stored(RefreshInterval.Daily)
    }

    @Test
    fun onlyHiddenCategoriesAppearAndOptingInOrOutLeavesOtherChoicesAlone() {
        lateinit var categories: List<CategoryId>
        withSettings(prepare = { db ->
            categories = db.write { writer ->
                val ids = listOf("First", "Second", "Visible").map { writer.createCategory(it) }
                ids.forEach { writer.setCategoryHidden(it, true) }
                writer.refresh.setHiddenCategoryIncluded(ids[1], true)
                writer.refresh.setHiddenCategoryIncluded(ids[2], true)
                writer.setCategoryHidden(ids[2], false)
                ids
            }
        }) { db ->
            fun included() = runBlocking { db.read { it.refresh.includedHiddenCategories() } }
            onNodeWithText("1 included").assertExists()
            onNodeWithText("First").assertDoesNotExist()
            onNodeWithText("Hidden categories").performClick()
            onNodeWithText("Visible").assertDoesNotExist()
            onNodeWithText("First").assertIsOff().assertHeightIsAtLeast(48.dp)
            onNodeWithText("Second").assertIsOn()
            toggle("First", true)
            assertEquals(categories.toSet(), included())
            toggle("Second", false)
            assertEquals(setOf(categories[0], categories[2]), included())
            assertEquals(emptyList(), calls)
        }
    }

    @Test
    fun aCategoryThatBecameVisibleCannotBeIncludedFromAnOldList() = withSettings(prepare = { db ->
        db.write { it.setCategoryHidden(it.createCategory("Old choice"), true) }
    }) { db ->
        onNodeWithText("Hidden categories").performClick()
        runBlocking { db.write { it.setCategoryHidden(it.categories().single().id, false) } }
        onNodeWithText("Old choice").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Retry").fetchSemanticsNodes().size == 1 }
        onNodeWithText("Retry").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(pause).fetchSemanticsNodes().size == 1 }
        onNodeWithText("Hidden categories").assertDoesNotExist()
        assertEquals(emptySet(), runBlocking { db.read { it.refresh.includedHiddenCategories() } })
        assertEquals(emptyList(), calls)
    }

    @Test
    fun pickingTheCurrentIntervalLeavesTheScheduleAlone() = withSettings { db ->
        toggle(schedule, true)
        onNodeWithText("Refresh interval").performClick()
        onNodeWithText("Off").assertDoesNotExist()
        onNode(hasText("Daily") and !hasText("Refresh interval")).performClick()
        toggle(pause, true)
        assertEquals(RefreshInterval.Daily, db.readSetting(DeviceSetting.RefreshSchedule))
        assertEquals(listOf("refresh", "downloads"), calls)
    }

    @Test
    fun aFailedWriteDoesNotPublishOrNotifyAndCanBeRetried() = withSettings { db ->
        rawExecute(databasePath, "CREATE TRIGGER refuse_setting BEFORE INSERT ON device_setting BEGIN SELECT RAISE(ABORT, 'refused'); END")
        onNodeWithText(pause).performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Retry").fetchSemanticsNodes().size == 1 }
        onNodeWithText(pause).assertDoesNotExist()
        assertEquals(false, db.readSetting(DeviceSetting.DownloadsPaused))
        assertEquals(emptyList(), calls)
        rawExecute(databasePath, "DROP TRIGGER refuse_setting")
        onNodeWithText("Retry").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText(pause) and isOff()).fetchSemanticsNodes().size == 1 }
        toggle(pause, true)
        assertEquals(true, db.readSetting(DeviceSetting.DownloadsPaused))
        assertEquals(listOf("downloads"), calls)
    }

    private fun ComposeUiTest.awaitListenerNotice(label: String, message: String) {
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Dismiss").fetchSemanticsNodes().size == 1 &&
                onAllNodes(hasText(label) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        onNodeWithText(message).assertExists()
        onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun aListenerFailureKeepsTheCommittedValueAndShowsANotice() = withSettings(onDownload = { error("unavailable") }) { db ->
        onNodeWithText(pause).performClick()
        awaitListenerNotice(pause, "Settings saved, but Renkan couldn't update the download queue.")
        onNodeWithText(pause).assertIsOn().assertIsEnabled()
        assertEquals(true, db.readSetting(DeviceSetting.DownloadsPaused))
        onNodeWithText("Dismiss").performClick()
        onNodeWithText("Dismiss").assertDoesNotExist()
        assertEquals(listOf("downloads"), calls)
    }

    @Test
    fun aRefreshListenerFailureKeepsTheScheduleAndShowsItsOwnNotice() = withSettings(onRefresh = { error("unavailable") }) { db ->
        onNodeWithText(schedule).performClick()
        awaitListenerNotice(schedule, "Settings saved, but Renkan couldn't update the refresh schedule.")
        onNodeWithText(schedule).assertIsOn().assertIsEnabled()
        assertEquals(RefreshInterval.Daily, db.readSetting(DeviceSetting.RefreshSchedule))
        assertEquals(listOf("refresh"), calls)
    }

    @Test
    fun aSuccessfulRefreshStillLeavesTheDownloadFailureVisible() = withSettings(
        onDownload = { error("unavailable") },
        onRefresh = { if (intervals.size == 1) error("unavailable") },
    ) {
        toggle(pause, true)
        toggle(schedule, true)
        toggle(schedule, false)
        assertEquals(listOf("downloads", "refresh", "refresh"), calls)
        onNodeWithText("Settings saved, but Renkan couldn't update the download queue.").assertExists()
        onNodeWithText("Dismiss").performClick()
        onNodeWithText("Dismiss").assertDoesNotExist()
    }

    @Test
    fun dismissingTheDownloadWarningRevealsThePendingRefreshWarning() = withSettings(
        onDownload = { error("unavailable") },
        onRefresh = { error("unavailable") },
    ) {
        toggle(schedule, true)
        toggle(pause, true)
        onNodeWithText("Settings saved, but Renkan couldn't update the download queue.").assertExists()
        onNodeWithText("Dismiss").performClick()
        onNodeWithText("Settings saved, but Renkan couldn't update the refresh schedule.").assertExists()
        onNodeWithText("Dismiss").performClick()
        onNodeWithText("Dismiss").assertDoesNotExist()
    }

    @Test
    fun onlySuccessFromTheFailedListenerClearsItsNotice() = withSettings(
        onDownload = { if (downloadValues.size == 1) error("unavailable") },
    ) {
        toggle(pause, true)
        onNodeWithText("Dismiss").assertExists()
        toggle(schedule, true)
        onNodeWithText("Dismiss").assertExists()
        toggle(pause, false)
        onNodeWithText("Dismiss").assertDoesNotExist()
        assertEquals(listOf("downloads", "refresh", "downloads"), calls)
    }

    @Test
    fun aSlowListenerSeesTheCommitAndHoldsLaterWritesInOrder() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withSettings(onDownload = { entered.complete(Unit); release.await() }) { db ->
            onNodeWithText(pause).performClick()
            waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
            onNodeWithText(pause).assertIsOn()
            onNodeWithText(schedule).performClick()
            onNodeWithText(schedule).assertIsOff().assertIsNotEnabled()
            assertEquals(RefreshInterval.Off, db.readSetting(DeviceSetting.RefreshSchedule))
            release.complete(Unit)
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText(schedule) and isOn() and isEnabled()).fetchSemanticsNodes().size == 1 }
            assertEquals(listOf("downloads", "refresh"), calls)
        }
    }

    private class AccessGate {
        var blocked = false
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun await() {
            if (blocked) {
                entered.complete(Unit)
                release.await()
            }
        }
    }

    @Test
    fun aPendingIntervalDisablesBothControlsWithoutChangingTheSelection() {
        val gate = AccessGate()
        withSettings(beforeAccess = gate::await) { db ->
            toggle(schedule, true)
            gate.blocked = true
            onNodeWithText("Refresh interval").performClick()
            onNodeWithText("Weekly").performClick()
            waitUntil(timeoutMillis = 10_000) { gate.entered.isCompleted }
            onNodeWithText("Daily").assertIsNotEnabled()
            onNodeWithText(schedule).assertIsOn().assertIsNotEnabled()
            onNodeWithText(pause).assertIsEnabled()
            assertEquals(RefreshInterval.Daily, db.readSetting(DeviceSetting.RefreshSchedule))
            gate.release.complete(Unit)
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("Weekly") and isEnabled()).fetchSemanticsNodes().size == 1 }
            assertEquals(listOf(RefreshInterval.Daily, RefreshInterval.Weekly), intervals)
        }
    }

    @Test
    fun aPendingCategoryKeepsItsOldValueAndLeavesOtherChoicesEnabled() {
        val gate = AccessGate()
        withSettings(beforeAccess = gate::await, prepare = { db ->
            db.write { writer ->
                for (name in listOf("One", "Two")) writer.setCategoryHidden(writer.createCategory(name), true)
            }
        }) {
            gate.blocked = true
            onNodeWithText("Hidden categories").performClick()
            onNodeWithText("One").performClick()
            waitUntil(timeoutMillis = 10_000) { gate.entered.isCompleted }
            onNodeWithText("One").assertIsOff().assertIsNotEnabled()
            onNodeWithText("Two").assertIsOff().assertIsEnabled()
            gate.release.complete(Unit)
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("One") and isOn() and isEnabled()).fetchSemanticsNodes().size == 1 }
        }
    }

    @Test
    fun restoringKeepsTheDialogOpenAndDropsADeletedCategory() {
        val gate = AccessGate()
        withSettings(beforeAccess = gate::await, prepare = { db ->
            db.write { writer ->
                for (name in listOf("Kept", "Deleted")) writer.setCategoryHidden(writer.createCategory(name), true)
            }
        }) { db ->
            onNodeWithText("Hidden categories").performClick()
            onNodeWithText("Deleted").assertIsOff()
            runBlocking { db.write { it.deleteCategory(it.categories().last().id) } }
            gate.blocked = true
            runOnIdle { showingApp.value = false }
            waitForIdle()
            runOnIdle { showingApp.value = true }
            waitUntil(timeoutMillis = 10_000) { gate.entered.isCompleted }
            onNodeWithText("Kept").assertIsOff()
            gate.release.complete(Unit)
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Deleted").fetchSemanticsNodes().isEmpty() }
            toggle("Kept", true)
            assertEquals(1, runBlocking { db.read { it.refresh.includedHiddenCategories().size } })
        }
    }

    @Test
    fun desktopOffersPauseAlone() = withSettings(pauseOnly = true) { db ->
        onNodeWithText(downloadNetwork).assertDoesNotExist()
        onNodeWithText("Library refresh").assertDoesNotExist()
        toggle(pause, true)
        assertEquals(true, db.readSetting(DeviceSetting.DownloadsPaused))
        assertEquals(listOf("downloads"), calls)
    }

    @Test
    fun mutedRefreshNotificationsOfferTheSystemSettings() {
        val status = MutableStateFlow(NotificationStatus.RefreshOff)
        var opened = 0
        withSettings(notificationStatus = status, onOpenNotificationSettings = { opened++ }) {
            onNodeWithText(refreshNotificationsOff).assertIsDisplayed()
            onNodeWithText("Scheduled refresh updates won't show outside the app.").assertIsDisplayed()
            onNodeWithText(refreshNotificationsOff).assertHeightIsAtLeast(48.dp)
            onNodeWithText(openNotificationSettings).assertHeightIsAtLeast(48.dp).performClick()
            assertEquals(1, opened)

            val shown = mapOf(
                NotificationStatus.Off to true,
                NotificationStatus.On to false,
                NotificationStatus.DownloadsOff to false,
                NotificationStatus.NotApplicable to false,
            )
            for ((next, visible) in shown) {
                status.value = next
                waitForIdle()
                if (visible) {
                    onNodeWithText(refreshNotificationsOff).assertIsDisplayed()
                    onNodeWithText(openNotificationSettings).assertIsDisplayed()
                } else {
                    onNodeWithText(refreshNotificationsOff).assertDoesNotExist()
                    onNodeWithText(openNotificationSettings).assertDoesNotExist()
                }
            }
            onNodeWithText(schedule).assertIsOff()
            assertEquals(1, opened)
        }
    }

    @Test
    fun theDefaultLauncherShowsNoRefreshNotificationWarning() = withSettings {
        onNodeWithText("Library refresh").assertExists()
        onNodeWithText(refreshNotificationsOff).assertDoesNotExist()
        onNodeWithText(openNotificationSettings).assertDoesNotExist()
    }
}
