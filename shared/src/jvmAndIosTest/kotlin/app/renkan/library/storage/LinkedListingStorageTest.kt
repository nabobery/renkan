package app.renkan.library.storage

import app.renkan.library.storage.SourceLinkFixture.book
import app.renkan.library.storage.SourceLinkFixture.later
import app.renkan.library.storage.SourceLinkFixture.series
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a title linked to a source lists its chapters: the ones the source lists now, then the ones it
 * listed before, then the ones only the backup has. Each group says which it is.
 */
class LinkedListingStorageTest {

    private fun chapters() = listOf(
        SourceLinkFixture.chapter(book("B1"), reading = ImportedReadingFacts(isRead = true)),
        SourceLinkFixture.chapter(book("B2"), reading = ImportedReadingFacts(isBookmarked = true)),
        SourceLinkFixture.chapter(book("B3"), history = ImportedHistoryFacts(1_600_000_000_000, null)),
    )

    private fun listing(vararg keys: String) = SourceLinkFixture.listing(keys.toList())

    /** A library of one title, linked to a source with [first] listed. Returns the edition. */
    private suspend fun linked(path: String, vararg first: String): EditionId {
        val edition = SourceLinkFixture.restore(path, listOf(SourceLinkFixture.title(chapters = chapters()))).getValue(series)
        val source = SourceLinkFixture.addSources(path)[0]
        withLibrary(path) { db ->
            val ticket = db.read { it.remote.sourceTicket(source) }
            db.write { it.remote.linkImportedEdition(SourceLinkWrite(ticket, edition, ImportFixture.collection, listing(*first), later)) }
        }
        return edition
    }

    private suspend fun refresh(path: String, edition: EditionId, vararg keys: String) = withLibrary(path) { db ->
        val ticket = db.write { it.remote.beginRefresh(edition) }
        db.write { it.remote.refreshEdition(ticket, listing(*keys), later) }
    }

    private suspend fun rows(path: String, edition: EditionId): List<ListedChapter> =
        withLibrary(path) { db -> db.read { it.display.linkedChapters(edition) } }

    /** The keys of the chapters as the library lists them, in that order. */
    private suspend fun order(path: String, edition: EditionId): List<String> = withLibrary(path) { db ->
        db.read { reader ->
            val keys = reader.remote.remoteChapters(edition).associate { it.chapterId to it.key } +
                reader.imports.chapters(edition).associate { it.chapterId to it.facts.key }
            reader.display.linkedChapters(edition).map { keys.getValue(it.id) }
        }
    }

    @Test
    fun listedChaptersComeFirstInTheSourcesOrder() = libraryTest { path ->
        val edition = linked(path, book("B2"), book("B1"))

        assertEquals(listOf(book("B2"), book("B1"), book("B3")), order(path, edition))
        assertEquals(
            listOf(ChapterGroup.Listed, ChapterGroup.Listed, ChapterGroup.FromImportOnly),
            rows(path, edition).map { it.group },
        )
        assertEquals(listOf(true, true, true), rows(path, edition).map { it.imported })
    }

    @Test
    fun chaptersTheSourceDroppedComeNextByTheirLastPlace() = libraryTest { path ->
        val edition = linked(path, book("B1"), book("B2"), book("B3"))

        refresh(path, edition, book("B4"))

        assertEquals(
            listOf(ChapterGroup.Listed, ChapterGroup.NoLongerListed, ChapterGroup.NoLongerListed, ChapterGroup.NoLongerListed),
            rows(path, edition).map { it.group },
        )
        assertEquals(listOf(book("B4"), book("B1"), book("B2"), book("B3")), order(path, edition))
        // Each keeps the place it last had.
        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(
                    listOf(0, 1, 2),
                    reader.remote.remoteChapters(edition).filter { !it.listed }.sortedBy { it.key }.map { it.position },
                )
            }
        }
    }

    @Test
    fun chaptersOnlyTheBackupHasComeLastInImportedOrder() = libraryTest { path ->
        val edition = linked(path, book("B2"))

        assertEquals(
            listOf(ChapterGroup.Listed, ChapterGroup.FromImportOnly, ChapterGroup.FromImportOnly),
            rows(path, edition).map { it.group },
        )
        // In the order the backup stated, which is the order an unlinked title lists them.
        assertEquals(listOf(book("B2"), book("B1"), book("B3")), order(path, edition))
    }

    @Test
    fun theGroupsCoverEveryChapterOnce() = libraryTest { path ->
        val edition = linked(path, book("B1"), book("B2"))
        refresh(path, edition, book("B1"), book("B5"))
        refresh(path, edition, book("B2"), book("B1"))

        val listed = rows(path, edition)

        assertEquals(listed.map { it.id }.distinct().size, listed.size)
        assertEquals(
            withLibrary(path) { db -> db.read { reader -> reader.chapters(edition).map { it.id } }.toSet() },
            listed.map { it.id }.toSet(),
        )
        // The groups follow each other in the order they are labelled.
        val positions = listed.map { chapter -> ChapterGroup.entries.indexOf(chapter.group!!) }
        assertEquals(positions.sorted(), positions)
    }

    @Test
    fun aChapterTheSourceAddedIsNotImported() = libraryTest { path ->
        val edition = linked(path, book("B1"))
        refresh(path, edition, book("B1"), book("B5"))

        val added = rows(path, edition).single { !it.imported }

        assertEquals(ChapterGroup.Listed, added.group)
        assertEquals(listOf(book("B1"), book("B5"), book("B2"), book("B3")), order(path, edition))
        assertEquals(ChapterGroup.Listed, rows(path, edition).first { it.imported }.group)
    }

    @Test
    fun aDroppedChapterKeepsItsKeyAndPlace() = libraryTest { path ->
        val edition = linked(path, book("B1"), book("B2"))
        val third = withLibrary(path) { db -> db.read { reader -> reader.imports.chapters(edition).single { it.facts.key == book("B3") }.chapterId } }
        assertNull(withLibrary(path) { db -> db.read { reader -> reader.remote.remoteChapters(edition).singleOrNull { it.key == book("B3") } } })
        val first = withLibrary(path) { db -> db.read { reader -> reader.imports.chapters(edition).single { it.facts.key == book("B1") }.chapterId } }

        refresh(path, edition, book("B2"))

        withLibrary(path) { db ->
            db.read { reader ->
                val dropped = reader.remote.remoteChapters(edition).single { it.key == book("B1") }
                assertEquals(first, dropped.chapterId)
                assertFalse(dropped.listed)
                assertEquals(0, dropped.position)
            }
        }
        assertEquals(
            listOf(ChapterGroup.Listed, ChapterGroup.NoLongerListed, ChapterGroup.FromImportOnly),
            rows(path, edition).map { it.group },
        )
        // A chapter only the backup has keeps no record of the source at all.
        assertNull(withLibrary(path) { db -> db.read { reader -> reader.remote.remoteChapters(edition).singleOrNull { it.chapterId == third } } })
    }
}
