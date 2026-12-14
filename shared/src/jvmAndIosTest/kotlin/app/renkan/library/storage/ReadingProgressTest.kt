package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ReadingProgressTest {

    private fun digest(fill: Char) = fill.toString().repeat(64)

    private val pages = listOf(
        LocalPageImport("1.png", 0, digest('a'), size = PageSize(800, 1200, 100)),
        LocalPageImport("2.png", 1, digest('b'), size = PageSize(800, 1200, 100)),
        LocalPageImport("3.png", 2, digest('c'), size = PageSize(800, 1200, 100)),
    )

    private fun chapter(pages: List<LocalPageImport> = this.pages) =
        LocalChapterImport("local/Series/Ch. 1.cbz", "1", null, pages, kind = ChapterKind.Archive)

    private suspend fun LibraryDatabase.importChapter(): ChapterImportResult =
        write { it.importEdition(LocalEditionImport("Series", null, null, listOf(chapter()))) }.chapters.single()

    private suspend fun LibraryDatabase.revision(chapterId: ChapterId) = read { it.manifestRevisions(chapterId).last() }

    private fun position(page: PageReference, offset: Double) =
        ReadingPosition(PageAnchor(page.id, offset), ReadingMode.Continuous, ReadingDirection.TopToBottom)

    private fun update(chapterId: ChapterId, revision: ManifestRevision, page: Int, offset: Double, generation: Long = 0) =
        ReadingPositionUpdate(chapterId, generation, revision.id, position(revision.pages[page], offset))

    @Test
    fun unreadChapterHasGenerationZeroAndNoPosition() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()

            assertEquals(ReadingProgress(chapter.chapterId, 0, null, null, null), db.read { it.readingProgress(chapter.chapterId) })
        }
    }

    @Test
    fun savedPositionSurvivesReopeningWithItsRevisionModeAndDirection() = libraryTest { path ->
        val chapterId = withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 1, offset = 0.25)) }
            chapter.chapterId
        }

        withLibrary(path) { db ->
            val revision = db.revision(chapterId)
            val progress = db.read { it.readingProgress(chapterId) }

            assertEquals(revision.id, progress.revisionId)
            assertEquals(position(revision.pages[1], 0.25), progress.position)
            assertEquals(PageAnchor(revision.pages[1].id, 0.25), progress.furthest)
            assertEquals(0, progress.generation)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun furthestPointStaysWhenReadingBackwards() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 2, offset = 0.5)) }
            db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 2, offset = 0.1)) }
            val back = db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 0, offset = 0.75)) }

            assertEquals(position(revision.pages[0], 0.75), back.position)
            assertEquals(PageAnchor(revision.pages[2].id, 0.5), back.furthest)
        }
    }

    @Test
    fun positionFromAnOlderRevisionIsRefusedAndNothingChanges() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val old = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(update(chapter.chapterId, old, page = 0, offset = 0.5)) }
            val changed = pages.mapIndexed { i, p -> p.copy(contentSha256 = digest('d' + i)) }
            db.write {
                it.relinkChapter(ChapterRelink(chapter.chapterId, "local/Series/Ch. 1.cbz", old.id, chapter(changed), allowNewRevision = true))
            }
            val before = db.read { it.readingProgress(chapter.chapterId) }

            assertFailsWith<LibraryStaleStateException> {
                db.write { it.saveReadingPosition(update(chapter.chapterId, old, page = 2, offset = 0.5)) }
            }

            assertEquals(before, db.read { it.readingProgress(chapter.chapterId) })
        }
    }

    @Test
    fun positionFromAnEarlierGenerationIsRefused() = libraryTest { path ->
        val chapterId = withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 1, offset = 0.0)) }
            chapter.chapterId
        }
        // What starting the chapter over does: a new generation without a position.
        rawExecute(
            path,
            "UPDATE reading_progress SET generation = generation + 1, manifest_revision_id = NULL, page_id = NULL, page_offset = NULL, " +
                "mode = NULL, direction = NULL, furthest_page_id = NULL, furthest_offset = NULL",
        )

        withLibrary(path) { db ->
            val revision = db.revision(chapterId)
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.saveReadingPosition(update(chapterId, revision, page = 2, offset = 0.5, generation = 0)) }
            }
            assertEquals(ReadingProgress(chapterId, 1, null, null, null), db.read { it.readingProgress(chapterId) })

            val saved = db.write { it.saveReadingPosition(update(chapterId, revision, page = 2, offset = 0.5, generation = 1)) }
            assertEquals(1, saved.generation)
            assertEquals(PageAnchor(revision.pages[2].id, 0.5), saved.furthest)
        }
    }

    @Test
    fun pageOfAnotherRevisionIsRefused() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val other = db.write { it.importEdition(LocalEditionImport("Other", null, null, listOf(chapter().copy(fileReference = "other.cbz")))) }
            val otherPage = db.revision(other.chapters.single().chapterId).pages[0]
            val revision = db.revision(chapter.chapterId)

            assertFailsWith<LibraryStaleStateException> {
                db.write { it.saveReadingPosition(ReadingPositionUpdate(chapter.chapterId, 0, revision.id, position(otherPage, 0.5))) }
            }
            assertNull(db.read { it.readingProgress(chapter.chapterId) }.position)
        }
    }

    @Test
    fun furthestPointASessionReachedIsKeptWithAnEarlierSavedPlaceAndSurvivesReopening() = libraryTest { path ->
        val chapterId = withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            val reached = PageAnchor(revision.pages[2].id, 0.25)
            db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 0, offset = 0.5).copy(furthest = reached)) }
            db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 1, offset = 0.5).copy(furthest = PageAnchor(revision.pages[1].id, 0.5))) }
            chapter.chapterId
        }

        withLibrary(path) { db ->
            val revision = db.revision(chapterId)
            val progress = db.read { it.readingProgress(chapterId) }

            assertEquals(position(revision.pages[1], 0.5), progress.position)
            assertEquals(PageAnchor(revision.pages[2].id, 0.25), progress.furthest)
        }
    }

    @Test
    fun furthestPointOutsideTheCurrentRevisionIsRefused() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val other = db.write { it.importEdition(LocalEditionImport("Other", null, null, listOf(chapter().copy(fileReference = "other.cbz")))) }
            val otherPage = db.revision(other.chapters.single().chapterId).pages[0]
            val revision = db.revision(chapter.chapterId)

            assertFailsWith<LibraryStaleStateException> {
                db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 0, offset = 0.5).copy(furthest = PageAnchor(otherPage.id, 0.5))) }
            }
            assertNull(db.read { it.readingProgress(chapter.chapterId) }.position)
        }
    }

    @Test
    fun furthestPointMovesToTheSamePageOfANewRevisionOrIsDropped() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val old = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(update(chapter.chapterId, old, page = 1, offset = 0.5)) }
            // A page is inserted before the others, so the old page 2 is now third.
            val inserted = listOf(LocalPageImport("0.png", 3, digest('9'))) + pages
            db.write {
                it.relinkChapter(ChapterRelink(chapter.chapterId, "local/Series/Ch. 1.cbz", old.id, chapter(inserted), allowNewRevision = true))
            }
            val current = db.revision(chapter.chapterId)

            val saved = db.write { it.saveReadingPosition(update(chapter.chapterId, current, page = 0, offset = 0.0)) }

            assertEquals(current.id, saved.revisionId)
            assertEquals(PageAnchor(current.pages[2].id, 0.5), saved.furthest)
        }
        withLibrary(path) { db ->
            val chapterId = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) } }.single().id
            val before = db.revision(chapterId)
            val replaced = pages.mapIndexed { i, p -> p.copy(contentSha256 = digest('0' + i)) }
            db.write { it.relinkChapter(ChapterRelink(chapterId, "local/Series/Ch. 1.cbz", before.id, chapter(replaced), allowNewRevision = true)) }
            val current = db.revision(chapterId)

            val saved = db.write { it.saveReadingPosition(update(chapterId, current, page = 0, offset = 0.25)) }

            assertEquals(PageAnchor(current.pages[0].id, 0.25), saved.furthest)
        }
    }

    @Test
    fun anchorIsCarriedOnlyToAPageWithTheSameImage() {
        fun page(id: String, ordinal: Int, name: String, sha: String?) = PageReference(PageId(id), ordinal, name, ordinal, sha, null)
        val chapterId = ChapterId("c")
        val old = ManifestRevision(
            ManifestRevisionId("r1"), chapterId, 1,
            listOf(page("p1", 0, "1.png", digest('a')), page("p2", 1, "2.png", digest('b')), page("p3", 2, "3.png", null)),
            null,
        )
        val renamed = ManifestRevision(
            ManifestRevisionId("r2"), chapterId, 2,
            listOf(page("q1", 0, "2.png", digest('x')), page("q2", 1, "1.png", digest('b')), page("q3", 2, "3.png", null)),
            null,
        )
        val repeated = ManifestRevision(
            ManifestRevisionId("r3"), chapterId, 3,
            listOf(page("s1", 0, "a.png", digest('b')), page("s2", 1, "b.png", digest('b'))),
            null,
        )
        val revisions = listOf(old)

        // Same bytes under another name and position.
        assertEquals(PageAnchor(PageId("q2"), 0.5), renamed.carry(PageAnchor(PageId("p2"), 0.5), revisions))
        // Same name and position, other bytes.
        assertNull(renamed.carry(PageAnchor(PageId("p1"), 0.5), revisions))
        // No digest to compare.
        assertNull(renamed.carry(PageAnchor(PageId("p3"), 0.5), revisions))
        // The image appears twice and neither copy has the old name.
        assertNull(repeated.carry(PageAnchor(PageId("p2"), 0.5), revisions))
        // A page of the revision itself stays.
        assertEquals(PageAnchor(PageId("q1"), 0.1), renamed.carry(PageAnchor(PageId("q1"), 0.1), revisions))
        // A page the given revisions do not know.
        assertNull(renamed.carry(PageAnchor(PageId("missing"), 0.1), revisions))
    }

    @Test
    fun unchangedImportAddsSizesToPagesIndexedWithoutThem() = libraryTest { path ->
        withLibrary(path) { db ->
            val withoutSizes = pages.map { it.copy(size = null) }
            val first = db.write { it.importEdition(LocalEditionImport("Series", null, null, listOf(chapter(withoutSizes)))) }.chapters.single()
            assertEquals(listOf(null, null, null), db.revision(first.chapterId).pages.map { it.size })

            val again = db.write { it.importEdition(LocalEditionImport("Series", null, null, listOf(chapter()))) }.chapters.single()

            assertEquals(ChapterImportOutcome.Unchanged, again.outcome)
            val revision = db.revision(first.chapterId)
            assertEquals(first.manifestRevisionId, revision.id)
            assertEquals(pages.map { it.size }, revision.pages.map { it.size })
        }
    }

    @Test
    fun newRevisionStoresPageSizes() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()

            assertEquals(pages.map { it.size }, db.revision(chapter.chapterId).pages.map { it.size })
        }
    }

    private fun completion(chapterId: ChapterId, revision: ManifestRevision, page: Int, offset: Double, generation: Long = 0) =
        update(chapterId, revision, page, offset, generation).copy(completed = true)

    private fun completionRows(path: String): List<String> = withRawConnection(path) { connection ->
        connection.texts("SELECT chapter_id || ' ' || generation || ' ' || manifest_revision_id FROM chapter_completion ORDER BY generation")
    }

    @Test
    fun completionIsStoredWithThePositionAndSurvivesReopening() = libraryTest { path ->
        val (chapterId, revision) = withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            val saved = db.write { it.saveReadingPosition(completion(chapter.chapterId, revision, page = 2, offset = 0.5)) }
            assertEquals(true, saved.completed)
            chapter.chapterId to revision
        }

        withLibrary(path) { db ->
            val progress = db.read { it.readingProgress(chapterId) }
            assertEquals(ReadingProgress(chapterId, 0, revision.id, position(revision.pages[2], 0.5), PageAnchor(revision.pages[2].id, 0.5), completed = true), progress)
        }
        assertEquals(listOf("${chapterId.value} 0 ${revision.id.value}"), completionRows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun readingAgainFromTheStartKeepsTheCompletionAndTheFurthestPoint() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(completion(chapter.chapterId, revision, page = 2, offset = 0.5)) }

            val reread = db.write { it.saveReadingPosition(update(chapter.chapterId, revision, page = 0, offset = 0.0)) }

            assertEquals(position(revision.pages[0], 0.0), reread.position)
            assertEquals(PageAnchor(revision.pages[2].id, 0.5), reread.furthest)
            assertEquals(true, reread.completed)
            assertEquals(true, db.read { it.readingProgress(chapter.chapterId) }.completed)
        }
    }

    @Test
    fun completingAgainInTheSameGenerationIsRecordedOnce() = libraryTest { path ->
        val chapterId = withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(completion(chapter.chapterId, revision, page = 2, offset = 0.5)) }
            db.write { it.saveReadingPosition(completion(chapter.chapterId, revision, page = 2, offset = 0.9)) }
            chapter.chapterId
        }

        assertEquals(1, completionRows(path).size)
        assertEquals(1, withRawConnection(path) { it.long("SELECT count(*) FROM chapter_completion WHERE chapter_id = '${chapterId.value}'") })
    }

    @Test
    fun completionFromAnOlderRevisionOrGenerationIsRefusedAndNothingChanges() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()
            val old = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(update(chapter.chapterId, old, page = 0, offset = 0.5)) }
            val before = db.read { it.readingProgress(chapter.chapterId) }

            assertFailsWith<ReadingStateResetException> {
                db.write { it.saveReadingPosition(completion(chapter.chapterId, old, page = 2, offset = 0.5, generation = 1)) }
            }
            val changed = pages.mapIndexed { i, p -> p.copy(contentSha256 = digest('d' + i)) }
            db.write {
                it.relinkChapter(ChapterRelink(chapter.chapterId, "local/Series/Ch. 1.cbz", old.id, chapter(changed), allowNewRevision = true))
            }
            val stale = assertFailsWith<LibraryStaleStateException> {
                db.write { it.saveReadingPosition(completion(chapter.chapterId, old, page = 2, offset = 0.5)) }
            }

            assertEquals(false, stale is ReadingStateResetException, "A changed file is not a reset.")
            assertEquals(before, db.read { it.readingProgress(chapter.chapterId) })
        }
        assertEquals(emptyList(), completionRows(path))
    }

    @Test
    fun resetStartsANewGenerationWithoutPositionOrCompletionAndKeepsEarlierCompletions() = libraryTest { path ->
        val (chapterId, revision) = withLibrary(path) { db ->
            val chapter = db.importChapter()
            val revision = db.revision(chapter.chapterId)
            db.write { it.saveReadingPosition(completion(chapter.chapterId, revision, page = 2, offset = 0.5)) }

            val reset = db.write { it.resetReading(chapter.chapterId, expectedGeneration = 0) }

            assertEquals(ReadingProgress(chapter.chapterId, 1, null, null, null, completed = false), reset)
            chapter.chapterId to revision
        }

        withLibrary(path) { db ->
            assertEquals(ReadingProgress(chapterId, 1, null, null, null), db.read { it.readingProgress(chapterId) })
            assertFailsWith<ReadingStateResetException> {
                db.write { it.saveReadingPosition(completion(chapterId, revision, page = 1, offset = 0.5, generation = 0)) }
            }
            assertFailsWith<ReadingStateResetException> { db.write { it.resetReading(chapterId, expectedGeneration = 0) } }
            assertEquals(ReadingProgress(chapterId, 1, null, null, null), db.read { it.readingProgress(chapterId) })

            val again = db.write { it.saveReadingPosition(completion(chapterId, revision, page = 1, offset = 0.5, generation = 1)) }
            assertEquals(true, again.completed)
            assertEquals(PageAnchor(revision.pages[1].id, 0.5), again.furthest)
        }
        assertEquals(listOf("${chapterId.value} 0 ${revision.id.value}", "${chapterId.value} 1 ${revision.id.value}"), completionRows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun unreadChapterCanBeResetBeforeAnyPositionWasSaved() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importChapter()

            assertEquals(ReadingProgress(chapter.chapterId, 1, null, null, null), db.write { it.resetReading(chapter.chapterId, expectedGeneration = 0) })
            assertEquals(1, db.read { it.readingProgress(chapter.chapterId) }.generation)
        }
    }
}
