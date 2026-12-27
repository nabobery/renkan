package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.ChapterRequirement
import app.renkan.library.RemoteChapters
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.io.IOException
import java.nio.file.Path
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportedOrigin
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkCounts
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.SourceLinkWrite
import app.renkan.library.storage.sourceLinkCounts
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.PendingSourceLink
import app.renkan.source.SourceStanding
import app.renkan.source.SourceLinkChoice
import app.renkan.source.SourceLinkMatch
import java.nio.file.Files
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * What the screens offer for linking a title that came from a backup to a source: the way in from
 * Outside the library, the numbers the person confirms, and the chapter that opens without pages.
 */
@OptIn(ExperimentalTestApi::class)
class LinkSourceScreenTest {

    /** A library that can ask a source for pages, which is what lets a listed chapter open outside it. */
    private suspend fun withController(path: String, block: suspend (LibraryController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pages = PageReading(
            ReaderResources(ReaderLimits.Desktop, ArchiveStaging(Path.of(path).parent.resolve("pages"), Long.MAX_VALUE)),
            DesktopPageImaging(),
        )
        val library = LibraryController(
            path, PathDocuments(),
            object : app.renkan.library.access.ChapterPicker {
                override suspend fun pickArchive(): app.renkan.library.access.LocalDocument? = null
                override suspend fun pickFolder(): app.renkan.library.access.LocalDocument? = null
            },
            NoGrants, scope, LocalChapterIndexer(), {},
            reading = pages,
            remoteChapters = object : RemoteChapters {
                override suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId?, requires: Set<ChapterRequirement>): ChapterPages =
                    throw IOException("No source answers here.")
            },
        )
        try {
            block(library)
        } finally {
            library.close()
            scope.cancel()
        }
    }

    /** An imported title outside the library, in the given collection, with the chapters [keys]. */
    private suspend fun seed(path: String, keys: List<String> = listOf("/o1"), source: String = SourceLinkFixture.id.value.toString()): EditionId {
        val title = ImportFixture.title(
            "/outside",
            source = source,
            added = false,
            chapters = keys.map { ImportFixture.chapter(it) },
        ).copy(shownTitle = "Outside title")
        // One title with its chapters, and the three categories the backup carries.
        val counts = mapOf(ImportRecord.Nonmember to 1, ImportRecord.Chapter to keys.size, ImportRecord.Category to 3)
            .mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(listOf(title), counts), ImportFixture.at) } }
        return withLibrary(path) { db -> db.read { reader -> reader.series().flatMap { s -> reader.editions(s.id) }.single().id } }
    }

    /** [seed]'s title linked to a source that lists its first chapter and adds one the backup never had. */
    private suspend fun linked(path: String, keys: List<String> = listOf("/o1", "/o2")): EditionId {
        val edition = seed(path, keys)
        val source = SourceLinkFixture.addSources(path)[0]
        val ticket = SourceLinkFixture.ticket(path, source)
        withLibrary(path) { db ->
            db.write {
                it.remote.linkImportedEdition(
                    SourceLinkFixture.listing(listOf(keys.first(), "/added"), seriesKey = "/outside").let { listing ->
                        SourceLinkWrite(
                            ticket, edition, ImportFixture.collection, listing, sourceLinkCounts(keys, listing),
                            at = SourceLinkFixture.later,
                        )
                    },
                )
            }
        }
        return edition
    }

    private suspend fun LibraryController.listed(): LibraryState =
        withTimeout(10_000) { state.first { it.loaded && it.categoriesCurrent && it.activity == null } }

    @Test
    fun outsideOffersALinkOnlyWhereASourceCanBeChosen() = libraryTest { path ->
        seed(path)
        withController(path) { library ->
            val listed = library.listed()
            var asked: EditionId? = null
            var category: CategoryId? = null
            // A configured source that can answer, which a collection that follows none can pick.
            val ready = SourceLinkFixture.addSources(path)[0]
            runComposeUiTest {
                setContent {
                    RenkanTheme(darkTheme = false) {
                        OutsideDialog(
                            listed, library,
                            onLinkToSource = { id, hidden -> asked = id; category = hidden },
                            standings = mapOf(ready to SourceStanding.Ready),
                        ) {}
                    }
                }
                // The list and the details load from the library, so each is waited for before it is used.
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Outside title").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Outside title").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Link to its source").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Link to its source").performClick()
                waitForIdle()
                // The visit starts with the title the window showed, and the category it revealed.
                assertNotNull(asked)
                assertEquals(null, category)
            }
        }
    }

    @Test
    fun anOutsideSourceOfferCannotStartAfterItsListingChanges() = libraryTest { path ->
        seed(path)
        withController(path) { library ->
            val listed = library.listed()
            val shown = MutableStateFlow(listed)
            val window = object : LocalLibrary by library {
                override val state = shown
            }
            val requests = mutableListOf<EditionId>()
            runComposeUiTest {
                setContent {
                    RenkanTheme(darkTheme = false) {
                        OutsideDialog(
                            listed, window, onLinkToSource = { id, _ -> requests += id },
                            standings = mapOf(SourceInstanceId("ready") to SourceStanding.Ready),
                        ) {}
                    }
                }
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Outside title").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Outside title").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Link to its source").fetchSemanticsNodes().isNotEmpty() }
                val press = onNodeWithText("Link to its source").fetchSemanticsNode()
                    .config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
                runOnIdle {
                    shown.value = listed.copy(listingVersion = listed.listingVersion + 1)
                    press()
                }
                assertEquals(emptyList(), requests)
            }
        }
    }

    @Test
    fun outsideDoesNotOfferASourceForFilesOnTheOtherDevice() = libraryTest { path ->
        seed(path, source = "0")
        withController(path) { library ->
            val listed = library.listed()
            runComposeUiTest {
                setContent {
                    RenkanTheme(darkTheme = false) {
                        OutsideDialog(listed, library, onLinkToSource = { _, _ -> }, standings = mapOf(SourceInstanceId("s") to SourceStanding.Ready)) {}
                    }
                }
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Outside title").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Outside title").performClick()
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Name of /o1", substring = true).fetchSemanticsNodes().isNotEmpty() }
                onAllNodesWithText("Link to its source").assertCountEquals(0)
            }
        }
    }

    @Test
    fun outsideOffersNoLinkWhenNoSourceCanBeChosen() = libraryTest { path ->
        seed(path)
        withController(path) { library ->
            val listed = library.listed()
            runComposeUiTest {
                setContent { RenkanTheme(darkTheme = false) { OutsideDialog(listed, library, onLinkToSource = null) {} } }
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Outside title").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Outside title").performClick()
                // Once the details show a chapter, they are loaded, so the missing link means something.
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Name of /o1", substring = true).fetchSemanticsNodes().isNotEmpty() }
                onAllNodesWithText("Link to its source").assertCountEquals(0)
            }
        }
    }

    @Test
    fun theConfirmationSaysTheCountsAndThatALinkCantBeUndone() {
        val choice = SourceLinkChoice(
            editionId = EditionId("e"),
            title = "Outside title",
            collectionNumber = 1,
            firstImported = Instant.fromEpochMilliseconds(1_700_000_000_000),
            counts = SourceLinkCounts(matched = 12, added = 30, missing = 2),
        )
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalUtcOffset provides { 3.hours }) {
                    RenkanTheme(darkTheme = false) { LinkSourceDialog(choice, "Komga", onConfirm = {}, onCancel = {}) }
                }
            }
            onNodeWithText("12 chapters match · 30 are new · 2 the source doesn't list").assertExists()
            onNodeWithText("Every later link of this collection's source will use the same one. A link can't be undone.", substring = true)
                .assertExists()
            onNodeWithText("Later imports of a backup will leave this title alone, also its chapters that have no file or source.", substring = true)
                .assertExists()
            onNodeWithText("Link “Outside title” to Komga").assertExists()
            onNodeWithText("Link it").assertHeightIsAtLeast(48.dp)
            onNodeWithText("Collection 1 · first imported 2023-11-15").assertExists()
        }
    }

    @Test
    fun possibleMatchesShowTheLocalImportDay() = runComposeUiTest {
        val match = SourceLinkMatch(EditionId("e"), "Outside title", 1, Instant.parse("2023-11-15T03:00:00Z"))
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { (-8).hours }) {
                SourceMatchDialog(listOf(match), onChoose = {}, onKeepApart = {}, onClose = {})
            }
        }
        onNodeWithText("Collection 1 · first imported 2023-11-14").assertExists()
    }

    @Test
    fun aChapterTheSourceListsOpensFromOutsideWithoutPages() = libraryTest { path ->
        linked(path)
        withController(path) { library ->
            val listed = library.listed()
            var opened: ChapterId? = null
            val recording = object : LocalLibrary by library {
                override fun openChapter(chapterId: ChapterId) {
                    opened = chapterId
                }
            }
            runComposeUiTest {
                setContent { RenkanTheme(darkTheme = false) { OutsideDialog(listed, recording, onLinkToSource = null) {} } }
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Outside title").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Outside title").performClick()
                // The chapter the source lists has no pages, yet it opens; the one only the backup has does not.
                val listedRow = hasText("Name of /o1") and hasClickAction()
                waitUntil(timeoutMillis = 10_000) { onAllNodes(listedRow).fetchSemanticsNodes().size == 1 }
                onNodeWithText("Name of /o1").performClick()
                waitForIdle()
                assertNotNull(opened)
                onAllNodes(hasText("Name of /o2") and hasClickAction()).assertCountEquals(0)
            }
        }
    }

    @Test
    fun aLinkVisitKeepsTheListingAndCategoryItStartedFrom() {
        val agreement = Agreement()
        val category = CategoryId("hidden")
        val visit = PendingSourceLink(EditionId("e"), category, 7, agreement)

        assertEquals(category, visit.hiddenCategory)
        assertEquals(7, visit.listingVersion)
        assertEquals(EditionId("e"), visit.editionId)
        assertEquals(true, visit.agreement.active)
        visit.agreement.end()
        assertEquals(false, visit.agreement.active)
    }

    @Test
    fun refreshedListingRequiresOpeningTheSourceLinkMenuAgain() = runComposeUiTest {
        val fixtures = LibraryScreenTest()
        val edition = fixtures.standard.copy(importedFrom = ImportedOrigin("7", "Site"), chapters = emptyList())
        val rows = LibraryState(loaded = true, categoriesCurrent = true, listingVersion = 1, editions = listOf(edition))
        val library = fixtures.FakeLibrary(rows)
        var asked: EditionId? = null
        setContent {
            RenkanTheme(darkTheme = false) {
                LibraryScreen(
                    library,
                    sources = mapOf(SourceInstanceId("source") to SourceStanding.Ready),
                    onLinkToSource = { id, _ -> asked = id },
                )
            }
        }
        onNodeWithText("Standard").performClick()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Link to its source").assertExists()
        library.state.value = rows.copy(listingVersion = 2)
        onNodeWithText("Link to its source").assertDoesNotExist()
        onNodeWithContentDescription("More actions for Standard").performClick()
        onNodeWithText("Link to its source").performClick()
        assertEquals(edition.id, asked)
    }
}
