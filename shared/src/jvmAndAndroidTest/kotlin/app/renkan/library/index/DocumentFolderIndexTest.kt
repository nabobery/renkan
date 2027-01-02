package app.renkan.library.index

import app.renkan.library.cause
import app.renkan.library.index.ContainerProblem.EntryTooLarge
import app.renkan.library.index.ContainerProblem.TooManyEntries
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import app.renkan.library.index.ContainerProblem.UnsafeEntryName
import app.renkan.library.index.TestImages.png
import app.renkan.testing.Gate
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Indexes folders that a document provider lists, as Android document trees are. */
class DocumentFolderIndexTest {

    private val august2021 = Instant.fromEpochMilliseconds(1_629_115_200_000)

    /** Serves [files] by handle in the order given. A null size stands for a provider that reports none. */
    private class MemoryFolder(
        private val files: List<FolderFile>,
        private val contents: Map<String, ByteArray>,
        private val opener: (FolderFile, ByteArray) -> InputStream = { _, bytes -> ByteArrayInputStream(bytes) },
    ) : ChapterFolder {
        val opened = mutableListOf<String>()

        override fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean) {
            for (file in files) if (!visit(file)) return
        }

        override fun open(file: FolderFile, calls: BlockingCalls): InputStream {
            opened += file.handle
            return opener(file, contents.getValue(file.handle))
        }

        companion object {
            fun of(vararg files: Pair<String, ByteArray>, sizeOf: (String, ByteArray) -> Long? = { _, bytes -> bytes.size.toLong() }) =
                MemoryFolder(
                    files.mapIndexed { index, (name, bytes) -> FolderFile(name, "doc-$index", isDirectory = false, sizeOf(name, bytes)) },
                    files.mapIndexed { index, (_, bytes) -> "doc-$index" to bytes }.toMap(),
                )
        }
    }

    @Test
    fun providerFolderIndexesLikeTheSameFilesOnDisk() {
        val files = MixedChapter.files.filter { it.first != MixedChapter.NFD }
        val directory = Files.createTempDirectory("renkan-chapter").toRealPath()
        try {
            files.forEach { (name, bytes) -> Files.write(directory.resolve(name), bytes) }
            val onDisk = runBlocking { LocalChapterIndexer().indexFolder(directory) }.copy(fileModifiedAt = august2021)

            val fromProvider = runBlocking { LocalChapterIndexer().indexFolder(MemoryFolder.of(*files.reversed().toTypedArray()), august2021) }

            assertEquals(onDisk, fromProvider)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun pagesAreOpenedByHandleAndSubfoldersAreIgnored() {
        val folder = MemoryFolder(
            listOf(
                FolderFile("2.png", "b", isDirectory = false, byteCount = 10),
                FolderFile("extras", "c", isDirectory = true, byteCount = null),
                FolderFile("1.png", "a", isDirectory = false, byteCount = 10),
            ),
            mapOf("a" to png(4, 4, "x").copyOf(10), "b" to png(4, 4, "y").copyOf(10)),
        )

        val index = runBlocking { LocalChapterIndexer().indexFolder(folder, null) }

        assertEquals(listOf("1.png", "2.png"), index.pages.map { it.entryName })
        assertEquals(listOf("a", "b"), folder.opened)
    }

    @Test
    fun pagesAndMetadataWithoutAReportedSizeIndexLikeThoseWithOne() {
        val files = arrayOf(
            "1.png" to png(800, 1200, "one"),
            "2.png" to png(800, 1200, "two"),
            "3.png" to png(800, 1200, "three").let { it.copyOf(it.size / 2) },
            "ComicInfo.xml" to "<ComicInfo><Year>2003</Year><Month>2</Month><Day>5</Day></ComicInfo>".encodeToByteArray(),
        )
        val sized = runBlocking { LocalChapterIndexer().indexFolder(MemoryFolder.of(*files), august2021) }

        val unsized = runBlocking { LocalChapterIndexer().indexFolder(MemoryFolder.of(*files, sizeOf = { _, _ -> null }), august2021) }

        assertEquals(sized, unsized)
        assertTrue(unsized.pages.all { it.contentSha256 != null })
        assertEquals(listOf(false, false, true), unsized.pages.map { it.failure != null })
        assertNotNull(unsized.publicationDate)
    }

    @Test
    fun changedBytesUnderTheSameNameWithoutAReportedSizeChangeTheDigest() {
        fun index(label: String) = runBlocking {
            LocalChapterIndexer().indexFolder(MemoryFolder.of("1.png" to png(800, 1200, label), sizeOf = { _, _ -> null }), null)
        }

        val before = index("before").pages.single()
        val after = index("after").pages.single()

        assertNull(before.failure)
        assertNull(after.failure)
        assertNotEquals(before.contentSha256, after.contentSha256)
    }

    /** A provider stream of [size] bytes that counts what was read from it. */
    private fun counted(size: Long, read: AtomicLong) = object : InputStream() {
        private var position = 0L

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= size) return -1
            val count = minOf(length.toLong(), size - position).toInt()
            position += count
            read.addAndGet(count.toLong())
            return count
        }
    }

    @Test
    fun pageWithoutAReportedSizeStopsOneBytePastThePageLimit() {
        val limits = ChapterIndexLimits(maxEntryBytes = 100_000)
        val read = AtomicLong()
        val folder = MemoryFolder(
            listOf(FolderFile("1.png", "a", isDirectory = false, byteCount = null)),
            mapOf("a" to ByteArray(0)),
        ) { _, _ -> counted(10_000_000, read) }

        val failure = assertFailsWith<ChapterContainerException> { runBlocking { LocalChapterIndexer(limits).indexFolder(folder, null) } }

        assertEquals(EntryTooLarge, failure.problem)
        assertEquals("1.png", failure.entryName)
        assertEquals(100_001, read.get())
    }

    @Test
    fun pagesWithoutAReportedSizeStopAtTheChapterLimit() {
        val limits = ChapterIndexLimits(maxEntryBytes = 100_000, maxTotalBytes = 250_000)
        val read = AtomicLong()
        val folder = MemoryFolder(
            (1..5).map { FolderFile("$it.png", "$it", isDirectory = false, byteCount = null) },
            (1..5).associate { "$it" to ByteArray(0) },
        ) { _, _ -> counted(90_000, read) }

        val failure = assertFailsWith<ChapterContainerException> { runBlocking { LocalChapterIndexer(limits).indexFolder(folder, null) } }

        assertEquals(TotalTooLarge, failure.problem)
        assertTrue(read.get() <= 250_000 + 64 * 1024, "read ${read.get()} bytes")
    }

    /** Lists [count] pages, or without end when null, counting the children it produced and completing [reached] at the [reachedAt]th. */
    private class EndlessFolder(private val count: Int?, val produced: AtomicInteger = AtomicInteger(), private val reachedAt: Int = 0) : ChapterFolder {
        val reached = CompletableDeferred<Unit>()

        override fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean) {
            var index = 0
            while (count == null || index < count) {
                index++
                if (produced.incrementAndGet() == reachedAt) reached.complete(Unit)
                if (!visit(FolderFile("$index.png", "$index", isDirectory = false, byteCount = 10))) return
            }
        }

        override fun open(file: FolderFile, calls: BlockingCalls): InputStream = ByteArrayInputStream(ByteArray(10))
    }

    @Test
    fun listingStopsOneChildPastTheEntryLimit() {
        val folder = EndlessFolder(count = 1_000)

        val failure = assertFailsWith<ChapterContainerException> {
            runBlocking { LocalChapterIndexer(ChapterIndexLimits(maxEntries = 20)).indexFolder(folder, null) }
        }

        assertEquals(TooManyEntries, failure.problem)
        assertEquals(21, folder.produced.get())
    }

    @Test
    fun cancellingEndsAListingThatDoesNotStop(): Unit = runBlocking {
        val folder = EndlessFolder(count = null, reachedAt = 1_000)

        supervisorScope {
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                LocalChapterIndexer(ChapterIndexLimits(maxEntries = Int.MAX_VALUE)).indexFolder(folder, null)
            }
            val cause = job.cause()
            job.start()
            val reached = withTimeoutOrNull(5_000) { select { folder.reached.onAwait { true }; job.onJoin { false } } }
            assertEquals(true, reached, "The listing ended or stalled after ${folder.produced.get()} children, before the 1,000th.")
            val producedBeforeCancelling = folder.produced.get()
            job.cancel()
            assertNotNull(withTimeoutOrNull(5_000) { job.join() }, "the listing should end")
            assertIs<CancellationException>(withTimeout(5_000) { cause.await() })
            val producedAfterCancelling = folder.produced.get() - producedBeforeCancelling
            assertTrue(producedAfterCancelling < 100_000, "listed $producedAfterCancelling children after cancelling")
        }
    }

    @Test
    fun cancellingEndsAProviderCallThatHasNotReturnedAndClosesWhatItReturnsLate(): Unit = runBlocking {
        val waiting = CountDownLatch(1)
        val cancelled = Gate("cancelling the provider call")
        val closed = CountDownLatch(1)
        val folder = object : ChapterFolder {
            override fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean) {
                visit(FolderFile("1.png", "a", isDirectory = false, byteCount = 10))
            }

            override fun open(file: FolderFile, calls: BlockingCalls): InputStream = calls.run(cancel = { cancelled.open() }) {
                waiting.countDown()
                cancelled.pass(10.seconds)
                // A provider that returns its descriptor anyway after being cancelled.
                object : ByteArrayInputStream(ByteArray(10)), Closeable {
                    override fun close() = closed.countDown()
                }
            }
        }

        supervisorScope {
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { LocalChapterIndexer().indexFolder(folder, null) }
            val cause = job.cause()
            job.start()
            assertTrue(waiting.await(10, SECONDS), "the provider call should wait")
            job.cancel()
            assertNotNull(withTimeoutOrNull(5_000) { job.join() }, "the call should end while the provider waits")
            assertIs<CancellationException>(withTimeout(5_000) { cause.await() })
            assertTrue(closed.await(5, SECONDS), "what the provider returned late should be closed")
            cancelled.open()
        }
    }

    @Test
    fun repeatedPageNamesAreRejectedBecauseThePagesCannotBeToldApart() {
        val folder = MemoryFolder.of("1.png" to png(800, 1200, "one"), "1.png" to png(800, 1200, "other"))

        val failure = assertFailsWith<ChapterContainerException> { runBlocking { LocalChapterIndexer().indexFolder(folder, null) } }

        assertEquals(UnsafeEntryName, failure.problem)
        assertEquals("1.png", failure.entryName)
    }

    @Test
    fun cancellingClosesAProviderStreamWhoseReadIsBlocked(): Unit = runBlocking {
        val blocked = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val stalled = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                blocked.countDown()
                closed.await()
                throw IOException("Stream closed")
            }

            override fun close() = closed.countDown()
        }
        val folder = MemoryFolder(
            listOf(FolderFile("1.png", "a", isDirectory = false, byteCount = 100)),
            mapOf("a" to ByteArray(100)),
        ) { _, _ -> stalled }

        supervisorScope {
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { LocalChapterIndexer().indexFolder(folder, null) }
            val cause = job.cause()
            job.start()
            assertTrue(blocked.await(10, SECONDS), "the read should block")
            job.cancel()
            assertNotNull(withTimeoutOrNull(5_000) { job.join() }, "the call should end while the read is blocked")
            assertIs<CancellationException>(withTimeout(5_000) { cause.await() })
            assertEquals(0, closed.count, "the stream should be closed")
        }
    }
}
