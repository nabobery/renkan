package app.renkan.library.storage

import app.renkan.library.storage.SourceLinkFixture.book
import app.renkan.library.storage.SourceLinkFixture.linkWrite
import app.renkan.library.storage.SourceLinkFixture.later
import app.renkan.library.storage.SourceLinkFixture.series
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What one transaction reads for the reader's offer to go near the page where the other app
 * stopped: the claim, the collection's format, which chapter the claim is about, the translation
 * both sides name, the chapter's revisions, and whether anything was read here. Nothing is written.
 */
class ClaimedPlaceStorageTest {

    /** A title from a backup with one chapter, which the other app left at page 5 unless said otherwise. */
    private suspend fun claimed(
        path: String,
        translation: String? = null,
        isRead: Boolean? = false,
        lastPage: Long? = 5,
    ): Pair<EditionId, ChapterId> {
        val chapter = SourceLinkFixture.chapter(book("B1"), translation = translation, reading = ImportedReadingFacts(isRead = isRead, lastPage = lastPage))
        val edition = SourceLinkFixture.restore(path, listOf(SourceLinkFixture.title(chapters = listOf(chapter)))).getValue(series)
        return edition to chapterOf(path, edition)
    }

    private suspend fun chapterOf(path: String, edition: EditionId): ChapterId =
        withLibrary(path) { db -> db.read { reader -> reader.imports.chapters(edition).single().chapterId } }

    /** The source's listing of [keys], each naming [groups] as its translation, as a source does. */
    private fun listing(groups: List<String> = listOf("A", "B"), keys: List<String> = listOf(book("B1"))) = RemoteEditionListing(
        series,
        "Listed title",
        keys.mapIndexed { position, key ->
            RemoteChapterListing(key, "Chapter ${position + 1}", (position + 1).toString(), groups.joinToString(", ").ifEmpty { null }, groups)
        },
    )

    private suspend fun link(path: String, edition: EditionId, source: SourceInstanceId, listing: RemoteEditionListing) = withLibrary(path) { db ->
        val ticket = db.read { it.remote.sourceTicket(source) }
        db.write { it.remote.linkImportedEdition(it.linkWrite(ticket, edition, ImportFixture.collection, listing)) }
    }

    private suspend fun refresh(path: String, edition: EditionId, vararg keys: String) = withLibrary(path) { db ->
        val ticket = db.write { it.remote.beginRefresh(edition) }
        db.write { it.remote.refreshEdition(ticket, listing(keys = keys.toList()), later) }
    }

    private suspend fun storePages(
        path: String,
        source: SourceInstanceId,
        chapter: ChapterId,
        count: Int = 20,
        replacing: ManifestRevisionId? = null,
    ): ManifestRevision = withLibrary(path) { db ->
        val ticket = db.read { it.remote.sourceTicket(source) }
        db.write { it.remote.storePages(ticket, chapter, replacing, count) }
    }

    /** A file the person chose for the chapter, indexed into [pages] pages that all have a digest. */
    private fun file(pages: Int = 20) = LocalChapterImport(
        fileReference = "local/Claimed/Chapter.cbz",
        number = "1",
        translation = null,
        pages = (1..pages).map { ordinal -> LocalPageImport("$ordinal.png", ordinal - 1, DIGEST, size = PageSize(800, 1200, 1_200)) },
        grantReference = "grant-claimed",
        displayName = "Chapter.cbz",
        kind = ChapterKind.Archive,
    )

    private suspend fun linkFile(path: String, chapter: ChapterId, pages: Int = 20) = withLibrary(path) { db ->
        db.write { writer -> writer.linkChapter(ChapterLink(chapter, 0, file(pages))) }
    }

    private suspend fun place(path: String, chapter: ChapterId): ClaimedPlace? =
        withLibrary(path) { db -> db.read { it.claimedPlace(chapter) } }

    private suspend fun lastRevision(path: String, chapter: ChapterId): ManifestRevision =
        withLibrary(path) { db -> db.read { it.manifestRevisions(chapter).last() } }

    /** A title from a backup, linked to a source that lists its chapter with the translation it names. */
    private suspend fun sourceLinked(path: String, translation: String? = "A, B"): Link {
        val (edition, chapter) = claimed(path, translation = translation)
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing())
        return Link(chapter, source, storePages(path, source, chapter))
    }

    private class Link(val chapter: ChapterId, val source: SourceInstanceId, val revision: ManifestRevision)

    @Test
    fun aSourceLinkedChapterOffersThePageTheBackupStored() = libraryTest { path ->
        val linked = sourceLinked(path)

        assertEquals(ClaimedPlace(linked.revision.id, 0, 5), place(path, linked.chapter))
        // The groups the source names are stored one by one, and joined as SourceGateway joins them.
        assertEquals(
            "A, B",
            withRawConnection(path) { it.rows("SELECT name FROM remote_chapter_group ORDER BY position").joinToString { name -> name } },
        )
    }

    @Test
    fun aChosenFileOffersWhenTheBackupNamedNoTranslation() = libraryTest { path ->
        val (_, chapter) = claimed(path, translation = null)
        linkFile(path, chapter)

        assertEquals(ClaimedPlace(lastRevision(path, chapter).id, 0, 5), place(path, chapter))
    }

    @Test
    fun aChosenFileOffersNothingWhenTheBackupNamedATranslation() = libraryTest { path ->
        val (_, chapter) = claimed(path, translation = "A")
        linkFile(path, chapter)

        assertEquals(20, lastRevision(path, chapter).pages.size)
        assertNull(place(path, chapter))
    }

    @Test
    fun aCollectionInAnotherFormatOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)

        rawExecute(path, "UPDATE import_collection SET format = 'other' WHERE id = '${ImportFixture.collection.value}'")

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aChapterTheSourceNoLongerListsOffersNothing() = libraryTest { path ->
        val (edition, chapter) = claimed(path, translation = "A, B")
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing())
        val revision = storePages(path, source, chapter)
        assertEquals(ClaimedPlace(revision.id, 0, 5), place(path, chapter))

        refresh(path, edition, book("B9"))

        assertNull(place(path, chapter))
    }

    @Test
    fun sourceGroupsThatDifferFromTheBackupsOfferNothing() = libraryTest { path ->
        val (edition, chapter) = claimed(path, translation = "A, B")
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing(groups = listOf("A", "C")))
        storePages(path, source, chapter)

        assertNull(place(path, chapter))
    }

    @Test
    fun aSecondRevisionOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)

        val second = storePages(path, linked.source, linked.chapter, replacing = linked.revision.id)

        assertEquals(2, second.revision)
        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aReadingStateStartedOverOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)
        withLibrary(path) { db -> db.write { it.resetReading(linked.chapter, 0) } }

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aChapterTheBackupMarkedReadOffersNothing() = libraryTest { path ->
        val (edition, chapter) = claimed(path, translation = "A, B", isRead = true)
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing())
        storePages(path, source, chapter)

        assertNull(place(path, chapter))
    }

    @Test
    fun aSavedPositionOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)
        withLibrary(path) { db ->
            db.write {
                it.saveReadingPosition(
                    ReadingPositionUpdate(
                        linked.chapter, 0, linked.revision.id,
                        ReadingPosition(PageAnchor(linked.revision.pages[2].id, 0.5), ReadingMode.Continuous, ReadingDirection.TopToBottom),
                    ),
                )
            }
        }

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aMarkedReadChapterOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)
        withLibrary(path) { db -> db.write { it.markRead(linked.chapter, linked.revision.id, 0) } }

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aHistoryRowOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)
        // A history row alone, without a position or a completion, as an earlier version could leave.
        rawExecute(path, "INSERT INTO reading_history (chapter_id, read_at) VALUES ('${linked.chapter.value}', 1700000000000)")

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aStoredPageOfZeroOffersNothing() = libraryTest { path ->
        val (edition, chapter) = claimed(path, translation = "A, B", lastPage = 0)
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing())
        storePages(path, source, chapter)

        assertNull(place(path, chapter))
    }

    @Test
    fun theLastPageOffersNothing() = libraryTest { path ->
        val (edition, chapter) = claimed(path, translation = "A, B", lastPage = 19)
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing())
        storePages(path, source, chapter)

        assertNull(place(path, chapter))
    }

    @Test
    fun aChapterWithoutPagesOffersNothing() = libraryTest { path ->
        val (edition, chapter) = claimed(path, translation = "A, B")
        val source = SourceLinkFixture.addSources(path)[0]
        link(path, edition, source, listing())

        assertNull(place(path, chapter))
    }

    @Test
    fun aChapterThatCameFromNoBackupOffersNothing() = libraryTest { path ->
        val chapter = withLibrary(path) { db ->
            db.write { it.importEdition(LocalEditionImport("Series", null, null, listOf(file(20)))) }.chapters.single().chapterId
        }

        assertEquals(20, lastRevision(path, chapter).pages.size)
        assertNull(place(path, chapter))
    }

    @Test
    fun aPositionWithoutHistoryOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)

        // A saved place alone, as reading a chapter here leaves one without any history row.
        rawExecute(
            path,
            "INSERT INTO reading_progress (chapter_id, generation, manifest_revision_id, page_id, page_offset, mode, direction) " +
                "VALUES ('${linked.chapter.value}', 0, '${linked.revision.id.value}', '${linked.revision.pages[2].id.value}', 0.5, 'continuous', 'top_to_bottom')",
        )

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aFurthestPositionWithoutAPlaceOrHistoryOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)

        // Rereading from the start keeps where the person got furthest, without a place to resume at.
        rawExecute(
            path,
            "INSERT INTO reading_progress (chapter_id, generation, manifest_revision_id, furthest_page_id, furthest_offset) " +
                "VALUES ('${linked.chapter.value}', 0, '${linked.revision.id.value}', '${linked.revision.pages[4].id.value}', 0.25)",
        )

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun aCompletionOfAnEarlierGenerationWithoutAPlaceOrHistoryOffersNothing() = libraryTest { path ->
        val linked = sourceLinked(path)

        // The chapter was read to its end, then started over, as a reset leaves it: no place, no history, and a completion of the generation before.
        rawExecute(
            path,
            "UPDATE imported_chapter SET generation = 1 WHERE chapter_id = '${linked.chapter.value}'",
            "INSERT INTO reading_progress (chapter_id, generation) VALUES ('${linked.chapter.value}', 1)",
            "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) " +
                "VALUES ('${linked.chapter.value}', 0, '${linked.revision.id.value}')",
        )

        assertNull(place(path, linked.chapter))
    }

    @Test
    fun readingAClaimWritesNothing() = libraryTest { path ->
        val linked = sourceLinked(path)
        val before = SourceLinkFixture.snapshot(path)

        assertEquals(5, place(path, linked.chapter)?.page)

        assertEquals(before, SourceLinkFixture.snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun anImportedReadClaimAloneDoesNotQualifyADownloadForRelease() = libraryTest { path ->
        val (_, chapter) = claimed(path, isRead = true)
        linkFile(path, chapter, pages = 1)
        val revision = lastRevision(path, chapter)
        withLibrary(path) { db ->
            db.write {
                val copy = it.offline.begin(chapter, revision.id, later)
                val state = it.offline.keepPage(copy.id, revision.pages.single().id, DIGEST, 1_200, later)
                assertEquals(OfflineCopyState.Complete, state)
            }
            assertEquals(false, db.read { it.offline.inventory().single().read })
            db.write { it.markRead(chapter, revision.id, 0) }
            assertEquals(true, db.read { it.offline.inventory().single().read })
        }
    }

    private companion object {
        /** 64 lowercase hex digits, as a page digest is stored. */
        const val DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
