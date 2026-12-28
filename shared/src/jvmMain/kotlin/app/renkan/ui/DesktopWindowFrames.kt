package app.renkan.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

/**
 * The library window, with [content], and a window for each reader of [library] beside it, as
 * [DesktopWindows] arranges them. [onQuit] runs when the library window closes with no reader open,
 * or the last window closes. Native dialogs open over [onDialogOwner]'s window: the one focused last,
 * and the library window once that one closes.
 */
@Composable
fun ApplicationScope.LibraryWindows(
    library: LibraryController,
    windows: DesktopWindows,
    state: WindowState,
    onQuit: () -> Unit,
    onDialogOwner: (Frame) -> Unit,
    content: @Composable FrameWindowScope.() -> Unit,
) {
    val icon = rememberVectorPainter(RenkanLogo)
    val frames = remember(windows) { WindowFrames(windows, onDialogOwner) }
    val shown by windows.libraryShown.collectAsState()
    Window(
        onCloseRequest = { if (windows.closeLibrary()) onQuit() },
        state = state,
        visible = shown,
        title = "Renkan",
        icon = icon,
    ) {
        Tracked(frames, DesktopWindows.LIBRARY, window, state)
        content()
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
            LaunchedEffect(window) { window.minimumSize = Dimension(360, 480) }
            Tracked(frames, reader.id, window, readerState)
            readerContent()
        }
    }
}

/** Follows which window has the keyboard, and brings [window] to the front whenever [DesktopWindows] raises [id]. */
@Composable
private fun Tracked(frames: WindowFrames, id: String, window: ComposeWindow, state: WindowState) {
    DisposableEffect(window, id) {
        val listener = object : WindowAdapter() {
            override fun windowGainedFocus(e: WindowEvent) = frames.focused(id)
        }
        frames.attach(id, window)
        window.addWindowFocusListener(listener)
        onDispose {
            window.removeWindowFocusListener(listener)
            frames.detach(id)
        }
    }
    val raised = frames.windows.raised[id]
    LaunchedEffect(raised) {
        if (raised == null) return@LaunchedEffect
        state.isMinimized = false
        window.toFront()
        window.requestFocus()
    }
}

/** The native window of each id, and which of them native dialogs belong to. */
private class WindowFrames(val windows: DesktopWindows, private val onDialogOwner: (Frame) -> Unit) {
    private val frames = HashMap<String, ComposeWindow>()
    private var owner: String? = null

    fun attach(id: String, window: ComposeWindow) {
        frames[id] = window
        if (owner == null) own(id)
    }

    fun focused(id: String) {
        windows.focused(id)
        own(id)
    }

    fun detach(id: String) {
        frames.remove(id)
        if (owner == id) {
            owner = null
            if (DesktopWindows.LIBRARY in frames) own(DesktopWindows.LIBRARY)
        }
    }

    private fun own(id: String) {
        val frame = frames[id] ?: return
        owner = id
        onDialogOwner(frame)
    }
}

private val isMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)

private fun shortcut(key: Key) = KeyShortcut(key, ctrl = !isMac, meta = isMac)
