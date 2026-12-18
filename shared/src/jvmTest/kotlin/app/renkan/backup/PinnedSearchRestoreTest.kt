package app.renkan.backup

import app.renkan.library.storage.FreshRestore
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportGroup
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedCategoryFacts
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.library.storage.withRawConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PinnedSearchRestoreTest {
    @Test
    fun expandedSearchFieldsSurviveReopening() {
        val files = PinnedBackupsTest().supplied() ?: return
        for (role in listOf("komikku-seed", "komikku-seed-again")) libraryTest { path ->
            val bytes = files.getValue(role)
            val expected = searchWireFields(bytes)
            val result = CompressedBackup().decode { bytes.inputStream() } as BackupDecoding.Decoded
            val contents = androidContents(result, isSizeKnown = true)
            val chosen = setOf(PreviewGroup.Categories, PreviewGroup.SavedSearches)
            val decisions = RestoreDecisions(contents, chosen)
            val shown = previewOf(contents, PreviewSelection(chosen), emptyList())
            assertTrue(shown.hasFreshContent)
            assertTrue(shown.groups.all { it.count.inFile == it.count.included + it.count.omitted.values.sum() })
            assertEquals(RecordCount(1, 1, emptyMap()), shown.groups.single { it.group == PreviewGroup.SavedSearches }.count)
            val categories = contents.snapshot.categories.mapIndexed { index, category ->
                check(decisions.category(index) == null)
                ImportedCategoryFacts(category.name, category.order.written(), category.id.written(), category.flags.written(), category.isHidden.written())
            }
            val counts = mapOf(ImportRecord.Category to 2, ImportRecord.SavedSearch to 1).mapValues { mapOf(ImportOutcome.Stored to it.value) }
            val restore = FreshRestore(contents.sourceLabels(), categories, emptySequence(), counts, decisions.selectedSearches())
            val attempt = ImportFixture.attempt(groups = setOf(ImportGroup.Categories, ImportGroup.SavedSearches))
            withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
            withLibrary(path) { db ->
                assertTrue(db.read { it.imports.receipt(attempt.id)?.counts == counts && it.remote.sources().isEmpty() })
            }
            withRawConnection(path) { db ->
                db.prepare("SELECT name, query, filters, source_key, source_written FROM imported_saved_search").use { row ->
                    assertTrue(row.step())
                    for (column in 0..3) assertTrue(!row.isNull(column) && row.getText(column) == expected[column], "Field ${column + 1}")
                    assertEquals(1L, row.getLong(4))
                    assertTrue(!row.step())
                }
            }
        }
    }

    private fun <T> Stated<T>.written() = value.takeIf { isWritten }
}
