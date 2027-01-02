package app.renkan.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import app.renkan.library.LibraryController
import app.renkan.library.storage.WindowBounds
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * The library window, with [content], and a window for each reader of [library] beside it, as
 * [DesktopWindows] arranges them. The library window shows the library's question over [content],
 * which shows none itself, whenever no reader window presents it. [onQuit] runs when the library window closes with no reader open,
 * or the last window closes. [onShown] says whether any window shows, neither hidden nor minimized.
 */
@Composable
fun ApplicationScope.LibraryWindows(
    library: LibraryController,
    windows: DesktopWindows,
    state: WindowState,
    onQuit: () -> Unit,
    onShown: (Boolean) -> Unit,
    content: @Composable FrameWindowScope.() -> Unit,
) {
    val icon = rememberVectorPainter(RenkanLogo)
    val shown by windows.libraryShown.collectAsState()
    val reportShown by rememberUpdatedState(onShown)
    LaunchedEffect(windows) { windows.appShown.collect { reportShown(it) } }
    Window(
        onCloseRequest = { if (windows.closeLibrary()) onQuit() },
        state = state,
        visible = shown,
        title = "Renkan",
        icon = icon,
    ) {
        Tracked(windows, DesktopWindows.LIBRARY, window, state)
        content()
        LibraryWindowQuestion(library, windows)
    }
    val placement = remember(library) { ReaderWindowPlacement(library::openDatabase) }
    LaunchedEffect(placement) { placement.load() }
    ReaderWindows(library, windows, onQuit) { reader, readerContent ->
        val opening = remember { placement.opening(connectedScreens(), othersOpen = windows.readers.value.size > 1) }
        val readerState = rememberWindowState(position = opening.position, size = opening.size)
        LaunchedEffect(readerState) {
            snapshotFlow { readerState.floatingBounds() }.filterNotNull().distinctUntilChanged().collectLatest { bounds ->
                // Moving or resizing sends many changes; only where the window comes to rest is kept.
                delay(PLACEMENT_SETTLES)
                placement.placed(bounds)
            }
        }
        Window(onCloseRequest = reader.onCloseRequest, state = readerState, title = reader.title, icon = icon) {
            MenuBar {
                Menu("Window") {
                    Item("Show library", shortcut = shortcut(Key.L), onClick = reader.onShowLibrary)
                    Item("Close reader", shortcut = shortcut(Key.W), onClick = reader.onCloseRequest)
                }
            }
            Tracked(windows, reader.id, window, readerState)
            readerContent()
        }
    }
}

/**
 * Tells [windows] when [window] comes to the front or is minimized, keeps it for the dialogs that open
 * over it, and brings it to the front whenever [windows] raises [id].
 */
@Composable
private fun Tracked(windows: DesktopWindows, id: String, window: ComposeWindow, state: WindowState) {
    DisposableEffect(window, id) {
        window.minimumSize = Dimension(360, 480)
        val listener = object : WindowAdapter() {
            override fun windowGainedFocus(e: WindowEvent) = windows.focused(id)
        }
        windows.attach(id, window)
        window.addWindowFocusListener(listener)
        onDispose {
            window.removeWindowFocusListener(listener)
            windows.detach(id, window)
        }
    }
    val minimized = state.isMinimized
    LaunchedEffect(id, minimized) { windows.minimized(id, minimized) }
    val raised = windows.raised[id]
    LaunchedEffect(raised) {
        // A raise asked for before quitting began, and not yet carried out, is dropped.
        if (raised == null || windows.quittingBegun) return@LaunchedEffect
        state.isMinimized = false
        window.toFront()
        window.requestFocus()
    }
}

/** The window's bounds while it is an ordinary window on screen, or null while it is minimized, maximized, full screen or not placed yet. */
private fun WindowState.floatingBounds(): WindowBounds? {
    val at = position as? WindowPosition.Absolute ?: return null
    if (isMinimized || placement != WindowPlacement.Floating || !size.isSpecified) return null
    val width = size.width.value.roundToInt()
    val height = size.height.value.roundToInt()
    if (width <= 0 || height <= 0) return null
    return WindowBounds(at.x.value.roundToInt(), at.y.value.roundToInt(), width, height)
}

/** How long a reader window stays put before its place is kept. */
private val PLACEMENT_SETTLES = 500.milliseconds

private val isMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)

private fun shortcut(key: Key) = KeyShortcut(key, ctrl = !isMac, meta = isMac)
