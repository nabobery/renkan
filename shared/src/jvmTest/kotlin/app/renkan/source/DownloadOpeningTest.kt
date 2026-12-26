package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.library.index.ByteArraySink
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.PageReadException
import app.renkan.library.index.PageSink
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.TestImages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceTicket
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.sourceIds
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Opens chapters for downloads through the real library database and session sharing. */
class DownloadOpeningTest {
    private val title = ListedTitle("/series/1", "Seed")
    private val images = listOf(TestImages.png(30, 40), TestImages.png(40, 30), TestImages.png(50, 50))

    private inner class Fixture(val db: LibraryDatabase, val scope: CoroutineScope) {
        /** Counts the listings of a chapter's pages, which number each address. */
        val listings = AtomicInteger()
        val requests = AtomicInteger()
        val server = ScriptedServer().apply {
            titles = { _, _ -> ListedTitles(listOf(title), hasMore = false) }
            chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "1", 1f))) }
            pages = {
                val listing = listings.incrementAndGet()
                List(images.size) { SourcePage(it, "https://library.example/p$it?listing=$listing", null) }
            }
        }

        /** The response to the request of a page from the listing it was in. */
        @Volatile var respond: suspend (SourcePage, listing: Int) -> RemotePageImage = { page, _ -> StreamingFakeSources.whole(images[page.index]) }

        init {
            server.response = { page ->
                requests.incrementAndGet()
                respond(page, page.url.substringAfter("listing=").toInt())
            }
        }

        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        val sessions = SourceSessions(runner, scope)
        /** Runs each time before the gateway gets the library. */
        @Volatile var turning: suspend () -> Unit = {}
        val gateway = SourceGateway({ turning(); db }, sessions, { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)

        suspend fun source(id: Int = 0): SourceInstanceId = db.addSource(sourceIds[id]).also { secrets.kept[it] = "key-$id" }

        suspend fun chapter(source: SourceInstanceId): ChapterId = gateway.keepForReading(gateway.chapters(source, title), "/b/1")

        suspend fun revision(chapter: ChapterId): ManifestRevision = db.read { it.manifestRevisions(chapter).last() }

        suspend fun DownloadOpening.bytes(chapter: ChapterId, index: Int, sink: ByteArraySink = ByteArraySink()): ByteArray =
            sink.also { read(revision(chapter).pages[index], it) }.bytes()

        suspend fun digest(chapter: ChapterId, index: Int): String? = revision(chapter).pages[index].contentSha256
    }

    private fun openingTest(body: suspend Fixture.() -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                withTimeout(60_000) { Fixture(db, scope).body() }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun chapterWithoutPagesIsListedOnceAndItsPagesAreEstablished() = openingTest {
        val source = source()
        val chapter = chapter(source)
        val opening = gateway.openForDownload(chapter)
        assertEquals(revision(chapter).id, opening.revision)
        images.forEachIndexed { index, image -> assertContentEquals(image, opening.bytes(chapter, index)) }
        assertEquals(1, listings.get())
        assertTrue(revision(chapter).pages.all { it.contentSha256 != null })
        assertEquals(source, gateway.group(chapter))
    }

    @Test
    fun expiredAddressThatAnswersWithAWebPageIsListedAgainForTheNextRead() = openingTest {
        val chapter = chapter(source())
        respond = { page, listing -> if (listing == 1) StreamingFakeSources.expired() else StreamingFakeSources.whole(images[page.index]) }
        val opening = gateway.openForDownload(chapter)

        assertEquals(PageFailure.UnsupportedFormat, assertFailsWith<PageReadException> { opening.bytes(chapter, 0) }.failure)
        assertNull(digest(chapter, 0))
        assertContentEquals(images[0], opening.bytes(chapter, 0))
        assertContentEquals(images[1], opening.bytes(chapter, 1))
        assertEquals(2, listings.get())
        assertEquals(3, requests.get())
    }

    @Test
    fun anotherAccountEndsTheOpeningAndNothingIsEstablishedAfter() = openingTest {
        val source = source()
        val chapter = chapter(source)
        val opening = gateway.openForDownload(chapter)
        assertContentEquals(images[0], opening.bytes(chapter, 0))

        // The key changes while the image arrives.
        val bytes = ByteArraySink()
        val changing = object : PageSink by bytes {
            override fun begin(declaredBytes: Long?) {
                bytes.begin(declaredBytes)
                runBlocking { gateway.changeSecret(source, "another") }
            }
        }
        assertFailsWith<AccountChangedException> { opening.read(revision(chapter).pages[1], changing) }
        assertNull(digest(chapter, 1))
        val asked = requests.get()
        val listed = listings.get()

        // It stays ended, and asks the source for nothing more.
        assertFailsWith<AccountChangedException> { opening.bytes(chapter, 2) }
        assertNull(digest(chapter, 2))
        assertEquals(asked to listed, requests.get() to listings.get())
        // Another opening reads as the new account.
        assertContentEquals(images[2], gateway.openForDownload(chapter).bytes(chapter, 2))
        assertEquals("another", runner.started.last().start.access.secret)
    }

    @Test
    fun openingKeepsThePermissionItBeganWithAlsoWhenThePagesWereKnown() = openingTest {
        val source = source()
        val chapter = chapter(source)
        gateway.open(chapter).close()
        val listed = listings.get()
        val opening = gateway.openForDownload(chapter)
        db.write { it.remote.setSourceEnabled(source, false) }
        db.write { it.remote.setSourceEnabled(source, true) }

        assertEquals(SourceProblem.Unavailable, assertFailsWith<SourceFailure> { opening.bytes(chapter, 0) }.problem)
        assertEquals(listed, listings.get())
        assertNull(digest(chapter, 0))
    }

    @Test
    fun readingFromAnotherSourceEndsADownloadWhoseBodyStalls() = openingTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        val body = ScriptedBody(images[0].copyOf(images[0].size / 2), tail = images[0].copyOfRange(images[0].size / 2, images[0].size))
        respond = { _, _ -> body.image(images[0].size.toLong()) }
        val opening = gateway.openForDownload(chapter)
        val download = scope.async { runCatching { opening.bytes(chapter, 0) } }
        withTimeout(10_000) { body.stalled.await() }

        withTimeout(10_000) { gateway.titles(two, SourceQuery.Popular, 1) }

        assertIs<SourcePreemptedException>(withTimeout(10_000) { download.await() }.exceptionOrNull())
        assertTrue(body.closed.isCompleted)
        assertNull(digest(chapter, 0))
        assertEquals(1, requests.get())
    }

    @Test
    fun downloadBetweenItsListingAndAnImageWaitsForTheSourceThePersonUsesAndSpendsNothing() = openingTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        val opening = gateway.openForDownload(chapter)
        assertEquals(1, listings.get())

        gateway.titles(two, SourceQuery.Popular, 1)
        val download = scope.async { runCatching { opening.bytes(chapter, 0) } }
        delay(100)
        assertFalse(download.isCompleted, "The download took the source the person was using.")
        assertEquals(0, requests.get())

        sessions.end { (it as SourceTicket).sourceId == two }

        assertContentEquals(images[0], withTimeout(10_000) { download.await() }.getOrThrow())
        assertEquals(1, requests.get())
        assertEquals(1, listings.get())
        assertNotNull(digest(chapter, 0))
    }

    @Test
    fun readerAndDownloadReadingOnePageAtOnceEstablishOneDigest() = openingTest {
        val chapter = chapter(source())
        val reader = gateway.open(chapter)
        val download = gateway.openForDownload(chapter)
        val bodies = List(2) { ScriptedBody(images[0].copyOf(images[0].size / 2), tail = images[0].copyOfRange(images[0].size / 2, images[0].size)) }
        val next = AtomicInteger()
        respond = { _, _ -> bodies[next.getAndIncrement()].image(images[0].size.toLong()) }
        val page = revision(chapter).pages[0]

        val reading = scope.async { ByteArraySink().also { reader.read(page, it) }.bytes() }
        val downloading = scope.async { ByteArraySink().also { download.read(page, it) }.bytes() }
        withTimeout(10_000) { bodies.forEach { it.stalled.await() } }
        bodies.forEach { it.release() }

        assertContentEquals(images[0], withTimeout(10_000) { reading.await() })
        assertContentEquals(images[0], withTimeout(10_000) { downloading.await() })
        val digest = assertNotNull(digest(chapter, 0))
        assertEquals(listOf(digest, null, null), revision(chapter).pages.map { it.contentSha256 })
        // The reader's opening listed the pages, and the download listed them for its own first read.
        assertEquals(2 to 2, listings.get() to requests.get())
        assertEquals(1, runner.started.size)
    }

    @Test
    fun changesThatMayLetAWaitingDownloadGoOnAreCounted() = openingTest {
        val source = source()
        gateway.titles(source, SourceQuery.Popular, 1)
        val counted = mutableListOf(gateway.sourceChanges.value)
        gateway.changeSecret(source, "another")
        counted += gateway.sourceChanges.value
        gateway.endWhatIsNotPermitted()
        counted += gateway.sourceChanges.value
        assertEquals(counted.sorted().distinct(), counted, "Every change counts once more.")
    }

    @Test
    fun downloadThatWaitedForAnotherSourceAsksNothingOnceTheAccountChanged() = openingTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        val opening = gateway.openForDownload(chapter)
        gateway.titles(two, SourceQuery.Popular, 1)
        val started = runner.started.size
        // The read's first look at the library, once it took its account and before it waits for the source.
        val waiting = CompletableDeferred<Unit>()
        turning = { waiting.complete(Unit) }
        val download = scope.async { runCatching { opening.bytes(chapter, 0) } }
        withTimeout(10_000) { waiting.await() }

        gateway.changeSecret(one, "another")
        sessions.end { (it as SourceTicket).sourceId == two }

        assertIs<AccountChangedException>(withTimeout(10_000) { download.await() }.exceptionOrNull())
        assertEquals(0 to 1, requests.get() to listings.get())
        assertNull(digest(chapter, 0))
        assertEquals(started, runner.started.size)
    }

    @Test
    fun openingThatWaitedForAnotherSourceListsNothingOnceTheAccountChanged() = openingTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        gateway.titles(two, SourceQuery.Popular, 1)
        val started = runner.started.size
        // The opening's second look at the library, once it took its account and before it waits for the source.
        val looks = AtomicInteger()
        val waiting = CompletableDeferred<Unit>()
        turning = { if (looks.incrementAndGet() == 2) waiting.complete(Unit) }
        val opening = scope.async { runCatching { gateway.openForDownload(chapter) } }
        withTimeout(10_000) { waiting.await() }

        gateway.changeSecret(one, "another")
        sessions.end { (it as SourceTicket).sourceId == two }

        assertIs<AccountChangedException>(withTimeout(10_000) { opening.await() }.exceptionOrNull())
        assertEquals(0, listings.get())
        assertNull(db.read { it.manifestRevisions(chapter).lastOrNull() })
        assertEquals(started, runner.started.size)
    }

    @Test
    fun accountThatChangesWhileAnOpeningOfKnownPagesLooksUpThePermissionEndsTheOpening() = openingTest {
        val source = source()
        val chapter = chapter(source)
        gateway.openForDownload(chapter).close()
        sessions.end { true }
        val started = runner.started.size
        // The opening's second look at the library, once it took its account.
        val looks = AtomicInteger()
        val looking = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        turning = {
            if (looks.incrementAndGet() == 2) {
                looking.complete(Unit)
                released.await()
            }
        }
        val opening = scope.async { runCatching { gateway.openForDownload(chapter) } }
        withTimeout(10_000) { looking.await() }

        gateway.changeSecret(source, "another")
        released.complete(Unit)

        assertIs<AccountChangedException>(withTimeout(10_000) { opening.await() }.exceptionOrNull())
        assertEquals(started, runner.started.size)
        assertEquals(1, listings.get())
    }

    @Test
    fun accountThatChangesWhileAnOpeningChecksItsChapterIsListedEndsItBeforeItsNextRequest() = openingTest {
        val source = source()
        val chapter = chapter(source)
        val opening = gateway.openForDownload(chapter)
        assertContentEquals(images[0], opening.bytes(chapter, 0))
        val asked = requests.get()
        val requested = CompletableDeferred<Unit>()
        respond = { page, _ ->
            requested.complete(Unit)
            StreamingFakeSources.whole(images[page.index])
        }
        val writing = CompletableDeferred<Unit>()
        val written = CompletableDeferred<Unit>()
        secrets.keeping = {
            if (writing.complete(Unit)) written.await()
        }
        // The read of the next page looks at the library for its lease, then to see that its chapter is still listed.
        val looks = AtomicInteger()
        val admitting = CompletableDeferred<Unit>()
        turning = {
            if (looks.incrementAndGet() == 2) {
                scope.launch { gateway.changeSecret(source, "another") }
                withTimeout(10_000) { writing.await() }
                admitting.complete(Unit)
            }
        }
        val read = scope.async { runCatching { opening.bytes(chapter, 1) } }
        withTimeout(10_000) { admitting.await() }

        // Nothing is asked of the source while the account changes.
        assertNull(withTimeoutOrNull(1_000) { requested.await() })
        written.complete(Unit)

        assertIs<AccountChangedException>(withTimeout(10_000) { read.await() }.exceptionOrNull())
        assertEquals(asked, requests.get())
        opening.close()
    }

    @Test
    fun accountThatChangesWhileTheFirstListingArrivesEndsTheOpeningWithNothingStored() = openingTest {
        val source = source()
        val chapter = chapter(source)
        val listing = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val listed = server.pages
        server.pages = { listing.complete(Unit); released.await(); listed(it) }
        val opening = scope.async { runCatching { gateway.openForDownload(chapter) } }
        withTimeout(10_000) { listing.await() }

        gateway.changeSecret(source, "another")
        released.complete(Unit)

        assertIs<AccountChangedException>(withTimeout(10_000) { opening.await() }.exceptionOrNull())
        assertNull(db.read { it.manifestRevisions(chapter).lastOrNull() })
    }

    @Test
    fun firstListingThatArrivesOnceTheChapterWasListedTwiceMeanwhileIsRefused() = openingTest {
        val chapter = chapter(source())
        val listing = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val listed = server.pages
        server.pages = { asked ->
            if (calls.getAndIncrement() == 0) {
                listing.complete(Unit)
                released.await()
            }
            listed(asked)
        }
        // The pages the download was listed with show what the chapter had before it was replaced.
        respond = { page, number -> StreamingFakeSources.whole(images[if (number == 3) 2 else page.index]) }
        val download = scope.async { runCatching { gateway.openForDownload(chapter) } }
        withTimeout(10_000) { listing.await() }

        gateway.open(chapter).close()
        val replaced = revision(chapter)
        val reading = gateway.open(chapter, replacing = replaced.id)
        released.complete(Unit)

        assertIs<ChapterChangedException>(withTimeout(10_000) { download.await() }.exceptionOrNull())
        assertEquals(2, db.read { it.manifestRevisions(chapter) }.size)
        val page = revision(chapter).pages[0]
        assertContentEquals(images[0], ByteArraySink().also { reading.read(page, it) }.bytes())
        assertNotNull(digest(chapter, 0))
        reading.close()
    }

    @Test
    fun accountThatChangesBetweenListingAgainAndTheImageEndsTheReadBeforeTheImageIsAskedFor() = openingTest {
        val source = source()
        val chapter = chapter(source)
        respond = { page, listing -> if (listing == 1) StreamingFakeSources.expired() else StreamingFakeSources.whole(images[page.index]) }
        val opening = gateway.openForDownload(chapter)
        assertFailsWith<PageReadException> { opening.bytes(chapter, 0) }
        val listed = server.pages
        val listedAgain = AtomicBoolean()
        server.pages = { listed(it).also { listedAgain.set(true) } }
        val changing = AtomicBoolean()
        val changed = CompletableDeferred<Unit>()
        // The change runs on its own, so its own look at the library is not held here, and a lock it waits for fails the test.
        turning = {
            if (listedAgain.get() && changing.compareAndSet(false, true)) {
                withTimeout(10_000) { scope.launch { gateway.changeSecret(source, "another") }.join() }
                changed.complete(Unit)
            }
        }

        assertFailsWith<AccountChangedException> { withTimeout(20_000) { opening.bytes(chapter, 0) } }
        assertTrue(changed.isCompleted)
        assertEquals(2 to 1, listings.get() to requests.get())
        assertNull(digest(chapter, 0))
    }

    @Test
    fun readerAndDownloadOpeningAChapterWithoutPagesAtOnceShareOneRevisionWhicheverStoresFirst() {
        for (readerFirst in listOf(true, false)) for (sameCount in listOf(true, false)) openingTest {
            val chapter = chapter(source())
            val arrived = List(2) { CompletableDeferred<Unit>() }
            val released = List(2) { CompletableDeferred<Unit>() }
            val calls = AtomicInteger()
            val listed = server.pages
            server.pages = { asked ->
                val call = calls.getAndIncrement()
                arrived[call].complete(Unit)
                released[call].await()
                // The one stored second may list another number of pages.
                listed(asked).let { if (!sameCount && call == (if (readerFirst) 1 else 0)) it.take(2) else it }
            }
            val reader = scope.async { runCatching { gateway.open(chapter) } }
            withTimeout(10_000) { arrived[0].await() }
            val download = scope.async { runCatching { gateway.openForDownload(chapter) } }
            withTimeout(10_000) { arrived[1].await() }
            val (first, second) = if (readerFirst) reader to download else download to reader

            released[if (readerFirst) 0 else 1].complete(Unit)
            val opened = withTimeout(10_000) { first.await() }.getOrThrow()
            released[if (readerFirst) 1 else 0].complete(Unit)
            val later = withTimeout(10_000) { second.await() }

            assertEquals(1, db.read { it.manifestRevisions(chapter) }.size)
            if (!sameCount) {
                assertIs<ChapterChangedException>(later.exceptionOrNull())
                return@openingTest
            }
            val page = revision(chapter).pages[0]
            for (pages in listOf(opened, later.getOrThrow())) {
                val bytes = ByteArraySink().also {
                    when (pages) {
                        is ChapterPages -> pages.read(page, it)
                        is DownloadOpening -> pages.read(page, it)
                    }
                }.bytes()
                assertContentEquals(images[0], bytes)
            }
        }
    }

    @Test
    fun failureOfOneReadIsNotTakenForTheEndOfAnotherThatTheForegroundEnded() = openingTest {
        val (one, two) = listOf(source(0), source(1))
        val chapter = chapter(one)
        val opening = gateway.openForDownload(chapter)
        val stale = revision(chapter).pages[1]
        assertContentEquals(images[1], opening.bytes(chapter, 1))
        val stalled = ScriptedBody(images[0].copyOf(images[0].size / 2), tail = images[0].copyOfRange(images[0].size / 2, images[0].size))
        val other = ScriptedBody(images[2])
        respond = { page, _ -> if (page.index == 0) stalled.image(images[0].size.toLong()) else other.image(images[2].size.toLong()) }
        val stalling = scope.async { runCatching { opening.bytes(chapter, 0) } }
        withTimeout(10_000) { stalled.stalled.await() }
        // The other read has its whole response and holds nothing of the source while its digest is
        // compared, and the person asks another source for something just then.
        val comparing = CompletableDeferred<Unit>()
        turning = { if (other.closed.isCompleted && comparing.complete(Unit)) gateway.titles(two, SourceQuery.Popular, 1) }
        val changed = scope.async { runCatching { opening.read(stale, ByteArraySink()) } }

        assertIs<SourcePreemptedException>(withTimeout(10_000) { stalling.await() }.exceptionOrNull())
        assertIs<ChapterChangedException>(withTimeout(10_000) { changed.await() }.exceptionOrNull())
        assertTrue(comparing.isCompleted)
    }
}
