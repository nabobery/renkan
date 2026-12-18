package app.renkan.library.storage

import app.renkan.backup.Omission
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewSelection
import app.renkan.backup.RecordCount
import app.renkan.backup.RestoreDecisions
import app.renkan.backup.ValidatedSearch
import app.renkan.backup.androidContents
import app.renkan.backup.category
import app.renkan.backup.decoded
import app.renkan.backup.previewOf
import app.renkan.backup.admitted
import app.renkan.backup.generatedSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImportedSearchTest {
    private suspend fun variants() = admitted {
        generatedSearch()
        generatedSearch(0)
    }

    @Test
    fun directWriterRefusesEquivalentSearchesEvenFromDifferentDecodes() = libraryTest { path ->
        val rows = variants()
        val copies = rows + variants()
        val attempt = ImportFixture.attempt()
        fun restore(input: List<ValidatedSearch>): FreshRestore {
            val totals = mapOf(ImportRecord.Category to 1, ImportRecord.SavedSearch to input.size)
            return FreshRestore(emptyMap(), listOf(ImportFixture.open), emptySequence(), totals.mapValues { mapOf(ImportOutcome.Stored to it.value) }, input)
        }
        withLibrary(path) { db ->
            assertFailsWith<IllegalArgumentException> {
                db.write { it.imports.restoreFresh(attempt, restore(copies), ImportFixture.at) }
            }
        }
        assertTrue(libraryRows(path).isEmpty())
        withLibrary(path) { db ->
            val receipt = db.write { it.imports.restoreFresh(attempt, restore(rows), ImportFixture.at) }
            assertEquals(2, receipt.counts[ImportRecord.SavedSearch]?.get(ImportOutcome.Stored))
        }
    }

    @Test
    fun mixedSearchOmissionsAgreeWithTheReceiptWhetherChosenOrNot() {
        for (chosen in listOf(false, true)) libraryTest { path ->
            val contents = androidContents(decoded {
                category("Reading", 1)
                repeat(2) { generatedSearch(7, query = "kept") }
                generatedSearch(7, filters = "invalid")
                generatedSearch(7, name = " ")
            })
            val groups = if (chosen) setOf(PreviewGroup.Categories, PreviewGroup.SavedSearches) else setOf(PreviewGroup.Categories)
            val decisions = RestoreDecisions(contents, groups)
            val preview = previewOf(contents, PreviewSelection(groups), emptyList())
            val shown = preview.groups.single { it.group == PreviewGroup.SavedSearches }.count
            val expected = if (chosen) {
                RecordCount(4, 1, mapOf(Omission.Repeated to 1, Omission.Unsupported to 1, Omission.Unstorable to 1))
            } else RecordCount(4, 0, mapOf(Omission.NotSelected to 4))
            assertEquals(expected, shown)
            val outcomes = contents.searches.indices.groupingBy { i ->
                ImportOutcome.valueOf(decisions.savedSearch(i)?.name ?: "Stored")
            }.eachCount()
            val counts = mapOf(ImportRecord.Category to mapOf(ImportOutcome.Stored to 1), ImportRecord.SavedSearch to outcomes)
            val restore = FreshRestore(contents.sourceLabels(), listOf(ImportFixture.open), emptySequence(), counts, decisions.selectedSearches())
            val attempt = ImportFixture.attempt(groups = groups.map { ImportGroup.valueOf(it.name) }.toSet())
            withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
            withLibrary(path) { db ->
                val receipt = db.read { it.imports.receipt(attempt.id)!! }
                assertEquals(attempt.groups, receipt.attempt.groups)
                val saved = receipt.counts.getValue(ImportRecord.SavedSearch)
                assertEquals(expected.included, saved[ImportOutcome.Stored] ?: 0)
                assertEquals(expected.omitted.mapKeys { ImportOutcome.valueOf(it.key.name) }, saved - ImportOutcome.Stored)
            }
            withRawConnection(path) { db ->
                assertEquals(expected.included.toLong(), db.long("SELECT count(*) FROM imported_source"))
                val actual = db.rows("SELECT source_key, source_written, name, query, filters FROM imported_saved_search")
                assertTrue(actual == if (chosen) listOf("7|1|Synthetic|kept|NULL") else emptyList())
            }
        }
    }

    @Test
    fun exactNullableTextAndLabelsAreFrozenBeforeTitlesAreRead() = libraryTest { path ->
        val rows = admitted {
            generatedSearch(7)
            generatedSearch(7, query = "", filters = "")
            generatedSearch(7, query = " q ", filters = "[]")
        }.toMutableList()
        val labels = mutableMapOf("7" to "Original", "8" to "Unused")
        val titles = sequence {
            labels.clear()
            rows.clear()
            yield(ImportFixture.title("a"))
        }
        val counts = mapOf(ImportRecord.Title to 1, ImportRecord.SavedSearch to 3).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val restore = FreshRestore(labels, emptyList(), titles, counts, rows)
        val attempt = ImportFixture.attempt()
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) }
        }
        fun ids() = withRawConnection(path) { db ->
            assertTrue(db.texts("SELECT label FROM imported_source") == listOf("Original"))
            assertTrue(db.rows("SELECT query, filters FROM imported_saved_search ORDER BY query") == listOf("NULL|NULL", "|", " q |[]"))
            db.texts("SELECT id FROM imported_saved_search ORDER BY id")
        }
        val original = ids()
        assertEquals(3, original.distinct().size)
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
        assertTrue(original == ids())
    }

    @Test
    fun wrongSearchCountRollsBackTheEligibleTitleToo() = libraryTest { path ->
        val rows = variants()
        val counts = mapOf(ImportRecord.Title to 1, ImportRecord.SavedSearch to 1).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val restore = FreshRestore(emptyMap(), emptyList(), sequenceOf(ImportFixture.title("a")), counts, rows)
        withLibrary(path) { db ->
            assertFailsWith<IllegalStateException> {
                db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) }
            }
        }
        assertTrue(libraryRows(path).isEmpty())
    }

    @Test
    fun searchesCannotConsumeFreshnessAndAnEligibleCategoryCan() = libraryTest { path ->
        val rows = variants()
        val attempt = ImportFixture.attempt(groups = setOf(ImportGroup.Categories, ImportGroup.SavedSearches))
        val counts = mapOf(ImportRecord.SavedSearch to mapOf(ImportOutcome.Stored to 2))
        val onlySearches = FreshRestore(emptyMap(), emptyList(), emptySequence(), counts, searches = rows)
        withLibrary(path) { db ->
            assertFailsWith<NothingToImportException> {
                db.write { it.imports.restoreFresh(attempt, onlySearches, ImportFixture.at) }
            }
        }
        assertTrue(libraryRows(path).isEmpty())
        withLibrary(path) { db ->
            assertTrue(db.read { it.imports.isFresh() && it.imports.receipt(attempt.id) == null })
            val confirmed = counts + (ImportRecord.Category to mapOf(ImportOutcome.Stored to 1))
            val valid = FreshRestore(emptyMap(), listOf(ImportFixture.open), emptySequence(), confirmed, searches = rows)
            val receipt = db.write { it.imports.restoreFresh(attempt, valid, ImportFixture.at) }
            assertEquals(confirmed, receipt.counts)
        }
        withLibrary(path) { db ->
            val unread = FreshRestore(emptyMap(), emptyList(), sequence { error("retry consumed titles") }, emptyMap(),
                searches = object : AbstractList<ValidatedSearch>() {
                    override val size: Int get() = error("retry inspected searches")
                    override fun get(index: Int): ValidatedSearch = error("retry consumed searches")
                })
            val retry = db.write { it.imports.restoreFresh(attempt, unread, ImportFixture.at) }
            assertTrue(db.read { it.imports.receipt(attempt.id) == retry })
            assertFailsWith<ImportAttemptMismatchException> {
                db.write { it.imports.restoreFresh(attempt.copy(groups = setOf(ImportGroup.Categories)), unread, ImportFixture.at) }
            }
        }
        withRawConnection(path) { sql ->
            assertEquals(2L, sql.long("SELECT count(*) FROM imported_saved_search"))
            assertEquals(2L, sql.long("SELECT count(DISTINCT source_written) FROM imported_saved_search"))
            assertEquals(1L, sql.long("SELECT count(*) FROM imported_source"))
            assertEquals(0L, sql.long("SELECT count(*) FROM saved_search"))
        }
    }

}

class SearchListingTest {
    private suspend fun seedOutsideWithSearches(path: String) {
        val rows = admitted {
            generatedSearch(71)
            generatedSearch(72)
            generatedSearch(73)
        }
        val titles = listOf(true, false).flatMap { concealed ->
            (1..51).map { position ->
                val key = if (concealed) "h-$position" else "v-$position"
                val time = position.toLong() + if (concealed) 100L else 0L
                ImportFixture.title(
                    key, source = if (concealed) "72" else "73", added = false,
                    mustStayHidden = concealed, categories = if (concealed) setOf(0, 1) else emptySet(),
                    chapters = listOf(ImportFixture.chapter(key, history = ImportedHistoryFacts(time, null))),
                ).copy(shownTitle = key)
            }
        }
        val counts = mapOf(
            ImportRecord.Nonmember to 102, ImportRecord.Chapter to 102, ImportRecord.History to 102,
            ImportRecord.Assignment to 102, ImportRecord.Category to 2, ImportRecord.SavedSearch to 3,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val restore = FreshRestore(
            mapOf("71" to "Search only", "72" to "Concealed", "73" to "Visible"),
            listOf(ImportFixture.open, ImportFixture.hidden), titles.asSequence(), counts, searches = rows,
        )
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) }
        }
    }

    @Test
    fun storedLabelsCannotCreateDefaultListingsAfterReopen() = libraryTest { path ->
        seedOutsideWithSearches(path)
        withRawConnection(path) { sql ->
            assertEquals(3L, sql.long("SELECT count(*) FROM imported_source WHERE label IS NOT NULL"))
            assertEquals(3L, sql.long("SELECT count(*) FROM imported_saved_search"))
        }
        withLibrary(path) { db ->
            val hidden = db.read { it.categories().single { category -> category.hidden } }
            val open = db.read { it.categories().single { category -> !category.hidden } }
            db.read { reader ->
                val display = reader.display
                assertTrue(reader.remote.sources().isEmpty())
                assertTrue(display.members().isEmpty())
                assertEquals(OutsideCounts(51, 51), display.outsideCounts())
                val first = display.outsideTitles(null, 0)
                val second = display.outsideTitles(null, 1)
                assertTrue(first.hasNext && !second.hasNext && first.rows.size == 50 && second.rows.size == 1)
                val visible = first.rows + second.rows
                assertTrue(visible.all { it.origin.label == "Visible" && it.origin.sourceKey == "73" })
                val ids = visible.map { it.editionId }.toSet()
                val recent = display.history(50, includeHidden = false)
                assertTrue(recent.size == 50 && recent.all { it.editionId in ids && !it.hidden })
                val privateRow = display.outsideTitles(hidden.id, 0).rows.first()
                assertTrue(privateRow.origin.label == "Concealed")
                assertTrue(display.outsideDetails(privateRow.editionId, null, 0) == null)
                assertTrue(display.outsideDetails(privateRow.editionId, open.id, 0) == null)
                assertTrue(display.outsideDetails(privateRow.editionId, hidden.id, 0) != null)
                assertEquals(CategoryImpact(hidden, 51, 0, 51, 0), display.categoryImpact(hidden.id))
            }
            db.write { it.setCategoryHidden(open.id, true) }
            db.read { reader ->
                assertEquals(CategoryImpact(hidden, 51, 0, 0, 0), reader.display.categoryImpact(hidden.id))
            }
        }
    }
}
