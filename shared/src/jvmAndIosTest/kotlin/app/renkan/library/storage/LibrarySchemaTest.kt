package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LibrarySchemaTest {

    private val renkanApplicationId = 0x524E4B4EL

    @Test
    fun newLibraryRecordsItsVersionAndOwnerAndReopens() = libraryTest { path ->
        withLibrary(path) {}
        withLibrary(path) {}

        withRawConnection(path) { connection ->
            assertEquals(7, connection.long("PRAGMA user_version"))
            assertEquals(renkanApplicationId, connection.long("PRAGMA application_id"))
            assertEquals(
                listOf(
                    "category", "chapter", "chapter_bookmark", "chapter_completion", "edition", "edition_category", "local_file_binding",
                    "manifest_revision", "page", "reading_history", "reading_progress", "series",
                ),
                connection.texts("SELECT name FROM pragma_table_list WHERE schema = 'main' AND strict = 1 ORDER BY name"),
            )
        }
    }

    @Test
    fun schemaRejectsRowsThatBreakIdentityRules() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        val invalidRows = mapOf(
            "duplicate access reference" to
                "INSERT INTO local_file_binding (id, access_reference, edition_id) SELECT 'b1', access_reference, edition_id FROM local_file_binding WHERE edition_id IS NOT NULL",
            "binding with two targets" to
                "INSERT INTO local_file_binding (id, access_reference, edition_id, chapter_id) VALUES ('b2', 'new', (SELECT id FROM edition), (SELECT min(id) FROM chapter))",
            "binding without a target" to
                "INSERT INTO local_file_binding (id, access_reference) VALUES ('b3', 'other')",
            "binding to a missing chapter" to
                "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('b4', 'missing', 'no-chapter')",
            "empty access reference" to
                "INSERT INTO local_file_binding (id, access_reference, edition_id) VALUES ('b5', '', (SELECT id FROM edition))",
            "duplicate revision number" to
                "INSERT INTO manifest_revision (id, chapter_id, revision) SELECT 'r1', chapter_id, revision FROM manifest_revision LIMIT 1",
            "revision of a missing chapter" to
                "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('r2', 'no-chapter', 1)",
            "duplicate page ordinal" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name) SELECT 'p1', manifest_revision_id, ordinal, 'x.png' FROM page LIMIT 1",
            "page of a missing revision" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name) VALUES ('p2', 'no-revision', 0, 'x.png')",
            "empty entry name" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name) SELECT 'p3', id, 99, '' FROM manifest_revision LIMIT 1",
            "progress of a missing chapter" to
                "INSERT INTO reading_progress (chapter_id, generation) VALUES ('no-chapter', 0)",
            "negative generation" to
                "INSERT INTO reading_progress (chapter_id, generation) SELECT min(id), -1 FROM chapter",
            "second completion in one generation" to
                "WITH r AS (SELECT chapter_id, id FROM manifest_revision LIMIT 1) " +
                "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) SELECT chapter_id, 0, id FROM r UNION ALL SELECT chapter_id, 0, id FROM r",
            "offset past the end of its page" to
                "INSERT INTO reading_progress (chapter_id, generation, manifest_revision_id, page_id, page_offset, mode, direction) " +
                "SELECT r.chapter_id, 0, r.id, p.id, 1.0, 'continuous', 'top_to_bottom' FROM page p JOIN manifest_revision r ON r.id = p.manifest_revision_id LIMIT 1",
            "position without a page" to
                "INSERT INTO reading_progress (chapter_id, generation, manifest_revision_id, page_offset, mode, direction) " +
                "SELECT chapter_id, 0, id, 0.5, 'continuous', 'top_to_bottom' FROM manifest_revision LIMIT 1",
            "negative page size" to
                "UPDATE page SET width = -1, height = 10, byte_count = 10 WHERE ordinal = 0",
            "orientation below the EXIF range" to
                "UPDATE page SET orientation = 0 WHERE ordinal = 0",
            "orientation above the EXIF range" to
                "UPDATE page SET orientation = 9 WHERE ordinal = 0",
            "edition of a missing series" to
                "INSERT INTO edition (id, series_id) VALUES ('e1', 'no-series')",
            "duplicate source reference" to
                "INSERT INTO series (id, title, source_id, source_series_key) VALUES ('s2', 'Copy', '007', 'key')",
            "half a source reference" to
                "INSERT INTO series (id, title, source_id) VALUES ('s3', 'Half', '7')",
            "empty title" to
                "INSERT INTO series (id, title) VALUES ('s4', '')",
            "favorite that is neither 0 nor 1" to
                "UPDATE edition SET favorite = 2",
            "category with an empty name" to
                "INSERT INTO category (id, name) VALUES ('k1', '')",
            "category name with surrounding spaces" to
                "INSERT INTO category (id, name) VALUES ('k2', ' Padded ')",
            "category names differing only in case" to
                "INSERT INTO category (id, name) VALUES ('k3', 'Reading'), ('k4', 'READING')",
            "membership of a missing category" to
                "INSERT INTO edition_category (edition_id, category_id) SELECT id, 'no-category' FROM edition LIMIT 1",
            "bookmark of a missing chapter" to
                "INSERT INTO chapter_bookmark (chapter_id) VALUES ('no-chapter')",
            "history of a missing chapter" to
                "INSERT INTO reading_history (chapter_id, read_at) VALUES ('no-chapter', 0)",
        )

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            connection.execSQL("INSERT INTO series (id, title, source_id, source_series_key) VALUES ('s1', 'Original', '007', 'key')")
            for ((case, sql) in invalidRows) {
                assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun newerSchemaIsRefusedWithoutChangingTheFile() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        rawExecute(path, "PRAGMA user_version = 8")

        val failure = assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path) }

        assertEquals("The library uses schema version 8. This build supports version 7.", failure.message)
        withRawConnection(path) { connection ->
            assertEquals(8, connection.long("PRAGMA user_version"))
            assertEquals(5, connection.long("SELECT count(*) FROM chapter"))
        }
        rawExecute(path, "PRAGMA user_version = 7")
        assertEquals(SyntheticSeed.standard.chapters.size, withLibrary(path) { it.counts() }.chapters)
    }

    @Test
    fun databaseFromAnotherApplicationIsRefusedWithoutChangingIt() = libraryTest { path ->
        rawExecute(path, "CREATE TABLE notes (body TEXT)", "INSERT INTO notes VALUES ('kept')")

        assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path) }

        withRawConnection(path) { connection ->
            assertEquals(listOf("notes"), connection.texts("SELECT name FROM sqlite_schema"))
            assertEquals(listOf("kept"), connection.texts("SELECT body FROM notes"))
            assertEquals(0, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("PRAGMA application_id"))
        }
    }

    @Test
    fun schemaRejectsInvalidIndexedMetadata() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        val digest = "0".repeat(64)
        val validRows = listOf(
            "INSERT INTO manifest_revision (id, chapter_id, revision, publication_date) SELECT 'r1', min(chapter_id), 90, '2003-02-05' FROM manifest_revision",
            "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure) VALUES ('p1', 'r1', 0, 'a.png', 0, '$digest', NULL)",
            "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure) VALUES ('p2', 'r1', 1, 'b.png', 1, NULL, 'unreadable_data')",
        )
        val invalidRows = mapOf(
            "publication date that is not a date" to
                "INSERT INTO manifest_revision (id, chapter_id, revision, publication_date) SELECT 'r2', chapter_id, 91, 'x' FROM manifest_revision WHERE id = 'r1'",
            "digest one character short" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, content_sha256) VALUES ('p3', 'r1', 10, 'c.png', '${digest.drop(1)}')",
            "empty failure" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, failure) VALUES ('p4', 'r1', 11, 'd.png', '')",
            "negative source ordinal" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal) VALUES ('p5', 'r1', 12, 'e.png', -1)",
            "duplicate source ordinal" to
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal) VALUES ('p6', 'r1', 13, 'f.png', 0)",
        )

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            validRows.forEach(connection::execSQL)
            for ((case, sql) in invalidRows) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun emptyFileOwnedByAnotherApplicationIsRefused() = libraryTest { path ->
        rawExecute(path, "PRAGMA application_id = 42")

        assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path) }

        withRawConnection(path) { connection ->
            assertEquals(emptyList(), connection.texts("SELECT name FROM sqlite_schema"))
            assertEquals(0, connection.long("PRAGMA user_version"))
        }
    }

    @Test
    fun schemaRejectsInvalidBindingAccess() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        fun binding(id: String, grantReference: String, kind: String) =
            "INSERT INTO local_file_binding (id, access_reference, edition_id, grant_reference, kind) " +
                "VALUES ('$id', '$id-reference', (SELECT id FROM edition), '$grantReference', '$kind')"

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            assertFailsWith<SQLiteException>("unknown kind") { connection.execSQL(binding("b1", "grant", "link")) }
            assertFailsWith<SQLiteException>("empty grant reference") { connection.execSQL(binding("b2", "", "folder")) }
            connection.execSQL(binding("b3", "grant", "folder"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun brokenReferencesAreRefusedWithoutChangingTheFile() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        rawExecute(path, "INSERT INTO chapter (id, edition_id) VALUES ('orphan', 'missing-edition')")

        val failure = assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path) }

        assertEquals("The library has 1 broken reference.", failure.message)
        withRawConnection(path) { connection ->
            assertEquals(listOf("orphan"), connection.texts("SELECT id FROM chapter WHERE edition_id = 'missing-edition'"))
        }
    }
}
