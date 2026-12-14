package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Favorites, categories, bookmarks, read marks, history and removal, on the synthetic seed library. */
class LibraryOrganizationTest {

    private val t0 = Instant.fromEpochMilliseconds(1_700_000_000_000)

    /** The seed library as imported: each edition's ID and its chapters' IDs by file name. */
    private class Seed(val standard: EditionImportResult, val collector: EditionImportResult) {
        fun standard(file: String) = chapterOf(SyntheticSeed.standard, standard, file)

        fun collector(file: String) = chapterOf(SyntheticSeed.collector, collector, file)

        private fun chapterOf(edition: LocalEditionImport, result: EditionImportResult, file: String): ChapterId {
            val index = edition.chapters.indexOfFirst { it.fileReference.endsWith("/$file") }
            check(index >= 0) { "No $file" }
            return result.chapters[index].chapterId
        }
    }

    private suspend fun LibraryDatabase.importSeed() = Seed(
        write { it.importEdition(SyntheticSeed.standard) },
        write { it.importEdition(SyntheticSeed.collector) },
    )

    private suspend fun LibraryDatabase.read(chapterId: ChapterId, page: Int, offset: Double, at: Instant, completed: Boolean = false): ReadingProgress {
        val revision = read { it.manifestRevisions(chapterId).last() }
        val generation = read { it.readingProgress(chapterId) }.generation
        val position = ReadingPosition(PageAnchor(revision.pages[page].id, offset), ReadingMode.Continuous, ReadingDirection.TopToBottom)
        return write { it.saveReadingPosition(ReadingPositionUpdate(chapterId, generation, revision.id, position, completed = completed, readAt = at)) }
    }

    private fun completionRows(path: String, chapterId: ChapterId): List<String> = withRawConnection(path) { connection ->
        connection.texts("SELECT generation || '' FROM chapter_completion WHERE chapter_id = '${chapterId.value}' ORDER BY generation")
    }

    @Test
    fun seedImportKeepsTwoEditionsAndBothTranslationsOf42Apart() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()

            assertNotEquals(seed.standard.editionId, seed.collector.editionId)
            assertNotEquals(seed.standard.seriesId, seed.collector.seriesId)
            val a = seed.standard("Ch. 42 - Translation A.cbz")
            val b = seed.standard("Ch. 42 - Translation B.cbz")
            assertNotEquals(a, b)
            assertNotEquals(seed.standard("Ch. 41.cbz"), seed.collector("Ch. 41.cbz"))
            assertEquals(LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10), db.counts())
        }
    }

    @Test
    fun resettingOnlyTranslationBKeepsAReadTheExtraBookmarkedAndTheHistoryOfB() = libraryTest { path ->
        val seed = withLibrary(path) { db ->
            val seed = db.importSeed()
            val a = seed.standard("Ch. 42 - Translation A.cbz")
            val b = seed.standard("Ch. 42 - Translation B.cbz")
            db.write { it.markRead(a, it.manifestRevisions(a).last().id, expectedGeneration = 0) }
            db.read(b, page = 1, offset = 0.5, at = t0)
            db.read(b, page = 2, offset = 0.5, at = t0 + 1.minutes, completed = true)
            db.write { it.setBookmark(seed.standard("Ch. 42.5 - Extra.cbz"), bookmarked = true) }
            db.read(seed.collector("Ch. 42.cbz"), page = 1, offset = 0.5, at = t0 + 2.minutes)

            val reset = db.write { it.resetReading(b, expectedGeneration = 0) }

            assertEquals(ReadingProgress(b, 1, null, null, null, completed = false), reset)
            seed
        }

        withLibrary(path) { db ->
            val a = seed.standard("Ch. 42 - Translation A.cbz")
            val b = seed.standard("Ch. 42 - Translation B.cbz")
            val collector42 = seed.collector("Ch. 42.cbz")
            db.read { reader ->
                assertEquals(ReadingProgress(a, 0, null, null, null, completed = true), reader.readingProgress(a))
                assertEquals(ReadingProgress(b, 1, null, null, null, completed = false), reader.readingProgress(b))
                assertTrue(reader.isBookmarked(seed.standard("Ch. 42.5 - Extra.cbz")))
                val collectorPage = reader.manifestRevisions(collector42).last().pages[1].id
                assertEquals(PageAnchor(collectorPage, 0.5), reader.readingProgress(collector42).position?.anchor)
                assertEquals(
                    listOf(ReadingHistoryEntry(collector42, t0 + 2.minutes), ReadingHistoryEntry(b, t0 + 1.minutes)),
                    reader.readingHistory(limit = 10),
                )
            }
        }
        assertEquals(listOf("0"), completionRows(path, seed.standard("Ch. 42 - Translation B.cbz")))
        assertEquals(listOf("0"), completionRows(path, seed.standard("Ch. 42 - Translation A.cbz")))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun standard41IsMarkedReadThenUnreadWithoutTouchingCollector41() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()
            val standard41 = seed.standard("Ch. 41.cbz")
            val collector41 = seed.collector("Ch. 41.cbz")

            assertEquals(true, db.write { it.markRead(standard41, it.manifestRevisions(standard41).last().id, expectedGeneration = 0) }.completed)
            assertEquals(false, db.read { it.readingProgress(collector41) }.completed)

            assertEquals(ReadingProgress(standard41, 1, null, null, null), db.write { it.resetReading(standard41, expectedGeneration = 0) })
            assertEquals(ReadingProgress(collector41, 0, null, null, null), db.read { it.readingProgress(collector41) })
            assertEquals(emptyList(), db.read { it.readingHistory(limit = 10) })
        }
    }

    @Test
    fun markingReadKeepsThePlaceAndTheHistoryAsTheyWere() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importSeed().standard("Ch. 43.cbz")
            val placed = db.read(chapter, page = 1, offset = 0.25, at = t0)

            val marked = db.write { it.markRead(chapter, it.manifestRevisions(chapter).last().id, expectedGeneration = 0) }
            db.write { it.markRead(chapter, it.manifestRevisions(chapter).last().id, expectedGeneration = 0) }

            assertEquals(placed.copy(completed = true), marked)
            assertEquals(placed.copy(completed = true), db.read { it.readingProgress(chapter) })
            assertEquals(listOf(ReadingHistoryEntry(chapter, t0)), db.read { it.readingHistory(limit = 10) })
        }
    }

    @Test
    fun markFromBeforeAResetIsRefusedAndChangesNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importSeed().standard("Ch. 43.cbz")
            db.write { it.resetReading(chapter, expectedGeneration = 0) }

            assertFailsWith<ReadingStateResetException> { db.write { it.markRead(chapter, it.manifestRevisions(chapter).last().id, expectedGeneration = 0) } }

            assertEquals(ReadingProgress(chapter, 1, null, null, null), db.read { it.readingProgress(chapter) })
        }
    }

    /** Replaces the pages of the seed's [file] in Standard with one page fewer, as a rescan that updates it does. */
    private suspend fun LibraryDatabase.replacePages(file: String) = write { writer ->
        val edition = SyntheticSeed.standard
        writer.importEdition(edition.copy(chapters = edition.chapters.map { if (it.fileReference.endsWith("/$file")) it.copy(pages = it.pages.dropLast(1)) else it }))
    }

    @Test
    fun markMadeOnPagesThatWereSinceReplacedIsRefusedAndChangesNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importSeed().standard("Ch. 43.cbz")
            val shown = db.read { it.manifestRevisions(chapter).last().id }
            db.replacePages("Ch. 43.cbz")
            val before = db.read { it.readingProgress(chapter) }

            assertFailsWith<LibraryStaleStateException> { db.write { it.markRead(chapter, shown, expectedGeneration = 0) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.resetReading(chapter, expectedGeneration = 0, expectedRevision = shown) } }

            assertEquals(before, db.read { it.readingProgress(chapter) })
            assertEquals(emptyList(), completionRows(path, chapter))
            val current = db.read { it.manifestRevisions(chapter).last().id }
            assertEquals(true, db.write { it.markRead(chapter, current, expectedGeneration = 0) }.completed)
        }
    }

    @Test
    fun historyWithoutHiddenCategoriesLeavesThemOutBeforeItsLimitAndListsEachChapterOnce() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()
            val visible = seed.collector("Ch. 41.cbz")
            db.read(visible, page = 0, offset = 0.5, at = t0)
            val standard = SyntheticSeed.standard.chapters.map { seed.standard(it.fileReference.substringAfterLast('/')) }
            standard.forEachIndexed { index, chapter -> db.read(chapter, page = 0, offset = 0.5, at = t0 + (index + 1).minutes) }
            db.write { writer ->
                for (name in listOf("Hidden", "Also hidden")) {
                    val category = writer.createCategory(name)
                    writer.setCategoryHidden(category, hidden = true)
                    writer.setCategoryMembership(seed.standard.editionId, category, member = true)
                }
            }

            assertEquals(listOf(ReadingHistoryEntry(visible, t0)), db.read { it.readingHistory(limit = 2, includeHidden = false) })
            assertEquals(standard.reversed().take(2), db.read { it.readingHistory(limit = 2) }.map { it.chapterId })
            assertEquals(standard.reversed() + visible, db.read { it.readingHistory(limit = 10, includeHidden = true) }.map { it.chapterId })
        }
    }

    @Test
    fun categoryNamesMatchIgnoringOnlyTheCaseOfAsciiLetters() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.createCategory("Été") }
            db.write { it.createCategory("été") }

            assertFailsWith<CategoryNameTakenException> { db.write { it.createCategory("éTé") } }
            assertEquals(listOf("Été", "été"), db.read { reader -> reader.categories().map { it.name } })
        }
    }

    @Test
    fun saveFromBeforeAResetLeavesTheHistoryAsItWas() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = db.importSeed().standard("Ch. 43.cbz")
            db.read(chapter, page = 0, offset = 0.5, at = t0)
            val revision = db.read { it.manifestRevisions(chapter).last() }
            db.write { it.resetReading(chapter, expectedGeneration = 0) }
            val late = ReadingPosition(PageAnchor(revision.pages[2].id, 0.5), ReadingMode.Continuous, ReadingDirection.TopToBottom)

            assertFailsWith<ReadingStateResetException> {
                db.write { it.saveReadingPosition(ReadingPositionUpdate(chapter, 0, revision.id, late, completed = true, readAt = t0 + 5.minutes)) }
            }

            assertEquals(listOf(ReadingHistoryEntry(chapter, t0)), db.read { it.readingHistory(limit = 10) })
            assertEquals(ReadingProgress(chapter, 1, null, null, null), db.read { it.readingProgress(chapter) })
        }
    }

    @Test
    fun historyKeepsTheLatestReadingTimeOfEachChapterEvenWhenAnOlderSaveArrivesLate() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()
            val first = seed.standard("Ch. 41.cbz")
            val second = seed.collector("Ch. 41.cbz")
            db.read(first, page = 0, offset = 0.5, at = t0 + 5.minutes)
            db.read(first, page = 1, offset = 0.5, at = t0)
            db.read(second, page = 0, offset = 0.5, at = t0 + 3.minutes)

            assertEquals(
                listOf(ReadingHistoryEntry(first, t0 + 5.minutes), ReadingHistoryEntry(second, t0 + 3.minutes)),
                db.read { it.readingHistory(limit = 10) },
            )
            assertEquals(listOf(ReadingHistoryEntry(first, t0 + 5.minutes)), db.read { it.readingHistory(limit = 1) })
        }
    }

    @Test
    fun favoritesCategoriesAndBookmarksSurviveReopening() = libraryTest { path ->
        val (seed, categories) = withLibrary(path) { db ->
            val seed = db.importSeed()
            val reading = db.write { it.createCategory("Fixture Reading") }
            val hidden = db.write { it.createCategory("Fixture Hidden") }
            db.write { writer ->
                writer.setCategoryHidden(hidden, hidden = true)
                writer.setCategoryMembership(seed.standard.editionId, reading, member = true)
                writer.setCategoryMembership(seed.collector.editionId, hidden, member = true)
                writer.setCategoryMembership(seed.collector.editionId, hidden, member = true)
                writer.setFavorite(seed.standard.editionId, favorite = true)
                writer.setBookmark(seed.standard("Ch. 42.5 - Extra.cbz"), bookmarked = true)
            }
            seed to (reading to hidden)
        }
        val (reading, hidden) = categories

        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(listOf(CategoryRecord(reading, "Fixture Reading", hidden = false), CategoryRecord(hidden, "Fixture Hidden", hidden = true)), reader.categories())
                assertEquals(listOf(reading), reader.categoriesOf(seed.standard.editionId))
                assertEquals(listOf(hidden), reader.categoriesOf(seed.collector.editionId))
                assertEquals(listOf(true, false), reader.series().flatMap { reader.editions(it.id) }.map { it.favorite })
                assertTrue(reader.isBookmarked(seed.standard("Ch. 42.5 - Extra.cbz")))
            }
            val taken = assertFailsWith<CategoryNameTakenException> {
                db.write { writer ->
                    writer.setFavorite(seed.collector.editionId, favorite = true)
                    writer.createCategory("fixture reading")
                }
            }
            assertEquals("fixture reading", taken.name)
            assertEquals(listOf(true, false), db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.map { it.favorite } })

            db.write { writer ->
                writer.renameCategory(reading, "Reading now")
                writer.setCategoryMembership(seed.standard.editionId, reading, member = false)
                writer.setBookmark(seed.standard("Ch. 42.5 - Extra.cbz"), bookmarked = false)
                writer.deleteCategory(hidden)
            }
            db.read { reader ->
                assertEquals(listOf(CategoryRecord(reading, "Reading now", hidden = false)), reader.categories())
                assertEquals(emptyList(), reader.categoriesOf(seed.collector.editionId))
                assertEquals(emptyList(), reader.categoriesOf(seed.standard.editionId))
                assertEquals(false, reader.isBookmarked(seed.standard("Ch. 42.5 - Extra.cbz")))
            }
            assertEquals(LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10), db.counts())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun removingStandardKeepsEveryRowOutOfHistoryAndRestoringBringsItBackUnchanged() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()
            val standard43 = seed.standard("Ch. 43.cbz")
            val collector43 = seed.collector("Ch. 43.cbz")
            db.read(standard43, page = 2, offset = 0.5, at = t0, completed = true)
            db.read(collector43, page = 0, offset = 0.5, at = t0 + 1.minutes)
            db.write { it.setBookmark(seed.standard("Ch. 42.5 - Extra.cbz"), bookmarked = true) }
            val before = db.contents()

            db.write { it.removeEdition(seed.standard.editionId, removedAt = t0 + 2.minutes) }

            assertEquals(before, db.contents())
            db.read { reader ->
                assertEquals(listOf(t0 + 2.minutes, null), reader.series().flatMap { reader.editions(it.id) }.map { it.removedAt })
                assertEquals(listOf(ReadingHistoryEntry(collector43, t0 + 1.minutes)), reader.readingHistory(limit = 10))
                assertEquals(true, reader.readingProgress(standard43).completed)
                assertTrue(reader.isBookmarked(seed.standard("Ch. 42.5 - Extra.cbz")))
            }
            assertFailsWith<LibraryStaleStateException> { db.write { it.removeEdition(seed.standard.editionId, removedAt = t0) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.restoreEdition(seed.collector.editionId) } }
        }

        withLibrary(path) { db ->
            val standard = db.editionIds().first()
            assertEquals(t0 + 2.minutes, db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.first().removedAt })
            db.write { it.restoreEdition(standard) }

            db.read { reader ->
                assertEquals(listOf(null, null), reader.series().flatMap { reader.editions(it.id) }.map { it.removedAt })
                assertEquals(2, reader.readingHistory(limit = 10).size)
            }
            assertEquals(LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10), db.counts())
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    private suspend fun LibraryDatabase.editionIds(): List<EditionId> =
        read { reader -> reader.series().flatMap { reader.editions(it.id) }.map { it.id } }

    @Test
    fun importingARemovedEditionAgainRestoresItWithTheSameIdentities() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()
            val before = db.contents()
            db.write { it.removeEdition(seed.standard.editionId, removedAt = t0) }

            val again = db.write { it.importEdition(SyntheticSeed.standard) }

            assertTrue(again.restored)
            assertEquals(seed.standard.editionId, again.editionId)
            assertEquals(seed.standard.chapters.map { it.chapterId }, again.chapters.map { it.chapterId })
            assertEquals(before, db.contents())
            assertNull(db.read { reader -> reader.editions(seed.standard.seriesId).single().removedAt })
            assertEquals(false, db.write { it.importEdition(SyntheticSeed.collector) }.restored)
        }
    }

    @Test
    fun importSpanningARemovedEditionAndAnotherIsRefusedAndChangesNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val seed = db.importSeed()
            db.write { it.removeEdition(seed.standard.editionId, removedAt = t0) }
            val before = db.contents()
            val mixed = LocalEditionImport(
                seriesTitle = "Mixed",
                editionName = null,
                containerReference = null,
                chapters = listOf(SyntheticSeed.standard.chapters[0], SyntheticSeed.collector.chapters[1]),
            )

            assertFailsWith<LibraryImportConflictException> { db.write { it.importEdition(mixed) } }

            assertEquals(before, db.contents())
            assertEquals(t0, db.read { reader -> reader.editions(seed.standard.seriesId).single().removedAt })
        }
    }
}
