package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterFolder
import app.renkan.library.index.BlockingCalls
import app.renkan.library.index.FolderFile
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.index.TrackedArchive
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Keeps verified page bytes in memory or in private files within the process-wide budget. */
class PageBytesTest {

    private val small = png(800, 1200, "small")
    private val large = png(1200, 30_000, "x".repeat(1000))
    private val directory: Path = Files.createTempDirectory("renkan-page-bytes").toRealPath()
    private val staging = directory.resolve("pages")

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    private fun resources(inputBytes: Long, pageInMemoryBytes: Long) =
        ReaderResources(ReaderLimits(decoders = 2, inputBytes = inputBytes, pageInMemoryBytes = pageInMemoryBytes, tileBytes = 8L shl 20), ArchiveStaging(staging, Long.MAX_VALUE))

    private fun stagedFiles(): Int = if (Files.isDirectory(staging)) Files.list(staging).use { it.count().toInt() } else 0

    private suspend fun chapter(): Pair<app.renkan.library.index.ChapterPages, List<PageReference>> {
        val bytes = TestZip.archive(listOf(TestZip.Entry("1.png", small, TestZip.DEFLATED), TestZip.Entry("2.png", large, TestZip.DEFLATED)))
        val index = LocalChapterIndexer().indexArchive(null, TrackedArchive(bytes)::open)
        val references = index.pages.mapIndexed { i, page -> PageReference(PageId("p$i"), i, page.entryName, page.sourceOrdinal, page.contentSha256, null) }
        return LocalChapterIndexer().archivePages { TrackedArchive(bytes).open() } to references
    }

    @Test
    fun pageUpToTheInMemoryLimitStaysInMemoryAndOneByteMoreGoesToAFile() = runBlocking {
        val (pages, references) = chapter()
        val resources = resources(inputBytes = 1L shl 20, pageInMemoryBytes = large.size.toLong())

        val atLimit = resources.readPage(pages, references[1])
        assertIs<PageBytes.InMemory>(atLimit.bytes)
        assertContentEquals(large, atLimit.bytes.bytes)
        assertEquals(large.size.toLong(), resources.inputBytes.inUse)
        atLimit.bytes.close()
        assertEquals(0, resources.inputBytes.inUse)

        val oneMore = resources(inputBytes = 1L shl 20, pageInMemoryBytes = large.size - 1L).readPage(pages, references[1])
        val file = assertIs<PageBytes.InFile>(oneMore.bytes)
        assertContentEquals(large, Files.readAllBytes(file.path))
        assertEquals(1, stagedFiles())
        file.close()
        file.close()
        assertEquals(0, stagedFiles())
        pages.close()
    }

    @Test
    fun pageGoesToAFileWhenTheMemoryBudgetIsFullInsteadOfWaiting() = runBlocking {
        val (pages, references) = chapter()
        val resources = resources(inputBytes = large.size.toLong(), pageInMemoryBytes = 1L shl 20)

        val first = resources.readPage(pages, references[1])
        val second = resources.readPage(pages, references[0])

        assertIs<PageBytes.InMemory>(first.bytes)
        assertIs<PageBytes.InFile>(second.bytes)
        assertEquals(large.size.toLong(), resources.inputBytes.peak)
        first.bytes.close()
        second.bytes.close()
        assertEquals(0, resources.inputBytes.inUse)
        assertEquals(0, stagedFiles())
        pages.close()
    }

    @Test
    fun pageOfUnknownSizeGoesToAFile() = runBlocking {
        val folder = object : ChapterFolder {
            override fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean) {
                visit(FolderFile("1.png", "doc-1", isDirectory = false, byteCount = null))
            }

            override fun open(file: FolderFile, calls: BlockingCalls): InputStream = ByteArrayInputStream(small)
        }
        val index = LocalChapterIndexer().indexFolder(folder, null)
        val reference = index.pages.single().let { PageReference(PageId("p"), 0, it.entryName, it.sourceOrdinal, it.contentSha256, null) }
        val resources = resources(inputBytes = 1L shl 20, pageInMemoryBytes = 1L shl 20)

        val page = resources.readPage(LocalChapterIndexer().folderPages(folder), reference)

        val file = assertIs<PageBytes.InFile>(page.bytes)
        assertContentEquals(small, Files.readAllBytes(file.path))
        assertEquals(0, resources.inputBytes.inUse)
        file.close()
    }

    @Test
    fun refusedPageReleasesWhatItTook() = runBlocking {
        val (pages, references) = chapter()
        val inMemory = resources(inputBytes = 1L shl 20, pageInMemoryBytes = 1L shl 20)
        val inFile = resources(inputBytes = 1L shl 20, pageInMemoryBytes = 1)
        val changed = references[1].copy(contentSha256 = "0".repeat(64))

        assertFailsWith<ChapterChangedException> { inMemory.readPage(pages, changed) }
        assertFailsWith<ChapterChangedException> { inFile.readPage(pages, changed) }

        assertEquals(0, inMemory.inputBytes.inUse)
        assertEquals(large.size.toLong(), inMemory.inputBytes.peak)
        assertEquals(0, stagedFiles())
        pages.close()
    }
}
