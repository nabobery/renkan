package app.renkan.library.index

import app.renkan.library.index.ContainerProblem.EntryTooLarge
import app.renkan.library.index.ContainerProblem.NoPages
import app.renkan.library.index.ContainerProblem.TooManyEntries
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import app.renkan.library.index.ContainerProblem.UnsafeEntryName
import app.renkan.library.index.ContainerProblem.UnsafeLink
import app.renkan.library.index.TestImages.png
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.UnsupportedFormat
import app.renkan.library.storage.PublicationDate
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class FolderIndexTest {

    private val august2021 = Instant.fromEpochMilliseconds(1_629_115_200_000)

    private fun withFolder(block: (Path) -> Unit) {
        val folder = Files.createTempDirectory("renkan-chapter")
        try {
            block(folder)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    private fun Path.write(name: String, bytes: ByteArray): Path = resolve(name).also { Files.write(it, bytes) }

    private fun index(folder: Path, limits: ChapterIndexLimits = ChapterIndexLimits()) =
        runBlocking { LocalChapterIndexer(limits).indexFolder(folder) }

    private fun problem(folder: Path, limits: ChapterIndexLimits = ChapterIndexLimits()) =
        assertFailsWith<ChapterContainerException> { index(folder, limits) }.problem

    private fun readPage(folder: Path, page: IndexedPage, expectedSha256: String? = page.contentSha256) =
        runBlocking { LocalChapterIndexer().readFolderPage(folder, page.entryName, expectedSha256) }

    @Test
    fun mixedFolderIsIndexedInNaturalOrderWithItsDateAndFileTime() = withFolder { folder ->
        // Both spellings of page 13 cannot coexist on every file system, so the folder holds one.
        val files = MixedChapter.files.filter { it.first != MixedChapter.NFD }
        files.reversed().forEach { (name, bytes) -> folder.write(name, bytes) }
        folder.write("notes.txt", byteArrayOf(1))
        folder.write("ComicInfo.xml", "<ComicInfo><Year>2003</Year><Month>2</Month><Day>5</Day></ComicInfo>".encodeToByteArray())
        Files.createDirectory(folder.resolve("extras")).write("page-0.png", png(4, 4))
        Files.setLastModifiedTime(folder, FileTime.fromMillis(august2021.toEpochMilliseconds()))

        val index = index(folder)

        assertEquals(MixedChapter.readingOrder - MixedChapter.NFD, index.pages.map { it.entryName })
        val listing = (files.map { it.first } + listOf("notes.txt", "ComicInfo.xml", "extras")).sorted()
        index.pages.forEach { page ->
            assertEquals(page.entryName, listing[page.sourceOrdinal])
            assertEquals(sha256(MixedChapter.bytesOf(page.entryName)), page.contentSha256)
        }
        val failures = index.pages.associate { it.entryName to it.failure }.filterValues { it != null }
        assertEquals(mapOf("page-7.png" to DamagedImage, "page-8.png" to UnsupportedFormat), failures)
        assertEquals(PublicationDate(2003, 2, 5), index.publicationDate)
        assertEquals(august2021, index.fileModifiedAt)
    }

    @Test
    fun namesEqualInNaturalOrderFollowTheirExactSpelling() = withFolder { folder ->
        listOf("1.png", "a1.png", "001.png", "a01.png", "01.png").forEach { folder.write(it, png(4, 4, it)) }

        val pages = index(folder).pages

        assertEquals(listOf("001.png", "01.png", "1.png", "a01.png", "a1.png"), pages.map { it.entryName })
        assertEquals(listOf(0, 1, 2, 3, 4), pages.map { it.sourceOrdinal })
    }

    @Test
    fun validNeighbourReopensAfterFailedPagesAndChangesAreReported() = withFolder { folder ->
        MixedChapter.files.filter { it.first != MixedChapter.NFD }.forEach { (name, bytes) -> folder.write(name, bytes) }
        val byName = index(folder).pages.associateBy { it.entryName }

        assertContentEquals(MixedChapter.bytesOf("page-9.png"), readPage(folder, byName.getValue("page-9.png")))
        assertEquals(DamagedImage, assertFailsWith<PageReadException> { readPage(folder, byName.getValue("page-7.png")) }.failure)
        assertEquals(UnsupportedFormat, assertFailsWith<PageReadException> { readPage(folder, byName.getValue("page-8.png")) }.failure)

        folder.write("page-9.png", png(800, 1200, "replaced"))
        Files.delete(folder.resolve("page-10.png"))
        assertFailsWith<ChapterChangedException> { readPage(folder, byName.getValue("page-9.png")) }
        assertFailsWith<ChapterChangedException> { readPage(folder, byName.getValue("page-10.png")) }
        assertFailsWith<IllegalArgumentException> { runBlocking { LocalChapterIndexer().readFolderPage(folder, "../page-9.png", null) } }
    }

    @Test
    fun pageNamesThatCannotBeReopenedRejectTheFolder() = withFolder { folder ->
        folder.write("page-1.png", png(4, 4))
        for (name in listOf("page\\2.png", "page\n2.png", "C:page-2.png")) {
            // Skips names this file system cannot hold as a single file.
            val file = try {
                folder.resolve(name)
            } catch (_: InvalidPathException) {
                continue
            }
            if (file.parent != folder || file.fileName.toString() != name) continue
            try {
                Files.write(file, png(4, 4), CREATE_NEW)
            } catch (_: IOException) {
                continue
            }
            val failure = assertFailsWith<ChapterContainerException>(name) { index(folder) }
            assertEquals(UnsafeEntryName to name, failure.problem to failure.entryName)
            assertFailsWith<IllegalArgumentException>(name) { runBlocking { LocalChapterIndexer().readFolderPage(folder, name, null) } }
            Files.delete(file)
        }
        assertEquals(listOf("page-1.png"), index(folder).pages.map { it.entryName })
    }

    @Test
    fun symbolicLinksToPagesRejectTheFolder() = withFolder { folder ->
        val outside = Files.createTempFile("renkan-outside", ".png")
        try {
            Files.write(outside, png(4, 4))
            folder.write("page-1.png", png(4, 4))
            val link = try {
                Files.createSymbolicLink(folder.resolve("notes.txt"), outside)
            } catch (_: IOException) {
                return@withFolder // This file system or account cannot create links.
            } catch (_: UnsupportedOperationException) {
                return@withFolder
            }
            assertEquals(1, index(folder).pages.size, "A link that is not a page is ignored")

            Files.delete(link)
            Files.createSymbolicLink(folder.resolve("page-2.png"), outside)
            assertEquals(UnsafeLink, problem(folder))
        } finally {
            Files.deleteIfExists(outside)
        }
    }

    @Test
    fun limitsAndEmptyFoldersRejectTheFolder() = withFolder { folder ->
        assertEquals(NoPages, problem(folder))
        Files.createDirectory(folder.resolve("sub")).write("page-1.png", png(4, 4))
        folder.write("notes.txt", byteArrayOf(1))
        assertEquals(NoPages, problem(folder))

        val page = png(4, 4, "x".repeat(100))
        (1..3).forEach { folder.write("page-$it.png", page) }
        assertEquals(TooManyEntries, problem(folder, ChapterIndexLimits(maxEntries = 4)))
        assertEquals(EntryTooLarge, problem(folder, ChapterIndexLimits(maxEntryBytes = page.size - 1)))
        assertEquals(TotalTooLarge, problem(folder, ChapterIndexLimits(maxTotalBytes = 3L * page.size - 1)))
        assertEquals(3, index(folder, ChapterIndexLimits(maxEntries = 5, maxEntryBytes = page.size, maxTotalBytes = 3L * page.size)).pages.size)
    }
}
