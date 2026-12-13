package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import app.renkan.library.storage.ChapterImportOutcome.Revised
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class LibraryMigrationTest {

    /** The schema as version 1 of the app created it. Kept verbatim so upgrades can be tested. */
    private val version1 = listOf(
        """CREATE TABLE series (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL CHECK (title <> ''),
            source_id TEXT,
            source_series_key TEXT,
            CHECK ((source_id IS NULL) = (source_series_key IS NULL)),
            UNIQUE (source_id, source_series_key)
        ) STRICT""",
        "CREATE TABLE edition (id TEXT NOT NULL PRIMARY KEY, series_id TEXT NOT NULL REFERENCES series (id), name TEXT) STRICT",
        "CREATE INDEX edition_series ON edition (series_id)",
        "CREATE TABLE chapter (id TEXT NOT NULL PRIMARY KEY, edition_id TEXT NOT NULL REFERENCES edition (id), number TEXT, translation TEXT) STRICT",
        "CREATE INDEX chapter_edition ON chapter (edition_id)",
        """CREATE TABLE manifest_revision (
            id TEXT NOT NULL PRIMARY KEY,
            chapter_id TEXT NOT NULL REFERENCES chapter (id),
            revision INTEGER NOT NULL CHECK (revision >= 1),
            UNIQUE (chapter_id, revision)
        ) STRICT""",
        """CREATE TABLE page (
            id TEXT NOT NULL PRIMARY KEY,
            manifest_revision_id TEXT NOT NULL REFERENCES manifest_revision (id),
            ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
            entry_name TEXT NOT NULL CHECK (entry_name <> ''),
            UNIQUE (manifest_revision_id, ordinal)
        ) STRICT""",
        """CREATE TABLE local_file_binding (
            id TEXT NOT NULL PRIMARY KEY,
            access_reference TEXT NOT NULL UNIQUE CHECK (access_reference <> ''),
            edition_id TEXT REFERENCES edition (id),
            chapter_id TEXT REFERENCES chapter (id),
            CHECK ((edition_id IS NULL) <> (chapter_id IS NULL))
        ) STRICT""",
        "CREATE INDEX local_file_binding_edition ON local_file_binding (edition_id)",
        "CREATE INDEX local_file_binding_chapter ON local_file_binding (chapter_id)",
        "PRAGMA application_id = ${0x524E4B4E}",
        "PRAGMA user_version = 1",
    )

    private val version1Rows = listOf(
        "INSERT INTO series VALUES ('s1', 'Old series', '007', 'key')",
        "INSERT INTO edition VALUES ('e1', 's1', 'Standard')",
        "INSERT INTO chapter VALUES ('c1', 'e1', '42', 'A')",
        "INSERT INTO manifest_revision VALUES ('r1', 'c1', 1)",
        "INSERT INTO page VALUES ('p1', 'r1', 0, 'page-13-café.png'), ('p2', 'r1', 1, 'page-13-café.png')",
        "INSERT INTO local_file_binding VALUES ('b1', 'local/Old series', 'e1', NULL), ('b2', 'local/Old series/Ch. 42.cbz', NULL, 'c1')",
    )

    private val expectedAfterUpgrade = listOf(
        "series s1 title=Old series source=007|key",
        "  edition e1 name=Standard",
        "    chapter c1 number=42 translation=A",
        "      revision r1 1 date=null",
        "        page p1 0 page-13-café.png source=null sha256=null failure=null",
        "        page p2 1 page-13-café.png source=null sha256=null failure=null",
        "binding b1 local/Old series edition=e1 chapter=null modified=null",
        "binding b2 local/Old series/Ch. 42.cbz edition=null chapter=c1 modified=null",
    )

    private fun createVersion1(path: String) = rawExecute(path, *(version1 + version1Rows).toTypedArray())

    @Test
    fun version1LibraryIsUpgradedKeepingEveryRowAndIdentity() = libraryTest { path ->
        createVersion1(path)

        withLibrary(path) { db -> assertEquals(expectedAfterUpgrade, db.contents()) }

        withRawConnection(path) { connection -> assertEquals(3, connection.long("PRAGMA user_version")) }
        assertEquals(emptyList(), integrityProblems(path))
        withLibrary(path) { db -> assertEquals(expectedAfterUpgrade, db.contents()) }
    }

    @Test
    fun upgradedBindingsHaveNoAccessDetailsUntilTheirFilesAreChosenAgain() = libraryTest { path ->
        createVersion1(path)

        val bindings = withLibrary(path) { db -> db.read { it.localFileBindings() } }

        assertEquals(listOf(null, null), bindings.map { it.grantReference })
        assertEquals(listOf(null, null), bindings.map { it.displayName })
        assertEquals(listOf(null, null), bindings.map { it.kind })
    }

    @Test
    fun upgradedAndNewLibrariesHaveTheSameSchema() = libraryTest { upgraded ->
        createVersion1(upgraded)
        withLibrary(upgraded) {}
        val fresh = upgraded.removeSuffix("library.db") + "fresh.db"
        withLibrary(fresh) {}

        assertEquals(schemaOf(fresh), schemaOf(upgraded))
    }

    @Test
    fun firstImportAfterTheUpgradeAddsARevisionAndKeepsTheOldOne() = libraryTest { path ->
        createVersion1(path)
        val chapter = LocalChapterImport(
            fileReference = "local/Old series/Ch. 42.cbz",
            number = "42",
            translation = "A",
            pages = listOf(LocalPageImport("page-13-café.png", 0, "a".repeat(64)), LocalPageImport("page-13-café.png", 1, "b".repeat(64))),
        )

        withLibrary(path) { db ->
            val result = db.write { it.importEdition(LocalEditionImport("Old series", "Standard", "local/Old series", listOf(chapter))) }

            assertEquals(ChapterId("c1"), result.chapters.single().chapterId)
            assertEquals(EditionId("e1"), result.editionId)
            assertEquals(Revised, result.chapters.single().outcome)
            val revisions = db.read { it.manifestRevisions(ChapterId("c1")) }
            assertEquals(listOf("r1", result.chapters.single().manifestRevisionId.value), revisions.map { it.id.value })
            assertEquals(listOf(PageId("p1"), PageId("p2")), revisions[0].pages.map { it.id })
            assertEquals(listOf(0, 1), revisions[1].pages.map { it.sourceOrdinal })
        }
    }

    @Test
    fun failedUpgradeLeavesTheVersion1FileUnchanged() = libraryTest { path ->
        createVersion1(path)
        // An index name the upgrade creates, so the upgrade fails after altering tables.
        rawExecute(path, "CREATE INDEX page_source_ordinal ON page (entry_name)")

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path) }

        withRawConnection(path) { connection ->
            assertEquals(1, connection.long("PRAGMA user_version"))
            assertEquals(listOf("id", "manifest_revision_id", "ordinal", "entry_name"), connection.texts("SELECT name FROM pragma_table_info('page')"))
            assertFalse("publication_date" in connection.texts("SELECT name FROM pragma_table_info('manifest_revision')"))
            assertEquals(listOf("p1", "p2"), connection.texts("SELECT id FROM page ORDER BY ordinal"))
        }
    }

    private fun schemaOf(path: String): List<String> = withRawConnection(path) { connection ->
        connection.texts(
            """
            SELECT t.name || ' strict=' || t.strict || ': ' || group_concat(c.name || ' ' || c.type || ' notnull=' || c."notnull" || ' pk=' || c.pk, ', ')
            FROM pragma_table_list t JOIN pragma_table_info(t.name) c
            WHERE t.schema = 'main' AND t.type = 'table' AND t.name NOT LIKE 'sqlite_%'
            GROUP BY t.name ORDER BY t.name
            """.trimIndent(),
        ) + connection.texts(
            """
            SELECT m.name || ' on ' || m.tbl_name || ' unique=' || l."unique" || ': ' || group_concat(i.name, ', ')
            FROM sqlite_schema m JOIN pragma_index_list(m.tbl_name) l ON l.name = m.name JOIN pragma_index_info(m.name) i
            WHERE m.type = 'index' GROUP BY m.name ORDER BY m.name
            """.trimIndent(),
        )
    }
}
