package app.renkan.library.access

import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Lists and finds files by path without leaving the chosen folder through links or special files. */
class PathDocumentsTest {

    private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    private fun withDirectory(block: suspend (Path) -> Unit) {
        val root = Files.createTempDirectory("renkan-paths").toRealPath()
        try {
            runBlocking { block(root) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun archive(path: Path): Path {
        Files.createDirectories(path.parent)
        return Files.write(path, TestZip.archive(listOf(TestZip.Entry("1.png", png(4, 4)))))
    }

    /** A named pipe, which blocks a reader until something writes to it. */
    private fun fifo(path: Path) {
        val process = ProcessBuilder("mkfifo", path.toString()).inheritIO().start()
        check(process.waitFor() == 0) { "mkfifo failed" }
    }

    @Test
    fun folderListsItsOwnFilesAndFoldersButNotLinksOrSpecialFiles() = withDirectory { root ->
        val outsideArchive = archive(root.resolve("Outside/Elsewhere.cbz"))
        val outsideImages = Files.createDirectories(root.resolve("Outside/Images"))
        Files.write(outsideImages.resolve("1.png"), png(4, 4))
        val selected = Files.createDirectories(root.resolve("Selected"))
        archive(selected.resolve("Ch. 1.cbz"))
        Files.createDirectories(selected.resolve("Ch. 2"))
        Files.createSymbolicLink(selected.resolve("Linked.cbz"), outsideArchive)
        Files.createSymbolicLink(selected.resolve("Linked images"), outsideImages)
        if (!isWindows) fifo(selected.resolve("Pipe.cbz"))

        val listing = PathDocuments().children(PathDocuments.describe(selected).copy(grant = "grant"), limit = 100)
        val children = listing.documents

        assertEquals(
            listOf("Ch. 1.cbz" to false, "Ch. 2" to true),
            children.sortedBy { it.name }.map { it.name to it.isFolder },
        )
        assertEquals(
            listOf(selected.resolve("Ch. 1.cbz").toString(), selected.resolve("Ch. 2").toString()),
            children.sortedBy { it.name }.map { it.reference },
        )
        assertEquals(setOf<String?>("grant"), children.map { it.grant }.toSet())
        val skipped = listOfNotNull("Linked images", "Linked.cbz", "Pipe.cbz".takeUnless { isWindows })
        assertEquals(
            skipped.map { SkippedEntry(selected.resolve(it).toString(), it) },
            listing.skipped.sortedBy { it.name },
        )
    }

    @Test
    fun folderWithMoreChildrenThanTheLimitIsRefused() = withDirectory { root ->
        val selected = Files.createDirectories(root.resolve("Selected"))
        repeat(10) { archive(selected.resolve("Ch. $it.cbz")) }

        assertFailsWith<FolderTooLargeException> { PathDocuments().children(PathDocuments.describe(selected), limit = 3) }
        assertEquals(10, PathDocuments().children(PathDocuments.describe(selected), limit = 10).documents.size)
    }

    @Test
    fun linksAndSpecialFilesLeftOutOfAListingCountTowardsTheLimit() = withDirectory { root ->
        val outside = archive(root.resolve("Outside/Elsewhere.cbz"))
        val selected = Files.createDirectories(root.resolve("Selected"))
        archive(selected.resolve("Ch. 1.cbz"))
        repeat(2) { Files.createSymbolicLink(selected.resolve("Linked $it.cbz"), outside) }
        if (isWindows) Files.createSymbolicLink(selected.resolve("Linked 2.cbz"), outside) else fifo(selected.resolve("Pipe.cbz"))

        assertFailsWith<FolderTooLargeException> { PathDocuments().children(PathDocuments.describe(selected), limit = 3) }
        val listing = PathDocuments().children(PathDocuments.describe(selected), limit = 4)
        assertEquals(listOf("Ch. 1.cbz"), listing.documents.map { it.name })
        assertEquals(3, listing.skipped.size)
    }

    @Test
    fun archiveIsIndexedInAFolderThatCanBeSearchedButNotListed() = withDirectory { root ->
        val chapter = archive(root.resolve("Unlisted/Chapter 42.cbz"))
        val document = PathDocuments.describe(chapter)
        val folder = chapter.parent
        val permissions = Files.getFileAttributeView(folder, PosixFileAttributeView::class.java) ?: return@withDirectory
        val original = permissions.readAttributes().permissions()
        permissions.setPermissions(setOf(OWNER_EXECUTE))
        try {
            assertEquals(1, PathDocuments().index(document, LocalChapterIndexer()).pages.size)
        } finally {
            permissions.setPermissions(original)
        }
    }

    @Test
    fun boundFileReplacedByALinkIsNotFound() = withDirectory { root ->
        val chapter = archive(root.resolve("Original/Chapter 42.cbz"))
        val reference = PathDocuments.describe(chapter).reference
        val documents = PathDocuments()
        assertNotNull(documents.locate(reference, null, isFolder = false))

        val elsewhere = archive(root.resolve("Elsewhere/Chapter 42.cbz"))
        Files.delete(chapter)
        Files.createSymbolicLink(chapter, elsewhere)

        assertNull(documents.locate(reference, null, isFolder = false))
    }

    @Test
    fun boundFolderReachedThroughALinkedParentIsNotFound() = withDirectory { root ->
        val chapter = Files.createDirectories(root.resolve("Series/Ch. 1"))
        Files.write(chapter.resolve("1.png"), png(4, 4))
        val reference = PathDocuments.describe(chapter).reference
        val documents = PathDocuments()
        assertNotNull(documents.locate(reference, null, isFolder = true))

        val other = Files.createDirectories(root.resolve("Other/Ch. 1"))
        Files.write(other.resolve("1.png"), png(4, 4))
        Files.move(root.resolve("Series"), root.resolve("Series moved"))
        Files.createSymbolicLink(root.resolve("Series"), root.resolve("Other"))

        assertNull(documents.locate(reference, null, isFolder = true))
    }

    @Test
    fun nameInFolderComesFromTheReferencesAloneAndOnlyForDirectChildren() = withDirectory { root ->
        val selected = PathDocuments.describe(Files.createDirectories(root.resolve("Selected")))
        val documents = PathDocuments()
        fun nameOf(path: Path) = documents.nameInFolder(selected, path.toString())

        assertEquals("Gone.cbz", nameOf(root.resolve("Selected/Gone.cbz")))
        assertEquals("Gone folder", nameOf(root.resolve("Selected/Gone folder")))
        assertNull(nameOf(root.resolve("Selected/Sub/Deeper.cbz")))
        assertNull(nameOf(root.resolve("Selected 2/One.cbz")))
        assertNull(nameOf(root.resolve("SelectedOne.cbz")))
        assertNull(nameOf(root.resolve("Selected")))
        assertNull(nameOf(root))
        assertNull(nameOf(root.root))
        assertNull(documents.nameInFolder(selected, "content://provider/document/Selected%2FGone.cbz"))
    }
}
