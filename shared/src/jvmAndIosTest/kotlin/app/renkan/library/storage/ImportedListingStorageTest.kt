package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal suspend fun seedOutside(path: String) {
    val hidden = (1..51).map { index ->
        ImportFixture.title(
            "hidden-$index", source = "0", added = false, mustStayHidden = true, categories = setOf(0, 1),
            chapters = listOf(ImportFixture.chapter("h-$index", history = ImportedHistoryFacts(100L + index, null))),
        ).copy(shownTitle = "Private $index")
    }
    val visible = (1..51).map { index ->
        ImportFixture.title(
            "visible-$index", added = false,
            chapters = listOf(ImportFixture.chapter("v-$index", history = ImportedHistoryFacts(index.toLong(), null))),
        ).copy(shownTitle = "Visible $index")
    }
    val counts = mapOf(
        ImportRecord.Nonmember to 102, ImportRecord.Chapter to 102, ImportRecord.History to 102,
        ImportRecord.Assignment to 102, ImportRecord.Category to 2,
    ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
    withLibrary(path) { db ->
        db.write { writer ->
            writer.imports.restoreFresh(
                ImportFixture.attempt(),
                ImportFixture.restore(hidden + visible, counts, listOf(ImportFixture.open, ImportFixture.hidden)),
                ImportFixture.at,
            )
        }
    }
}

class ImportedListingStorageTest {
    @Test
    fun aVisiblePageSkipsMixedAssignmentsAndAStaleDetailCannotRevealOne() = libraryTest { path ->
        seedOutside(path)
        withLibrary(path) { db ->
            val categories = db.read { it.categories() }
            val hidden = categories.single { it.hidden }.id
            val open = categories.single { !it.hidden }.id
            assertEquals(OutsideCounts(51, 51), db.read { it.display.outsideCounts() })
            val first = db.read { it.display.outsideTitles(hiddenCategory = null, page = 0) }
            val second = db.read { it.display.outsideTitles(hiddenCategory = null, page = 1) }
            assertEquals((1..50).map { "Visible $it" }, first.rows.map { it.seriesTitle })
            assertEquals("Visible 51", second.rows.single().seriesTitle)
            assertTrue(first.hasNext && !second.hasNext)
            val privateId = db.read { it.display.outsideTitles(hiddenCategory = hidden, page = 0) }.rows.first().editionId
            db.read { reader ->
                assertNull(reader.display.outsideDetails(privateId, hiddenCategory = null, page = 0))
                assertNull(reader.display.outsideDetails(privateId, hiddenCategory = open, page = 0))
                assertEquals("Private 1", reader.display.outsideDetails(privateId, hiddenCategory = hidden, page = 0)?.title?.seriesTitle)
            }
            db.write { it.setCategoryHidden(open, true) }
            db.write { it.deleteCategory(hidden) }
            db.read { reader ->
                assertNull(reader.display.outsideDetails(privateId, hiddenCategory = hidden, page = 0))
                assertNull(reader.display.outsideDetails(privateId, hiddenCategory = null, page = 0))
                assertEquals("Private 1", reader.display.outsideDetails(privateId, hiddenCategory = open, page = 0)?.title?.seriesTitle)
            }
        }
    }

    @Test
    fun warningCountsOnlyTitlesLosingTheirLastHiddenCategory() = libraryTest { path ->
        seedOutside(path)
        withLibrary(path) { db ->
            val hidden = db.read { it.categories().single { it.hidden } }
            val open = db.read { it.categories().single { !it.hidden } }
            assertEquals(CategoryImpact(hidden, 51, 0, 51, 0), db.read { it.display.categoryImpact(hidden.id) })
            db.write { it.setCategoryHidden(open.id, true) }
            assertEquals(CategoryImpact(hidden, 51, 0, 0, 0), db.read { it.display.categoryImpact(hidden.id) })
        }
    }

    @Test
    fun detailsArePagedAndClearingTheLastChapterKeepsItsBookmarkAndHistory() = libraryTest { path ->
        val chapters = (1..51).map { index ->
            ImportFixture.chapter(
                "chapter-$index", order = index.toLong(), translation = "Group $index",
                reading = ImportedReadingFacts(lastPage = Long.MAX_VALUE, isBookmarked = true),
                history = ImportedHistoryFacts(1, null),
            )
        }
        val title = ImportFixture.title("title", added = false, chapters = chapters)
        val counts = mapOf(
            ImportRecord.Nonmember to 1, ImportRecord.Chapter to 51, ImportRecord.Reading to 51, ImportRecord.History to 51,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val edition = withLibrary(path) { db ->
            val restore = ImportFixture.restore(listOf(title), counts, emptyList())
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) }
            val id = db.read { it.display.outsideTitles(null, 0).rows.single().editionId }
            val first = db.read { it.display.outsideDetails(id, null, 0)!!.chapters }
            val second = db.read { it.display.outsideDetails(id, null, 1)!!.chapters }
            assertEquals((51 downTo 2).map { "Group $it" }, first.rows.map { it.translation })
            assertTrue(first.hasNext && !second.hasNext)
            val last = second.rows.single()
            assertEquals("Group 1", last.translation)
            assertEquals(Long.MAX_VALUE, last.claim?.lastPage)
            db.write { it.imports.discardReading(last.id, last.generation) }
            id
        }
        withLibrary(path) { db ->
            val last = db.read { it.display.outsideDetails(edition, null, 1)!!.chapters.rows.single() }
            assertNull(last.claim)
            assertTrue(last.bookmark)
            assertEquals(1L, last.readAt?.toEpochMilliseconds())
            assertEquals(last.id, db.read { it.display.history(1, false).single().chapterId })
        }
    }

    @Test
    fun aTitleSaysWhetherAFileIsBoundToItOrToOneOfItsChapters() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) } }
        val (edition, chapter) = withLibrary(path) { db ->
            db.read { reader ->
                val members = reader.display.members()
                // Nothing is bound to any of them yet.
                assertTrue(members.none { it.hasFile })
                val member = members.first { reader.display.chapters(it.edition.id).isNotEmpty() }
                member.edition.id to reader.display.chapters(member.edition.id).first().id
            }
        }

        rawExecute(path, "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('bound', 'local/kept', '${chapter.value}')")
        withLibrary(path) { db -> assertTrue(db.read { it.display.member(edition)!!.hasFile }) }

        rawExecute(
            path,
            "DELETE FROM local_file_binding WHERE id = 'bound'",
            "INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('held', 'local/folder', '${edition.value}')",
        )
        withLibrary(path) { db -> assertTrue(db.read { it.display.member(edition)!!.hasFile }) }
    }

    @Test
    fun aRemovedTitleIsNotOutsideTheLibrary() = libraryTest { path ->
        seedOutside(path)
        val (hidden, visible, private) = withLibrary(path) { db ->
            val hidden = db.read { it.categories().single { it.hidden }.id }
            Triple(
                hidden,
                db.read { it.display.outsideTitles(hiddenCategory = null, page = 0) }.rows.first().editionId,
                db.read { it.display.outsideTitles(hiddenCategory = hidden, page = 0) }.rows.first().editionId,
            )
        }
        rawExecute(path, "UPDATE edition SET removed_at = 1700000000000 WHERE id IN ('${visible.value}', '${private.value}')")
        withLibrary(path) { db ->
            assertEquals(OutsideCounts(50, 50), db.read { it.display.outsideCounts() })
            db.read { reader ->
                assertTrue((0..1).flatMap { reader.display.outsideTitles(null, it).rows }.none { it.editionId == visible })
                assertTrue((0..1).flatMap { reader.display.outsideTitles(hidden, it).rows }.none { it.editionId == private })
                assertNull(reader.display.outsideDetails(visible, hiddenCategory = null, page = 0))
                assertNull(reader.display.outsideDetails(private, hiddenCategory = hidden, page = 0))
            }
        }
    }

    @Test
    fun localDateWinsTiesAndRemovalSuppressesBothKindsOfHistory() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
        }
        rawExecute(path, "INSERT INTO reading_history SELECT chapter_id, -1 FROM imported_chapter WHERE read_at > 0")
        withLibrary(path) { db ->
            val history = db.read { it.display.history(10, false) }
            assertEquals(listOf(false, true), history.map { it.fromBackup })
            assertEquals(listOf(-1L, -1L), history.map { it.readAt.toEpochMilliseconds() })
            assertTrue(history.all { it.disconnected })
            val edition = history.first().editionId
            db.write { it.removeEdition(edition, ImportFixture.at) }
            assertTrue(db.read { it.display.history(10, true) }.isEmpty())
            db.write { it.restoreEdition(edition) }
            assertEquals(history.map { it.chapterId }, db.read { it.display.history(10, true) }.map { it.chapterId })
        }
    }
}
