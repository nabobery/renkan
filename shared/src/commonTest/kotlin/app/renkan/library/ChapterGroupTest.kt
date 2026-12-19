package app.renkan.library

import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ManifestRevisionId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which chapters of a title linked to a source can open, and how moving to a neighbour and opening
 * from the history skip the ones that cannot.
 */
class ChapterGroupTest {

    private fun chapter(id: String, group: ChapterGroup?, hasPages: Boolean = false) = LibraryChapter(
        id = ChapterId(id),
        title = "Chapter $id",
        pageCount = if (hasPages) 1 else 0,
        failedPages = 0,
        availability = ChapterAvailability.Unchecked,
        revision = if (hasPages) ManifestRevisionId("r-$id") else null,
        group = group,
    )

    private fun edition(vararg chapters: LibraryChapter, fromSource: Boolean = true) =
        LibraryEdition(EditionId("e"), "Title", editionName = null, chapters = chapters.toList(), sourceName = if (fromSource) "Source" else null)

    private fun state(vararg editions: LibraryEdition, readsSources: Boolean = true) =
        LibraryState(loaded = true, editions = editions.toList(), readsSources = readsSources)

    @Test
    fun onlyAListedChapterOpens() {
        val listed = chapter("listed", ChapterGroup.Listed, hasPages = true)
        val dropped = chapter("dropped", ChapterGroup.NoLongerListed, hasPages = true)
        val onlyInTheBackup = chapter("backup", ChapterGroup.FromImportOnly, hasPages = true)
        val target = edition(listed, dropped, onlyInTheBackup)
        val library = state(target)

        assertTrue(library.canOpen(target, listed))
        // A page count alone doesn't open a chapter the source dropped, and nothing can ask for it.
        assertFalse(library.canOpen(target, dropped))
        assertFalse(library.canOpen(target, onlyInTheBackup))
    }

    @Test
    fun aListedChapterWithoutPagesOpensWhenItsSourceCanBeAsked() {
        val listed = chapter("listed", ChapterGroup.Listed)
        val target = edition(listed)

        assertTrue(state(target).canOpen(target, listed))
        assertFalse(state(target, readsSources = false).canOpen(target, listed))
        assertFalse(state(edition(listed, fromSource = false)).let { it.canOpen(it.editions.single(), listed) })
    }

    @Test
    fun aChapterThatCannotOpenIsNoNeighbour() {
        val first = chapter("first", ChapterGroup.Listed, hasPages = true)
        val dropped = chapter("dropped", ChapterGroup.NoLongerListed, hasPages = true)
        val onlyInTheBackup = chapter("backup", ChapterGroup.FromImportOnly, hasPages = true)
        val last = chapter("last", ChapterGroup.Listed, hasPages = true)
        val library = state(edition(first, dropped, onlyInTheBackup, last))

        // Moving on skips the two in the middle, in both directions.
        assertEquals(last.id, library.adjacentChapter(first.id, forward = true)?.id)
        assertEquals(first.id, library.adjacentChapter(last.id, forward = false)?.id)
        assertEquals(last.id, library.adjacentChapter(dropped.id, forward = true)?.id)
        assertEquals(first.id, library.adjacentChapter(onlyInTheBackup.id, forward = false)?.id)
        // The end of the chapters has no neighbour, which is what the history checks too.
        assertEquals(null, library.adjacentChapter(last.id, forward = true))
    }

    @Test
    fun aChapterWithoutAGroupOpensAsItDidBefore() {
        val withPages = chapter("with-pages", group = null, hasPages = true)
        val fromSource = chapter("from-source", group = null)
        val local = chapter("local", group = null)
        val target = edition(withPages, fromSource)
        val localEdition = edition(local, fromSource = false)

        assertTrue(state(target).canOpen(target, withPages))
        assertTrue(state(target).canOpen(target, fromSource))
        assertFalse(state(localEdition).canOpen(localEdition, local))
        assertEquals(fromSource.id, state(target).adjacentChapter(withPages.id, forward = true)?.id)
    }
}
