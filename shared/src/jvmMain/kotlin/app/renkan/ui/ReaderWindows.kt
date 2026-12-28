package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import app.renkan.library.DownloadAgainState
import app.renkan.library.LibraryController
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.ReaderHandle
import app.renkan.reader.ChapterReader
import java.util.IdentityHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The desktop's windows: the one library window, and a window for each open reader of [readers].
 * Closing the library window while a reader is open hides it, and [showLibrary] brings it back. Once
 * the library is hidden and the last reader closes, nothing is left open and the app quits.
 *
 * Everything here runs on the window thread.
 */
class DesktopWindows internal constructor(
    internal val readers: StateFlow<List<ReaderHandle>>,
    internal val focusRequests: Flow<ReaderHandle>,
) {
    constructor(library: LibraryController) : this(library.readers, library.focusRequests)

    private val libraryVisible = MutableStateFlow(true)
    val libraryShown: StateFlow<Boolean> = libraryVisible.asStateFlow()

    /** How often each window was asked to come to the front, by its id. */
    internal val raised = mutableStateMapOf<String, Int>()
    private val ids = IdentityHashMap<ReaderHandle, String>()
    private var lastId = 0
    private val focusOrder = ArrayList<String>()

    /** Once the library is hidden and no reader is open, nothing is left to show. */
    internal val allClosed: Flow<Boolean> = combine(libraryVisible, readers) { shown, open -> !shown && open.isEmpty() }

    /**
     * The library window asked to close. While a reader is open it hides instead and this returns
     * false. With no reader open it stays as it is and this returns true, so the app quits.
     */
    fun closeLibrary(): Boolean {
        if (readers.value.isEmpty()) return true
        libraryVisible.value = false
        return false
    }

    /** Shows the library window and brings it to the front. */
    fun showLibrary() {
        libraryVisible.value = true
        raise(LIBRARY)
    }

    internal fun idOf(handle: ReaderHandle): String = ids.getOrPut(handle) { "reader:${++lastId}" }

    internal fun raise(id: String) {
        raised[id] = (raised[id] ?: 0) + 1
    }

    /** The window [id] took the keyboard. */
    internal fun focused(id: String) {
        focusOrder.remove(id)
        focusOrder.add(id)
    }

    /**
     * The reader window [id] closed. When it was the window focused last, the window that opened it
     * comes back: the library while it shows, otherwise the reader focused before it.
     */
    internal fun closed(handle: ReaderHandle, id: String) {
        ids.remove(handle)
        raised.remove(id)
        val wasFocused = focusOrder.lastOrNull() == id
        focusOrder.remove(id)
        if (!wasFocused) return
        val next = if (libraryVisible.value) LIBRARY else focusOrder.lastOrNull { it != LIBRARY }
        next?.let(::raise)
    }

    companion object {
        internal const val LIBRARY = "library"
    }
}

/** A reader's window: its [id], which stays the same while it reads, the [title] it shows and what its window controls do. */
internal class ReaderWindow(val id: String, val title: String, val onCloseRequest: () -> Unit, val onShowLibrary: () -> Unit)

/** Shows [content] in the native window for its reader. */
internal typealias ReaderWindowFrame = @Composable (window: ReaderWindow, content: @Composable () -> Unit) -> Unit

/** "Title — Chapter", or whichever of the two is known. */
internal fun readerWindowTitle(edition: LibraryEdition?, reader: ChapterReader): String =
    listOfNotNull(edition?.seriesTitle?.takeIf { it.isNotBlank() }, reader.title.takeIf { it.isNotBlank() })
        .distinct().joinToString(" — ").ifEmpty { "Renkan" }

/**
 * A window for each open reader of [windows], each in [frame] and with its own saved state, which
 * closes with its reader. Closing the window closes its reader as the library does, keeping only its
 * settled place, and Back also shows the library. A question the library asks during a rescan or
 * relink started from a reader window shows in that window. One asked while the library is hidden
 * and no reader asked it shows the library. [onQuit] runs once nothing is left open.
 */
@Composable
internal fun ReaderWindows(library: LocalLibrary, windows: DesktopWindows, onQuit: () -> Unit, frame: ReaderWindowFrame) {
    val readers by windows.readers.collectAsState()
    val state by library.state.collectAsState()
    val saved = rememberSaveableStateHolder()
    val quit by rememberUpdatedState(onQuit)
    var asking by remember(library) { mutableStateOf<String?>(null) }
    LaunchedEffect(windows) { windows.focusRequests.collect { windows.raise(windows.idOf(it)) } }
    LaunchedEffect(windows) {
        windows.allClosed.first { it }
        quit()
    }
    LaunchedEffect(library) {
        // An action a reader window started ends with its last question.
        library.state.map { it.activity != null }.distinctUntilChanged().collect { running -> if (!running) asking = null }
    }
    LaunchedEffect(library, windows) {
        library.state.map { it.question }.distinctUntilChanged { a, b -> a === b }.collect { question ->
            if (question != null && asking == null && !windows.libraryShown.value) windows.showLibrary()
        }
    }
    for (handle in readers) {
        key(handle) {
            val id = windows.idOf(handle)
            DisposableEffect(handle) {
                onDispose {
                    windows.closed(handle, id)
                    saved.removeState(id)
                }
            }
            val reader = handle.reader.collectAsState().value
            val unlisted = handle.unlisted.collectAsState().value
            val again = handle.downloadAgain.collectAsState().value
            if (reader != null) {
                val rows = remember(state, unlisted) { state.copy(unlisted = unlisted) }
                val window = ReaderWindow(
                    id = id,
                    title = readerWindowTitle(rows.editionOf(reader.chapterId), reader),
                    onCloseRequest = handle::close,
                    onShowLibrary = windows::showLibrary,
                )
                saved.SaveableStateProvider(id) {
                    frame(window) {
                        ReaderWindowContent(reader, handle, rows, again, library, windows, asksQuestion = asking == id) {
                            if (rows.canStartAction) asking = id
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderWindowContent(
    reader: ChapterReader,
    handle: ReaderHandle,
    rows: LibraryState,
    again: DownloadAgainState?,
    library: LocalLibrary,
    windows: DesktopWindows,
    asksQuestion: Boolean,
    onAsking: () -> Unit,
) {
    val moves = rememberCoroutineScope()
    val chapter = reader.chapterId
    val question = rows.question?.takeIf { asksQuestion }
    val repair = again?.takeIf { it.chapterId == chapter }
    fun move(forward: Boolean) {
        moves.launch {
            val focused = handle.adjacent(chapter, forward)
            if (focused != null && focused !== handle) windows.raise(windows.idOf(focused))
        }
    }
    RenkanTheme(darkTheme = isSystemInDarkTheme()) {
        // A chapter opened in place of another starts afresh: its view size, input and keyboard focus belong to it.
        key(reader) {
            ReaderScreen(
                reader,
                onBack = {
                    windows.showLibrary()
                    handle.close()
                },
                library = ReaderLibraryActions(
                    activity = rows.activity,
                    enabled = rows.canStartAction,
                    onRescan = {
                        onAsking()
                        library.rescan()
                    },
                    onRelink = {
                        onAsking()
                        library.relink(chapter)
                    },
                    onCancel = library::cancel,
                    onPreviousChapter = rows.adjacentChapter(chapter, forward = false)?.let { { move(forward = false) } },
                    onNextChapter = rows.adjacentChapter(chapter, forward = true)?.let { { move(forward = true) } },
                    questionOpen = question != null,
                    onUseNewPages = { handle.useNewPages(chapter) },
                    onDownloadAgain = { handle.downloadAgain(chapter) },
                    downloadingAgain = repair?.pending == true,
                    downloadAgainOutcome = repair?.outcome,
                ),
            )
        }
        question?.let { QuestionDialog(it) }
    }
}
