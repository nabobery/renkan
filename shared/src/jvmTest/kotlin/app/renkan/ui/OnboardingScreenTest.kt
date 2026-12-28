package app.renkan.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.backup.BackupState
import app.renkan.backup.PreviewStep
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryState
import app.renkan.library.NotificationStatus
import app.renkan.library.SetupController
import app.renkan.library.SetupState
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.ConfiguredSource
import app.renkan.source.SourceStanding
import app.renkan.source.SourcesState
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    private val emptyLibrary = "Your library is empty"
    private val fixture = LibraryScreenTest()

    private fun library(state: LibraryState = LibraryState(loaded = true, categoriesCurrent = true)) = fixture.FakeLibrary(state)

    private fun ComposeUiTest.action(label: String) = onNode(hasText(label) and hasClickAction())

    /** Each Back registration in composition order, so a test sees every one that is enabled, as the system dispatcher does. */
    private class BackStack {
        private class Entry(var enabled: Boolean, var onBack: () -> Unit)

        private val entries = mutableListOf<Entry>()
        val handler: @Composable (Boolean, () -> Unit) -> Unit = { enabled, onBack ->
            val entry = remember { Entry(enabled, onBack) }
            SideEffect {
                entry.enabled = enabled
                entry.onBack = onBack
            }
            DisposableEffect(entry) {
                entries += entry
                onDispose { entries -= entry }
            }
        }
        val enabled get() = entries.count { it.enabled }

        fun back() = entries.last { it.enabled }.onBack()
    }

    @Composable
    private fun WithSetup(setup: SetupController, content: @Composable () -> Unit) {
        val notifications = SetupNotifications(
            setup, NotificationStatus.NotApplicable, permissionMissing = false,
            canRequest = { false }, launch = { fail("Unexpected permission request") }, onOpenNotificationSettings = {},
        )
        CompositionLocalProvider(LocalSetupNotifications provides notifications) { content() }
    }

    private suspend fun welcomeOnNextLaunch(db: LibraryDatabase): SetupState = coroutineScope {
        val next = SetupController({ db }, this)
        next.load().join()
        next.state.value
    }

    @Test
    fun theAppShowsTheWelcomeBeforeTheLibraryAndBackDismissesIt() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                val back = BackStack()
                runDesktopComposeUiTest(width = 360, height = 640) {
                    setContent { WithSetup(setup) { RenkanApp(library = library(), backHandler = back.handler) } }
                    awaitText(welcome)
                    onNodeWithText(emptyLibrary).assertDoesNotExist()
                    runOnIdle {
                        assertEquals(1, back.enabled)
                        back.back()
                    }
                    awaitText(emptyLibrary)
                    onNodeWithText(welcome).assertDoesNotExist()
                }
            }
            assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] })
            assertEquals(SetupState.Bypassed, welcomeOnNextLaunch(db))
        }
    }

    @Test
    fun recreationKeepsTheWelcomeAndThenTheLibraryWhileCompletionIsSaved() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val opened = AtomicInteger()
                val saving = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val setup = SetupController({
                    if (opened.incrementAndGet() > 1) {
                        saving.complete(Unit)
                        release.await()
                    }
                    db
                }, CoroutineScope(coroutineContext + Dispatchers.Default))
                try {
                    runDesktopComposeUiTest(width = 360, height = 640) {
                        var attached by mutableStateOf(true)
                        setContent {
                            val saved = rememberSaveableStateHolder()
                            if (attached) saved.SaveableStateProvider("app") { WithSetup(setup) { RenkanApp(library = library()) } }
                        }
                        awaitText(welcome)
                        attached = false
                        onNodeWithText(welcome).assertDoesNotExist()
                        attached = true
                        awaitText(welcome)
                        onNodeWithText("Finish").performClick()
                        awaitText(emptyLibrary)
                        waitUntil(timeoutMillis = 10_000) { saving.isCompleted }
                        attached = false
                        onNodeWithText(emptyLibrary).assertDoesNotExist()
                        attached = true
                        awaitText(emptyLibrary)
                        onNodeWithText(welcome).assertDoesNotExist()
                    }
                } finally {
                    release.complete(Unit)
                }
            }
            assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] })
        }
    }

    private val searchable = ConfiguredSource(SourceInstanceId("s"), "Home", "https://library.example", SourceStanding.Ready, 3, "app.example")

    @Test
    fun aShareAtLaunchOpensSearchWithoutReadingSetup() = runBlocking {
        val setup = SetupController({ fail("Unexpected setup read") }, this)
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true, sources = listOf(searchable)))
        runDesktopComposeUiTest(width = 500, height = 1200) {
            var shared by mutableStateOf<String?>("Seed")
            setContent {
                WithSetup(setup) {
                    RenkanApp(library = library(), sources = sources, shared = shared, onSharedTaken = { shared = null }, backHandler = { _, _ -> })
                }
            }
            onNode(hasSetTextAction() and hasText("Seed")).assertIsDisplayed()
            onNodeWithText(welcome).assertDoesNotExist()
            assertNull(shared)
            assertTrue("search " in sources.calls)
        }
        assertEquals(SetupState.Bypassed, setup.state.value)
    }

    @Test
    fun aShareDuringTheWelcomeOpensSearchAndLeavesSetupForTheNextLaunch() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true, sources = listOf(searchable)))
                runDesktopComposeUiTest(width = 500, height = 1200) {
                    var shared by mutableStateOf<String?>(null)
                    setContent {
                        WithSetup(setup) { RenkanApp(library = library(), sources = sources, shared = shared, onSharedTaken = { shared = null }) }
                    }
                    awaitText(welcome)
                    shared = "Seed"
                    waitUntil(timeoutMillis = 10_000) { shared == null }
                    onNode(hasSetTextAction() and hasText("Seed")).assertIsDisplayed()
                    onNodeWithText(welcome).assertDoesNotExist()
                }
                assertEquals(SetupState.Bypassed, setup.state.value)
            }
            assertEquals(SetupState.Welcome, welcomeOnNextLaunch(db))
        }
    }

    @Test
    fun aRouteRestoredWithANewControllerStaysInPlaceOfTheWelcome() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val scope = CoroutineScope(coroutineContext + Dispatchers.Default)
                val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true, sources = listOf(searchable)))
                lateinit var restarted: SetupController
                runDesktopComposeUiTest(width = 500, height = 1200) {
                    var setup by mutableStateOf(SetupController({ db }, scope))
                    var shared by mutableStateOf<String?>("Seed")
                    var attached by mutableStateOf(true)
                    setContent {
                        val saved = rememberSaveableStateHolder()
                        if (attached) saved.SaveableStateProvider("app") {
                            WithSetup(setup) { RenkanApp(library = library(), sources = sources, shared = shared, onSharedTaken = { shared = null }) }
                        }
                    }
                    waitUntil(timeoutMillis = 10_000) { shared == null }
                    onNode(hasSetTextAction() and hasText("Seed")).assertIsDisplayed()
                    attached = false
                    waitForIdle()
                    // A process that died loses the controller that set setup aside; only the saved route is left.
                    restarted = SetupController({ db }, scope)
                    setup = restarted
                    attached = true
                    onNode(hasSetTextAction() and hasText("Seed")).assertIsDisplayed()
                    onNodeWithText(welcome).assertDoesNotExist()
                }
                assertEquals(SetupState.Bypassed, restarted.state.value)
            }
            assertEquals(SetupState.Welcome, welcomeOnNextLaunch(db))
        }
    }

    @Test
    fun aChapterOpenedDuringTheWelcomeTakesPriority() = libraryTest { path ->
        withLibrary(path) { db ->
            val library = library(LibraryState(loaded = true, categoriesCurrent = true, editions = listOf(fixture.standard)))
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                val back = BackStack()
                runDesktopComposeUiTest(width = 360, height = 640) {
                    setContent { WithSetup(setup) { RenkanApp(library = library, backHandler = back.handler) } }
                    awaitText(welcome)
                    runOnIdle { library.openChapter(fixture.standard.chapters.first().id) }
                    onNodeWithContentDescription("Back to library").assertExists()
                    onNodeWithText(welcome).assertDoesNotExist()
                    runOnIdle { back.back() }
                    action("Library").assertIsDisplayed()
                    onNodeWithText(welcome).assertDoesNotExist()
                }
            }
            assertEquals(SetupState.Welcome, welcomeOnNextLaunch(db))
        }
    }

    @Test
    fun anImportBeingSavedTakesPriority() = workInProgress { library, _ -> library.state.value = library.state.value.copy(savingImport = true) }

    @Test
    fun aRestoreFinishingTakesPriority() = workInProgress { library, _ -> library.state.value = library.state.value.copy(updatingRestore = true) }

    @Test
    fun addingTakesPriority() = workInProgress { library, _ -> library.state.value = library.state.value.copy(activity = LibraryActivity.Adding) }

    @Test
    fun relinkingTakesPriority() = workInProgress { library, _ -> library.state.value = library.state.value.copy(activity = LibraryActivity.Relinking) }

    @Test
    fun linkingAFileOrSourceTakesPriority() = workInProgress { library, _ -> library.state.value = library.state.value.copy(activity = LibraryActivity.Linking) }

    @Test
    fun choosingABackupTakesPriority() = workInProgress { _, backups -> backups.state.value = BackupState.Working(PreviewStep.Choosing) }

    private fun workInProgress(start: (LibraryScreenTest.FakeLibrary, BackupScreenTest.FakeBackups) -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            val library = library()
            val backups = BackupScreenTest.FakeBackups()
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                runDesktopComposeUiTest(width = 360, height = 640) {
                    setContent { WithSetup(setup) { RenkanApp(library = library, backups = backups) } }
                    awaitText(welcome)
                    runOnIdle { start(library, backups) }
                    action("Library").assertIsDisplayed()
                    onNodeWithText(welcome).assertDoesNotExist()
                    runOnIdle {
                        library.state.value = LibraryState(loaded = true, categoriesCurrent = true)
                        backups.state.value = BackupState.Idle()
                    }
                    awaitText(emptyLibrary)
                    onNodeWithText(welcome).assertDoesNotExist()
                }
                assertEquals(SetupState.Bypassed, setup.state.value)
            }
            assertEquals(SetupState.Welcome, welcomeOnNextLaunch(db))
        }
    }

    @Test
    fun idleWorkAndAFileCheckLeaveTheWelcomeOpen() = libraryTest { path ->
        withLibrary(path) { db ->
            val library = library()
            val backups = BackupScreenTest.FakeBackups()
            coroutineScope {
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + Dispatchers.Default))
                runDesktopComposeUiTest(width = 360, height = 640) {
                    setContent { WithSetup(setup) { RenkanApp(library = library, backups = backups) } }
                    awaitText(welcome)
                    runOnIdle {
                        library.state.value = library.state.value.copy(activity = LibraryActivity.Checking, notice = "Checked")
                        backups.state.value = BackupState.Idle()
                    }
                    waitForIdle()
                    onNodeWithText(welcome).assertIsDisplayed()
                    onNodeWithText("Finish").performClick()
                    awaitText(emptyLibrary)
                }
            }
            assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] })
        }
    }

    @Test
    fun withoutSetupTheAppOpensTheLibraryAtOnce() = runDesktopComposeUiTest {
        setContent { RenkanApp(library = library()) }
        onNodeWithText(emptyLibrary).assertIsDisplayed()
        onNodeWithText(welcome).assertDoesNotExist()
    }
}
