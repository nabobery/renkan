package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.catalog.PackageFormat
import app.renkan.library.ChapterDownload
import app.renkan.library.DownloadAgainState
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryController
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryQuestion
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.ReaderHandle
import app.renkan.library.NotificationStatus
import app.renkan.library.SettingsController
import app.renkan.library.SetupController
import app.renkan.library.SetupState
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryTest
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import app.renkan.reader.VisiblePage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Paths
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReaderWindowsTest {

    private fun showing(number: Int) = ReaderView.Showing(
        pages = listOf(VisiblePage(number = number, top = -200f, height = 900f, tiles = emptyList(), failure = null)),
        notice = null,
    )

    /** A reader's place in the registry, which closing takes it out of as the library does. */
    private class FakeHandle(
        reader: ChapterReader,
        private val open: MutableStateFlow<List<ReaderHandle>>,
        private val act: (String) -> Job?,
    ) : ReaderHandle {
        override val reader = MutableStateFlow<ChapterReader?>(reader)
        override val unlisted = MutableStateFlow<LibraryEdition?>(null)
        override val downloadAgain = MutableStateFlow<DownloadAgainState?>(null)
        var closes = 0
            private set
        val moves = mutableListOf<Pair<ChapterId, Boolean>>()
        var neighbour: ReaderHandle? = null

        override suspend fun adjacent(from: ChapterId, forward: Boolean): ReaderHandle? {
            moves += from to forward
            return neighbour
        }

        override fun rescan() = act("rescan")
        override fun relink(chapterId: ChapterId) = act("relink ${chapterId.value}")
        override fun useNewPages(chapterId: ChapterId) = Unit
        override fun downloadAgain(chapterId: ChapterId) = Unit

        override fun close() {
            closes++
            reader.value = null
            open.update { it - this }
        }
    }

    private class Fixture {
        val rows = MutableStateFlow(LibraryState(loaded = true))
        val open = MutableStateFlow<List<ReaderHandle>>(emptyList())
        val focus = MutableSharedFlow<ReaderHandle>(extraBufferCapacity = 8)
        var foregrounds = 0
        /** The action the library runs now, as [LibraryController.runningAction] reports it. */
        var current: Job? = null
        val windows = DesktopWindows(open, focus, currentAction = { current }, onForeground = { foregrounds++ })
        val calls = mutableListOf<String>()
        var quits = 0
        val shown = mutableListOf<ReaderWindow>()
        /** Whether the library admits the next action a reader asks for, as it does while none runs. */
        var admits = true

        /** Each action the library admitted, which runs until it is completed. */
        val actions = mutableListOf<CompletableJob>()

        fun act(call: String): Job? {
            calls += call
            if (call.startsWith("relink")) onRelink()
            return if (admits) Job().also { actions += it; current = it } else null
        }

        /** Ends every admitted action, and the activity the library shows for it. */
        fun finish() {
            actions.forEach { it.complete() }
            rows.value = rows.value.copy(activity = null, question = null)
        }

        val library: LocalLibrary = object : LocalLibrary by unsupported() {
            override val state = rows
            override fun rescan() {
                act("rescan")
            }

            override fun relink(chapterId: ChapterId) {
                act("relink ${chapterId.value}")
            }

            override fun cancel() {
                calls += "cancel"
            }
        }

        var onRelink: () -> Unit = {}

        fun reader(title: String, chapter: String, view: ReaderView): Pair<FakeReader, FakeHandle> {
            val reader = FakeReader(title, view, ChapterId(chapter))
            val handle = FakeHandle(reader, open, ::act)
            open.update { it + handle }
            return reader to handle
        }

        fun window(handle: ReaderHandle): ReaderWindow = shown.last { it.id == windows.idOf(handle) }

        /** Each window as its own area, named by its title, in place of a native window. */
        val frame: ReaderWindowFrame = { window, content ->
            shown += window
            Box(Modifier.size(320.dp, 320.dp).testTag(window.id)) { content() }
        }
    }

    private fun inWindow(fixture: Fixture, handle: ReaderHandle): SemanticsMatcher = hasAnyAncestor(hasTestTag(fixture.windows.idOf(handle)))

    @Test
    fun desktopOffersOnlyTheNeighbourWithLocalPages() = runComposeUiTest {
        val f = Fixture()
        val standard = LibraryScreenTest().standard
        val chapters = standard.chapters.take(3).mapIndexed { index, chapter ->
            chapter.copy(download = if (index == 0) ChapterDownload.Partial else ChapterDownload.Complete)
        }
        val edition = standard.copy(sourceName = "Site", chapters = chapters)
        f.rows.value = LibraryState(loaded = true, editions = listOf(edition))
        val (_, handle) = f.reader("Ch. 42", "c2", showing(1))
        setContent { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) }
        onNode(hasContentDescription("Previous chapter")).assertDoesNotExist()
        onNode(hasContentDescription("Next chapter")).performClick()
        waitUntil(timeoutMillis = 5_000) { handle.moves.isNotEmpty() }
        assertEquals(listOf(ChapterId("c2") to true), handle.moves)
        f.rows.value = f.rows.value.copy(readsSources = true)
        onNode(hasContentDescription("Previous chapter") and hasClickAction()).assertExists()
    }

    @Test
    fun damagedDownloadKeepsRetryButDoesNotOfferSourceActionsOnDesktop() = runComposeUiTest {
        val f = Fixture()
        val problem = ReaderProblem("Page 1 is damaged.", setOf(ReaderAction.DownloadAgain, ReaderAction.Retry))
        val (reader, _) = f.reader("Ch. 1", "c1", showing(1).copy(problem = problem))
        setContent { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) }
        onNode(hasText("Download again")).assertDoesNotExist()
        onNode(hasText("Sources aren't available on this device.", substring = true)).assertExists()
        onNode(hasText("Retry")).assertExists()
        reader.view.value = showing(1).copy(problem = ReaderProblem("Changed", setOf(ReaderAction.UseNewPages)))
        onNode(hasText("Use new pages")).assertDoesNotExist()
        f.rows.value = f.rows.value.copy(readsSources = true)
        onNode(hasText("Use new pages")).assertExists()
    }

    @Test
    fun eachReaderWindowTakesOnlyItsOwnKeysScrollsDragsAndTaps() = runComposeUiTest {
        val f = Fixture()
        val (left, leftHandle) = f.reader("Ch. 1", "c1", showing(1))
        val (right, rightHandle) = f.reader("Ch. 2", "c2", showing(2).copy(mode = app.renkan.library.storage.ReadingMode.SinglePage, direction = app.renkan.library.storage.ReadingDirection.LeftToRight))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = { f.quits++ }, frame = f.frame) } }

        onNode(hasContentDescription("Page 1") and inWindow(f, leftHandle)).assertExists()
        onNode(hasContentDescription("Page 2") and inWindow(f, rightHandle)).assertExists()

        onNode(hasContentDescription("Page 1") and inWindow(f, leftHandle)).onParent().requestFocus()
        onRoot().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.PageDown)
            pressKey(Key.Spacebar)
        }
        waitForIdle()
        assertEquals(3, left.scrolls.size, "The focused window missed its keys: ${left.scrolls}")
        assertTrue(right.turns.isEmpty(), "Another window turned on keys it never had: ${right.turns}")

        onNode(hasContentDescription("Page 1") and inWindow(f, leftHandle)).performMouseInput { moveTo(center); scroll(3f) }
        onNode(hasContentDescription("Page 1") and inWindow(f, leftHandle)).performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(0f, -10f), 40) }
            up()
        }
        waitForIdle()
        assertTrue(left.scrolls.size > 3)
        assertTrue(right.turns.isEmpty())

        onNode(hasContentDescription("Page 2") and inWindow(f, rightHandle)).performTouchInput { click(Offset(width * 0.9f, height / 2f)) }
        onNode(hasContentDescription("Page 2") and inWindow(f, rightHandle)).performMouseInput { moveTo(center); scroll(1f) }
        waitForIdle()
        val leftScrolls = left.scrolls.size
        assertEquals(2, right.turns.size, "The tapped window missed its turns: ${right.turns}")
        onNode(hasContentDescription("Page 2") and inWindow(f, rightHandle)).onParent().requestFocus()
        onRoot().performKeyInput { pressKey(Key.PageDown) }
        waitForIdle()
        assertEquals(leftScrolls, left.scrolls.size, "A key pressed in one window moved another.")
        assertEquals(3, right.turns.size)
        assertEquals(0, f.quits)
    }

    @Test
    fun windowsAreTitledByTheTitleAndChapterAndFollowAMoveToTheNextChapter() = runComposeUiTest {
        val f = Fixture()
        val chapter = app.renkan.library.LibraryChapter(ChapterId("c1"), "Ch. 1", 1, 0, app.renkan.library.ChapterAvailability.Ready, revision = null)
        f.rows.value = LibraryState(loaded = true, editions = listOf(LibraryEdition(app.renkan.library.storage.EditionId("e"), "Blue Period", null, listOf(chapter))))
        val (_, handle) = f.reader("Ch. 1", "c1", showing(1))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        waitForIdle()
        assertEquals("Blue Period — Ch. 1", f.window(handle).title)
        handle.reader.value = FakeReader("Ch. 2", showing(1), ChapterId("c2"))
        waitForIdle()
        assertEquals("Ch. 2", f.window(handle).title)
    }

    @Test
    fun closingAWindowClosesItsReaderOnceAndBackShowsTheLibrary() = runComposeUiTest {
        val f = Fixture()
        val (_, first) = f.reader("Ch. 1", "c1", showing(1))
        val (_, second) = f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = { f.quits++ }, frame = f.frame) } }
        waitForIdle()
        assertTrue(f.windows.closeLibrary().not(), "The library window quit with readers open.")
        assertFalse(f.windows.libraryShown.value)

        f.window(first).onCloseRequest()
        waitForIdle()
        assertEquals(1, first.closes)
        onNode(hasContentDescription("Page 1")).assertDoesNotExist()
        assertFalse(f.windows.libraryShown.value, "Closing a reader window showed the hidden library.")

        onNode(hasContentDescription("Back to library") and inWindow(f, second)).performClick()
        waitForIdle()
        assertEquals(1, second.closes)
        assertTrue(f.windows.libraryShown.value, "Back did not return to the library.")
        assertEquals(0, f.quits)
        assertTrue(f.open.value.isEmpty())
    }

    @Test
    fun reopeningAnOpenChapterRaisesItsWindowAndANeighbourInAnotherWindowRaisesThatOne() = runComposeUiTest {
        val f = Fixture()
        val (_, left) = f.reader("Ch. 1", "c1", showing(1))
        val (_, right) = f.reader("Ch. 2", "c2", showing(2))
        val chapters = listOf("c1", "c2").map {
            app.renkan.library.LibraryChapter(ChapterId(it), it, 1, 0, app.renkan.library.ChapterAvailability.Ready, revision = app.renkan.library.storage.ManifestRevisionId("r$it"))
        }
        f.rows.value = LibraryState(loaded = true, editions = listOf(LibraryEdition(app.renkan.library.storage.EditionId("e"), "Series", null, chapters)))
        left.neighbour = right
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        waitForIdle()
        val rightId = f.windows.idOf(right)
        assertNull(f.windows.raised[rightId])
        f.focus.tryEmit(right)
        waitUntil(timeoutMillis = 5_000) { f.windows.raised[rightId] == 1 }

        onNode(hasContentDescription("Next chapter") and inWindow(f, left)).performClick()
        waitUntil(timeoutMillis = 5_000) { f.windows.raised[rightId] == 2 }
        assertEquals(listOf(ChapterId("c1") to true), left.moves)
        assertEquals(2, f.open.value.size, "Focusing a neighbour opened or closed a window.")
    }

    @Test
    fun closingTheFocusedReaderWindowReturnsFocusToTheLibraryOrTheReaderFocusedBefore() = runComposeUiTest {
        val f = Fixture()
        val (_, first) = f.reader("Ch. 1", "c1", showing(1))
        val (_, second) = f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        waitForIdle()
        val firstId = f.windows.idOf(first)
        f.windows.focused(DesktopWindows.LIBRARY)
        f.windows.focused(firstId)
        f.windows.focused(f.windows.idOf(second))
        second.close()
        waitForIdle()
        assertEquals(1, f.windows.raised[DesktopWindows.LIBRARY], "The library, which opened the reader, did not take focus back.")

        assertFalse(f.windows.closeLibrary())
        f.windows.focused(firstId)
        val (_, third) = f.reader("Ch. 3", "c3", showing(3))
        waitForIdle()
        f.windows.focused(f.windows.idOf(third))
        third.close()
        waitForIdle()
        assertEquals(1, f.windows.raised[firstId], "With the library hidden, the reader focused before did not take focus back.")

        // A window closed in the background leaves focus where it is.
        val (_, fourth) = f.reader("Ch. 4", "c4", showing(4))
        waitForIdle()
        f.windows.focused(firstId)
        fourth.close()
        waitForIdle()
        assertEquals(1, f.windows.raised[firstId])
    }

    @Test
    fun theLibraryWindowHidesWhileReadersAreOpenAndTheLastWindowQuitsOnce() = runComposeUiTest {
        val f = Fixture()
        var composed by mutableStateOf(true)
        setContent { if (composed) Column { ReaderWindows(f.library, f.windows, onQuit = { f.quits++ }, frame = f.frame) } }
        assertTrue(f.windows.closeLibrary(), "Closing the only window did not quit.")
        assertTrue(f.windows.libraryShown.value, "Quitting hid the library instead.")

        val (_, first) = f.reader("Ch. 1", "c1", showing(1))
        val (_, second) = f.reader("Ch. 2", "c2", showing(2))
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        assertFalse(f.windows.libraryShown.value)
        f.window(first).onShowLibrary()
        assertTrue(f.windows.libraryShown.value, "The reader window could not reopen the library.")
        assertEquals(1, f.windows.raised[DesktopWindows.LIBRARY])

        assertFalse(f.windows.closeLibrary())
        first.close()
        waitForIdle()
        assertEquals(0, f.quits, "Quit while a reader window was still open.")
        f.window(second).onCloseRequest()
        waitUntil(timeoutMillis = 5_000) { f.quits == 1 }
        f.reader("Ch. 3", "c3", showing(3)).second.close()
        waitForIdle()
        assertEquals(1, f.quits)
        composed = false
        waitForIdle()
    }

    @Test
    fun aQuestionShowsInTheReaderWindowThatAskedAndTakesItsKeysBeforeTheReader() = runComposeUiTest {
        val f = Fixture()
        val (asking, askingHandle) = f.reader("Ch. 1", "c1", showing(1).copy(problem = app.renkan.reader.ReaderProblem("Page 1 can't be read.", setOf(app.renkan.reader.ReaderAction.Relink))))
        val (other, otherHandle) = f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        assertFalse(f.windows.closeLibrary())

        onNode(hasText("Relink") and inWindow(f, askingHandle)).performClick()
        assertEquals(listOf("relink c1"), f.calls)
        val answers = mutableListOf<Boolean>()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.rows.value = f.rows.value.copy(question = LibraryQuestion("Use these pages?", "Some pages differ.", "Use", "Keep") { answers += it })
        waitForIdle()
        onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
        assertFalse(f.windows.libraryShown.value, "The question a reader asked opened the library instead.")

        onNode(hasText("Keep")).requestFocus().performKeyInput { pressKey(Key.DirectionDown) }
        onNode(hasText("Keep")).requestFocus().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertTrue(asking.scrolls.isEmpty(), "The reader behind the question moved: ${asking.scrolls}")
        assertTrue(other.scrolls.isEmpty())
        assertEquals(0, askingHandle.closes, "Escape closed the reader behind the question.")
        assertEquals(0, otherHandle.closes)
        assertEquals(listOf(false), answers, "Escape didn't answer the question in the window that asked.")
    }

    private fun relinking(number: Int) = showing(number).copy(problem = ReaderProblem("Page $number can't be read.", setOf(ReaderAction.Relink)))

    private fun Fixture.ask(answers: MutableList<Boolean> = mutableListOf()) {
        rows.value = rows.value.copy(question = LibraryQuestion("Use these pages?", "Some pages differ.", "Use", "Keep") { answers += it })
    }

    @Test
    fun closingTheReaderThatAskedBeforeItsQuestionCameHandsTheQuestionToTheLibrary() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        asking.close()
        waitForIdle()
        f.ask()
        waitUntil(timeoutMillis = 5_000) { f.windows.libraryShown.value }
        assertTrue(f.windows.libraryPresentsQuestions(), "No window presents the question of a closed reader.")
        onNode(hasText("Use these pages?")).assertDoesNotExist()
    }

    @Test
    fun closingTheReaderShowingAQuestionHandsItToTheLibrary() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.ask()
        waitForIdle()
        onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
        assertFalse(f.windows.libraryPresentsQuestions())
        asking.close()
        waitUntil(timeoutMillis = 5_000) { f.windows.libraryShown.value }
        assertTrue(f.windows.libraryPresentsQuestions())
        onNode(hasText("Use these pages?")).assertDoesNotExist()
    }

    @Test
    fun eachQuestionShowsInOneWindowWithTheLibraryHostBeside() = libraryTest { path ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = LibraryController(path, PackageFormat.Apk, PathDocuments(), noPicks, NoGrants, scope)
        try {
            withTimeout(10_000) { controller.state.first { it.loaded } }
            val f = Fixture()
            val library = object : LocalLibrary by controller {
                override val state = f.rows
                override fun relink(chapterId: ChapterId) = f.library.relink(chapterId)
            }
            runComposeUiTest {
                val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
                f.reader("Ch. 2", "c2", showing(2))
                setContent {
                    Column {
                        Box(Modifier.size(320.dp, 320.dp).testTag(DesktopWindows.LIBRARY)) {
                            RenkanApp(library, darkTheme = false, libraryQuestions = false)
                            LibraryWindowQuestion(library, f.windows)
                        }
                        ReaderWindows(library, f.windows, onQuit = {}, frame = f.frame)
                    }
                }
                onNode(hasText("Relink") and inWindow(f, asking)).performClick()
                f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
                waitForIdle()
                f.ask()
                waitForIdle()
                onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
                asking.close()
                waitForIdle()
                onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
                f.rows.value = LibraryState(loaded = true)
                waitForIdle()
                f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
                f.ask()
                waitForIdle()
                onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
            }
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    @Test
    fun chapterDialogsOpenOverTheWindowThatStartedTheActionWhateverIsFocusedMeanwhile() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        val (_, other) = f.reader("Ch. 2", "c2", showing(2))
        val lookup = CompletableDeferred<Unit>()
        val owner = CompletableDeferred<String>()
        var windowThread: CoroutineScope? = null
        // The dialog asks for its owner on the window thread once the gated lookup ends, as the picker does.
        f.onRelink = { checkNotNull(windowThread).launch { lookup.await(); owner.complete(f.windows.chapterDialogOwnerId()) } }
        setContent {
            windowThread = rememberCoroutineScope()
            Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) }
        }
        waitForIdle()
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId(), "A dialog nothing asked for opened over a reader.")
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.windows.focused(DesktopWindows.LIBRARY)
        f.windows.focused(f.windows.idOf(other))
        lookup.complete(Unit)
        waitUntil(timeoutMillis = 5_000) { owner.isCompleted }
        assertEquals(f.windows.idOf(asking), runBlocking { owner.await() }, "The picker followed focus instead of the window that asked.")

        f.finish()
        waitForIdle()
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId(), "The finished action kept its window for later dialogs.")
    }

    @Test
    fun aQuestionHandedToTheHiddenLibraryShowsOnceWhereverTheLibraryWindowIs() = libraryTest { path ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = LibraryController(path, PackageFormat.Apk, PathDocuments(), noPicks, NoGrants, scope)
        try {
            withTimeout(10_000) { controller.state.first { it.loaded } }
            val settings = SettingsController({ controller.openDatabase() }, scope)
            val f = Fixture()
            val library = object : LocalLibrary by controller {
                override val state = f.rows
            }
            runComposeUiTest {
                val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
                f.reader("Ch. 2", "c2", showing(2))
                setContent {
                    Column {
                        Box(Modifier.size(360.dp, 640.dp).testTag(DesktopWindows.LIBRARY)) {
                            RenkanApp(library, settings = settings, darkTheme = false, libraryQuestions = false)
                            LibraryWindowQuestion(library, f.windows)
                        }
                        ReaderWindows(library, f.windows, onQuit = {}, frame = f.frame)
                    }
                }
                onNode(hasText("More") and hasClickAction()).performClick()
                onNode(hasText("Settings") and hasClickAction()).performClick()
                onNode(hasContentDescription("Back")).assertExists()
                assertFalse(f.windows.closeLibrary())
                onNode(hasText("Relink") and inWindow(f, asking)).performClick()
                f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Relinking)
                waitForIdle()
                asking.close()
                waitForIdle()
                f.ask()
                waitUntil(timeoutMillis = 5_000) { f.windows.libraryShown.value }
                onNode(hasContentDescription("Back")).assertExists()
                onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
            }
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    @Test
    fun anActionTheLibraryRefusedLeavesTheRunningOneWithTheWindowThatStartedIt() = runComposeUiTest {
        val f = Fixture()
        val (_, first) = f.reader("Ch. 1", "c1", relinking(1))
        val (_, second) = f.reader("Ch. 2", "c2", relinking(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        waitForIdle()
        // The library never shows the first action running, so the second window still offers to relink when it is clicked.
        onNode(hasText("Relink") and inWindow(f, first)).performClick()
        f.admits = false
        onNode(hasText("Relink") and inWindow(f, second)).performClick()
        waitForIdle()
        assertEquals(listOf("relink c1", "relink c2"), f.calls)
        assertEquals(f.windows.idOf(first), f.windows.chapterDialogOwnerId(), "A refused action took the running one's window.")

        // The first action ends only once the second, which the library admitted after it, began.
        val ended = f.actions.single()
        f.admits = true
        onNode(hasText("Relink") and inWindow(f, second)).performClick()
        waitForIdle()
        assertEquals(f.windows.idOf(second), f.windows.chapterDialogOwnerId())
        ended.complete()
        waitForIdle()
        assertEquals(f.windows.idOf(second), f.windows.chapterDialogOwnerId(), "An earlier action's end cleared a later action's window.")
        f.finish()
        waitForIdle()
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId())
    }

    @Test
    fun aDialogAskedForWhileItsWindowClosesOpensOverTheLibraryShownAgain() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        waitForIdle()
        val (owner, shown) = runOnUiThread {
            // The library took the reader out, and its window isn't gone yet.
            f.open.update { it - asking }
            f.windows.chapterDialogOwnerId() to f.windows.libraryShown.value
        }
        assertEquals(DesktopWindows.LIBRARY, owner, "The dialog opened over a reader window that is closing.")
        assertTrue(shown, "The library the dialog falls back to stayed hidden.")
    }

    @Test
    fun aDialogWhoseWindowClosedOpensOverTheLibraryShownAgain() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        f.reader("Ch. 2", "c2", showing(2))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        asking.close()
        waitForIdle()
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId())
        assertTrue(f.windows.libraryShown.value, "The library a dialog falls back to stayed hidden.")
    }

    @Test
    fun aFocusRequestForAReaderThatClosedFirstIsIgnored() = runComposeUiTest {
        val f = Fixture()
        val (_, left) = f.reader("Ch. 1", "c1", showing(1).copy(pages = showing(1).pages))
        val (_, right) = f.reader("Ch. 2", "c2", showing(2))
        val chapters = listOf("c1", "c2").map {
            app.renkan.library.LibraryChapter(ChapterId(it), it, 1, 0, app.renkan.library.ChapterAvailability.Ready, revision = app.renkan.library.storage.ManifestRevisionId("r$it"))
        }
        f.rows.value = LibraryState(loaded = true, editions = listOf(LibraryEdition(app.renkan.library.storage.EditionId("e"), "Series", null, chapters)))
        left.neighbour = right
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        waitForIdle()
        right.close()
        waitForIdle()
        f.focus.tryEmit(right)
        waitForIdle()
        assertTrue(f.windows.raised.isEmpty(), "A closed reader got a window id back: ${f.windows.raised}")
        onNode(hasContentDescription("Next chapter") and inWindow(f, left)).performClick()
        waitForIdle()
        assertEquals(1, left.moves.size)
        assertTrue(f.windows.raised.isEmpty(), "A closed neighbour got a window id back: ${f.windows.raised}")
    }

    @Test
    fun anyShownWindowKeepsTheAppShownAndAnyWindowComingForwardCatchesUp() = runComposeUiTest {
        val f = Fixture()
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        val shown = mutableListOf<Boolean>()
        val watching = CoroutineScope(Dispatchers.Unconfined).launch { f.windows.appShown.collect { shown += it } }
        val (_, reader) = f.reader("Ch. 1", "c1", showing(1))
        waitForIdle()
        val id = f.windows.idOf(reader)
        assertFalse(f.windows.closeLibrary())
        assertEquals(true, shown.last(), "A shown reader window alone did not count as the app being shown.")
        f.windows.minimized(id, true)
        assertEquals(false, shown.last(), "A minimized reader alone still counted as shown.")
        f.windows.minimized(id, false)
        f.windows.showLibrary()
        f.windows.minimized(DesktopWindows.LIBRARY, true)
        assertEquals(true, shown.last())
        val before = f.foregrounds
        f.windows.focused(id)
        assertEquals(before + 1, f.foregrounds, "A reader window coming forward did not ask for the catch-up.")
        f.windows.focused(DesktopWindows.LIBRARY)
        assertEquals(before + 2, f.foregrounds)
        watching.cancel()
    }

    @Test
    fun aQuestionNoReaderAskedForReopensTheHiddenLibrary() = runComposeUiTest {
        val f = Fixture()
        f.reader("Ch. 1", "c1", showing(1))
        setContent { Column { ReaderWindows(f.library, f.windows, onQuit = {}, frame = f.frame) } }
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        assertFalse(f.windows.libraryShown.value)
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking, question = LibraryQuestion("Update?", "Changed.", "Update", "Keep") {})
        waitUntil(timeoutMillis = 5_000) { f.windows.libraryShown.value }
        onNode(hasText("Update?")).assertDoesNotExist()
    }

    /** The library window beside the reader windows, presenting the library's question whenever no reader window does. */
    private fun Fixture.withLibraryWindow(): @androidx.compose.runtime.Composable () -> Unit = {
        Column {
            Box(Modifier.size(320.dp, 320.dp).testTag(DesktopWindows.LIBRARY)) { LibraryWindowQuestion(library, windows) }
            ReaderWindows(library, windows, onQuit = { quits++ }, frame = frame)
        }
    }

    private fun rescanning(number: Int) = showing(number).copy(problem = ReaderProblem("Page $number changed.", setOf(ReaderAction.Rescan)))

    private fun lastReaderClosingDuringItsActionShowsTheLibrary(button: String, view: ReaderView) = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", view)
        setContent(f.withLibraryWindow())
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        onNode(hasText(button) and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.window(asking).onCloseRequest()
        waitForIdle()
        assertTrue(f.windows.libraryShown.value, "The library stayed hidden while the closed window's action ran.")
        assertEquals(0, f.quits, "The app quit while the closed window's action ran.")

        val answers = mutableListOf<Boolean>()
        f.ask(answers)
        waitForIdle()
        onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
        onNode(hasText("Use")).performClick()
        assertEquals(listOf(true), answers)
        f.finish()
        waitForIdle()
        assertTrue(f.actions.single().isCompleted)
        assertTrue(f.windows.libraryShown.value)
        assertEquals(0, f.quits, "The app quit once the action it waited for ended.")
    }

    @Test
    fun theLastReaderClosingDuringItsRescanShowsTheLibraryWithItsQuestion() =
        lastReaderClosingDuringItsActionShowsTheLibrary("Rescan", rescanning(1))

    @Test
    fun theLastReaderClosingDuringItsRelinkShowsTheLibraryWithItsQuestion() =
        lastReaderClosingDuringItsActionShowsTheLibrary("Relink", relinking(1))

    @Test
    fun theLastReaderClosingWithNothingRunningQuitsOnce() = runComposeUiTest {
        val f = Fixture()
        val (_, reader) = f.reader("Ch. 1", "c1", relinking(1))
        setContent(f.withLibraryWindow())
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        // The window's own action already ended.
        onNode(hasText("Relink") and inWindow(f, reader)).performClick()
        waitForIdle()
        f.finish()
        waitForIdle()
        f.window(reader).onCloseRequest()
        waitUntil(timeoutMillis = 5_000) { f.quits == 1 }
        waitForIdle()
        assertEquals(1, f.quits)
        assertFalse(f.windows.libraryShown.value, "Quitting showed the library.")
        f.windows.showLibrary()
        assertFalse(f.windows.libraryShown.value, "The library showed again after quitting began.")
    }

    @Test
    fun aReaderClosingDuringItsActionBesideAnotherHandsItToTheLibrary() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        val (_, other) = f.reader("Ch. 2", "c2", showing(2))
        setContent(f.withLibraryWindow())
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.window(asking).onCloseRequest()
        waitForIdle()
        assertTrue(f.windows.libraryShown.value)
        assertEquals(listOf(other), f.open.value)
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId())
        f.finish()
        waitForIdle()
        assertEquals(0, f.quits)
    }

    @Test
    fun quittingFromTheMenuDuringAnActionNeverShowsTheLibraryAgain() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        val (_, other) = f.reader("Ch. 2", "c2", showing(2))
        setContent(f.withLibraryWindow())
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.windows.beginQuit()
        // Closing the library closes its readers, the one whose action runs first, and cancels that action.
        asking.close()
        waitForIdle()
        f.ask()
        waitForIdle()
        other.close()
        waitForIdle()
        assertFalse(f.windows.libraryShown.value, "Quitting showed the library again.")
        f.finish()
        waitForIdle()
        assertFalse(f.windows.libraryShown.value)
        assertEquals(0, f.quits, "The last window closing asked to quit again after quitting began.")
    }

    @Test
    fun anActionEndingAsItsLastWindowClosesQuitsOnceWithoutShowingTheLibrary() = runComposeUiTest {
        for (endsFirst in listOf(true, false)) {
            val f = Fixture()
            val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
            var composed by mutableStateOf(true)
            setContent { if (composed) f.withLibraryWindow()() }
            waitForIdle()
            assertFalse(f.windows.closeLibrary())
            onNode(hasText("Relink") and inWindow(f, asking)).performClick()
            f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
            waitForIdle()
            runOnUiThread {
                if (endsFirst) f.finish()
                f.window(asking).onCloseRequest()
                if (!endsFirst) f.finish()
            }
            waitUntil(timeoutMillis = 5_000) { f.quits == 1 }
            waitForIdle()
            assertEquals(1, f.quits, "endsFirst=$endsFirst")
            assertFalse(f.windows.libraryShown.value, "The library showed for an action that had ended (endsFirst=$endsFirst).")
            composed = false
            waitForIdle()
        }
    }

    @Test
    fun aDropOnTheLibraryBringsItForwardOnlyUntilQuittingBegins() {
        val f = Fixture()
        f.windows.libraryTookDrop()
        assertEquals(1, f.windows.raised[DesktopWindows.LIBRARY], "A drop didn't give the library the keyboard back.")
        f.windows.beginQuit()
        f.windows.libraryTookDrop()
        assertEquals(1, f.windows.raised[DesktopWindows.LIBRARY], "A drop brought the library forward after quitting began.")
    }

    @Test
    fun closingTheFocusedReaderAfterQuittingBeganLeavesAMinimizedLibraryDown() = runComposeUiTest {
        val f = Fixture()
        val (_, reader) = f.reader("Ch. 1", "c1", showing(1))
        setContent(f.withLibraryWindow())
        waitForIdle()
        f.windows.minimized(DesktopWindows.LIBRARY, true)
        f.windows.focused(f.windows.idOf(reader))
        f.windows.beginQuit()
        reader.close()
        waitForIdle()
        assertNull(f.windows.raised[DesktopWindows.LIBRARY], "Closing a reader while quitting brought the library forward.")
        assertTrue(f.windows.raised.isEmpty(), "A window was raised after quitting began: ${f.windows.raised}")
    }

    @Test
    fun aReaderClosingAfterItsActionWasSupersededLeavesTheLibraryHidden() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        f.reader("Ch. 2", "c2", showing(2))
        setContent(f.withLibraryWindow())
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Relinking)
        waitForIdle()
        val readerAction = f.actions.single()
        // The library cleared the reader's activity before its job completed, and admitted a rescan of its own meanwhile.
        f.rows.value = LibraryState(loaded = true)
        f.library.rescan()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        waitForIdle()
        f.window(asking).onCloseRequest()
        waitForIdle()
        assertTrue(readerAction.isActive)
        assertFalse(f.windows.libraryShown.value, "A reader's superseded action showed the hidden library.")
        readerAction.complete()
        waitForIdle()
        assertFalse(f.windows.libraryShown.value)
        assertEquals(0, f.quits)
    }

    @Test
    fun anActionAdmittedAfterAReaderActionClearedItsActivityBelongsToTheLibrary() = runComposeUiTest {
        val f = Fixture()
        val (_, asking) = f.reader("Ch. 1", "c1", relinking(1))
        f.reader("Ch. 2", "c2", showing(2))
        setContent(f.withLibraryWindow())
        waitForIdle()
        assertFalse(f.windows.closeLibrary())
        onNode(hasText("Relink") and inWindow(f, asking)).performClick()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Relinking)
        waitForIdle()
        val readerAction = f.actions.single()
        // The barrier: the library cleared the reader's activity, and its job hasn't completed yet.
        f.rows.value = LibraryState(loaded = true)
        waitForIdle()
        assertTrue(readerAction.isActive)
        // The library window starts a rescan in that gap, and it asks a question.
        f.library.rescan()
        f.rows.value = LibraryState(loaded = true, activity = LibraryActivity.Checking)
        f.ask()
        waitForIdle()
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId(), "The library's rescan opened its dialogs over a reader window.")
        assertTrue(f.windows.libraryPresentsQuestions())
        onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
        waitUntil(timeoutMillis = 5_000) { f.windows.libraryShown.value }
        readerAction.complete()
        waitForIdle()
        assertEquals(DesktopWindows.LIBRARY, f.windows.chapterDialogOwnerId())
        onAllNodes(hasText("Use these pages?")).assertCountEquals(1)
    }

    @Test
    fun closingAWindowKeepsOnlyTheSettledPlaceOfARealReader() = windowedLibrary { library, windows, chapter ->
        var settled: app.renkan.library.storage.ReadingPosition? = null
        runComposeUiTest {
            val shown = mutableListOf<ReaderWindow>()
            setContent {
                Column {
                    ReaderWindows(library, windows, onQuit = {}) { window, content ->
                        shown += window
                        Box(Modifier.size(400.dp, 600.dp).testTag(window.id)) { content() }
                    }
                }
            }
            library.openChapter(chapter)
            waitUntil(timeoutMillis = 10_000) { library.readers.value.singleOrNull()?.reader?.value?.view?.value is ReaderView.Showing }
            val handle = library.readers.value.single()
            onNode(hasContentDescription("Page 1") and hasAnyAncestor(hasTestTag(windows.idOf(handle)))).performMouseInput { moveTo(center); scroll(4f) }
            waitUntil(timeoutMillis = 10_000) { runBlocking { library.openDatabase().read { it.readingProgress(chapter) }.position != null } }
            settled = runBlocking { library.openDatabase().read { it.readingProgress(chapter) }.position }
            assertNotNull(handle.reader.value).scrollBy(900f)
            shown.last { it.id == windows.idOf(handle) }.onCloseRequest()
            waitUntil(timeoutMillis = 10_000) { library.readers.value.isEmpty() }
        }
        assertEquals(settled, withTimeout(10_000) { progressAfterClosing(library, chapter) }.position, "The unsettled movement after the settled one was kept.")
    }

    @Test
    fun aWindowClosedBeforeAnyMovementSettledKeepsNothing() = windowedLibrary { library, windows, chapter ->
        runComposeUiTest {
            val shown = mutableListOf<ReaderWindow>()
            setContent { Column { ReaderWindows(library, windows, onQuit = {}) { window, content -> shown += window; Box(Modifier.size(400.dp, 600.dp)) { content() } } } }
            library.openChapter(chapter)
            waitUntil(timeoutMillis = 10_000) { library.readers.value.singleOrNull()?.reader?.value?.view?.value is ReaderView.Showing }
            val handle = library.readers.value.single()
            assertNotNull(handle.reader.value).scrollBy(900f)
            shown.last().onCloseRequest()
            waitUntil(timeoutMillis = 10_000) { library.readers.value.isEmpty() }
        }
        assertNull(withTimeout(10_000) { progressAfterClosing(library, chapter) }.position, "An unsettled close saved a place.")
    }

    @Test
    fun openingAnOpenChapterFromTheLibraryRaisesItsWindowInsteadOfOpeningAnother() = windowedLibrary { library, windows, chapter ->
        runComposeUiTest {
            setContent { Column { ReaderWindows(library, windows, onQuit = {}) { window, content -> Box(Modifier.size(400.dp, 600.dp).testTag(window.id)) { content() } } } }
            library.openChapter(chapter)
            waitUntil(timeoutMillis = 10_000) { library.readers.value.isNotEmpty() }
            val handle = library.readers.value.single()
            val id = windows.idOf(handle)
            waitUntil(timeoutMillis = 10_000) { windows.raised[id] == 1 }
            library.openChapter(chapter)
            waitUntil(timeoutMillis = 10_000) { windows.raised[id] == 2 }
            assertEquals(listOf(handle), library.readers.value)
            onAllNodes(hasTestTag(id)).fetchSemanticsNodes().let { assertEquals(1, it.size) }
        }
    }

    @Test
    fun minimizingAReaderWindowGivesBackItsPixelsUntilItIsRestored() = windowedLibrary { library, windows, chapter ->
        runComposeUiTest {
            setContent { ReaderWindows(library, windows, onQuit = {}) { window, content -> Box(Modifier.size(400.dp, 600.dp).testTag(window.id)) { content() } } }
            library.openChapter(chapter)
            waitUntil(timeoutMillis = 10_000) { library.readers.value.singleOrNull()?.reader?.value != null }
            val handle = library.readers.value.single()
            val reader = assertNotNull(handle.reader.value)
            val id = windows.idOf(handle)
            fun tiles() = (reader.view.value as? ReaderView.Showing)?.pages?.sumOf { it.tiles.size } ?: 0
            waitUntil(timeoutMillis = 10_000) { tiles() > 0 }
            windows.minimized(id, true)
            waitUntil(timeoutMillis = 10_000) { tiles() == 0 }
            windows.minimized(id, false)
            waitUntil(timeoutMillis = 10_000) { tiles() > 0 }
        }
    }

    @Test
    fun aReaderWindowKeepsTheWelcomeFromCoveringTheLibraryWindow() = windowedLibrary { library, windows, chapter ->
        val setup = SetupController(library::openDatabase, CoroutineScope(Dispatchers.Default))
        val notifications = SetupNotifications(
            setup, NotificationStatus.NotApplicable, permissionMissing = false,
            canRequest = { false }, launch = {}, onOpenNotificationSettings = {},
        )
        runComposeUiTest {
            setContent {
                Column {
                    CompositionLocalProvider(LocalSetupNotifications provides notifications) {
                        Box(Modifier.size(600.dp, 600.dp)) { RenkanApp(library, libraryQuestions = false, readerWindowOpen = windows.readerWindowOpen()) }
                    }
                    ReaderWindows(library, windows, onQuit = {}) { window, content -> Box(Modifier.size(400.dp, 600.dp).testTag(window.id)) { content() } }
                }
            }
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("Welcome to Renkan")).fetchSemanticsNodes().isNotEmpty() }
            library.openChapter(chapter)
            waitUntil(timeoutMillis = 10_000) { library.readers.value.isNotEmpty() }
            waitForIdle()
            onAllNodes(hasText("Welcome to Renkan")).assertCountEquals(0)
            assertNull(library.reader.value, "The chapter opened in the library window instead of its own.")
            assertEquals(SetupState.Bypassed, setup.state.value)
            library.readers.value.single().close()
            waitUntil(timeoutMillis = 10_000) { library.readers.value.isEmpty() }
            waitForIdle()
            onAllNodes(hasText("Welcome to Renkan")).assertCountEquals(0)
        }
        assertFalse(library.openDatabase().read { it.settings[DeviceSetting.SetupCompleted] }, "Setting the welcome aside for a reader window finished setup.")
    }

    private suspend fun progressAfterClosing(library: LibraryController, chapter: ChapterId) = run {
        library.close()
        val db = LibraryDatabase.open(library.databasePath, PackageFormat.Apk)
        try {
            db.read { it.readingProgress(chapter) }
        } finally {
            db.close()
        }
    }

    /** A library of one three-page chapter that opens each chapter in its own reader. */
    private fun windowedLibrary(block: suspend (LibraryController, DesktopWindows, ChapterId) -> Unit) = libraryTest { path ->
        val root = Paths.get(path).parent
        val pages = (1..3).map { TestZip.Entry("$it.png", RealImages.stripedPng(800, 1200, band = 1200, first = it), TestZip.DEFLATED) }
        val file = Files.write(root.resolve("Chapter.cbz"), TestZip.archive(pages))
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = PathDocuments.describe(file)
            override suspend fun pickFolder() = null
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val library = LibraryController(
            path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope,
            reading = PageReading(resources, DesktopPageImaging()), multipleReaders = true,
        )
        try {
            withTimeout(10_000) { library.state.first { it.loaded } }
            library.addFile()
            val chapter = withTimeout(10_000) { library.state.first { it.activity == null && it.editions.isNotEmpty() } }.editions.single().chapters.single().id
            block(library, DesktopWindows(library), chapter)
        } finally {
            library.close()
            scope.cancel()
        }
    }
}

private val noPicks = object : ChapterPicker {
    override suspend fun pickArchive() = null
    override suspend fun pickFolder() = null
}

/** A library that refuses every call a test does not expect. */
private fun unsupported(): LocalLibrary =
    Proxy.newProxyInstance(LocalLibrary::class.java.classLoader, arrayOf(LocalLibrary::class.java)) { _, method, _ ->
        throw UnsupportedOperationException(method.name)
    } as LocalLibrary
