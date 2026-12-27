package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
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
import androidx.compose.ui.unit.dp
import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import app.renkan.library.ChapterAvailability
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ImportedOrigin
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    /**
     * A title outside the library and, unless [member] is false, one in the library. With [hidden] the
     * title in the library sits in a hidden category, so it shows only once that is revealed.
     */
    private suspend fun seed(path: String, member: Boolean = true, hidden: Boolean = false): Pair<EditionId, EditionId> {
        val titles = buildList {
            if (member) {
                add(
                    ImportFixture.title(
                        "/member", added = true, mustStayHidden = hidden, categories = if (hidden) setOf(1) else emptySet(),
                        chapters = listOf(ImportFixture.chapter("/m1"), ImportFixture.chapter("/m2")),
                    ).copy(shownTitle = "Member title"),
                )
            }
            add(
                ImportFixture.title(
                    "/outside", added = false,
                    chapters = listOf(ImportFixture.chapter("/o1")),
                ).copy(shownTitle = "Outside title"),
            )
        }
        val counts = buildMap {
            if (member) put(ImportRecord.Title, 1)
            put(ImportRecord.Nonmember, 1)
            put(ImportRecord.Chapter, if (member) 3 else 1)
            if (hidden) {
                put(ImportRecord.Category, 2)
                put(ImportRecord.Assignment, 1)
            }
        }.mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val categories = if (hidden) listOf(ImportFixture.open, ImportFixture.hidden) else emptyList()
        withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(
                    ImportFixture.attempt(),
                    ImportFixture.restore(titles, counts, categories),
                    ImportFixture.at,
                )
            }
        }
        return withLibrary(path) { db ->
            db.read { reader ->
                val editions = reader.series().flatMap { series -> reader.editions(series.id) }
                fun keyOf(id: EditionId) = reader.imports.title(id)?.facts?.seriesKey
                (editions.singleOrNull { keyOf(it.id) == "/member" }?.id ?: EditionId("")) to
                    editions.single { keyOf(it.id) == "/outside" }.id
            }
        }
    }

    private suspend fun withController(
        path: String,
        vararg archives: Path,
        documents: LocalDocuments = PathDocuments(),
        pick: suspend (Path) -> LocalDocument = { PathDocuments.describe(it) },
        block: suspend (LibraryController) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answers = ArrayDeque(archives.toList())
        val picker = object : ChapterPicker {
            // A pick with no answer left is the person closing the picker without choosing.
            override suspend fun pickArchive(): LocalDocument? {
                val answer = answers.removeFirstOrNull() ?: return null
                return pick(answer)
            }

            override suspend fun pickFolder(): LocalDocument? = null
        }
        val staging = Files.createTempDirectory("renkan-linked-pages")
        val library = LibraryController(
            path, PackageFormat.Apk, documents, picker, NoGrants, scope, LocalChapterIndexer(), {},
            PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(staging, Long.MAX_VALUE)), DesktopPageImaging()),
        )
        try {
            block(library)
        } finally {
            library.close()
            scope.cancel()
            staging.toFile().deleteRecursively()
        }
    }

    /** Reads through [PathDocuments], but each index waits at [gate] after signalling [entered]. */
    private class GatedDocuments(private val delegate: LocalDocuments = PathDocuments()) : LocalDocuments by delegate {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
            entered.complete(Unit)
            gate.await()
            return delegate.index(document, indexer)
        }
    }

    /**
     * The library as the screen uses it, keeping every agreement it is asked to link under. It runs no
     * link, so the agreements the screen handed out can be compared without an action changing the
     * listing afterwards and beginning another one.
     */
    private class RecordingLibrary(private val library: LocalLibrary) : LocalLibrary by library {
        val agreements = mutableListOf<Agreement>()

        override fun linkFile(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
            agreements += agreement
        }
    }

    /**
     * Waits until the bookmark on the first chapter of [seriesTitle] is in the listing the screen shows. A chapter
     * menu keeps the listing it was opened under, so a menu opened before that listing arrives refuses its link as stale.
     */
    private fun ComposeUiTest.awaitBookmarked(library: LibraryController, seriesTitle: String) {
        awaitDescribing(library) { state ->
            state.activity == null && state.editions.single { it.seriesTitle == seriesTitle }.chapters.first().bookmarked
        }
        waitForIdle()
    }

    /** Waits as [ComposeUiTest.waitUntil] does, and on a timeout fails with what the library shows then. */
    private fun ComposeUiTest.awaitDescribing(library: LibraryController, condition: (LibraryState) -> Boolean) {
        try {
            waitUntil(timeoutMillis = 10_000) { condition(library.state.value) }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Timed out; ${library.state.value.described()}", timeout)
        }
    }

    private fun LibraryState.described(): String =
        "notice=$notice activity=$activity listingVersion=$listingVersion canStartAction=$canStartAction " +
            "savingEditionChange=$savingEditionChange savingImport=$savingImport " +
            editions.joinToString { edition ->
                "${edition.seriesTitle}: " + edition.chapters.joinToString { "${it.title} revision=${it.revision} ${it.availability} bookmarked=${it.bookmarked}" }
            }

    private suspend fun LibraryController.listed(): LibraryState =
        withTimeout(10_000) { state.first { it.loaded && it.categoriesCurrent && it.activity == null } }

    @Test
    fun anOpenChapterMenuKeepsTheListingItOpenedUnder() = libraryTest { path ->
        seed(path)
        val file = archive(path, "Linked")
        withController(path, file) { library ->
            val listed = library.listed()
            val chapter = listed.editions.single().chapters.first()
            val link = mutableStateOf(ChapterLink(null, listed.listingVersion, Agreement()))
            runComposeUiTest {
                setContent {
                    RenkanTheme(darkTheme = false) {
                        Chapter(chapter, "Member title", false, true, true, library, link.value)
                    }
                }
                onNodeWithContentDescription("More actions for ${chapter.title} in Member title").performClick()
                runOnIdle { library.retryListing() }
                waitUntil(timeoutMillis = 10_000) { library.state.value.listingVersion > listed.listingVersion }
                runOnIdle { link.value = ChapterLink(null, library.state.value.listingVersion, Agreement()) }
                waitForIdle()
                onNodeWithText("Link a file…").performClick()
                waitUntil(timeoutMillis = 10_000) { library.state.value.activity == null && library.state.value.notice != null }
                assertEquals("The library changed, so the chapter wasn't linked. Try again.", library.state.value.notice)
            }
            assertTrue(withLibrary(path) { db -> db.read { it.manifestRevisions(chapter.id) }.isEmpty() })
        }
    }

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
                onNodeWithText("Ordinary").performClick()
                // An ordinary chapter offers no link, however it is reached.
                onNodeWithContentDescription("More actions for Ordinary in Ordinary").performScrollTo().performClick()
                onAllNodesWithText("Link a file…").assertCountEquals(0)
                onNodeWithText("Bookmark").performClick()
                awaitBookmarked(library, "Ordinary")

                onNodeWithText("Back to editions").performClick()
                onNodeWithText("Member title").performClick()
                // A chapter of a title from a backup is linked from its own place.
                onNodeWithContentDescription("More actions for Name of /m1 in Member title").performScrollTo().performClick()
                onNodeWithText("Link a file…").performClick()
                awaitDescribing(library) { it.activity == null && it.notice != null }
                assertEquals("Linked 1 chapter.", library.state.value.notice, library.state.value.described())
                awaitDescribing(library) { state ->
                    state.editions.single { it.seriesTitle == "Member title" }.chapters.first().revision != null
                }

                // The chapter now has pages, so it is read rather than linked, and the other one still links.
                onNodeWithContentDescription("More actions for Name of /m1 in Member title").performScrollTo().performClick()
                onAllNodesWithText("Link a file…").assertCountEquals(0)
                onAllNodesWithText("Link a folder…").assertCountEquals(0)
                onNodeWithText("Bookmark").performClick()
                awaitBookmarked(library, "Member title")
                onNodeWithContentDescription("More actions for Name of /m2 in Member title").performScrollTo().performClick()
                onNodeWithText("Link a file…").assertIsDisplayed()
            }
        }
    }

    @Test
    fun aTitleFromABackupLinkedToASourceOffersNoFileLink() = libraryTest { path ->
        val titles = listOf(
            SourceLinkFixture.title(
                shown = "Sourced title",
                chapters = listOf(SourceLinkFixture.chapter(SourceLinkFixture.book("B1")), SourceLinkFixture.chapter(SourceLinkFixture.book("B2"))),
            ),
            SourceLinkFixture.title(seriesKey = "/plain", shown = "Plain title", chapters = listOf(SourceLinkFixture.chapter("/p1"))),
        )
        val sourced = SourceLinkFixture.restore(path, titles).getValue(SourceLinkFixture.series)
        val source = SourceLinkFixture.addSources(path)[0]
        val ticket = SourceLinkFixture.ticket(path, source)
        withLibrary(path) { db ->
            db.write { writer ->
                // The source lists one of the two chapters, so the other is known only from the backup.
                val listing = SourceLinkFixture.listing(listOf(SourceLinkFixture.book("B1")))
                writer.remote.linkImportedEdition(with(SourceLinkFixture) { writer.linkWrite(ticket, sourced, ImportFixture.collection, listing) })
            }
        }
        withController(path) { library ->
            val listed = library.listed()
            val linked = listed.editions.single { it.id == sourced }
            assertTrue(linked.fromSource)
            assertEquals(2, linked.chapters.count { it.revision == null })
            val plain = listed.editions.single { it.seriesTitle == "Plain title" }

            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText(linked.seriesTitle).performClick()
                // A title that follows a source gets its pages from there, chapter by chapter, never from a file.
                for (chapter in linked.chapters) {
                    onNodeWithContentDescription("More actions for ${chapter.title} in ${linked.seriesTitle}").performScrollTo().performClick()
                    onAllNodesWithText("Link a file…").assertCountEquals(0)
                    onAllNodesWithText("Link a folder…").assertCountEquals(0)
                    onNodeWithText("Bookmark").performClick()
                    awaitDescribing(library) { state -> state.activity == null && state.editions.single { it.id == sourced }.chapters.single { it.id == chapter.id }.bookmarked }
                    waitForIdle()
                }

                onNodeWithText("Back to editions").performClick()
                onNodeWithText("Plain title").performClick()
                // A title from the same backup without a source still links a file.
                val chapter = plain.chapters.single()
                onNodeWithContentDescription("More actions for ${chapter.title} in Plain title").performScrollTo().performClick()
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

    @Test
    fun rescanShowsOnceAChapterInTheLibraryHasALinkedFile() = libraryTest { path ->
        seed(path)
        val linked = archive(path, "Linked")
        withController(path, linked) { library ->
            val listed = library.listed()
            library.linkFile(listed.editions.single().chapters.first(), null, listed.listingVersion, Agreement())
            withTimeout(10_000) { library.state.first { it.notice == "Linked 1 chapter." } }

            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Rescan").performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Test
    fun rescanShowsWhenOnlyATitleOutsideTheLibraryHasALinkedFile() = libraryTest { path ->
        val (_, outsideId) = seed(path, member = false)
        val linked = archive(path, "Chapter 1")
        withController(path, linked) { library ->
            val listed = library.listed()
            val chapter = assertNotNull(library.outsideDetails(outsideId, hiddenCategory = null, page = 0)).chapters.rows.single()
            library.linkFile(chapter, null, listed.listingVersion, Agreement())
            withTimeout(10_000) { library.state.first { it.notice == "Linked 1 chapter." } }
            assertTrue(library.state.value.editions.isEmpty())

            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Rescan").performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Test
    fun aLinkedChapterOutsideTheLibraryOpensFromRecentlyRead() = libraryTest { path ->
        val (_, outsideId) = seed(path, member = false)
        val linked = archive(path, "Chapter 1")
        withController(path, linked) { library ->
            val listed = library.listed()
            val chapter = assertNotNull(library.outsideDetails(outsideId, hiddenCategory = null, page = 0)).chapters.rows.single()
            library.linkFile(chapter, null, listed.listingVersion, Agreement())
            withTimeout(10_000) { library.state.first { it.notice == "Linked 1 chapter." } }
            rawExecute(path, "INSERT INTO reading_history (chapter_id, read_at) VALUES ('${chapter.id.value}', 1700000000000)")
            library.retryListing()
            withTimeout(10_000) { library.state.first { it.history.isNotEmpty() } }

            runComposeUiTest {
                setContent { Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }
                onAllNodesWithText("Not connected", substring = true).assertCountEquals(0)
                // History names the chapter as the library lists it, not after the file it was linked to.
                onAllNodesWithText("Chapter 1", substring = true).assertCountEquals(0)
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasText(chapter.title) and hasClickAction()).fetchSemanticsNodes().size == 1
                }

                onNode(hasText(chapter.title) and hasClickAction()).performClick()

                waitUntil(timeoutMillis = 10_000) { library.reader.value?.chapterId == chapter.id }
            }
        }
    }

    @Test
    fun restoringALinkedImportKeepsItsChapterIdsAndFileGrant() = libraryTest { path ->
        val (edition, _) = seed(path)
        val file = archive(path, "Linked")
        withController(path, file, pick = { PathDocuments.describe(it).copy(grant = "original") }) { library ->
            val listed = library.listed()
            val chapters = listed.editions.single().chapters
            library.linkFile(chapters.first(), null, listed.listingVersion, Agreement())
            withTimeout(10_000) { library.state.first { it.activity == null && it.notice == "Linked 1 chapter." } }
            val before = withLibrary(path) { db -> db.read { it.localFileBindings().single() } }
            assertEquals("original", before.grantReference)
            assertEquals(chapters.first().id, before.chapterId)
            library.removeEdition(edition)
            withTimeout(10_000) { library.state.first { it.removed.singleOrNull()?.id == edition } }
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Removed (1)").performClick()
                onNodeWithText("Imported titles have no pages here.", substring = true).assertDoesNotExist()
                onNodeWithContentDescription("Restore Member title").performClick()
                awaitDescribing(library) { it.editions.singleOrNull()?.id == edition && it.removed.isEmpty() }
            }
            assertEquals(chapters.map { it.id }, library.state.value.editions.single().chapters.map { it.id })
            assertEquals(before, withLibrary(path) { db -> db.read { it.localFileBindings().single() } })
            assertTrue(Files.isRegularFile(file))
        }
    }

    @Test
    fun returningToTheOutsideListEndsTheFilePickForThePreviousTitle() = libraryTest { path ->
        val (_, outsideId) = seed(path, member = false)
        val picking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withController(path, archive(path, "Late"), pick = { file ->
            val document = PathDocuments.describe(file)
            picking.complete(Unit)
            release.await()
            document
        }) { library ->
            library.listed()
            val chapter = assertNotNull(library.outsideDetails(outsideId, null, 0)).chapters.rows.single()
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Outside the library (1 visible, 0 hidden)").performScrollTo().performClick()
                val row = hasText("Outside title") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                onNode(row).performClick()
                val menu = hasContentDescription("More actions for Name of /o1 in Outside title")
                waitUntil(timeoutMillis = 10_000) { onAllNodes(menu).fetchSemanticsNodes().size == 1 }
                onNode(menu).performScrollTo().performClick()
                onNodeWithText("Link a file…").performClick()
                try {
                    waitUntil(timeoutMillis = 10_000) { picking.isCompleted }
                    onNodeWithText("Back").performClick()
                    waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
                } finally {
                    release.complete(Unit)
                }
                waitUntil(timeoutMillis = 10_000) { library.state.value.activity == null }
                assertEquals("The library changed, so the chapter wasn't linked. Try again.", library.state.value.notice)
            }
            assertEquals(emptyList(), withLibrary(path) { db -> db.read { it.manifestRevisions(chapter.id) } })
            assertEquals(emptyList(), integrityProblems(path))
        }
    }

    @Test
    fun hidingTheRevealedCategoryEndsTheAgreementALinkWaitsUnder() = libraryTest { path ->
        seed(path, hidden = true)
        val linked = pages(path, "Linked")
        val gated = GatedDocuments()
        withController(path, linked, documents = gated) { library ->
            val listed = library.listed()
            val chapter = listed.editions.single().chapters.first()
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Show hidden categories").performScrollTo().performClick()
                onNodeWithText("Private").performScrollTo().performClick()
                onNodeWithText("Member title").performClick()
                val menu = hasContentDescription("More actions for Name of /m1 in Member title")
                waitUntil(timeoutMillis = 10_000) { onAllNodes(menu).fetchSemanticsNodes().size == 1 }
                onNode(menu).performScrollTo().performClick()
                onNodeWithText("Link a file…").performClick()
                waitUntil(timeoutMillis = 10_000) { gated.entered.isCompleted }
                // The person hides the revealed category while the file is still being read.
                onNodeWithText("Show hidden categories").performScrollTo().performClick()
                runOnIdle { gated.gate.complete(Unit) }
                waitUntil(timeoutMillis = 10_000) {
                    library.state.value.notice == "The library changed, so the chapter wasn't linked. Try again."
                }
            }

            assertEquals(emptyList(), withLibrary(path) { db -> db.read { it.manifestRevisions(chapter.id) } })
            assertEquals(emptyList(), integrityProblems(path))
        }
    }

    @Test
    fun revealingTheCategoryAgainOffersAnotherAgreement() = libraryTest { path ->
        seed(path, hidden = true)
        val linked = pages(path, "Linked")
        withController(path, linked) { library ->
            library.listed()
            val screen = RecordingLibrary(library)
            runComposeUiTest {
                setContent { RenkanApp(library = screen, darkTheme = false) }
                onNodeWithText("Show hidden categories").performScrollTo().performClick()
                onNodeWithText("Private").performScrollTo().performClick()
                onNodeWithText("Member title").performClick()
                val menu = hasContentDescription("More actions for Name of /m1 in Member title")
                waitUntil(timeoutMillis = 10_000) { onAllNodes(menu).fetchSemanticsNodes().size == 1 }
                onNode(menu).performScrollTo().performClick()
                // The picker offers nothing, so this only shows which agreement the screen would use.
                onNodeWithText("Link a file…").performClick()
                waitUntil(timeoutMillis = 10_000) { screen.agreements.size == 1 }
                val first = screen.agreements.single()

                // Hiding the category ends what the link agreed to, before anything is revealed again.
                onNodeWithText("Show hidden categories").performScrollTo().performClick()
                waitForIdle()
                assertTrue(!first.active)

                // Revealing the same category again begins another agreement rather than bringing that one back.
                onNodeWithText("Show hidden categories").performScrollTo().performClick()
                onNodeWithText("Private").performScrollTo().performClick()
                onNodeWithText("Member title").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(menu).fetchSemanticsNodes().size == 1 }
                onNode(menu).performScrollTo().performClick()
                onNodeWithText("Link a file…").performClick()
                waitUntil(timeoutMillis = 10_000) { screen.agreements.size == 2 }
                val second = screen.agreements.last()

                assertTrue(second !== first)
                assertTrue(second.active)
            }
        }
    }

    @Test
    fun theAgreementOutlivesCrossingThePaneBreakpoint() = libraryTest { path ->
        seed(path)
        val linked = pages(path, "Linked")
        val gated = GatedDocuments()
        withController(path, linked, documents = gated) { library ->
            val listed = library.listed()
            val chapter = listed.editions.single().chapters.first()
            val width = mutableStateOf(1000.dp)
            runComposeUiTest {
                setContent { Box(Modifier.size(width.value, 700.dp)) { RenkanApp(library = library, darkTheme = false) } }
                onNodeWithText("Member title").performClick()
                onNodeWithContentDescription("More actions for Name of /m1 in Member title").performScrollTo().performClick()
                onNodeWithText("Link a file…").performClick()
                waitUntil(timeoutMillis = 10_000) { gated.entered.isCompleted }
                // The panes swap here, and the link agreed to under that listing keeps going.
                runOnIdle { width.value = 400.dp }
                waitForIdle()
                runOnIdle { gated.gate.complete(Unit) }
                waitUntil(timeoutMillis = 10_000) { library.state.value.notice == "Linked 1 chapter." }
            }

            assertEquals(1, withLibrary(path) { db -> db.read { it.manifestRevisions(chapter.id) } }.size)
        }
    }

    @Test
    fun replacingRestoreLifetimeInReaderWithdrawsTheEditionOnReturn() = libraryTest { path ->
        seed(path)
        withController(path, archive(path, "Linked")) { library ->
            val listed = library.listed()
            library.linkFile(listed.editions.single().chapters.first(), null, listed.listingVersion, Agreement())
            withTimeout(10_000) { library.state.first { it.notice == "Linked 1 chapter." } }
            library.bindRestores()
            runComposeUiTest {
                setContent { RenkanApp(library = library) }
                onNodeWithText("Member title").performClick()
                onNodeWithText("Name of /m1").performClick()
                waitUntil(timeoutMillis = 10_000) { library.reader.value != null }
                onNodeWithContentDescription("Back to library").assertIsDisplayed()
                library.bindRestores()
                waitForIdle()
                onNodeWithContentDescription("Back to library").performClick()
                waitUntil(timeoutMillis = 10_000) { library.reader.value == null }
                onNodeWithText("Member title").assertIsDisplayed()
                onNodeWithText("Back to editions").assertDoesNotExist()
            }
        }
    }

    @Test
    fun linkedGroupsKeepBackupClaimsSeparateFromProgressHere() = runComposeUiTest {
        val fixtures = LibraryScreenTest()
        val chapter = fixtures.standard.chapters.first().copy(
            imported = true, translation = "East", claim = ImportedReadingFacts(isRead = true),
        )
        val edition = fixtures.standard.copy(
            importedFrom = ImportedOrigin("7", null), sourceName = "North",
            chapters = listOf(
                chapter.copy(group = ChapterGroup.Listed, listedBySource = true),
                chapter.copy(id = ChapterId("former"), title = "Former", group = ChapterGroup.NoLongerListed, unlisted = true),
                chapter.copy(id = ChapterId("backup"), title = "Backup", group = ChapterGroup.FromImportOnly,
                    availability = ChapterAvailability.Disconnected, revision = null, pageCount = 0),
            ),
        )
        val library = fixtures.FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, readsSources = true, editions = listOf(edition)))
        val local: LocalLibrary = library
        setContent { LibraryScreen(local) }
        onNodeWithText("Standard").performClick()
        onNode(hasText("Ch. 41") and hasText("Read in the other app", substring = true) and hasText("Unread")).assertIsDisplayed()
        onNode(hasText("Former") and hasText("No longer listed")).assertIsDisplayed()
        onNode(hasText("Backup") and hasText("Only in the backup")).assertIsDisplayed()
        onNode(hasText("Backup") and hasClickAction()).assertDoesNotExist()
        onNodeWithContentDescription("More actions for Backup in Standard").performClick()
        onNodeWithText("Mark as read").assertDoesNotExist()
        onNodeWithText("Clear imported reading").performClick()
        assertEquals(listOf("clear backup 0"), library.calls)
    }

    private fun ComposeUiTest.openOutsideChapterMenu(library: LocalLibrary, title: String, chapter: String) {
        setContent { RenkanApp(library = library) }
        onNodeWithText("Outside the library (1 visible, 0 hidden)").performScrollTo().performClick()
        val row = hasText(title) and hasClickAction()
        waitUntil(timeoutMillis = 10_000) { onAllNodes(row).fetchSemanticsNodes().size == 1 }
        onNode(row).performClick()
        val menu = hasContentDescription("More actions for $chapter in $title")
        waitUntil(timeoutMillis = 10_000) { onAllNodes(menu).fetchSemanticsNodes().size == 1 }
        onNode(menu).performScrollTo().performClick()
        onNodeWithText("Bookmark").assertIsDisplayed()
    }

    @Test
    fun outsideChapterListedByASourceOffersNoFileOrFolderLink() = libraryTest { path ->
        val book = SourceLinkFixture.book("B1")
        val title = SourceLinkFixture.title(added = false, chapters = listOf(SourceLinkFixture.chapter(book)))
        val id = SourceLinkFixture.restore(path, listOf(title)).getValue(SourceLinkFixture.series)
        val ticket = SourceLinkFixture.ticket(path, SourceLinkFixture.addSources(path).first())
        withLibrary(path) { db ->
            db.write { writer ->
                val listing = SourceLinkFixture.listing(listOf(book))
                writer.remote.linkImportedEdition(with(SourceLinkFixture) { writer.linkWrite(ticket, id, ImportFixture.collection, listing) })
            }
        }
        withController(path) { library ->
            library.listed()
            val outside = assertNotNull(library.outsideDetails(id, null, 0))
            val chapter = outside.chapters.rows.single()
            assertEquals(ChapterGroup.Listed, chapter.group)
            assertNull(chapter.revision)
            runComposeUiTest {
                openOutsideChapterMenu(library, outside.title.seriesTitle, chapter.title)
                onNodeWithText("Link a file…").assertDoesNotExist()
                onNodeWithText("Link a folder…").assertDoesNotExist()
            }
        }
    }

    @Test
    fun outsideChapterWithoutASourceStillOffersFileAndFolderLinks() = libraryTest { path ->
        val (_, id) = seed(path, member = false)
        withController(path) { library ->
            library.listed()
            val outside = assertNotNull(library.outsideDetails(id, null, 0))
            val chapter = outside.chapters.rows.single()
            assertNull(chapter.group)
            runComposeUiTest {
                openOutsideChapterMenu(library, outside.title.seriesTitle, chapter.title)
                onNodeWithText("Link a file…").assertIsDisplayed()
                onNodeWithText("Link a folder…").assertIsDisplayed()
            }
        }
    }
}
