package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.activation.Sha256
import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import app.renkan.library.ChapterAvailability
import app.renkan.library.ChapterDownload
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryController
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryHistoryEntry
import app.renkan.library.LibraryPublications
import app.renkan.library.LibraryQuestion
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.OutsideTitleDetails
import app.renkan.library.SettingsController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.downloads.DownloadUsage
import app.renkan.library.downloads.Downloads
import app.renkan.library.downloads.Retention
import app.renkan.library.downloads.RetentionPreview
import app.renkan.library.downloads.StoredDownload
import app.renkan.library.offline.ChapterDownloadResult
import app.renkan.library.offline.ChapterDownloader
import app.renkan.library.offline.DownloadController
import app.renkan.library.offline.RetentionPass
import app.renkan.library.offline.queueFixture
import app.renkan.library.offline.queueTest
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.CategoryImpact
import app.renkan.library.storage.ImportedOrigin
import app.renkan.library.storage.ListingPage
import app.renkan.library.storage.OutsideCounts
import app.renkan.library.storage.OutsideTitle
import app.renkan.library.storage.CategoryRecord
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.reader.ChapterReader
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import app.renkan.reader.ReaderView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import app.renkan.source.ConfiguredSource
import app.renkan.source.Browsing
import app.renkan.source.ListedTitle
import app.renkan.source.PendingSourceLink
import app.renkan.source.Sources
import app.renkan.source.SourceStanding
import app.renkan.source.SourcesState

@OptIn(ExperimentalTestApi::class)
class LibraryScreenTest {

    /** [unlisted] is an edition the library has and does not list, as one read from a source and never added. */
    internal inner class FakeLibrary(state: LibraryState, private val unlisted: LibraryEdition? = null) : LocalLibrary {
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

        override fun linkFile(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
            calls += "link file ${chapter.id.value} $listingVersion"
        }

        override fun linkFolder(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
            calls += "link folder ${chapter.id.value} $listingVersion"
        }

        override fun cancel() {
            calls += "cancel"
        }

        override val reader = MutableStateFlow<ChapterReader?>(null)

        override fun openChapter(chapterId: ChapterId) {
            calls += "open ${chapterId.value}"
            if (unlisted != null) state.value = state.value.copy(unlisted = unlisted)
            reader.value = FakeReader((state.value.editions + listOfNotNull(unlisted)).flatMap { it.chapters }.single { it.id == chapterId }.title, chapterId = chapterId)
        }

        override fun closeChapter() {
            calls += "close"
            reader.value = null
        }

        override fun openAdjacentChapter(from: ChapterId, forward: Boolean) {
            calls += "${if (forward) "next" else "previous"} ${from.value}"
            val chapter = state.value.adjacentChapter(from, forward) ?: return
            reader.value = FakeReader(chapter.title, chapterId = chapter.id)
        }

        override fun useNewPages(chapterId: ChapterId) {
            calls += "new pages ${chapterId.value}"
        }

        override fun useNewDownloadPages(chapterId: ChapterId) {
            calls += "new download pages ${chapterId.value}"
        }

        override fun setFavorite(editionId: EditionId, favorite: Boolean) {
            calls += "favorite ${editionId.value} $favorite"
        }

        override fun setBookmark(chapterId: ChapterId, bookmarked: Boolean) {
            calls += "bookmark ${chapterId.value} $bookmarked"
        }

        /** The layouts saved so far, which [layoutsSaved] holds back while it is set, as a queue of earlier changes does. */
        val savedLayouts = mutableMapOf<EditionId, ReadingLayout?>()
        var layoutsSaved: CompletableDeferred<Unit>? = null

        /** Shows the layout at once, as the library does, and saves it once [layoutsSaved] allows, whoever asked. */
        override fun setReadingLayout(editionId: EditionId, layout: ReadingLayout?) {
            calls += "layout ${editionId.value} ${layout?.let { "${it.mode} ${it.direction}" }}"
            state.update { current -> current.copy(editions = current.editions.map { if (it.id == editionId) it.copy(readingLayout = layout) else it }) }
            val save = { savedLayouts[editionId] = layout }
            layoutsSaved?.invokeOnCompletion { save() } ?: save()
        }

        /** The chapters marked, as the screen passed them. */
        val marked = mutableListOf<LibraryChapter>()

        override fun markRead(chapter: LibraryChapter) {
            calls += "read ${chapter.id.value}"
            marked += chapter
        }

        override fun markUnread(chapter: LibraryChapter) {
            calls += "unread ${chapter.id.value}"
            marked += chapter
        }

        override fun removeEdition(editionId: EditionId) {
            calls += "remove ${editionId.value}"
        }

        override fun restoreEdition(editionId: EditionId) {
            calls += "restore ${editionId.value}"
        }

        override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
            calls += "add ${editionId.value} ${hiddenCategory?.value} $listingVersion"
        }

        override fun createCategory(name: String) {
            calls += "create $name"
        }

        override fun renameCategory(categoryId: CategoryId, name: String) {
            calls += "rename ${categoryId.value} $name"
        }

        override fun hideCategory(categoryId: CategoryId) {
            calls += "hide ${categoryId.value} true"
        }

        override suspend fun categoryImpact(id: CategoryId): CategoryImpact {
            val category = state.value.categories.single { it.id == id }
            return CategoryImpact(CategoryRecord(id, category.name, category.hidden), 1, 0, 1, 0)
        }

        override fun confirmCategoryChange(impact: CategoryImpact, delete: Boolean) {
            calls += (if (delete) "delete " else "unhide ") + impact.category.id.value
        }

        override fun retryListing() = Unit

        override fun clearImportedReading(chapter: LibraryChapter) {
            calls += "clear ${chapter.id.value} ${chapter.generation}"
        }

        var outsideCategory: CategoryId? = null
        var outside: suspend (Int) -> ListingPage<OutsideTitle> = { ListingPage(emptyList(), false) }
        override suspend fun outsideTitles(hiddenCategory: CategoryId?, page: Int) =
            if (outsideCategory == hiddenCategory) outside(page) else ListingPage(emptyList(), false)
        /** The row the details page shows, as the list said it, when a test sets one. */
        var opened: OutsideTitle? = null

        override suspend fun outsideDetails(id: EditionId, hiddenCategory: CategoryId?, page: Int) =
            OutsideTitleDetails(opened ?: OutsideTitle(id, "Collector", ImportedOrigin("0", null)), ListingPage(listOf(disconnected), false))

        override fun setCategoryMember(editionId: EditionId, categoryId: CategoryId, member: Boolean) {
            calls += "member ${editionId.value} ${categoryId.value} $member"
        }
    }

    private val disconnected = LibraryChapter(
        ChapterId("outside"), "Translated", 0, 0, ChapterAvailability.Disconnected, revision = null,
        claim = ImportedReadingFacts(true, lastPage = 5), translation = "A",
    )

    private val r1 = ManifestRevisionId("r1")

    internal fun libraryForHome(state: LibraryState): LocalLibrary = FakeLibrary(state)

    internal val standard = LibraryEdition(
        id = EditionId("e1"),
        seriesTitle = "Standard",
        editionName = null,
        chapters = listOf(
            LibraryChapter(ChapterId("c1"), "Ch. 41", pageCount = 3, failedPages = 0, ChapterAvailability.Ready, revision = r1),
            LibraryChapter(ChapterId("c2"), "Ch. 42", pageCount = 14, failedPages = 2, ChapterAvailability.Unchecked, revision = r1),
            LibraryChapter(ChapterId("c3"), "Ch. 43", pageCount = 3, failedPages = 0, ChapterAvailability.Unavailable, revision = r1),
            LibraryChapter(ChapterId("c4"), "Ch. 44", pageCount = 1, failedPages = 0, ChapterAvailability.Changed, revision = r1),
        ),
    )

    @Test
    fun selectionAddsASeparatorOnlyForANamedTranslation() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val chapter = standard.chapters.first().copy(title = "Part 1", listedBySource = true)
        val title = standard.copy(
            id = edition, sourceId = source, sourceName = "North",
            chapters = listOf(chapter.copy(id = ids[0], translation = " "), chapter.copy(id = ids[1], translation = "East")),
        )
        val library = libraryOf(title)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").performClick()
            onNodeWithText("Select chapters").performClick()
            onNodeWithText("Part 1").assertExists()
            onNodeWithText("Part 1 · East").assertExists()
        }
    }

    @Test
    fun aTitleOffersNextUnreadAndSelectionDownloadsOnlyTheChosenChaptersInListOrder() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(ids[1]))
        val title = standard.copy(id = edition, sourceId = source, sourceName = "North",
            chapters = ids.mapIndexed { index, id -> standard.chapters.first().copy(id = id, title = "Part $index", listedBySource = index != 3) })
        val library = libraryOf(title)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").performClick()
            onNodeWithText("Next 1 unread chapter").assertExists()
            onNodeWithText("Next 5 unread chapters").assertExists()
            onNodeWithText("Next 10 unread chapters").assertExists()
            onNodeWithText("Select chapters").performClick()
            onNodeWithText("Download selected").assertIsNotEnabled()
            onNodeWithText("Part 3").assertExists()
            onNode(hasText("Part 3") and hasClickAction()).assertDoesNotExist()
            onNodeWithText("Part 2").performClick()
            onNodeWithText("Part 1").performClick()
            onNodeWithText("Part 0").performClick()
            onNodeWithText("Part 1").performClick()
            onNodeWithText("2 selected").assertExists()
            onNodeWithText("Part 1").performClick()
            onNodeWithText("3 selected").assertExists()
            onNodeWithText("Download selected").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Download").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Adds 2 chapters").assertIsDisplayed()
            onNodeWithText("Download").performClick()
            onNodeWithContentDescription("Download queue").performClick()
            onNodeWithText("Download queue").assertExists()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 2 }
            onAllNodesWithTag(DOWNLOAD_ROW_TAG).assertCountEquals(2)
            onNodeWithText("Pause all").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.all { it.status is DownloadStatus.Paused } }
            onNodeWithContentDescription("Back").performClick()
            onNodeWithText("Standard").assertExists()
            onNodeWithText("Download selected").assertDoesNotExist()
        }
        assertEquals(emptyList(), library.calls)
        val requests = db.read { it.downloads.requests() }
        assertEquals(listOf(ids[0], ids[2]), requests.map { it.chapterId })
        assertTrue(requests.all { it.origin == DownloadOrigin.Person && it.status is DownloadStatus.Paused })
    }

    @Test
    fun returningFromTheQueueShowsTheChapterThatFinishedDownloading() = libraryTest { path ->
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = null
            override suspend fun pickFolder() = null
        }
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, owner)
        try {
            queueFixture(library.openDatabase(), path) {
                val chapter = chapters(source()).first()
                enqueue(chapter)
                library.showStored(null)
                val downloads = DownloadController(db, gateway, queue, scope)
                runComposeUiTest {
                    setContent { RenkanApp(library = library, downloads = downloads) }
                    onNodeWithText("3 pages · Downloaded").assertDoesNotExist()
                    onNodeWithContentDescription("Download queue").performClick()
                    waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 1 }
                    start()
                    waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.isEmpty() }
                    onNodeWithContentDescription("Back").performClick()
                    onNodeWithText("Seed").performClick()
                    waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("3 pages · Downloaded").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithText("3 pages · Downloaded").assertIsDisplayed()
                }
                assertEquals(listOf(0, 1, 2), kept(chapter))
            }
        } finally {
            library.close()
            owner.cancel()
        }
    }

    @Test
    fun nextUnreadCountChangesWhileTheConfirmationIsOpen() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val first = enqueue(ids[0], ids[1]).first()
        enqueue(ids[2])
        val title = standard.copy(id = edition, sourceId = source, sourceName = "Komga",
            chapters = listOf(standard.chapters.first().copy(id = ids.last(), listedBySource = true)))
        val library = libraryOf(title)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").performClick()
            onNodeWithText("Next 5 unread chapters").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Download").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Adds 1 chapter").assertIsDisplayed()
            onNodeWithText("Download").assertIsEnabled()

            scope.launch { enqueue(ids.last()) }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("No chapters to add").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Download").assertIsNotEnabled()

            downloads.cancel(first.id, DownloadState.Queued)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Adds 1 chapter").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Download").assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Added 1 chapter.").fetchSemanticsNodes().isNotEmpty() }
        }
        assertEquals(ids.drop(1) + ids.first(), db.read { it.downloads.requests().map { request -> request.chapterId } })
    }

    @Test
    fun clickingDownloadTwiceInOneFrameSubmitsOnlyOneBatch() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val title = standard.copy(id = edition, sourceId = source, sourceName = "Komga",
            chapters = listOf(standard.chapters.first().copy(id = ids.first(), listedBySource = true)))
        val library = libraryOf(title)
        val controller = DownloadController(db, gateway, queue, scope)
        var starts = 0
        val downloads = object : Downloads by controller {
            override fun start(confirmed: AccountConfirmation, choice: ChapterChoice, shownCount: Int) {
                starts++
                controller.start(confirmed, choice, shownCount)
            }
        }
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").performClick()
            onNodeWithText("Next 1 unread chapter").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Download").fetchSemanticsNodes().isNotEmpty() }
            val click = onNodeWithText("Download").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            runOnIdle {
                click()
                click()
            }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Added 1 chapter.").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, starts)
        }
        assertEquals(ids.first(), db.read { it.downloads.requests().single().chapterId })
    }

    @Test
    fun removingTheTitleWhileConfirmingShowsAnErrorAndAllowsCancel() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val title = standard.copy(id = edition, sourceId = source, sourceName = "Komga",
            chapters = listOf(standard.chapters.first().copy(id = ids.first(), listedBySource = true)))
        val library = libraryOf(title)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").performClick()
            onNodeWithText("Next 1 unread chapter").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Adds 1 chapter").fetchSemanticsNodes().isNotEmpty() }
            scope.launch { db.write { it.removeEdition(edition, now) } }
            val error = "Could not check the chapters. Try again."
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText(error).assertIsDisplayed()
            onNodeWithText("Download").assertDoesNotExist()
            onNodeWithText("Cancel").performClick()
            onNodeWithText("Download chapters?").assertDoesNotExist()
        }
        assertTrue(db.read { it.downloads.requests().isEmpty() })
    }

    @Test
    fun nextUnreadConfirmsTheSourceAndUsesTheCurrentListing() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val title = standard.copy(id = edition, sourceId = source, sourceName = "Komga",
            chapters = listOf(standard.chapters.first().copy(id = ids.last(), listedBySource = true)))
        val library = libraryOf(title)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").performClick()
            onNodeWithText("Next 1 unread chapter").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Download").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Komga · Signed in").assertExists()
            onNodeWithText("Download").performClick()
            onNodeWithContentDescription("Download queue").performClick()
            waitUntil(timeoutMillis = 5_000) { downloads.state.value.rows.size == 1 }
            onNodeWithContentDescription("More actions for Seed, 1 from Komga").assertExists()
        }
        assertEquals(ids.first(), db.read { it.downloads.requests().single().chapterId })
    }

    @Test
    fun switchingToHistoryClearsDownloadSelection() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val title = standard.copy(id = edition, sourceId = source, sourceName = "North",
            chapters = listOf(standard.chapters.first().copy(id = ids.first(), listedBySource = true)))
        val library = libraryOf(title, readsSources = true)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            var back: (() -> Unit)? = null
            setContent {
                Box(Modifier.size(400.dp, 800.dp)) {
                    RenkanApp(library = library, downloads = downloads, backHandler = { enabled, action -> back = action.takeIf { enabled } })
                }
            }
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 41").performTouchInput { longClick() }
            onNodeWithText("1 selected").assertExists()
            runOnIdle { checkNotNull(back)() }
            onNodeWithText("Download selected").assertDoesNotExist()
            runOnIdle { assertNotNull(back) }
            onNodeWithText("Ch. 41").performTouchInput { longClick() }
            onNodeWithText("1 selected").assertExists()
            onNodeWithText("History").performClick()
            onNodeWithText("Download selected").assertDoesNotExist()
            onNode(hasText("Library") and hasClickAction()).performClick()
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 41").performClick()
            assertEquals(listOf("open ${ids.first().value}"), library.calls)
        }
    }

    @Test
    fun longPressSelectsInsteadOfOpeningAndCancelRestoresReading() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val title = standard.copy(id = edition, sourceId = source, sourceName = "North",
            chapters = listOf(standard.chapters.first().copy(id = ids.first(), listedBySource = true)))
        val library = libraryOf(title, collector.copy(categories = emptySet()), readsSources = true)
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Download chapters of Standard").assertIsDisplayed()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithContentDescription("More actions for Collector").assertIsDisplayed()
            onNodeWithContentDescription("Download chapters of Collector").assertDoesNotExist()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 41").performTouchInput { longClick() }
            onNodeWithText("1 selected").assertExists()
            onNodeWithText("Cancel").performClick()
            assertTrue(library.calls.isEmpty())
            onNodeWithText("Ch. 41").performClick()
            assertEquals(listOf("open ${ids.first().value}"), library.calls)
        }
        assertTrue(db.read { it.downloads.requests().isEmpty() })
    }

    private val reading = LibraryCategory(CategoryId("reading"), "Fixture Reading", hidden = false)
    private val hiddenCategory = LibraryCategory(CategoryId("hidden"), "Fixture Hidden", hidden = true)
    private val collector = LibraryEdition(
        id = EditionId("e2"),
        seriesTitle = "Collector",
        editionName = null,
        chapters = listOf(LibraryChapter(ChapterId("k2"), "Ch. 42", pageCount = 3, failedPages = 0, ChapterAvailability.Ready, revision = r1)),
        categories = setOf(hiddenCategory.id),
    )

    private fun entry(chapterId: String, edition: LibraryEdition, title: String, minutesAgo: Int) = LibraryHistoryEntry(
        ChapterId(chapterId), edition.id, title, edition.seriesTitle, edition.editionName, Clock.System.now() - minutesAgo.minutes,
    )

    @Test
    fun queueAndStorageRefreshTheListingAndReturnToTheirOrigin() = queueTest {
        var refreshes = 0
        val library = object : LocalLibrary by FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true)) {
            override fun retryListing() { refreshes++ }
            override val downloadStorage = object : DownloadStorage {
                override suspend fun usage() = DownloadUsage(Retention.Off, emptyList())
                override suspend fun preview(rule: Retention) = error("Unexpected preview")
                override suspend fun apply(preview: RetentionPreview) = error("Unexpected rule")
                override suspend fun keep(id: OfflineCopyId, kept: Boolean) = error("Unexpected copy")
                override suspend fun delete(download: StoredDownload) = error("Unexpected deletion")
            }
        }
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            lateinit var back: () -> Unit
            setContent {
                RenkanApp(
                    library = library, downloads = downloads, darkTheme = false,
                    backHandler = { enabled, action -> if (enabled) back = action },
                )
            }
            onNodeWithContentDescription("Download queue").performClick()
            onNodeWithText("Download queue").assertExists()
            onNodeWithContentDescription("Back").performClick()
            assertEquals(1, refreshes)
            onNodeWithText("More").performClick()
            onNodeWithText("Download storage").performClick()
            onNodeWithText("No downloads").assertExists()
            onNodeWithContentDescription("Back").performClick()
            onNode(hasText("More") and hasClickAction()).assertIsSelected()
            assertEquals(2, refreshes)
            onNodeWithText("Download queue").performClick()
            runOnIdle { back() }
            onNode(hasText("More") and hasClickAction()).assertIsSelected()
            onNodeWithText("Download storage").performClick()
            runOnIdle { back() }
            onNode(hasText("More") and hasClickAction()).assertIsSelected()
            runOnIdle { back() }
            onNodeWithText("Add CBZ file").assertExists()
            assertEquals(4, refreshes)
        }
    }

    @Test
    fun losingTheQueueControllerReturnsToTheLibraryAndRefreshesOnce() = queueTest {
        var refreshes = 0
        val library = object : LocalLibrary by FakeLibrary(LibraryState(loaded = true)) {
            override fun retryListing() { refreshes++ }
        }
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            var available by mutableStateOf(true)
            setContent { RenkanApp(library = library, downloads = downloads.takeIf { available }) }
            onNodeWithContentDescription("Download queue").performClick()
            onNodeWithText("Download queue").assertExists()
            available = false
            onNode(hasText("Library") and hasClickAction()).assertIsSelected()
            available = true
            onNode(hasText("Library") and hasClickAction()).assertIsSelected()
            assertEquals(1, refreshes)
        }
    }

    @Test
    fun sharedTextRefreshesTheListingWhenItReplacesDownloadStorage() = queueTest {
        var refreshes = 0
        val library = object : LocalLibrary by FakeLibrary(LibraryState(loaded = true)) {
            override val downloadStorage = RetentionPass(db, store)
            override fun retryListing() { refreshes++ }
        }
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        runComposeUiTest {
            var shared by mutableStateOf<String?>(null)
            setContent { RenkanApp(library = library, sources = sources, shared = shared, onSharedTaken = { shared = null }) }
            onNodeWithText("More").performClick()
            onNodeWithText("Download storage").performClick()
            onNodeWithContentDescription("Back").assertExists()
            shared = "Seed"
            onNodeWithText("Seed").assertExists()
            assertEquals(1, refreshes)
        }
    }

    @Test
    fun moreOpensStorageAndSettingsOnANarrowScreen() = queueTest {
        val state = LibraryState(loaded = true, editions = listOf(standard), removed = listOf(collector))
        val library = object : LocalLibrary by FakeLibrary(state) {
            override val downloadStorage = RetentionPass(db, store)
        }
        val settings = SettingsController({ db }, scope)
        try {
            runComposeUiTest {
                setContent {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        RenkanApp(library = library, settings = settings)
                    }
                }
                onNodeWithText("Download storage").assertDoesNotExist()
                onNodeWithText("More").performClick()
                onNodeWithText("Download storage").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("No downloads").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithContentDescription("Back").performClick()
                onNode(hasText("More") and hasClickAction()).assertIsSelected()
                onNodeWithText("Settings").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Pause downloads").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithContentDescription("Back").performClick()
                onNodeWithText("Download storage").assertIsDisplayed()
            }
        } finally {
            settings.close()
        }
    }

    @Test
    fun aNarrowLibraryKeepsTheQueueAndItsOwnMenuActions() = queueTest {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), removed = listOf(collector)))
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            setContent {
                Box(Modifier.size(360.dp, 640.dp)) {
                    RenkanApp(library = library, downloads = downloads, sources = SourcesScreenTest.FakeSources(SourcesState()))
                }
            }
            onNode(hasText("Library") and !hasClickAction()).assertIsDisplayed()
            onNodeWithContentDescription("Download queue").assertIsDisplayed()
            onNodeWithText("Browse").assertIsDisplayed()
            onNodeWithText("Sources").assertDoesNotExist()
            onNodeWithContentDescription("Extension repositories").assertDoesNotExist()
            onNodeWithText("Categories").assertDoesNotExist()
            onNodeWithText("Removed (1)").assertDoesNotExist()
            onNodeWithContentDescription("Library menu").performClick()
            onNodeWithText("Settings").assertDoesNotExist()
            onNodeWithText("Categories").assertIsDisplayed()
            onNodeWithText("Removed (1)").performClick()
            onNodeWithText("Collector").assertIsDisplayed()
        }
    }

    @Test
    fun theEmptyCategoryHintExplainsWhereToCreateOneOnNarrowAndWideScreens() = runComposeUiTest {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        setContent {
            Box(Modifier.size(360.dp, 640.dp)) {
                RenkanApp(library = library, schedule = BackupExportScreenTest.FakeSchedule())
            }
        }
        onNodeWithText("Backups").assertDoesNotExist()
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Categories…").performClick()
        onNodeWithText("No categories yet. To create one, open Categories from the Library menu or the top of the library.").assertIsDisplayed()
    }

    @Test
    fun atExpandedWidthLibraryActionsStayInTheToolbar() = runComposeUiTest {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), removed = listOf(collector)))
        setContent {
            Box(Modifier.size(600.dp, 640.dp)) {
                LibraryScreen(library)
            }
        }
        onNodeWithText("Categories").assertIsDisplayed()
        onNodeWithText("Removed (1)").assertIsDisplayed()
        onNodeWithContentDescription("Library menu").assertDoesNotExist()
    }

    @Test
    fun staleListingRevokesCategoryFilterAndOpenDialogBeforeRetry() {
        val current = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1,
            editions = listOf(standard.copy(categories = setOf(reading.id))), categories = listOf(reading))
        val library = FakeLibrary(current)
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Fixture Reading").performClick()
            onNodeWithText("Categories").performClick()
            val retained = onNodeWithContentDescription("Hide Fixture Reading").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            runOnIdle {
                library.state.value = current.copy(categoriesCurrent = false, listingVersion = 2)
                retained()
            }
            onAllNodesWithText("Fixture Reading", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodes(hasContentDescription("Hide Fixture Reading")).assertCountEquals(0)
            assertEquals(emptyList(), library.calls)
            library.state.value = current.copy(categories = listOf(reading.copy(hidden = true)), listingVersion = 3)
            onAllNodesWithText("Fixture Reading", substring = true).assertCountEquals(0)
            onNodeWithText("Categories").performClick()
            onNodeWithText("Fixture Reading").assertExists()
        }
    }

    @Test
    fun staleOutsideChapterActionsCannotMutateAHiddenTitle() {
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, outside = OutsideCounts(1)))
        library.outside = { ListingPage(listOf(OutsideTitle(collector.id, "Collector", ImportedOrigin("0", null))), false) }
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithContentDescription("More actions for Translated in Collector").performClick()
            val actions = listOf("Clear imported reading", "Bookmark").map {
                onNodeWithText(it).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            }
            runOnIdle {
                library.state.value = library.state.value.copy(listingVersion = 2, outside = OutsideCounts(hidden = 1))
                actions.forEach { it() }
            }
        }
        assertEquals(emptyList(), library.calls)
    }

    @Test
    fun anOutsideTitleWithoutMembersOrHistoryShowsClaimsButNeverOffersReading() {
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, outside = OutsideCounts(1)))
        library.outside = { ListingPage(listOf(OutsideTitle(collector.id, "Collector", ImportedOrigin("0", null))), false) }
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithText("Read in the other app", substring = true).assertIsDisplayed()
            onNodeWithText("Page 6 in the other app", substring = true).assertIsDisplayed()
            onAllNodes(hasText("Translated") and hasClickAction()).assertCountEquals(0)
            onNodeWithContentDescription("More actions for Translated in Collector").performClick()
            onAllNodesWithText("Mark as read").assertCountEquals(0)
            onNodeWithText("Clear imported reading").performClick()
        }
        assertEquals(listOf("clear outside 0"), library.calls)
    }

    @Test
    fun choosingMembershipDoesNotUnhideTheCategory() {
        val mixed = collector.copy(categories = setOf(reading.id, hiddenCategory.id), importedFrom = ImportedOrigin("9", "Site"))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(mixed), categories = listOf(reading, hiddenCategory)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Hidden").performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithContentDescription("More actions for Collector").performClick()
            onNodeWithText("Categories…").performClick()
            onNode(hasText("Fixture Reading") and hasAnyAncestor(isDialog())).assertIsOn()
            onNode(hasText("Fixture Hidden") and hasText("Hidden") and hasAnyAncestor(isDialog())).assertIsOn().performClick()
            onNodeWithText("Done").performClick()
        }
        assertEquals(listOf("member e2 hidden false"), library.calls)
    }

    @Test
    fun removedNeedsItsOwnRevealForEveryVisitEvenWithHiddenCategoriesShown() {
        val library = FakeLibrary(LibraryState(
            loaded = true, editions = listOf(standard), categories = listOf(hiddenCategory), removed = listOf(collector),
        ))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Removed (1)").performClick()
            onAllNodesWithText("Collector", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Show hidden titles").performClick()
            onNodeWithContentDescription("Restore Collector").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            onNodeWithText("Close").performClick()
            onNodeWithText("Removed (1)").performClick()
            onNodeWithContentDescription("Restore Collector").assertDoesNotExist()
            onNodeWithText("Show hidden titles").performClick()
            onNodeWithContentDescription("Restore Collector").performClick()
        }
        assertEquals(listOf("restore e2"), library.calls)
    }

    @Test
    fun categoryNameAndActionsAreKeyboardAccessibleAtLargeText() = runComposeUiTest {
        val library = FakeLibrary(LibraryState(loaded = true, categories = listOf(reading)))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = library, darkTheme = false) }
            }
        }
        onNodeWithContentDescription("Library menu").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Categories").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Add category").assertIsDisplayed().assertHeightIsAtLeast(48.dp).requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasSetTextAction()).performTextInput("Travel")
        onNodeWithText("Add").assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasText("Fixture Reading") and hasAnyAncestor(isDialog()) and !hasClickAction()).assertIsDisplayed()
        onNodeWithContentDescription("Rename Fixture Reading").performScrollTo().assertHeightIsAtLeast(48.dp)
            .requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Cancel").assertIsDisplayed().performClick()
        assertEquals(listOf("create Travel"), library.calls)
    }

    private val travel = LibraryCategory(CategoryId("travel"), "Fixture Travel", hidden = false)

    private fun categoryNames(body: ComposeUiTest.(FakeLibrary) -> Unit) = runComposeUiTest {
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, categories = listOf(reading, travel)))
        setContent { Box(Modifier.size(360.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }
        onNodeWithContentDescription("Library menu").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Categories").requestFocus().performKeyInput { pressKey(Key.Enter) }
        body(library)
    }

    /** Opens the name dialog from [opener] with the keyboard, then closes it by Cancel, Escape or [save]. */
    private fun ComposeUiTest.closeNameDialogEachWay(opener: () -> SemanticsNodeInteraction, save: () -> Unit) {
        for (close in listOf("Cancel", "Escape", "Save")) {
            opener().requestFocus().performKeyInput { pressKey(Key.Enter) }
            val name = onNode(hasSetTextAction()).assertIsFocused()
            when (close) {
                "Cancel" -> onNodeWithText("Cancel").requestFocus().performKeyInput { pressKey(Key.Enter) }
                "Escape" -> name.performKeyInput { pressKey(Key.Escape) }
                else -> save()
            }
            onNode(hasSetTextAction()).assertDoesNotExist()
            opener().assertIsDisplayed().assertIsFocused()
        }
    }

    @Test
    fun closingTheAddCategoryDialogReturnsFocusToAddCategory() = categoryNames { library ->
        closeNameDialogEachWay({ onNodeWithText("Add category") }) {
            onNode(hasSetTextAction()).performTextInput("Comics")
            onNodeWithText("Add").requestFocus().performKeyInput { pressKey(Key.Enter) }
        }
        assertEquals(listOf("create Comics"), library.calls)
    }

    @Test
    fun closingTheRenameDialogReturnsFocusToItsRenameButton() = categoryNames { library ->
        closeNameDialogEachWay({ onNodeWithContentDescription("Rename Fixture Travel") }) {
            onNode(hasSetTextAction()).performTextReplacement("Trips")
            onNodeWithText("Rename").requestFocus().performKeyInput { pressKey(Key.Enter) }
        }
        assertEquals(listOf("rename travel Trips"), library.calls)
    }

    /** Keeps the typed name when the listing changes between composing the dialog and pressing [button]. */
    private fun ComposeUiTest.saveIsRejectedWhileTheListingIsStale(library: FakeLibrary, draft: String, button: String) =
        saveIsRejectedAfter(library, draft, button) { it.copy(listingVersion = it.listingVersion + 1) }

    /** Keeps the dialog and the typed name when [change] lands just before [button] is pressed. */
    private fun ComposeUiTest.saveIsRejectedAfter(library: FakeLibrary, draft: String, button: String, change: (LibraryState) -> LibraryState) {
        onNode(hasSetTextAction()).performTextReplacement(draft)
        val save = onNodeWithText(button).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
        runOnIdle {
            library.state.value = change(library.state.value)
            save()
        }
        assertEquals(emptyList(), library.calls)
        onNode(hasSetTextAction()).assert(hasText(draft))
    }

    @Test
    fun addingWhilePrivacyIsUpdatingKeepsTheDialogAndItsDraft() = categoryNames { library ->
        onNodeWithText("Add category").requestFocus().performKeyInput { pressKey(Key.Enter) }
        saveIsRejectedAfter(library, "Comics", "Add") { it.copy(updatingPrivacy = true) }
        onNodeWithText("Add").performClick()
        assertEquals(emptyList(), library.calls)
        library.state.value = library.state.value.copy(updatingPrivacy = false)
        onNodeWithText("Add").performClick()
        assertEquals(listOf("create Comics"), library.calls)
    }

    @Test
    fun renamingWhilePrivacyIsUpdatingKeepsTheDialogAndItsDraft() = categoryNames { library ->
        onNodeWithContentDescription("Rename Fixture Travel").requestFocus().performKeyInput { pressKey(Key.Enter) }
        saveIsRejectedAfter(library, "Trips", "Rename") { it.copy(updatingPrivacy = true) }
        onNodeWithText("Rename").performClick()
        assertEquals(emptyList(), library.calls)
        library.state.value = library.state.value.copy(updatingPrivacy = false)
        onNodeWithText("Rename").performClick()
        assertEquals(listOf("rename travel Trips"), library.calls)
    }

    /** Shows [unarmed] until [armed], then [before] to the first read and [after] to every later read. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class ChangingAfterFirstRead(
        private val before: LibraryState,
        private val after: LibraryState,
        private val unarmed: LibraryState = before,
    ) : StateFlow<LibraryState> {
        var armed = false
        private var reads = 0
        override val value: LibraryState get() = if (!armed) unarmed else if (reads++ == 0) before else after
        override val replayCache: List<LibraryState> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<LibraryState>): Nothing {
            collector.emit(value)
            awaitCancellation()
        }
    }

    @Test
    fun aCategoryNameIsSavedExactlyWhenTheOneAdmissionCheckAcceptsIt() {
        val accepted = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, categories = listOf(reading))
        val changes = listOf(
            accepted to accepted.copy(listingVersion = 2),
            accepted to accepted.copy(updatingPrivacy = true),
            accepted.copy(listingVersion = 2) to accepted,
            accepted.copy(updatingPrivacy = true) to accepted,
        )
        for ((before, after) in changes) {
            val fake = FakeLibrary(accepted)
            val state = ChangingAfterFirstRead(before, after)
            val actions = DialogActions(object : LocalLibrary by fake {
                override val state: StateFlow<LibraryState> = state
            }, version = 1)
            var closed = false
            runComposeUiTest {
                setContent { CategoryNameDialog(null, listOf(reading), actions) { closed = true } }
                onNode(hasSetTextAction()).performTextInput("Comics")
                val save = onNodeWithText("Add").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
                runOnIdle {
                    state.armed = true
                    save()
                }
            }
            val admitted = before == accepted
            assertEquals(if (admitted) listOf("create Comics") else emptyList(), fake.calls, "$before then $after")
            assertEquals(admitted, closed, "$before then $after")
        }
    }

    @Test
    fun aConfirmedCategoryChangeGoesBackExactlyWhenTheOneAdmissionCheckSubmitsIt() {
        val accepted = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, editions = listOf(standard), categories = listOf(reading))
        val changes = listOf(
            accepted to accepted.copy(listingVersion = 2),
            accepted to accepted.copy(updatingPrivacy = true),
            accepted.copy(listingVersion = 2) to accepted,
            accepted.copy(updatingPrivacy = true) to accepted,
        )
        for ((before, after) in changes) {
            val fake = FakeLibrary(accepted)
            val state = ChangingAfterFirstRead(before, after, unarmed = accepted)
            val library = object : LocalLibrary by fake {
                override val state: StateFlow<LibraryState> = state
            }
            var stayed = false
            runComposeUiTest {
                setContent { RenkanApp(library = library, darkTheme = false) }
                onNodeWithText("Categories").performClick()
                onNodeWithContentDescription("Delete Fixture Reading").performClick()
                onNodeWithText("Titles stay in or outside your library as before.").assertIsDisplayed()
                val confirm = onNodeWithText("Delete").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
                runOnIdle {
                    state.armed = true
                    confirm()
                }
                stayed = onAllNodesWithText("Titles stay in or outside your library as before.").fetchSemanticsNodes().isNotEmpty()
            }
            val admitted = before == accepted
            assertEquals(if (admitted) listOf("delete reading") else emptyList(), fake.calls, "$before then $after")
            assertEquals(!admitted, stayed, "$before then $after")
        }
    }

    @Test
    fun aCategoryChangeConfirmedTwiceBeforeItsDialogClosesIsSubmittedOnce() {
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, editions = listOf(standard), categories = listOf(reading)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Categories").performClick()
            onNodeWithContentDescription("Delete Fixture Reading").performClick()
            onNodeWithText("Titles stay in or outside your library as before.").assertIsDisplayed()
            val confirm = onNodeWithText("Delete").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            runOnIdle {
                confirm()
                confirm()
            }
            onNodeWithText("Done").assertIsDisplayed()
        }
        assertEquals(listOf("delete reading"), library.calls)
    }

    @Test
    fun addingUnderAStaleListingKeepsTheDialogAndItsDraft() = categoryNames { library ->
        onNodeWithText("Add category").requestFocus().performKeyInput { pressKey(Key.Enter) }
        saveIsRejectedWhileTheListingIsStale(library, "Comics", "Add")
        onNodeWithText("Add").performClick()
        assertEquals(listOf("create Comics"), library.calls)
    }

    @Test
    fun renamingUnderAStaleListingKeepsTheDialogAndItsDraft() = categoryNames { library ->
        onNodeWithContentDescription("Rename Fixture Travel").requestFocus().performKeyInput { pressKey(Key.Enter) }
        saveIsRejectedWhileTheListingIsStale(library, "Trips", "Rename")
        onNodeWithText("Rename").performClick()
        assertEquals(listOf("rename travel Trips"), library.calls)
    }

    @Test
    fun aRenameButtonPushedOutOfViewMeanwhileIsScrolledBackAndFocused() = runComposeUiTest {
        val many = List(18) { LibraryCategory(CategoryId("c$it"), "Shelf $it", hidden = false) }
        val library = FakeLibrary(LibraryState(loaded = true, categories = many))
        var fontScale by mutableStateOf(1f)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                Box(Modifier.size(360.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) }
            }
        }
        onNodeWithContentDescription("Library menu").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Categories").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasScrollToNodeAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasContentDescription("Rename Shelf 16"))
        onNodeWithContentDescription("Rename Shelf 16").assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasSetTextAction()).assertIsFocused()
        fontScale = 2f
        onNodeWithText("Cancel").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasSetTextAction()).assertDoesNotExist()
        onNodeWithContentDescription("Rename Shelf 16").assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun aCategoryRemovedWhileBeingRenamedReturnsFocusToAddCategory() = categoryNames { library ->
        onNodeWithContentDescription("Rename Fixture Travel").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNode(hasSetTextAction()).assertIsFocused()
        library.state.value = library.state.value.copy(categories = listOf(reading))
        onNode(hasSetTextAction()).assertDoesNotExist()
        onNodeWithContentDescription("Rename Fixture Travel").assertDoesNotExist()
        onNodeWithText("Add category").assertIsDisplayed().assertIsFocused()
        assertEquals(emptyList(), library.calls)
    }

    @Test
    fun importedMixedTitlesStayPrivateInAnOpenCategoryAndRemoved() {
        val mixed = collector.copy(categories = setOf(reading.id, hiddenCategory.id), importedFrom = ImportedOrigin("9", "Secret site"))
        val library = FakeLibrary(LibraryState(
            loaded = true, categoriesCurrent = true, editions = listOf(mixed), categories = listOf(reading, hiddenCategory),
            removed = listOf(mixed.copy(id = EditionId("removed"), seriesTitle = "Removed secret")),
        ))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Fixture Reading").performClick()
            onAllNodesWithText("Collector", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Removed (1)").performClick()
            onAllNodesWithText("Removed secret", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Show hidden titles").performClick()
            onNodeWithText("Removed secret").assertIsDisplayed()
            onNodeWithText("Close").performClick()
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Hidden").performClick()
            onNodeWithText("Collector").assertIsDisplayed()
        }
    }

    @Test
    fun hidingTheSelectedOpenCategoryRequiresANewChoiceToRevealMixedImports() {
        val mixed = collector.copy(categories = setOf(reading.id, hiddenCategory.id), importedFrom = ImportedOrigin("9", "Secret site"))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(mixed), categories = listOf(reading, hiddenCategory)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Reading").performClick()
            onNodeWithText("Fixture Reading").assertIsSelected()
            library.state.value = library.state.value.copy(categories = listOf(reading.copy(hidden = true), hiddenCategory))
            onAllNodesWithText("Collector", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Fixture Reading").performClick()
            onNodeWithText("Collector").assertIsDisplayed()
        }
    }

    @Test
    fun unhideAndRehideCannotReviveAnEarlierHiddenSelection() {
        val protected = reading.copy(hidden = true)
        val mixed = collector.copy(categories = setOf(reading.id, hiddenCategory.id), importedFrom = ImportedOrigin("9", "Secret site"))
        val state = LibraryState(loaded = true, categoriesCurrent = true, editions = listOf(mixed), categories = listOf(protected, hiddenCategory))
        val library = FakeLibrary(state)
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Reading").performClick()
            onNodeWithText("Collector").assertIsDisplayed()
            library.state.value = state.copy(categoriesCurrent = false, editions = emptyList())
            onAllNodesWithText("Collector").assertCountEquals(0)
            library.state.value = state
            onNodeWithText("Collector").assertIsDisplayed()
            library.state.value = state.copy(categories = listOf(reading, hiddenCategory))
            onAllNodesWithText("Collector", useUnmergedTree = true).assertCountEquals(0)
            library.state.value = state
            onAllNodesWithText("Collector", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Fixture Reading").performClick()
            onNodeWithText("Collector").assertIsDisplayed()
        }
    }

    @Test
    fun outsideDetailsCannotReviveAfterUnhidingAndRehidingTheCategory() {
        val state = LibraryState(loaded = true, categoriesCurrent = true, categories = listOf(hiddenCategory), outside = OutsideCounts(hidden = 1))
        val library = FakeLibrary(state)
        library.outsideCategory = hiddenCategory.id
        library.outside = { ListingPage(listOf(OutsideTitle(collector.id, "Collector", ImportedOrigin("0", null))), false) }
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Hidden").performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithText("Translated").assertIsDisplayed()
            library.state.value = state.copy(categories = listOf(hiddenCategory.copy(hidden = false)), listingVersion = 1)
            onAllNodesWithText("Translated").assertCountEquals(0)
            library.state.value = state.copy(listingVersion = 2)
            onAllNodesWithText("Translated", useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test
    fun aTransientPrivacyEditHidesAndRestoresAnEligibleCategoryDialog() {
        val edition = collector.copy(categories = emptySet(), importedFrom = ImportedOrigin("9", "Site"))
        val current = LibraryState(loaded = true, categoriesCurrent = true, editions = listOf(edition), categories = listOf(reading))
        val library = FakeLibrary(current)
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Collector").performClick()
            onNodeWithContentDescription("More actions for Collector").performClick()
            onNodeWithText("Categories…").performClick()
            onNodeWithText("Categories for Collector").assertIsDisplayed()
            library.state.value = current.copy(categoriesCurrent = false, updatingPrivacy = true, editions = emptyList(), listingVersion = 1)
            onAllNodesWithText("Categories for Collector").assertCountEquals(0)
            onNodeWithText("Your library is empty").assertDoesNotExist()
            library.state.value = current.copy(editions = listOf(edition.copy(categories = setOf(reading.id))), listingVersion = 2)
            onNodeWithText("Categories for Collector").assertIsDisplayed()
        }
    }

    /** A member title from a backup of [source]'s collection, which no link has reached. */
    private fun imported(source: SourceInstanceId?) = collector.copy(
        id = EditionId("imported"),
        seriesTitle = "Backup title",
        categories = emptySet(),
        importedFrom = ImportedOrigin("7", "Site"),
        importedSource = source,
    )

    /** The library as [LibraryScreen] shows it when the person can ask a source. */
    private fun libraryOf(vararg editions: LibraryEdition, readsSources: Boolean = false) =
        FakeLibrary(
            LibraryState(
                loaded = true, categoriesCurrent = true, editions = editions.toList(), categories = listOf(reading),
                listingVersion = 1, readsSources = readsSources,
            ),
        )

    @Test
    fun aLinkIsNotOfferedFromATitleWhoseCollectionsSourceCannotBeAsked() {
        val source = SourceInstanceId("source")
        val library = libraryOf(imported(source))
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Off), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Backup title").performClick()
            onNodeWithContentDescription("More actions for Backup title").performClick()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun changingLibraryKeepsSourcesButReturnsFromThePreviousLibrarysBackup() = runComposeUiTest {
        var library by mutableStateOf(libraryOf(standard))
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        val backups = BackupScreenTest.FakeBackups()
        setContent { RenkanApp(library = library, sources = sources, backups = backups) }
        onNodeWithText("Browse").performClick()
        onNodeWithText("Sources").performClick()
        onNodeWithContentDescription("Back to Browse").assertExists()
        library = libraryOf(collector)
        onNodeWithContentDescription("Back to Browse").performClick()
        assertEquals(listOf("pause", "browse null"), sources.calls)
        onNodeWithText("More").performClick()
        onNodeWithText("Check a backup").performClick()
        onNodeWithText("Choose a file").assertExists()
        library = libraryOf(standard)
        onNode(hasText("Library") and hasClickAction()).assertIsSelected()
        onNodeWithText("Choose a file").assertDoesNotExist()
    }

    @Test
    fun onlyLeavingSourcesCancelsTheLibraryLink() = leaveLink(LinkExit.Back)

    @Test
    fun sharedTextEndsTheLibraryLinkBeforeOpeningSearch() = leaveLink(LinkExit.SharedText)

    @Test
    fun disposingALibraryLinkLeavesAnotherWindowsLinkAlone() = leaveLink(LinkExit.Dispose)

    @Test
    fun sharedTextLeavesAnotherWindowsLibraryLinkAlone() = leaveLink(LinkExit.ShareAfterReplacement)

    @Test
    fun disposingCancelsOnlyThePendingLibraryLink() = leaveLink(LinkExit.DisposePending)

    @Test
    fun sharedTextEndsAMatchLinkAfterConfirmingTheLibraryLink() = leaveLink(LinkExit.SharedText, afterMatch = true)

    @Test
    fun backEndsAMatchLinkAfterConfirmingTheLibraryLink() = leaveLink(LinkExit.Back, afterMatch = true)

    private enum class LinkExit { Back, SharedText, ShareAfterReplacement, Dispose, DisposePending }

    private fun ComposeUiTest.startLibraryLink() {
        onNodeWithText("Backup title").performClick()
        onNodeWithContentDescription("More actions for Backup title").performClick()
        onNodeWithText("Link to its source").performClick()
    }

    private fun leaveLink(exit: LinkExit, afterMatch: Boolean = false) {
        val ready = ConfiguredSource(SourceInstanceId("source"), "Home", "https://library.example", SourceStanding.Ready, 3, "app.example")
        val title = imported(ready.id)
        val rows = libraryOf(title)
        val library = object : LocalLibrary by rows {
            override val state = LibraryPublications(rows.state.value)
        }
        val fake = SourcesScreenTest.FakeSources(SourcesState(loaded = true, sources = listOf(ready)))
        val sources = object : Sources by fake {
            private var linkFromMatch = false

            override fun linkToSource(request: PendingSourceLink) {
                linkFromMatch = false
                fake.state.value = fake.state.value.copy(link = request, browsing = Browsing(ready.id))
            }

            private fun endLink() {
                linkFromMatch = false
                checkNotNull(fake.state.value.link).agreement.end()
                fake.state.value = fake.state.value.copy(link = null)
            }

            override fun confirmLink() = endLink()

            override fun cancelLink() {
                linkFromMatch = false
                fake.state.value.link?.agreement?.end()
                fake.cancelLink()
            }

            override fun open(title: ListedTitle?, visit: Long) {
                if (linkFromMatch) endLink()
                fake.open(title, visit)
            }

            override fun browse(source: SourceInstanceId?) {
                if (linkFromMatch) endLink()
                fake.browse(source)
            }

            override fun linkMatch(editionId: EditionId) {
                check(fake.state.value.link == null && fake.state.value.browsing?.opened != null)
                linkFromMatch = true
                fake.state.value = fake.state.value.copy(link = PendingSourceLink(editionId, null, 1, Agreement()))
            }
        }
        runComposeUiTest {
            var shared by mutableStateOf<String?>(null)
            var attached by mutableStateOf(true)
            setContent {
                if (attached) RenkanApp(
                    library = library, sources = sources, darkTheme = false,
                    shared = shared, onSharedTaken = { shared = null },
                )
            }
            startLibraryLink()
            onNodeWithContentDescription("Back to sources").assertExists()
            val started = assertNotNull(sources.state.value.link)
            assertEquals(title.id, started.editionId)
            if (afterMatch || exit == LinkExit.Back) sources.open(ListedTitle("/first", "First"), sources.state.value.browsing?.visit ?: 0L)
            if (afterMatch) {
                sources.confirmLink()
                sources.open(ListedTitle("/next", "Next"), sources.state.value.browsing?.visit ?: 0L)
                sources.linkMatch(EditionId("matched"))
                onNodeWithContentDescription("Back to the list").assertExists()
                assertFalse(started.agreement.active)
            }
            val pending = assertNotNull(sources.state.value.link)
            assertEquals(if (afterMatch) EditionId("matched") else title.id, pending.editionId)
            assertTrue(pending.agreement.active)
            if (exit == LinkExit.Back) {
                onNodeWithContentDescription("Back to the list").performClick()
                if (afterMatch) {
                    assertEquals(null, sources.state.value.link)
                    assertFalse(pending.agreement.active)
                } else {
                    assertTrue(sources.state.value.link === started)
                    assertTrue(started.agreement.active)
                }
                onNodeWithContentDescription("Back to sources").performClick()
                assertEquals(null, sources.state.value.browsing)
                assertFalse("cancel link" in fake.calls)
                if (!afterMatch) {
                    assertTrue(sources.state.value.link === started)
                    assertTrue(started.agreement.active)
                }
            }
            fake.calls.clear()
            when (exit) {
                LinkExit.Back -> {
                    waitForIdle()
                    mainClock.autoAdvance = false
                    onNodeWithContentDescription("Back to library").performClick()
                    assertFalse(pending.agreement.active)
                    assertEquals(null, sources.state.value.link)
                    mainClock.autoAdvance = true
                    onNode(hasText("Library") and hasClickAction()).assertIsSelected()
                }
                LinkExit.SharedText -> {
                    shared = "Seed"
                    onNodeWithText("Seed").assertExists()
                }
                LinkExit.DisposePending -> {
                    attached = false
                    waitForIdle()
                    assertFalse(started.agreement.active)
                    assertEquals(null, fake.state.value.link)
                    assertEquals(listOf("cancel link"), fake.calls)
                    return@runComposeUiTest
                }
                LinkExit.Dispose, LinkExit.ShareAfterReplacement -> {
                    val other = pending.copy(agreement = Agreement())
                    runOnIdle {
                        fake.state.value = fake.state.value.copy(link = other)
                        if (exit == LinkExit.Dispose) attached = false else shared = "Seed"
                    }
                    waitForIdle()
                    assertFalse(pending.agreement.active)
                    assertTrue(other.agreement.active)
                    assertTrue(fake.state.value.link === other)
                    if (exit == LinkExit.Dispose) {
                        assertEquals(emptyList(), fake.calls)
                    } else {
                        onNodeWithText("Seed").assertExists()
                        assertEquals(listOf("pause", "browse null"), fake.calls.take(2))
                        assertFalse("cancel link" in fake.calls)
                    }
                    return@runComposeUiTest
                }
            }
            assertEquals(null, sources.state.value.link)
            assertFalse(pending.agreement.active)
            assertEquals(null, sources.state.value.browsing)
            if (afterMatch) {
                assertEquals(listOf("pause", "browse null"), fake.calls.take(2))
                assertFalse("cancel link" in fake.calls)
            } else {
                assertEquals(listOf("cancel link", "pause", "browse null"), fake.calls.take(3))
                assertEquals(1, fake.calls.count { it == "cancel link" })
            }
        }
    }

    @Test
    fun aLinkIsOfferedFromATitleWhoseCollectionFollowsAReadySource() {
        val source = SourceInstanceId("source")
        val library = libraryOf(imported(source))
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Backup title").performClick()
            onNodeWithContentDescription("More actions for Backup title").performClick()
            onNodeWithText("Link to its source").assertIsDisplayed()
        }
    }

    /** The outside page of one title from a backup, whose collection follows [follows] or none yet. */
    private fun outsideOf(state: LibraryState, follows: SourceInstanceId?, linked: Boolean = false): FakeLibrary {
        val library = FakeLibrary(state)
        val row = OutsideTitle(collector.id, "Collector", ImportedOrigin("7", "Site"), follows, linked)
        library.outside = { ListingPage(listOf(row), false) }
        library.opened = row
        return library
    }

    private val linkedHeader = "Linked · The other app's claims stay on its chapters."

    private fun outsideLibrary() = LibraryState(loaded = true, categoriesCurrent = true, outside = OutsideCounts(visible = 1), listingVersion = 1)

    @Test
    fun anOpenMenuWithdrawsTheLinkWhenAFileIsAttached() {
        val source = SourceInstanceId("source")
        val title = imported(source)
        val library = libraryOf(title)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Backup title").performClick()
            onNodeWithContentDescription("More actions for Backup title").performClick()
            onNodeWithText("Link to its source").assertIsDisplayed()
            library.state.value = library.state.value.copy(editions = listOf(title.copy(hasFile = true)))
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun filesOnTheOtherDeviceOfferNoSourceLink() {
        val library = libraryOf(imported(null).copy(importedFrom = ImportedOrigin("0", null)))
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(SourceInstanceId("source") to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Backup title").performClick()
            onNodeWithContentDescription("More actions for Backup title").performClick()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun aTitleWithAFileOffersNoLink() {
        val source = SourceInstanceId("source")
        // A file on the edition or on one of its chapters would be lost by a link.
        val library = libraryOf(imported(source).copy(hasFile = true))
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Backup title").performClick()
            onNodeWithContentDescription("More actions for Backup title").performClick()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun aRemovedTitleOffersNoLinkInItsDetails() {
        val source = SourceInstanceId("source")
        val removed = imported(source).copy(removedAt = Instant.fromEpochMilliseconds(1_000))
        val library = FakeLibrary(
            LibraryState(loaded = true, categoriesCurrent = true, editions = listOf(removed), categories = listOf(reading), removed = listOf(removed), listingVersion = 1),
        )
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            // The list a removed title is shown in, where it can only be restored.
            onNodeWithText("Removed (1)").performClick()
            onNodeWithContentDescription("Restore Backup title").assertIsDisplayed()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
            onNodeWithText("Close").performClick()
            onNodeWithContentDescription("More actions for Backup title").assertDoesNotExist()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun aTitleOutsideWithAFileOffersNoLink() {
        val source = SourceInstanceId("source")
        val library = outsideOf(outsideLibrary(), follows = source).also { it.opened = it.opened!!.copy(hasFile = true) }
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun aLinkIsNotOfferedOutsideWhileTheCollectionsSourceCannotBeAsked() {
        val source = SourceInstanceId("source")
        val library = outsideOf(outsideLibrary(), follows = source)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Off), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun aTitleFromABackupLinkedToASourceDoesNotSayItIsNotConnected() {
        val linked = standard.copy(sourceName = "Komga", importedFrom = ImportedOrigin("0", null))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(linked)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithText("From a backup", substring = true).assertIsDisplayed()
            onAllNodesWithText("This backup contains no pages", substring = true).assertCountEquals(0)
            onNodeWithText(linkedHeader).assertIsDisplayed()
        }
    }

    @Test
    fun aTitleFromABackupLinkedOutsideTheLibraryDoesNotSayItIsNotConnected() {
        val source = SourceInstanceId("source")
        val library = outsideOf(outsideLibrary(), follows = source, linked = true)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onAllNodesWithText("This backup contains no pages", substring = true).assertCountEquals(0)
            onNodeWithText(linkedHeader).assertIsDisplayed()
        }
    }

    @Test
    fun aTitleFromABackupWithNoLinkSaysItIsNotConnected() {
        val library = outsideOf(outsideLibrary(), follows = null)
        runComposeUiTest {
            setContent { RenkanTheme(darkTheme = false) { LibraryScreen(library) } }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithText("Not connected · This backup contains no pages.").assertIsDisplayed()
            onAllNodesWithText(linkedHeader).assertCountEquals(0)
        }
    }

    @Test
    fun aLinkIsOfferedOutsideWhenTheCollectionFollowsAReadySource() {
        val source = SourceInstanceId("source")
        val library = outsideOf(outsideLibrary(), follows = source)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithText("Link to its source").assertIsDisplayed()
        }
    }

    @Test
    fun aLinkIsOfferedOutsideWhenTheCollectionFollowsNoSourceYet() {
        val source = SourceInstanceId("source")
        val library = outsideOf(outsideLibrary(), follows = null)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            // The person picks the collection's first source, so the entry waits for one that can be asked.
            onNodeWithText("Link to its source").assertIsDisplayed()
        }
    }

    @Test
    fun anAlreadyLinkedTitleOutsideOffersNoLink() {
        val source = SourceInstanceId("source")
        val library = outsideOf(outsideLibrary(), follows = source, linked = true)
        runComposeUiTest {
            setContent {
                RenkanTheme(darkTheme = false) {
                    LibraryScreen(library, sources = mapOf(source to SourceStanding.Ready), onLinkToSource = { _, _ -> })
                }
            }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Collector").performClick()
            onAllNodesWithText("Link to its source").assertCountEquals(0)
        }
    }

    @Test
    fun anInvalidLastPageReturnsToTheFirstOutsidePage() {
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, outside = OutsideCounts(51)))
        val first = OutsideTitle(collector.id, "First", ImportedOrigin("0", null))
        library.outside = { page ->
            when {
                page == 0 -> ListingPage(listOf(first), library.state.value.outside.visible > 50)
                library.state.value.outside.visible > 50 -> ListingPage(listOf(first.copy(seriesTitle = "Last")), false)
                else -> ListingPage(emptyList(), false)
            }
        }
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            onNodeWithText("Next page").performClick()
            onNodeWithText("Last").assertIsDisplayed()
            library.state.value = library.state.value.copy(listingVersion = 1, outside = OutsideCounts(50, 1))
            onNodeWithText("First").assertIsDisplayed()
        }
    }

    @Test
    fun futureDateShowsTheLocalDayOnBothSurfacesWithoutChangingTheInstant() {
        val future = Instant.parse("2999-02-03T04:05:06Z")
        val item = entry("outside", collector, "Translated", 5).copy(readAt = future, fromBackup = true, disconnected = true)
        val imported = collector.copy(
            categories = emptySet(), importedFrom = ImportedOrigin("0", null),
            chapters = listOf(disconnected.copy(importedDate = future)),
        )
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(imported), history = listOf(item)))
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalUtcOffset provides { (-8).hours }) {
                    Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) }
                }
            }
            val date = "Future date · 2999-02-02"
            onAllNodesWithText(date, substring = true, useUnmergedTree = true).assertCountEquals(1)
            onNode(isHeading() and hasText("Collector")).performClick()
            onNodeWithText("Last read in the other app · $date", substring = true, useUnmergedTree = true).assertIsDisplayed()
        }
        assertEquals(future, library.state.value.history.single().readAt)
    }

    @Test
    fun staleOutsidePageCannotReturnAfterVisibilityChanged() {
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, outside = OutsideCounts(1)))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        library.outside = {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            returned.complete(Unit)
            ListingPage(listOf(OutsideTitle(collector.id, "Old private row", ImportedOrigin("1", null))), false)
        }
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
            waitUntil(timeoutMillis = 5000) { started.isCompleted }
            library.outside = { ListingPage(emptyList(), false) }
            library.state.value = library.state.value.copy(listingVersion = 1, outside = OutsideCounts(hidden = 1))
            try {
                onNodeWithText("Nothing here.").assertIsDisplayed()
            } finally {
                release.complete(Unit)
            }
            waitUntil(timeoutMillis = 5000) { returned.isCompleted }
            onAllNodesWithText("Old private row", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Nothing here.").assertIsDisplayed()
        }
    }

    @Test
    fun unhideWarnsBeforeMakingOutsideTitlesVisible() {
        val library = FakeLibrary(LibraryState(loaded = true, categories = listOf(hiddenCategory)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Categories").performClick()
            onNodeWithContentDescription("Unhide Fixture Hidden").performClick()
            onNodeWithText("Unhide “Fixture Hidden”?").assertIsDisplayed()
            onNodeWithText("Library · 0").assertIsDisplayed()
            onNodeWithText("Outside the library · 1").assertIsDisplayed()
            onNodeWithText("Removed · 0").assertIsDisplayed()
            onNodeWithText("Recent reading may reappear.", substring = true).assertIsDisplayed()
            onNodeWithText("Cancel").performClick()
            assertTrue(library.calls.isEmpty())
            onNodeWithContentDescription("Unhide Fixture Hidden").performClick()
            onNodeWithText("Unhide").performClick()
        }
        assertEquals(listOf("unhide hidden"), library.calls)
    }

    @Test
    fun disconnectedHistoryHasAttributionAndNoReadAction() {
        val item = entry("k2", collector, "Secret chapter", 5).copy(fromBackup = true, disconnected = true, hidden = true)
        val library = FakeLibrary(LibraryState(loaded = true, categories = listOf(hiddenCategory), history = listOf(item)))
        runComposeUiTest {
            setContent { Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }
            onAllNodesWithText("Secret chapter", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Show hidden categories").performScrollTo().performClick()
            onNodeWithText("In the other app", substring = true).assertIsDisplayed()
            onNodeWithText("Secret chapter").assertIsDisplayed()
            onAllNodes(hasText("Secret chapter") and hasClickAction()).assertCountEquals(0)
        }
    }

    @Test
    fun editionMenuFavoritesCategorizesAndRemovesAnEditionAndUndoRestoresIt() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), categories = listOf(reading)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("More actions for Standard").performClick()
            onNodeWithText("Add to favorites").performClick()
            onNodeWithContentDescription("More actions for Standard").performClick()
            onNodeWithText("Categories…").performClick()
            onNodeWithText("Categories for Standard").assertIsDisplayed()
            onNode(hasText("Fixture Reading") and hasAnyAncestor(isDialog())).assertIsOff().performClick()
            onNodeWithText("Done").performClick()
            onNodeWithContentDescription("More actions for Standard").performClick()
            onNodeWithText("Remove from library").performClick()
            library.state.value = library.state.value.copy(
                editions = emptyList(),
                removed = listOf(standard),
                notice = "Removed “Standard” from your library.",
                undoableRemoval = standard.id,
            )
            waitForIdle()

            onNodeWithText("Removed “Standard” from your library.").assertIsDisplayed()
            onNodeWithText("Undo").performClick()
        }
        assertEquals(listOf("favorite e1 true", "member e1 reading true", "remove e1", "restore e1"), library.calls)
    }

    @Test
    fun favoriteEditionSaysSoAndOffersToStopBeingOne() {
        val edition = standard.copy(favorite = true, categories = setOf(reading.id))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(edition), categories = listOf(reading)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = true) }

            onNodeWithText("Standard").performClick()
            onNodeWithText("Favorite · In Fixture Reading").assertIsDisplayed()
            onNodeWithContentDescription("More actions for Standard").performClick()
            onNodeWithText("Remove from favorites").performClick()
        }
        assertEquals(listOf("favorite e1 false"), library.calls)
    }

    @Test
    fun desktopExplainsSourcesAndKeepsCompleteDownloadsReadable() = queueTest {
        val chapter = standard.chapters.first().copy(listedBySource = true, downloadPagesChanged = true)
        val edition = standard.copy(
            sourceName = "Site", sourceId = source(), importedFrom = ImportedOrigin("7", "Site"),
            chapters = listOf(chapter.copy(download = ChapterDownload.Partial),
                chapter.copy(id = ChapterId("c2"), title = "Complete", download = ChapterDownload.Complete)),
        )
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(edition)))
        val downloads = DownloadController(db, gateway, queue, scope, canRequest = false)
        runComposeUiTest {
            setContent { RenkanApp(library = library, downloads = downloads) }
            onNodeWithText("Standard").performClick()
            onNodeWithText("Sources aren't available on this device.").assertIsDisplayed()
            onNodeWithContentDescription("Download chapters of Standard").assertDoesNotExist()
            onNodeWithContentDescription("Select Ch. 41 for download").assertDoesNotExist()
            onNode(hasText("Ch. 41") and hasClickAction()).assertDoesNotExist()
            onNode(hasText("Ch. 41") and hasText("3 pages · Partly downloaded")).assertIsDisplayed()
            onNodeWithContentDescription("More actions for Standard").performClick()
            onNodeWithText("Check for new chapters").assertDoesNotExist()
            onNodeWithText("Link to its source").assertDoesNotExist()
            onNodeWithText("Add to favorites").performClick()
            onNodeWithContentDescription("More actions for Ch. 41 in Standard").performClick()
            onNodeWithText("Use new pages").assertDoesNotExist()
            onNodeWithText("Bookmark").performClick()
            onNode(hasText("Complete") and hasText("3 pages · Downloaded")).performClick()
            onNodeWithContentDescription("Previous chapter").assertDoesNotExist()
            val reader = library.reader.value as FakeReader
            reader.view.value = ReaderView.Showing(
                pages = emptyList(), notice = null,
                problem = ReaderProblem("Damaged page", setOf(ReaderAction.DownloadAgain, ReaderAction.Retry)),
            )
            onNodeWithText("Damaged page").assertIsDisplayed()
            onNodeWithText("Download again").assertDoesNotExist()
            onNodeWithText("Retry").performClick()
            assertEquals(1, reader.retries)
        }
        assertEquals(listOf("favorite e1 true", "bookmark c1 true", "open c2"), library.calls)
    }

    @Test
    fun desktopExplainsAnImportedSourceOutsideTheLibraryAndKeepsFileLinking() = runComposeUiTest {
        val library = outsideOf(outsideLibrary(), follows = null)
        setContent { RenkanTheme(darkTheme = false) { LibraryScreen(library) } }
        onNodeWithText("Outside the library", substring = true).performScrollTo().performClick()
        onNodeWithText("Collector").performClick()
        onNodeWithText("Sources aren't available on this device.").assertIsDisplayed()
        onNodeWithText("Link to its source").assertDoesNotExist()
        onNodeWithContentDescription("More actions for Translated in Collector").performScrollTo().performClick()
        onNodeWithText("Link a file…").performClick()
        assertEquals(listOf("link file outside 1"), library.calls)
    }

    @Test
    fun historyDistinguishesListedChaptersFromFilesEvenOutsideTheLibrary() = runComposeUiTest {
        val entries = listOf(
            entry("c1", standard, "Source", 0).copy(imported = true, unlisted = false),
            entry("c2", standard, "Kept", 1).copy(unlisted = false, downloaded = true),
            entry("c3", standard, "File", 2).copy(imported = true),
        )
        val library = FakeLibrary(LibraryState(loaded = true, history = entries), unlisted = standard)
        setContent { Box(Modifier.size(400.dp, 800.dp)) { RenkanApp(library = library) } }
        onNodeWithText("History").performClick()
        onNode(hasText("Source") and hasClickAction()).assertDoesNotExist()
        onNode(hasText("Source") and hasText("Sources aren't available on this device.", substring = true)).assertIsDisplayed()
        onNode(hasText("Kept") and hasClickAction()).assertIsDisplayed()
        onNode(hasText("File") and hasClickAction()).assertIsDisplayed()
        library.state.value = library.state.value.copy(readsSources = true)
        onNodeWithText("Source").performClick()
        assertEquals(listOf("open c1"), library.calls)
    }

    @Test
    fun chapterRowsSayWhatIsDownloadedAndADownloadThatNeedsNewPagesCanUseThem() {
        val chapters = standard.chapters
        val edition = standard.copy(
            sourceName = "Site",
            chapters = listOf(
                chapters[0].copy(download = ChapterDownload.Complete),
                chapters[1].copy(failedPages = 0, download = ChapterDownload.Partial),
                chapters[0].copy(id = ChapterId("c5"), title = "Ch. 45", downloadPagesChanged = true, download = ChapterDownload.Complete),
                chapters[0].copy(id = ChapterId("c6"), title = "Ch. 46", downloadPagesChanged = true, download = ChapterDownload.Complete, unlisted = true),
            ),
        )
        val library = FakeLibrary(LibraryState(loaded = true, readsSources = true, editions = listOf(edition)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNode(hasText("Ch. 41") and hasText("3 pages · Downloaded")).assertIsDisplayed()
            onNodeWithText("14 pages · Partly downloaded").assertIsDisplayed()
            onNodeWithText("3 pages · Its source has new pages to download").assertIsDisplayed()
            onNodeWithContentDescription("More actions for Ch. 41 in Standard").performClick()
            onAllNodesWithText("Use new pages").assertCountEquals(0)
            onNodeWithText("Bookmark").performClick()
            onNodeWithContentDescription("More actions for Ch. 45 in Standard").performClick()
            onNodeWithText("Use new pages").performClick()
            // A source that no longer lists the chapter is asked nothing of it, so its new pages aren't offered.
            onNode(hasText("Ch. 46") and hasText("3 pages · Downloaded")).assertIsDisplayed()
            onNodeWithContentDescription("More actions for Ch. 46 in Standard").performClick()
            onAllNodesWithText("Use new pages").assertCountEquals(0)
        }
        assertEquals(listOf("bookmark c1 true", "new download pages c5"), library.calls)
    }

    @Test
    fun aDisconnectedChapterInTheHistoryOpensOnceItIsDownloaded() {
        val opened = mutableListOf<ChapterId>()
        val entries = listOf(
            entry("c1", standard, "Ch. 41", minutesAgo = 0).copy(disconnected = true, downloaded = true),
            entry("c2", standard, "Ch. 42", minutesAgo = 5).copy(disconnected = true),
        )
        runComposeUiTest {
            setContent { History(entries, heading = true, onOpen = { opened += it }) }

            onNodeWithText(" · Just now · Downloaded", substring = true).assertIsDisplayed()
            onNodeWithText("Ch. 41").performClick()
            onNodeWithText("Ch. 42").performClick()
        }
        assertEquals(listOf(ChapterId("c1")), opened)
    }

    @Test
    fun aChapterItsSourceNoLongerListsOpensFromTheHistoryOnlyOnceItIsDownloaded() {
        val opened = mutableListOf<ChapterId>()
        val entries = listOf(
            entry("c1", standard, "Ch. 41", minutesAgo = 0).copy(unlisted = true, downloaded = true),
            entry("c2", standard, "Ch. 42", minutesAgo = 5).copy(unlisted = true),
        )
        runComposeUiTest {
            setContent { History(entries, heading = true, onOpen = { opened += it }) }

            onNodeWithText(" · Just now · Downloaded", substring = true).assertIsDisplayed()
            onNodeWithText(" · 5 minutes ago · No longer listed", substring = true).assertIsDisplayed()
            onNodeWithText("Ch. 41").performClick()
            onNodeWithText("Ch. 42").performClick()
        }
        assertEquals(listOf(ChapterId("c1")), opened)
    }

    @Test
    fun chapterMenuMarksReadAndUnreadAndBookmarks() {
        val chapters = standard.chapters
        val edition = standard.copy(chapters = listOf(chapters[0].copy(read = true, bookmarked = true), chapters[1].copy(started = true)))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(edition)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithText("3 pages · Read · Bookmarked").assertIsDisplayed()
            onNodeWithText("14 pages · 2 can't be shown · In progress").assertIsDisplayed()
            onNodeWithContentDescription("More actions for Ch. 41 in Standard").performClick()
            onAllNodesWithText("Mark as read").assertCountEquals(0)
            onNodeWithText("Mark as unread").performClick()
            onNodeWithContentDescription("More actions for Ch. 41 in Standard").performClick()
            onNodeWithText("Remove bookmark").performClick()
            onNodeWithContentDescription("More actions for Ch. 42 in Standard").performClick()
            onNodeWithText("Mark as read").performClick()
            onNodeWithContentDescription("More actions for Ch. 42 in Standard").performClick()
            onNodeWithText("Mark as unread").assertIsDisplayed()
            onNodeWithText("Bookmark").performClick()
        }
        assertEquals(listOf("unread c1", "bookmark c1 false", "read c2", "bookmark c2 true"), library.calls)
    }

    @Test
    fun chapterWithoutPagesOffersABookmarkAndNoReading() {
        val unresolved = standard.chapters[0].copy(pageCount = 0, availability = ChapterAvailability.Unresolved, revision = null)
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard.copy(chapters = listOf(unresolved), sourceName = "Komga"))))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithText("From Komga").assertIsDisplayed()
            onNode(hasText("Ch. 41") and hasText("Pages not loaded")).assertIsDisplayed()
            onAllNodes(hasText("Ch. 41") and hasClickAction()).assertCountEquals(0)
            onNodeWithContentDescription("More actions for Ch. 41 in Standard").performClick()
            onAllNodesWithText("Mark as read").assertCountEquals(0)
            onNodeWithText("Bookmark").performClick()
        }
        assertEquals(listOf("bookmark c1 true"), library.calls)
    }

    @Test
    fun aListedChapterOfAnImportedTitleWithoutPagesShowsTheOtherAppsClaimAndNoConnectionState() {
        val listed = LibraryChapter(
            ChapterId("listed-chapter"), "Ch. 50", pageCount = 0, failedPages = 0, ChapterAvailability.Unresolved, revision = null,
            translation = "A", number = "50", claim = ImportedReadingFacts(true, lastPage = 5), importedDate = Instant.parse("2023-11-14T23:30:00Z"), imported = true,
            group = ChapterGroup.Listed,
        )
        val library = FakeLibrary(
            LibraryState(loaded = true, editions = listOf(standard.copy(chapters = listOf(listed), sourceName = "Komga", importedFrom = ImportedOrigin("0", null)))),
        )
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalUtcOffset provides { 5.hours + 30.minutes }) {
                    RenkanApp(library = library, darkTheme = false)
                }
            }

            onNodeWithText("Standard").performClick()
            // The chapter says nothing about a connection, and still says what the other app claimed.
            onAllNodes(hasText("Ch. 50") and hasText("Not connected", substring = true)).assertCountEquals(0)
            onNode(hasText("Ch. 50") and hasText("Chapter 50", substring = true)).assertIsDisplayed()
            onNodeWithText("Read in the other app", substring = true).assertIsDisplayed()
            onNodeWithText("Page 6 in the other app", substring = true).assertIsDisplayed()
            onNodeWithText("Last read in the other app · 2023-11-15", substring = true).assertIsDisplayed()
            onNodeWithText("Pages not loaded", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun editionSaysWhyItsOwnSourceCannotBeUsedAndStaysAsItWas() {
        val chapters = listOf(standard.chapters[0].copy(availability = ChapterAvailability.Unchecked, bookmarked = true), standard.chapters[1].copy(pageCount = 0, failedPages = 0, availability = ChapterAvailability.Unresolved, revision = null))
        val home = standard.copy(chapters = chapters, sourceName = "Komga", sourceId = SourceInstanceId("home"))
        val work = home.copy(id = EditionId("e3"), chapters = emptyList(), sourceId = SourceInstanceId("work"))
        val local = standard.copy(id = EditionId("e4"), chapters = listOf(standard.chapters[2].copy(id = ChapterId("l3"))))
        val ready = ConfiguredSource(home.sourceId!!, "Komga", "https://library.example", SourceStanding.Ready, 1, "app.example")
        val other = SourceStanding.OtherExtension(SourceOrigin(RepositoryId("r"), Sha256("ab".repeat(32))), "https://new.example/index.pb", "https://old.example/index.pb")
        val said = mapOf(
            SourceStanding.Off to "Komga is off",
            SourceStanding.OffWithoutExtension to "Komga is off, and its extension",
            SourceStanding.ExtensionMissing to "The extension for Komga isn't installed",
            SourceStanding.ExtensionDamaged to "The extension for Komga is damaged",
            SourceStanding.ExtensionUnreadable to "couldn't read the extension for Komga",
            SourceStanding.KeyMissing to "Renkan needs the key for Komga",
            other to "isn't the one Komga was set up with",
        )
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(home, local, work), readsSources = true))
        val sources = SourcesScreenTest.FakeSources(SourcesState())
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false, sources = sources) }

            onAllNodesWithText("Standard")[1].performClick()
            onNodeWithText("Can't open the file").assertIsDisplayed()
            onNodeWithText("Back to editions").performClick()
            onAllNodesWithText("Standard")[0].performClick()
            // Until the sources are known, nothing is said about them.
            onAllNodesWithText("Sources.", substring = true).assertCountEquals(0)
            for ((standing, text) in said) {
                sources.state.value = SourcesState(loaded = true, sources = listOf(ready.copy(standing = standing), ready.copy(id = work.sourceId!!)))
                onNode(hasText(text, substring = true) and hasText("under Sources.", substring = true)).assertIsDisplayed()
                onAllNodesWithText("Sources.", substring = true).assertCountEquals(1)
                onNode(hasText("Ch. 41") and hasText("3 pages", substring = true)).assertIsDisplayed()
                onNode(hasText("Ch. 42") and hasText("Pages not loaded")).assertIsDisplayed()
            }
            // Nothing under Sources would help with these.
            for ((standing, text) in mapOf(SourceStanding.RuntimeUnsupported to "The extension for Komga uses the Keiyoushi Runtime", SourceStanding.ExtensionsUnavailable to "couldn't check its extensions")) {
                sources.state.value = SourcesState(loaded = true, sources = listOf(ready.copy(standing = standing), ready.copy(id = work.sourceId!!)))
                onNodeWithText(text, substring = true).assertIsDisplayed()
                for (word in listOf("Sources.", "nstall", "pdate")) onAllNodes(hasText(text, substring = true) and hasText(word, substring = true)).assertCountEquals(0)
                onNode(hasText("Ch. 41") and hasText("3 pages", substring = true)).assertIsDisplayed()
            }
            onNode(hasText("Ch. 41") and hasClickAction()).performClick()
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("couldn't check its extensions", substring = true).assertIsDisplayed()
            sources.state.value = SourcesState(loaded = true, sources = listOf(ready, ready.copy(id = work.sourceId!!)))
            onNode(hasText("Ch. 41") and hasText("3 pages", substring = true)).assertIsDisplayed()
            for (text in said.values + "couldn't check its extensions" + "Sources.") onAllNodesWithText(text, substring = true).assertCountEquals(0)
        }
        assertEquals(listOf("open c1", "close"), library.calls)
        assertEquals(emptyList(), sources.calls)
    }

    @Test
    fun chaptersOfALongTitleAreLaidOutOnlyAsTheyAreReached() {
        val chapters = List(3_000) { LibraryChapter(ChapterId("n$it"), "Part $it", pageCount = 0, failedPages = 0, ChapterAvailability.Unresolved, revision = null) }
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard.copy(chapters = chapters, sourceName = "Komga"), collector)))
        runComposeUiTest {
            setContent { Box(Modifier.size(400.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onNodeWithText("Standard").performClick()
            onNodeWithText("Part 0").assertIsDisplayed()
            onAllNodesWithText("Part 2999").assertCountEquals(0)
            onNode(hasScrollToNodeAction()).performScrollToIndex(2 + chapters.size)
            onNodeWithText("Part 2999").assertIsDisplayed()
            onNode(hasScrollToNodeAction()).performScrollToIndex(0)
            onNodeWithText("Back to editions").performClick()
            onAllNodesWithText("Part 0").assertCountEquals(0)
            onNode(isHeading() and hasText("Collector")).assertIsDisplayed()
        }
    }

    @Test
    fun editionMenuOpensFromTheKeyboard() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("More actions for Standard").requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Add to favorites").assertIsDisplayed()
        }
    }

    @Test
    fun wideLibraryShowsRecentReadingBesideTheEditionsAndOpensAChapterFromIt() {
        val history = listOf(entry("c2", standard, "Ch. 42", minutesAgo = 5), entry("c1", standard, "Ch. 41", minutesAgo = 60 * 50))
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), history = history))
        runComposeUiTest {
            setContent { Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onNode(isHeading() and hasText("Recently read")).assertIsDisplayed()
            onNodeWithText(" · 2 days ago", substring = true).assertIsDisplayed()
            onNode(hasText("Ch. 42") and hasText("Standard") and hasText(" · 5 minutes ago", substring = true)).performClick()
        }
        assertEquals(listOf("open c2"), library.calls)
    }

    @Test
    fun historyShowsRecentReadingOnCompactScreens() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), history = listOf(entry("c2", standard, "Ch. 42", minutesAgo = 0))))
        runComposeUiTest {
            setContent { Box(Modifier.size(400.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onAllNodesWithText(" · Just now", substring = true).assertCountEquals(0)
            onNode(isHeading() and hasText("Standard")).assertIsDisplayed()
            onNodeWithText("History").performClick()
            onAllNodes(isHeading() and hasText("Standard")).assertCountEquals(0)
            onNode(hasText("Ch. 42") and hasText("Standard") and hasText(" · Just now", substring = true)).performClick()
        }
        assertEquals(listOf("open c2"), library.calls)
    }

    @Test
    fun emptyLibraryStillOpensAndLeavesChaptersReadWithoutAddingTheirTitle() {
        val unadded = standard.copy(sourceName = "Komga")
        for ((width, tabs) in listOf(400.dp to true, 1000.dp to false)) {
            val library = FakeLibrary(LibraryState(loaded = true, history = listOf(entry("c2", unadded, "Ch. 42", minutesAgo = 5)), readsSources = true), unlisted = unadded)
            runComposeUiTest {
                setContent { Box(Modifier.size(width, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

                onNode(isHeading() and hasText("Your library is empty")).assertIsDisplayed()
                onNodeWithText("Add CBZ file").assertIsDisplayed()
                onAllNodes(isHeading() and hasText("Standard")).assertCountEquals(0)
                onAllNodesWithText("Every edition is in a hidden category", substring = true).assertCountEquals(0)
                onAllNodesWithText("Favorites").assertCountEquals(0)
                if (tabs) onNodeWithText("History").performClick()
                onNode(hasText("Ch. 42") and hasText("Standard") and hasText(" · 5 minutes ago", substring = true)).performClick()
                waitForIdle()
                onNodeWithContentDescription("Next chapter").performClick()
                waitForIdle()
                assertEquals(ChapterId("c3"), library.reader.value?.chapterId)
            }
            assertEquals(listOf("open c2", "next c2"), library.calls)
        }
    }

    @Test
    fun emptyReadingHistorySaysWhatWillAppear() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = true) } }

            onNodeWithText("Chapters you read appear here.").assertIsDisplayed()
        }
    }

    @Test
    fun editionsOfAHiddenCategoryAppearOnlyOnceThatCategoryIsChosen() {
        val library = FakeLibrary(
            LibraryState(
                loaded = true,
                editions = listOf(standard.copy(categories = setOf(reading.id)), collector),
                categories = listOf(reading, hiddenCategory),
                history = listOf(entry("k2", collector, "Ch. 42", minutesAgo = 3)),
            ),
        )
        runComposeUiTest {
            setContent { Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onNode(isHeading() and hasText("Standard")).assertIsDisplayed()
            onAllNodes(isHeading() and hasText("Collector")).assertCountEquals(0)
            onAllNodesWithText("Fixture Hidden").assertCountEquals(0)
            onAllNodes(hasText("Collector") and hasText("3 minutes ago", substring = true)).assertCountEquals(0)
            onNodeWithText("History").performClick()
            onAllNodes(hasText("Collector") and hasText("3 minutes ago", substring = true)).assertCountEquals(0)
            onNode(hasText("Library") and hasClickAction()).performClick()
            onNodeWithText("Favorites").performClick()
            onNodeWithText("No favorites here yet. Add one from an edition's menu.").assertIsDisplayed()

            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Hidden").performClick()
            onNode(isHeading() and hasText("Collector")).assertIsDisplayed()
            onAllNodes(isHeading() and hasText("Standard")).assertCountEquals(0)
            onNode(hasText("Collector") and hasText("3 minutes ago", substring = true)).assertIsDisplayed()
            onNodeWithText("History").performClick()
            onNode(hasText("Collector") and hasText("3 minutes ago", substring = true)).assertIsDisplayed()
            onNode(hasText("Library") and hasClickAction()).performClick()
            onNodeWithText("Fixture Hidden").assertIsSelected()
        }
    }

    @Test
    fun chosenHiddenCategoryIsStillChosenAfterReadingAChapter() {
        val library = FakeLibrary(
            LibraryState(loaded = true, editions = listOf(standard, collector), categories = listOf(reading, hiddenCategory)),
        )
        runComposeUiTest {
            setContent { Box(Modifier.size(1000.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onNodeWithText("Show hidden categories").performClick()
            onNodeWithText("Fixture Hidden").performClick()
            onNodeWithText("Collector").performClick()
            onNodeWithText("Ch. 42").performClick()
            onNodeWithContentDescription("Back to library").performClick()

            onNodeWithText("Show hidden categories").assertIsSelected()
            onNodeWithText("Fixture Hidden").assertIsSelected()
            onAllNodes(isHeading() and hasText("Collector")).assertCountEquals(2)
            onAllNodes(isHeading() and hasText("Standard")).assertCountEquals(0)
        }
        assertEquals(listOf("open k2", "close"), library.calls)
    }

    @Test
    fun compactLibraryStaysOnHistoryAfterReadingAChapterFromIt() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), history = listOf(entry("c2", standard, "Ch. 42", minutesAgo = 0))))
        runComposeUiTest {
            setContent { Box(Modifier.size(400.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onNodeWithText("History").performClick()
            onNode(hasText("Ch. 42") and hasText("Standard") and hasText(" · Just now", substring = true)).performClick()
            onNodeWithContentDescription("Back to library").performClick()

            onNodeWithText("History").assertIsSelected()
            onNode(hasText("Ch. 42") and hasText("Standard") and hasText(" · Just now", substring = true)).assertIsDisplayed()
            onAllNodes(isHeading() and hasText("Standard")).assertCountEquals(0)
        }
        assertEquals(listOf("open c2", "close"), library.calls)
    }

    @Test
    fun categoriesAreCreatedRenamedHiddenAndDeletedFromTheirDialog() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), categories = listOf(reading)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Categories").performClick()
            onNodeWithText("Add category").performClick()
            onNode(hasSetTextAction()).performTextInput("Later")
            onNodeWithText("Add").performClick()
            onNodeWithContentDescription("Hide Fixture Reading").assertHeightIsAtLeast(48.dp).performClick()
            onNodeWithContentDescription("Rename Fixture Reading").performClick()
            onNode(hasSetTextAction()).performTextReplacement("Now reading")
            onNodeWithText("Rename").performClick()
            onNodeWithContentDescription("Delete Fixture Reading").performClick()
            onNodeWithText("Titles stay in or outside your library as before.").assertIsDisplayed()
            onNodeWithText("Delete").performClick()
            onNodeWithText("Done").performClick()
        }
        assertEquals(listOf("create Later", "hide reading true", "rename reading Now reading", "delete reading"), library.calls)
    }

    @Test
    fun categoryNamesAlreadyTakenAreRefusedInTheDialogKeepingWhatWasTyped() {
        val later = LibraryCategory(CategoryId("later"), "Later", hidden = false)
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), categories = listOf(reading, later)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Categories").performClick()
            onNodeWithText("Add category").performClick()
            onNode(hasSetTextAction()).performTextInput(" fixture reading ")
            onNodeWithText("A category with this name already exists.").assertIsDisplayed()
            onNodeWithText("Add").assertIsNotEnabled()
            onNode(hasSetTextAction() and hasText(" fixture reading ")).assertIsDisplayed()

            onNodeWithText("Cancel").performClick()
            onNodeWithContentDescription("Rename Fixture Reading").performClick()
            onNodeWithText("Rename").assertIsNotEnabled()
            onNode(hasSetTextAction()).performTextReplacement("later")
            onNodeWithText("A category with this name already exists.").assertIsDisplayed()
            onNodeWithText("Rename").assertIsNotEnabled()
            onNode(hasSetTextAction()).performTextReplacement("fixture reading")
            onAllNodesWithText("A category with this name already exists.").assertCountEquals(0)
            onNodeWithText("Rename").performClick()
        }
        assertEquals(listOf("rename reading fixture reading"), library.calls)
    }

    @Test
    fun noticeAndUndoStayInViewWhereverTheLibraryIsScrolled() {
        val editions = (1..12).map { n ->
            standard.copy(id = EditionId("s$n"), seriesTitle = "Series $n", chapters = standard.chapters.map { it.copy(id = ChapterId("s$n-${it.id.value}")) })
        }
        val library = FakeLibrary(
            LibraryState(
                loaded = true,
                editions = editions.drop(1),
                removed = editions.take(1),
                notice = "Removed “Series 1” from your library.",
                undoableRemoval = editions[0].id,
            ),
        )
        runComposeUiTest {
            setContent { Box(Modifier.size(400.dp, 800.dp)) { RenkanApp(library = library, darkTheme = false) } }

            onNode(hasScrollToNodeAction()).performScrollToNode(isHeading() and hasText("Series 12"))
            onNodeWithText("Removed “Series 1” from your library.").assertIsDisplayed()
            onNodeWithText("Undo").assertIsDisplayed()
            onNodeWithText("History").performClick()
            onNodeWithText("Removed “Series 1” from your library.").assertIsDisplayed()
            onNodeWithText("Undo").performClick()
        }
        assertEquals(listOf("restore s1"), library.calls)
    }

    @Test
    fun removedListPromisesFilesOnlyForEditionsThatHaveThem() {
        val remote = collector.copy(sourceName = "Komga")
        val local = "Files stay on this device. Renkan keeps access to them and their reading data, so you can restore these editions."
        val expected = mapOf(
            listOf(standard) to local,
            listOf(remote) to "Renkan keeps their reading data, so you can restore these editions. Nothing changes at their sources.",
            listOf(standard, remote) to "Files you added stay on this device, and Renkan keeps access to them. Nothing changes at the source of " +
                "other editions. Renkan keeps the reading data of all of them, so you can restore these editions.",
        )
        for ((removed, text) in expected) {
            runComposeUiTest {
                setContent { RenkanApp(library = FakeLibrary(LibraryState(loaded = true, removed = removed)), darkTheme = false) }
                onNodeWithText("Removed (${removed.size})").performClick()
                onNodeWithText(text).assertIsDisplayed()
            }
        }
    }

    @Test
    fun removedEditionsCanBeRestoredFromTheirListEvenWhenTheLibraryIsOtherwiseEmpty() {
        val library = FakeLibrary(LibraryState(loaded = true, removed = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNode(isHeading() and hasText("Your library is empty")).assertIsDisplayed()
            onNodeWithText("Removed (1)").performClick()
            onNodeWithText("Files stay on this device", substring = true).assertIsDisplayed()
            onNodeWithContentDescription("Restore Standard").performClick()
        }
        assertEquals(listOf("restore e1"), library.calls)
    }

    @Test
    fun removingAndRestoringWaitForTheRunningAction() {
        val library = FakeLibrary(
            LibraryState(loaded = true, editions = listOf(collector.copy(categories = emptySet())), removed = listOf(standard), activity = LibraryActivity.Checking),
        )
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Collector").performClick()
            onNodeWithContentDescription("More actions for Collector").performClick()
            onNodeWithText("Remove from library").assertIsNotEnabled()
            onNodeWithText("Add to favorites").performClick()
            onNodeWithText("Removed (1)").performClick()
            onNodeWithContentDescription("Restore Standard").assertIsNotEnabled()
        }
        assertEquals(listOf("favorite e2 true"), library.calls)
    }

    @Test
    fun actionsWaitForRemovalsAndRestoresBeingSavedWhileMoreCanBeAskedFor() {
        val library = FakeLibrary(
            LibraryState(
                loaded = true,
                editions = listOf(standard),
                hasLocalFiles = true,
                removed = listOf(collector),
                notice = "Removed “Collector” from your library.",
                undoableRemoval = collector.id,
                savingEditionChange = true,
            ),
        )
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Add CBZ file").assertIsNotEnabled()
            onNodeWithText("Add folder").assertIsNotEnabled()
            onNodeWithText("Rescan").assertIsNotEnabled()
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Relink Ch. 43").assertIsNotEnabled()
            onNodeWithText("Undo").assertIsEnabled().performClick()
            onNodeWithContentDescription("More actions for Standard").performClick()
            onNodeWithText("Remove from library").assertIsEnabled().performClick()
            onNodeWithText("Removed (1)").performClick()
            onNodeWithContentDescription("Restore Collector").assertIsEnabled().performClick()
            onNodeWithText("Close").performClick()

            library.state.value = library.state.value.copy(savingEditionChange = false)
            waitForIdle()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Add CBZ file").performClick()
            onNodeWithText("Add folder").performClick()
            onNodeWithText("Rescan").performClick()
            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("Relink Ch. 43").performClick()
        }
        assertEquals(listOf("restore e2", "remove e1", "restore e2", "addFile", "addFolder", "rescan", "relink c3"), library.calls)
    }

    @Test
    fun emptyLibraryOffersItsActionsOnceARestoreIsSaved() {
        val library = FakeLibrary(LibraryState(loaded = true, removed = listOf(standard), savingEditionChange = true))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Add CBZ file").assertIsNotEnabled()
            onNodeWithText("Add folder").assertIsNotEnabled()
            library.state.value = library.state.value.copy(savingEditionChange = false)
            waitForIdle()
            onNodeWithText("Add CBZ file").performClick()
            onNodeWithText("Add folder").performClick()
        }
        assertEquals(listOf("addFile", "addFolder"), library.calls)
    }

    @Test
    fun openChapterOffersRescanAndRelinkOnceRemovalsAndRestoresAreSaved() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 43").performClick()
            (library.reader.value as FakeReader).view.value = ReaderView.Showing(
                pages = emptyList(),
                notice = null,
                problem = ReaderProblem("Page 2: Renkan couldn't read this page.", setOf(ReaderAction.Relink, ReaderAction.Rescan)),
            )
            library.state.value = library.state.value.copy(savingEditionChange = true)
            waitForIdle()

            onNodeWithText("Rescan").assertIsNotEnabled()
            onNodeWithText("Relink").assertIsNotEnabled()
            library.state.value = library.state.value.copy(savingEditionChange = false)
            waitForIdle()
            onNodeWithText("Rescan").performClick()
            onNodeWithText("Relink").performClick()
        }
        assertEquals(listOf("open c3", "rescan", "relink c3"), library.calls)
    }

    @Test
    fun chapterOpenedInPlaceOfAnotherGetsTheViewSizeAndTheKeyboard() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 41").performClick()
            val first = library.reader.value as FakeReader
            first.view.value = ReaderView.Showing(pages = emptyList(), notice = null)
            waitForIdle()
            onNodeWithContentDescription("Previous chapter").assertIsNotEnabled()

            onNodeWithContentDescription("Next chapter").performClick()
            waitForIdle()
            val second = library.reader.value as FakeReader
            second.view.value = ReaderView.Showing(pages = emptyList(), notice = null)
            waitForIdle()
            val left = first.scrolls.size to first.settles
            onRoot().performTouchInput { swipeUp() }
            waitForIdle()
            val swiped = second.scrolls.size to second.settles
            onRoot().performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()

            assertEquals("Ch. 42", second.title)
            assertTrue(second.viewports.isNotEmpty(), "The chapter opened in place of another never learned the view's size.")
            assertEquals(left, first.scrolls.size to first.settles, "The chapter that was left still moved or settled.")
            assertTrue(swiped.first > 0 && swiped.second > 0, "The swipe did not move and settle the chapter opened in place of another: $swiped")
            assertTrue(second.scrolls.size > swiped.first, "The chapter opened in place of another did not get the keyboard.")
        }
        assertEquals(listOf("open c1", "next c1"), library.calls)
    }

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
                onAllNodes(hasClickAction() and !hasText("Library") and !hasText("History")).assertCountEquals(2)
            }
            assertEquals(listOf("addFile", "addFolder"), library.calls)
        }
    }

    @Test
    fun libraryListsChaptersWithTheirStateAndRelinkForUnavailableOnes() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), hasLocalFiles = true, notice = "Added 4 chapters."))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNode(isHeading() and hasText("Standard")).assertIsDisplayed()
            onNodeWithText("Standard").performClick()
            onNodeWithText("3 pages").assertIsDisplayed()
            onNodeWithText("14 pages · 2 can't be shown").assertIsDisplayed()
            onNodeWithText("Can't open the file").assertIsDisplayed()
            onNodeWithText("Pages changed. Rescan to update.").assertIsDisplayed()
            onNodeWithText("Added 4 chapters.").assertIsDisplayed()
            onNodeWithContentDescription("Relink Ch. 43").performClick()
            onNodeWithContentDescription("Relink Ch. 44").performClick()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Rescan").performClick()
            onNodeWithText("Add CBZ file").performClick()
            onNodeWithText("Add folder").performClick()
        }
        assertEquals(listOf("relink c3", "relink c4", "rescan", "addFile", "addFolder"), library.calls)
    }

    @Test
    fun runningActionCanBeCancelledAndBlocksOtherActions() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), hasLocalFiles = true, activity = LibraryActivity.Checking))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = true) }

            onNodeWithText("Checking files…").assertIsDisplayed()
            onNodeWithText("Add CBZ file").assertIsNotEnabled()
            onNodeWithText("Add folder").assertIsNotEnabled()
            onNodeWithText("Rescan").assertIsNotEnabled()
            onNodeWithText("Standard").performClick()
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
    fun escapeAnswersNoToTheQuestionWithoutLeavingTheOpenEdition() {
        val answers = mutableListOf<Boolean>()
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Standard").performClick()
            onNodeWithText("Ch. 43").assertIsDisplayed()
            library.state.value = library.state.value.copy(
                activity = LibraryActivity.Relinking,
                question = LibraryQuestion("Use these pages?", "They don't match.", "Use new pages", "Keep current") { answers += it },
            )
            onNodeWithText("Keep current").assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.Escape) }
            runOnIdle { assertEquals(listOf(false), answers) }
            library.state.value = library.state.value.copy(activity = null, question = null)
            onNodeWithText("Use these pages?").assertDoesNotExist()
            onNodeWithText("Ch. 43").assertIsDisplayed()
        }
    }

    @Test
    fun escapeAnswersNoToTheQuestionOverTheLibrary() {
        val answers = mutableListOf<Boolean>()
        val question = LibraryQuestion("Use these pages?", "They don't match.", "Use new pages", "Cancel") { answers += it }
        val library = FakeLibrary(
            LibraryState(loaded = true, editions = listOf(standard), activity = LibraryActivity.Relinking, question = question),
        )
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Use new pages").assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.Escape) }
        }
        assertEquals(listOf(false), answers)
    }

    @Test
    fun chapterOpenFromTheLibraryOffersItsRelinkAndRescanAndAsksTheLibrarysQuestionAboveIt() {
        val answers = mutableListOf<Boolean>()
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }
            onNodeWithText("Standard").performClick()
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

            onNodeWithText("Standard").performClick()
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
            chapters = listOf(LibraryChapter(ChapterId("c5"), "Ch. 45", pageCount = 3, failedPages = 1, ChapterAvailability.Unverified, revision = r1)),
        )
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(edition)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithText("3 pages · 1 can't be shown · Not fully checked").assertIsDisplayed()
            onAllNodesWithText("Relink").assertCountEquals(0)
        }
    }

    @Test
    fun onlyNavigationIsAvailableBeforeTheLibraryIsRead() {
        runComposeUiTest {
            setContent { RenkanApp(library = FakeLibrary(LibraryState()), darkTheme = false) }

            onAllNodesWithText("Your library is empty").assertCountEquals(0)
            onNode(hasClickAction() and hasText("Library")).assertIsSelected()
            onNode(hasClickAction() and hasText("History")).assertIsDisplayed()
            onAllNodes(hasClickAction()).assertCountEquals(2)
        }
    }

    @Test
    fun choosingAChapterOpensItAndBackReturnsToTheLibrary() {
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), hasLocalFiles = true, activity = LibraryActivity.Checking))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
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

    private val longNotice = "Removed “${"W".repeat(210)}” from your library. Its files stay on this device, and Renkan keeps access to them " +
        "and their reading data so you can restore it."

    @Test
    fun longNoticeLeavesUndoHistoryAndTheLibraryReachableInAShortWindowAtLargeText() {
        for (fontScale in listOf(1f, 2f)) {
            val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard), notice = longNotice, undoableRemoval = EditionId("other")))
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                        Box(Modifier.size(360.dp, 360.dp)) { RenkanApp(library = library, darkTheme = false) }
                    }
                }

                onNodeWithText("Undo").assertIsDisplayed()
                onNodeWithText("History").assertIsDisplayed()
                onNodeWithText("Add folder").assertIsDisplayed()
                onNodeWithText("Show all").performClick()
                onNode(hasText(longNotice) and hasAnyAncestor(isDialog())).assertIsDisplayed()
                onNodeWithText("Close").performClick()
                onNodeWithText("Undo").performClick()
                onNodeWithText("History").performClick()
                onNodeWithText("Chapters you read appear here.").assertIsDisplayed()
            }
            assertEquals(listOf("restore other"), library.calls)
        }
    }

    @Test
    fun longNoticeAfterRemovingTheOnlyEditionKeepsUndoInViewInAShortWindow() {
        val library = FakeLibrary(LibraryState(loaded = true, removed = listOf(standard), notice = longNotice, undoableRemoval = standard.id))
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    Box(Modifier.size(360.dp, 360.dp)) { RenkanApp(library = library, darkTheme = false) }
                }
            }

            onNodeWithText("Undo").assertIsDisplayed().performClick()
        }
        assertEquals(listOf("restore e1"), library.calls)
    }

    @Test
    fun outcomeOfAChangeIsShownWhileAnActionRunsAndUndoWaitsForIt() {
        val library = FakeLibrary(
            LibraryState(
                loaded = true,
                editions = listOf(standard),
                activity = LibraryActivity.Checking,
                notice = "Removed “Collector” from your library.",
                undoableRemoval = collector.id,
            ),
        )
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Checking files…").assertIsDisplayed()
            onNodeWithText("Removed “Collector” from your library.").assertIsDisplayed()
            onNodeWithText("Undo").assertIsDisplayed().assertIsNotEnabled()
            library.state.value = library.state.value.copy(activity = null)
            waitForIdle()
            onNodeWithText("Undo").assertIsEnabled().performClick()
        }
        assertEquals(listOf("restore e2"), library.calls)
    }

    @Test
    fun recentReadingAgesKeepUpWithTheClockWhileShown() {
        val readAt = Instant.fromEpochMilliseconds(1_700_000_000_000)
        val clock = object : Clock {
            var now = readAt + 30.seconds

            override fun now() = now
        }
        val entries = listOf(entry("c2", standard, "Ch. 42", minutesAgo = 0).copy(readAt = readAt))
        runComposeUiTest {
            setContent { History(entries, heading = true, onOpen = {}, clock = clock) }

            onNodeWithText(" · Just now", substring = true).assertIsDisplayed()
            clock.now = readAt + 61.seconds
            mainClock.advanceTimeBy(60_000)
            onNodeWithText(" · 1 minute ago", substring = true).assertIsDisplayed()
            clock.now = readAt + 125.seconds
            mainClock.advanceTimeBy(60_000)
            onNodeWithText(" · 2 minutes ago", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun runningActionAndLongNoticeTogetherLeaveCancelHistoryAndTheLibraryReachableInAShortWindowAtLargeText() {
        val library = FakeLibrary(
            LibraryState(loaded = true, editions = listOf(standard), activity = LibraryActivity.Checking, notice = longNotice, undoableRemoval = EditionId("other")),
        )
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    Box(Modifier.size(360.dp, 360.dp)) { RenkanApp(library = library, darkTheme = false) }
                }
            }

            onNodeWithText("Cancel").assertIsDisplayed()
            onNodeWithText("Show all").assertIsDisplayed()
            onNodeWithText("Undo").assertIsDisplayed().assertIsNotEnabled()
            onNodeWithText("History").assertIsDisplayed()
            onNodeWithText("Add folder").assertIsDisplayed()
            onNodeWithText("Cancel").performClick()
        }
        assertEquals(listOf("cancel"), library.calls)
    }

    @Test
    fun chapterMenuOpenedBeforeARefreshMarksTheChapterItWasOpenedOn() {
        val shown = standard.chapters[1]
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard)))
        runComposeUiTest {
            setContent { RenkanApp(library = library, darkTheme = false) }

            onNodeWithText("Standard").performClick()
            onNodeWithContentDescription("More actions for Ch. 42 in Standard").performClick()
            val replaced = shown.copy(pageCount = 15, revision = ManifestRevisionId("r2"))
            library.state.value = library.state.value.copy(editions = listOf(standard.copy(chapters = listOf(standard.chapters[0], replaced))))
            waitForIdle()
            onNodeWithText("Mark as read").performClick()
        }
        assertEquals(listOf(shown), library.marked)
    }

    @Test
    fun dialogsNamingALongEditionOrCategoryKeepTheirButtonsInViewInAShortWindowAtLargeText() {
        val longName = "W".repeat(210)
        val category = LibraryCategory(CategoryId("long"), longName, hidden = false)
        val library = FakeLibrary(LibraryState(loaded = true, editions = listOf(standard.copy(seriesTitle = longName)), categories = listOf(category)))
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    Box(Modifier.size(360.dp, 360.dp)) { RenkanApp(library = library, darkTheme = false) }
                }
            }

            onNode(hasScrollToNodeAction()).performScrollToNode(isHeading() and hasText(longName))
            onNode(isHeading() and hasText(longName)).performClick()
            onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription("More actions for $longName"))
            onNodeWithContentDescription("More actions for $longName").performClick()
            onNodeWithText("Categories…").performClick()
            onNodeWithText("Done").assertIsDisplayed().performClick()
            onNodeWithContentDescription("Library menu").performClick()
            onNodeWithText("Categories").performClick()
            onNodeWithContentDescription("Delete $longName").performScrollTo().performClick()
            onNodeWithText("Cancel").assertIsDisplayed()
            onNodeWithText("Delete").assertIsDisplayed().performClick()
        }
        assertEquals(listOf("delete long"), library.calls)
    }

    @Test
    fun listAndGridOpenTheSameEditionAndBackKeepsTheScrolledTitle() = runComposeUiTest {
        val editions = List(60) {
            standard.copy(id = EditionId("e$it"), seriesTitle = "Title $it", chapters = if (it == 59) standard.chapters else emptyList())
        }
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, editions = editions))
        setContent { Box(Modifier.size(540.dp, 720.dp)) { RenkanApp(library = library) } }
        for (grid in listOf(false, true)) {
            val list = onNode(hasScrollToNodeAction())
            if (grid) onNodeWithContentDescription("Show as grid").performClick()
            list.performScrollToNode(hasText("Title 59"))
            onNodeWithText("Title 59").performClick()
            onNodeWithText("Ch. 41").assertIsDisplayed()
            onNodeWithText("Back to editions").performClick()
            onNodeWithText("Title 59").assertIsDisplayed()
            list.performScrollToIndex(0)
            onNodeWithContentDescription(if (grid) "Show as list" else "Show as grid").assertIsDisplayed()
        }
    }

    @Test
    fun libraryGridAndListNeverRequestSourceCoversOfflineOrOnline() = runComposeUiTest {
        val source = ConfiguredSource(SourceInstanceId("home"), "Home", "https://library.example", SourceStanding.Off, 3, "app.example")
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true, sources = listOf(source)))
        val edition = standard.copy(sourceName = source.name, sourceId = source.id)
        val library = FakeLibrary(LibraryState(loaded = true, categoriesCurrent = true, editions = listOf(edition)))
        setContent { Box(Modifier.size(540.dp, 720.dp)) { RenkanApp(library = library, sources = sources) } }
        for (standing in listOf(SourceStanding.Off, SourceStanding.Ready)) {
            sources.state.value = SourcesState(loaded = true, sources = listOf(source.copy(standing = standing)))
            library.state.value = library.state.value.copy(readsSources = standing == SourceStanding.Ready)
            for (layout in listOf("grid", "list")) {
                onNodeWithContentDescription("Show as $layout").performClick()
                onNodeWithText("Standard").assertIsDisplayed()
                assertEquals(emptyList(), sources.covers)
                assertEquals(emptyList(), sources.calls)
            }
        }
    }

    @Test
    fun emptyFiltersAndFailedListingsReplaceBothRowsAndGridTiles() = runComposeUiTest {
        val rows = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, editions = listOf(
            standard.copy(categories = setOf(reading.id)),
        ), categories = listOf(reading))
        val library = FakeLibrary(rows)
        setContent { Box(Modifier.size(540.dp, 720.dp)) { RenkanApp(library = library) } }
        for (grid in listOf(false, true)) {
            library.state.value = rows
            if (grid) onNodeWithContentDescription("Show as grid").performClick()
            onNodeWithText("Favorites").performClick()
            onNodeWithText("No favorites here yet.", substring = true).assertIsDisplayed()
            onNodeWithText("Standard").assertDoesNotExist()
            onNodeWithText("All").performClick()
            onNodeWithText("Standard").assertIsDisplayed()
            library.state.value = rows.copy(categoriesCurrent = false, writable = false, notice = "Listing failed")
            onNodeWithText("Listing failed").assertIsDisplayed()
            onNodeWithText("Add CBZ file").assertIsNotEnabled()
            onNodeWithText("Standard").assertDoesNotExist()
            onNodeWithText("4 chapters").assertDoesNotExist()
            onNodeWithText(reading.name).assertDoesNotExist()
            library.state.value = rows.copy(editions = emptyList())
            onNodeWithText("Your library is empty").assertIsDisplayed()
            onNodeWithText("Add folder").assertIsEnabled()
        }
    }

    @Test
    fun aKeyboardMenuCannotFollowAReplacementWithTheSameTitle() = runComposeUiTest {
        val shown = standard.chapters.first().copy(translation = "East")
        val library = libraryOf(standard.copy(chapters = listOf(shown)))
        setContent { LibraryScreen(library) }
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Ch. 41 in Standard").requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Bookmark").assertIsDisplayed()
        val replacement = shown.copy(id = ChapterId("replacement"), translation = "West")
        library.state.value = library.state.value.copy(editions = listOf(standard.copy(chapters = listOf(replacement))))
        onNodeWithText("Bookmark").assertDoesNotExist()
        onNode(hasText("Ch. 41") and hasText("West")).assertIsDisplayed()
        assertTrue(library.calls.isEmpty())
    }

    @Test
    fun sourceRowsDistinguishUnreadProgressAndUnavailablePagesFromTheDownload() = runComposeUiTest {
        val chapter = standard.chapters.first().copy(listedBySource = true)
        val title = standard.copy(
            sourceName = "North",
            chapters = listOf(
                chapter.copy(translation = "East"),
                chapter.copy(id = ChapterId("partial"), title = "Partial", started = true, download = ChapterDownload.Partial),
                chapter.copy(id = ChapterId("complete"), title = "Complete", read = true, bookmarked = true, download = ChapterDownload.Complete),
                chapter.copy(id = ChapterId("damaged"), title = "Damaged", failedPages = 1, download = ChapterDownload.Partial),
            ),
        )
        setContent { LibraryScreen(libraryOf(title)) }
        onNodeWithText("Standard").performClick()
        onNode(hasText("Ch. 41") and hasText("Unread") and hasText("East") and hasText("Not downloaded")).assertIsDisplayed()
        onNode(hasText("Partial") and hasText("3 pages · In progress · Partly downloaded")).assertIsDisplayed()
        onNode(hasText("Complete") and hasText("3 pages · Read · Bookmarked · Downloaded")).assertIsDisplayed()
        onNode(hasText("Damaged") and hasText("3 pages · 1 can't be shown · Partly downloaded")).assertIsDisplayed()
    }
}
