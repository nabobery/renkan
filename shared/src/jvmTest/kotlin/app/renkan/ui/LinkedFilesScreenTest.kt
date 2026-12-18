package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * What the screens offer for a chapter of a title that came from a backup: the way to give it a file,
 * and reading it once it has one.
 */
@OptIn(ExperimentalTestApi::class)
class LinkedFilesScreenTest {

    /** A one-page CBZ named [title] beside the library at [path]. */
    private fun archive(path: String, title: String): Path {
        val file = Paths.get(path).resolveSibling("$title.cbz")
        Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, title), TestZip.DEFLATED))))
        return file
    }

    /** A CBZ of three pages, so a linked chapter has more than one screen to show. */
    private fun pages(path: String, title: String): Path {
        val file = Paths.get(path).resolveSibling("$title.cbz")
        val entries = (1..3).map { index -> TestZip.Entry("$index.png", png(800, 1200, "$title $index"), TestZip.DEFLATED) }
        Files.write(file, TestZip.archive(entries))
        return file
    }

    /** A title with two chapters that have no pages, in the library, and a title outside it. */
    private suspend fun seed(path: String): Pair<EditionId, EditionId> {
        val member = ImportFixture.title(
            "/member", added = true,
            chapters = listOf(ImportFixture.chapter("/m1"), ImportFixture.chapter("/m2")),
        ).copy(shownTitle = "Member title")
        val outside = ImportFixture.title(
            "/outside", added = false,
            chapters = listOf(ImportFixture.chapter("/o1")),
        ).copy(shownTitle = "Outside title")
        val counts = mapOf(
            ImportRecord.Title to 1, ImportRecord.Nonmember to 1, ImportRecord.Chapter to 3,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(
                    ImportFixture.attempt(),
                    ImportFixture.restore(listOf(member, outside), counts, categories = emptyList()),
                    ImportFixture.at,
                )
            }
        }
        return withLibrary(path) { db ->
            db.read { reader ->
                val editions = reader.series().flatMap { series -> reader.editions(series.id) }
                fun keyOf(id: EditionId) = reader.imports.title(id)?.facts?.seriesKey
                editions.single { keyOf(it.id) == "/member" }.id to editions.single { keyOf(it.id) == "/outside" }.id
            }
        }
    }

    private suspend fun withController(path: String, vararg archives: Path, block: suspend (LibraryController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answers = ArrayDeque(archives.toList())
        val picker = object : ChapterPicker {
            override suspend fun pickArchive(): LocalDocument =
                answers.removeFirstOrNull()?.let(PathDocuments::describe) ?: error("Unexpected file request")

            override suspend fun pickFolder(): LocalDocument = error("Unexpected folder request")
        }
        val staging = Files.createTempDirectory("renkan-linked-pages").toString()
        val library = LibraryController(
            path, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {},
            PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(staging, Long.MAX_VALUE)), DesktopPageImaging()),
        )
        try {
            block(library)
        } finally {
            library.close()
            scope.cancel()
            Paths.get(staging).toFile().deleteRecursively()
        }
    }

    private suspend fun LibraryController.listed(): LibraryState =
        withTimeout(10_000) { state.first { it.loaded && it.categoriesCurrent && it.activity == null } }

    @Test
    fun theLinkActionsShowOnlyForAnImportedChapterWithoutPagesInATitleWithoutASource() = libraryTest { path ->
        seed(path)
        val ordinary = archive(path, "Ordinary")
        val linked = pages(path, "Linked")
        withController(path, ordinary, linked) { library ->
            library.listed()
            // An ordinary edition, whose chapters are never linked chapter by chapter.
            library.addFile()
            val listed = library.listed()
            assertNotNull(listed.editions.firstOrNull { it.seriesTitle == "Ordinary" })

            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                // An ordinary chapter offers no link, however it is reached.
                onNodeWithContentDescription("More actions for Ordinary in Ordinary").performScrollTo().performClick()
                onAllNodesWithText("Link a file…").assertCountEquals(0)
                onNodeWithText("Bookmark").performClick()

                // A chapter of a title from a backup is linked from its own place.
                onNodeWithContentDescription("More actions for Name of /m1 in Member title").performScrollTo().performClick()
                onNodeWithText("Link a file…").performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.notice == "Linked 1 chapter." }
                waitUntil(timeoutMillis = 10_000) {
                    library.state.value.editions.single { it.seriesTitle == "Member title" }.chapters.first().revision != null
                }

                // The chapter now has pages, so it is read rather than linked, and the other one still links.
                onNodeWithContentDescription("More actions for Name of /m1 in Member title").performScrollTo().performClick()
                onAllNodesWithText("Link a file…").assertCountEquals(0)
                onAllNodesWithText("Link a folder…").assertCountEquals(0)
                onNodeWithText("Bookmark").performClick()
                onNodeWithContentDescription("More actions for Name of /m2 in Member title").performScrollTo().performClick()
                onNodeWithText("Link a file…").assertIsDisplayed()
            }
        }
    }

    @Test
    fun aLinkedChapterOfATitleOutsideTheLibraryOpensFromTheOutsideWindow() = libraryTest { path ->
        val (_, outsideId) = seed(path)
        val file = archive(path, "Outside chapter")
        withController(path, file) { library ->
            val listed = library.listed()
            val outside = assertNotNull(library.outsideDetails(outsideId, hiddenCategory = null, page = 0))
            val chapter = outside.chapters.rows.single()
            library.linkFile(chapter, hiddenCategory = null, listed.listingVersion, Agreement())
            withTimeout(10_000) { library.state.first { it.notice == "Linked 1 chapter." } }
            assertEquals(1, assertNotNull(library.outsideDetails(outsideId, null, 0)).chapters.rows.single().pageCount)

            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Outside the library (1 visible, 0 hidden)").performScrollTo().performClick()
                val title = hasText("Outside title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(title).fetchSemanticsNodes().size == 1 }
                onNodeWithText("Outside title").performClick()
                val row = hasText("Name of /o1") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }

                onNodeWithText("Name of /o1").performClick()

                // The linked chapter opens where it shows, from the window that listed it.
                waitUntil(timeoutMillis = 10_000) { library.reader.value?.chapterId == chapter.id }
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasContentDescription("Back to library")).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithContentDescription("Back to library").assertIsDisplayed()
            }
        }
    }
}
