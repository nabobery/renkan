package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import app.renkan.library.DownloadAgainState
import app.renkan.library.LibraryController
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.ReaderHandle
import app.renkan.reader.ChapterReader
import java.awt.Frame
import java.util.IdentityHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The desktop's windows: the one library window, and a window for each open reader of [readers].
 * Closing the library window while a reader is open hides it, and [showLibrary] brings it back. Once
 * the library is hidden and the last reader closes, nothing is left open and the app quits, unless
 * that reader's window started an action that still runs: the library window then shows with it.
 *
 * A rescan or relink the library admitted from a reader window belongs to it while it is the action
 * [currentAction] reports, until it ends or the window closes. Its question shows there, and its file
 * dialogs open over it. Everything else belongs to the library window. [onForeground] runs whenever
 * any of the windows comes to the front.
 *
 * Everything here runs on the window thread.
 */
class DesktopWindows internal constructor(
    internal val readers: StateFlow<List<ReaderHandle>>,
    internal val focusRequests: Flow<ReaderHandle>,
    private val currentAction: () -> Job?,
    private val onForeground: () -> Unit = {},
) {
    constructor(library: LibraryController, onForeground: () -> Unit = {}) :
        this(library.readers, library.focusRequests, { library.runningAction }, onForeground)

    private val libraryVisible = MutableStateFlow(true)
    val libraryShown: StateFlow<Boolean> = libraryVisible.asStateFlow()

    /** Set once quitting began, after which no window shows again. */
    private var quitting = false

    /** The reader window that started the action [action], or null when the library window owns what runs. */
    private val actionOrigin = MutableStateFlow<String?>(null)
    internal val actionWindow: StateFlow<String?> = actionOrigin.asStateFlow()

    /** The action [actionOrigin] started. */
    private var action: Job? = null

    /**
     * The reader window whose question the library asks now, or null when the library window presents
     * it. A window's action counts only while the library still runs it: an action admitted while the
     * window's own one was still ending belongs to the library window.
     */
    internal fun questionWindow(): String? = actionOrigin.value?.takeIf { action != null && currentAction() === action }

    internal fun libraryPresentsQuestions(): Boolean = questionWindow() == null

    /** Whether each window is minimized: the library window under [LIBRARY], and each open reader window under its id. */
    private val minimizedWindows = MutableStateFlow<Map<String, Boolean>>(mapOf(LIBRARY to false))

    /** Whether any window shows: the library window, or a reader window, neither hidden nor minimized. */
    internal val appShown: Flow<Boolean> = combine(libraryVisible, minimizedWindows) { library, minimized ->
        minimized.any { (id, down) -> !down && (id != LIBRARY || library) }
    }.distinctUntilChanged()

    /** How often each window was asked to come to the front, by its id. */
    internal val raised = mutableStateMapOf<String, Int>()
    private val ids = IdentityHashMap<ReaderHandle, String>()
    private var lastId = 0
    private val focusOrder = ArrayList<String>()

    private val nothingLeft = MutableStateFlow(false)

    /** Becomes true once, when the library is hidden and its last reader closed with nothing it started still running. */
    internal val allClosed: StateFlow<Boolean> = nothingLeft.asStateFlow()

    /**
     * The library window asked to close. While a reader is open it hides instead and this returns
     * false. With no reader open it stays as it is and this returns true, so the app quits.
     */
    fun closeLibrary(): Boolean {
        if (readers.value.isEmpty()) return true
        libraryVisible.value = false
        listed(readers.value)
        return false
    }

    /** Shows the library window and brings it to the front, unless quitting began. */
    fun showLibrary() {
        if (quitting) return
        libraryVisible.value = true
        raise(LIBRARY)
    }

    /** Quitting began, from the menu, the system or the last window closing, so no window shows or comes forward again. */
    fun beginQuit() {
        quitting = true
    }

    internal val quittingBegun: Boolean get() = quitting

    /** Something was dropped on the library window, which takes the keyboard back unless quitting began. */
    fun libraryTookDrop() = raise(LIBRARY)

    /**
     * The library lists [open] as its readers now. This one step decides what a closed reader window
     * leaves: what it started passes to the library window, which shows while that action runs, and
     * only then, with the library hidden and no reader open, is nothing left and the app quits.
     */
    internal fun listed(open: List<ReaderHandle>) {
        actionOrigin.value?.let { id -> if (open.none { ids[it] == id }) handOver(id) }
        if (quitting || libraryVisible.value || open.isNotEmpty()) return
        quitting = true
        nothingLeft.value = true
    }

    internal fun idOf(handle: ReaderHandle): String = ids.getOrPut(handle) { "reader:${++lastId}" }

    /** The id of [handle] while the library lists it as open, or null once it closed. */
    internal fun openIdOf(handle: ReaderHandle): String? = if (handle in readers.value) idOf(handle) else null

    /** Asks for the window [id] to come to the front, unless quitting began. */
    internal fun raise(id: String) {
        if (quitting) return
        raised[id] = (raised[id] ?: 0) + 1
    }

    /** The window [id] came to the front and took the keyboard. */
    internal fun focused(id: String) {
        focusOrder.remove(id)
        focusOrder.add(id)
        onForeground()
    }

    /** Whether the window [id] is minimized, now and whenever that changes. */
    internal fun minimizedNow(id: String): Flow<Boolean> = minimizedWindows.map { it[id] == true }.distinctUntilChanged()

    internal fun minimized(id: String, minimized: Boolean) {
        minimizedWindows.update { if (id == LIBRARY || id in it) it + (id to minimized) else it }
    }

    /** The library admitted [action] from the reader window [id], so its question and dialogs belong to that window. */
    internal fun started(id: String, action: Job) {
        this.action = action
        actionOrigin.value = id
        if (readers.value.none { ids[it] == id }) handOver(id)
    }

    /** [action] ended. Only the action a reader window owns now gives its question and dialogs back to the library window. */
    internal fun ended(action: Job) {
        if (this.action !== action) return
        this.action = null
        actionOrigin.value = null
    }

    /**
     * What the reader window [id] started passes to the library window, which shows again while it runs.
     * An action the library no longer runs as its current one shows nothing.
     */
    private fun handOver(id: String) {
        if (actionOrigin.value != id) return
        val running = action?.let { it.isActive && currentAction() === it } == true
        action = null
        actionOrigin.value = null
        if (running) showLibrary()
    }

    /**
     * The id of the window the library's chapter dialogs open over now. A reader the library no longer
     * lists has a window that is closing, so what it started passes to the library window at once.
     */
    internal fun chapterDialogOwnerId(): String {
        val id = actionOrigin.value ?: return LIBRARY
        if (readers.value.none { ids[it] == id }) {
            handOver(id)
            return LIBRARY
        }
        return if (questionWindow() == id) id else LIBRARY
    }

    private val frames = HashMap<String, Frame>()

    internal fun attach(id: String, frame: Frame) {
        frames[id] = frame
    }

    internal fun detach(id: String, frame: Frame) {
        frames.remove(id, frame)
    }

    /**
     * The window a file dialog for a chapter opens over: the reader window that started the running
     * action, or the library window. Asked when the dialog opens, on the window thread.
     */
    fun chapterDialogOwner(): Frame? = frames[chapterDialogOwnerId()] ?: libraryDialogOwner()

    /** The window every other file dialog opens over, such as one for a backup: the library window. */
    fun libraryDialogOwner(): Frame? = frames[LIBRARY]

    /** The window [id] opened for a reader. */
    internal fun opened(id: String) {
        minimizedWindows.update { it + (id to false) }
    }

    /**
     * The reader window [id] closed. When it was the window focused last, the window that opened it
     * comes back: the library while it shows, otherwise the reader focused before it. An action it
     * started passes to the library window, which shows again while the action runs.
     */
    internal fun closed(handle: ReaderHandle, id: String) {
        ids.remove(handle)
        raised.remove(id)
        minimizedWindows.update { it - id }
        handOver(id)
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

/** Whether any reader window is open, or opening, which [RenkanApp] counts as an open chapter in the library window. */
@Composable
fun DesktopWindows.readerWindowOpen(): Boolean = readers.collectAsState().value.isNotEmpty()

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
 * closes with its reader. A minimized window's reader keeps no decoded pixels until it is restored. Closing the window closes its reader as the library does, keeping only its
 * settled place, and Back also shows the library. A question the library asks during a rescan or
 * relink started from an open reader window shows in that window. Any other question belongs to the
 * library window, which shows again for it while hidden. [onQuit] runs once nothing is left open:
 * the library is hidden and the last reader closed with no action it started still running.
 */
@Composable
internal fun ReaderWindows(library: LocalLibrary, windows: DesktopWindows, onQuit: () -> Unit, frame: ReaderWindowFrame) {
    val readers by windows.readers.collectAsState()
    val state by library.state.collectAsState()
    val actionWindow by windows.actionWindow.collectAsState()
    // Read on every change of the library's question, so a question asked for an action admitted since goes to its own window.
    val asking = state.question?.let { actionWindow?.let { windows.questionWindow() } }
    val saved = rememberSaveableStateHolder()
    val quit by rememberUpdatedState(onQuit)
    val actions = rememberCoroutineScope()
    fun started(id: String, action: Job?) {
        if (action == null) return
        windows.started(id, action)
        actions.launch {
            action.join()
            windows.ended(action)
        }
    }
    LaunchedEffect(windows) {
        // A request that arrives after its reader closed has no window to bring forward.
        windows.focusRequests.collect { handle -> windows.openIdOf(handle)?.let(windows::raise) }
    }
    LaunchedEffect(windows) { windows.readers.collect(windows::listed) }
    LaunchedEffect(windows) {
        windows.allClosed.first { it }
        quit()
    }
    LaunchedEffect(library, windows) {
        combine(library.state.map { it.question != null }, windows.actionWindow, windows.libraryShown) { asked, _, shown ->
            asked && windows.questionWindow() == null && !shown
        }.distinctUntilChanged().collect { orphaned -> if (orphaned) windows.showLibrary() }
    }
    for (handle in readers) {
        key(handle) {
            val id = windows.idOf(handle)
            DisposableEffect(handle) {
                windows.opened(id)
                onDispose {
                    windows.closed(handle, id)
                    saved.removeState(id)
                }
            }
            val reader = handle.reader.collectAsState().value
            val unlisted = handle.unlisted.collectAsState().value
            val again = handle.downloadAgain.collectAsState().value
            if (reader != null) {
                // A minimized window shows nothing, so its reader gives back its pixels until the window is restored.
                LaunchedEffect(reader, id) { windows.minimizedNow(id).collect(reader::setHidden) }
                val rows = remember(state, unlisted) { state.copy(unlisted = unlisted) }
                val window = ReaderWindow(
                    id = id,
                    title = readerWindowTitle(rows.editionOf(reader.chapterId), reader),
                    onCloseRequest = handle::close,
                    onShowLibrary = windows::showLibrary,
                )
                saved.SaveableStateProvider(id) {
                    frame(window) {
                        ReaderWindowContent(reader, handle, rows, again, library, windows, asksQuestion = asking == id) { action ->
                            started(id, action)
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
    onStarted: (Job?) -> Unit,
) {
    val moves = rememberCoroutineScope()
    val chapter = reader.chapterId
    val question = rows.question?.takeIf { asksQuestion }
    val repair = again?.takeIf { it.chapterId == chapter }
    fun move(forward: Boolean) {
        moves.launch {
            val focused = handle.adjacent(chapter, forward)
            if (focused != null && focused !== handle) windows.openIdOf(focused)?.let(windows::raise)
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
                    onRescan = { onStarted(handle.rescan()) },
                    onRelink = { onStarted(handle.relink(chapter)) },
                    onCancel = library::cancel,
                    onPreviousChapter = rows.adjacentChapter(chapter, forward = false)?.let { { move(forward = false) } },
                    onNextChapter = rows.adjacentChapter(chapter, forward = true)?.let { { move(forward = true) } },
                    questionOpen = question != null,
                    fromSource = rows.editionOf(chapter)?.fromSource == true,
                    readsSources = rows.readsSources,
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

/**
 * The library's question in the library window, over whichever screen it shows, unless a reader window
 * that asked it presents it. The library window's own screens show no question.
 */
@Composable
internal fun LibraryWindowQuestion(library: LocalLibrary, windows: DesktopWindows) {
    val reader by windows.actionWindow.collectAsState()
    val question = library.state.collectAsState().value.question
    if (question != null && (reader == null || windows.libraryPresentsQuestions())) RenkanTheme(darkTheme = isSystemInDarkTheme()) { QuestionDialog(question) }
}
