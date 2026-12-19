package app.renkan.library.storage

import app.renkan.library.storage.SourceLinkFixture.at
import app.renkan.library.storage.SourceLinkFixture.book
import app.renkan.library.storage.SourceLinkFixture.later
import app.renkan.library.storage.SourceLinkFixture.linkWrite
import app.renkan.library.storage.SourceLinkFixture.series
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What Read or Add finds before it stores a new edition of a title a backup has: the imported titles
 * it may offer to link, with the collection's number and its first import day, and nothing about the
 * ones it must not mention.
 */
class BrowseMatchStorageTest {

    private fun chapters() = listOf(
        SourceLinkFixture.chapter(book("B1"), reading = ImportedReadingFacts(isRead = true)),
        SourceLinkFixture.chapter(book("B2")),
    )

    /** A library of one imported title, and two profiles of one source. */
    private suspend fun seeded(path: String, added: Boolean = false): Pair<EditionId, List<SourceInstanceId>> {
        val edition = SourceLinkFixture.restore(path, listOf(SourceLinkFixture.title(added = added, chapters = chapters()))).getValue(series)
        return edition to SourceLinkFixture.addSources(path)
    }

    private suspend fun matches(path: String, source: SourceInstanceId, seriesKey: String = series): List<ImportedSeriesMatch> =
        withLibrary(path) { db -> db.read { it.imports.seriesMatches(source, seriesKey) } }

    @Test
    fun aTitleThatShowsNowCouldBeLinked() = libraryTest { path ->
        val (edition, sources) = seeded(path)

        assertEquals(
            listOf(ImportedSeriesMatch(edition, ImportFixture.collection, collectionNumber = 1, firstImported = at)),
            matches(path, sources[0]),
        )
        // A title in the library counts as much as one outside it.
        assertEquals(1, matches(path, sources[1]).size)
    }

    @Test
    fun aCollectionThatFollowsAnotherSourceIsNotOffered() = libraryTest { path ->
        val (edition, sources) = seeded(path)
        withLibrary(path) { db ->
            val ticket = db.read { it.remote.sourceTicket(sources[0]) }
            db.write {
                it.remote.linkImportedEdition(
                    it.linkWrite(ticket, edition, ImportFixture.collection, SourceLinkFixture.listing(chapters().map { chapter -> chapter.facts.key })),
                )
            }
        }

        // It follows the first profile, so neither profile offers it: the series is that source's already.
        assertEquals(emptyList(), matches(path, sources[0]))
        assertEquals(emptyList(), matches(path, sources[1]))
    }

    @Test
    fun twoCollectionsAreReportedWithTheirNumberAndFirstImport() = libraryTest { path ->
        seeded(path)
        SourceLinkFixture.addSecondCollection(path, seriesKey = series, chapterKeys = listOf(book("B1")))
        val sources = withLibrary(path) { db -> db.read { it.remote.sources() } }.map { it.id }

        val found = matches(path, sources[0])

        assertEquals(listOf(ImportFixture.collection, ImportCollectionId("second")), found.map { it.collection })
        assertEquals(listOf(1, 2), found.map { it.collectionNumber })
        assertEquals(listOf(at, later), found.map { it.firstImported })
    }

    @Test
    fun aHiddenOrRemovedMatchIsNotReturned() = libraryTest { path ->
        val source = SourceLinkFixture.addSources(path)[0]
        // Nothing was imported, so there is nothing to offer.
        assertEquals(emptyList(), matches(path, source))

        // One title of the series is hidden, and another, of another collection, was removed.
        val private = ImportedCategoryFacts("Private", order = 0, id = null, flags = 0, isHidden = true)
        SourceLinkFixture.restore(
            path,
            listOf(SourceLinkFixture.title(chapters = chapters(), categories = setOf(0), mustStayHidden = true).copy(shownTitle = "Hidden title")),
            categories = listOf(private),
        )
        SourceLinkFixture.addSecondCollection(path, seriesKey = series, chapterKeys = listOf(book("B1")))
        rawExecute(path, "UPDATE edition SET removed_at = 1 WHERE id = 'second-edition'")

        // Neither the hidden nor the removed title is named, so the answer is the one with no import.
        assertEquals(emptyList(), matches(path, source))
    }

    @Test
    fun anEditionOfThatSourceThatHoldsTheSeriesHidesTheOffer() = libraryTest { path ->
        val (edition, sources) = seeded(path)
        for (state in listOf("member", "only read", "removed", "hidden", "another edition key")) {
            SourceLinkFixture.seedOwner(path, sources[0], state)

            // A link would be refused, so Read or Add has nothing to ask about.
            assertEquals(emptyList<ImportedSeriesMatch>(), matches(path, sources[0]), state)

            rawExecute(path, "DELETE FROM remote_edition WHERE edition_id = 'owner'")
        }
        assertEquals(edition, matches(path, sources[0]).single().editionId)
    }

    @Test
    fun anotherSourceIDOrSeriesKeyIsNotAMatch() = libraryTest { path ->
        val (_, sources) = seeded(path)

        // The title names 6400, so the source with another ID has no title of its own, and so does another series.
        assertEquals(emptyList(), matches(path, sources[2]))
        assertEquals(emptyList(), matches(path, sources[0], seriesKey = "$series/other"))
    }

    @Test
    fun aTitleWithAFileIsNotOffered() = libraryTest { path ->
        val (edition, sources) = seeded(path)
        val chapter = withLibrary(path) { db -> db.read { reader -> reader.imports.chapters(edition).first().chapterId } }

        // A link would change the pages of a title read from a file, so Read or Add is offered nothing.
        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('bound', 'local/kept', '${chapter.value}')")
        assertEquals(emptyList(), matches(path, sources[0]))

        rawExecute(path, "DELETE FROM local_file_binding WHERE id = 'bound'")
        assertEquals(listOf(edition), matches(path, sources[0]).map { it.editionId })

        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('held', 'local/folder', '${edition.value}')")
        assertEquals(emptyList(), matches(path, sources[0]))
    }
}
