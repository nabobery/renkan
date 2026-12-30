package app.renkan.library

import app.renkan.activation.ActivePackages
import app.renkan.backup.RestoreDriver
import app.renkan.backup.privateField
import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingProgress
import app.renkan.library.storage.SourceInstanceId
import app.renkan.reader.ChapterReader
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderSession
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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Chapters of a source open from the library through the real gateway, database, reader and desktop decoders. */
class SourceReadingTest {
    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    /** One run of the app over [root]. */
    private class App(root: Path, val server: ScriptedServer, val secrets: FakeSecrets, multipleReaders: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gateway: SourceGateway = SourceGateway(
            { library.openDatabase() }, SourceSessions(FakeRunner { server }, scope), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets,
        )
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val driver = RestoreDriver()
        @Volatile var beforeReading: () -> Unit = {}
        /** Runs while a title from a source is removed, in the library's queue of changes, as stopping its downloads does. */
        @Volatile var onRemoved: suspend (EditionId) -> Unit = {}
        val library: LibraryController = LibraryController(
            root.resolve("library.db").toString(), PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope,
            LocalChapterIndexer(), {}, PageReading(resources, DesktopPageImaging()), gateway,
            beforeReading = { beforeReading(); {} }, onEditionRemoved = { onRemoved(it) }, multipleReaders = multipleReaders,
            open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) },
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

        /** The positions of the images asked for, in order. */
        val asked = CopyOnWriteArrayList<Int>()

        /** The positions of the images the server refuses. */
        @Volatile var refused = emptySet<Int>()

        /** Why the server refuses the images in [refused]. */
        @Volatile var refusal = SourceProblem.ServerFailed
        val server = ScriptedServer().apply {
            chapters = { ListedChapters("Seed", colours.keys.map { ListedChapter(it, "Ch. ${it.drop(1)}", it.drop(1).toFloat()) }) }
            pages = { chapter -> colours.getValue(chapter.key).mapIndexed { index, label -> SourcePage(index, label.toString(), null) } }
            image = {
                asked += it.index
                if (it.index in refused) throw SourceFailure(refusal)
                image(it.url.toInt())
            }
        }
        val secrets = FakeSecrets()
        private val runs = mutableListOf<App>()

        fun app(multipleReaders: Boolean = false) = App(root, server, secrets, multipleReaders).also { runs += it }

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

    /** The first screen shown, before its pages are drawn, which is where a chapter's opening layout shows. */
    private suspend fun ChapterReader.firstShown(): ReaderView.Showing = withTimeout(20_000) { view.first { it is ReaderView.Showing } as ReaderView.Showing }

    private suspend fun ChapterReader.failed(): ReaderView.Showing = withTimeout(20_000) {
        view.first { it is ReaderView.Showing && it.problem != null } as ReaderView.Showing
    }

    private val ChapterReader.offersReadMark: Boolean get() = (view.value as? ReaderView.Showing)?.offersReadMark == true

    /** Reports every frame as drawn, as the screen does, until [done] or [millis] pass. Returns whether [done]. */
    private suspend fun ChapterReader.drawFramesUntil(millis: Long = 20_000, done: suspend () -> Boolean): Boolean = withTimeoutOrNull(millis) {
        while (!done()) {
            (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
            delay(5)
        }
        true
    } ?: false

    /** Scrolls a page at a time to the end, and waits for each page to be drawn. */
    private suspend fun ChapterReader.readToTheEnd() {
        drawn()
        while (scrollBy(600f) > 0f) drawn()
        settle()
    }

    private suspend fun App.progress(chapter: ChapterId): ReadingProgress = library.openDatabase().read { it.readingProgress(chapter) }

    private fun assertShows(label: Int, view: ReaderView.Showing) {
        val tile = view.pages.first().tiles.first().image
        assertTrue(RealImages.close(RealImages.bandColor(label), with(RealImages) { tile.colorAt(tile.width / 2, 0) }))
    }

    private suspend fun App.addSource(secrets: FakeSecrets) = library.openDatabase().addSource().also { secrets.kept[it] = "key" }

    @Test
    fun onlyChaptersStillListedCanBeSelectedForDownload() = sourceTest {
        val app = app()
        val chapters = app.addedChapters(app.addSource(secrets))
        val edition = app.library.state.value.editions.single().id
        server.chapters = { ListedChapters("Seed", listOf(ListedChapter("/2", "Second", 2f, listOf("Group B")))) }
        app.gateway.refresh(edition)
        app.library.showStored(null)
        val current = app.library.state.value.editions.single().chapters
        val listed = current.filter { it.listedBySource }
        assertEquals(listOf(chapters[1].id), listed.map { it.id })
        assertEquals("Group B", listed.single().translation)
    }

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
    fun aSourceThatCannotStartOnThisDeviceSaysSoInTheReader() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        server.pages = { throw SourceFailure(SourceProblem.Unsupported, "untrusted detail", notStarted = true) }
        val reader = app.open(one.id)
        val failed = withTimeout(20_000) { reader.view.first { it is ReaderView.Failed } } as ReaderView.Failed
        assertEquals(SourceProblem.HostUnsupported.explanation(), failed.message)
        assertEquals(emptySet(), failed.actions, "A source this device can't start offered a retry.")
        assertNull(app.progress(one.id).position)
    }

    @Test
    fun aSourceThatUsesTheKeiyoushiRuntimeOffersNoRetryInTheReader() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        server.pages = { throw SourceFailure(SourceProblem.RuntimeUnsupported) }
        val reader = app.open(one.id)
        val failed = withTimeout(20_000) { reader.view.first { it is ReaderView.Failed } } as ReaderView.Failed
        assertEquals(SourceProblem.RuntimeUnsupported.explanation(), failed.message)
        assertEquals(emptySet(), failed.actions)
        assertNull(app.progress(one.id).position)
    }

    @Test
    fun aSourceThatMayAnswerLaterOffersARetryThatOpensAtTheSavedPlace() = sourceTest {
        val first = app()
        val (one) = first.addedChapters(first.addSource(secrets))
        val reader = first.open(one.id)
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        first.close()

        val answer = server.pages
        for (problem in listOf(SourceProblem.TimedOut, SourceProblem.ServerFailed, SourceProblem.Unavailable, SourceProblem.NotPermitted)) {
            server.pages = { throw SourceFailure(problem) }
            val app = app()
            app.state { it.editions.isNotEmpty() }
            val saved = app.progress(one.id)
            val resumed = app.open(one.id)
            val failed = resumed.failed()
            assertTrue(failed.problem!!.message.endsWith(problem.explanation()))
            assertEquals(setOf(ReaderAction.Retry), failed.problem!!.actions, "$problem offered no retry.")
            server.pages = answer
            resumed.retry()
            val shown = resumed.drawn()
            assertEquals(2, shown.pages.first().number)
            assertShows(2, shown)
            assertEquals(saved, app.progress(one.id))
            app.close()
        }
    }

    @Test
    fun aDeviceThatDeniedStartingTheSourceOffersNoRetryInTheReader() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        server.pages = { throw SourceFailure(SourceProblem.PermissionDenied) }
        val reader = app.open(one.id)
        val failed = withTimeout(20_000) { reader.view.first { it is ReaderView.Failed } } as ReaderView.Failed
        assertEquals(SourceProblem.PermissionDenied.explanation(), failed.message)
        assertEquals(emptySet(), failed.actions)
        assertNull(app.progress(one.id).position)
    }

    @Test
    fun anExpiredImageAddressOffersARetry() = sourceTest {
        refused = setOf(0)
        refusal = SourceProblem.NotPermitted
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        val problem = reader.failed().problem!!
        assertEquals(setOf(ReaderAction.Retry), problem.actions)
        refused = emptySet()
        reader.retry()
        assertShows(1, reader.drawn())
    }

    @Test
    fun aPageItsSourceCannotProvideOffersNoRetry() = sourceTest {
        refused = setOf(0)
        refusal = SourceProblem.Unsupported
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        val problem = reader.failed().problem!!
        assertEquals("Page 1: ${SourceProblem.Unsupported.explanation()}", problem.message)
        assertEquals(emptySet(), problem.actions)
        assertNull(app.progress(one.id).position)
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
    fun cancellingWhileAListedChapterWaitsToAttachKeepsItClosed() = sourceTest {
        val app = app()
        val chapter = app.addedChapters(app.addSource(secrets)).first().id
        app.cancelWhileWaitingToAttach(chapter)
        assertNull(app.library.reader.value)
        app.library.openChapter(chapter)
        assertEquals(chapter, app.library.reader.value?.chapterId)
    }

    @Test
    fun chapterWhoseOpeningIsGivenUpWhileItIsLookedUpStaysClosed() = sourceTest {
        val app = app()
        val chapter = app.gateway.keepForReading(app.gateway.chapters(app.addSource(secrets), title), "/1")
        app.duringLookup(chapter) { it.cancel() }
        assertNull(app.library.reader.value)
        assertNull(app.library.state.value.unlisted)

        app.library.openWhileWanted(chapter)
        assertEquals(chapter, app.library.reader.value?.chapterId)
    }

    @Test
    fun aWaitingOpenRetriesTheLookupAfterTheFirstReadFails() = sourceTest {
        val app = app(multipleReaders = true)
        val chapter = app.gateway.keepForReading(app.gateway.chapters(app.addSource(secrets), title), "/1")
        app.state { it.categoriesCurrent }
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        app.driver.beforeBegin = {
            app.driver.beforeBegin = {}
            entered.complete(Unit)
            check(release.await(20, TimeUnit.SECONDS))
            throw IOException("First lookup failed")
        }
        val first = app.scope.async { app.library.openReader(chapter) }
        val waiting = try {
            entered.await()
            app.scope.async(start = CoroutineStart.UNDISPATCHED) { app.library.openReader(chapter) }
                .also { assertTrue(!it.isCompleted) }
        } finally {
            release.countDown()
        }
        assertNull(first.await())
        val opened = assertNotNull(waiting.await())
        assertSame(opened, app.library.readers.value.single())
        assertEquals(chapter, opened.reader.value?.chapterId)
        assertEquals(chapter, opened.unlisted.value?.chapters?.first()?.id)
    }

    @Test
    fun racingLookupsShareOneHandleAndTwoOutsideTitlesKeepTheirOwnNeighbours() = sourceTest {
        val app = app(multipleReaders = true)
        val source = app.addSource(secrets)
        val first = app.gateway.keepForReading(app.gateway.chapters(source, title), "/1")
        val other = app.gateway.keepForReading(app.gateway.chapters(source, ListedTitle("/other", "Other")), "/1")
        val library = app.library
        val duplicate = CompletableDeferred<ReaderHandle?>()
        app.duringLookup(first) {
            app.scope.launch(start = CoroutineStart.UNDISPATCHED) { duplicate.complete(library.openReader(first)) }
            assertTrue(!duplicate.isCompleted)
            assertTrue(library.readers.value.isEmpty())
        }
        val left = library.readers.value.single()
        assertSame(left, duplicate.await())
        val right = assertNotNull(library.openReader(other))
        assertEquals(setOf(left, right), library.readers.value.toSet())
        assertNull(library.state.value.unlisted)
        library.showStored(null)
        val next = assertNotNull(left.unlisted.value).chapters[1].id
        val otherEdition = assertNotNull(right.unlisted.value)
        assertEquals(other, otherEdition.chapters.first().id)
        assertSame(right, library.openImportedReader(otherEdition.id, "/1"))
        assertTrue(library.openImportedChapter(otherEdition.id, "/1"))
        assertSame(left, left.adjacent(first, forward = true))
        assertEquals(next, left.reader.value?.chapterId)
        assertEquals(other, right.reader.value?.chapterId)
        assertEquals(otherEdition.id, right.unlisted.value?.id)
        assertEquals(2, library.readers.value.size)
        assertTrue(library.openDatabase().read { it.readingHistory(10).isEmpty() })
    }

    @Test
    fun racingOpensOfTwoUnlistedTitlesKeepOnlyTheWinningTitlesNeighbours() = sourceTest {
        val app = app()
        val source = app.addSource(secrets)
        val first = app.gateway.keepForReading(app.gateway.chapters(source, title), "/1")
        val other = app.gateway.keepForReading(app.gateway.chapters(source, ListedTitle("/other", "Other")), "/1")
        val library = app.library
        app.duringLookup(first) { library.openChapter(other) }
        val winner = library.reader.filterNotNull().first()
        assertEquals(other, winner.chapterId)
        winner.setViewport(400, 600)
        winner.drawn()
        val neighbour = assertNotNull(library.state.value.adjacentChapter(other, forward = true))
        assertNull(library.state.value.editionOf(first))
        library.openChapter(first)
        assertSame(winner, library.reader.value)
        winner.scrollBy(900f)
        winner.settle()
        library.openAdjacentChapter(other, forward = true)
        assertEquals(neighbour.id, library.reader.value?.chapterId)
        library.closeChapter()

        val next = app.open(first)
        next.drawn()
        assertEquals(first, next.chapterId)
        assertNull(library.state.value.editionOf(other))
        assertNotNull(library.state.value.adjacentChapter(first, forward = true))
        assertTrue(library.state.value.editions.isEmpty())
        assertEquals(listOf(other), library.openDatabase().read { it.readingHistory(10).map { entry -> entry.chapterId } })
    }

    @Test
    fun cancellingALaterOpenPreservesThePendingChapterLookup() = sourceTest {
        val app = app()
        val source = app.addSource(secrets)
        val listed = app.addedChapters(source).first().id
        val other = app.gateway.chapters(source, ListedTitle("/other", "Other"))
        val unlisted = app.gateway.keepForReading(other, "/2")

        app.duringLookup(unlisted) { app.cancelWhileWaitingToAttach(listed) }

        assertEquals(unlisted, app.library.reader.value?.chapterId)
        assertTrue(assertNotNull(app.library.state.value.unlisted).chapters.any { it.id == unlisted })
    }

    private suspend fun App.cancelWhileWaitingToAttach(chapter: ChapterId) {
        val started = CompletableDeferred<Thread>()
        val opening = synchronized(checkNotNull(library.privateField("sessions"))) {
            val job = scope.launch {
                started.complete(Thread.currentThread())
                library.openWhileWanted(chapter)
            }
            runBlocking {
                withTimeout(20_000) {
                    val worker = started.await()
                    while (worker.state != Thread.State.BLOCKED) yield()
                }
            }
            job.apply { cancel() }
        }
        withTimeout(20_000) { opening.join() }
    }

    private suspend fun App.duringLookup(chapter: ChapterId, action: suspend (Job) -> Unit) {
        val database = library.openDatabase()
        val held = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val writing = scope.launch(Dispatchers.IO) {
            database.write {
                held.complete(Unit)
                release.await()
            }
        }
        try {
            withTimeout(20_000) { held.await() }
            // Runs until it waits for the database.
            val opening = scope.launch(start = CoroutineStart.UNDISPATCHED) { library.openWhileWanted(chapter) }
            action(opening)
            release.countDown()
            withTimeout(20_000) { opening.join() }
        } finally {
            release.countDown()
        }
        writing.join()
    }

    @Test
    fun chapterIsCompletedOnlyByReadingEveryPageOfItsSource() = sourceTest {
        val app = app()
        val (_, two) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(two.id)
        reader.drawn()
        reader.scrollBy(10_000f)
        reader.settle()
        assertTrue(reader.drawFramesUntil { app.progress(two.id).completed }, "The chapter was not completed.")
    }

    @Test
    fun jumpingToTheEndOfFiftyPagesAsksForNoneOfTheSkippedOnesAndCanBeMarkedRead() = sourceTest {
        colours = mapOf("/1" to (1..50).toList())
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        reader.drawn()
        reader.scrollBy(100_000f)
        reader.settle()
        assertTrue(reader.drawFramesUntil { reader.offersReadMark }, "The end offered no read mark.")

        assertTrue(!reader.drawFramesUntil(1_000) { app.progress(one.id).completed }, "The chapter completed without its skipped pages.")
        assertEquals(emptyList(), asked.filter { it in 3..46 }, "Skipped pages were asked for.")
        assertEquals(asked.toSet().size, asked.size, "A page was asked for again.")
        val settled = app.progress(one.id)
        assertNotNull(settled.position)
        val requests = asked.size

        reader.markRead()
        assertTrue(reader.drawFramesUntil { app.progress(one.id).completed })
        assertTrue(!reader.offersReadMark)
        assertEquals(settled.copy(completed = true), app.progress(one.id))
        app.library.closeChapter()
        app.state { it.editions.single().chapters.single().read }
        assertEquals(requests, asked.size)
    }

    @Test
    fun chapterReadOverTwoVisitsIsNotReadAgainFromItsSourceToCompleteIt() = sourceTest {
        colours = mapOf("/1" to (1..10).toList())
        val first = app()
        val (one) = first.addedChapters(first.addSource(secrets))
        first.open(one.id).apply {
            drawn()
            repeat(4) {
                scrollBy(600f)
                drawn()
            }
            settle()
        }
        first.close()
        asked.clear()

        val second = app()
        second.state { it.editions.isNotEmpty() }
        val resumed = second.open(one.id)
        resumed.drawn()
        assertTrue(!resumed.drawFramesUntil(300) { resumed.offersReadMark }, "Resuming offered a read mark.")
        resumed.readToTheEnd()
        assertTrue(resumed.drawFramesUntil { resumed.offersReadMark })
        assertTrue(!resumed.drawFramesUntil(500) { second.progress(one.id).completed })
        assertEquals(emptyList(), asked.filter { it < 3 }, "Pages of the visit before were asked for.")

        // Reopened at its end, nothing is offered until the person moves there.
        second.library.closeChapter()
        val atEnd = second.open(one.id)
        atEnd.drawn()
        assertTrue(!atEnd.drawFramesUntil(300) { atEnd.offersReadMark }, "Reopening at the end offered a read mark.")
        assertTrue(!second.progress(one.id).completed)
        atEnd.scrollBy(40f)
        assertTrue(atEnd.drawFramesUntil { atEnd.offersReadMark })
    }

    @Test
    fun chapterReadPageByPageCompletesWithoutAReadMarkAndAsksForEachPageOnce() = sourceTest {
        colours = mapOf("/1" to (1..8).toList())
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        reader.readToTheEnd()
        var offered = false
        assertTrue(reader.drawFramesUntil {
            offered = offered || reader.offersReadMark
            app.progress(one.id).completed
        })
        assertTrue(!offered, "A chapter read in full offered a read mark.")
        assertEquals((0..7).toList(), asked.sorted())
    }

    @Test
    fun refusedPageKeepsTheChapterUnreadUntilARetryReadsItAgain() = sourceTest {
        colours = mapOf("/1" to (1..8).toList())
        refused = setOf(2)
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        reader.drawn()
        while (reader.scrollBy(600f) > 0f) {
            withTimeout(20_000) { reader.view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() || page.failure != null } } }
        }
        reader.settle()
        assertEquals(setOf(ReaderAction.Retry), reader.failed().problem!!.actions)
        assertTrue(reader.drawFramesUntil { reader.offersReadMark }, "A chapter with a refused page offered no read mark.")
        assertTrue(!reader.drawFramesUntil(300) { app.progress(one.id).completed })
        assertEquals(1, asked.count { it == 2 }, "The refused page was asked for again without a retry.")

        // Each retry asks for it once, however often the end is drawn after it fails again.
        for (retries in 1..2) {
            reader.retry()
            assertTrue(reader.drawFramesUntil { asked.count { it == 2 } == 1 + retries && reader.offersReadMark }, "Retry $retries did not ask for the page.")
            assertTrue(!reader.drawFramesUntil(300) { asked.count { it == 2 } > 1 + retries }, "Drawing the end asked for the refused page again.")
        }

        refused = emptySet()
        asked.clear()
        reader.retry()
        assertTrue(reader.drawFramesUntil { app.progress(one.id).completed }, "The retry did not complete the chapter.")
        assertEquals(1, asked.count { it == 2 })
        assertEquals(emptyList(), asked.filter { it in 0..1 || it in 3..4 }, "The retry asked for pages that were read before.")
    }

    @Test
    fun goingBackRightAfterMarkingReadKeepsTheMarkAndGoingBackWithoutItLeavesTheChapterUnread() = sourceTest {
        colours = mapOf("/1" to (1..10).toList(), "/2" to (11..20).toList())
        val app = app()
        val (one, two) = app.addedChapters(app.addSource(secrets))
        for (chapter in listOf(one, two)) {
            val reader = app.open(chapter.id)
            reader.drawn()
            reader.scrollBy(100_000f)
            assertTrue(reader.drawFramesUntil { reader.offersReadMark })
            if (chapter == one) reader.markRead()
            app.library.closeChapter()
        }
        val chapters = app.state { it.editions.single().chapters[0].read && it.editions.single().chapters[1].revision != null }.editions.single().chapters
        app.close()
        assertEquals(listOf(true, false), chapters.map { it.read })
        assertEquals(listOf(true, false), app().let { again -> listOf(one, two).map { again.progress(it.id).completed } })
    }

    @Test
    fun progressStartedOverElsewhereRefusesTheReadMark() = sourceTest {
        colours = mapOf("/1" to (1..10).toList())
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        reader.drawn()
        reader.scrollBy(100_000f)
        assertTrue(reader.drawFramesUntil { reader.offersReadMark })
        app.library.openDatabase().write { it.resetReading(one.id, expectedGeneration = 0) }

        reader.markRead()
        withTimeout(20_000) { reader.view.first { it is ReaderView.Showing && it.notice != null && !it.offersReadMark } }
        assertEquals(ReadingProgress(one.id, 1, null, null, null), app.progress(one.id))
    }

    @Test
    fun titlesOutsideTheLibraryAreMarkedReadWithoutJoiningItOrItsHistory() = sourceTest {
        colours = mapOf("/1" to (1..10).toList())
        val app = app()
        val listing = app.gateway.chapters(app.addSource(secrets), title)
        val chapter = app.gateway.keepForReading(listing, "/1")
        val reader = app.open(chapter)
        reader.drawn()
        reader.scrollBy(100_000f)
        assertTrue(reader.drawFramesUntil { reader.offersReadMark })
        reader.markRead()
        assertTrue(reader.drawFramesUntil { app.progress(chapter).completed })
        app.close()

        val browsed = app()
        val state = browsed.state { true }
        assertEquals(emptyList(), state.editions + state.removed)
        assertEquals(emptyList(), state.history)
        assertNull(browsed.progress(chapter).position)
    }

    @Test
    fun removedTitleIsMarkedReadAndStaysRemoved() = sourceTest {
        colours = mapOf("/1" to (1..10).toList())
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val edition = app.state { true }.editions.single().id
        app.library.removeEdition(edition)
        app.state { it.removed.isNotEmpty() }
        val reader = app.open(one.id)
        reader.drawn()
        reader.scrollBy(100_000f)
        assertTrue(reader.drawFramesUntil { reader.offersReadMark })
        reader.markRead()
        assertTrue(reader.drawFramesUntil { app.progress(one.id).completed })
        app.library.closeChapter()

        val state = app.state { state -> state.removed.singleOrNull()?.chapters?.single()?.read == true }
        assertEquals(edition, state.removed.single().id)
        assertEquals(emptyList(), state.editions)
        assertEquals(emptyList(), state.history)
    }

    @Test
    fun cancellingPageReplacementBeforeAdmissionLeavesTheCurrentSessionUsable() = sourceTest {
        val app = app(multipleReaders = true)
        val chapter = app.addedChapters(app.addSource(secrets)).first().id
        val handle = assertNotNull(app.library.openReader(chapter))
        val current = assertNotNull(handle.reader.value)
        current.setViewport(400, 600)
        current.drawn()
        app.state { it.editions.single().chapters.first().pageCount == 3 }
        val jobs = app.scope.coroutineContext.job
        val existing = jobs.children.toSet()
        lateinit var replacement: Job
        app.beforeReading = {
            replacement = jobs.children.single { it !in existing }
            replacement.cancel()
        }
        handle.useNewPages(chapter)
        replacement.join()
        assertTrue(replacement.isCancelled)
        assertSame(current, handle.reader.value)
        assertTrue((current.view.value as ReaderView.Showing).pages.first().tiles.isNotEmpty())
        current.scrollBy(900f)
        current.settle()
        handle.close()
        app.state { it.history.any { row -> row.chapterId == chapter } }
        assertNotNull(app.progress(chapter).position)
    }

    @Test
    fun replacingSourcePagesKeepsTheHandleAndLeavesTheOtherReaderAlone() = sourceTest {
        val app = app(multipleReaders = true)
        val (one, two) = app.addedChapters(app.addSource(secrets))
        val library = app.library
        library.openChapter(one.id)
        val original = library.readers.value.single()
        assertNotNull(original.reader.value).apply { setViewport(400, 600); drawn() }
        original.close()
        colours = colours + ("/1" to listOf(7, 2, 3, 8))
        val left = assertNotNull(library.openReader(one.id))
        val right = assertNotNull(library.openReader(two.id))
        val other = assertNotNull(right.reader.value)
        val changed = assertNotNull(left.reader.value)
        changed.setViewport(400, 600)
        assertTrue(ReaderAction.UseNewPages in assertNotNull(changed.failed().problem).actions)
        right.useNewPages(one.id)
        left.useNewPages(one.id)
        val next = left.reader.filterNotNull().first { it !== changed }
        next.setViewport(400, 600)
        assertShows(7, next.drawn())
        assertSame(left, library.openReader(one.id))
        assertSame(other, right.reader.value)
        assertTrue(library.openDatabase().read { it.readingHistory(10).isEmpty() })
    }

    @Test
    fun newPagesFromTheSourceOpenInTheLayoutChosenForTheTitle() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val edition = app.state { true }.editions.single().id
        val reader = app.open(one.id)
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        app.library.closeChapter()
        app.state { it.history.isNotEmpty() }
        val layout = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        app.library.setReadingLayout(edition, layout)
        app.state { it.editions.single().readingLayout == layout }
        colours = colours + ("/1" to listOf(7, 2, 3, 8))

        val changed = app.open(one.id)
        assertEquals(setOf(ReaderAction.Retry, ReaderAction.UseNewPages), changed.failed().problem!!.actions)
        changed.setLayout(ReadingMode.SinglePage, ReadingDirection.LeftToRight)
        assertEquals(ReadingMode.SinglePage to ReadingDirection.LeftToRight, (changed as ReaderSession).readingLayout, "The replaced session carries no other layout.")
        app.library.useNewPages(one.id)
        val replaced = withTimeout(20_000) { app.library.reader.first { it != null && it !== changed }!! }.also { it.setViewport(400, 600) }
        val shown = replaced.drawn()
        assertEquals(layout, ReadingLayout(shown.mode, shown.direction), "The new pages kept the carried layout instead of the title's.")
        app.library.closeChapter()
    }

    /** Adds two titles from one source and returns a chapter of the first, the first title and the second. */
    private suspend fun App.twoTitles(): Triple<LibraryChapter, EditionId, EditionId> {
        val source = addSource(secrets)
        val (one) = addedChapters(source)
        gateway.add(gateway.chapters(source, ListedTitle("/other", "Seed")), allowSameTitle = true)
        library.showStored(null)
        val editions = state { it.editions.size == 2 }.editions
        val chosen = editions.single { edition -> edition.chapters.any { it.id == one.id } }.id
        return Triple(one, chosen, editions.single { it.id != chosen }.id)
    }

    /** Removes [edition] and holds the library's queue of changes in that removal until [held] completes. */
    private suspend fun App.holdChangesRemoving(edition: EditionId, held: CompletableDeferred<Unit>) {
        val removing = CompletableDeferred<Unit>()
        onRemoved = {
            removing.complete(Unit)
            held.await()
        }
        library.removeEdition(edition)
        withTimeout(10_000) { removing.await() }
    }

    @Test
    fun aLayoutThatCannotBeSavedIsShownUntilItFailsAndThenTheStoredOneIsShownAgain() = sourceTest {
        val first = app()
        val (_, chosen, other) = first.twoTitles()
        val stored = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        first.library.setReadingLayout(chosen, stored)
        first.close()
        rawExecute(
            root.resolve("library.db").toString(),
            "CREATE TRIGGER refuse_layout_update BEFORE UPDATE ON edition_reading_layout BEGIN SELECT RAISE(ABORT, 'full'); END",
            "CREATE TRIGGER refuse_layout_insert BEFORE INSERT ON edition_reading_layout BEGIN SELECT RAISE(ABORT, 'full'); END",
        )

        val app = app()
        assertEquals(stored, app.state { it.editions.size == 2 }.editions.single { it.id == chosen }.readingLayout)
        val held = CompletableDeferred<Unit>()
        try {
            app.holdChangesRemoving(other, held)
            val refused = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight)
            app.library.setReadingLayout(chosen, refused)
            assertEquals(refused, app.library.state.value.editions.single { it.id == chosen }.readingLayout, "The layout asked for was not shown at once.")
        } finally {
            held.complete(Unit)
        }
        val after = app.state { state -> state.removed.isNotEmpty() && state.editions.single().readingLayout == stored && state.activity == null }
        assertNotNull(after.notice)
        assertEquals(stored, app.library.openDatabase().read { it.readingLayout(chosen) })
    }

    @Test
    fun aLayoutChosenWhileEarlierChangesWaitIsShownAtOnceAndOpensTheTitlesChapters() = sourceTest {
        val app = app()
        val (one, chosen, other) = app.twoTitles()
        val held = CompletableDeferred<Unit>()
        val second = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight)
        try {
            app.holdChangesRemoving(other, held)

            val first = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            app.scope.launch { app.library.setReadingLayout(chosen, first) }
            val shown = withTimeout(5_000) { app.library.state.first { state -> state.editions.single { it.id == chosen }.readingLayout == first } }
            // The next choice builds on what the listing shows, as the title's page does.
            val built = ReadingLayout(assertNotNull(shown.editions.single { it.id == chosen }.readingLayout).mode, ReadingDirection.LeftToRight)
            assertEquals(second, built)
            app.scope.launch { app.library.setReadingLayout(chosen, built) }
            withTimeout(5_000) { app.library.state.first { state -> state.editions.single { it.id == chosen }.readingLayout == second } }

            val reader = app.open(one.id)
            val opened = reader.firstShown()
            assertEquals(second, ReadingLayout(opened.mode, opened.direction), "A chapter opened before the queued layout was saved did not open in it.")
            app.library.closeChapter()
        } finally {
            held.complete(Unit)
        }
        val after = app.state { state -> state.removed.isNotEmpty() && state.editions.singleOrNull()?.readingLayout == second }
        assertEquals(second, after.editions.single().readingLayout)
        // Closing saves the changes still queued, in order.
        app.library.close()
        val db = LibraryDatabase.open(app.library.databasePath, PackageFormat.Apk)
        try {
            assertEquals(second, db.read { it.readingLayout(chosen) }, "The two choices were not both saved, in order.")
        } finally {
            db.close()
        }
    }

    @Test
    fun aLayoutChosenForATitleOutsideTheLibraryShowsInItsReaderWindowUntilSavedAndAfter() = sourceTest {
        val app = app(multipleReaders = true)
        val source = app.addSource(secrets)
        app.addedChapters(source)
        val added = app.state { it.editions.isNotEmpty() }.editions.single().id
        val outside = app.gateway.keepForReading(app.gateway.chapters(source, ListedTitle("/other", "Other")), "/1")
        val handle = assertNotNull(app.library.openReader(outside))
        val edition = assertNotNull(handle.unlisted.value).id
        val layout = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        val held = CompletableDeferred<Unit>()
        try {
            app.holdChangesRemoving(added, held)
            app.library.setReadingLayout(edition, layout)
            assertEquals(layout, handle.unlisted.value?.readingLayout, "The reader window's title did not show the layout at once.")
            app.library.showStored(null)
            assertEquals(layout, handle.unlisted.value?.readingLayout, "A listing read before the layout was saved showed the stored one in the reader window.")
        } finally {
            held.complete(Unit)
        }
        // Shown while the change still waits and once it is saved, so this holds whichever comes first.
        app.library.showStored(null)
        assertEquals(layout, handle.unlisted.value?.readingLayout)
        // Closing saves the changes still queued, in order.
        app.library.close()
        val db = LibraryDatabase.open(app.library.databasePath, PackageFormat.Apk)
        try {
            assertEquals(layout, db.read { it.readingLayout(edition) }, "The layout was not saved.")
        } finally {
            db.close()
        }
    }

    @Test
    fun aChapterOfARemovedTitleOpensInTheLayoutChosenBeforeItWasRemoved() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val edition = app.state { true }.editions.single().id
        val layout = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.LeftToRight)
        app.library.setReadingLayout(edition, layout)
        app.state { it.editions.single().readingLayout == layout }
        app.library.removeEdition(edition)
        val removed = app.state { it.removed.isNotEmpty() }
        assertEquals(layout, removed.removed.single().readingLayout, "Removing the title forgot its layout.")

        val reader = app.open(one.id)
        val shown = reader.drawn()
        assertEquals(layout, ReadingLayout(shown.mode, shown.direction), "A chapter of the removed title did not open in its layout.")
        app.library.closeChapter()
    }

    @Test
    fun changedPagesAreOfferedAndReadFromTheirStartOnlyWhenChosen() = sourceTest {
        val app = app()
        val (one) = app.addedChapters(app.addSource(secrets))
        val reader = app.open(one.id)
        reader.drawn()
        reader.scrollBy(900f)
        reader.settle()
        app.library.closeChapter()
        // Its place is on the second page, which stays the same.
        val second = app.library.openDatabase().read { it.manifestRevisions(one.id) }.single().pages[1].id
        app.state { it.history.isNotEmpty() }
        assertEquals(second, app.progress(one.id).position?.anchor?.pageId)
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
