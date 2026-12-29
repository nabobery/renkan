package app.renkan.library.offline

import app.renkan.activation.ActivePackages
import app.renkan.catalog.PackageFormat
import app.renkan.library.ChapterDownload
import app.renkan.library.DownloadAgainState
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.PageSink
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadRequestStaleException
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.long
import app.renkan.library.storage.withRawConnection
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Downloaded chapters open from the library through the real gateway, offline store, downloader, reader and desktop
 * decoders, from a scripted source that refuses whatever [Fixture.refusing] says.
 */
class OfflineReadingTest {
    private class Picker : ChapterPicker {
        val folders = ArrayDeque<Path>()
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = folders.removeFirstOrNull()?.let(PathDocuments::describe)
    }

    private class Fixture(val root: Path, multipleReaders: Boolean = false, readsSources: Boolean = true) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** The colour of each page the server has, per chapter key. */
        @Volatile var colours = mapOf("/1" to listOf(1, 2, 3), "/2" to listOf(4, 5))

        /** The chapter keys the server lists. */
        @Volatile var listed = listOf("/1", "/2")

        /** The positions of the images asked for, in order. */
        val asked = CopyOnWriteArrayList<Int>()

        /** What the server was asked to list, in order: "title" for its chapters, and a chapter's key for its pages. */
        val listings = CopyOnWriteArrayList<String>()

        /** Whether the server refuses the image at a position. */
        @Volatile var refusing: (Int) -> Boolean = { false }

        val server = ScriptedServer().apply {
            chapters = {
                listings += "title"
                ListedChapters("Seed", listed.map { ListedChapter(it, "Ch. ${it.drop(1)}", it.drop(1).toFloat()) })
            }
            pages = { chapter ->
                listings += chapter.key
                colours.getValue(chapter.key).mapIndexed { index, label -> SourcePage(index, label.toString(), null) }
            }
            image = {
                asked += it.index
                if (refusing(it.index)) throw SourceFailure(SourceProblem.ServerFailed)
                image(it.url.toInt())
            }
        }
        val secrets = FakeSecrets()
        val runner = FakeRunner { server }
        val sessions = SourceSessions(runner, scope)
        val gateway: SourceGateway = SourceGateway(
            { library.openDatabase() }, sessions, { ActivePackages { _, _ -> SourceFixture.code() } }, secrets,
        )
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        /** The store's file operations, which a test can hold up. */
        val files = FaultyFiles().apply { free = Long.MAX_VALUE }
        private val stores = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            OfflineStore.open(root.resolve("offline"), LibraryOfflineRows(library.openDatabase()), headroomBytes = 0, files)
        }
        val offline = OfflineChapters({ stores.await() })
        val downloads = Downloads({ library.openDatabase() }, { stores.await() }, gateway, clock = { Instant.fromEpochSeconds(9) })
        val picker = Picker()
        val library: LibraryController = LibraryController(
            root.resolve("library.db").toString(), PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, PageReading(resources, DesktopPageImaging()),
            remoteChapters = gateway.takeIf { readsSources },
            offline = offline, downloads = downloads.takeIf { readsSources }, multipleReaders = multipleReaders,
            offlineStore = if (multipleReaders) ({ store() }) else null,
        )

        suspend fun store(): OfflineStore = stores.await()

        suspend fun db(): LibraryDatabase = library.openDatabase()

        suspend fun state(condition: (LibraryState) -> Boolean): LibraryState = withTimeout(20_000) { library.state.first { it.loaded && condition(it) } }

        suspend fun chapters(): Pair<EditionId, List<ChapterId>> {
            val source: SourceInstanceId = db().addSource().also { secrets.kept[it] = "key" }
            val edition = gateway.add(gateway.chapters(source, title), allowSameTitle = true).editionId
            library.showStored(null)
            return edition to state { it.editions.isNotEmpty() }.editions.single().chapters.map { it.id }
        }

        /** Downloads [chapter] as the queue would, and returns how it ended. */
        suspend fun download(chapter: ChapterId): ChapterDownloadResult =
            ChapterDownloader(gateway, store(), db(), wait = {}, clock = { Instant.fromEpochSeconds(7) }).download(chapter).also { library.showStored(null) }

        suspend fun copy(chapter: ChapterId): OfflineCopy? = db().read { it.offline.copyOf(chapter, it.manifestRevisions(chapter).last().id) }

        suspend fun kept(chapter: ChapterId): List<Int> = db().read { reader ->
            reader.offline.copyOf(chapter, reader.manifestRevisions(chapter).last().id)?.let { reader.offline.copy(it.id)!!.pages.map { page -> page.ordinal } }.orEmpty()
        }

        suspend fun file(chapter: ChapterId, ordinal: Int): Path = root.resolve("offline").resolve(assertNotNull(copy(chapter)).id.value).resolve(ordinal.toString())

        suspend fun open(chapter: ChapterId): ChapterReader {
            library.openChapter(chapter)
            return withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == chapter } }.also { it.setViewport(400, 600) }
        }

        suspend fun request(chapter: ChapterId): DownloadRequest? = db().read { it.downloads.requestFor(chapter) }

        /** Stores a listing of [edition] without chapter `/1`, as a refresh would, without asking the source. */
        suspend fun unlistFirst(edition: EditionId) = db().write { writer ->
            val ticket = writer.remote.beginRefresh(edition)
            writer.remote.refreshEdition(ticket, RemoteEditionListing(title.key, title.title, listOf(RemoteChapterListing("/2", "Ch. 2", "2"))), Instant.fromEpochSeconds(8))
        }

        suspend fun close() {
            library.close()
            if (stores.isCompleted) stores.await().close()
            scope.cancel()
        }
    }

    private fun offlineTest(multipleReaders: Boolean = false, readsSources: Boolean = true, test: suspend Fixture.() -> Unit) =
        offlineRuns(test, multipleReaders = multipleReaders, readsSources = readsSources)

    /** Runs each of [runs] in its own app over the same files, one after the other, as when the app starts again. */
    private fun offlineRuns(vararg runs: suspend Fixture.() -> Unit, multipleReaders: Boolean = false, readsSources: Boolean = true) {
        val root = Files.createTempDirectory("renkan-offline-reading").toRealPath()
        try {
            runBlocking {
                withTimeout(90_000) {
                    for (run in runs) {
                        val fixture = Fixture(root, multipleReaders, readsSources)
                        try {
                            fixture.run()
                        } finally {
                            fixture.close()
                        }
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun ChapterReader.openingFailed(): ReaderView.Failed = withTimeout(20_000) {
        view.first { it is ReaderView.Failed } as ReaderView.Failed
    }

    private suspend fun ChapterReader.drawn(): ReaderView.Showing = withTimeout(20_000) {
        view.first { it is ReaderView.Showing && it.pages.all { page -> page.tiles.isNotEmpty() } } as ReaderView.Showing
    }

    private suspend fun ChapterReader.drawnOrFailed(): ReaderView.Showing = withTimeout(20_000) {
        view.first { it is ReaderView.Showing && (it.problem != null || it.pages.all { page -> page.tiles.isNotEmpty() }) } as ReaderView.Showing
    }

    private suspend fun ChapterReader.failed(): ReaderView.Showing = withTimeout(20_000) {
        view.first { it is ReaderView.Showing && it.problem != null } as ReaderView.Showing
    }

    /** Reports every frame as drawn, as the screen does, until [done] or [millis] pass. Returns whether [done]. */
    private suspend fun ChapterReader.drawFramesUntil(millis: Long = 20_000, done: suspend () -> Boolean): Boolean = withTimeoutOrNull(millis) {
        while (!done()) {
            (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
            delay(5)
        }
        true
    } ?: false

    private fun assertShows(label: Int, view: ReaderView.Showing) {
        val tile = view.pages.first().tiles.first().image
        assertTrue(RealImages.close(RealImages.bandColor(label), with(RealImages) { tile.colorAt(tile.width / 2, 0) }))
    }

    private suspend fun Fixture.completed(chapter: ChapterId): Boolean = db().read { it.readingProgress(chapter) }.completed

    @Test
    fun desktopReaderOpensACompleteCopyWithoutRemoteChapters() = offlineTest(multipleReaders = true, readsSources = false) {
        val (kept, missing) = chapters().second
        assertEquals(ChapterDownloadResult.Complete, download(kept))
        val rows = state { it.editions.single().chapters.first().download == ChapterDownload.Complete }
        assertTrue(!rows.readsSources)
        assertNull(library.openReader(missing))
        val damaged = file(kept, 1)
        val original = damaged.readBytes()
        damaged.writeBytes(original.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        val handle = assertNotNull(library.openReader(kept))
        val reader = assertNotNull(handle.reader.value)
        reader.setViewport(400, 600)
        assertShows(1, reader.drawn())
        reader.scrollBy(600f)
        val problem = assertNotNull(reader.failed().problem)
        assertContains(problem.message, "damaged")
        assertTrue("Download it again" !in problem.message)
        assertContains(problem.actions, ReaderAction.Retry)
        damaged.writeBytes(original)
        reader.retry()
        assertShows(2, reader.drawn())
    }

    @Test
    fun openingADesktopDownloadLeavesProgressAndHistoryUntouched() = offlineTest(multipleReaders = true, readsSources = false) {
        val chapter = chapters().second.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        state { it.editions.single().chapters.first().download == ChapterDownload.Complete }
        val handle = assertNotNull(library.openReader(chapter))
        val reader = assertNotNull(handle.reader.value)
        reader.setViewport(400, 600)
        assertShows(1, reader.drawn())
        library.close()
        withRawConnection(root.resolve("library.db").toString()) {
            assertEquals(0, it.long("SELECT count(*) FROM reading_progress"))
            assertEquals(0, it.long("SELECT count(*) FROM reading_history"))
        }
    }

    private suspend fun ChapterReader.assertDesktopDownloadUnavailable(previous: ReaderView? = null) {
        val result = withTimeout(20_000) { view.first { it !== previous && it !is ReaderView.Opening } }
        assertEquals(
            ReaderView.Failed("This download can't be read on this device. Sources aren't available here.", setOf(ReaderAction.Retry)),
            assertIs<ReaderView.Failed>(result),
        )
    }

    @Test
    fun desktopRefusesAListedDownloadThatLostAPageAtStartupEvenOnRetry() {
        lateinit var lost: Path
        offlineRuns(
            {
                val chapter = chapters().second.first()
                assertEquals(ChapterDownloadResult.Complete, download(chapter))
                lost = file(chapter, 1)
            },
            {
                Files.delete(lost)
                library.showStored(null)
                val chapter = state { it.editions.isNotEmpty() }.editions.single().chapters.first()
                assertEquals(ChapterDownload.Complete, chapter.download)
                val reader = open(chapter.id)
                reader.assertDesktopDownloadUnavailable()
                assertEquals(listOf(0, 2), kept(chapter.id))
                val failure = reader.view.value
                reader.retry()
                reader.assertDesktopDownloadUnavailable(previous = failure)
            },
            readsSources = false,
        )
    }

    @Test
    fun desktopOffersOnlyRetryIfAListedDownloadDisappearsBeforeOpening() = offlineTest(readsSources = false) {
        val chapter = chapters().second.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        state { it.editions.single().chapters.first().download == ChapterDownload.Complete }
        store().release(assertNotNull(copy(chapter)).id)
        open(chapter).assertDesktopDownloadUnavailable()
    }

    @Test
    fun completeDownloadReadsWithoutItsSourceAndCompletesFromItsFilesLikeAFile() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        assertEquals(ChapterDownload.Complete, state { it.editions.single().chapters.first().download != null }.editions.single().chapters.first().download)
        asked.clear()
        listings.clear()
        refusing = { true }

        val reader = open(chapter)
        assertShows(1, reader.drawn())
        // Skipping to the end leaves page 2 without evidence, which the checks read from its file.
        reader.scrollBy(100_000f)
        reader.settle()
        assertTrue(reader.drawFramesUntil { completed(chapter) }, "The download did not complete from its files.")
        assertTrue((reader.view.value as ReaderView.Showing).offersReadMark.not())
        assertEquals(emptyList(), asked.toList(), "The source was asked for a downloaded page.")
        assertEquals(emptyList(), listings.toList(), "The source was asked to list a downloaded chapter.")
        library.closeChapter()
        assertTrue(state { it.history.isNotEmpty() }.history.first().downloaded)
    }

    @Test
    fun partialDownloadReadsItsKeptPagesFromFilesAndAsksTheSourceOnlyForTheRest() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        refusing = { it == 2 }
        assertIs<ChapterDownloadResult.Failed>(download(chapter))
        assertEquals(listOf(0, 1), kept(chapter))
        assertEquals(ChapterDownload.Partial, state { it.editions.single().chapters.first().download != null }.editions.single().chapters.first().download)
        asked.clear()
        refusing = { false }

        val reader = open(chapter)
        assertShows(1, reader.drawn())
        while (reader.scrollBy(600f) > 0f) reader.drawn()
        reader.settle()
        assertTrue(reader.drawFramesUntil { completed(chapter) }, "Reading every page did not complete the chapter.")
        assertEquals(listOf(2), asked.toList(), "Only the page that wasn't downloaded comes from the source.")
    }

    @Test
    fun partialDownloadAsksItsSourceForNoPageOnceTheSourceStoppedListingTheChapter() = offlineTest {
        // Enough pages that the last ones are read only once the person gets to them.
        colours = colours + ("/1" to (1..12).toList())
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        refusing = { it == 2 }
        assertIs<ChapterDownloadResult.Failed>(download(chapter))
        assertEquals(listOf(0, 1), kept(chapter))
        refusing = { false }
        listings.clear()
        asked.clear()

        val reader = open(chapter)
        assertShows(1, reader.drawn())
        reader.scrollBy(600f * 2)
        assertShows(3, reader.drawn())
        assertContains(asked.toList(), 2, "The page that wasn't downloaded did not come from the source.")
        assertEquals(listOf("/1"), listings.toList())

        listed = listOf("/2")
        gateway.refresh(edition)
        listings.clear()
        reader.scrollBy(600f * 9)
        assertContains(assertNotNull(reader.failed().problem).message, "wasn't downloaded")
        assertFalse(11 in asked, "A page was asked of a source that no longer lists the chapter.")
        assertEquals(emptyList(), listings.toList())
    }

    @Test
    fun pageDownloadedWhileTheChapterIsOpenIsReadFromItsFileWithTheDigestItWasKeptWith() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        refusing = { it == 2 }
        assertIs<ChapterDownloadResult.Failed>(download(chapter))
        refusing = { false }
        val reader = open(chapter)
        assertShows(1, reader.drawn())

        // The library learns page 3's digest only once it is downloaded, after the reader took the chapter's pages.
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        asked.clear()
        refusing = { true }
        while (reader.scrollBy(600f) > 0f) assertNull(reader.drawnOrFailed().problem?.message)
        reader.settle()
        assertTrue(reader.drawFramesUntil { completed(chapter) }, "The page downloaded meanwhile did not read from its file.")
        assertEquals(emptyList(), asked.toList(), "The source was asked for a downloaded page.")
    }

    @Test
    fun damagedPageOffersDownloadAgainWhichDownloadsThatPageOnly() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        // The device changed the file under the copy: same size, other bytes.
        val file = file(chapter, 1)
        file.writeBytes(file.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        asked.clear()

        val handle = assertNotNull(library.openReader(chapter))
        val reader = assertNotNull(handle.reader.value).also { it.setViewport(400, 600) }
        reader.drawn()
        reader.scrollBy(600f)
        val problem = assertNotNull(reader.failed().problem)
        assertContains(problem.actions, ReaderAction.DownloadAgain)
        assertEquals(emptyList(), asked.toList(), "A damaged download asked the source.")

        // The repair reads the first page back after the reader did, and waits there.
        val first = file(chapter, 0)
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        files.opening = { path -> if (path == first && reading.complete(Unit)) release.await() }
        try {
            handle.downloadAgain(chapter)
            reading.await()
            // The reader says the pages are being asked for, and then what came of it.
            assertEquals(DownloadAgainState(chapter, pending = true), library.state.value.downloadAgain)
            assertEquals(library.state.value.downloadAgain, handle.downloadAgain.value)
        } finally {
            release.countDown()
        }
        val ended = state { it.downloadAgain?.pending == false }.downloadAgain!!
        assertEquals(ended, handle.downloadAgain.value)
        assertEquals("The damaged pages are queued to download again.", ended.outcome)
        assertEquals(listOf(0, 2), kept(chapter))
        assertEquals(DownloadStatus.Queued(), request(chapter)!!.status)
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        assertEquals(listOf(1), asked.toList(), "More than the damaged page was downloaded again.")

        reader.retry()
        assertShows(2, reader.drawn())
        handle.close()
        assertNull(library.state.value.downloadAgain)
        assertNull(handle.downloadAgain.value)
    }

    @Test
    fun repairingOneReaderWhileRelinkingAnotherKeepsBothResultsAndProtectsTheLease() = offlineTest(multipleReaders = true) {
        val (remote, leased) = chapters().second
        assertEquals(ChapterDownloadResult.Complete, download(remote))
        assertEquals(ChapterDownloadResult.Complete, download(leased))
        val folder = Files.createDirectory(root.resolve("Local"))
        folder.resolve("1.png").writeBytes(image(7))
        folder.resolve("2.png").writeBytes(image(8))
        picker.folders.addLast(folder)
        library.addFolder()
        val local = state { it.activity == null && it.editions.size == 2 }.editions.single { !it.fromSource }.chapters.single()
        val moved = Files.move(folder, root.resolve("Moved"))
        val damaged = file(remote, 1)
        damaged.writeBytes(damaged.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        val first = assertNotNull(library.openReader(remote))
        val reader = assertNotNull(first.reader.value)
        reader.setViewport(400, 600)
        reader.drawn()
        reader.scrollBy(600f)
        assertContains(assertNotNull(reader.failed().problem).actions, ReaderAction.DownloadAgain)
        val second = assertNotNull(library.openReader(local.id))
        val next = assertNotNull(second.reader.value)
        next.setViewport(400, 600)
        next.openingFailed()
        val held = file(remote, 0)
        val repairing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        files.opening = { path -> if (path == held && repairing.complete(Unit)) release.await() }
        try {
            first.downloadAgain(remote)
            repairing.await()
            assertTrue(assertNotNull(first.downloadAgain.value).pending)
            assertNull(second.downloadAgain.value)
            picker.folders.addLast(moved)
            library.relink(local.id)
            assertShows(7, next.drawn())
            state { it.activity == null }
        } finally {
            release.countDown()
        }
        first.downloadAgain.first { it?.pending == false }
        assertEquals(DownloadStatus.Queued(), request(remote)?.status)
        assertNull(second.downloadAgain.value)
        assertNull(next.drawn().notice)
        val third = assertNotNull(library.openReader(leased))
        val kept = assertNotNull(third.reader.value)
        kept.setViewport(400, 600)
        assertShows(4, kept.drawn())
        val storage = assertNotNull(library.downloadStorage)
        val item = storage.usage().copies.single { it.chapter == leased }
        val deleting = scope.async { storage.delete(item) }
        db().changes.first { db().read { it.offline.copy(item.id)?.copy?.state } == OfflineCopyState.Releasing }
        assertFalse(deleting.isCompleted)
        assertTrue(root.resolve("offline").resolve(item.id.value).exists())
        third.close()
        deleting.await()
        assertNull(copy(leased))
        assertEquals(setOf(first, second), library.readers.value.toSet())
        next.scrollBy(300f)
        next.settle()
        second.close()
        state { it.history.any { row -> row.chapterId == local.id } }
        assertEquals(listOf(local.id), db().read { it.readingHistory(10).map { entry -> entry.chapterId } })
    }

    @Test
    fun repairingADownloadWhileRelinkingTheNextChapterKeepsTheirResultsSeparate() = offlineTest {
        val remote = chapters().second.first()
        assertEquals(ChapterDownloadResult.Complete, download(remote))
        val folder = Files.createDirectory(root.resolve("Local"))
        folder.resolve("1.png").writeBytes(image(7))
        folder.resolve("2.png").writeBytes(image(8))
        picker.folders.addLast(folder)
        library.addFolder()
        val local = state { it.activity == null && it.editions.size == 2 }.editions.single { !it.fromSource }.chapters.single()
        val moved = Files.move(folder, root.resolve("Moved"))

        val damaged = file(remote, 1)
        damaged.writeBytes(damaged.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        val reader = open(remote)
        reader.drawn()
        reader.scrollBy(600f)
        assertContains(assertNotNull(reader.failed().problem).actions, ReaderAction.DownloadAgain)
        val held = file(remote, 0)
        val repairing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        files.opening = { path -> if (path == held && repairing.complete(Unit)) release.await() }
        val next = try {
            library.downloadAgain(remote)
            repairing.await()
            library.closeChapter()
            val next = open(local.id)
            next.openingFailed()
            picker.folders.addLast(moved)
            library.relink(local.id)
            assertShows(7, next.drawn())
            state { it.activity == null }
            next
        } finally {
            release.countDown()
        }
        val repaired = state { it.editionOf(remote)?.chapters?.first { chapter -> chapter.id == remote }?.download == ChapterDownload.Partial }
        assertNull(repaired.downloadAgain)
        assertEquals(DownloadStatus.Queued(), request(remote)?.status)
        assertNull(next.drawn().notice)
        next.scrollBy(300f)
        next.settle()
        library.closeChapter()
        state { it.history.isNotEmpty() }
        assertEquals(listOf(local.id), db().read { it.readingHistory(10).map { entry -> entry.chapterId } })
    }

    @Test
    fun downloadAgainSaysWhatCameOfItOnlyInTheVisitThatAskedAndTheNextChapterCanAskForItsOwn() = offlineTest {
        val (_, chapters) = chapters()
        val (first, second) = chapters
        for (chapter in chapters) {
            assertEquals(ChapterDownloadResult.Complete, download(chapter))
            val file = file(chapter, 1)
            file.writeBytes(file.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        }
        val held = file(first, 0)
        val reading = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val reader = open(first)
            reader.drawn()
            reader.scrollBy(600f)
            assertContains(assertNotNull(reader.failed().problem).actions, ReaderAction.DownloadAgain)
            // The repair reads the first page back after the reader did.
            files.opening = { path -> if (path == held && reading.complete(Unit)) release.await() }
            library.downloadAgain(first)
            reading.await()
            assertEquals(DownloadAgainState(first, pending = true), library.state.value.downloadAgain)

            // The person goes on to the next chapter while the first one's pages are still read back.
            val forward = library.state.value.adjacentChapter(first, forward = true)?.id == second
            library.openAdjacentChapter(first, forward)
            withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == second } }
            assertNull(library.state.value.downloadAgain, "The next chapter showed what the first one asked for.")

            library.downloadAgain(second)
            assertEquals(DownloadAgainState(second, pending = true), library.state.value.downloadAgain, "The next chapter's Download again did nothing.")
        } finally {
            release.countDown()
        }
        val ended = state { it.downloadAgain?.pending == false }.downloadAgain!!
        assertEquals(second, ended.chapterId)
        assertEquals(listOf(0, 2), kept(first))
        assertEquals(listOf(0), kept(second))
        assertEquals(second, state { it.downloadAgain != null }.downloadAgain!!.chapterId, "The first chapter's outcome replaced the second's.")

        val back = library.state.value.adjacentChapter(second, forward = true)?.id == first
        library.openAdjacentChapter(second, back)
        withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == first } }
        assertNull(library.state.value.downloadAgain, "Going back showed what an earlier visit asked for.")
    }

    @Test
    fun downloadAgainOfAnEditionOutsideTheLibraryDropsNothingAndSaysItIsNotInTheLibrary() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val file = file(chapter, 1)
        val damaged = file.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        file.writeBytes(damaged)
        db().write { it.removeEdition(edition, Instant.fromEpochSeconds(8)) }

        assertFailsWith<DownloadRequestStaleException> { downloads.downloadAgain(chapter) }
        library.downloadAgain(chapter)
        state { it.downloadAgain?.outcome == "Add the title to your library to download it again." }

        assertEquals(listOf(0, 1, 2), kept(chapter), "A refused Download again forgot the damaged page.")
        assertTrue(file.exists(), "A refused Download again deleted the damaged page's file.")
        assertContentEquals(damaged, file.readBytes())
        assertNull(request(chapter))
    }

    @Test
    fun downloadAgainOfATitleRemovedWhileItsPagesAreReadBackDeletesAndForgetsNothing() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val file = file(chapter, 1)
        val damaged = file.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        file.writeBytes(damaged)
        val first = file(chapter, 0)
        val reading = CompletableDeferred<Unit>()
        val removed = CountDownLatch(1)
        files.opening = { path -> if (path == first && reading.complete(Unit)) removed.await() }

        val asking = scope.async { runCatching { downloads.downloadAgain(chapter) } }
        try {
            reading.await()
            library.removeEdition(edition)
            withTimeout(20_000) { while (db().read { it.edition(edition)!!.removedAt } == null) delay(5) }
        } finally {
            removed.countDown()
        }

        assertIs<DownloadRequestStaleException>(asking.await().exceptionOrNull())
        assertEquals(listOf(0, 1, 2), kept(chapter), "A refused Download again forgot the damaged page.")
        assertContentEquals(damaged, file.readBytes())
        assertNull(request(chapter))
    }

    @Test
    fun removingATitleWaitsForADownloadAgainThatCheckedItUntilTheChapterWasAskedFor() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val file = file(chapter, 1)
        file.writeBytes(file.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        val last = file(chapter, 2)
        val folder = last.parent
        val readBack = java.util.concurrent.atomic.AtomicBoolean(false)
        val deleting = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        files.opening = { path -> if (path == last) readBack.set(true) }
        // Once every page was read back, the folder is looked at only after the title's last check, as deleting begins.
        files.inspecting = { path -> if (readBack.get() && path == folder && deleting.complete(Unit)) release.await() }

        val asking = scope.async { downloads.downloadAgain(chapter) }
        try {
            deleting.await()
            library.removeEdition(edition)
            assertNull(
                withTimeoutOrNull(500) { while (db().read { it.edition(edition)!!.removedAt } == null) delay(5) },
                "The title was removed while Download again deleted its pages.",
            )
        } finally {
            release.countDown()
        }

        // The chapter was asked for while its title was in the library, and the removal came after.
        assertEquals(DownloadStatus.Queued(), asking.await().status)
        withTimeout(20_000) { while (db().read { it.edition(edition)!!.removedAt } == null) delay(5) }
        assertEquals(listOf(0, 2), kept(chapter))
    }

    @Test
    fun downloadAgainRetriesAFailedRequestAndResumesOneThePersonPausedButNotOneWaitingForAnAccount() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }

        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
        assertEquals(DownloadStatus.Queued(), downloads.downloadAgain(chapter)?.status)
        assertEquals(DownloadStatus.Queued(), request(chapter)!!.status)
        assertEquals(0, request(chapter)!!.attempts)

        db().write { it.downloads.pause(enqueued.id, DownloadState.Queued) }
        downloads.downloadAgain(chapter)
        assertEquals(DownloadStatus.Queued(), request(chapter)!!.status)

        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) }
        downloads.downloadAgain(chapter)
        // Going on as another account is for the person to confirm in the queue.
        assertEquals(DownloadStatus.Waiting(DownloadWait.AccountChanged), request(chapter)!!.status)
        assertEquals(enqueued.id, request(chapter)!!.id)
    }

    @Test
    fun deletingADownloadWhileItIsReadWaitsForTheChapterToCloseAndAddsNothingMeanwhile() = offlineTest {
        // Enough pages that the last ones are read only once the person gets to them.
        colours = colours + ("/1" to (1..12).toList())
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val copy = assertNotNull(copy(chapter))
        asked.clear()
        listings.clear()
        refusing = { true }

        val reader = open(chapter)
        assertShows(1, reader.drawn())
        val deleting = scope.async { store().release(copy.id) }
        withTimeout(20_000) { while (db().read { it.offline.copy(copy.id)?.copy?.state } != OfflineCopyState.Releasing) delay(5) }
        assertNull(withTimeoutOrNull(300) { deleting.await() }, "The download was deleted under the open chapter.")
        // Pages first read after the deletion began still come from the files the lease keeps, and the source is not asked.
        reader.scrollBy(600f * 10)
        assertShows(11, reader.drawn())
        assertEquals(emptyList(), asked.toList())
        assertEquals(emptyList(), listings.toList())

        library.closeChapter()
        withTimeout(20_000) { deleting.await() }
        assertNull(copy(chapter))
        assertTrue(!root.resolve("offline").resolve(copy.id.value).exists())
    }

    @Test
    fun chapterItsSourceStoppedListingOpensFromItsCompleteDownloadAndAsksNothing() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        listed = listOf("/2")
        gateway.refresh(edition)
        library.showStored(null)
        asked.clear()
        listings.clear()

        val reader = open(chapter)
        assertShows(1, reader.drawn())
        reader.scrollBy(100_000f)
        reader.settle()
        assertTrue(reader.drawFramesUntil { completed(chapter) })
        assertEquals(emptyList(), asked.toList())
        assertEquals(emptyList(), listings.toList())
    }

    @Test
    fun chapterItsSourceStoppedListingDoesNotOpenFromAPartialDownloadAndAsksNothing() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        refusing = { it == 2 }
        assertIs<ChapterDownloadResult.Failed>(download(chapter))
        refusing = { false }
        listed = listOf("/2")
        gateway.refresh(edition)
        library.showStored(null)
        val shown = state { it.editions.single().chapters.first { row -> row.id == chapter }.unlisted }
        assertFalse(shown.canOpen(shown.editions.single(), shown.editions.single().chapters.first { it.id == chapter }))
        asked.clear()
        listings.clear()

        // Asked for all the same, as from a list shown before the refresh, it neither opens nor asks its source.
        library.openChapter(chapter)
        assertNull(withTimeoutOrNull(500) { library.reader.filterNotNull().first() }, "A chapter its source dropped opened from part of its download.")
        assertEquals(emptyList(), asked.toList())
        assertEquals(emptyList(), listings.toList())
    }

    @Test
    fun downloadThatLostAPageWhenTheAppStartedDoesNotOpenAChapterItsSourceStoppedListing() {
        var chapter: ChapterId? = null
        lateinit var lost: Path
        offlineRuns(
            {
                val (edition, chapters) = chapters()
                val first = chapters.first().also { chapter = it }
                assertEquals(ChapterDownloadResult.Complete, download(first))
                listed = listOf("/2")
                gateway.refresh(edition)
                lost = file(first, 1)
            },
            {
                val chapter = assertNotNull(chapter)
                Files.delete(lost)
                library.showStored(null)
                // The rows still say the download is complete, until the store compares them with the files.
                val shown = state { it.editions.isNotEmpty() }
                val row = shown.editions.single().chapters.first { it.id == chapter }
                assertEquals(ChapterDownload.Complete, row.download)
                assertTrue(shown.canOpen(shown.editions.single(), row))

                library.openChapter(chapter)
                val reader = withTimeout(20_000) { library.reader.filterNotNull().first { it.chapterId == chapter } }
                assertContains(reader.openingFailed().message, "no longer lists")
                assertEquals(listOf(0, 2), kept(chapter))
                assertEquals(emptyList(), asked.toList())
                assertEquals(emptyList(), listings.toList())
            },
        )
    }

    @Test
    fun useNewPagesPointsAFailedDownloadAtThePagesTheSourceHasNowAndKeepsTheOldCopy() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val old = assertNotNull(copy(chapter))
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        library.showStored(null)
        assertTrue(state { it.editions.single().chapters.first().downloadPagesChanged }.editions.isNotEmpty())
        colours = colours + ("/1" to listOf(6, 7))

        assertEquals(NewDownloadPages.Queued, downloads.useNewPages(chapter))

        val current = db().read { it.manifestRevisions(chapter).last() }
        assertEquals(2, current.pages.size)
        assertEquals(current.id, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Queued(), request(chapter)!!.status)
        // The copy of the earlier pages stays until it is released.
        assertEquals(old, db().read { it.offline.copy(old.id)?.copy })
    }

    @Test
    fun useNewPagesAsksNothingOfASourceThatNoLongerListsTheChapter() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        // The source drops the chapter after the person saw the offer to use its new pages.
        listed = listOf("/2")
        gateway.refresh(edition)
        colours = colours + ("/1" to listOf(6, 7))
        listings.clear()
        asked.clear()

        assertEquals(NewDownloadPages.NotListed, downloads.useNewPages(chapter))

        assertEquals(emptyList(), listings.toList(), "The source was asked to list a chapter it no longer lists.")
        assertEquals(emptyList(), asked.toList())
        assertEquals(before, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), request(chapter)!!.status)
    }

    @Test
    fun useNewPagesAsksNothingOfASourceThatStoppedListingTheChapterWhileItWaitedForTheSource() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        colours = colours + ("/1" to listOf(6, 7))
        sessions.end { true }
        val starting = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        runner.starting = {
            starting.complete(Unit)
            started.await()
        }
        listings.clear()
        asked.clear()

        val using = scope.async { downloads.useNewPages(chapter) }
        // The source is starting for it when the refresh stops listing the chapter.
        starting.await()
        unlistFirst(edition)
        started.complete(Unit)

        assertEquals(NewDownloadPages.NotListed, using.await())
        assertEquals(emptyList(), listings.toList(), "The source was asked to list a chapter it no longer lists.")
        assertEquals(emptyList(), asked.toList())
        assertEquals(before, db().read { it.manifestRevisions(chapter).last().id })
        assertEquals(before, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), request(chapter)!!.status)
    }

    @Test
    fun useNewPagesOfATitleRemovedFromTheLibraryChangesNothingAndSaysTheDownloadIsStale() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        // The reader took the new pages already, so nothing more is asked of the source.
        colours = colours + ("/1" to listOf(6, 7))
        gateway.open(chapter, replacing = before).close()
        db().write { it.removeEdition(edition, Instant.fromEpochSeconds(8)) }

        assertEquals(NewDownloadPages.Stale, downloads.useNewPages(chapter))

        // The request is not pointed at the new pages when it can't be retried.
        assertEquals(before, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), request(chapter)!!.status)
    }

    @Test
    fun useNewPagesAsksNothingOfTheSourceForATitleRemovedFromTheLibrary() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        colours = colours + ("/1" to listOf(6, 7))
        db().write { it.removeEdition(edition, Instant.fromEpochSeconds(8)) }
        listings.clear()

        assertEquals(NewDownloadPages.Stale, downloads.useNewPages(chapter))

        assertEquals(emptyList(), listings.toList(), "The source was asked for the pages of a title outside the library.")
        assertEquals(before, db().read { it.manifestRevisions(chapter).last().id })
        assertEquals(before, request(chapter)!!.revisionId)
    }

    @Test
    fun useNewPagesOfATitleRemovedWhileItsSourceListsThePagesStoresNoNewPages() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val old = assertNotNull(copy(chapter))
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        colours = colours + ("/1" to listOf(6, 7))
        val listing = CompletableDeferred<Unit>()
        val removed = CompletableDeferred<Unit>()
        val listPages = server.pages
        server.pages = { listed ->
            listing.complete(Unit)
            removed.await()
            listPages(listed)
        }

        val using = scope.async { downloads.useNewPages(chapter) }
        try {
            listing.await()
            db().write { it.removeEdition(edition, Instant.fromEpochSeconds(8)) }
        } finally {
            removed.complete(Unit)
        }

        assertEquals(NewDownloadPages.Stale, using.await())
        assertEquals(before, db().read { it.manifestRevisions(chapter).last().id }, "The new pages were stored for a title outside the library.")
        assertEquals(old, copy(chapter))
        assertEquals(before, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), request(chapter)!!.status)
    }

    @Test
    fun useNewPagesOfAChapterUnlistedWhileItsSourceListsThePagesStoresNoNewPages() = offlineTest {
        val (edition, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val old = assertNotNull(copy(chapter))
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        colours = colours + ("/1" to listOf(6, 7))
        val listing = CompletableDeferred<Unit>()
        val unlisted = CompletableDeferred<Unit>()
        val listPages = server.pages
        server.pages = { listed ->
            listing.complete(Unit)
            unlisted.await()
            listPages(listed)
        }

        val using = scope.async { downloads.useNewPages(chapter) }
        try {
            listing.await()
            unlistFirst(edition)
        } finally {
            unlisted.complete(Unit)
        }

        assertEquals(NewDownloadPages.NotListed, using.await())
        // Its complete download of the pages it had stays current, so the chapter still opens from it.
        assertEquals(before, db().read { it.manifestRevisions(chapter).last().id }, "New pages were stored for a chapter its source no longer lists.")
        assertEquals(old, copy(chapter))
        assertEquals(before, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), request(chapter)!!.status)
    }

    @Test
    fun useNewPagesSaysWhyTheSourceDidNotAnswerAndLeavesTheDownloadAsItWas() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val before = db().read { it.manifestRevisions(chapter).last().id }
        val enqueued = db().write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)).single() }
        db().write { it.downloads.finish(enqueued.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) }
        server.pages = { throw SourceFailure(SourceProblem.SignInNeeded) }

        library.useNewDownloadPages(chapter)

        assertEquals(SourceProblem.SignInNeeded.explanation(), state { it.notice != null }.notice)
        assertEquals(before, db().read { it.manifestRevisions(chapter).last().id })
        assertEquals(before, request(chapter)!!.revisionId)
        assertEquals(DownloadStatus.Failed(DownloadFailure.PagesChanged), request(chapter)!!.status)
    }

    @Test
    fun closedPagesHoldTheDownloadUntilAReadOfItsFileStillRunningEnds() = offlineTest {
        val (_, chapters) = chapters()
        val chapter = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, download(chapter))
        val copy = assertNotNull(copy(chapter))
        val revision = db().read { it.manifestRevisions(chapter).last() }
        val pages = assertNotNull(offline.open(copy, revision.pages.size, source = null))
        val first = file(chapter, 0)
        val writing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val sink = object : PageSink {
            override fun begin(declaredBytes: Long?) = Unit

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                // A worker the reader cancelled can't stop while it is inside the file's read.
                if (writing.complete(Unit)) release.await()
            }
        }
        val read = scope.async(Dispatchers.IO) { runCatching { pages.read(revision.pages[0], sink) } }
        writing.await()
        pages.close()

        val deleting = scope.async { store().release(copy.id) }
        withTimeout(20_000) { while (db().read { it.offline.copy(copy.id)?.copy?.state } != OfflineCopyState.Releasing) delay(5) }
        assertNull(withTimeoutOrNull(500) { deleting.await() }, "The download was deleted while its file was being read.")
        assertTrue(first.exists())

        release.countDown()
        read.await()
        withTimeout(20_000) { deleting.await() }
        assertNull(db().read { it.offline.copy(copy.id) })
    }

    private companion object {
        val title = ListedTitle("/series", "Seed")

        fun image(label: Int): ByteArray = RealImages.stripedPng(800, 1200, band = 1200, first = label)
    }
}
