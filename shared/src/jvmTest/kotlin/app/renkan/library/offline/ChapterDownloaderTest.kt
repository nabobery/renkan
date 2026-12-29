package app.renkan.library.offline

import app.renkan.activation.ActivePackages
import app.renkan.library.index.ByteArraySink
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.TestImages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.PageToKeep
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.FakeRunner
import app.renkan.source.FakeSecrets
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.ListedTitle
import app.renkan.source.ListedTitles
import app.renkan.source.ScriptedBody
import app.renkan.source.ScriptedServer
import app.renkan.source.SourceFailure
import app.renkan.source.SourceFixture
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.sourceIds
import app.renkan.source.SourceGateway
import app.renkan.source.SourcePage
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceSessions
import app.renkan.source.StreamingFakeSources
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Downloads chapters through the real gateway, session sharing, library database and offline store, from a scripted
 * source whose responses stream as a server's do. Waits between tries are recorded instead of waited.
 */
class ChapterDownloaderTest {
    private val title = ListedTitle("/series/1", "Seed")
    private val images = listOf(TestImages.png(30, 40), TestImages.png(40, 30), TestImages.png(50, 50))
    private val site = SiteOrigin.of("https://manga.example")!!

    private inner class Fixture(val db: LibraryDatabase, val scope: CoroutineScope, val root: Path, limits: ChapterIndexLimits) {
        val listings = AtomicInteger()

        /** The pages requested, by index, in order. */
        val requested = CopyOnWriteArrayList<Int>()
        val server = ScriptedServer().apply {
            titles = { _, _ -> ListedTitles(listOf(title), hasMore = false) }
            chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "1", 1f), ListedChapter("/b/2", "2", 2f))) }
            pages = {
                val listing = listings.incrementAndGet()
                List(images.size) { SourcePage(it, "https://library.example/p$it?listing=$listing", null) }
            }
        }

        /** The response to the request of a page from the listing it was in. */
        @Volatile var respond: suspend (SourcePage, listing: Int) -> RemotePageImage = { page, _ -> StreamingFakeSources.whole(images[page.index]) }

        init {
            server.response = { page ->
                requested += page.index
                respond(page, page.url.substringAfter("listing=").toInt())
            }
        }

        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        val sessions = SourceSessions(runner, scope)
        val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> SourceFixture.code() } }, secrets, limits)
        val files = FaultyFiles()
        val waits = CopyOnWriteArrayList<Duration>()

        /** Runs during each wait between tries. */
        @Volatile var onWait: suspend () -> Unit = {}
        lateinit var store: OfflineStore
        val downloader by lazy { ChapterDownloader(gateway, store, db, wait = { waits += it; onWait() }, clock = { Instant.fromEpochSeconds(7) }) }

        suspend fun source(id: Int = 0): SourceInstanceId = db.addSource(sourceIds[id]).also { secrets.kept[it] = "key-$id" }

        suspend fun website(): SourceInstanceId = db.write {
            it.remote.addSource(SourceConfiguration(SITE_PACKAGE, sourceIds[0]), it.approveExtension(SITE_PACKAGE), SourceLabels("Site", "en"), setOf(site))
        }

        suspend fun chapter(source: SourceInstanceId, key: String = "/b/1"): ChapterId = gateway.keepForReading(gateway.chapters(source, title), key)

        /** A chapter of an edition in the library, which [unlist] can refresh. */
        suspend fun chapterOfEdition(source: SourceInstanceId): Pair<EditionId, ChapterId> {
            val edition = gateway.add(gateway.chapters(source, title), allowSameTitle = false).editionId
            return edition to db.read { reader -> reader.remote.remoteChapters(edition).first { it.key == "/b/1" }.chapterId }
        }

        /** Refreshes [edition] from a listing that no longer has chapter `/b/1`. */
        suspend fun unlist(edition: EditionId) {
            server.chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/2", "2", 2f))) }
            gateway.refresh(edition)
        }

        suspend fun revision(chapter: ChapterId): ManifestRevision = db.read { it.manifestRevisions(chapter).last() }

        suspend fun digest(chapter: ChapterId, index: Int): String? = revision(chapter).pages[index].contentSha256

        /** The ordinals the copy of [chapter]'s current revision has rows for. */
        suspend fun kept(chapter: ChapterId): List<Int> = db.read { reader ->
            val copy = reader.offline.copyOf(chapter, reader.manifestRevisions(chapter).last().id) ?: return@read emptyList()
            reader.offline.copy(copy.id)!!.pages.map { it.ordinal }
        }

        /** The names in every copy's folder. */
        fun names(): List<String> = Files.list(root).use { entries ->
            entries.filter { Files.isDirectory(it) }.toList().flatMap { folder -> folder.listDirectoryEntries().map { it.name } }.sorted()
        }

        suspend fun page(chapter: ChapterId, index: Int): ByteArray {
            val copy = assertNotNull(db.read { it.offline.copyOf(chapter, it.manifestRevisions(chapter).last().id) })
            return root.resolve(copy.id.value).resolve(index.toString()).readBytes()
        }

        fun stalled(index: Int) = ScriptedBody(images[index].copyOf(images[index].size / 2), tail = images[index].copyOfRange(images[index].size / 2, images[index].size))
    }

    private fun downloaderTest(limits: ChapterIndexLimits = ChapterIndexLimits(), body: suspend Fixture.() -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val root = Path.of(path).resolveSibling("offline")
            val fixture = Fixture(db, scope, root, limits)
            try {
                fixture.store = OfflineStore.open(root, LibraryOfflineRows(db), HEADROOM, fixture.files)
                fixture.store.use { withTimeout(60.seconds) { fixture.body() } }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun everyPageIsKeptOnceInPageOrderUnderTheDigestItsReadEstablished() = downloaderTest {
        val chapter = chapter(source())

        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))

        assertEquals(listOf(0, 1, 2), requested)
        assertEquals(1, listings.get())
        assertEquals(listOf(0, 1, 2), kept(chapter))
        images.forEachIndexed { index, image -> assertContentEquals(image, page(chapter, index)) }
        assertEquals(listOf("0", "1", "2"), names())
        assertEquals(OfflineCopyState.Complete, db.read { it.offline.all().single().copy.state })
        assertEquals(emptyList(), waits)
        // Once complete, nothing more is asked for.
        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))
        assertEquals(3, requested.size)
    }

    @Test
    fun pagesARepairForgetsWhileTheChapterDownloadsAreKeptAgainBeforeItEnds() = downloaderTest {
        val chapter = chapter(source())
        respond = { page, _ -> if (page.index == 2) throw SourceFailure(SourceProblem.ServerFailed) else StreamingFakeSources.whole(images[page.index]) }
        assertIs<ChapterDownloadResult.Failed>(downloader.download(chapter))
        assertEquals(listOf(0, 1), kept(chapter))
        val copy = assertNotNull(db.read { it.offline.copyOf(chapter, it.manifestRevisions(chapter).last().id) })
        root.resolve(copy.id.value).resolve("0").writeBytes(images[1])
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        respond = { page, _ ->
            if (page.index == 2) {
                reached.complete(Unit)
                release.await()
            }
            StreamingFakeSources.whole(images[page.index])
        }
        requested.clear()

        val download = scope.async { downloader.download(chapter) }
        reached.await()
        // The person asks for the damaged page again while the download fetches the last one.
        assertEquals(listOf(revision(chapter).pages[0].id), store.dropDamaged(copy.id))
        release.complete(Unit)

        assertEquals(ChapterDownloadResult.Complete, download.await())
        assertEquals(listOf(0, 1, 2), kept(chapter))
        assertEquals(listOf(2, 0), requested)
        images.forEachIndexed { index, image -> assertContentEquals(image, page(chapter, index)) }
    }

    @Test
    fun anExpiredAddressThatAnswersWithAWebPageIsListedAgainForTheNextTry() = downloaderTest {
        val chapter = chapter(source())
        respond = { page, listing -> if (listing == 1 && page.index == 0) StreamingFakeSources.expired() else StreamingFakeSources.whole(images[page.index]) }

        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))

        assertEquals(2, listings.get())
        assertEquals(listOf(0, 0, 1, 2), requested)
        assertEquals(listOf(2.seconds), waits)
        assertEquals(listOf("0", "1", "2"), names())
    }

    @Test
    fun aStalledBodyThatTheBrokerEndsIsTriedAgainAndLeavesNoPartialFile() = downloaderTest {
        val chapter = chapter(source())
        val body = stalled(1)
        respond = { page, listing -> if (listing == 1 && page.index == 1) body.image(images[1].size.toLong()) else StreamingFakeSources.whole(images[page.index]) }
        val download = scope.async { downloader.download(chapter) }
        body.stalled.await()
        // The partial file holds what arrived so far.
        assertEquals(listOf("0"), names().filterNot { it.endsWith(PartialFileSink.PARTIAL) })
        assertEquals(1, names().count { it.endsWith(PartialFileSink.PARTIAL) })

        body.close()

        assertEquals(ChapterDownloadResult.Complete, download.await())
        assertEquals(listOf(0, 1, 1, 2), requested)
        assertEquals(listOf(2.seconds), waits)
        assertEquals(listOf("0", "1", "2"), names())
        images.forEachIndexed { index, image -> assertContentEquals(image, page(chapter, index)) }
    }

    @Test
    fun aShortBodyIsTriedAgain() = downloaderTest {
        val chapter = chapter(source())
        respond = { page, listing -> if (listing == 1 && page.index == 2) StreamingFakeSources.short(images[2]) else StreamingFakeSources.whole(images[page.index]) }

        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))

        assertEquals(listOf(0, 1, 2, 2), requested)
        assertEquals(listOf(2.seconds), waits)
        assertEquals(listOf("0", "1", "2"), names())
    }

    @Test
    fun aPageWhoseDeclaredDigestIsWrongFailsAfterThreeTriesAndIsNotKept() = downloaderTest {
        val chapter = chapter(source())
        respond = { page, _ ->
            val bytes = images[page.index]
            if (page.index == 1) RemotePageImage(ByteArrayInputStream(bytes), bytes.size.toLong(), "00".repeat(32)) else StreamingFakeSources.whole(bytes)
        }

        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Damaged(PageFailure.ChecksumMismatch)), downloader.download(chapter))

        assertEquals(listOf(0, 1, 1, 1), requested)
        assertEquals(3, listings.get())
        assertEquals(listOf(2.seconds, 4.seconds), waits)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
        assertNull(digest(chapter, 1))
    }

    @Test
    fun validBytesOtherThanTheEstablishedOnesStopTheChapterAndKeepItsCopy() = downloaderTest {
        val chapter = chapter(source())
        gateway.open(chapter).use { reader -> reader.read(revision(chapter).pages[1], ByteArraySink()) }
        respond = { page, _ -> StreamingFakeSources.whole(images[if (page.index == 1) 2 else page.index]) }

        assertEquals(ChapterDownloadResult.Changed, downloader.download(chapter))

        assertEquals(emptyList(), waits)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
    }

    @Test
    fun aReaderAndTheDownloaderReadingOnePageAtOnceEstablishOneDigestAndKeepOneFile() = downloaderTest {
        val chapter = chapter(source())
        val reader = gateway.open(chapter)
        val bodies = List(2) { stalled(0) }
        val next = AtomicInteger()
        respond = { page, _ -> if (page.index == 0) bodies[next.getAndIncrement()].image(images[0].size.toLong()) else StreamingFakeSources.whole(images[page.index]) }
        val page = revision(chapter).pages[0]

        val reading = scope.async { ByteArraySink().also { reader.read(page, it) }.bytes() }
        val downloading = scope.async { downloader.download(chapter) }
        bodies.forEach { it.stalled.await() }
        bodies.forEach { it.release() }

        assertContentEquals(images[0], reading.await())
        assertEquals(ChapterDownloadResult.Complete, downloading.await())
        reader.close()
        assertNotNull(digest(chapter, 0))
        assertContentEquals(images[0], page(chapter, 0))
        assertEquals(listOf("0", "1", "2"), names())
        // The reader's opening listed the pages and the download listed them for its own reads.
        assertEquals(2, listings.get())
        assertEquals(listOf(0, 0, 1, 2), requested.sorted())
        assertEquals(1, runner.started.size)
    }

    /** Lands [change] once the response of page 1 began, and checks that nothing was kept from then on. */
    private suspend fun Fixture.changeMidChapter(source: SourceInstanceId, expected: DownloadWait, change: suspend Fixture.() -> Unit) {
        val chapter = chapter(source)
        files.creating = { path -> if (path.name.startsWith("1.")) runBlocking { change() } }

        assertEquals(ChapterDownloadResult.Waiting(expected), downloader.download(chapter))

        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
        assertNull(digest(chapter, 1))
        assertEquals(listOf(0, 1), requested)
        assertEquals(emptyList(), waits)
    }

    @Test
    fun anotherKeyMidChapterKeepsNothingAfterwardsAndWaitsForTheAccount() = downloaderTest {
        val source = source()
        changeMidChapter(source, DownloadWait.AccountChanged) { gateway.changeSecret(source, "another") }
    }

    @Test
    fun signingOutMidChapterKeepsNothingAfterwardsAndWaitsForTheAccount() = downloaderTest {
        val source = source()
        changeMidChapter(source, DownloadWait.AccountChanged) { gateway.signOut(source) }
    }

    @Test
    fun turningTheSourceOffMidChapterKeepsNothingAfterwardsAndWaitsForIt() = downloaderTest {
        val source = source()
        changeMidChapter(source, DownloadWait.SourceUnavailable) { db.write { it.remote.setSourceEnabled(source, false) } }
    }

    @Test
    fun anotherExtensionMidChapterKeepsNothingAfterwardsAndWaitsForTheSource() = downloaderTest {
        val source = source()
        changeMidChapter(source, DownloadWait.SourceUnavailable) { db.write { it.approveExtension(versionCode = 2) } }
    }

    @Test
    fun removingASiteMidChapterKeepsNothingAfterwardsAndWaitsForTheSource() = downloaderTest {
        val source = website()
        changeMidChapter(source, DownloadWait.SourceUnavailable) { gateway.removeSite(source, site) }
    }

    /**
     * Lands [change] once page 1 was read completely, its digest established and its file moved into place, before it
     * is committed: the commit is refused and the moved file deleted.
     */
    private suspend fun Fixture.refuseKeep(expected: ChapterDownloadResult, change: suspend Fixture.(ChapterId) -> Unit) {
        val chapter = chapter(source())
        files.afterMove = { path -> if (path.name == "1") runBlocking { change(chapter) } }

        assertEquals(expected, downloader.download(chapter))

        assertEquals(listOf(0), db.read { reader -> reader.offline.all().flatMap { copy -> copy.pages.map { it.ordinal } } })
        assertEquals(listOf("0"), names())
        assertEquals(listOf(0, 1), requested)
        assertEquals(emptyList(), waits)
    }

    @Test
    fun aKeepAfterThePermissionEndedIsRefusedAndItsFileDeleted() = downloaderTest {
        refuseKeep(ChapterDownloadResult.Waiting(DownloadWait.SourceUnavailable)) { chapter ->
            val source = assertNotNull(gateway.group(chapter))
            db.write { it.remote.setSourceEnabled(source, false) }
            db.write { it.remote.setSourceEnabled(source, true) }
        }
    }

    @Test
    fun aKeepAfterTheAccountChangedIsRefusedAndItsFileDeleted() = downloaderTest {
        refuseKeep(ChapterDownloadResult.Waiting(DownloadWait.AccountChanged)) { chapter -> gateway.changeSecret(assertNotNull(gateway.group(chapter)), "another") }
    }

    @Test
    fun aKeepAfterTheDownloadWasMarkedForDeletionIsRefusedAndItsFileDeleted() = downloaderTest {
        refuseKeep(ChapterDownloadResult.Released) { db.write { it.offline.markReleasing(it.offline.all().single().copy.id) } }
    }

    @Test
    fun aKeepAfterTheChapterGotOtherPagesIsRefusedAndItsFileDeleted() = downloaderTest {
        refuseKeep(ChapterDownloadResult.Superseded) { chapter -> gateway.open(chapter, replacing = revision(chapter).id).close() }
    }

    @Test
    fun theSourceThePersonUsesEndsADownloadBetweenItsListingAndAnImageWithoutSpendingATry() = downloaderTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        val asked = CompletableDeferred<Unit>()
        respond = { page, _ ->
            if (page.index == 0) {
                asked.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            StreamingFakeSources.whole(images[page.index])
        }
        val download = scope.async { downloader.download(chapter) }
        asked.await()

        gateway.titles(two, SourceQuery.Popular, 1)

        assertEquals(ChapterDownloadResult.Preempted, download.await())
        assertEquals(1, listings.get())
        assertEquals(listOf(0), requested)
        assertEquals(emptyList(), waits)
        assertEquals(emptyList(), names())
        assertNull(digest(chapter, 0))
    }

    @Test
    fun theSourceThePersonUsesEndsADownloadWhoseBodyStallsAndItsPartialFileIsDeleted() = downloaderTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        val body = stalled(0)
        respond = { page, _ -> if (page.index == 0) body.image(images[0].size.toLong()) else StreamingFakeSources.whole(images[page.index]) }
        val download = scope.async { downloader.download(chapter) }
        body.stalled.await()
        assertEquals(1, names().count { it.endsWith(PartialFileSink.PARTIAL) })

        gateway.titles(two, SourceQuery.Popular, 1)

        assertEquals(ChapterDownloadResult.Preempted, download.await())
        assertEquals(listOf(0), requested)
        assertEquals(emptyList(), waits)
        assertEquals(emptyList(), names())
        assertNull(digest(chapter, 0))
    }

    @Test
    fun aCancelledDownloadKeepsThePagesKeptSoFarAndDeletesThePartialFile() = downloaderTest {
        val chapter = chapter(source())
        val body = stalled(1)
        respond = { page, _ -> if (page.index == 1) body.image(images[1].size.toLong()) else StreamingFakeSources.whole(images[page.index]) }
        val download = scope.async { downloader.download(chapter) }
        body.stalled.await()
        assertEquals(1, names().count { it.endsWith(PartialFileSink.PARTIAL) })

        download.cancelAndJoin()

        assertTrue(download.isCancelled)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
        assertNull(digest(chapter, 1))
        assertEquals(emptyList(), waits)
    }

    @Test
    fun aDeviceThatFillsUpMidPageEndsTheDownloadAsFullAndLeavesNoPartialFile() = downloaderTest {
        val chapter = chapter(source())
        files.failWriteAfter = 10
        files.freeAfterFailure = 0

        assertEquals(ChapterDownloadResult.StorageFull, downloader.download(chapter))

        assertEquals(listOf(0), requested)
        assertEquals(emptyList(), waits)
        assertEquals(emptyList(), names())
        assertEquals(emptyList(), kept(chapter))
    }

    @Test
    fun aPageThatFailsTwiceIsKeptOnItsThirdTryAfterTheInjectedWaits() = downloaderTest {
        val chapter = chapter(source())
        val failures = AtomicInteger()
        respond = { page, _ ->
            if (page.index == 1 && failures.getAndIncrement() < 2) throw SourceFailure(SourceProblem.ServerFailed)
            StreamingFakeSources.whole(images[page.index])
        }

        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))

        assertEquals(listOf(0, 1, 1, 1, 2), requested)
        assertEquals(listOf(2.seconds, 4.seconds), waits)
        assertEquals(listOf("0", "1", "2"), names())
    }

    @Test
    fun aPageThatFailsEveryTryEndsTheDownloadAndAResumedOneStartsAtTheFirstMissingPage() = downloaderTest {
        val chapter = chapter(source())
        var failing = true
        respond = { page, _ ->
            if (page.index == 1 && failing) throw SourceFailure(SourceProblem.ServerFailed)
            StreamingFakeSources.whole(images[page.index])
        }

        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Source(SourceProblem.ServerFailed)), downloader.download(chapter))
        assertEquals(listOf(0, 1, 1, 1), requested)
        assertEquals(listOf(2.seconds, 4.seconds), waits)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())

        failing = false
        requested.clear()
        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))
        assertEquals(listOf(1, 2), requested)
        assertEquals(listOf(0, 1, 2), kept(chapter))
        assertEquals(1, db.read { it.offline.all() }.size)
    }

    @Test
    fun aSourceThatNeedsSigningInWaitsWithoutSpendingATry() = downloaderTest {
        val source = source()
        val chapter = chapter(source)
        sessions.end { true }
        secrets.kept.remove(source)

        assertEquals(ChapterDownloadResult.Waiting(DownloadWait.SignInNeeded), downloader.download(chapter))

        assertEquals(emptyList(), requested)
        assertEquals(emptyList(), waits)
        assertEquals(emptyList(), names())
    }

    @Test
    fun aDownloadWhoseChapterGotOtherPagesMidReadEndsAsSupersededWithoutTryingAgain() = downloaderTest {
        val chapter = chapter(source())
        val body = stalled(1)
        respond = { page, listing -> if (listing == 1 && page.index == 1) body.image(images[1].size.toLong()) else StreamingFakeSources.whole(images[page.index]) }
        val download = scope.async { downloader.download(chapter) }
        body.stalled.await()
        val before = revision(chapter).id
        gateway.open(chapter, replacing = before).close()
        requested.clear()

        body.release()

        assertEquals(ChapterDownloadResult.Superseded, download.await())
        assertEquals(emptyList(), requested)
        assertEquals(emptyList(), waits)
        assertEquals(listOf("0"), names())
        assertNull(db.read { it.manifestRevisions(chapter).first { revision -> revision.id == before }.pages[1].contentSha256 })
    }

    /** Sends page 1 as [image], one byte longer than [limits] allow of a page or a read, and checks nothing of it is kept. */
    private fun tooLarge(
        limits: ChapterIndexLimits = ChapterIndexLimits(maxEntryBytes = images.maxOf { it.size }),
        image: (ByteArray) -> RemotePageImage,
    ) = downloaderTest(limits) {
        val chapter = chapter(source())
        val large = images[1] + ByteArray(images.maxOf { it.size } + 1 - images[1].size)
        respond = { page, _ -> if (page.index == 1) image(large) else StreamingFakeSources.whole(images[page.index]) }

        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Source(SourceProblem.TooLarge)), downloader.download(chapter))

        assertEquals(listOf(0, 1), requested)
        assertEquals(emptyList(), waits)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
        assertNull(digest(chapter, 1))
    }

    @Test
    fun aPageDeclaredLargerThanAPageMayBeFailsOnItsFirstTry() = tooLarge { bytes -> RemotePageImage(ByteArrayInputStream(bytes), bytes.size.toLong()) }

    @Test
    fun aPageOfUnknownLengthThatGrowsLargerThanAPageMayBeFailsOnItsFirstTry() = tooLarge { bytes -> RemotePageImage(ByteArrayInputStream(bytes), null) }

    @Test
    fun aPageLargerThanAReadMayBeFailsOnItsFirstTry() = tooLarge(ChapterIndexLimits(maxTotalBytes = images.maxOf { it.size }.toLong())) { bytes ->
        RemotePageImage(ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    @Test
    fun anImageWithMorePixelsThanAPageMayHaveFailsOnItsFirstTry() = downloaderTest(ChapterIndexLimits(maxImagePixels = 1_200)) {
        val chapter = chapter(source())

        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Damaged(PageFailure.ImageTooLarge)), downloader.download(chapter))

        assertEquals(listOf(0, 1, 2), requested)
        assertEquals(1, listings.get())
        assertEquals(emptyList(), waits)
        assertEquals(listOf(0, 1), kept(chapter))
        assertEquals(listOf("0", "1"), names())
        assertNull(digest(chapter, 2))
    }

    @Test
    fun aBodyTheBrokerEndsAsTooLargeFailsOnItsFirstTry() = downloaderTest {
        val chapter = chapter(source())
        respond = { page, _ ->
            if (page.index == 1) RemotePageImage(TooLargeBody(images[1].copyOf(images[1].size / 2)), null) else StreamingFakeSources.whole(images[page.index])
        }

        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Source(SourceProblem.TooLarge)), downloader.download(chapter))

        assertEquals(listOf(0, 1), requested)
        assertEquals(emptyList(), waits)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
        assertNull(digest(chapter, 1))
    }

    /** Gives [head], then fails as the broker does once a body grew larger than it allows. */
    private class TooLargeBody(head: ByteArray) : InputStream() {
        private val head = ByteArrayInputStream(head)

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            head.read(buffer, offset, length).takeIf { it > 0 } ?: throw SourceFailure(SourceProblem.TooLarge)
    }

    @Test
    fun aChapterUnlistedWhileAPageStreamsIsAskedForNothingMore() = downloaderTest {
        val (edition, chapter) = chapterOfEdition(source())
        val body = stalled(0)
        respond = { page, _ -> if (page.index == 0) body.image(images[0].size.toLong()) else StreamingFakeSources.whole(images[page.index]) }
        val download = scope.async { downloader.download(chapter) }
        body.stalled.await()
        unlist(edition)
        val listed = listings.get()

        body.release()

        assertEquals(ChapterDownloadResult.NotListed, download.await())
        assertEquals(listed, listings.get())
        assertEquals(listOf(0), requested)
        assertEquals(emptyList(), waits)
        // The page that was streaming finished and was kept.
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
    }

    @Test
    fun aChapterUnlistedWhileADownloadWaitsToTryAgainIsAskedForNothingMore() = downloaderTest {
        val (edition, chapter) = chapterOfEdition(source())
        respond = { page, _ -> if (page.index == 1) throw SourceFailure(SourceProblem.ServerFailed) else StreamingFakeSources.whole(images[page.index]) }
        var listed = -1
        onWait = {
            onWait = {}
            unlist(edition)
            listed = listings.get()
        }

        assertEquals(ChapterDownloadResult.NotListed, downloader.download(chapter))

        assertEquals(listed, listings.get())
        assertEquals(listOf(0, 1), requested)
        assertEquals(listOf(2.seconds), waits)
        assertEquals(listOf(0), kept(chapter))
    }

    @Test
    fun aChapterNoLongerListedIsNotDownloadedAndItsSourceIsNotAsked() = downloaderTest {
        val (edition, chapter) = chapterOfEdition(source())
        unlist(edition)
        val listed = listings.get()

        assertEquals(ChapterDownloadResult.NotListed, downloader.download(chapter))

        assertEquals(listed, listings.get())
        assertEquals(emptyList(), requested)
        assertEquals(emptyList(), names())
        assertEquals(emptyList(), db.read { it.offline.all() })
    }

    @Test
    fun aPartlyDownloadedChapterNoLongerListedIsNotResumedAndItsSourceIsNotAsked() = downloaderTest {
        val (edition, chapter) = chapterOfEdition(source())
        var failing = true
        respond = { page, _ ->
            if (page.index == 1 && failing) throw SourceFailure(SourceProblem.ServerFailed)
            StreamingFakeSources.whole(images[page.index])
        }
        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Source(SourceProblem.ServerFailed)), downloader.download(chapter))
        failing = false
        unlist(edition)
        requested.clear()
        val listed = listings.get()

        assertEquals(ChapterDownloadResult.NotListed, downloader.download(chapter))

        assertEquals(listed, listings.get())
        assertEquals(emptyList(), requested)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
    }

    @Test
    fun aListingThatFailsOnceIsTriedAgain() = downloaderTest {
        val chapter = chapter(source())
        val listed = server.pages
        server.pages = { if (listings.get() == 0) { listings.incrementAndGet(); throw SourceFailure(SourceProblem.ServerFailed) } else listed(it) }

        assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))

        assertEquals(2, listings.get())
        assertEquals(listOf(2.seconds), waits)
        assertEquals(listOf(0, 1, 2), requested)
        assertEquals(listOf("0", "1", "2"), names())
    }

    @Test
    fun unsupportedStartupWaitsForTheSourceWithoutRetrying() = downloaderTest {
        val chapter = chapter(source())
        sessions.end { true }
        val starts = AtomicInteger()
        runner.starting = {
            starts.incrementAndGet()
            throw SourceFailure(SourceProblem.Unsupported, "untrusted host detail")
        }
        assertEquals(ChapterDownloadResult.Waiting(DownloadWait.SourceUnavailable), downloader.download(chapter))
        assertEquals(1, starts.get())
        assertEquals(emptyList(), waits)
    }

    @Test
    fun aDeviceThatRefusesToStartTheSourceWaitsForItWithoutRetrying() = downloaderTest {
        val chapter = chapter(source())
        sessions.end { true }
        val starts = AtomicInteger()
        runner.starting = {
            starts.incrementAndGet()
            throw SourceFailure(SourceProblem.PermissionDenied)
        }
        assertEquals(ChapterDownloadResult.Waiting(DownloadWait.SourceUnavailable), downloader.download(chapter))
        assertEquals(1, starts.get())
        assertEquals(emptyList(), waits)
    }

    @Test
    fun anOperationTheSourceDoesNotSupportFailsTheDownloadWithoutWaitingForTheSource() = downloaderTest {
        val chapter = chapter(source())
        server.pages = { throw SourceFailure(SourceProblem.Unsupported, "untrusted detail") }

        assertEquals(ChapterDownloadResult.Failed(ChapterDownloadFault.Source(SourceProblem.Unsupported)), downloader.download(chapter))
        assertEquals(emptyList(), names())
    }

    @Test
    fun aSourceThatAsksForASiteNotAllowedOrCannotRunWaitsWithoutSpendingATry() {
        for ((problem, reason) in listOf(SourceProblem.OriginNotApproved to DownloadWait.SiteNotApproved, SourceProblem.RuntimeUnsupported to DownloadWait.RuntimeUnsupported)) {
            downloaderTest {
                val chapter = chapter(source())
                respond = { page, _ -> if (page.index == 1) throw SourceFailure(problem) else StreamingFakeSources.whole(images[page.index]) }

                assertEquals(ChapterDownloadResult.Waiting(reason), downloader.download(chapter))

                assertEquals(listOf(0, 1), requested)
                assertEquals(emptyList(), waits)
                assertEquals(listOf(0), kept(chapter))
                assertEquals(listOf("0"), names())
            }
        }
    }

    @Test
    fun aDeviceThatGivesBackOtherBytesEndsTheDownloadAsUnavailable() = downloaderTest {
        val chapter = chapter(source())
        files.corrupt = true

        assertEquals(ChapterDownloadResult.StorageUnavailable, downloader.download(chapter))

        assertEquals(listOf(0), requested)
        assertEquals(emptyList(), waits)
        assertEquals(emptyList(), names())
        assertEquals(emptyList(), kept(chapter))
    }

    @Test
    fun anOpeningRefusesToKeepAPageInAnotherChaptersCopy() = downloaderTest {
        val source = source()
        val (one, two) = listOf(chapter(source), chapter(source, "/b/2"))
        gateway.open(two).close()
        val other = db.write { it.offline.begin(two, it.manifestRevisions(two).last().id, Instant.fromEpochSeconds(7)) }

        gateway.openForDownload(one).use { opening ->
            val page = revision(one).pages[0]
            opening.read(page, ByteArraySink())
            val read = PageToKeep(page.id, 0, assertNotNull(digest(one, 0)))
            val refused = assertFailsWith<OfflineCopyStaleException> { opening.keep(other.id, read, images[0].size.toLong(), Instant.fromEpochSeconds(8)) }
            assertEquals("The download is not of these pages.", refused.message)
        }

        assertEquals(emptyList(), db.read { it.offline.all() }.flatMap { it.pages })
    }

    private companion object {
        const val HEADROOM = 100L
        const val SITE_PACKAGE = "app.example.site"
    }
}
