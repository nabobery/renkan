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
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.fail
import kotlin.time.Instant

class FolderIndexTest {

    private val august2021 = Instant.fromEpochMilliseconds(1_629_115_200_000)

    private fun withFolder(block: (Path) -> Unit) {
        val folder = Files.createTempDirectory("renkan-chapter").toRealPath()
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

    private val chosenPage = png(4, 4, "chosen")

    /** A chapter folder with one page, and beside it a lookalike folder whose page has the same name and other bytes. */
    private fun withChapterAndLookalike(block: (chapter: Path, lookalike: Path) -> Unit) {
        val root = Files.createTempDirectory("renkan-replaced").toRealPath()
        try {
            val chapter = Files.createDirectory(root.resolve("Chapter")).also { it.write("page-1.png", chosenPage) }
            val lookalike = Files.createDirectory(root.resolve("Lookalike")).also { it.write("page-1.png", png(4, 4, "lookalike")) }
            block(chapter, lookalike)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    /** Moves [chapter] aside and puts a link to [lookalike], or the lookalike itself, at its path. False when links are unavailable. */
    private fun replace(chapter: Path, lookalike: Path, withLink: Boolean): Boolean {
        Files.move(chapter, chapter.resolveSibling("Moved"))
        if (!withLink) {
            Files.move(lookalike, chapter)
            return true
        }
        return try {
            Files.createSymbolicLink(chapter, lookalike)
            true
        } catch (_: IOException) {
            false // This file system or account cannot create links.
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    @Test
    fun pagesOfAFolderReplacedAfterListingAreNeverReadFromTheReplacement() {
        for (withLink in listOf(true, false)) {
            withChapterAndLookalike { chapter, lookalike ->
                // Without file identities, as on Windows, another folder at the same path cannot be told apart.
                val hasIdentity = Files.readAttributes(chapter, BasicFileAttributes::class.java).fileKey() != null
                if (!withLink && !hasIdentity) return@withChapterAndLookalike
                FolderChapterSource.list(chapter, ChapterIndexLimits(), CancellableReads(Job())).use { source ->
                    if (!replace(chapter, lookalike, withLink)) return@withChapterAndLookalike
                    val read = runCatching { source.open(source.entries.single()).use { it.readBytes() } }

                    read.onSuccess { assertContentEquals(chosenPage, it, "replaced with a link: $withLink") }
                    read.onFailure { assertIs<SourceReadException>(it, "replaced with a link: $withLink") }
                }
            }
        }
    }

    @Test
    fun pageOfAFolderNowReachedThroughALinkIsNotReadAgain() = withChapterAndLookalike { chapter, lookalike ->
        if (!replace(chapter, lookalike, withLink = true)) return@withChapterAndLookalike

        assertFailsWith<IOException> { runBlocking { LocalChapterIndexer().readFolderPage(chapter, "page-1.png", null) } }
    }

    @Test
    fun folderReachedThroughALinkIsNotIndexed() = withChapterAndLookalike { chapter, _ ->
        val link = try {
            Files.createSymbolicLink(chapter.resolveSibling("Link"), chapter)
        } catch (_: IOException) {
            return@withChapterAndLookalike
        } catch (_: UnsupportedOperationException) {
            return@withChapterAndLookalike
        }

        assertFailsWith<IOException> { index(link) }
        assertEquals(1, index(chapter).pages.size)
    }

    private val isWindows = System.getProperty("os.name")?.startsWith("Windows", ignoreCase = true) == true

    /** Replaces the file at [path] with a named pipe, which blocks a reader that opens it until something writes to it. */
    private fun replaceWithPipe(path: Path) {
        Files.delete(path)
        check(ProcessBuilder("mkfifo", path.toString()).inheritIO().start().waitFor() == 0) { "mkfifo failed" }
    }

    /**
     * Runs [open] on another thread and returns how it ended. When it is still blocked after a few
     * seconds, a writer opens [pipe] so that it returns, and the test fails.
     */
    private fun endsWithoutBlocking(pipe: Path, open: () -> Unit): Result<Unit> {
        val ended = CompletableFuture<Result<Unit>>()
        thread(isDaemon = true) { ended.complete(runCatching(open)) }
        return try {
            ended.get(5, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            thread(isDaemon = true) { runCatching { FileOutputStream(pipe.toFile()).close() } }
            fail("Opening the named pipe at $pipe was still blocked after 5 seconds.")
        }
    }

    @Test
    fun pageReplacedByANamedPipeAfterListingIsRefusedWithoutBlockingAndOtherPagesStillOpen() {
        if (isWindows) return
        withFolder { folder ->
            val kept = folder.write("page-1.png", png(4, 4, "kept"))
            folder.write("page-2.png", png(4, 4, "replaced"))
            FolderChapterSource.list(folder, ChapterIndexLimits(), CancellableReads(Job())).use { source ->
                val (first, second) = source.entries
                replaceWithPipe(folder.resolve(second.name))

                val opened = endsWithoutBlocking(folder.resolve(second.name)) { source.open(second).close() }

                assertIs<SourceReadException>(opened.exceptionOrNull())
                assertContentEquals(Files.readAllBytes(kept), source.open(first).use { it.readBytes() })
            }
        }
    }

    @Test
    fun pageReplacedByANamedPipeBeforeItIsReadAgainIsRefusedWithoutBlocking() {
        if (isWindows) return
        withFolder { folder ->
            val page = folder.write("page-1.png", png(4, 4, "page"))
            val source = assertNotNull(FolderChapterSource.page(folder, "page-1.png", CancellableReads(Job())))
            source.use {
                assertContentEquals(Files.readAllBytes(page), source.open(source.entries.single()).use { it.readBytes() })
                replaceWithPipe(page)

                val opened = endsWithoutBlocking(page) { source.open(source.entries.single()).close() }

                assertIs<SourceReadException>(opened.exceptionOrNull())
            }
        }
    }
}
