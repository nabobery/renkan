package app.renkan.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.library.SetupController
import app.renkan.library.SetupState
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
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
