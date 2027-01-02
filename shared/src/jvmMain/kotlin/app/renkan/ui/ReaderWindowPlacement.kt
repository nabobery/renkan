package app.renkan.ui

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.WindowBounds
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import kotlinx.coroutines.CancellationException

/**
 * [this] moved, and shrunk where it is larger, as little as it takes to lie wholly on the screen of
 * [screens] that holds most of it, or on the first screen when none holds any. Null without a screen.
 */
internal fun WindowBounds.fittedTo(screens: List<WindowBounds>): WindowBounds? {
    val screen = screens.maxByOrNull { overlap(it) }?.takeIf { overlap(it) > 0 } ?: screens.firstOrNull() ?: return null
    val width = width.coerceAtMost(screen.width)
    val height = height.coerceAtMost(screen.height)
    return WindowBounds(
        x.coerceIn(screen.x, screen.x + screen.width - width),
        y.coerceIn(screen.y, screen.y + screen.height - height),
        width,
        height,
    )
}

private fun WindowBounds.overlap(other: WindowBounds): Long {
    val across = minOf(x.toLong() + width, other.x.toLong() + other.width) - maxOf(x, other.x)
    val down = minOf(y.toLong() + height, other.y.toLong() + other.height) - maxOf(y, other.y)
    return if (across > 0 && down > 0) across * down else 0
}

/** The part of each connected screen a window may use, without its menu bar, dock or task bar, in the window system's units. */
internal fun connectedScreens(): List<WindowBounds> {
    if (GraphicsEnvironment.isHeadless()) return emptyList()
    return GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.mapNotNull { device ->
        val configuration = device.defaultConfiguration
        val bounds = configuration.bounds
        val insets = Toolkit.getDefaultToolkit().getScreenInsets(configuration)
        val width = bounds.width - insets.left - insets.right
        val height = bounds.height - insets.top - insets.bottom
        if (width > 0 && height > 0) WindowBounds(bounds.x + insets.left, bounds.y + insets.top, width, height) else null
    }
}

/** Where and how large a reader window opens. */
internal data class ReaderWindowOpening(val position: WindowPosition, val size: DpSize)

/**
 * Remembers on this device where the last reader window was placed, as [DeviceSetting.ReaderWindowBounds], so the
 * next one opens there. A window system unit counts as one dp, as Compose places desktop windows. Used on the window thread.
 */
internal class ReaderWindowPlacement(private val database: suspend () -> LibraryDatabase) {
    private var remembered: WindowBounds? = null

    /** Reads the bounds kept from an earlier launch. Until then, or when they cannot be read, windows open where the system puts them. */
    suspend fun load() {
        val stored = keeping { database().read { it.settings[DeviceSetting.ReaderWindowBounds] } } ?: return
        if (remembered == null) remembered = stored
    }

    /**
     * Where a reader window opens on [screens]: where the last one was placed, fitted onto a screen still connected,
     * or with [othersOpen] only at that size, so the system places it beside the open reader windows instead of over them.
     */
    fun opening(screens: List<WindowBounds>, othersOpen: Boolean): ReaderWindowOpening {
        val bounds = remembered?.fittedTo(screens) ?: return ReaderWindowOpening(WindowPosition.PlatformDefault, DefaultReaderSize)
        val size = DpSize(bounds.width.dp, bounds.height.dp)
        return ReaderWindowOpening(if (othersOpen) WindowPosition.PlatformDefault else WindowPosition(bounds.x.dp, bounds.y.dp), size)
    }

    /** A reader window was moved or resized to [bounds], neither minimized, maximized nor full screen, which the next one takes. */
    suspend fun placed(bounds: WindowBounds) {
        if (bounds == remembered) return
        remembered = bounds
        keeping { database().write { it.settings[DeviceSetting.ReaderWindowBounds] = bounds } }
    }

    /** Runs [block], giving up on a failure: a window's place is a convenience, and the library reports its own problems. */
    private suspend fun <T> keeping(block: suspend () -> T): T? =
        try {
            block()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        }

    companion object {
        val DefaultReaderSize = DpSize(720.dp, 900.dp)
    }
}
