package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ContainerProblem
import app.renkan.library.index.EncodedPngs
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.PageDigests
import app.renkan.library.index.PageReadException
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePageSource
import app.renkan.library.index.RemotePages
import app.renkan.library.index.TestImages
import app.renkan.library.index.TestWebps
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageReference
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Streams a source's images through [RemotePages] into the private page bytes a reading session decodes from. */
class RemotePagesTest {

    private val image = EncodedPngs.rgb(60, 90)
    private val other = EncodedPngs.rgb(60, 91)
    private val directory: Path = Files.createTempDirectory("renkan-remote-pages").toRealPath()
    private val staging = directory.resolve("pages")
    private val resources = ReaderResources(
        ReaderLimits(decoders = 2, inputBytes = 1L shl 20, pageInMemoryBytes = 1L shl 20, tileBytes = 8L shl 20),
        ArchiveStaging(staging, Long.MAX_VALUE),
    )
    private val page = PageReference(PageId("p0"), 0, "opaque-key", 0, null, null)

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    /** Keeps the first digest of each page, as the library will. */
    private class FirstDigests : PageDigests {
        val kept = ConcurrentHashMap<PageId, String>()

        override suspend fun establish(page: PageReference, sha256: String, image: CheckedImage): String = kept.putIfAbsent(page.id, sha256) ?: sha256
    }

    /** A response that counts the bytes read from it and whether it was closed. */
    private open class Response(private val content: InputStream) : InputStream() {
        constructor(bytes: ByteArray) : this(ByteArrayInputStream(bytes))

        @Volatile var bytesRead = 0L
        @Volatile var closed = false

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            content.read(buffer, offset, length).also { if (it > 0) bytesRead += it }

        override fun close() {
            closed = true
        }
    }

    /** Gives [first], then blocks like a stalled server until it is closed. */
    private class Stalling(first: ByteArray) : Response(first) {
        val stalled = CompletableDeferred<Unit>()
        private val released = CountDownLatch(1)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = super.read(buffer, offset, length)
            if (read >= 0) return read
            stalled.complete(Unit)
            check(released.await(10, TimeUnit.SECONDS)) { "The blocked read was never ended." }
            throw IOException("The response was closed.")
        }

        override fun close() {
            super.close()
            released.countDown()
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun stagedFiles(): Int = if (Files.isDirectory(staging)) Files.list(staging).use { it.count().toInt() } else 0

    private fun assertNothingKept() {
        assertEquals(0, resources.inputBytes.inUse, "Page bytes still reserved")
        assertEquals(0, stagedFiles(), "Page files left behind")
    }

    private fun remote(digests: PageDigests = FirstDigests(), limits: ChapterIndexLimits = ChapterIndexLimits(), source: RemotePageSource) =
        RemotePages(limits, source, digests)

    private fun VerifiedPage.content(): ByteArray = when (val kept = bytes) {
        is PageBytes.InMemory -> kept.bytes
        is PageBytes.InFile -> Files.readAllBytes(kept.path)
    }

    @Test
    fun responsesAreKeptPrivatelyAndTheirDigestsEstablished() = runBlocking {
        val turned = TestImages.jpegWith(30, 40, TestImages.exif(6))
        val png = CheckedImage(ImageFormat.Png, 60, 90, image.size.toLong(), 0)
        val jpeg = CheckedImage(ImageFormat.Jpeg, 30, 40, turned.size.toLong(), 0, PageOrientation.Rotate90)
        for ((bytes, expected) in listOf(image to png, turned to jpeg)) for (stated in listOf(bytes.size.toLong(), null)) {
            val digests = FirstDigests()
            val response = Response(bytes)

            val read = resources.readPage(remote(digests) { RemotePageImage(response, stated) }, page)

            assertEquals(expected, read.image)
            assertContentEquals(bytes, read.content())
            if (stated != null) assertIs<PageBytes.InMemory>(read.bytes) else assertIs<PageBytes.InFile>(read.bytes)
            assertEquals(mapOf(page.id to sha256(bytes)), digests.kept.toMap())
            assertTrue(response.closed)
            read.bytes.close()
            assertNothingKept()
        }
    }

    @Test
    fun webpResponsesAreEstablishedOnlyWhenWholeAndStill() = runBlocking {
        val turned = TestWebps.withExif(TestWebps.tiff(TestImages.exif(6)))
        for ((bytes, orientation) in listOf(TestWebps.lossy to PageOrientation.Normal, turned to PageOrientation.Rotate90)) {
            val digests = FirstDigests()
            val read = resources.readPage(remote(digests) { RemotePageImage(Response(bytes), null) }, page)
            assertEquals(listOf(ImageFormat.WebP, TestWebps.WIDTH, TestWebps.HEIGHT, orientation), read.image.run { listOf(format, width, height, this.orientation) })
            assertContentEquals(bytes, read.content())
            assertEquals(mapOf(page.id to sha256(bytes)), digests.kept.toMap())
            read.bytes.close()
        }
        val refused = listOf(
            TestWebps.lossy.copyOf(TestWebps.lossy.size - 1) to PageFailure.DamagedImage,
            TestWebps.riff(TestWebps.vp8x(TestWebps.ANIMATION), TestWebps.chunk("ANIM", ByteArray(6))) to PageFailure.UnsupportedFormat,
        )
        for ((bytes, expected) in refused) {
            val digests = FirstDigests()
            val failure = assertFailsWith<PageReadException> { resources.readPage(remote(digests) { RemotePageImage(Response(bytes), null) }, page) }
            assertEquals(expected, failure.failure)
            assertTrue(digests.kept.isEmpty())
            assertNothingKept()
        }
    }

    @Test
    fun responseAtTheSizeLimitIsReadAndOneByteMoreIsRefused() = runBlocking {
        for (stated in listOf(image.size.toLong(), null)) {
            val digests = FirstDigests()
            resources.readPage(remote(digests, ChapterIndexLimits(maxEntryBytes = image.size)) { RemotePageImage(Response(image), stated) }, page).bytes.close()
            assertEquals(1, digests.kept.size)

            val refusedDigests = FirstDigests()
            val response = Response(image + ByteArray(100_000))
            val pages = remote(refusedDigests, ChapterIndexLimits(maxEntryBytes = image.size - 1)) { RemotePageImage(response, stated) }
            val refused = assertFailsWith<ChapterContainerException> { resources.readPage(pages, page) }

            assertEquals(ContainerProblem.EntryTooLarge, refused.problem)
            assertEquals(if (stated != null) 0L else image.size.toLong(), response.bytesRead, "At most one byte past the limit is read")
            assertTrue(response.closed)
            assertTrue(refusedDigests.kept.isEmpty())
            assertNothingKept()
        }
    }

    @Test
    fun damagedResponseIsRefusedWithoutEstablishingADigestAndTheNextGoodOneIsRead() = runBlocking {
        val flipped = image.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val jpeg = TestImages.jpeg(30, 40)
        val shortRows = EncodedPngs.png(60, 90, EncodedPngs.zlib(EncodedPngs.rows(60, 89, 24)))
        val cases = listOf(
            Triple("shorter than stated", RemotePageImage(Response(image.copyOf(image.size - 1)), image.size.toLong()), PageFailure.UnreadableData),
            Triple("longer than stated", RemotePageImage(Response(image + 0), image.size.toLong()), PageFailure.UnreadableData),
            Triple("truncated PNG", RemotePageImage(Response(image.copyOf(image.size - 1))), PageFailure.DamagedImage),
            Triple("truncated JPEG", RemotePageImage(Response(jpeg.copyOf(jpeg.size - 1))), PageFailure.DamagedImage),
            Triple("corrupt chunk", RemotePageImage(Response(flipped), image.size.toLong()), PageFailure.DamagedImage),
            Triple("missing pixel row", RemotePageImage(Response(shortRows)), PageFailure.DamagedImage),
            Triple("sign-in page", RemotePageImage(Response("<html>Sign in</html>".encodeToByteArray())), PageFailure.UnsupportedFormat),
            Triple("empty", RemotePageImage(Response(ByteArray(0)), 0), PageFailure.UnsupportedFormat),
            Triple("too many pixels", RemotePageImage(Response(TestImages.png(65_535, 65_535))), PageFailure.ImageTooLarge),
            Triple("other bytes than stated", RemotePageImage(Response(image), image.size.toLong(), sha256(other)), PageFailure.ChecksumMismatch),
        )
        for ((case, damaged, failure) in cases) {
            val digests = FirstDigests()
            val responses = ArrayDeque(listOf(damaged, RemotePageImage(Response(image), image.size.toLong(), sha256(image).uppercase())))
            val pages = remote(digests) { responses.removeFirst() }

            val refused = assertFailsWith<PageReadException>(case) { resources.readPage(pages, page) }

            assertEquals(failure, refused.failure, case)
            assertTrue((damaged.bytes as Response).closed, case)
            assertTrue(digests.kept.isEmpty(), case)
            assertNothingKept()
            val read = resources.readPage(pages, page)
            assertContentEquals(image, read.content(), case)
            read.bytes.close()
        }
    }

    @Test
    fun contentChangedSinceTheFirstReadIsRefusedThroughNewPagesUntilItIsBack() = runBlocking {
        val digests = FirstDigests()
        resources.readPage(remote(digests) { RemotePageImage(Response(image)) }, page).bytes.close()

        val changed = remote(digests) { RemotePageImage(Response(other), other.size.toLong(), sha256(other)) }
        assertFailsWith<ChapterChangedException> { resources.readPage(changed, page) }
        assertNothingKept()
        val truncated = remote(digests) { RemotePageImage(Response(image.copyOf(image.size - 1))) }
        assertEquals(PageFailure.DamagedImage, assertFailsWith<PageReadException> { resources.readPage(truncated, page) }.failure)
        assertNothingKept()

        resources.readPage(remote(digests) { RemotePageImage(Response(image)) }, page).bytes.close()
        assertEquals(mapOf(page.id to sha256(image)), digests.kept.toMap())
    }

    @Test
    fun recordedDigestIsRequiredAndThePageIsStillCheckedWithTheLibrary() = runBlocking {
        val digests = FirstDigests()
        val recorded = page.copy(contentSha256 = sha256(image))

        assertFailsWith<ChapterChangedException> { resources.readPage(remote(digests) { RemotePageImage(Response(other)) }, recorded) }
        assertTrue(digests.kept.isEmpty())
        assertNothingKept()

        resources.readPage(remote(digests) { RemotePageImage(Response(image)) }, recorded).bytes.close()
        assertFailsWith<Refused> { resources.readPage(remote({ _, _, _ -> throw Refused() }) { RemotePageImage(Response(image)) }, recorded) }
        assertNothingKept()
    }

    private class Refused : IOException("The source refused the page.")

    @Test
    fun refusedRequestAndLostConnectionKeepTheirCauseAndTheNextReadRequestsThePageAnew() = runBlocking {
        val digests = FirstDigests()
        val requests = AtomicInteger()
        val lost = object : Response(image) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                if (bytesRead > 0) throw IOException("The connection was lost.") else super.read(buffer, offset, minOf(length, 100))
        }
        val pages = remote(digests) {
            when (requests.incrementAndGet()) {
                1 -> throw Refused()
                2 -> RemotePageImage(lost, image.size.toLong())
                else -> RemotePageImage(Response(image), image.size.toLong())
            }
        }

        assertFailsWith<Refused> { resources.readPage(pages, page) }
        assertEquals("The connection was lost.", assertFailsWith<IOException> { resources.readPage(pages, page) }.message)
        assertTrue(lost.closed)
        assertTrue(digests.kept.isEmpty())
        assertNothingKept()

        resources.readPage(pages, page).bytes.close()
        assertEquals(3, requests.get())
        assertNothingKept()
    }

    @Test
    fun cancellingOrClosingEndsAReadBlockedInTheResponse() = runBlocking {
        for (closing in listOf(false, true)) for (stated in listOf(image.size.toLong(), null)) {
            val digests = FirstDigests()
            val response = Stalling(image.copyOf(100))
            val pages = remote(digests) { RemotePageImage(response, stated) }
            val read = async(Dispatchers.Default) { runCatching { resources.readPage(pages, page) } }
            withTimeout(5_000) { response.stalled.await() }

            if (closing) pages.close() else read.cancel()
            withTimeout(5_000) { read.join() }

            if (closing) assertTrue(read.await().isFailure) else assertTrue(read.isCancelled)
            assertTrue(response.closed)
            assertTrue(digests.kept.isEmpty())
            assertNothingKept()
        }
    }

    @Test
    fun closingEndsARequestThatHasNotAnsweredAndLaterReadsRequestNothing() = runBlocking {
        val requests = AtomicInteger()
        val requested = CompletableDeferred<Unit>()
        val pages = remote {
            requests.incrementAndGet()
            requested.complete(Unit)
            awaitCancellation()
        }
        val read = async(Dispatchers.Default) { runCatching { resources.readPage(pages, page) } }
        withTimeout(5_000) { requested.await() }

        pages.close()

        assertTrue(withTimeout(5_000) { read.await() }.isFailure)
        // Repeated, since a request that starts before its read notices the pages are closed is a matter of timing.
        repeat(500) { assertTrue(runCatching { resources.readPage(pages, page) }.isFailure) }
        assertEquals(1, requests.get())
        assertNothingKept()
    }

    @Test
    fun responseThatArrivesAfterTheReadWasCancelledIsClosedUnread() = runBlocking {
        val digests = FirstDigests()
        val requested = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val response = Response(image)
        val pages = remote(digests) {
            requested.complete(Unit)
            withContext(NonCancellable) { answer.await() }
            RemotePageImage(response, image.size.toLong())
        }
        val read = async(Dispatchers.Default) { resources.readPage(pages, page) }
        try {
            withTimeout(5_000) { requested.await() }
            read.cancel()
        } finally {
            answer.complete(Unit)
        }
        withTimeout(5_000) { read.join() }

        assertTrue(response.closed)
        assertEquals(0, response.bytesRead)
        assertTrue(digests.kept.isEmpty())
        assertNothingKept()
    }

    @Test
    fun readClosedWhileItsDigestIsEstablishedReturnsNoPage() = runBlocking {
        val establishing = CompletableDeferred<Unit>()
        val established = CompletableDeferred<Unit>()
        val digests = PageDigests { _, sha256, _ ->
            establishing.complete(Unit)
            withContext(NonCancellable) { established.await() }
            sha256
        }
        val pages = remote(digests) { RemotePageImage(Response(image), image.size.toLong()) }
        val read = async(Dispatchers.Default) { runCatching { resources.readPage(pages, page) } }
        try {
            withTimeout(5_000) { establishing.await() }
            pages.close()
        } finally {
            established.complete(Unit)
        }

        assertTrue(withTimeout(5_000) { read.await() }.isFailure)
        assertNothingKept()
    }

    @Test
    fun everyReadThatFailsAfterItsResponseStartedSaysSoOnceAndOthersDoNot() = runBlocking {
        val digests = FirstDigests()
        resources.readPage(remote(digests) { RemotePageImage(Response(image)) }, page).bytes.close()
        val failures = listOf(
            "short body" to { RemotePageImage(Response(image.copyOf(image.size / 2)), image.size.toLong()) },
            "page of a website" to { RemotePageImage(Response("<html>Expired</html>".encodeToByteArray())) },
            "other bytes than stated" to { RemotePageImage(Response(image), image.size.toLong(), sha256(other)) },
            "other bytes than before" to { RemotePageImage(Response(other)) },
        )
        for ((case, response) in failures) {
            val told = AtomicInteger()
            val pages = remote(digests) { response().let { RemotePageImage(it.bytes, it.byteCount, it.sha256) { told.incrementAndGet() } } }
            assertTrue(runCatching { resources.readPage(pages, page) }.isFailure, case)
            assertEquals(1, told.get(), case)
            assertNothingKept()
        }

        val told = AtomicInteger()
        resources.readPage(remote(digests) { RemotePageImage(Response(image)) { told.incrementAndGet() } }, page).bytes.close()
        // Nor does a read that was cancelled, which says nothing about the response.
        val stalling = Stalling(image.copyOf(100))
        val cancelled = remote(digests) { RemotePageImage(stalling, image.size.toLong()) { told.incrementAndGet() } }
        val read = async(Dispatchers.Default) { resources.readPage(cancelled, page) }
        withTimeout(5_000) { stalling.stalled.await() }
        read.cancel()
        withTimeout(5_000) { read.join() }
        assertEquals(0, told.get())
    }
}
