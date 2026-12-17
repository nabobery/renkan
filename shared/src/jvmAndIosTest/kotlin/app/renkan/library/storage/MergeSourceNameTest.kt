package app.renkan.library.storage

import app.renkan.backup.BackupContents
import app.renkan.backup.MergeItem
import app.renkan.backup.MergePlan
import app.renkan.backup.T
import app.renkan.backup.TitleValue
import app.renkan.backup.amplyLimited
import app.renkan.backup.category
import app.renkan.backup.consenting
import app.renkan.backup.komikku
import app.renkan.backup.mergePreviewOf
import app.renkan.backup.series
import app.renkan.backup.source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** What a comparison calls a source, which also decides whether two titles can be told apart. */
class MergeSourceNameTest {
    private suspend fun plan(path: String, contents: BackupContents) = MergePlan(compared(path, contents), consenting(T))

    private fun MergePlan.names() = mergePreviewOf(this, 0).page.rows.map { it.source }

    private fun MergePlan.offered() = facts.titles.indices.filter { isOffered(MergeItem.Title(it, TitleValue.Artist)) }

    /** Titles called alike on each source, with a new artist so that each has something to offer. */
    private suspend fun alike(vararg sources: Pair<Long, String?>) = komikku {
        for ((id, name) in sources) { series(id, "s") { text(3, "Same"); text(4, "New") }; name?.let { source(id, it) } }
    }

    @Test
    fun theStoredNameIsComparedAsItShows() = libraryTest { path ->
        seed(path) { for (id in listOf(7L, 8L)) series(id, "s") { text(3, "Same"); text(4, "Old") }; source(7, "Site"); source(8, "Place") }
        // The file calls 8 what the library calls 7.
        val taken = plan(path, alike(7L to "Renamed", 8L to "Site"))
        assertEquals(listOf<String?>("Site", "Place"), taken.names())
        assertEquals(listOf(0, 1), taken.offered())
        rawExecute(path, "UPDATE imported_source SET label = 'Site', shown_label = 'Site'")
        val same = plan(path, alike(7L to "Renamed", 8L to "Other"))
        assertEquals(listOf<String?>("Site", "Site"), same.names())
        assertEquals(emptyList(), same.offered())
        rawExecute(path, "UPDATE imported_source SET label = '8', shown_label = '8' WHERE source_key = '7'", "UPDATE imported_source SET label = NULL, shown_label = NULL WHERE source_key = '8'")
        val id = plan(path, alike(7L to null, 8L to null))
        assertEquals(listOf<String?>("8", "8"), id.names())
        assertEquals(emptyList(), id.offered())
        val long = "x".repeat(200)
        rawExecute(path, "UPDATE imported_source SET label = '${long}a', shown_label = '${long}a' WHERE source_key = '7'", "UPDATE imported_source SET label = '${long}b', shown_label = '${long}b' WHERE source_key = '8'")
        val shortened = plan(path, alike(7L to "One", 8L to "Two"))
        assertEquals(1, shortened.names().toSet().size)
        assertEquals(emptyList(), shortened.offered())
    }

    @Test
    fun aNameWithoutPermissionStaysPrivate() = libraryTest { path ->
        seed(path) { series(7, "s") { text(3, "Same"); text(4, "Old") }; source(7, "Private") }
        rawExecute(path, "UPDATE imported_source SET shown_label = NULL")
        assertEquals(listOf<String?>("7"), plan(path, alike(7L to null)).names())
        assertEquals(listOf<String?>("Site"), plan(path, alike(7L to "Site")).names())
        assertEquals(emptyList(), plan(path, alike(7L to "Site")).effects)
    }

    @Test
    fun onlyARowForANewTitleDependsOnAnotherTitle() = libraryTest { path ->
        seed(path) { category("Secret", 1) { varint(900, 1) }; series(7, "other"); series(8, "s") { text(3, "Known"); text(4, "Old") }; source(7, "Site"); source(8, "Place") }
        val contents = komikku { series(7, "new") { text(3, "New") }; series(8, "s") { text(3, "Known"); text(4, "New") } }
        suspend fun hide(key: String) = withLibrary(path) { db ->
            db.write { writer -> writer.setCategoryMembership(EditionId(withRawConnection(path) { it.texts("SELECT edition_id FROM imported_edition WHERE series_key = '$key'") }.single()), writer.categories().single().id, true) }
        }
        val before = plan(path, contents)
        assertEquals(listOf<String?>("Site", "Place"), before.names())
        hide("other")
        val after = plan(path, contents)
        assertEquals(listOf<String?>("7", "Place"), after.names())
        assertEquals(before.basis, after.basis)
        assertEquals(listOf(before.offered(), before.counts, before.hidden), listOf(after.offered(), after.counts, after.hidden))
        hide("s")
        assertNotEquals(before.basis, plan(path, contents).basis)
    }

    @Test
    fun oneHiddenCategoryOfSeveralHidesATitle() = libraryTest { path ->
        seed(path) {
            category("A", 1); category("Secret", 2) { varint(900, 1) }; category("Z", 3)
            for (key in listOf("s", "t")) series(7, key) { varint(17, 1); varint(17, 2); varint(17, 3) }
            series(8, "u"); series(7, "v"); source(7, "Site")
        }
        suspend fun isShown(source: String) = withLibrary(path) { db -> db.readMerge(amplyLimited) { library, _ -> library.hasShownTitle(ImportCollectionId("a"), source) } }
        // Whatever the order of the categories, one after the hidden one changes nothing.
        rawExecute(path, "INSERT INTO category (id, name) VALUES ('zzz', 'Last')", "INSERT INTO edition_category SELECT edition_id, 'zzz' FROM imported_edition WHERE series_key IN ('s', 't')")
        assertEquals(listOf(true, true, false), listOf("7", "8", "9").map { isShown(it) })
        rawExecute(path, "UPDATE edition SET removed_at = 5 WHERE id = (SELECT edition_id FROM imported_edition WHERE series_key = 'v')")
        assertEquals(listOf(false, true), listOf("7", "8").map { isShown(it) })
        rawExecute(path, "DELETE FROM edition_category WHERE category_id = (SELECT id FROM category WHERE name = 'Secret') AND edition_id = (SELECT edition_id FROM imported_edition WHERE series_key = 's')")
        assertEquals(true, isShown("7"))
    }
}
