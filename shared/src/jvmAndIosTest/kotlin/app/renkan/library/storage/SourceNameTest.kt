package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals

/** A stored source name shows only with its own permission and while a visible title of the collection uses the source. */
class SourceNameTest {
    private val secret = setOf(0)

    private suspend fun seed(path: String) {
        val titles = listOf(
            ImportFixture.title("v1", "73").copy(shownTitle = "v1"), ImportFixture.title("v2", "73").copy(shownTitle = "v2"),
            ImportFixture.title("h", "72", mustStayHidden = true, categories = secret).copy(shownTitle = "h"),
            ImportFixture.title("file", "0", mustStayHidden = true, categories = secret).copy(shownTitle = "file"),
        )
        val counts = mapOf(ImportRecord.Title to 4, ImportRecord.Category to 1, ImportRecord.Assignment to 2).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        val restore = FreshRestore(mapOf("72" to "Concealed", "73" to "Visible"), listOf(ImportFixture.hidden), titles.asSequence(), counts)
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(ImportFixture.attempt(), restore, ImportFixture.at) } }
    }

    private fun stored(path: String) = withRawConnection(path) { it.rows("SELECT source_key, label, shown_label FROM imported_source ORDER BY source_key") }

    @Test
    fun aNameFollowsTheVisibleTitlesAndNeverGrantsItself() = libraryTest { path ->
        seed(path)
        val rows = listOf("0|NULL|NULL", "72|Concealed|NULL", "73|Visible|Visible")
        assertEquals(rows, stored(path))
        withLibrary(path) { db ->
            val hidden = db.read { it.categories().single().id }
            suspend fun names() = db.read { it.display.members() }.associate { it.title to it.origin }
            suspend fun hide(title: String, isHidden: Boolean) {
                val id = db.read { it.display.members() }.single { it.title == title }.edition.id
                db.write { it.setCategoryMembership(id, hidden, isHidden) }
            }
            fun expected(visible: String?) = mapOf(
                "v1" to ImportedOrigin("73", visible), "v2" to ImportedOrigin("73", visible), "h" to ImportedOrigin("72", null), "file" to ImportedOrigin("0", null),
            )
            assertEquals(expected("Visible"), names())
            hide("h", false)
            hide("file", false)
            assertEquals(expected("Visible"), names())
            hide("v1", true)
            assertEquals(expected("Visible"), names())
            hide("v2", true)
            assertEquals(expected(null), names())
            hide("v1", false)
            assertEquals(expected("Visible"), names())
            val first = db.read { it.display.members() }.single { it.title == "v1" }.edition.id
            db.write { it.removeEdition(first, ImportFixture.at) }
            assertEquals(expected(null), names())
            db.write { it.restoreEdition(first) }
            assertEquals(expected("Visible"), names())
            db.write { it.setCategoryHidden(hidden, false) }
            assertEquals(expected("Visible"), names())
        }
        assertEquals(rows, stored(path))
    }

    @Test
    fun aVisibleTitleOfAnotherCollectionIsNoWitness() = libraryTest { path ->
        seed(path)
        rawExecute(
            path, "INSERT INTO import_collection VALUES ('b', 'android')",
            "INSERT INTO imported_source (collection_id, source_key, label, shown_label) VALUES ('b', '73', 'Other name', 'Other name'), ('b', '72', NULL, NULL)",
            "UPDATE edition SET removed_at = 5 WHERE id IN (SELECT edition_id FROM imported_edition WHERE source_key = '73')",
            "INSERT INTO series (id, title) VALUES ('s', 'b')", "INSERT INTO edition (id, series_id) VALUES ('e', 's')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e', 'b', '73', 'b', 1)",
        )
        withLibrary(path) { db ->
            val names = db.read { it.display.members() }.associate { it.title to it.origin?.label }
            assertEquals(listOf(null, null, "Other name"), listOf("v1", "v2", "b").map(names::getValue))
        }
    }
}
