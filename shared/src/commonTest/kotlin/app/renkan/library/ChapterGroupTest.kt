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

    private fun chapter(
        id: String,
        group: ChapterGroup?,
        hasPages: Boolean = false,
        download: ChapterDownload? = null,
        unlisted: Boolean = group == ChapterGroup.NoLongerListed,
    ) = LibraryChapter(
        id = ChapterId(id),
        title = "Chapter $id",
        pageCount = if (hasPages) 1 else 0,
        failedPages = 0,
        availability = ChapterAvailability.Unchecked,
        revision = if (hasPages) ManifestRevisionId("r-$id") else null,
        group = group,
        download = download,
        unlisted = unlisted,
    )

    private fun edition(vararg chapters: LibraryChapter, fromSource: Boolean = true) =
        LibraryEdition(EditionId("e"), "Title", editionName = null, chapters = chapters.toList(), sourceName = if (fromSource) "Source" else null)

    private fun state(vararg editions: LibraryEdition, readsSources: Boolean = true) =
        LibraryState(loaded = true, editions = editions.toList(), readsSources = readsSources)

    @Test
    fun withoutSourcesNeighboursSkipOnlyWithinLinkedTitlesAndStillOpenFilesAndCompleteDownloads() {
        val file = chapter("file", ChapterGroup.Listed, hasPages = true).copy(hasFile = true)
        val partial = chapter("partial", ChapterGroup.Listed, hasPages = true, download = ChapterDownload.Partial)
        val complete = chapter("complete", ChapterGroup.Listed, hasPages = true, download = ChapterDownload.Complete)
        val linked = state(edition(file, partial, complete), readsSources = false)
        assertEquals(complete, linked.adjacentChapter(file.id, forward = true))
        assertEquals(file, linked.adjacentChapter(complete.id, forward = false))
        val ordinary = state(edition(file, partial.copy(group = null), complete), readsSources = false)
        assertEquals(null, ordinary.adjacentChapter(file.id, forward = true))
        assertEquals(null, ordinary.adjacentChapter(complete.id, forward = false))
        assertEquals(partial, linked.copy(readsSources = true).adjacentChapter(file.id, forward = true))
    }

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

    @Test
    fun aChapterItsSourceStoppedListingOpensOnlyFromACompleteDownload() {
        val complete = chapter("complete", ChapterGroup.NoLongerListed, hasPages = true, download = ChapterDownload.Complete)
        val partial = chapter("partial", ChapterGroup.NoLongerListed, hasPages = true, download = ChapterDownload.Partial)
        val target = edition(complete, partial)

        assertTrue(state(target).canOpen(target, complete))
        // The pages a partial download lacks would have to come from a source that no longer lists the chapter.
        assertFalse(state(target).canOpen(target, partial))
        // A download asks no source, so it opens also where sources can't be read.
        assertTrue(state(target, readsSources = false).canOpen(target, complete))
    }

    @Test
    fun aCompleteDownloadOfADroppedChapterIsANeighbourAndOpensOutsideTheLibrary() {
        val first = chapter("first", ChapterGroup.Listed, hasPages = true)
        val downloaded = chapter("downloaded", ChapterGroup.NoLongerListed, hasPages = true, download = ChapterDownload.Complete)
        val dropped = chapter("dropped", ChapterGroup.NoLongerListed, hasPages = true)
        val last = chapter("last", ChapterGroup.Listed, hasPages = true)
        val library = state(edition(first, downloaded, dropped, last))

        assertEquals(downloaded.id, library.adjacentChapter(first.id, forward = true)?.id)
        assertEquals(last.id, library.adjacentChapter(downloaded.id, forward = true)?.id)
        assertEquals(downloaded.id, library.adjacentChapter(last.id, forward = false)?.id)
        // Outside the library, only a linked title has groups, and the same rule decides.
        assertTrue(library.canOpen(downloaded, fromSource = true))
        assertFalse(library.canOpen(dropped, fromSource = true))
        assertFalse(library.canOpen(chapter("backup", ChapterGroup.FromImportOnly, download = ChapterDownload.Complete), fromSource = true))
    }

    @Test
    fun aChapterOfASourceOpensWhenItsSourceCanBeReadOrFromACompleteDownload() {
        val listed = chapter("listed", group = null, hasPages = true)
        val listedPartial = chapter("listed-partial", group = null, hasPages = true, download = ChapterDownload.Partial)
        val unlisted = chapter("unlisted", group = null, hasPages = true, unlisted = true)
        val unlistedPartial = chapter("unlisted-partial", group = null, hasPages = true, download = ChapterDownload.Partial, unlisted = true)
        val unlistedComplete = chapter("unlisted-complete", group = null, hasPages = true, download = ChapterDownload.Complete, unlisted = true)
        val target = edition(listed, listedPartial, unlisted, unlistedPartial, unlistedComplete)

        assertTrue(state(target).canOpen(target, listed))
        assertTrue(state(target).canOpen(target, listedPartial))
        // Pages the library knows still come from the source, which no longer lists the chapter.
        assertFalse(state(target).canOpen(target, unlisted))
        assertFalse(state(target).canOpen(target, unlistedPartial))
        assertTrue(state(target).canOpen(target, unlistedComplete))
        // Where sources can't be read, only a complete download opens a chapter of one.
        val offline = state(target, readsSources = false)
        assertFalse(offline.canOpen(target, listed))
        assertFalse(offline.canOpen(target, listedPartial))
        assertTrue(offline.canOpen(target, unlistedComplete))
        assertFalse(offline.canOpen(target, chapter("linked", ChapterGroup.Listed, hasPages = true)))
        assertEquals(unlistedComplete.id, state(target).adjacentChapter(unlistedPartial.id, forward = true)?.id)
        // A file linked to a chapter of a source opens from its pages, as any file does.
        val linkedFile = chapter("file", group = null, hasPages = true, unlisted = true).copy(hasFile = true)
        assertTrue(state(edition(linkedFile), readsSources = false).let { it.canOpen(it.editions.single(), linkedFile) })
        // A file's chapter opens from its pages wherever it is.
        val local = chapter("local", group = null, hasPages = true)
        val localEdition = edition(local, fromSource = false)
        assertTrue(state(localEdition, readsSources = false).canOpen(localEdition, local))
    }
}
