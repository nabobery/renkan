package app.renkan.library.storage

import app.renkan.library.downloads.NextUnread
import app.renkan.library.storage.SourceLinkFixture.book
import app.renkan.library.storage.SourceLinkFixture.linkWrite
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
    private suspend fun linked(path: String, vararg first: String, imported: List<ChapterRestore> = chapters()): EditionId {
        val edition = SourceLinkFixture.restore(path, listOf(SourceLinkFixture.title(chapters = imported))).getValue(series)
        val source = SourceLinkFixture.addSources(path)[0]
        withLibrary(path) { db ->
            val ticket = db.read { it.remote.sourceTicket(source) }
            db.write { it.remote.linkImportedEdition(it.linkWrite(ticket, edition, ImportFixture.collection, listing(*first))) }
        }
        return edition
    }

    private suspend fun refresh(path: String, edition: EditionId, vararg keys: String) = withLibrary(path) { db ->
        val ticket = db.write { it.remote.beginRefresh(edition) }
        db.write { it.remote.refreshEdition(ticket, listing(*keys), later) }
    }

    private suspend fun rows(path: String, edition: EditionId): List<ListedChapter> =
        withLibrary(path) { db -> db.read { it.display.linkedChapters(edition) } }

    /** The key of each chapter of [edition], by the id the library gives it. */
    private suspend fun keys(path: String, edition: EditionId): Map<ChapterId, String> = withLibrary(path) { db ->
        db.read { reader ->
            reader.remote.remoteChapters(edition).associate { it.chapterId to it.key } +
                reader.imports.chapters(edition).associate { it.chapterId to it.facts.key }
        }
    }

    /** The keys of the chapters as the library lists them, in that order. */
    private suspend fun order(path: String, edition: EditionId): List<String> {
        val keys = keys(path, edition)
        return rows(path, edition).map { keys.getValue(it.id) }
    }

    /** A library of one title inside it and one outside, both linked to one source. */
    private suspend fun linkedOutside(path: String, vararg first: String): EditionId {
        val outside = "$series/outside"
        val editions = SourceLinkFixture.restore(
            path,
            listOf(
                SourceLinkFixture.title(chapters = chapters()),
                SourceLinkFixture.title(seriesKey = outside, shown = "Outside title", added = false, chapters = chapters()),
            ),
        )
        val edition = editions.getValue(outside)
        val source = SourceLinkFixture.addSources(path)[0]
        withLibrary(path) { db ->
            val ticket = db.read { it.remote.sourceTicket(source) }
            db.write { writer ->
                val collection = ImportFixture.collection
                writer.remote.linkImportedEdition(writer.linkWrite(ticket, editions.getValue(series), collection, listing(book("B1"))))
                writer.remote.linkImportedEdition(
                    writer.linkWrite(ticket, edition, collection, SourceLinkFixture.listing(first.toList(), seriesKey = outside)),
                )
            }
        }
        return edition
    }

    @Test
    fun importedPartialProgressDoesNotMakeAChapterRead() = libraryTest { path ->
        val partial = SourceLinkFixture.chapter(book("B1"), reading = ImportedReadingFacts(isRead = false, lastPage = 5))
        val edition = linked(path, book("B1"), imported = listOf(partial))
        val chapter = keys(path, edition).keys.single()
        withLibrary(path) { db ->
            assertEquals(listOf(chapter), db.read { NextUnread.pick(it.downloads.candidates(edition), 1) })
        }
    }

    @Test
    fun queueFallsBackToTheNumberOrChapterWhenImportedLabelsAreBlank() = libraryTest { path ->
        val numbered = ChapterRestore(ImportedChapterFacts(book("B1"), name = ""), shownNumber = "1", shownTranslation = " ")
        val unnamed = ChapterRestore(ImportedChapterFacts(book("B2"), name = " "), shownNumber = " ", shownTranslation = "")
        val edition = linked(path, book("B1"), book("B2"), imported = listOf(numbered, unnamed))
        val ids = rows(path, edition).map { it.id }
        withLibrary(path) { db ->
            val requests = db.write { it.downloads.enqueue(ids, DownloadOrigin.Person, later) }
            val details = db.read { it.display.downloadDetails(null) }
            assertEquals(listOf("Chapter 1", "Chapter"), requests.map { details.getValue(it.id).chapter })
        }
    }

    @Test
    fun queueUsesTheSameChapterNameAsTheLinkedListing() = libraryTest { path ->
        val edition = linked(path, book("B2"))
        val chapter = rows(path, edition).first()
        withLibrary(path) { db ->
            db.write { it.downloads.enqueue(listOf(chapter.id), DownloadOrigin.Person, later) }
            assertEquals(chapter.name, db.read { it.display.downloadDetails(null).values.single().chapter })
        }
    }

    @Test
    fun onlyListedChaptersWithoutActiveReadingClaimsAreNext() = libraryTest { path ->
        val edition = linked(path, book("B1"), book("B2"), book("B3"))
        refresh(path, edition, book("B1"), book("B3"))
        val byKey = keys(path, edition).entries.associate { it.value to it.key }
        val first = byKey.getValue(book("B1"))
        val third = byKey.getValue(book("B3"))
        withLibrary(path) { db ->
            suspend fun next() = db.read { NextUnread.pick(it.downloads.candidates(edition), 5) }
            assertEquals(listOf(third), next())
            db.write { it.imports.discardReading(first, 0) }
            assertEquals(listOf(first, third), next())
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
        // A last order unlike the order they were stored in, so only their last places can give it.
        refresh(path, edition, book("B3"), book("B1"), book("B2"))

        refresh(path, edition, book("B4"))

        assertEquals(
            listOf(ChapterGroup.Listed, ChapterGroup.NoLongerListed, ChapterGroup.NoLongerListed, ChapterGroup.NoLongerListed),
            rows(path, edition).map { it.group },
        )
        assertEquals(listOf(book("B4"), book("B3"), book("B1"), book("B2")), order(path, edition))
        // Each keeps the place it last had.
        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(
                    mapOf(book("B3") to 0, book("B1") to 1, book("B2") to 2),
                    reader.remote.remoteChapters(edition).filter { !it.listed }.associate { it.key to it.position },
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
    fun aChapterTheSourceAddedHasNoImportedFacts() = libraryTest { path ->
        val edition = linked(path, book("B1"))
        refresh(path, edition, book("B1"), book("B5"))

        val linked = rows(path, edition)
        val added = withLibrary(path) { db ->
            db.read { reader ->
                val fromBackup = reader.imports.chapters(edition).map { it.chapterId }.toSet()
                linked.single { it.id !in fromBackup }
            }
        }

        assertEquals(ChapterGroup.Listed, added.group)
        assertEquals(listOf(book("B1"), book("B5"), book("B2"), book("B3")), order(path, edition))
        // Every chapter of the title is redacted as the title is, because the backup gave it its origin.
        assertEquals(listOf(true, true, true, true), linked.map { it.imported })
        // Only the chapters the backup listed have facts of their own.
        withLibrary(path) { db -> db.read { reader -> assertNull(reader.imports.chapters(edition).singleOrNull { it.chapterId == added.id }) } }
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

    @Test
    fun historyNeedsNoSourceForAChapterWithAFileBinding() = libraryTest { path ->
        val edition = linked(path, book("B3"))
        val chapter = keys(path, edition).entries.single { it.value == book("B3") }.key
        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('bound', 'local/kept', '${chapter.value}')")

        val row = withLibrary(path) { db -> db.read { it.display.history(10, includeHidden = true).single() } }
        assertEquals(chapter, row.chapterId)
        assertNull(row.unlisted)
    }

    @Test
    fun historySaysWhichChaptersCanOpen() = libraryTest { path ->
        val edition = linked(path, book("B1"), book("B2"))
        val ids = keys(path, edition)
        val byKey = ids.entries.associate { (id, key) -> key to id }
        rawExecute(
            path,
            "INSERT INTO reading_history (chapter_id, read_at) VALUES ('${byKey.getValue(book("B1")).value}', 1700000000000)",
            "INSERT INTO reading_history (chapter_id, read_at) VALUES ('${byKey.getValue(book("B2")).value}', 1650000000000)",
        )
        refresh(path, edition, book("B1"))
        // The chapter the source dropped keeps the page count it had.
        rawExecute(path, "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('kept', '${byKey.getValue(book("B2")).value}', 1)")

        val history = withLibrary(path) { db -> db.read { reader -> reader.display.history(10, includeHidden = true) } }

        assertEquals(listOf(book("B1"), book("B2"), book("B3")), history.map { ids.getValue(it.chapterId) })
        // The chapter the source lists now opens without pages, and the two that cannot open are named apart.
        assertEquals(listOf(false, true, null), history.map { it.unlisted })
        assertEquals(listOf(false, true, true), history.map { it.disconnected })
        assertEquals(1, withRawConnection(path) { it.long("SELECT count(*) FROM manifest_revision WHERE chapter_id = '${byKey.getValue(book("B2")).value}'") })
    }

    @Test
    fun outsideDetailsFollowTheSourcesOrder() = libraryTest { path ->
        val edition = linkedOutside(path, book("B5"), book("B1"))

        val details = checkNotNull(withLibrary(path) { db -> db.read { reader -> reader.display.outsideDetails(edition, null, 0) } })
        val ids = keys(path, edition)

        assertEquals(listOf(book("B5"), book("B1"), book("B2"), book("B3")), details.chapters.rows.map { ids.getValue(it.id) })
        assertEquals(
            listOf(ChapterGroup.Listed, ChapterGroup.Listed, ChapterGroup.FromImportOnly, ChapterGroup.FromImportOnly),
            details.chapters.rows.map { it.group },
        )
        assertFalse(details.chapters.hasNext)
    }
}
