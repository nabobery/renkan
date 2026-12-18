package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Adding an imported title that a listing shows outside the library to it, as ADR 0021 decides. */
class AddToLibraryTest {

    private val otherHidden = ImportedCategoryFacts("Other private", order = 3, id = null, flags = 0, isHidden = true)

    /**
     * A library of five imported titles: one outside it and visible, two outside it and hidden in a
     * category of their own, one in it and one that was removed. Returns their editions by series key.
     */
    private suspend fun seed(path: String): Map<String, EditionId> {
        val visible = ImportFixture.title("/visible", "0", added = false).let {
            it.copy(shownTitle = "Visible", facts = it.facts.copy(isInLibrary = false))
        }
        val hidden = ImportFixture.title("/hidden", "0", added = false, mustStayHidden = true, categories = setOf(1)).copy(shownTitle = "Hidden")
        val other = ImportFixture.title("/hidden-other", "0", added = false, mustStayHidden = true, categories = setOf(2)).copy(shownTitle = "Other hidden")
        val member = ImportFixture.title("/member", "0").copy(shownTitle = "Member")
        val removed = ImportFixture.title("/removed", "0").copy(shownTitle = "Removed")
        val counts = mapOf(
            ImportRecord.Title to 2, ImportRecord.Nonmember to 3, ImportRecord.Category to 3, ImportRecord.Assignment to 2,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        return withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(
                    ImportFixture.attempt(),
                    ImportFixture.restore(listOf(visible, hidden, other, member, removed), counts, listOf(ImportFixture.open, ImportFixture.hidden, otherHidden)),
                    ImportFixture.at,
                )
            }
            val editions = db.read { reader ->
                reader.series().flatMap { series -> reader.editions(series.id) }.mapNotNull { reader.imports.title(it.id) }
            }.associate { it.facts.seriesKey to it.editionId }
            db.write { it.removeEdition(editions.getValue("/removed"), ImportFixture.at) }
            editions
        }
    }

    private suspend fun categoriesByName(path: String): Map<String, CategoryRecord> =
        withLibrary(path) { db -> db.read { it.categories() } }.associateBy { it.name }

    /** The flags the library keeps for the title of the edition at [series], as `added|in_library`. */
    private fun membership(path: String, series: String): String =
        withRawConnection(path) { it.rows("SELECT added, in_library FROM imported_edition WHERE series_key = '$series'") }.single()

    @Test
    fun aVisibleTitleOutsideTheLibraryJoinsItAndKeepsWhatTheFileSaid() = libraryTest { path ->
        val edition = seed(path).getValue("/visible")
        val before = libraryRows(path)

        withLibrary(path) { db -> db.write { it.imports.addToLibrary(edition, hiddenCategory = null) } }

        // What the file said stays, and so do the removal and every category.
        assertEquals("1|0", membership(path, "/visible"))
        val after = libraryRows(path)
        assertEquals(before.size, after.size)
        assertEquals(
            before.filterNot { it.startsWith("imported_edition|${edition.value}|") },
            after.filterNot { it.startsWith("imported_edition|${edition.value}|") },
        )
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aSourceThatAlsoHasTheEditionBecomesAMemberToo() = libraryTest { path ->
        val edition = seed(path).getValue("/visible")
        rawExecute(
            path,
            "INSERT INTO source_repository (id, address) VALUES ('r1', 'https://one.example/index.pb')",
            "INSERT INTO source_instance (id, package_name, source_id, server, profile_id, repository_id, repository_address, signer, name, language, profile_name, enabled, connection) " +
                "VALUES ('i1', 'app.one', 7, NULL, 'default', 'r1', 'https://one.example/index.pb', '${"ab".repeat(32)}', NULL, '', NULL, 1, 1)",
            "INSERT INTO remote_edition VALUES ('${edition.value}', 'i1', '/visible', NULL, 0, 0, 0)",
        )
        fun flags() = withRawConnection(path) {
            it.rows("SELECT i.added, r.added FROM imported_edition i JOIN remote_edition r USING (edition_id) WHERE i.series_key = '/visible'")
        }.single()
        // Both origins have to allow it, so the source keeps the title out until it agrees as well.
        assertEquals("0|0", flags())

        withLibrary(path) { db -> db.write { it.imports.addToLibrary(edition, hiddenCategory = null) } }

        assertEquals("1|1", flags())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aHiddenTitleNeedsTheOneCategoryThatShowsIt() = libraryTest { path ->
        val edition = seed(path).getValue("/hidden")
        val categories = categoriesByName(path)
        val before = libraryRows(path)

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> { db.write { it.imports.addToLibrary(edition, hiddenCategory = null) } }
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.imports.addToLibrary(edition, hiddenCategory = categories.getValue("Other private").id) }
            }
        }
        assertEquals(before, libraryRows(path))

        withLibrary(path) { db -> db.write { it.imports.addToLibrary(edition, hiddenCategory = categories.getValue("Private").id) } }

        assertEquals("1|NULL", membership(path, "/hidden"))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aTitleInTheLibraryRemovedUnknownOrNoLongerHiddenIsRefused() = libraryTest { path ->
        val editions = seed(path)
        val categories = categoriesByName(path)
        val released = categories.getValue("Private")
        withLibrary(path) { db -> db.write { it.setCategoryHidden(released.id, false) } }
        val before = libraryRows(path)

        withLibrary(path) { db ->
            val refused = listOf(
                Triple("a title in the library", editions.getValue("/member"), null),
                Triple("a removed title", editions.getValue("/removed"), null),
                Triple("an edition no import has", EditionId("missing"), null),
                Triple("a title of a category that is no longer hidden", editions.getValue("/hidden"), released.id),
            )
            for ((case, edition, category) in refused) {
                assertFailsWith<LibraryStaleStateException>(case) { db.write { it.imports.addToLibrary(edition, category) } }
            }
        }

        assertEquals(before, libraryRows(path))
        assertTrue(membership(path, "/member") == "1|NULL")
    }
}
