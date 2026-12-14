package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.ChapterAvailability
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryQuestion
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.reader.ChapterReader
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import app.renkan.reader.ReaderView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class LibraryScreenTest {

    private class FakeLibrary(state: LibraryState) : LocalLibrary {
        override val state = MutableStateFlow(state)
        val calls = mutableListOf<String>()

        override fun addFile() {
            calls += "addFile"
        }

        override fun addFolder() {
            calls += "addFolder"
        }

        override fun rescan() {
            calls += "rescan"
        }

        override fun relink(chapterId: ChapterId) {
            calls += "relink ${chapterId.value}"
        }

        override fun cancel() {
            calls += "cancel"
        }

        override val reader = MutableStateFlow<ChapterReader?>(null)

        override fun openChapter(chapterId: ChapterId) {
            calls += "open ${chapterId.value}"
            reader.value = FakeReader(state.value.editions.flatMap { it.chapters }.single { it.id == chapterId }.title, chapterId = chapterId)
        }

        override fun closeChapter() {
            calls += "close"
            reader.value = null
        }
    }

    private val standard = LibraryEdition(
        id = EditionId("e1"),
        seriesTitle = "Standard",
        editionName = null,
        chapters = listOf(
            LibraryChapter(ChapterId("c1"), "Ch. 41", pageCount = 3, failedPages = 0, ChapterAvailability.Ready),
            LibraryChapter(ChapterId("c2"), "Ch. 42", pageCount = 14, failedPages = 2, ChapterAvailability.Unchecked),
            LibraryChapter(ChapterId("c3"), "Ch. 43", pageCount = 3, failedPages = 0, ChapterAvailability.Unavailable),
            LibraryChapter(ChapterId("c4"), "Ch. 44", pageCount = 1, failedPages = 0, ChapterAvailability.Changed),
        ),
    )

    @Test
    fun emptyLibraryShowsHeadingWithoutActionsInLightAndDarkThemes() {
        for (darkTheme in listOf(false, true)) {
            runComposeUiTest {
                setContent { RenkanApp(darkTheme = darkTheme) }

                onNode(isHeading() and hasText("Your library is empty")).assertIsDisplayed()
                onAllNodesWithText("Library").assertCountEquals(1)
                onAllNodes(hasClickAction()).assertCountEquals(0)
            }
        }
    }

    @Test
    fun emptyLibraryOffersAFileAndAFolderInLightAndDarkThemes() {
        for (darkTheme in listOf(false, true)) {
            val library = FakeLibrary(LibraryState(loaded = true))
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = darkTheme) }

                onNode(isHeading() and hasText("Your library is empty")).assertIsDisplayed()
                onNodeWithText("Add CBZ file").performClick()
                onNodeWithText("Add folder").performClick()
                onAllNodes(hasClickAction()).assertCountEquals(2)
            }
            assertEquals(listOf("addFile", "addFolder"), library.calls)
        }
    }

    @Test
    fun libraryListsChaptersWithTheirStateAndRelinkForUnavailableOnes() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), notice = "Added 4 chapters."))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNode(isHeading() and hasText("Standard")).assertIsDisplayed()
            onNodeWithText("3 pages").assertIsDisplayed()
            onNodeWithText("14 pages · 2 can't be shown").assertIsDisplayed()
            onNodeWithText("Can't open the file").assertIsDisplayed()
            onNodeWithText("Pages changed. Rescan to update.").assertIsDisplayed()
            onNodeWithText("Added 4 chapters.").assertIsDisplayed()
            onNodeWithContentDescription("Relink Ch. 43").performClick()
            onNodeWithContentDescription("Relink Ch. 44").performClick()
            onNodeWithText("Rescan").performClick()
            onNodeWithText("Add CBZ file").performClick()
            onNodeWithText("Add folder").performClick()
        }
        assertEquals(listOf("relink c3", "relink c4", "rescan", "addFile", "addFolder"), library.calls)
    }

    @Test
    fun runningActionCanBeCancelledAndBlocksOtherActions() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), activity = LibraryActivity.Checking))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = true) }

            onNodeWithText("Checking files…").assertIsDisplayed()
            onNodeWithText("Add CBZ file").assertIsNotEnabled()
            onNodeWithText("Add folder").assertIsNotEnabled()
            onNodeWithText("Rescan").assertIsNotEnabled()
            onNodeWithContentDescription("Relink Ch. 43").assertIsNotEnabled()
            onNodeWithText("Cancel").performClick()
        }
        assertEquals(listOf("cancel"), library.calls)
    }

    @Test
    fun questionIsAnsweredFromADialog() {
        val answers = mutableListOf<Boolean>()
        val question = LibraryQuestion("Use these pages?", "They don't match.", "Use new pages", "Cancel") { answers += it }
        val library = FakeLibrary(
            LibraryState(loaded = true, editions = listOf(standard), activity = LibraryActivity.Relinking, question = question),
        )
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Use these pages?").assertIsDisplayed()
            onNodeWithText("They don't match.").assertIsDisplayed()
            onNodeWithText("Use new pages").performClick()
        }
        assertEquals(listOf(true), answers)
    }

    @Test
    fun chapterOpenFromTheLibraryOffersItsRelinkAndRescanAndAsksTheLibrarysQuestionAboveIt() {
        val answers = mutableListOf<Boolean>()
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Ch. 43").performClick()
            val reader = library.reader.value as FakeReader
            reader.view.value = ReaderView.Showing(
                pages = emptyList(),
                notice = null,
                problem = ReaderProblem("Page 2: Renkan couldn't read this page.", setOf(ReaderAction.Retry, ReaderAction.Relink, ReaderAction.Rescan)),
            )
            waitForIdle()

            onNodeWithText("Rescan").performClick()
            onNodeWithText("Relink").performClick()
            library.state.value = library.state.value.copy(
                activity = LibraryActivity.Relinking,
                question = LibraryQuestion("Use these pages?", "They don't match.", "Use new pages", "Keep current") { answers += it },
            )
            waitForIdle()

            onNodeWithText("Relinking…").assertIsDisplayed()
            onNodeWithText("Use these pages?").assertIsDisplayed()
            onNodeWithText("Use new pages").performClick()
        }
        assertEquals(listOf("open c3", "rescan", "relink c3"), library.calls)
        assertEquals(listOf(true), answers)
    }

    @Test
    fun chapterReadToItsEndSaysSo() {
        val edition = standard.copy(chapters = listOf(standard.chapters.first().copy(read = true)))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(edition)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("3 pages · Read").assertIsDisplayed()
        }
    }

    @Test
    fun libraryThatCannotBeOpenedOffersNoAction() {
        val library = FakeLibrary(LibraryState(loaded = true, writable = false, notice = "Renkan can't open the library on this device."))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Renkan can't open the library on this device.").assertIsDisplayed()
            onNodeWithText("Add CBZ file").assertIsNotEnabled()
            onNodeWithText("Add folder").assertIsNotEnabled()
        }
    }

    @Test
    fun chapterThatCouldNotBeFullyCheckedSaysSo() {
        val edition = standard.copy(
            chapters = listOf(LibraryChapter(ChapterId("c5"), "Ch. 45", pageCount = 3, failedPages = 1, ChapterAvailability.Unverified)),
        )
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(edition)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("3 pages · 1 can't be shown · Not fully checked").assertIsDisplayed()
            onAllNodesWithText("Relink").assertCountEquals(0)
        }
    }

    @Test
    fun nothingIsShownBeforeTheLibraryIsRead() {
        runComposeUiTest {
            setContent { RenkanApp(library = FakeLibrary(LibraryState()), darkTheme = false) }

            onAllNodesWithText("Your library is empty").assertCountEquals(0)
            onAllNodes(hasClickAction()).assertCountEquals(0)
        }
    }

    @Test
    fun choosingAChapterOpensItAndBackReturnsToTheLibrary() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), activity = LibraryActivity.Checking))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Ch. 42").performClick()
            onNodeWithText("Ch. 42").assertIsDisplayed()
            onAllNodesWithText("Rescan").assertCountEquals(0)
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("Rescan").assertIsDisplayed()
            onNodeWithText("Ch. 43").performClick()
            onNodeWithContentDescription("Back to library").assertIsDisplayed()
        }
        assertEquals(listOf("open c2", "close", "open c3"), library.calls)
    }
}
