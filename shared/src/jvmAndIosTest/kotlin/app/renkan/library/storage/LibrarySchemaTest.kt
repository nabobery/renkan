package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LibrarySchemaTest {

    private val renkanApplicationId = 0x524E4B4EL

    @Test
    fun newLibraryRecordsItsVersionAndOwnerAndReopens() = libraryTest { path ->
        withLibrary(path) {}
        withLibrary(path) {}

        withRawConnection(path) { connection ->
            assertEquals(1, connection.long("PRAGMA user_version"))
            assertEquals(renkanApplicationId, connection.long("PRAGMA application_id"))
            assertEquals(
                listOf("chapter", "edition", "local_file_binding", "manifest_revision", "page", "series"),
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
            "edition of a missing series" to
                "INSERT INTO edition (id, series_id) VALUES ('e1', 'no-series')",
            "duplicate source reference" to
                "INSERT INTO series (id, title, source_id, source_series_key) VALUES ('s2', 'Copy', '007', 'key')",
            "half a source reference" to
                "INSERT INTO series (id, title, source_id) VALUES ('s3', 'Half', '7')",
            "empty title" to
                "INSERT INTO series (id, title) VALUES ('s4', '')",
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
        rawExecute(path, "PRAGMA user_version = 2")

        val failure = assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path) }

        assertEquals("The library uses schema version 2. This build supports version 1.", failure.message)
        withRawConnection(path) { connection ->
            assertEquals(2, connection.long("PRAGMA user_version"))
            assertEquals(5, connection.long("SELECT count(*) FROM chapter"))
        }
        rawExecute(path, "PRAGMA user_version = 1")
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
    fun emptyFileOwnedByAnotherApplicationIsRefused() = libraryTest { path ->
        rawExecute(path, "PRAGMA application_id = 42")

        assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path) }

        withRawConnection(path) { connection ->
            assertEquals(emptyList(), connection.texts("SELECT name FROM sqlite_schema"))
            assertEquals(0, connection.long("PRAGMA user_version"))
        }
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
