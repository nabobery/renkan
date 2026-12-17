package app.renkan.library.access

import app.renkan.library.cause
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ArchiveStagingTest {

    private val archive = TestZip.archive((1..3).map { TestZip.Entry("$it.png", png(800, 1200, "page $it"), TestZip.DEFLATED) })

    private fun withDirectory(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("renkan-staging")
        try {
            block(directory)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    /** A stream that cannot seek and reports no length, like a provider pipe. */
    private fun pipe(bytes: ByteArray): InputStream = object : InputStream() {
        private val source = ByteArrayInputStream(bytes)

        override fun read(): Int = source.read()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = source.read(buffer, offset, minOf(length, 1000))
    }

    @Test
    fun onlyTheOwnerCanReadACopy() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("renkan-private")
        try {
            if (Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) == null) return@runBlocking
            val staging = ArchiveStaging(directory, maxBytes = 10)
            val owner = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            staging.withStagedCopy({ ByteArrayInputStream(byteArrayOf(1)) }) { assertEquals(owner, Files.getPosixFilePermissions(it)) }
            staging.newFile().use { assertEquals(owner, Files.getPosixFilePermissions(it.path)) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun streamIsStagedUnderAGeneratedNameIndexedAndDeleted() = withDirectory { directory ->
        val staging = ArchiveStaging(directory, maxBytes = archive.size.toLong())
        var stagedName = ""

        val index = runBlocking {
            staging.withStagedCopy({ pipe(archive) }) { staged ->
                stagedName = staged.name
                assertEquals(directory, staged.parent)
                LocalChapterIndexer().indexArchive(null) { FileChannel.open(staged) }
            }
        }

        assertEquals(listOf("1.png", "2.png", "3.png"), index.pages.map { it.entryName })
        assertTrue(Regex("[0-9a-f-]{36}\\.part").matches(stagedName), stagedName)
        assertEquals(emptyList(), directory.listDirectoryEntries())
    }

    @Test
    fun streamLongerThanTheBoundStopsAndLeavesNothing() = withDirectory { directory ->
        val staging = ArchiveStaging(directory, maxBytes = archive.size - 1L)
        var blockRan = false

        val failure = assertFailsWith<ChapterContainerException> {
            runBlocking { staging.withStagedCopy({ pipe(archive) }) { blockRan = true } }
        }

        assertEquals(TotalTooLarge, failure.problem)
        assertEquals(false, blockRan)
        assertEquals(emptyList(), directory.listDirectoryEntries())
    }

    @Test
    fun failureWhileUsingTheCopyStillDeletesIt() = withDirectory { directory ->
        val staging = ArchiveStaging(directory, maxBytes = archive.size.toLong())

        assertFailsWith<IllegalStateException> {
            runBlocking { staging.withStagedCopy({ pipe(archive) }) { error("indexing failed") } }
        }

        assertEquals(emptyList(), directory.listDirectoryEntries())
    }

    @Test
    fun cancellingWhileTheProviderStallsClosesTheStreamAndDeletesTheCopy(): Unit = runBlocking {
        val directory = Files.createTempDirectory("renkan-staging")
        try {
            val blocked = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val stalled = object : InputStream() {
                private var served = false

                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (!served) {
                        served = true
                        return 100
                    }
                    blocked.countDown()
                    closed.await()
                    throw IOException("Stream closed")
                }

                override fun close() = closed.countDown()
            }
            val staging = ArchiveStaging(directory, maxBytes = 1_000_000)

            supervisorScope {
                val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { staging.withStagedCopy({ stalled }) {} }
                val cause = job.cause()
                try {
                    job.start()
                    assertTrue(blocked.await(10, SECONDS), "the copy should block")
                    job.cancel()
                    assertNotNull(withTimeoutOrNull(5_000) { job.join() }, "the copy should end while the provider stalls")
                    assertIs<CancellationException>(withTimeout(5_000) { cause.await() })
                    assertEquals(0, closed.count, "the stream should be closed")
                } finally {
                    stalled.close()
                }
            }
            assertEquals(emptyList(), directory.listDirectoryEntries())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun clearingRemovesCopiesLeftByAnInterruptedRun() = withDirectory { parent ->
        val directory = parent.resolve("staging")
        Files.createDirectories(directory)
        Files.write(directory.resolve("0f9e3c1a-0000-4000-8000-000000000000.part"), archive)
        val neighbour = Files.write(parent.resolve("library.db"), byteArrayOf(1))

        ArchiveStaging(directory, maxBytes = 1).clear()

        assertEquals(emptyList(), directory.listDirectoryEntries())
        assertTrue(Files.exists(neighbour))
    }
}
