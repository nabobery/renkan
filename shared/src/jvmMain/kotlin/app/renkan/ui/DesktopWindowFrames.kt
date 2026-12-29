package app.renkan.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import app.renkan.library.LibraryController
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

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
    ReaderWindows(library, windows, onQuit) { reader, readerContent ->
        val readerState = rememberWindowState(size = DpSize(720.dp, 900.dp))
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

private val isMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)

private fun shortcut(key: Key) = KeyShortcut(key, ctrl = !isMac, meta = isMac)
