package app.renkan.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.library.NotificationStatus
import app.renkan.library.SetupController
import app.renkan.library.SetupState
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalTestApi::class)
class OnboardingScreenTest {
    private val welcome = "Welcome to Renkan"
    private val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    private val unexpectedBackHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ ->
        fail("Setup must leave Back to the current screen")
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
    }

    @Test
    fun skipPersistsAcrossReopen() = complete { onNodeWithText("Skip").performClick() }

    @Test
    fun backFromWelcomeSkips() = complete { back -> runOnIdle { back() } }

    @Test
    fun bothActionsAreReachableByKeyboardAtDoubleTypeAndFinishPersists() = complete {
        onAllNodes(live).assertCountEquals(1)
        onRoot().performKeyInput { pressKey(Key.Tab) }
        for (label in listOf("Skip", "Finish")) {
            onNodeWithText(label).assertIsFocused().assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .performKeyInput { pressKey(if (label == "Skip") Key.Tab else Key.Enter) }
        }
    }

    private val without = "Continue without notifications"

    @Test
    fun skipOnTheOptionalStepNeverRequestsPermission() = notifications {
        onNodeWithText("Next").performClick()
        onNodeWithText("Skip").performClick()
        awaitText("Library")
    }

    @Test
    fun keyboardCanReachBothChoicesAtDoubleTypeWithoutAskingOnScroll() = notifications {
        onNodeWithText("Next").performClick()
        onAllNodes(live).assertCountEquals(1)
        onNodeWithText("Downloads and library refreshes still run without notifications.").performScrollTo()
        onRoot().performKeyInput { pressKey(Key.Tab) }
        for (label in listOf("Skip", "Allow", without)) {
            onNodeWithText(label).assertIsFocused().assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .performKeyInput { pressKey(if (label == without) Key.Enter else Key.Tab) }
        }
        awaitText("Library")
    }

    @Test
    fun aRecreatedStepCannotLaunchAnEarlierTapWhenTheSaveFinishes() =
        notifications(expectedAttempt = true) { host ->
            val saving = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            host.beforeAccess = {
                saving.complete(Unit)
                release.await()
            }
            try {
                onNodeWithText("Next").performClick()
                onNodeWithText("Allow").performClick()
                waitUntil(timeoutMillis = 10_000) { saving.isCompleted }
                host.attached = false
                onNodeWithText("Allow").assertDoesNotExist()
                host.attached = true
                onNodeWithText("Allow").assertIsDisplayed()
            } finally {
                release.complete(Unit)
            }
            awaitText("Open settings")
            onNodeWithText("Notifications are off").assertExists()
            onNodeWithText(without).performClick()
            awaitText("Library")
        }

    @Test
    fun rotationDuringTheDialogAndALateGrantNeverReopenSetup() = notifications(expectedLaunches = 1) { host ->
        onNodeWithText("Next").performClick()
        onNodeWithText("Allow").performClick()
        awaitText("Open settings")
        host.attached = false
        onNodeWithText("Open settings").assertDoesNotExist()
        host.attached = true
        awaitText("Open settings")
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithText(without).performClick()
        awaitText("Library")
        host.permissionMissing = false
        host.status = NotificationStatus.On
        onNodeWithText("Library").assertIsDisplayed()
        onNodeWithText("Finish").assertDoesNotExist()
    }

    @Test
    fun denialDismissalOrNoDialogLeavesSettingsAndContinueAvailable() = notifications(expectedLaunches = 1) { host ->
        onNodeWithText("Next").performClick()
        onNodeWithText("Allow").performClick()
        awaitText("Open settings")
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithText("denied", substring = true, ignoreCase = true).assertDoesNotExist()
        onNodeWithText("Open settings").performClick()
        assertEquals(1, host.settings)
        onNodeWithText(without).performClick()
        awaitText("Library")
    }

    @Test
    fun returningFromSettingsUpdatesTheStepWithoutRequesting() = notifications { host ->
        host.permissionMissing = false
        host.status = NotificationStatus.RefreshOff
        onNodeWithText("Next").performClick()
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithText("Open settings").performClick()
        assertEquals(1, host.settings)
        host.status = NotificationStatus.On
        onNodeWithText("Open settings").assertDoesNotExist()
        onNodeWithText("Notifications are on").assertExists()
        onAllNodes(live).assertCountEquals(1)
        onNodeWithText("Finish").performClick()
        awaitText("Library")
    }

    @Test
    fun aGrantWithBothChannelsStillMutedChangesAllowToSettings() = notifications { host ->
        onNodeWithText("Next").performClick()
        onNodeWithText("Allow").assertIsDisplayed()
        host.permissionMissing = false
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithText("Open settings").performClick()
        assertEquals(1, host.settings)
        onNodeWithText(without).performClick()
        awaitText("Library")
    }

    @Test
    fun enabledOrInapplicableNotificationsNeedNoExtraStep() = notifications { host ->
        onNodeWithText("Next").assertIsDisplayed()
        host.permissionMissing = false
        for (status in listOf(NotificationStatus.NotApplicable, NotificationStatus.On)) {
            host.status = status
            onNodeWithText("Next").assertDoesNotExist()
            onNodeWithText("Finish").assertIsDisplayed()
        }
        onNodeWithText("Finish").performClick()
        awaitText("Library")
    }

    private class Host {
        var beforeAccess: suspend () -> Unit = {}
        var attached by mutableStateOf(true)
        var status by mutableStateOf(NotificationStatus.Off)
        var permissionMissing by mutableStateOf(true)
        var settings = 0
        val launches = AtomicInteger()
    }

    private fun notifications(
        expectedLaunches: Int = 0,
        expectedAttempt: Boolean = expectedLaunches > 0,
        action: ComposeUiTest.(Host) -> Unit,
    ) = libraryTest { path ->
        val host = Host()
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({
                    host.beforeAccess()
                    db
                }, CoroutineScope(coroutineContext + Dispatchers.Default))
                runDesktopComposeUiTest(width = 360, height = 640) {
                    setContent {
                        val saved = rememberSaveableStateHolder()
                        if (host.attached) saved.SaveableStateProvider("setup") {
                            val notifications = SetupNotifications(
                                setup, host.status, host.permissionMissing,
                                canRequest = { host.attached && host.permissionMissing && host.status == NotificationStatus.Off },
                                launch = { host.launches.incrementAndGet() },
                                onOpenNotificationSettings = { host.settings++ },
                            )
                            CompositionLocalProvider(
                                LocalDensity provides Density(1f, 2f),
                                LocalSetupNotifications provides notifications,
                            ) {
                                RenkanTheme {
                                    SetupGate(setup, null, false, false, false, backHandler = { _, _ -> }) {
                                        Text("Library")
                                    }
                                }
                            }
                        }
                    }
                    awaitText(welcome)
                    action(host)
                }
            }
            assertEquals(expectedLaunches, host.launches.get())
            assertEquals(expectedAttempt, db.read { it.settings[DeviceSetting.NotificationsRequested] })
            assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] })
        }
    }

    private fun complete(action: ComposeUiTest.(() -> Unit) -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                runDesktopComposeUiTest(width = 360, height = 640) {
                    var back: (() -> Unit)? = null
                    setContent {
                        CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                            RenkanTheme {
                                SetupGate(setup, null, false, false, false, { enabled, handler ->
                                    SideEffect { if (enabled) back = handler }
                                }) { Text("Library") }
                            }
                        }
                    }
                    awaitText(welcome)
                    onNodeWithText("Library").assertDoesNotExist()
                    action(requireNotNull(back))
                    awaitText("Library")
                    onNodeWithText(welcome).assertDoesNotExist()
                }
            }
        }
        withLibrary(path) { db ->
            coroutineScope {
                val next = SetupController({ db }, this)
                next.load().join()
                assertEquals(SetupState.Bypassed, next.state.value)
                assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] })
                assertFalse(db.read { it.settings[DeviceSetting.NotificationsRequested] })
            }
        }
    }

    @Test
    fun withoutSetupTheNormalContentAppearsImmediately() = runDesktopComposeUiTest {
        setContent { SetupGate(null, null, false, false, false, unexpectedBackHandler) { Text("Library") } }
        onNodeWithText("Library").assertIsDisplayed()
        onNodeWithText(welcome).assertDoesNotExist()
    }

    @Test
    fun aSharedLaunchNeverNeedsTheDatabase() = runBlocking {
        val setup = SetupController({ fail("Unexpected setup read") }, this)
        runDesktopComposeUiTest {
            var shared by mutableStateOf<String?>("Shared title")
            setContent { SetupGate(setup, shared, false, false, false, unexpectedBackHandler) { Text(shared ?: "Library") } }
            onNodeWithText("Shared title").assertIsDisplayed()
            shared = null
            onNodeWithText("Library").assertIsDisplayed()
        }
        assertEquals(SetupState.Bypassed, setup.state.value)
    }

    @Test
    fun anInaccessibleDatabaseShowsRecovery() = runBlocking {
        coroutineScope {
            val setup = SetupController({ error("Unavailable") }, CoroutineScope(coroutineContext + Dispatchers.Default))
            runDesktopComposeUiTest {
                setContent { SetupGate(setup, null, false, false, false, unexpectedBackHandler) { Text("Retry library") } }
                awaitText("Retry library")
                onNodeWithText(welcome).assertDoesNotExist()
            }
        }
    }

    @Test
    fun aShareDuringLoadingDoesNotWaitForTheDatabaseOrLoseToALateRead() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val setup = SetupController({
                    entered.complete(Unit)
                    release.await()
                    db
                }, CoroutineScope(coroutineContext + Dispatchers.Default))
                try {
                    runDesktopComposeUiTest {
                        var shared by mutableStateOf<String?>(null)
                        setContent {
                            SetupGate(setup, shared, false, false, false, unexpectedBackHandler) { Text(shared ?: "Library") }
                        }
                        waitUntil(timeoutMillis = 10_000) { entered.isCompleted }
                        onNodeWithText(welcome).assertDoesNotExist()
                        onNodeWithText("Library").assertDoesNotExist()
                        onAllNodes(live).assertCountEquals(1)
                        shared = "Shared title"
                        onNodeWithText("Shared title").assertIsDisplayed()
                        shared = null
                        onNodeWithText("Library").assertIsDisplayed()
                    }
                } finally {
                    release.complete(Unit)
                }
                setup.load().join()
                assertEquals(SetupState.Bypassed, setup.state.value)
            }
            assertFalse(db.read { it.settings[DeviceSetting.SetupCompleted] })
        }
    }

    @Test
    fun sharingDuringWelcomeDefersUntilAnOrdinaryLaunch() = interrupt("Shared title")

    @Test
    fun anOpenReaderTakesPriority() = interrupt("Reader")

    @Test
    fun aRestoreTakesPriority() = interrupt("Restore")

    @Test
    fun aPickerTakesPriority() = interrupt("Picker")

    private fun interrupt(route: String) = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                runDesktopComposeUiTest {
                    var active by mutableStateOf<String?>(null)
                    setContent {
                        SetupGate(
                            setup,
                            shared = active?.takeIf { it == "Shared title" },
                            readerOpen = active == "Reader",
                            restoring = active == "Restore",
                            picking = active == "Picker",
                            backHandler = { _, _ -> },
                        ) { Text(active ?: "Library") }
                    }
                    awaitText(welcome)
                    active = route
                    onNodeWithText(route).assertIsDisplayed()
                    onNodeWithText(welcome).assertDoesNotExist()
                    active = null
                    onNodeWithText("Library").assertIsDisplayed()
                }
            }
            coroutineScope {
                val next = SetupController({ db }, this)
                next.load().join()
                assertEquals(SetupState.Welcome, next.state.value)
            }
        }
    }
}
