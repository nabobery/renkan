package app.renkan.library.index

import app.renkan.library.index.TestImages.png
import app.renkan.library.storage.ChapterImportOutcome.Created
import app.renkan.library.storage.ChapterImportOutcome.Revised
import app.renkan.library.storage.ChapterImportOutcome.Unchanged
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PublicationDate
import app.renkan.library.storage.contents
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Indexes generated chapter files, imports them, reopens the library and compares with the files. */
class IndexImportRoundTripTest {

    private val august2021 = FileTime.fromMillis(1_629_115_200_000)
    private val comicInfo = TestZip.Entry(
        "ComicInfo.xml",
        "<ComicInfo><Year>2003</Year><Month>2</Month><Day>5</Day></ComicInfo>".encodeToByteArray(),
    )

    private class Chapters(val folder: Path, val stored: Path, val deflated: Path)

    private fun write(directory: Path, page9: ByteArray = MixedChapter.bytesOf("page-9.png")): Chapters {
        val files = MixedChapter.files.map { (name, bytes) -> name to if (name == "page-9.png") page9 else bytes }
        val folder = directory.resolve("Ch. 1 Mixed pages")
        Files.createDirectories(folder)
        files.filter { it.first != MixedChapter.NFD }.forEach { (name, bytes) -> Files.write(folder.resolve(name), bytes) }
        val stored = directory.resolve("Ch. 2 Mixed pages.cbz")
        val deflated = directory.resolve("Ch. 2 Mixed pages, deflated.cbz")
        Files.write(stored, TestZip.archive(files.map { (name, bytes) -> TestZip.Entry(name, bytes) } + comicInfo))
        Files.write(deflated, TestZip.archive(files.map { (name, bytes) -> TestZip.Entry(name, bytes, TestZip.DEFLATED) } + comicInfo))
        listOf(folder, stored, deflated).forEach { Files.setLastModifiedTime(it, august2021) }
        return Chapters(folder, stored, deflated)
    }

    private suspend fun indexed(chapters: Chapters): LocalEditionImport {
        val indexer = LocalChapterIndexer()
        return LocalEditionImport(
            seriesTitle = "Renkan Fixture - Reader Cases",
            editionName = null,
            containerReference = chapters.folder.parent.toString(),
            chapters = listOf(
                indexer.indexFolder(chapters.folder.toRealPath()).toImport(chapters.folder.toString(), "1", null),
                indexer.indexArchive(chapters.stored).toImport(chapters.stored.toString(), "2", null),
                indexer.indexArchive(chapters.deflated).toImport(chapters.deflated.toString(), "2", "deflated"),
            ),
        )
    }

    private fun LibraryReader.currentPages(): List<List<PageReference>> {
        val edition = editions(series().single().id).single()
        return chapters(edition.id).map { manifestRevisions(it.id).last().pages }
    }

    @Test
    fun indexedChaptersSurviveImportAndReopenExactly() = libraryTest { path ->
        val edition = indexed(write(Path(path).parent))
        val first = withLibrary(path) { db -> db.write { it.importEdition(edition) } }
        val chapters = edition.chapters.map { Path(it.fileReference) }

        withLibrary(path) { db ->
            val (folder, stored, deflated) = db.read { it.currentPages() }
            val sourceNames = MixedChapter.files.map { it.first } + comicInfo.name
            for (page in stored) {
                assertEquals(sourceNames[page.sourceOrdinal!!], page.entryName)
                assertEquals(sha256(MixedChapter.bytesOf(page.entryName)), page.contentSha256)
            }
            assertEquals(MixedChapter.readingOrder, stored.map { it.entryName })
            assertEquals(stored.map { it.copy(id = PageId("")) }, deflated.map { it.copy(id = PageId("")) })
            assertEquals(MixedChapter.readingOrder - MixedChapter.NFD, folder.map { it.entryName })
            assertEquals(listOf("page-7.png", "page-8.png"), stored.filter { it.failure != null }.map { it.entryName })

            val revisions = db.read { reader -> first.chapters.map { reader.manifestRevisions(it.chapterId).single() } }
            assertEquals(listOf(null, PublicationDate(2003, 2, 5), PublicationDate(2003, 2, 5)), revisions.map { it.publicationDate })
            val times = db.read { reader -> chapters.map { reader.localFileBinding(it.toString())?.fileModifiedAt } }
            assertEquals(List(3) { Instant.fromEpochMilliseconds(august2021.toMillis()) }, times)
        }
        assertEquals(List(3) { Created }, first.chapters.map { it.outcome })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun sameBytesKeepIdentitiesAndReplacedBytesAddARevision() = libraryTest { path ->
        val directory = Path(path).parent
        val chapters = write(directory)
        suspend fun import() = indexed(chapters).let { edition -> withLibrary(path) { db -> db.write { it.importEdition(edition) } } }
        import()
        val before = withLibrary(path) { it.contents() }

        listOf(chapters.folder, chapters.stored, chapters.deflated).forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(1_797_155_011_000)) }
        val touched = import()
        val afterTouch = withLibrary(path) { it.contents() }

        write(directory, page9 = png(800, 1200, "replacement page 9"))
        val replaced = import()

        assertEquals(List(3) { Unchanged }, touched.chapters.map { it.outcome })
        assertEquals(before.filterNot { it.startsWith("binding") }, afterTouch.filterNot { it.startsWith("binding") })
        assertEquals(List(3) { Revised }, replaced.chapters.map { it.outcome })
        withLibrary(path) { db ->
            assertTrue(db.contents().containsAll(before.filter { it.trimStart().startsWith("page") }), "Earlier page references are kept")
            val revisions = db.read { reader -> replaced.chapters.map { reader.manifestRevisions(it.chapterId) } }
            revisions.forEach { chapterRevisions ->
                assertEquals(listOf(1, 2), chapterRevisions.map { it.revision })
                val changed = chapterRevisions[0].pages.zip(chapterRevisions[1].pages).filter { (old, new) -> old.contentSha256 != new.contentSha256 }
                assertEquals(listOf("page-9.png"), changed.map { it.second.entryName })
            }
        }
    }
}
