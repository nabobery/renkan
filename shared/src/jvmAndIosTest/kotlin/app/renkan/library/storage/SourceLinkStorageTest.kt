package app.renkan.library.storage

import app.renkan.library.storage.SourceLinkFixture.book
import app.renkan.library.storage.SourceLinkFixture.last
import app.renkan.library.storage.SourceLinkFixture.later
import app.renkan.library.storage.SourceLinkFixture.linkWrite
import app.renkan.library.storage.SourceLinkFixture.series
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Linking a title that came from a backup to a configured source: what the write checks, what it
 * stores and what it leaves as it was. A refusal names neither a title, a key nor an address.
 */
class SourceLinkStorageTest {

    /** A library with one imported title of three chapters, and two profiles of one source. */
    private class Seeded(val edition: EditionId, val sources: List<SourceInstanceId>, val chapters: List<ChapterId>)

    private fun listing(vararg chapterKeys: String, seriesKey: String = series) =
        SourceLinkFixture.listing(chapterKeys.toList(), seriesKey = seriesKey)

    private suspend fun seeded(
        path: String,
        added: Boolean = true,
        withChapters: Boolean = true,
        imported: List<ChapterRestore> = chapters(),
    ): Seeded {
        val chapters = if (withChapters) imported else emptyList()
        val editions = SourceLinkFixture.restore(path, listOf(SourceLinkFixture.title(added = added, chapters = chapters)))
        val edition = editions.getValue(series)
        return Seeded(edition, SourceLinkFixture.addSources(path), chapterIds(path, edition))
    }

    private fun chapters() = listOf(
        SourceLinkFixture.chapter(book("B1"), reading = ImportedReadingFacts(isRead = true)),
        SourceLinkFixture.chapter(book("B2"), reading = ImportedReadingFacts(isBookmarked = true)),
        SourceLinkFixture.chapter(book("B3"), history = ImportedHistoryFacts(1_600_000_000_000, null)),
    )

    private suspend fun chapterIds(path: String, edition: EditionId): List<ChapterId> =
        withLibrary(path) { db -> db.read { reader -> reader.imports.chapters(edition).map { it.chapterId } } }

    private suspend fun link(
        path: String,
        editionId: EditionId,
        source: SourceInstanceId,
        listing: RemoteEditionListing,
        collection: ImportCollectionId = ImportFixture.collection,
        hiddenCategory: CategoryId? = null,
        writtenAt: Instant = later,
    ): SourceLink = withLibrary(path) { db ->
        val ticket = db.read { it.remote.sourceTicket(source) }
        db.write { it.remote.linkImportedEdition(it.linkWrite(ticket, editionId, collection, listing, hiddenCategory, writtenAt)) }
    }

    private suspend fun refresh(path: String, editionId: EditionId, listing: RemoteEditionListing, writtenAt: Instant = later) =
        withLibrary(path) { db ->
            val ticket = db.write { it.remote.beginRefresh(editionId) }
            db.write { it.remote.refreshEdition(ticket, listing, writtenAt) }
        }

    private suspend fun open(path: String, editionId: EditionId, listing: RemoteEditionListing, writtenAt: Instant = later) =
        withLibrary(path) { db ->
            val ticket = db.write { it.remote.beginOpening(editionId) }
            db.write { it.remote.refreshEdition(ticket, listing, writtenAt) }
        }

    private suspend fun linkRefusal(
        path: String,
        editionId: EditionId,
        source: SourceInstanceId,
        listing: RemoteEditionListing,
        collection: ImportCollectionId = ImportFixture.collection,
        hiddenCategory: CategoryId? = null,
    ): Throwable = withLibrary(path) { db ->
        assertFailsWith<Exception> {
            val ticket = db.read { it.remote.sourceTicket(source) }
            db.write { it.remote.linkImportedEdition(it.linkWrite(ticket, editionId, collection, listing, hiddenCategory)) }
        }
    }

    /** The number and translation each chapter of [editionId] holds. */
    private suspend fun chapterFacts(path: String, editionId: EditionId): Map<ChapterId, Pair<String?, String?>> =
        withLibrary(path) { db ->
            db.read { reader -> reader.chapters(editionId).associate { it.id to (it.number to it.translation) } }
        }

    private suspend fun storedLink(path: String, editionId: EditionId): SourceLink? =
        withLibrary(path) { db -> db.read { it.imports.importedLink(editionId) } }

    private suspend fun remoteChapters(path: String, editionId: EditionId): List<RemoteChapter> =
        withLibrary(path) { db -> db.read { reader -> reader.remote.remoteChapters(editionId) } }

    private suspend fun offer(path: String, editionId: EditionId, source: SourceInstanceId, listing: RemoteEditionListing): SourceLinkOffer =
        withLibrary(path) { db -> db.read { it.remote.sourceLinkOffer(editionId, source, listing) } }

    @Test
    fun onlyAnAndroidCollectionLinksASource() = libraryTest { path ->
        val seeded = seeded(path)
        rawExecute(path, "UPDATE import_collection SET format = 'other' WHERE id = '${ImportFixture.collection.value}'")
        val before = SourceLinkFixture.snapshot(path)

        val failure = linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B1")))

        assertIs<SourceLinkNotEligibleException>(failure)
        assertEquals(before, SourceLinkFixture.snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theSourceIDIsTheConfiguredSourcesDecimalText() = libraryTest { path ->
        val seeded = seeded(path)
        val first = link(path, seeded.edition, seeded.sources[0], listing(book("B1")))

        // Every other spelling of the same number names no configured source.
        val spellings = listOf("06400", " 6400", "6400 ", "+6400", "6400.0", "0")
        rawExecute(path, *spellings.flatMapIndexed { index, spelling ->
            listOf(
                "INSERT INTO imported_source (collection_id, source_key) VALUES ('${ImportFixture.collection.value}', '$spelling')",
                "INSERT INTO series (id, title) VALUES ('spelled-series-$index', 'Spelled $index')",
                "INSERT INTO edition (id, series_id) VALUES ('spelled-$index', 'spelled-series-$index')",
                "INSERT INTO chapter (id, edition_id) VALUES ('spelled-chapter-$index', 'spelled-$index')",
                "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) " +
                    "VALUES ('spelled-$index', '${ImportFixture.collection.value}', '$spelling', '$series/spelled-$index', 0)",
                "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation) " +
                    "VALUES ('spelled-chapter-$index', 'spelled-$index', '${book("B1")}', 0, 0)",
            )
        }.toTypedArray())
        for ((index, spelling) in spellings.withIndex()) {
            val failure = linkRefusal(
                path, EditionId("spelled-$index"), seeded.sources[0],
                listing(book("B1"), seriesKey = "$series/spelled-$index"),
            )
            assertIs<SourceLinkNotEligibleException>(failure, "“$spelling” is not ${SourceLinkFixture.id}")
        }
        // Only the exact text of the ID named a source, and it did so for the first title.
        assertEquals(SourceLinkFixture.id, withLibrary(path) { db ->
            db.read { reader -> reader.remote.source(first.source) }
        }!!.configuration.sourceId)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theFirstLinkOfACollectionPicksItsSource() = libraryTest { path ->
        val seeded = seeded(path)

        val stored = link(path, seeded.edition, seeded.sources[1], listing(book("B1")))

        assertEquals(SourceLink(seeded.edition, seeded.sources[1], ImportFixture.collection, series, null), stored)
        assertEquals(seeded.sources[1], withLibrary(path) { db -> db.read { it.imports.collectionSource(ImportFixture.collection) } })
        assertEquals(SourceLinkFixture.id, withLibrary(path) { db ->
            db.read { reader -> reader.remote.source(seeded.sources[1]) }
        }!!.configuration.sourceId)
    }

    @Test
    fun aLaterLinkOfACollectionUsesTheSameSource() = libraryTest { path ->
        val other = "$series/other"
        val editions = SourceLinkFixture.restore(
            path,
            listOf(
                SourceLinkFixture.title(chapters = chapters()),
                SourceLinkFixture.title(seriesKey = other, chapters = listOf(SourceLinkFixture.chapter(book("B9")))),
            ),
        )
        val sources = SourceLinkFixture.addSources(path)
        link(path, editions.getValue(series), sources[0], listing(book("B1")))

        val failure = linkRefusal(path, editions.getValue(other), sources[1], listing(book("B9"), seriesKey = other))

        assertIs<SourceLinkNotEligibleException>(failure)
        assertEquals(sources[0], withLibrary(path) { db -> db.read { it.imports.collectionSource(ImportFixture.collection) } })
        assertNull(storedLink(path, editions.getValue(other)))
    }

    @Test
    fun aWrongSeriesKeyIsRefused() = libraryTest { path ->
        val seeded = seeded(path)
        val before = SourceLinkFixture.snapshot(path)

        val failure = linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B1"), seriesKey = "$series/"))

        assertIs<LibraryStaleStateException>(failure)
        assertEquals("The listing is of another title.", failure.message)
        assertEquals(before, SourceLinkFixture.snapshot(path))
    }

    @Test
    fun aWrongSeriesWithASharedChapterIsRefused() = libraryTest { path ->
        val seeded = seeded(path)
        val before = SourceLinkFixture.snapshot(path)

        // The chapters are the title's own and the series is not, so nothing may match.
        val failure = linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B3"), book("B1"), seriesKey = "$series/other"))

        assertIs<LibraryStaleStateException>(failure)
        assertEquals("The listing is of another title.", failure.message)
        assertEquals(before, SourceLinkFixture.snapshot(path))
    }

    @Test
    fun aSeriesWithoutAChapterInCommonIsRefused() = libraryTest { path ->
        val seeded = seeded(path)
        val before = SourceLinkFixture.snapshot(path)

        val failure = linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B4"), book("B5"), book("B6")))

        assertIs<SourceLinkNoOverlapException>(failure)
        assertEquals(before, SourceLinkFixture.snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun keysMatchOnlyExactly() = libraryTest { path ->
        val seeded = seeded(path)
        val before = SourceLinkFixture.snapshot(path)
        val spellings = listOf(
            book("B1").uppercase(),
            " ${book("B1")}",
            "${book("B1")}/",
            "https://library.example/api/v1/readlists/B1",
        )
        for (spelling in spellings) {
            assertIs<SourceLinkNoOverlapException>(
                linkRefusal(path, seeded.edition, seeded.sources[0], listing(spelling)),
                "“$spelling” names no imported chapter",
            )
        }
        // The same number, name and place under another key names no chapter either.
        val renamed = RemoteEditionListing(series, "Listed title", listOf(RemoteChapterListing(book("B7"), "Name of ${book("B1")}", "1", null)))
        assertIs<SourceLinkNoOverlapException>(linkRefusal(path, seeded.edition, seeded.sources[0], renamed))
        assertEquals(before, SourceLinkFixture.snapshot(path))
    }

    @Test
    fun aTitleWithoutChaptersCountsNone() = libraryTest { path ->
        val seeded = seeded(path, withChapters = false)
        val listing = listing(book("B1"), book("B2"))

        val counts = withLibrary(path) { db ->
            db.read { reader -> sourceLinkCounts(reader.imports.chapters(seeded.edition).map { it.facts.key }, listing) }
        }
        assertEquals(SourceLinkCounts(matched = 0, added = 2, missing = 0), counts)

        // No chapter can be asked for, so there is nothing to overlap and the link is accepted.
        assertEquals(seeded.edition, link(path, seeded.edition, seeded.sources[0], listing).editionId)
        assertEquals(listing.chapters.map { it.key }, remoteChapters(path, seeded.edition).map { it.key })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theCountsSayWhatTheListingWouldDo() = libraryTest { path ->
        val seeded = seeded(path)

        val counts = withLibrary(path) { db ->
            db.read { reader -> sourceLinkCounts(reader.imports.chapters(seeded.edition).map { it.facts.key }, listing(book("B2"), book("B1"), book("B4"))) }
        }

        assertEquals(SourceLinkCounts(matched = 2, added = 1, missing = 1), counts)
        assertEquals(SourceLinkCounts(0, 0, 0), sourceLinkCounts(emptyList(), SourceLinkFixture.listing(emptyList())))
        assertEquals(SourceLinkCounts(0, 1, 0), sourceLinkCounts(emptyList(), listing(book("B1"))))
    }

    @Test
    fun aLinkIsRefusedWhenTheConfirmedCountsAreNotTheOnesTheLibraryGivesNow() = libraryTest { path ->
        val seeded = seeded(path)
        val listing = listing(book("B2"), book("B1"), book("B4"))
        val given = withLibrary(path) { db ->
            db.read { reader -> sourceLinkCounts(reader.imports.chapters(seeded.edition).map { it.facts.key }, listing) }
        }
        assertEquals(SourceLinkCounts(matched = 2, added = 1, missing = 1), given)
        val before = SourceLinkFixture.snapshot(path)

        // Each number the person confirmed is checked, so any other one refuses the whole link.
        val confirmed = listOf(
            given.copy(matched = given.matched + 1),
            given.copy(added = given.added - 1),
            given.copy(missing = given.missing + 1),
            SourceLinkCounts(matched = 3, added = 0, missing = 0),
        )
        for (counts in confirmed) {
            val failure = withLibrary(path) { db ->
                val ticket = db.read { it.remote.sourceTicket(seeded.sources[0]) }
                assertFailsWith<Exception> {
                    db.write { it.remote.linkImportedEdition(SourceLinkWrite(ticket, seeded.edition, ImportFixture.collection, listing, counts, null, later)) }
                }
            }

            assertEquals(LibraryStaleStateException::class, failure::class, "$counts")
            assertEquals(before, SourceLinkFixture.snapshot(path))
        }
        assertNull(storedLink(path, seeded.edition))
        // The counts the library gives link it.
        assertEquals(seeded.edition, link(path, seeded.edition, seeded.sources[0], listing).editionId)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun anEditionOfThatSourceAlreadyHasTheSeries() = libraryTest { path ->
        val seeded = seeded(path)
        val states = listOf("member", "only read", "removed", "hidden", "another edition key")
        var message: String? = null
        for (state in states) {
            SourceLinkFixture.seedOwner(path, seeded.sources[0], state)

            val failure = linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B1")))

            assertIs<SourceLinkOwnedException>(failure, state)
            // One message for every state, naming nothing of either title.
            message = message?.also { assertEquals(it, failure.message, state) } ?: failure.message
            assertFalse(failure.message!!.contains(series), state)
            assertFalse(failure.message!!.contains("Imported"), state)
            val expected = if (state == "only read") "0|none" else "1|none"
            assertEquals(expected, SourceLinkFixture.membership(path, EditionId("owner")), state)
            rawExecute(path, "DELETE FROM remote_edition WHERE edition_id = 'owner'")
        }
        assertEquals("The title is kept separately in this library.", message)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theLinkJoinsNothing() = libraryTest { path ->
        val seeded = seeded(path)
        val target = withLibrary(path) { db ->
            db.read { reader ->
                listOf(seeded.edition.value, reader.edition(seeded.edition)!!.seriesId.value) + seeded.chapters.map { it.value }
            }
        }
        fun kept(rows: List<String>) = rows.filterNot { row -> target.any { it in row } || row.startsWith("source_instance|") }
        val before = kept(SourceLinkFixture.snapshot(path))

        link(path, seeded.edition, seeded.sources[0], listing(book("B1"), book("B2"), book("B3")))

        assertEquals(before, kept(SourceLinkFixture.snapshot(path)))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theLinkStoresNoReading() = libraryTest { path ->
        val seeded = seeded(path)
        fun reading() = SourceLinkFixture.snapshot(path).filter {
            it.startsWith("reading_progress|") || it.startsWith("chapter_completion|") ||
                it.startsWith("reading_history|") || it.startsWith("chapter_bookmark|")
        }
        val before = reading()
        assertEquals(1, before.size)

        link(path, seeded.edition, seeded.sources[0], listing(book("B3"), book("B2"), book("B1")))

        assertEquals(before, reading())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aHiddenTitleNeedsTheOneCategoryThatRevealsIt() = libraryTest { path ->
        val private = ImportedCategoryFacts("Private", order = 0, id = null, flags = 0, isHidden = true)
        val other = ImportedCategoryFacts("Other private", order = 1, id = null, flags = 0, isHidden = true)
        val editions = SourceLinkFixture.restore(
            path,
            listOf(SourceLinkFixture.title(added = false, categories = setOf(0), mustStayHidden = true, chapters = chapters())),
            categories = listOf(private, other),
        )
        val edition = editions.getValue(series)
        val sources = SourceLinkFixture.addSources(path)
        val categories = withLibrary(path) { db -> db.read { it.categories() } }
        val reveal = categories.single { it.name == "Private" }.id
        val wrong = categories.single { it.name == "Other private" }.id
        val before = SourceLinkFixture.snapshot(path)

        // A hidden title with no category named is refused with the words an absent title gets.
        val absent = linkRefusal(path, EditionId("missing"), sources[0], listing(book("B1")))
        val unrevealed = linkRefusal(path, edition, sources[0], listing(book("B1")))

        assertIs<SourceLinkNotEligibleException>(unrevealed)
        assertEquals(absent.message, unrevealed.message)
        assertIs<SourceLinkNotEligibleException>(linkRefusal(path, edition, sources[0], listing(book("B1")), hiddenCategory = wrong))
        assertEquals(before, SourceLinkFixture.snapshot(path))
        assertNull(storedLink(path, edition))

        link(path, edition, sources[0], listing(book("B1")), hiddenCategory = reveal)

        assertEquals(sources[0], storedLink(path, edition)?.source)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aTitleWithAFileCantLinkASource() = libraryTest { path ->
        val seeded = seeded(path)
        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('bound', 'local/kept', '${seeded.chapters[0].value}')")

        assertIs<SourceLinkNotEligibleException>(linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B1"))))

        rawExecute(
            path,
            "DELETE FROM local_file_binding WHERE id = 'bound'",
            "INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('held', 'local/folder', '${seeded.edition.value}')",
        )

        assertIs<SourceLinkNotEligibleException>(linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B1"))))
        assertNull(storedLink(path, seeded.edition))
    }

    @Test
    fun aLinkedTitleCantLinkASecondSource() = libraryTest { path ->
        val seeded = seeded(path)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))

        val failure = linkRefusal(path, seeded.edition, seeded.sources[1], listing(book("B1")))

        assertIs<LibraryStaleStateException>(failure)
        assertEquals(seeded.sources[0], storedLink(path, seeded.edition)?.source)
    }

    @Test
    fun theLinkKeepsEveryIdentityAndImportedFact() = libraryTest { path ->
        val seeded = seeded(path)
        fun imported() = SourceLinkFixture.snapshot(path).filter { it.startsWith("imported_") }
        val before = imported()

        link(path, seeded.edition, seeded.sources[0], listing(book("B3"), book("B1")))

        assertEquals(before, imported())
        assertEquals(seeded.chapters, chapterIds(path, seeded.edition))
        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(listOf(true, false, false), reader.imports.chapters(seeded.edition).map { it.hasActiveClaim })
                assertEquals(emptyList(), reader.readingHistory(10))
                assertEquals(
                    Instant.fromEpochMilliseconds(1_600_000_000_000),
                    reader.display.history(10, includeHidden = true).single { it.chapterId == seeded.chapters[2] }.readAt,
                )
                assertTrue(reader.isBookmarked(seeded.chapters[1]))
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRemovedTitleCantBeLinked() = libraryTest { path ->
        val seeded = seeded(path)
        rawExecute(path, "UPDATE edition SET removed_at = 1700000000000 WHERE id = '${seeded.edition.value}'")

        assertIs<SourceLinkNotEligibleException>(linkRefusal(path, seeded.edition, seeded.sources[0], listing(book("B1"))))
        assertEquals("none|1", SourceLinkFixture.membership(path, seeded.edition))
    }

    @Test
    fun linkStoresTheMembershipTheImportStated() = libraryTest { path ->
        val outside = "$series/outside"
        val editions = SourceLinkFixture.restore(
            path,
            listOf(
                SourceLinkFixture.title(shown = "Member title", chapters = listOf(SourceLinkFixture.chapter(book("B1")))),
                SourceLinkFixture.title(seriesKey = outside, shown = "Outside title", added = false, chapters = listOf(SourceLinkFixture.chapter(book("B2")))),
            ),
        )
        val sources = SourceLinkFixture.addSources(path)

        link(path, editions.getValue(series), sources[0], listing(book("B1")))
        link(path, editions.getValue(outside), sources[0], listing(book("B2"), seriesKey = outside))

        // Both origins agree, so the member stays in the library and the other stays outside it.
        assertEquals("1|1", SourceLinkFixture.membership(path, editions.getValue(series)))
        assertEquals("0|0", SourceLinkFixture.membership(path, editions.getValue(outside)))
        assertEquals(
            listOf("Member title"),
            withLibrary(path) { db -> db.read { reader -> reader.display.members().map { it.title } } },
        )
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriteReadsTheMembershipInItsOwnTransaction() = libraryTest { path ->
        val seeded = seeded(path)
        // The flow read the facts of a member; the import says otherwise by the time the write runs.
        assertEquals(true, withLibrary(path) { db -> db.read { it.imports.title(seeded.edition) } }?.added)
        rawExecute(path, "UPDATE imported_edition SET added = 0 WHERE edition_id = '${seeded.edition.value}'")

        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))

        assertEquals("0|0", SourceLinkFixture.membership(path, seeded.edition))
    }

    @Test
    fun removingAndRestoringALinkedTitleKeepsBothFlagsEqual() = libraryTest { path ->
        val seeded = seeded(path)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))
        assertEquals("1|1", SourceLinkFixture.membership(path, seeded.edition))

        withLibrary(path) { db -> db.write { it.removeEdition(seeded.edition, later) } }

        assertEquals("1|1", SourceLinkFixture.membership(path, seeded.edition))
        assertEquals("${later.toEpochMilliseconds()}", SourceLinkFixture.removedAt(path, seeded.edition))

        withLibrary(path) { db -> db.write { it.restoreEdition(seeded.edition) } }

        assertEquals("1|1", SourceLinkFixture.membership(path, seeded.edition))
        assertEquals("NULL", SourceLinkFixture.removedAt(path, seeded.edition))
        assertEquals(seeded.sources[0], storedLink(path, seeded.edition)?.source)
        assertEquals(seeded.chapters, chapterIds(path, seeded.edition))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aListingNeverRenamesAnImportedTitle() = libraryTest { path ->
        val seeded = seeded(path)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))
        suspend fun names() = withLibrary(path) { db ->
            db.read { reader ->
                val seriesId = reader.edition(seeded.edition)!!.seriesId
                reader.series().single { it.id == seriesId }.title to reader.edition(seeded.edition)!!.name
            }
        }
        assertEquals("Imported title" to null, names())

        open(path, seeded.edition, SourceLinkFixture.listing(listOf(book("B1")), title = "Renamed by the source", editionName = "Color"))

        assertEquals("Imported title" to null, names())

        // Another edition key of the same series becomes an ordinary edition, which shares the series.
        val ordinary = withLibrary(path) { db ->
            val ticket = db.read { it.remote.sourceTicket(seeded.sources[0]) }
            db.write {
                it.remote.addEdition(
                    ticket,
                    SourceLinkFixture.listing(listOf(book("C1")), title = "Renamed by the source", editionKey = "color", editionName = "Color"),
                    later,
                ).editionId
            }
        }
        open(path, ordinary, SourceLinkFixture.listing(listOf(book("C1")), title = "Renamed again", editionKey = "color", editionName = "Shaded"))

        // The imported title keeps the name the backup gave it; the ordinary edition takes its own.
        assertEquals("Imported title" to null, names())
        assertEquals("Shaded", withLibrary(path) { db -> db.read { it.edition(ordinary) } }?.name)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aChapterTheSourceListsLaterKeepsItsIDAndFacts() = libraryTest { path ->
        val seeded = seeded(path)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1"), book("B2")))
        val third = seeded.chapters[2]
        assertNull(remoteChapters(path, seeded.edition).singleOrNull { it.key == book("B3") })

        refresh(path, seeded.edition, listing(book("B1"), book("B2"), book("B3")))

        assertEquals(third, remoteChapters(path, seeded.edition).single { it.key == book("B3") }.chapterId)
        assertEquals(true, remoteChapters(path, seeded.edition).single { it.key == book("B3") }.listed)
        assertEquals(seeded.chapters, chapterIds(path, seeded.edition))

        // Opening the title lists it again, and still finds the same chapter.
        open(path, seeded.edition, listing(book("B1"), book("B2"), book("B3")), writtenAt = last)

        assertEquals(third, remoteChapters(path, seeded.edition).single { it.key == book("B3") }.chapterId)
        withLibrary(path) { db ->
            db.read { reader ->
                val listed = reader.display.history(10, includeHidden = true)
                assertEquals(listOf(third), listed.map { it.chapterId })
                assertEquals(Instant.fromEpochMilliseconds(1_600_000_000_000), listed.single().readAt)
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aKeyThatBelongsToAnotherChapterRefusesTheListing() = libraryTest { path ->
        val seeded = seeded(path)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))
        // A chapter the source added holds a key that only a chapter of the backup should have.
        rawExecute(
            path,
            "INSERT INTO chapter (id, edition_id) VALUES ('squatter', '${seeded.edition.value}')",
            "INSERT INTO remote_chapter (chapter_id, edition_id, chapter_key, position, listed) " +
                "VALUES ('squatter', '${seeded.edition.value}', '${book("B3")}', 4, 0)",
        )
        withLibrary(path) { db -> db.write { it.remote.beginRefresh(seeded.edition) } }
        val before = SourceLinkFixture.snapshot(path)

        val failure = withLibrary(path) { db ->
            assertFailsWith<Exception> { db.write { it.remote.refreshEdition(it.remote.beginRefresh(seeded.edition), listing(book("B3")), later) } }
        }

        assertIs<LinkedChapterKeyException>(failure)
        assertEquals(before, SourceLinkFixture.snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aReorderedListingChangesOnlyTheOrder() = libraryTest { path ->
        // The backup numbered and translated the chapters one way, and the source says other things.
        val imported = listOf(
            ImportFixture.chapter(book("B1"), translation = "EN", shownNumber = "11", reading = ImportedReadingFacts(isRead = true)),
            ImportFixture.chapter(book("B2"), translation = "FR", shownNumber = "12", reading = ImportedReadingFacts(isBookmarked = true)),
            ImportFixture.chapter(book("B3"), translation = "DE", shownNumber = "13", history = ImportedHistoryFacts(1_600_000_000_000, null)),
        )
        val seeded = seeded(path, imported = imported)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1"), book("B2"), book("B3")))
        val before = remoteChapters(path, seeded.edition).associate { it.key to it.chapterId }
        val kept = chapterFacts(path, seeded.edition)
        assertEquals(listOf("11" to "EN", "12" to "FR", "13" to "DE"), seeded.chapters.map { kept.getValue(it) })

        refresh(
            path, seeded.edition,
            RemoteEditionListing(
                series, "Listed title",
                listOf(book("B3"), book("B1"), book("B2")).mapIndexed { index, key ->
                    RemoteChapterListing(key, "Chapter ${index + 1}", number = "9$index", translation = "XX")
                },
            ),
        )

        val after = remoteChapters(path, seeded.edition)
        assertEquals(listOf(book("B3"), book("B1"), book("B2")), after.map { it.key })
        assertEquals(before, after.associate { it.key to it.chapterId })
        assertEquals(listOf(0, 1, 2), after.map { it.position })
        // What the backup said about each chapter stays, including its number and translation.
        assertEquals(kept, chapterFacts(path, seeded.edition))
        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(seeded.chapters, reader.imports.chapters(seeded.edition).map { it.chapterId })
                assertEquals(listOf(true, null, null), reader.imports.chapters(seeded.edition).map { it.facts.reading?.isRead })
                assertEquals(emptyList(), reader.readingHistory(10))
                assertTrue(reader.isBookmarked(seeded.chapters[1]))
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun chaptersGrowDropAndComeBack() = libraryTest { path ->
        val seeded = seeded(path)
        link(path, seeded.edition, seeded.sources[0], listing(book("B1"), book("B2")))

        refresh(path, seeded.edition, listing(book("B1"), book("B2"), book("B4")))

        val grown = remoteChapters(path, seeded.edition).single { it.key == book("B4") }.chapterId
        assertFalse(grown in seeded.chapters)

        refresh(path, seeded.edition, listing(book("B2"), book("B4")), writtenAt = last)

        val dropped = remoteChapters(path, seeded.edition).single { it.key == book("B1") }
        assertEquals(seeded.chapters[0], dropped.chapterId)
        assertFalse(dropped.listed)
        assertEquals(0, dropped.position)
        assertEquals(
            listOf(book("B2"), book("B4")),
            remoteChapters(path, seeded.edition).filter { it.listed }.map { it.key },
        )
        // A chapter only the backup has still has no record of the source.
        assertNull(remoteChapters(path, seeded.edition).singleOrNull { it.key == book("B3") })

        refresh(path, seeded.edition, listing(book("B2"), book("B4"), book("B1")), writtenAt = last)

        val back = remoteChapters(path, seeded.edition).single { it.key == book("B1") }
        assertEquals(seeded.chapters[0], back.chapterId)
        assertTrue(back.listed)
        withLibrary(path) { db -> db.read { reader -> assertTrue(reader.isBookmarked(seeded.chapters[1])) } }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun twoCollectionsPickTheirOwnSources() = libraryTest { path ->
        val seeded = seeded(path)
        SourceLinkFixture.addSecondCollection(path, seriesKey = series, chapterKeys = listOf(book("B1")))
        val second = withLibrary(path) { db ->
            db.read { it.imports.seriesMatches(seeded.sources[0], series) }.single { it.collection.value == "second" }.editionId
        }

        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))
        val other = link(path, second, seeded.sources[1], listing(book("B1")), collection = ImportCollectionId("second"))

        assertEquals(seeded.sources[0], storedLink(path, seeded.edition)?.source)
        assertEquals(seeded.sources[1], other.source)
        assertEquals(ImportFixture.collection, storedLink(path, seeded.edition)?.collection)
        assertEquals(ImportCollectionId("second"), other.collection)
        assertEquals(seeded.sources[0], withLibrary(path) { db -> db.read { it.imports.collectionSource(ImportFixture.collection) } })
        assertEquals(seeded.sources[1], withLibrary(path) { db -> db.read { it.imports.collectionSource(ImportCollectionId("second")) } })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theSameKeysInTwoInstancesStayIndependent() = libraryTest { path ->
        val seeded = seeded(path)
        SourceLinkFixture.addSecondCollection(path, seriesKey = series, chapterKeys = listOf(book("B1")))
        val second = withLibrary(path) { db ->
            db.read { it.imports.seriesMatches(seeded.sources[0], series) }.single { it.collection.value == "second" }.editionId
        }

        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))
        link(path, second, seeded.sources[1], listing(book("B1")), collection = ImportCollectionId("second"))

        // The same series and chapter keys under two instances are two libraries of one source.
        withLibrary(path) { db ->
            db.read { reader ->
                val first = reader.remote.remoteEdition(seeded.edition)!!
                val other = reader.remote.remoteEdition(second)!!
                assertEquals(series, first.seriesKey)
                assertEquals(series, other.seriesKey)
                assertFalse(first.sourceId == other.sourceId)
                val firstChapter = reader.remote.remoteChapters(seeded.edition).single().chapterId
                val otherChapter = reader.remote.remoteChapters(second).single().chapterId
                assertFalse(firstChapter == otherChapter)
                assertEquals(book("B1"), reader.remote.remoteChapters(seeded.edition).single().key)
                assertEquals(book("B1"), reader.remote.remoteChapters(second).single().key)
            }
        }
        withLibrary(path) { db -> db.write { it.setBookmark(seeded.chapters[0], true) } }
        withLibrary(path) { db ->
            db.read { reader ->
                assertTrue(reader.isBookmarked(seeded.chapters[0]))
                assertFalse(reader.isBookmarked(reader.remote.remoteChapters(second).single().chapterId))
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theLinkReturnsWhatItStored() = libraryTest { path ->
        val seeded = seeded(path)

        val stored = link(path, seeded.edition, seeded.sources[0], SourceLinkFixture.listing(listOf(book("B1")), editionKey = "color"))

        assertEquals(SourceLink(seeded.edition, seeded.sources[0], ImportFixture.collection, series, "color"), stored)
        assertEquals(stored, storedLink(path, seeded.edition))
    }

    @Test
    fun theOfferSaysWhatTheListingWouldDo() = libraryTest { path ->
        val seeded = seeded(path)

        assertEquals(
            SourceLinkOffer.Offer(SourceLinkCounts(matched = 2, added = 1, missing = 1)),
            offer(path, seeded.edition, seeded.sources[0], listing(book("B2"), book("B1"), book("B4"))),
        )
        // One chapter in common is enough to link, and the rest of the backup is still counted.
        assertEquals(
            SourceLinkOffer.Offer(SourceLinkCounts(matched = 1, added = 2, missing = 2)),
            offer(path, seeded.edition, seeded.sources[0], listing(book("B1"), book("B4"), book("B5"))),
        )
        // A listing that holds none of the backup's chapters is refused, since the title has chapters to lose.
        assertEquals(
            SourceLinkOffer.Refused(SourceLinkRefusal.NoChapterInCommon),
            offer(path, seeded.edition, seeded.sources[0], SourceLinkFixture.listing(emptyList())),
        )
    }

    @Test
    fun anOfferForATitleWithNoChaptersSaysEveryChapterIsNew() = libraryTest { path ->
        val seeded = seeded(path, withChapters = false)

        assertEquals(
            SourceLinkOffer.Offer(SourceLinkCounts(matched = 0, added = 2, missing = 0)),
            offer(path, seeded.edition, seeded.sources[0], listing(book("B1"), book("B2"))),
        )
    }

    @Test
    fun anOfferRefusesWhenAnEditionOfThatSourceHasTheSeries() = libraryTest { path ->
        val seeded = seeded(path)
        for (state in listOf("member", "only read", "removed", "hidden", "another edition key")) {
            SourceLinkFixture.seedOwner(path, seeded.sources[0], state)

            val refused = offer(path, seeded.edition, seeded.sources[0], listing(book("B1")))

            assertEquals(SourceLinkOffer.Refused(SourceLinkRefusal.KeptSeparately), refused, state)
            rawExecute(path, "DELETE FROM remote_edition WHERE edition_id = 'owner'")
        }
        assertIs<SourceLinkOffer.Offer>(offer(path, seeded.edition, seeded.sources[0], listing(book("B1"))))
    }

    @Test
    fun anOfferRefusesWhatTheWriteWouldRefuse() = libraryTest { path ->
        val seeded = seeded(path)

        // Another series key shares no chapter with the backup's keys only if none matches.
        assertEquals(
            SourceLinkOffer.Refused(SourceLinkRefusal.NoChapterInCommon),
            offer(path, seeded.edition, seeded.sources[0], listing(book("B9"), book("B8"))),
        )
        assertEquals(
            SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible),
            offer(path, seeded.edition, seeded.sources[0], listing(book("B1"), seriesKey = "$series/other")),
        )
        rawExecute(path, "UPDATE edition SET removed_at = 1700000000000 WHERE id = '${seeded.edition.value}'")
        assertEquals(SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible), offer(path, seeded.edition, seeded.sources[0], listing(book("B1"))))
        rawExecute(path, "UPDATE edition SET removed_at = NULL WHERE id = '${seeded.edition.value}'")
        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('held', 'local/folder', '${seeded.edition.value}')")
        assertEquals(SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible), offer(path, seeded.edition, seeded.sources[0], listing(book("B1"))))
    }

    @Test
    fun anOfferRefusesATitleWhoseCollectionAlreadyFollowsAnotherSource() = libraryTest { path ->
        val seeded = seeded(path)
        val second = "$series/second"
        rawExecute(
            path,
            "INSERT INTO series (id, title) VALUES ('second-series', 'Second title')",
            "INSERT INTO edition (id, series_id) VALUES ('second-edition', 'second-series')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) " +
                "VALUES ('second-edition', '${ImportFixture.collection.value}', '${SourceLinkFixture.id.value}', '$second', 1)",
            "INSERT INTO chapter (id, edition_id) VALUES ('second-chapter', 'second-edition')",
            "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation) " +
                "VALUES ('second-chapter', 'second-edition', '${book("B1")}', 0, 0)",
        )
        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))

        assertEquals(
            SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible),
            offer(path, EditionId("second-edition"), seeded.sources[1], SourceLinkFixture.listing(listOf(book("B1")), seriesKey = second)),
        )
        assertEquals(
            SourceLinkRefusal.NotEligible.words,
            (offer(path, EditionId("second-edition"), seeded.sources[1], SourceLinkFixture.listing(listOf(book("B1")), seriesKey = second)) as SourceLinkOffer.Refused).reason.words,
        )
    }

    @Test
    fun aCollectionSaysWhichSourceItsEarlierLinksFollow() = libraryTest { path ->
        val seeded = seeded(path)
        assertNull(withLibrary(path) { db -> db.read { it.imports.collectionOf(seeded.edition) } }?.follows)

        link(path, seeded.edition, seeded.sources[0], listing(book("B1")))

        assertEquals(seeded.sources[0], withLibrary(path) { db -> db.read { it.imports.collectionOf(seeded.edition) } }?.follows)
    }
}
