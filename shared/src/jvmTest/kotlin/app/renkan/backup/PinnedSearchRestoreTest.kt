package app.renkan.backup

import app.renkan.library.storage.ImportFixture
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
            val shown = previewOf(contents, PreviewSelection(chosen), emptyList())
            assertTrue(shown.hasFreshContent)
            assertTrue(shown.groups.all { it.count.inFile == it.count.included + it.count.omitted.values.sum() })
            assertEquals(RecordCount(1, 1, emptyMap()), shown.groups.single { it.group == PreviewGroup.SavedSearches }.count)
            val restore = freshRestoreOf(contents, shown, BackupLimits())
            val attempt = ImportFixture.attempt(groups = shown.importGroups())
            withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
            withLibrary(path) { db ->
                assertTrue(db.read { it.imports.receipt(attempt.id)?.counts == shown.importCounts() && it.remote.sources().isEmpty() })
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

    @Test
    fun expandedTitlesAndChaptersSurviveMappingAndReopening() {
        val files = PinnedBackupsTest().supplied() ?: return
        for (role in listOf("mihon-seed", "mihon-seed-again", "komikku-seed", "komikku-seed-again")) libraryTest { path ->
            val result = CompressedBackup().decode { files.getValue(role).inputStream() } as BackupDecoding.Decoded
            val contents = androidContents(result, isSizeKnown = true)
            val shown = previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
            val restore = freshRestoreOf(contents, shown, BackupLimits())
            val attempt = ImportFixture.attempt(groups = shown.importGroups(), adapterVersion = ANDROID_RESTORE_VERSION)
            withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
            withLibrary(path) { db ->
                db.read { reader ->
                    val titles = reader.series().flatMap { reader.editions(it.id) }.map { checkNotNull(reader.imports.title(it.id)) }
                    assertEquals(7, titles.size)
                    assertEquals(1, titles.count { !it.added })
                    assertEquals(2, reader.categories().size)
                    assertEquals(role.startsWith("komikku"), reader.categories().any { it.hidden })
                    assertEquals(20, titles.sumOf { reader.imports.chapters(it.editionId).size })
                    for (series in contents.snapshot.series) {
                        val title = titles.single { it.facts.seriesKey == series.key.key && it.facts.sourceKey == series.key.source.exactText }
                        val chapters = reader.imports.chapters(title.editionId)
                        val expected = series.chapters.sortedByDescending { it.order.value }
                        assertEquals(expected.size, chapters.size)
                        for ((i, row) in chapters.withIndex()) {
                            val chapter = expected[i]
                            assertTrue(row.facts.key == chapter.key && row.facts.name == chapter.name)
                            assertTrue(row.facts.number?.toRawBits() == chapter.number.value.takeIf { chapter.number.isWritten }?.toRawBits())
                            assertTrue(row.facts.reading?.lastPage == chapter.lastPage.value.index.takeIf { chapter.lastPage.isWritten })
                            assertTrue(row.facts.reading?.isRead == chapter.isRead.value.takeIf { chapter.isRead.isWritten })
                            assertTrue(row.facts.reading?.isBookmarked == chapter.isBookmarked.value.takeIf { chapter.isBookmarked.isWritten })
                        }
                    }
                    assertTrue(reader.imports.receipt(attempt.id)?.counts == shown.importCounts())
                }
            }
            withRawConnection(path) { db ->
                db.prepare("SELECT 1 FROM imported_saved_search").use { assertTrue(!it.step()) }
            }
        }
    }
}
