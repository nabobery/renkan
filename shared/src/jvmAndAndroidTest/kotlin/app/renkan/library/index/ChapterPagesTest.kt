package app.renkan.library.index

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.TestImages.exif
import app.renkan.library.index.TestImages.jpegWith
import app.renkan.library.index.TestImages.png
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import app.renkan.testing.Gate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Reads pages of indexed chapters again through [ChapterPages], as a reader does. */
class ChapterPagesTest {

    private val pages = listOf("1.png" to png(800, 1200, "one"), "2.png" to png(1200, 30_000, "two"), "3.png" to png(800, 1200, "three"))
    private val directory: Path = Files.createTempDirectory("renkan-pages").toRealPath()

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    private class Collect : PageSink {
        val bytes = ByteArrayOutputStream()
        var declared: Long? = -1

        override fun begin(declaredBytes: Long?) {
            declared = declaredBytes
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) = this.bytes.write(bytes, offset, length)
    }

    private fun reference(index: ChapterIndex, ordinal: Int) = index.pages[ordinal].let {
        PageReference(PageId("p$ordinal"), ordinal, it.entryName, it.sourceOrdinal, it.contentSha256, it.failure)
    }

    private fun archive(method: Int = TestZip.DEFLATED) = TestZip.archive(pages.map { (name, data) -> TestZip.Entry(name, data, method) })

    @Test
    fun archivePageIsStreamedWithItsCheckedSizeAndTheArchiveOpensOnce() = runBlocking {
        val tracked = TrackedArchive(archive())
        val index = LocalChapterIndexer().indexArchive(null, tracked::open)
        val reader = LocalChapterIndexer().archivePages { tracked.open() }

        val first = Collect()
        val image = reader.read(reference(index, 1), first)
        val second = Collect()
        reader.read(reference(index, 2), second)

        assertContentEquals(pages[1].second, first.bytes.toByteArray())
        assertEquals(pages[1].second.size.toLong(), first.declared)
        assertEquals(CheckedImage(ImageFormat.Png, 1200, 30_000, pages[1].second.size.toLong(), 0), image)
        assertContentEquals(pages[2].second, second.bytes.toByteArray())
        assertEquals(2, tracked.channels.size, "One channel for indexing and one for both reads")
        reader.close()
        tracked.assertClosed()
    }

    @Test
    fun jpegOrientationIsIndexedImportedAndCheckedAgainWhenThePageIsRead() = runBlocking {
        val turned = jpegWith(30, 40, exif(6, littleEndian = true))
        val bytes = TestZip.archive(listOf(TestZip.Entry("1.jpg", turned, TestZip.DEFLATED), TestZip.Entry("2.png", png(4, 4), TestZip.DEFLATED)))
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val reader = LocalChapterIndexer().archivePages { TrackedArchive(bytes).open() }

        assertEquals(listOf(PageOrientation.Rotate90, PageOrientation.Normal), index.pages.map { it.orientation })
        val imported = index.toImport("chapter", null, null).pages
        assertEquals(listOf(PageOrientation.Rotate90, PageOrientation.Normal), imported.map { it.orientation })
        assertEquals(PageSize(30, 40, turned.size.toLong()), imported[0].size)
        val image = reader.read(reference(index, 0), Collect())
        assertEquals(CheckedImage(ImageFormat.Jpeg, 30, 40, turned.size.toLong(), 0, PageOrientation.Rotate90), image)
        reader.close()
    }

    @Test
    fun changedOrMovedArchivePageIsRefused() = runBlocking {
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(archive())::open)
        val swapped = TestZip.archive(listOf(pages[0], pages[2], pages[1]).map { (name, data) -> TestZip.Entry(name, data, TestZip.DEFLATED) })
        val changed = TestZip.archive(
            pages.map { (name, data) -> TestZip.Entry(name, if (name == "2.png") png(1200, 30_000, "other") else data, TestZip.DEFLATED) },
        )

        for ((case, bytes) in listOf("moved" to swapped, "changed" to changed)) {
            val reader = LocalChapterIndexer().archivePages { TrackedArchive(bytes).open() }
            assertFailsWith<ChapterChangedException>(case) { reader.read(reference(index, 1), Collect()) }
            reader.close()
        }
        val reader = LocalChapterIndexer().archivePages { TrackedArchive(archive()).open() }
        assertFailsWith<ChapterChangedException>("no digest") { reader.read(reference(index, 1).copy(contentSha256 = null), Collect()) }
        assertFailsWith<ChapterChangedException>("no position") { reader.read(reference(index, 1).copy(sourceOrdinal = null), Collect()) }
        // A valid neighbor still reads after a refused page.
        reader.read(reference(index, 0), Collect())
        reader.close()
    }

    @Test
    fun damagedPageFailsItsCheck() = runBlocking {
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(archive())::open)
        val truncated = pages[1].second.copyOf(pages[1].second.size - 4)
        val bytes = TestZip.archive(
            pages.map { (name, data) -> if (name == "2.png") TestZip.Entry(name, truncated, TestZip.STORED) else TestZip.Entry(name, data, TestZip.DEFLATED) },
        )
        val reader = LocalChapterIndexer().archivePages { TrackedArchive(bytes).open() }

        // The digest no longer matches, which the reader reports before the damage.
        assertFailsWith<ChapterChangedException> { reader.read(reference(index, 1), Collect()) }
        val failure = assertFailsWith<PageReadException> { reader.read(reference(index, 1).copy(contentSha256 = sha256(truncated)), Collect()) }
        assertEquals(PageFailure.DamagedImage, failure.failure)
        reader.close()
    }

    @Test
    fun pageWhoseImageDataIsDamagedIsIndexedButFailsWhenReadForShowing() = runBlocking {
        val raw = EncodedPngs.rows(64, 90, 24)
        val line = EncodedPngs.scanline(64, 24)
        val damaged = mapOf(
            "bad filter in the last row" to EncodedPngs.png(64, 90, EncodedPngs.zlib(raw.copyOf().also { it[89 * line] = 5 })),
            "rows missing" to EncodedPngs.png(64, 90, EncodedPngs.zlib(raw.copyOf(raw.size - line * 10))),
            "one row too many" to EncodedPngs.png(64, 90, EncodedPngs.zlib(raw + ByteArray(line))),
            "second zlib stream" to EncodedPngs.png(64, 90, EncodedPngs.zlib(raw) + EncodedPngs.zlib(byteArrayOf(1))),
        )
        for ((problem, bytes) in damaged) {
            val chapter = listOf("1.png" to EncodedPngs.rgb(64, 90), "2.png" to bytes)
            val archive = TestZip.archive(chapter.map { (name, data) -> TestZip.Entry(name, data, TestZip.DEFLATED) })
            val index = LocalChapterIndexer().indexArchive(null) { TrackedArchive(archive).open() }
            val reader = LocalChapterIndexer().archivePages { TrackedArchive(archive).open() }

            assertEquals(listOf(null, null), index.pages.map { it.failure }, problem)
            reader.read(reference(index, 0), Collect())
            val failure = assertFailsWith<PageReadException>(problem) { reader.read(reference(index, 1), Collect()) }
            assertEquals(PageFailure.DamagedImage, failure.failure, problem)
            reader.close()
        }
    }

    @Test
    fun pageBeyondTheReadingLimitsReportsThatBeforeItsImageDataAndChangedBytesStillCount() = runBlocking {
        val chapter = listOf("1.png" to EncodedPngs.rgb(64, 90), "2.png" to EncodedPngs.rgb(64, 90))
        val archive = TestZip.archive(chapter.map { (name, data) -> TestZip.Entry(name, data, TestZip.DEFLATED) })
        val index = LocalChapterIndexer().indexArchive(null) { TrackedArchive(archive).open() }
        val small = LocalChapterIndexer(ChapterIndexLimits(maxImageSide = 32)).archivePages { TrackedArchive(archive).open() }

        val tooLarge = assertFailsWith<PageReadException> { small.read(reference(index, 0), Collect()) }
        assertEquals(PageFailure.ImageTooLarge, tooLarge.failure)
        val changed = reference(index, 1).copy(contentSha256 = "0".repeat(64))
        assertFailsWith<ChapterChangedException> { small.read(changed, Collect()) }
        small.close()
    }

    @Test
    fun archiveThatCannotSeekIsStagedOnceForAllReadsAndDeletedOnClose() = runBlocking {
        val bytes = archive()
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val staging = ArchiveStaging(directory.resolve("staging"), maxBytes = bytes.size.toLong())
        val streams = AtomicInteger()
        val reader = LocalChapterIndexer().archivePages {
            staging.stagedChannel { streams.incrementAndGet(); ByteArrayInputStream(bytes) }
        }

        repeat(3) { ordinal -> reader.read(reference(index, ordinal), Collect()) }
        reader.read(reference(index, 1), Collect())

        assertEquals(1, streams.get())
        assertEquals(1, Files.list(directory.resolve("staging")).use { it.count() })
        reader.close()
        assertEquals(0, Files.list(directory.resolve("staging")).use { it.count() })
    }

    @Test
    fun cancellingTheFirstReadWhileStagingLeavesNoCopy() = runBlocking {
        val bytes = archive()
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val staging = ArchiveStaging(directory.resolve("staging"), maxBytes = bytes.size.toLong())
        val started = CompletableDeferred<Unit>()
        // Like a provider's pipe: a read blocks until data arrives or the stream is closed.
        val stalled = object : InputStream() {
            private val closed = CountDownLatch(1)

            override fun read(): Int {
                started.complete(Unit)
                closed.await()
                throw IOException("Closed")
            }

            override fun close() = closed.countDown()
        }
        val reader = LocalChapterIndexer().archivePages { staging.stagedChannel { stalled } }

        val read = async(Dispatchers.Default) { reader.read(reference(index, 0), Collect()) }
        started.await()
        read.cancelAndJoin()

        assertTrue(read.isCancelled)
        assertEquals(0, Files.list(directory.resolve("staging")).use { it.count() })
        reader.close()
    }

    @Test
    fun closingEndsAReadInProgressAndLaterReadsFail() = runBlocking {
        val large = listOf("1.png" to png(800, 1200, "one"), "2.png" to png(1200, 30_000, "x".repeat(4_000_000)))
        val bytes = TestZip.archive(large.map { (name, data) -> TestZip.Entry(name, data, TestZip.STORED) })
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val reading = CompletableDeferred<Unit>()
        // Once a megabyte is read, the read waits until closing closes the archive under it.
        val closed = Gate("closing the archive")
        val reader = LocalChapterIndexer().archivePages {
            val raw = TrackingChannel(bytes) { channel ->
                if (channel.bytesRead > 1_000_000 && reading.complete(Unit)) closed.pass(5.seconds)
            }
            object : SeekableByteChannel by raw {
                override fun close() {
                    raw.close()
                    closed.open()
                }
            }
        }
        val slow = object : PageSink {
            override fun begin(declaredBytes: Long?) = Unit

            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }

        val read = async(Dispatchers.Default) { runCatching { reader.read(reference(index, 1), slow) } }
        reading.await()
        reader.close()

        assertTrue(read.await().isFailure)
        assertTrue(runCatching { reader.read(reference(index, 0), Collect()) }.isFailure)
        closed.open()
    }

    /**
     * An archive whose channels are counted. Once [armed], the next read of its first channel waits
     * for [release] or for the channel to be closed.
     */
    private class StallingArchive(private val bytes: ByteArray) {
        val opened = AtomicInteger()
        val reading = CompletableDeferred<Unit>()
        val release = Gate("the stalled archive read")
        @Volatile var armed = false

        fun open(): SeekableByteChannel {
            val raw = TrackingChannel(bytes)
            if (opened.incrementAndGet() > 1) return raw
            return object : SeekableByteChannel by raw {
                override fun read(dst: ByteBuffer): Int {
                    if (armed && reading.complete(Unit)) release.pass(5.seconds)
                    return raw.read(dst)
                }

                override fun close() {
                    raw.close()
                    release.open()
                }
            }
        }
    }

    @Test
    fun cancellingAReadBlockedInTheArchiveEndsItAndTheNextPageOpensTheArchiveAgainOnce() = runBlocking {
        val bytes = archive()
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val archive = StallingArchive(bytes)
        val reader = LocalChapterIndexer().archivePages { archive.open() }
        val directoryRead = async(Dispatchers.Default) { reader.read(reference(index, 0), Collect()) }
        directoryRead.await()
        archive.armed = true
        val blocked = async(Dispatchers.Default) { reader.read(reference(index, 1), Collect()) }
        try {
            withTimeout(3_000) { archive.reading.await() }
            blocked.cancel()

            assertEquals(true, withTimeoutOrNull(1_500) { blocked.join(); true }, "The read was still blocked after it was cancelled.")
            assertTrue(blocked.isCancelled)
            for (ordinal in listOf(1, 2, 0)) {
                val out = Collect()
                reader.read(reference(index, ordinal), out)
                assertContentEquals(pages[ordinal].second, out.bytes.toByteArray())
            }
            assertEquals(2, archive.opened.get(), "The archive is opened again once, then kept for later pages.")
        } finally {
            archive.release.release()
            reader.close()
            blocked.join()
        }
        archive.release.open()
    }

    @Test
    fun readCancelledWhileWaitingForItsTurnLeavesTheActiveReadAndItsArchiveAlone() = runBlocking {
        val bytes = archive()
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val archive = StallingArchive(bytes)
        val reader = LocalChapterIndexer().archivePages { archive.open() }
        reader.read(reference(index, 0), Collect())
        archive.armed = true
        val active = Collect()
        val first = async(Dispatchers.Default) { reader.read(reference(index, 1), active) }
        try {
            withTimeout(3_000) { archive.reading.await() }
            // The read runs here until it first waits, which is for the active read's turn.
            val queued = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { reader.read(reference(index, 2), Collect()) }
            queued.cancelAndJoin()
            archive.release.open()

            first.await()
            assertContentEquals(pages[1].second, active.bytes.toByteArray())
            val next = Collect()
            reader.read(reference(index, 2), next)
            assertContentEquals(pages[2].second, next.bytes.toByteArray())
            assertEquals(1, archive.opened.get())
        } finally {
            archive.release.release()
            reader.close()
        }
    }

    @Test
    fun folderPageIsReadByNameAndAChangedFileIsRefused() = runBlocking {
        val folder = Files.createDirectories(directory.resolve("chapter"))
        pages.forEach { (name, data) -> Files.write(folder.resolve(name), data) }
        val index = LocalChapterIndexer().indexFolder(folder)
        val reader = LocalChapterIndexer().folderPages(folder)

        val collected = Collect()
        reader.read(reference(index, 1), collected)
        assertContentEquals(pages[1].second, collected.bytes.toByteArray())

        Files.write(folder.resolve("2.png"), png(1200, 30_000, "replaced"))
        assertFailsWith<ChapterChangedException> { reader.read(reference(index, 1), Collect()) }
        Files.delete(folder.resolve("3.png"))
        assertFailsWith<ChapterChangedException> { reader.read(reference(index, 2), Collect()) }
        reader.close()
    }

    @Test
    fun providerFolderIsListedOnceAndPagesOpenByHandle() = runBlocking {
        val listings = AtomicInteger()
        val opened = mutableListOf<String>()
        val contents = pages.mapIndexed { i, (_, data) -> "doc-$i" to data }.toMap()
        val folder = object : ChapterFolder {
            override fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean) {
                listings.incrementAndGet()
                pages.forEachIndexed { i, (name, data) -> if (!visit(FolderFile(name, "doc-$i", false, data.size.toLong()))) return }
            }

            override fun open(file: FolderFile, calls: BlockingCalls): InputStream {
                synchronized(opened) { opened += file.handle }
                return ByteArrayInputStream(contents.getValue(file.handle))
            }
        }
        val index = LocalChapterIndexer().indexFolder(folder, null)
        listings.set(0)
        synchronized(opened) { opened.clear() }
        val reader = LocalChapterIndexer().folderPages(folder)

        for (ordinal in listOf(2, 0, 1)) {
            val collected = Collect()
            reader.read(reference(index, ordinal), collected)
            assertContentEquals(pages[ordinal].second, collected.bytes.toByteArray())
        }

        assertEquals(1, listings.get())
        assertEquals(listOf("doc-2", "doc-0", "doc-1"), opened)
        assertFailsWith<ChapterChangedException> { reader.read(reference(index, 0).copy(entryName = "9.png"), Collect()) }
        reader.close()
    }
}
