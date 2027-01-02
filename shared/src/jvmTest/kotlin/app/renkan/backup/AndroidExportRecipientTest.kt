package app.renkan.backup

import app.renkan.library.storage.ExportScope
import app.renkan.library.storage.exportLimits
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import app.renkan.library.storage.withLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Saved searches as Komikku 1.14.2 restores them: each incoming search is compared with the rows present before the
 * restore, then stored with a blank query as null and blank or `[]` filters as null. A missing field decodes as its
 * default, an empty string. See
 * [SavedSearchRestorer](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/SavedSearchRestorer.kt#L26-L46).
 */
private class KomikkuSavedSearches {
    data class Row(val source: Long, val name: String, val query: String?, val filters: String?)

    val rows = mutableListOf<Row>()

    fun restore(file: List<ImportedSearch>) {
        val before = rows.toList()
        for (search in file) {
            val source = (search.source.value as ImportedSourceKey.Numbered).id.value.takeIf { search.source.isWritten } ?: 0L
            val query = search.query.value.takeIf { search.query.isWritten } ?: ""
            val filters = search.filters.value.takeIf { search.filters.isWritten } ?: ""
            val present = before.any { it.source == source && it.name == search.name && it.query.orEmpty() == query && (it.filters ?: "[]") == filters }
            if (!present) rows += Row(source, search.name, query.ifBlank { null }, filters.ifBlank { null }?.takeUnless { it == "[]" })
        }
    }
}

class AndroidExportRecipientTest {
    private val choices = ExportChoices(privatePaths = true, searches = true)

    private suspend fun roundTrip(export: AndroidExport, target: AndroidBackupApp): ImportSnapshot {
        val bytes = ArrayList<Byte>()
        AndroidBackupEncoder(BackupLimits()).encode(export) { chunk, size -> repeat(size) { bytes.add(chunk[it]) } }
        val decoded = assertIs<BackupDecoding.Decoded>(decode(bytes.toByteArray(), target)).snapshot
        assertEquals(export.snapshot, decoded)
        return decoded
    }

    @Test
    fun storedDatesSurviveAndAbsentOrZeroDatesAreNotInvented() = libraryTest { path ->
        seed(path) {
            series(42, "/dated") {
                varint(13, 1_700_000_000_000); varint(107, 1_700_000_001); varint(106, 1_700_000_002); varint(109, 3)
                chapter("/dated/1") { varint(7, 1_650_000_000_000); varint(8, 1_600_000_000_000); varint(6, 4) }
                message(104) { text(1, "/dated/1"); varint(2, 1_690_000_000_000); varint(3, 56) }
            }
            series(42, "/absent") { chapter("/absent/1") }
            series(42, "/zero") { varint(13, 0) }
        }
        val projection = withLibrary(path) { it.readExport(ExportScope.Collection(someCollection), exportLimits()) }
        assertEquals(1_700_000_002, projection.titles.single { it.facts.seriesKey == "/dated" }.facts.changedAtSeconds)
        for (target in AndroidBackupApp.entries) {
            val export = requireNotNull(projection.prepare(target, choices))
            assertEquals(if (target == AndroidBackupApp.Komikku) 3 else 0, export.datesAtRisk, "$target")
            val books = roundTrip(export, target).series.associateBy { it.key.key }

            val dated = books.getValue("/dated")
            assertEquals(Stated(1_700_000_000_000, true), dated.addedAt.map { it.raw })
            assertEquals(ImportedTime(1_700_000_001, TimeUnit.EpochSeconds), dated.membershipChangedAt)
            val chapter = dated.chapters.single()
            assertEquals(Stated(1_650_000_000_000, true), chapter.fetchedAt.map { it.raw })
            assertEquals(Stated(1_600_000_000_000, true), chapter.uploadedAt.map { it.raw })
            assertEquals(Stated(4L, true), chapter.lastPage.map { it.index })
            val history = dated.history.single()
            assertEquals("/dated/1" to 1_690_000_000_000, history.chapterKey to history.lastReadAt.raw)
            assertEquals(Stated(56L, true), history.durationMilliseconds)

            val absent = books.getValue("/absent")
            assertFalse(absent.addedAt.isWritten, "$target")
            assertNull(absent.membershipChangedAt)
            val undated = absent.chapters.single()
            assertFalse(undated.fetchedAt.isWritten || undated.uploadedAt.isWritten || undated.lastPage.isWritten)
            assertTrue(absent.history.isEmpty())

            assertEquals(Stated(0L, true), books.getValue("/zero").addedAt.map { it.raw })

            for (book in books.values) {
                assertFalse(book.version.isWritten, "$target writes no sync version")
                assertFalse(book.changedAt.isWritten, "$target writes no change time")
            }
        }
    }

    @Test
    fun restoringTheSameKomikkuFileTwiceAddsNoSavedSearch() = libraryTest { path ->
        seed(path) {
            series(42, "/series")
            generatedSearch(42)
            generatedSearch(42, query = " ", filters = "")
            generatedSearch(42, query = "", filters = "[]")
            generatedSearch(42, query = "find")
            generatedSearch(42, query = "find", filters = "[ ]")
            generatedSearch(42, name = "Other")
        }
        val projection = withLibrary(path) { it.readExport(ExportScope.Collection(someCollection), exportLimits()) }
        assertEquals(6, projection.searches.size)
        assertTrue(projection.searches.any { it.query == " " })
        val file = roundTrip(requireNotNull(projection.prepare(AndroidBackupApp.Komikku, choices)), AndroidBackupApp.Komikku).savedSearches
        assertTrue(file.all { it.source.isWritten && it.query.isWritten && it.filters.isWritten })
        assertEquals(
            setOf(
                listOf("42", "Synthetic", "", "[]"), listOf("42", "Synthetic", "find", "[]"),
                listOf("42", "Synthetic", "find", "[ ]"), listOf("42", "Other", "", "[]"),
            ),
            file.map { listOf(it.source.value.exactText, it.name, it.query.value, it.filters.value) }.toSet(),
        )
        assertEquals(4, file.size)

        val komikku = KomikkuSavedSearches()
        komikku.restore(file)
        val first = komikku.rows.toList()
        assertEquals(4, first.size)
        komikku.restore(file)
        assertEquals(first, komikku.rows)

        val withoutFilters = KomikkuSavedSearches()
        val missing = file.map { it.copy(filters = Stated("", false)) }
        withoutFilters.restore(missing)
        withoutFilters.restore(missing)
        assertEquals(2 * first.size, withoutFilters.rows.size, "a file without field 3 duplicates on every restore")
    }
}

private fun <T, R> Stated<T>.map(transform: (T) -> R) = Stated(transform(value), isWritten)
