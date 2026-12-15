package app.renkan.library

import app.renkan.activation.ActivePackages
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.SourceInstanceId
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import app.renkan.reader.RealImages
import app.renkan.source.FakeRunner
import app.renkan.source.FakeSecrets
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.ListedTitle
import app.renkan.source.ScriptedServer
import app.renkan.source.SourceFailure
import app.renkan.source.SourceFixture
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceGateway
import app.renkan.source.SourcePage
import app.renkan.source.SourceProblem
import app.renkan.source.SourceSessions
import app.renkan.source.explanation
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Chapters of a source open from the library through the real gateway, database, reader and desktop decoders. */
class SourceReadingTest {
    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    /** One run of the app over [root]. */
    private class App(root: Path, val server: ScriptedServer, val secrets: FakeSecrets) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gateway: SourceGateway = SourceGateway(
            { library.openDatabase() }, SourceSessions(FakeRunner { server }, scope), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets,
        )
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val library: LibraryController = LibraryController(
            root.resolve("library.db").toString(), PathDocuments(), NoPicker, NoGrants, scope, PageReading(resources, DesktopPageImaging()), gateway,
        )

        suspend fun state(condition: (LibraryState) -> Boolean): LibraryState = withTimeout(20_000) { library.state.first { it.loaded && condition(it) } }

        suspend fun addedChapters(source: SourceInstanceId): List<LibraryChapter> {
            gateway.add(gateway.chapters(source, title), allowSameTitle = true)
            library.showStored(null)
            return state { it.editions.isNotEmpty() }.editions.single().chapters
        }

        suspend fun open(chapter: ChapterId): ChapterReader {
            library.openChapter(chapter)
            return withTimeout(20_000) { library.reader.filterNotNull().first() }.also { it.setViewport(400, 600) }
        }

        suspend fun close() {
            library.close()
            scope.cancel()
        }
    }

    private class Fixture(val root: Path) {
        /** The colour of each page the server has, per chapter key. */
        @Volatile var colours = mapOf("/1" to listOf(1, 2, 3), "/2" to listOf(4), "/3" to listOf(5, 6))
        val server = ScriptedServer().apply {
            chapters = { ListedChapters("Seed", colours.keys.map { ListedChapter(it, "Ch. ${it.drop(1)}", it.drop(1).toFloat(), null) }) }
            pages = { chapter -> colours.getValue(chapter.key).mapIndexed { index, label -> SourcePage(index, label.toString(), null) } }
            image = { image(it.url.toInt()) }
        }
        val secrets = FakeSecrets()
        private val runs = mutableListOf<App>()

        fun app() = App(root, server, secrets).also { runs += it }

        suspend fun close() = runs.forEach { it.close() }
    }

    private fun sourceTest(test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-source-reading").toRealPath()
        try {
            runBlocking {
                withTimeout(60_000) {
                    val fixture = Fixture(root)
                    try {
                        fixture.test()
                    } finally {
                        fixture.close()
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun ChapterReader.drawn(): ReaderView.Showing = withTimeout(20_000) {
        view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() } } as ReaderView.Showing
    }

    private suspend fun ChapterReader.failed(): ReaderView.Showing = withTimeout(20_000) {
        view.first { it is ReaderView.Showing && it.problem != null } as ReaderView.Showing
    }

    private fun assertShows(label: Int, view: ReaderView.Showing) {
        val tile = view.pages.first().tiles.first().image
        assertTrue(RealImages.close(RealImages.bandColor(label), with(RealImages) { tile.colorAt(tile.width / 2, 0) }))
    }

    private suspend fun App.addSource(secrets: FakeSecrets) = library.openDatabase().addSource().also { secrets.kept[it] = "key" }

    @Test
    fun chapterIsResolvedWhenItOpensSavesNothingUntilMovedAndResumesAfterARestartWithoutItsSource() = sourceTest {
        val first = app()
        val (one, two) = first.addedChapters(first.addSource(secrets))
        assertEquals(listOf(ChapterAvailability.Unresolved, null), listOf(one.availability, one.revision))

        val reader = first.open(one.id)
        assertShows(1, reader.drawn())
        // Its pages are known to the library as soon as it opened.
        assertEquals(3, first.state { it.editions.single().chapters[0].revision != null }.editions.single().chapters[0].pageCount)
        reader.setViewport(500, 700)
        reader.setViewport(400, 600)
        assertNull(first.library.openDatabase().read { it.readingProgress(one.id) }.position)
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        first.close()

        server.pages = { throw SourceFailure(SourceProblem.Unreachable) }
        val second = app()
        second.state { it.editions.isNotEmpty() }
        val resumed = second.open(one.id)
        val offline = resumed.failed()
        assertTrue(offline.problem!!.message.endsWith(SourceProblem.Unreachable.explanation()))
        assertEquals(setOf(ReaderAction.Retry), offline.problem!!.actions)
        assertEquals(2, offline.pages.first().number)
        val before = second.library.openDatabase().read { it.readingProgress(one.id) }
        server.pages = { colours.getValue(it.key).mapIndexed { index, label -> SourcePage(index, label.toString(), null) } }
        resumed.retry()
        assertShows(2, resumed.drawn())
        assertEquals(before, second.library.openDatabase().read { it.readingProgress(one.id) })

        // The next chapter was never opened and is asked for as it opens.
        second.library.openAdjacentChapter(one.id, forward = true)
        val next = second.library.reader.value!!.also { it.setViewport(400, 600) }
        assertEquals(two.id, next.chapterId)
        assertShows(4, next.drawn())
    }

    @Test
    fun sourceThatDoesNotAnswerLeavesTheChapterUnresolvedUntilARetry() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val answer = server.pages
        server.pages = { throw SourceFailure(SourceProblem.SignInNeeded) }
        val reader = app.open(one.id)
        val failed = withTimeout(20_000) { reader.view.first { it is ReaderView.Failed } } as ReaderView.Failed
        assertEquals(SourceProblem.SignInNeeded.explanation(), failed.message)
        assertEquals(setOf(ReaderAction.Retry), failed.actions)
        server.pages = answer
        reader.retry()
        assertShows(1, reader.drawn())
    }

    @Test
    fun goingBackEndsARequestTheServerNeverAnswers() = sourceTest {
        val app = app()
        val (one, two) = app.addedChapters(app.addSource(secrets))
        val asked = CompletableDeferred<Unit>()
        val answer = server.pages
        server.pages = {
            asked.complete(Unit)
            awaitCancellation()
        }
        app.open(one.id)
        withTimeout(20_000) { asked.await() }
        app.library.closeChapter()
        server.pages = answer
        assertShows(4, app.open(two.id).drawn())
    }

    @Test
    fun chapterIsCompletedOnlyByReadingEveryPageOfItsSource() = sourceTest {
        val app = app()
        val (_, two) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(two.id)
        reader.drawn()
        reader.scrollBy(10_000f)
        reader.settle()
        withTimeout(20_000) {
            reader.view.first { view ->
                (view as? ReaderView.Showing)?.let { reader.drawn(it.frame) }
                app.library.openDatabase().read { it.readingProgress(two.id) }.completed
            }
        }
    }

    @Test
    fun changedPagesAreOfferedAndReadFromTheirStartOnlyWhenChosen() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        reader.drawn()
        app.library.closeChapter()
        colours = colours + ("/1" to listOf(7, 2, 3, 8))

        val changed = app.open(one.id)
        assertEquals(setOf(ReaderAction.Retry, ReaderAction.UseNewPages), changed.failed().problem!!.actions)
        app.library.useNewPages(one.id)
        val replaced = withTimeout(20_000) { app.library.reader.first { it != null && it !== changed }!! }.also { it.setViewport(400, 600) }
        assertShows(7, replaced.drawn())
        assertEquals(4, app.state { it.editions.single().chapters[0].pageCount == 4 }.editions.single().chapters[0].pageCount)
        assertEquals(2, app.library.openDatabase().read { it.manifestRevisions(one.id) }.size)
    }

    @Test
    fun chapterOfATitleThatWasOnlyBrowsedIsReadWithHistoryAndStaysOutOfTheLibrary() = sourceTest {
        val app = app()
        val source = app.addSource(secrets)
        val listing = app.gateway.chapters(source, title)
        val chapter = app.gateway.keepForReading(listing, "/1")
        val reader = app.open(chapter)
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        app.library.closeChapter()
        val state = app.state { it.history.isNotEmpty() }
        assertEquals(listOf(chapter), state.history.map { it.chapterId })
        assertEquals(emptyList(), state.editions)

        val edition: EditionId = app.gateway.add(listing, allowSameTitle = false).editionId
        app.library.showStored(null)
        val added = app.state { it.editions.isNotEmpty() }.editions.single()
        assertEquals(edition, added.id)
        assertTrue(assertNotNull(added.chapters.firstOrNull { it.id == chapter }).started)
    }

    private companion object {
        val title = ListedTitle("/series", "Seed")

        fun image(label: Int): ByteArray = RealImages.stripedPng(800, 1200, band = 1200, first = label)
    }
}
