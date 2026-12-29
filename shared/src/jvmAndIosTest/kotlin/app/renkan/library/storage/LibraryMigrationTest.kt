package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.ChapterImportOutcome.Revised
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Instant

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

    /** What versions 2 and 3 of the app added to version 1. Kept verbatim so upgrades can be tested. */
    private val version3 = version1.dropLast(1) + listOf(
        """ALTER TABLE manifest_revision ADD COLUMN publication_date TEXT
            CHECK (publication_date GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]')""",
        "ALTER TABLE page ADD COLUMN source_ordinal INTEGER CHECK (source_ordinal >= 0)",
        """ALTER TABLE page ADD COLUMN content_sha256 TEXT
            CHECK (length(content_sha256) = 64 AND content_sha256 NOT GLOB '*[^0-9a-f]*')""",
        "ALTER TABLE page ADD COLUMN failure TEXT CHECK (failure <> '')",
        "CREATE UNIQUE INDEX page_source_ordinal ON page (manifest_revision_id, source_ordinal)",
        "ALTER TABLE local_file_binding ADD COLUMN file_modified_at INTEGER",
        "ALTER TABLE local_file_binding ADD COLUMN grant_reference TEXT CHECK (grant_reference <> '')",
        "ALTER TABLE local_file_binding ADD COLUMN display_name TEXT CHECK (display_name <> '')",
        "ALTER TABLE local_file_binding ADD COLUMN kind TEXT CHECK (kind IN ('archive', 'folder'))",
        "CREATE INDEX local_file_binding_grant ON local_file_binding (grant_reference)",
        "PRAGMA user_version = 3",
    )

    private val version3Rows = listOf(
        "INSERT INTO series VALUES ('s1', 'Strip', NULL, NULL)",
        "INSERT INTO edition VALUES ('e1', 's1', NULL)",
        "INSERT INTO chapter VALUES ('c1', 'e1', '3', NULL)",
        "INSERT INTO manifest_revision VALUES ('r1', 'c1', 1, '2020-01-01')",
        "INSERT INTO page VALUES ('p1', 'r1', 0, 'strip-1.png', 0, '${"a".repeat(64)}', NULL)",
        "INSERT INTO page VALUES ('p2', 'r1', 1, 'strip-2.png', 1, NULL, 'damaged_image')",
        "INSERT INTO local_file_binding VALUES ('b1', 'local/Strip.cbz', NULL, 'c1', 1600000000000, 'grant:1', 'Strip.cbz', 'archive')",
    )

    @Test
    fun version3LibraryIsUpgradedWithoutSizesOrReadingProgress() = libraryTest { path ->
        rawExecute(path, *(version3 + version3Rows).toTypedArray())

        withLibrary(path) { db ->
            assertEquals(
                listOf(
                    "series s1 title=Strip source=null",
                    "  edition e1 name=null",
                    "    chapter c1 number=3 translation=null",
                    "      revision r1 1 date=2020-01-01",
                    "        page p1 0 strip-1.png source=0 sha256=${"a".repeat(64)} failure=null",
                    "        page p2 1 strip-2.png source=1 sha256=null failure=DamagedImage",
                    "binding b1 local/Strip.cbz edition=null chapter=c1 modified=2020-09-13T12:26:40Z",
                ),
                db.contents(),
            )
            assertEquals(listOf(null, null), db.read { it.manifestRevisions(ChapterId("c1")) }.single().pages.map { it.size })
            assertEquals(ReadingProgress(ChapterId("c1"), 0, null, null, null), db.read { it.readingProgress(ChapterId("c1")) })
        }
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM reading_progress"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    /** What version 4 of the app added to version 3. Kept verbatim so upgrades can be tested. */
    private val version4 = version3.dropLast(1) + listOf(
        "ALTER TABLE page ADD COLUMN width INTEGER CHECK (width > 0)",
        "ALTER TABLE page ADD COLUMN height INTEGER CHECK (height > 0)",
        "ALTER TABLE page ADD COLUMN byte_count INTEGER CHECK (byte_count > 0)",
        """CREATE TABLE reading_progress (
                chapter_id TEXT NOT NULL PRIMARY KEY REFERENCES chapter (id),
                generation INTEGER NOT NULL CHECK (generation >= 0),
                manifest_revision_id TEXT REFERENCES manifest_revision (id),
                page_id TEXT REFERENCES page (id),
                page_offset REAL CHECK (page_offset >= 0 AND page_offset < 1),
                mode TEXT CHECK (mode <> ''),
                direction TEXT CHECK (direction <> ''),
                furthest_page_id TEXT REFERENCES page (id),
                furthest_offset REAL CHECK (furthest_offset >= 0 AND furthest_offset < 1),
                CHECK ((page_id IS NULL) = (page_offset IS NULL) AND (page_id IS NULL) = (mode IS NULL)
                    AND (page_id IS NULL) = (direction IS NULL)),
                CHECK ((furthest_page_id IS NULL) = (furthest_offset IS NULL)),
                CHECK (manifest_revision_id IS NOT NULL OR (page_id IS NULL AND furthest_page_id IS NULL))
            ) STRICT""",
        "CREATE INDEX reading_progress_page ON reading_progress (page_id)",
        "CREATE INDEX reading_progress_furthest_page ON reading_progress (furthest_page_id)",
        "CREATE INDEX reading_progress_revision ON reading_progress (manifest_revision_id)",
        "PRAGMA user_version = 4",
    )

    private val version4Rows = version3Rows.map {
        it.replace("INSERT INTO page VALUES", "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure) VALUES")
    } + listOf(
        "UPDATE page SET width = 1200, height = 30000, byte_count = 5000 WHERE id = 'p1'",
        "INSERT INTO reading_progress VALUES ('c1', 2, 'r1', 'p1', 0.5, 'continuous', 'top_to_bottom', 'p1', 0.75)",
    )

    @Test
    fun version4LibraryIsUpgradedKeepingItsReadingProgressWithoutACompletion() = libraryTest { path ->
        rawExecute(path, *(version4 + version4Rows).toTypedArray())
        val chapterId = ChapterId("c1")
        val expected = ReadingProgress(
            chapterId,
            generation = 2,
            revisionId = ManifestRevisionId("r1"),
            position = ReadingPosition(PageAnchor(PageId("p1"), 0.5), ReadingMode.Continuous, ReadingDirection.TopToBottom),
            furthest = PageAnchor(PageId("p1"), 0.75),
            completed = false,
        )

        withLibrary(path) { db -> assertEquals(expected, db.read { it.readingProgress(chapterId) }) }
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM chapter_completion"))
        }
        assertEquals(emptyList(), integrityProblems(path))

        withLibrary(path) { db ->
            val update = ReadingPositionUpdate(chapterId, 2, ManifestRevisionId("r1"), expected.position!!, completed = true)
            assertEquals(expected.copy(completed = true), db.write { it.saveReadingPosition(update) })
        }
    }

    /** What version 5 of the app added to version 4. Kept verbatim so upgrades can be tested. */
    private val version5 = version4.dropLast(1) + listOf(
        """CREATE TABLE chapter_completion (
                chapter_id TEXT NOT NULL REFERENCES chapter (id),
                generation INTEGER NOT NULL CHECK (generation >= 0),
                manifest_revision_id TEXT NOT NULL REFERENCES manifest_revision (id),
                PRIMARY KEY (chapter_id, generation)
            ) STRICT""",
        "CREATE INDEX chapter_completion_revision ON chapter_completion (manifest_revision_id)",
        "PRAGMA user_version = 5",
    )

    /**
     * Two translations of 42 read to their end, B with its place on its second page, and 41 read
     * before and started over since, with grants for every chapter file.
     */
    private val version5Rows = listOf(
        "INSERT INTO series VALUES ('s1', 'Standard series', NULL, NULL)",
        "INSERT INTO edition VALUES ('e1', 's1', 'Standard')",
        "INSERT INTO chapter VALUES ('c41', 'e1', '41', NULL), ('c42a', 'e1', '42', 'A'), ('c42b', 'e1', '42', 'B')",
        "INSERT INTO manifest_revision VALUES ('r41', 'c41', 1, NULL), ('r42a', 'c42a', 1, NULL), ('r42b', 'c42b', 1, '2020-01-01')",
        """INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure, width, height, byte_count) VALUES
            ('p41', 'r41', 0, '1.png', 0, '${"1".repeat(64)}', NULL, 800, 1200, 100),
            ('p42a1', 'r42a', 0, '1.png', 0, '${"2".repeat(64)}', NULL, 800, 1200, 100),
            ('p42a2', 'r42a', 1, '2.png', 1, '${"3".repeat(64)}', NULL, 800, 1200, 100),
            ('p42b1', 'r42b', 0, '1.png', 0, '${"4".repeat(64)}', NULL, 800, 1200, 100),
            ('p42b2', 'r42b', 1, '2.png', 1, NULL, 'damaged_image', NULL, NULL, NULL)""",
        """INSERT INTO local_file_binding VALUES
            ('b0', 'local/Standard', 'e1', NULL, NULL, NULL, NULL, NULL),
            ('b41', 'local/Standard/Ch. 41.cbz', NULL, 'c41', 1600000000000, 'grant:1', 'Ch. 41.cbz', 'archive'),
            ('b42a', 'local/Standard/Ch. 42 A', NULL, 'c42a', NULL, 'grant:1', 'Ch. 42 A', 'folder'),
            ('b42b', 'local/Standard/Ch. 42 B.cbz', NULL, 'c42b', 1600000000001, 'grant:2', 'Ch. 42 B.cbz', 'archive')""",
        """INSERT INTO reading_progress VALUES
            ('c42a', 0, 'r42a', 'p42a2', 0.5, 'continuous', 'top_to_bottom', 'p42a2', 0.75),
            ('c42b', 0, 'r42b', 'p42b2', 0.25, 'continuous', 'top_to_bottom', 'p42b2', 0.25),
            ('c41', 1, NULL, NULL, NULL, NULL, NULL, NULL, NULL)""",
        "INSERT INTO chapter_completion VALUES ('c42a', 0, 'r42a'), ('c42b', 0, 'r42b'), ('c41', 0, 'r41')",
    )

    /** Every column version 5 had, row by row, in a stable order. */
    private fun version5Columns(path: String): List<String> = withRawConnection(path) { connection ->
        listOf(
            "SELECT * FROM series ORDER BY id",
            "SELECT id, series_id, name FROM edition ORDER BY id",
            "SELECT * FROM chapter ORDER BY id",
            "SELECT * FROM manifest_revision ORDER BY id",
            "SELECT id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure, width, height, byte_count FROM page ORDER BY id",
            "SELECT * FROM local_file_binding ORDER BY id",
            "SELECT * FROM reading_progress ORDER BY chapter_id",
            "SELECT chapter_id, generation, manifest_revision_id FROM chapter_completion ORDER BY chapter_id, generation",
        ).flatMap { sql -> listOf(sql) + connection.rows(sql) }
    }

    @Test
    fun version5LibraryIsUpgradedKeepingProgressCompletionsAndGrantsWithoutInventingHistory() = libraryTest { path ->
        rawExecute(path, *(version5 + version5Rows).toTypedArray())
        val before = version5Columns(path)

        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(true, reader.readingProgress(ChapterId("c42a")).completed)
                val b = reader.readingProgress(ChapterId("c42b"))
                assertEquals(true, b.completed)
                assertEquals(PageAnchor(PageId("p42b2"), 0.25), b.position?.anchor)
                assertEquals(ReadingProgress(ChapterId("c41"), 1, null, null, null, completed = false), reader.readingProgress(ChapterId("c41")))
                assertEquals(emptyList(), reader.readingHistory(limit = 10))
                assertEquals(emptyList(), reader.categories())
                assertEquals(listOf(false), reader.editions(SeriesId("s1")).map { it.favorite })
                assertEquals(listOf(null), reader.editions(SeriesId("s1")).map { it.removedAt })
                assertEquals(false, reader.isBookmarked(ChapterId("c42b")))
            }
        }

        assertEquals(before, version5Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM reading_history"))
            assertEquals(0, connection.long("SELECT count(*) FROM chapter_bookmark"))
            assertEquals(0, connection.long("SELECT count(*) FROM edition_category"))
        }
        assertEquals(emptyList(), integrityProblems(path))

        val readAt = Instant.fromEpochMilliseconds(1_700_000_000_000)
        withLibrary(path) { db ->
            val position = ReadingPosition(PageAnchor(PageId("p42a1"), 0.5), ReadingMode.Continuous, ReadingDirection.TopToBottom)
            db.write { it.saveReadingPosition(ReadingPositionUpdate(ChapterId("c42a"), 0, ManifestRevisionId("r42a"), position, readAt = readAt)) }
            assertEquals(listOf(ReadingHistoryEntry(ChapterId("c42a"), readAt)), db.read { it.readingHistory(limit = 10) })
        }
    }

    /** What version 6 of the app added to version 5. Kept verbatim so upgrades can be tested. */
    private val version6 = version5.dropLast(1) + listOf(
        "ALTER TABLE edition ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0 CHECK (favorite IN (0, 1))",
        "ALTER TABLE edition ADD COLUMN removed_at INTEGER",
        """CREATE TABLE category (
                id TEXT NOT NULL PRIMARY KEY,
                name TEXT NOT NULL COLLATE NOCASE UNIQUE CHECK (name <> '' AND name = trim(name)),
                hidden INTEGER NOT NULL DEFAULT 0 CHECK (hidden IN (0, 1))
            ) STRICT""",
        """CREATE TABLE edition_category (
                edition_id TEXT NOT NULL REFERENCES edition (id),
                category_id TEXT NOT NULL REFERENCES category (id),
                PRIMARY KEY (edition_id, category_id)
            ) STRICT""",
        "CREATE INDEX edition_category_category ON edition_category (category_id)",
        "CREATE TABLE chapter_bookmark (chapter_id TEXT NOT NULL PRIMARY KEY REFERENCES chapter (id)) STRICT",
        """CREATE TABLE reading_history (
                chapter_id TEXT NOT NULL PRIMARY KEY REFERENCES chapter (id),
                read_at INTEGER NOT NULL
            ) STRICT""",
        "CREATE INDEX reading_history_read_at ON reading_history (read_at)",
        "PRAGMA user_version = 6",
    )

    private val version6Rows = version5Rows.map { it.replace("INSERT INTO edition VALUES", "INSERT INTO edition (id, series_id, name) VALUES") } + listOf(
        "UPDATE edition SET favorite = 1 WHERE id = 'e1'",
        "INSERT INTO category VALUES ('k1', 'Weekly', 1)",
        "INSERT INTO edition_category VALUES ('e1', 'k1')",
        "INSERT INTO chapter_bookmark VALUES ('c42b')",
        "INSERT INTO reading_history VALUES ('c42a', 1700000000000)",
    )

    /** Every column version 6 had, row by row, in a stable order. */
    private fun version6Columns(path: String): List<String> = withRawConnection(path) { connection ->
        listOf(
            "SELECT * FROM series ORDER BY id",
            "SELECT * FROM edition ORDER BY id",
            "SELECT * FROM chapter ORDER BY id",
            "SELECT * FROM manifest_revision ORDER BY id",
            "SELECT id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure, width, height, byte_count FROM page ORDER BY id",
            "SELECT * FROM local_file_binding ORDER BY id",
            "SELECT * FROM reading_progress ORDER BY chapter_id",
            "SELECT chapter_id, generation, manifest_revision_id FROM chapter_completion ORDER BY chapter_id, generation",
            "SELECT * FROM category ORDER BY id",
            "SELECT * FROM edition_category ORDER BY edition_id",
            "SELECT * FROM chapter_bookmark ORDER BY chapter_id",
            "SELECT * FROM reading_history ORDER BY chapter_id",
        ).flatMap { sql -> listOf(sql) + connection.rows(sql) }
    }

    @Test
    fun version6LibraryIsUpgradedKeepingEveryRowWithoutInventingOrientations() = libraryTest { path ->
        rawExecute(path, *(version6 + version6Rows).toTypedArray())
        val before = version6Columns(path)

        withLibrary(path) { db ->
            db.read { reader ->
                val pages = listOf("c41", "c42a", "c42b").flatMap { reader.manifestRevisions(ChapterId(it)).single().pages }
                assertEquals(List(5) { null }, pages.map { it.orientation })
                assertEquals(PageAnchor(PageId("p42b2"), 0.25), reader.readingProgress(ChapterId("c42b")).position?.anchor)
                assertEquals(listOf(ReadingHistoryEntry(ChapterId("c42a"), Instant.fromEpochMilliseconds(1_700_000_000_000))), reader.readingHistory(limit = 10))
            }
        }

        assertEquals(before, version6Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM page WHERE orientation IS NOT NULL"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    /** What version 7 of the app added to version 6. Kept verbatim so upgrades can be tested. */
    private val version7 = version6.dropLast(1) + listOf(
        "ALTER TABLE page ADD COLUMN orientation INTEGER CHECK (orientation BETWEEN 1 AND 8)",
        "PRAGMA user_version = 7",
    )

    private val version7Rows = version6Rows + listOf(
        "UPDATE page SET orientation = 6 WHERE id = 'p41'",
        "UPDATE series SET source_id = '007', source_series_key = 'key' WHERE id = 's1'",
    )

    /** Every column version 7 had, row by row, in a stable order. */
    private fun version7Columns(path: String): List<String> =
        version6Columns(path) + withRawConnection(path) { it.rows("SELECT id, orientation FROM page ORDER BY id") }

    @Test
    fun version7LibraryIsUpgradedKeepingEveryRowWithoutInventingRepositories() = libraryTest { path ->
        rawExecute(path, *(version7 + version7Rows).toTypedArray())
        val before = version7Columns(path)

        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(emptyList(), reader.catalog.repositories())
                assertEquals(ContentChoices(), reader.catalog.contentChoices())
            }
        }

        assertEquals(before, version7Columns(path))
        withRawConnection(path) { connection -> assertEquals(24, connection.long("PRAGMA user_version")) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion7FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version7 + version7Rows).toTypedArray())
        // The last table the upgrade creates, so the upgrade fails after creating the others.
        rawExecute(path, "CREATE TABLE catalog_choice (kept TEXT)", "INSERT INTO catalog_choice VALUES ('kept')")
        val before = version7Columns(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version7Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(7, connection.long("PRAGMA user_version"))
            assertEquals(listOf("kept"), connection.texts("SELECT kept FROM catalog_choice"))
            assertEquals(0, connection.long("SELECT count(*) FROM sqlite_schema WHERE name = 'source_repository'"))
        }
    }

    /** What version 8 of the app added to version 7. Kept verbatim so upgrades can be tested. */
    private val version8 = version7.dropLast(1) + listOf(
        """
        CREATE TABLE source_repository (
            id TEXT NOT NULL PRIMARY KEY,
            address TEXT NOT NULL UNIQUE CHECK (address <> ''),
            enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
            request INTEGER NOT NULL DEFAULT 0 CHECK (request >= 0),
            snapshot INTEGER NOT NULL DEFAULT 0 CHECK (snapshot >= 0),
            name TEXT,
            badge_label TEXT,
            signing_key TEXT CHECK (signing_key <> ''),
            website TEXT,
            discord TEXT,
            icon_url TEXT,
            separate_list_url TEXT,
            refreshed_at INTEGER,
            failure TEXT CHECK (failure <> ''),
            failed_at INTEGER,
            CHECK ((snapshot = 0) = (refreshed_at IS NULL) AND (snapshot = 0) = (name IS NULL)
                AND (snapshot = 0) = (badge_label IS NULL) AND (snapshot = 0) = (signing_key IS NULL)
                AND (snapshot = 0) = (website IS NULL)),
            CHECK ((failure IS NULL) = (failed_at IS NULL))
        ) STRICT
        """,
        """
        CREATE TABLE repository_approved_origin (
            repository_id TEXT NOT NULL REFERENCES source_repository (id) ON DELETE CASCADE,
            origin TEXT NOT NULL CHECK (origin <> ''),
            PRIMARY KEY (repository_id, origin)
        ) STRICT
        """,
        """
        CREATE TABLE catalog_package (
            repository_id TEXT NOT NULL REFERENCES source_repository (id) ON DELETE CASCADE,
            position INTEGER NOT NULL CHECK (position >= 0),
            package_name TEXT NOT NULL CHECK (package_name <> ''),
            name TEXT NOT NULL,
            apk_url TEXT NOT NULL,
            icon_url TEXT NOT NULL,
            jar_url TEXT NOT NULL,
            extension_library TEXT NOT NULL,
            version_code INTEGER NOT NULL,
            version_name TEXT NOT NULL,
            content_warning INTEGER NOT NULL,
            PRIMARY KEY (repository_id, position),
            UNIQUE (repository_id, package_name)
        ) STRICT
        """,
        """
        CREATE TABLE catalog_source (
            repository_id TEXT NOT NULL,
            source_id INTEGER NOT NULL,
            package_position INTEGER NOT NULL,
            position INTEGER NOT NULL CHECK (position >= 0),
            name TEXT NOT NULL,
            language TEXT NOT NULL,
            home_url TEXT NOT NULL,
            message TEXT,
            PRIMARY KEY (repository_id, source_id),
            UNIQUE (repository_id, package_position, position),
            FOREIGN KEY (repository_id, package_position) REFERENCES catalog_package (repository_id, position) ON DELETE CASCADE
        ) STRICT
        """,
        """
        CREATE TABLE catalog_source_mirror (
            repository_id TEXT NOT NULL,
            source_id INTEGER NOT NULL,
            position INTEGER NOT NULL CHECK (position >= 0),
            url TEXT NOT NULL,
            PRIMARY KEY (repository_id, source_id, position),
            FOREIGN KEY (repository_id, source_id) REFERENCES catalog_source (repository_id, source_id) ON DELETE CASCADE
        ) STRICT
        """,
        """
        CREATE TABLE catalog_choice (
            kind TEXT NOT NULL CHECK (kind IN ('language', 'content')),
            value TEXT NOT NULL CHECK (kind = 'language' OR value IN ('unspecified', 'mixed', 'nsfw', 'unrecognized')),
            PRIMARY KEY (kind, value)
        ) STRICT
        """,
        "PRAGMA user_version = 8",
    )

    private val version8Rows = version7Rows + listOf(
        """
        INSERT INTO source_repository (id, address, enabled, request, snapshot, name, badge_label, signing_key, website, refreshed_at)
        VALUES ('r1', 'https://one.example/index.pb', 0, 5, 2, 'One', '1', 'key', '', 7)
        """,
        "INSERT INTO repository_approved_origin VALUES ('r1', 'https://other.example')",
        "INSERT INTO catalog_package VALUES ('r1', 0, 'app.one', 'One', '', '', '', '1.6', 20, '1.6.20', 1)",
        "INSERT INTO catalog_source VALUES ('r1', 9007199254740993, 0, 0, 'One', 'en', '', NULL)",
        "INSERT INTO catalog_source_mirror VALUES ('r1', 9007199254740993, 0, 'https://mirror.example')",
        "INSERT INTO catalog_choice VALUES ('language', 'en')",
    )

    /** Every column version 8 had, row by row, in a stable order. */
    private fun version8Columns(path: String): List<String> = version7Columns(path) + withRawConnection(path) { connection ->
        connection.rows(
            """
            SELECT id, address, enabled, request, snapshot, name, badge_label, signing_key, website, discord, icon_url, separate_list_url,
                refreshed_at, failure, failed_at
            FROM source_repository ORDER BY id
            """,
        ) +
            connection.rows("SELECT repository_id, origin FROM repository_approved_origin") +
            connection.rows("SELECT * FROM catalog_package") +
            connection.rows("SELECT * FROM catalog_source") +
            connection.rows("SELECT * FROM catalog_source_mirror") +
            connection.rows("SELECT kind, value FROM catalog_choice")
    }

    @Test
    fun version8LibraryIsUpgradedKeepingEveryRowWithoutInventingExtensions() = libraryTest { path ->
        rawExecute(path, *(version8 + version8Rows).toTypedArray())
        val before = version8Columns(path)

        withLibrary(path) { db -> assertEquals(emptyMap(), db.read { it.activation.records() }) }

        assertEquals(before, version8Columns(path))
        withRawConnection(path) { connection -> assertEquals(24, connection.long("PRAGMA user_version")) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion8FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version8 + version8Rows).toTypedArray())
        // The last table the upgrade creates, so the upgrade fails after creating the other.
        rawExecute(path, "CREATE TABLE extension_probe (kept TEXT)", "INSERT INTO extension_probe VALUES ('kept')")
        val before = version8Columns(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version8Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(8, connection.long("PRAGMA user_version"))
            assertEquals(listOf("kept"), connection.texts("SELECT kept FROM extension_probe"))
            assertEquals(0, connection.long("SELECT count(*) FROM sqlite_schema WHERE name = 'extension_version'"))
        }
    }

    /** What version 9 of the app added to version 8. Kept verbatim so upgrades can be tested. */
    private val version9 = version8.dropLast(1) + listOf(
        """
        CREATE TABLE extension_version (
            package_name TEXT NOT NULL CHECK (package_name <> ''),
            role TEXT NOT NULL CHECK (role IN ('active', 'last_good')),
            repository_id TEXT REFERENCES source_repository (id) ON DELETE SET NULL,
            signer TEXT NOT NULL CHECK (length(signer) = 64 AND signer NOT GLOB '*[^0-9a-f]*'),
            version_code INTEGER NOT NULL,
            digest TEXT NOT NULL CHECK (length(digest) = 64 AND digest NOT GLOB '*[^0-9a-f]*'),
            PRIMARY KEY (package_name, role)
        ) STRICT
        """,
        """
        CREATE TABLE extension_probe (
            package_name TEXT NOT NULL PRIMARY KEY CHECK (package_name <> ''),
            repository_id TEXT NOT NULL REFERENCES source_repository (id) ON DELETE CASCADE,
            signer TEXT NOT NULL CHECK (length(signer) = 64 AND signer NOT GLOB '*[^0-9a-f]*'),
            version_code INTEGER NOT NULL,
            digest TEXT NOT NULL CHECK (length(digest) = 64 AND digest NOT GLOB '*[^0-9a-f]*')
        ) STRICT
        """,
        "PRAGMA user_version = 9",
    )

    private val version9Rows = version8Rows + listOf(
        "INSERT INTO extension_version VALUES ('app.one', 'active', 'r1', '${"a".repeat(64)}', 20, '${"b".repeat(64)}')",
        "INSERT INTO extension_version VALUES ('app.one', 'last_good', NULL, '${"a".repeat(64)}', 19, '${"c".repeat(64)}')",
        "INSERT INTO extension_probe VALUES ('app.one', 'r1', '${"a".repeat(64)}', 21, '${"d".repeat(64)}')",
    )

    /** Every column version 9 had, row by row, in a stable order. */
    private fun version9Columns(path: String): List<String> = version8Columns(path) + withRawConnection(path) { connection ->
        connection.rows("SELECT package_name, role, repository_id, signer, version_code, digest FROM extension_version ORDER BY role") +
            connection.rows("SELECT package_name, repository_id, signer, version_code, digest FROM extension_probe")
    }

    @Test
    fun version9LibraryIsUpgradedKeepingEveryRowWithoutInventingSources() = libraryTest { path ->
        rawExecute(path, *(version9 + version9Rows).toTypedArray())
        val before = version9Columns(path)

        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(emptyList(), reader.remote.sources())
                assertEquals(null, reader.remote.remoteEdition(EditionId("e1")))
                assertEquals(emptyList(), reader.remote.remoteChapters(EditionId("e1")))
                assertEquals(SourceReference("007", "key"), reader.series().single().source)
            }
        }

        assertEquals(before, version9Columns(path))
        withRawConnection(path) { connection -> assertEquals(24, connection.long("PRAGMA user_version")) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion9FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version9 + version9Rows).toTypedArray())
        // The last object the upgrade creates, so the upgrade fails after creating every table.
        rawExecute(path, "CREATE INDEX remote_chapter_order ON chapter (number)")
        val before = version9Columns(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version9Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(9, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM sqlite_schema WHERE name IN ('source_instance', 'remote_edition', 'remote_chapter')"))
        }
    }

    private val version10 = version9.dropLast(1) + listOf(
        """
        CREATE TABLE source_instance (
            id TEXT NOT NULL PRIMARY KEY,
            package_name TEXT NOT NULL CHECK (package_name <> ''),
            source_id INTEGER NOT NULL CHECK (source_id <> 0),
            server TEXT CHECK (server <> '' AND server NOT GLOB '*[?#@]*'),
            profile_id TEXT NOT NULL CHECK (profile_id <> ''),
            repository_id TEXT REFERENCES source_repository (id) ON DELETE SET NULL,
            repository_address TEXT NOT NULL CHECK (repository_address <> ''),
            signer TEXT NOT NULL CHECK (length(signer) = 64 AND signer NOT GLOB '*[^0-9a-f]*'),
            name TEXT CHECK (name <> ''),
            language TEXT NOT NULL,
            profile_name TEXT CHECK (profile_name <> ''),
            enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
            connection INTEGER NOT NULL DEFAULT 1 CHECK (connection >= 1),
            connected_repository_id TEXT,
            extension TEXT CHECK (length(extension) = 64 AND extension NOT GLOB '*[^0-9a-f]*'),
            runtime TEXT CHECK (length(runtime) = 64 AND runtime NOT GLOB '*[^0-9a-f]*')
        ) STRICT
        """,
        """
        CREATE UNIQUE INDEX source_instance_configuration
        ON source_instance (repository_id, signer, package_name, source_id, ifnull(server, ''), profile_id)
        """,
        """
        CREATE TABLE remote_edition (
            edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id),
            source_instance_id TEXT NOT NULL REFERENCES source_instance (id),
            series_key TEXT NOT NULL CHECK (series_key <> ''),
            edition_key TEXT CHECK (edition_key <> ''),
            request INTEGER NOT NULL DEFAULT 0 CHECK (request >= 0),
            refreshed_at INTEGER NOT NULL,
            added INTEGER NOT NULL CHECK (added IN (0, 1))
        ) STRICT
        """,
        "CREATE UNIQUE INDEX remote_edition_key ON remote_edition (source_instance_id, series_key, ifnull(edition_key, ''))",
        "CREATE UNIQUE INDEX chapter_in_edition ON chapter (id, edition_id)",
        """
        CREATE TABLE remote_chapter (
            chapter_id TEXT NOT NULL PRIMARY KEY,
            edition_id TEXT NOT NULL REFERENCES remote_edition (edition_id),
            chapter_key TEXT NOT NULL CHECK (chapter_key <> ''),
            name TEXT CHECK (name <> ''),
            position INTEGER NOT NULL CHECK (position >= 0),
            listed INTEGER NOT NULL CHECK (listed IN (0, 1)),
            UNIQUE (edition_id, chapter_key),
            FOREIGN KEY (chapter_id, edition_id) REFERENCES chapter (id, edition_id)
        ) STRICT
        """,
        "CREATE UNIQUE INDEX remote_chapter_order ON remote_chapter (edition_id, position) WHERE listed = 1",
        "PRAGMA user_version = 10",
    )

    private val version10Rows = version9Rows + listOf(
        "INSERT INTO source_instance VALUES ('i1', 'app.one', 7, 'https://library.example', 'default', 'r1', 'https://one.example/index.pb', '${"a".repeat(64)}', 'Home', 'en', NULL, 1, 3, 'r1', NULL, NULL)",
        "INSERT INTO edition (id, series_id, name) VALUES ('e9', 's1', NULL)",
        "INSERT INTO chapter (id, edition_id, number, translation) VALUES ('m1', 'e9', '1', 'A, B'), ('m2', 'e9', '2', NULL)",
        "INSERT INTO remote_edition VALUES ('e9', 'i1', '/one', NULL, 2, 5, 0)",
        "INSERT INTO remote_chapter VALUES ('m1', 'e9', '/1', 'One', 0, 1), ('m2', 'e9', '/2', NULL, 1, 0)",
    )

    /** Every column version 10 had, row by row, in a stable order. */
    private fun version10Columns(path: String): List<String> = version9Columns(path) + withRawConnection(path) { connection ->
        listOf("source_instance", "remote_edition", "remote_chapter").flatMap { connection.rows("SELECT * FROM $it ORDER BY 1") }
    }

    @Test
    fun version10LibraryIsUpgradedKeepingEveryRowAndTheGroupsItShowed() = libraryTest { path ->
        rawExecute(path, *(version10 + version10Rows).toTypedArray())
        val before = version10Columns(path)

        withLibrary(path) { db ->
            db.read { reader ->
                assertEquals(listOf(listOf("A, B"), emptyList()), reader.remote.remoteChapters(EditionId("e9")).map { it.groups })
                assertEquals(emptyList(), reader.remote.savedSearches(SourceInstanceId("i1")))
            }
        }

        assertEquals(before, version10Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(listOf("m1"), connection.texts("SELECT chapter_id FROM remote_chapter_group"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion10FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version10 + version10Rows).toTypedArray())
        // The last object the upgrade creates, so the upgrade fails after creating every other table.
        rawExecute(path, "CREATE TABLE saved_search_filter_step (other TEXT) STRICT")
        val before = version10Columns(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version10Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(10, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM sqlite_schema WHERE name IN ('remote_chapter_group', 'saved_search', 'saved_search_filter')"))
        }
    }

    private val version11 = version10.dropLast(1) + listOf(
        """
        CREATE TABLE remote_chapter_group (
            chapter_id TEXT NOT NULL REFERENCES remote_chapter (chapter_id),
            position INTEGER NOT NULL CHECK (position >= 0),
            name TEXT NOT NULL CHECK (name <> ''),
            PRIMARY KEY (chapter_id, position)
        ) STRICT
        """,
        """
        INSERT INTO remote_chapter_group (chapter_id, position, name)
        SELECT c.id, 0, c.translation FROM chapter c JOIN remote_chapter r ON r.chapter_id = c.id WHERE c.translation <> ''
        """,
        """
        CREATE TABLE saved_search (
            id TEXT NOT NULL PRIMARY KEY,
            source_instance_id TEXT NOT NULL REFERENCES source_instance (id),
            name TEXT NOT NULL CHECK (name <> '' AND name = trim(name)),
            query TEXT NOT NULL,
            UNIQUE (source_instance_id, name)
        ) STRICT
        """,
        """
        CREATE TABLE saved_search_filter (
            search_id TEXT NOT NULL REFERENCES saved_search (id) ON DELETE CASCADE,
            position INTEGER NOT NULL CHECK (position >= 0),
            kind TEXT NOT NULL CHECK (kind IN ('option', 'text', 'toggle', 'include', 'sort')),
            label TEXT CHECK ((label IS NOT NULL) = (kind IN ('option', 'text', 'sort'))),
            number INTEGER CHECK ((number IS NULL) = (kind = 'text') AND (number >= 0 OR number IS NULL)),
            among INTEGER CHECK ((among IS NOT NULL) = (kind IN ('option', 'sort')) AND (among > number OR among IS NULL)),
            ascending INTEGER CHECK ((ascending IS NOT NULL) = (kind = 'sort') AND (ascending IN (0, 1) OR ascending IS NULL)),
            PRIMARY KEY (search_id, position),
            CHECK (kind <> 'toggle' OR number <= 1),
            CHECK (kind <> 'include' OR number <= 2)
        ) STRICT
        """,
        """
        CREATE TABLE saved_search_filter_step (
            search_id TEXT NOT NULL,
            position INTEGER NOT NULL,
            depth INTEGER NOT NULL CHECK (depth >= 0),
            name TEXT NOT NULL,
            earlier INTEGER NOT NULL CHECK (earlier >= 0),
            among INTEGER NOT NULL CHECK (among > earlier),
            PRIMARY KEY (search_id, position, depth),
            FOREIGN KEY (search_id, position) REFERENCES saved_search_filter (search_id, position) ON DELETE CASCADE
        ) STRICT
        """,
        "PRAGMA user_version = 11",
    )

    private val version11Rows = version10Rows + listOf(
        "INSERT INTO source_instance VALUES ('i2', 'app.two', 8, NULL, 'default', 'r1', 'https://one.example/index.pb', '${"a".repeat(64)}', 'Site', 'en', NULL, 1, 2, 'r1', NULL, NULL)",
        "INSERT INTO remote_chapter_group VALUES ('m1', 0, 'A'), ('m1', 1, 'B')",
        "INSERT INTO saved_search VALUES ('q1', 'i1', 'Mine', 'text')",
        "INSERT INTO saved_search_filter VALUES ('q1', 0, 'option', 'Books', 1, 3, NULL)",
        "INSERT INTO saved_search_filter_step VALUES ('q1', 0, 0, 'Type', 0, 1)",
    )

    /** Every column version 11 had, row by row, in a stable order. */
    private fun version11Columns(path: String): List<String> = version10Columns(path) + withRawConnection(path) { connection ->
        listOf("remote_chapter_group", "saved_search", "saved_search_filter", "saved_search_filter_step").flatMap { connection.rows("SELECT * FROM $it ORDER BY 1, 2") }
    }

    @Test
    fun version11LibraryIsUpgradedKeepingEveryRowWithoutInventingApprovals() = libraryTest { path ->
        rawExecute(path, *(version11 + version11Rows).toTypedArray())
        val before = version11Columns(path)

        withLibrary(path) { db ->
            db.read { reader -> for (id in listOf("i1", "i2")) assertEquals(emptySet(), reader.remote.siteOrigins(SourceInstanceId(id))) }
        }

        assertEquals(before, version11Columns(path))
        withRawConnection(path) { connection -> assertEquals(24, connection.long("PRAGMA user_version")) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion11FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version11 + version11Rows).toTypedArray())
        rawExecute(path, "CREATE TABLE source_origin (other TEXT) STRICT")
        val before = version11Columns(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version11Columns(path))
        withRawConnection(path) { connection -> assertEquals(11, connection.long("PRAGMA user_version")) }
    }

    /** What version 12 of the app added to version 11. Kept verbatim so upgrades can be tested. */
    private val version12 = version11.dropLast(1) + listOf(
        """
        CREATE TABLE source_origin (
            source_instance_id TEXT NOT NULL REFERENCES source_instance (id),
            origin TEXT NOT NULL CHECK (origin GLOB 'http*://?*' AND substr(origin, instr(origin, '://') + 3) NOT GLOB '*[^a-z0-9._:-]*'),
            PRIMARY KEY (source_instance_id, origin)
        ) STRICT
        """,
        "PRAGMA user_version = 12",
    )

    private val version12Rows = version11Rows + listOf(
        "INSERT INTO source_origin VALUES ('i2', 'https://site.example')",
        "INSERT INTO category (id, name, hidden) VALUES ('k12', 'Kept hidden', 1)",
        "INSERT INTO edition_category SELECT edition_id, 'k12' FROM remote_edition LIMIT 1",
    )

    private fun version12Columns(path: String): List<String> =
        version11Columns(path) + withRawConnection(path) { connection -> connection.rows("SELECT * FROM source_origin ORDER BY 1, 2") }

    private val version13 = version12.dropLast(1) + listOf(
        """
        CREATE TABLE import_collection (
            id TEXT NOT NULL PRIMARY KEY CHECK (id <> '' AND instr(id, char(0)) = 0),
            format TEXT NOT NULL CHECK (format <> '' AND instr(format, char(0)) = 0)
        ) STRICT
        """,
        """
        CREATE TABLE imported_source (
            collection_id TEXT NOT NULL REFERENCES import_collection (id),
            source_key TEXT NOT NULL CHECK (source_key <> '' AND instr(source_key, char(0)) = 0),
            label TEXT CHECK (label <> '' AND instr(label, char(0)) = 0),
            PRIMARY KEY (collection_id, source_key)
        ) STRICT
        """,
        """
        CREATE TABLE imported_edition (
            edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id),
            collection_id TEXT NOT NULL,
            source_key TEXT NOT NULL,
            series_key TEXT NOT NULL CHECK (series_key <> '' AND instr(series_key, char(0)) = 0),
            added INTEGER NOT NULL CHECK (added IN (0, 1)),
            in_library INTEGER CHECK (in_library IN (0, 1)),
            title TEXT,
            artist TEXT,
            author TEXT,
            description TEXT,
            status INTEGER,
            notes TEXT,
            added_at_ms INTEGER,
            membership_changed_at_s INTEGER,
            changed_at_s INTEGER,
            legacy_viewer INTEGER,
            viewer_flags INTEGER,
            chapter_flags INTEGER,
            update_strategy INTEGER,
            has_details INTEGER CHECK (has_details IN (0, 1)),
            UNIQUE (collection_id, source_key, series_key),
            UNIQUE (collection_id, edition_id),
            FOREIGN KEY (collection_id, source_key) REFERENCES imported_source (collection_id, source_key)
        ) STRICT
        """,
        """
        CREATE TABLE imported_edition_text (
            edition_id TEXT NOT NULL REFERENCES imported_edition (edition_id),
            kind TEXT NOT NULL CHECK (kind IN ('genre', 'excluded_translator')),
            position INTEGER NOT NULL CHECK (position >= 0),
            value TEXT NOT NULL,
            PRIMARY KEY (edition_id, kind, position)
        ) STRICT
        """,
        """
        CREATE TABLE imported_chapter (
            chapter_id TEXT NOT NULL PRIMARY KEY,
            edition_id TEXT NOT NULL REFERENCES imported_edition (edition_id),
            chapter_key TEXT NOT NULL CHECK (chapter_key <> '' AND instr(chapter_key, char(0)) = 0),
            position INTEGER NOT NULL CHECK (position >= 0),
            source_order INTEGER,
            name TEXT,
            translation TEXT,
            number_bits INTEGER CHECK (number_bits BETWEEN -2147483648 AND 2147483647),
            fetched_at_ms INTEGER,
            uploaded_at_ms INTEGER,
            changed_at_s INTEGER,
            generation INTEGER NOT NULL CHECK (generation >= 0),
            read INTEGER CHECK (read IN (0, 1)),
            bookmarked INTEGER CHECK (bookmarked IN (0, 1)),
            last_page INTEGER,
            read_at INTEGER,
            read_duration_ms INTEGER,
            UNIQUE (edition_id, chapter_key),
            UNIQUE (edition_id, position),
            CHECK (read_duration_ms IS NULL OR read_at IS NOT NULL),
            FOREIGN KEY (chapter_id, edition_id) REFERENCES chapter (id, edition_id)
        ) STRICT
        """,
        "CREATE INDEX imported_chapter_read_at ON imported_chapter (read_at) WHERE read_at IS NOT NULL",
        """
        CREATE TABLE imported_category (
            id TEXT NOT NULL PRIMARY KEY CHECK (id <> '' AND instr(id, char(0)) = 0),
            collection_id TEXT NOT NULL REFERENCES import_collection (id),
            category_id TEXT REFERENCES category (id) ON DELETE SET NULL,
            name TEXT NOT NULL CHECK (name <> '' AND instr(name, char(0)) = 0),
            source_order INTEGER,
            source_category_id INTEGER,
            flags INTEGER,
            hidden INTEGER CHECK (hidden IN (0, 1)),
            UNIQUE (collection_id, id)
        ) STRICT
        """,
        "CREATE INDEX imported_category_category ON imported_category (category_id)",
        """
        CREATE TABLE imported_edition_category (
            collection_id TEXT NOT NULL,
            edition_id TEXT NOT NULL,
            imported_category_id TEXT NOT NULL,
            PRIMARY KEY (edition_id, imported_category_id),
            FOREIGN KEY (collection_id, edition_id) REFERENCES imported_edition (collection_id, edition_id),
            FOREIGN KEY (collection_id, imported_category_id) REFERENCES imported_category (collection_id, id)
        ) STRICT
        """,
        "CREATE INDEX imported_edition_category_category ON imported_edition_category (collection_id, imported_category_id)",
        """
        CREATE TABLE import_receipt (
            attempt_id TEXT NOT NULL PRIMARY KEY CHECK (attempt_id <> '' AND instr(attempt_id, char(0)) = 0),
            collection_id TEXT NOT NULL REFERENCES import_collection (id),
            content_sha256 TEXT NOT NULL CHECK (length(CAST(content_sha256 AS BLOB)) = 64 AND instr(content_sha256, char(0)) = 0
                AND content_sha256 NOT GLOB '*[^0-9a-f]*'),
            adapter_version INTEGER NOT NULL CHECK (adapter_version >= 1),
            app TEXT CHECK (app <> '' AND instr(app, char(0)) = 0),
            applied_at INTEGER NOT NULL
        ) STRICT
        """,
        "CREATE INDEX import_receipt_collection ON import_receipt (collection_id)",
        """
        CREATE TABLE import_receipt_group (
            attempt_id TEXT NOT NULL REFERENCES import_receipt (attempt_id),
            name TEXT NOT NULL CHECK (name IN ('titles', 'categories', 'reading', 'history', 'saved_searches')),
            PRIMARY KEY (attempt_id, name)
        ) STRICT
        """,
        """
        CREATE TABLE import_receipt_count (
            attempt_id TEXT NOT NULL REFERENCES import_receipt (attempt_id),
            record TEXT NOT NULL CHECK (record IN ('title', 'nonmember', 'title_field', 'chapter', 'chapter_field', 'category',
                'assignment', 'reading', 'history', 'tracker', 'saved_search', 'feed', 'merge', 'custom_details')),
            outcome TEXT NOT NULL CHECK (outcome IN ('stored', 'unsupported', 'not_selected', 'unclear', 'no_reading_selected',
                'needs_title', 'needs_categories', 'needs_member', 'missing_record', 'unknown_time', 'needs_choice', 'repeated',
                'unstorable')),
            count INTEGER NOT NULL CHECK (count > 0),
            PRIMARY KEY (attempt_id, record, outcome)
        ) STRICT
        """,
        "PRAGMA user_version = 13",
    )

    private val version13Rows = version12Rows + listOf(
        "INSERT INTO import_collection VALUES ('profile', 'android')",
        "INSERT INTO imported_source VALUES ('profile', '0', NULL)",
        "INSERT INTO imported_category (id, collection_id, category_id, name, hidden) VALUES ('hidden', 'profile', 'k12', 'Kept hidden', 1)",
        "INSERT INTO import_receipt VALUES ('attempt', 'profile', '${"a".repeat(64)}', 1, NULL, 1)",
        "INSERT INTO import_receipt_group VALUES ('attempt', 'categories')",
        "INSERT INTO import_receipt_count VALUES ('attempt', 'saved_search', 'unsupported', 2)",
    )

    private fun version13Columns(path: String) = version12Columns(path) + withRawConnection(path) { connection ->
        listOf(
            "* FROM import_collection", "collection_id, source_key, label FROM imported_source", "* FROM imported_category", "* FROM import_receipt_group",
            "attempt_id, collection_id, content_sha256, adapter_version, app, applied_at FROM import_receipt", "* FROM import_receipt_count",
        ).flatMap { connection.rows("SELECT $it") }
    }

    @Test
    fun version13KeepsLiveSearchesAndReceiptsWithoutInventingSearches() = libraryTest { path ->
        rawExecute(path, *(version13 + version13Rows).toTypedArray())
        val before = version13Columns(path)
        withLibrary(path) {}
        assertEquals(before, version13Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM imported_saved_search"))
            assertEquals(1, connection.long("SELECT count(*) FROM saved_search"))
        }
        val fresh = path.removeSuffix("library.db") + "fresh.db"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion13FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version13 + version13Rows).toTypedArray())
        rawExecute(path, "CREATE TABLE imported_saved_search (other TEXT) STRICT")
        val before = version13Columns(path)
        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }
        assertEquals(before, version13Columns(path))
        withRawConnection(path) { assertEquals(13, it.long("PRAGMA user_version")) }
    }

    private val version14 = version13.dropLast(1) + listOf(
        """
        CREATE TABLE imported_saved_search (
            id TEXT NOT NULL PRIMARY KEY CHECK (id <> '' AND instr(id, char(0)) = 0),
            collection_id TEXT NOT NULL,
            source_key TEXT NOT NULL,
            source_written INTEGER NOT NULL CHECK (source_written IN (0, 1) AND (source_written = 1 OR source_key = '0')),
            name TEXT NOT NULL CHECK (name <> '' AND instr(name, char(0)) = 0),
            query TEXT CHECK (instr(query, char(0)) = 0),
            filters TEXT CHECK (instr(filters, char(0)) = 0),
            FOREIGN KEY (collection_id, source_key) REFERENCES imported_source (collection_id, source_key)
        ) STRICT
        """,
        "PRAGMA user_version = 14",
    )

    /** Three more receipts, stored as c, a, b with a clock that went back. Sources 70 to 76 differ in what supports their name. */
    private val version14Rows = version13Rows + listOf(
        "INSERT INTO import_receipt VALUES ('c', 'profile', '${"c".repeat(64)}', 1, 'komikku', 3)",
        "INSERT INTO import_receipt VALUES ('a', 'profile', '${"a".repeat(64)}', 1, NULL, 3)",
        "INSERT INTO import_receipt VALUES ('b', 'profile', '${"b".repeat(64)}', 2, NULL, 1)",
        "INSERT INTO import_receipt_group VALUES ('c', 'titles'), ('c', 'history')",
        "INSERT INTO import_receipt_count VALUES ('c', 'title', 'stored', 5), ('b', 'history', 'unknown_time', 7), ('c', 'chapter_field', 'unstorable', 1)",
        "INSERT INTO import_collection VALUES ('other', 'android')",
        "INSERT INTO imported_source VALUES ('profile', '70', 'Visible'), ('profile', '71', 'Hidden'), ('profile', '72', 'Removed'), ('profile', '73', 'Searched')",
        "INSERT INTO imported_source VALUES ('profile', '74', NULL), ('profile', '75', 'Both'), ('profile', '76', 'Nonmember'), ('other', '71', 'Elsewhere'), ('other', '73', NULL)",
        "INSERT INTO imported_category (id, collection_id, category_id, name) VALUES ('detached', 'profile', NULL, 'Deleted')",
    ) + listOf(
        Triple("v", "70", 1), Triple("h", "71", 1), Triple("r", "72", 1), Triple("n", "74", 1), Triple("b1", "75", 1), Triple("b2", "75", 1), Triple("o", "76", 0),
    ).flatMap { (id, source, added) ->
        listOf(
            "INSERT INTO series (id, title) VALUES ('s-$id', '$id')",
            "INSERT INTO edition (id, series_id, removed_at) VALUES ('e-$id', 's-$id', ${if (id == "r") 5 else "NULL"})",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e-$id', 'profile', '$source', '/$id', $added)",
        )
    } + listOf(
        "INSERT INTO series (id, title) VALUES ('s-x', 'x')", "INSERT INTO edition (id, series_id) VALUES ('e-x', 's-x')",
        "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e-x', 'other', '71', '/x', 1)",
        "INSERT INTO edition_category VALUES ('e-h', 'k12'), ('e-b1', 'k12')",
        "INSERT INTO imported_edition_category VALUES ('profile', 'e-h', 'hidden')",
        "INSERT INTO chapter (id, edition_id) VALUES ('c-v', 'e-v')",
        "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation, read, last_page) VALUES ('c-v', 'e-v', '/1', 0, 0, 1, 3)",
        "INSERT INTO reading_progress (chapter_id, generation) VALUES ('c-v', 1)",
    ) + listOf("0, 'n', NULL, NULL", "1, 'n', NULL, NULL", "1, 'n', '', NULL", "1, 'n', '', '[]'", "1, 'n', NULL, '[]'", "1, 'm', NULL, NULL").mapIndexed { i, values ->
        "INSERT INTO imported_saved_search VALUES ('search-$i', 'profile', '0', $values)"
    } + "INSERT INTO imported_saved_search VALUES ('searched', 'profile', '73', 1, 'n', NULL, NULL)"

    private val version14Tables = listOf("imported_edition", "imported_chapter", "imported_edition_category", "imported_saved_search", "edition_category", "reading_progress")

    private fun version14Columns(path: String) = version13Columns(path) + withRawConnection(path) { connection ->
        version14Tables.flatMap { table -> connection.rows("SELECT rowid, * FROM $table ORDER BY rowid").map { "$table|$it" } } +
            connection.rows("SELECT rowid, attempt_id FROM import_receipt ORDER BY rowid")
    }

    private val version15 = version14 + version14Rows + listOf(
        "ALTER TABLE import_receipt ADD COLUMN mode TEXT NOT NULL DEFAULT 'fresh' CHECK (mode IN ('fresh', 'merge'))",
        """
        ALTER TABLE import_receipt ADD COLUMN merge_version INTEGER
            CHECK ((merge_version IS NOT NULL) = (mode = 'merge') AND (merge_version IS NULL OR merge_version >= 1))
        """,
        """
        ALTER TABLE import_receipt ADD COLUMN decision_sha256 TEXT
            CHECK ((decision_sha256 IS NOT NULL) = (mode = 'merge') AND (decision_sha256 IS NULL
                OR length(CAST(decision_sha256 AS BLOB)) = 64 AND instr(decision_sha256, char(0)) = 0
                AND decision_sha256 NOT GLOB '*[^0-9a-f]*'))
        """,
        """
        CREATE TABLE import_commit (
            sequence INTEGER NOT NULL PRIMARY KEY CHECK (sequence >= 1),
            attempt_id TEXT NOT NULL UNIQUE REFERENCES import_receipt (attempt_id)
        ) STRICT
        """,
        "INSERT INTO import_commit (sequence, attempt_id) SELECT row_number() OVER (ORDER BY rowid), attempt_id FROM import_receipt",
        """
        CREATE TABLE import_receipt_count_15 (
            attempt_id TEXT NOT NULL REFERENCES import_receipt (attempt_id),
            record TEXT NOT NULL CHECK (record IN ('title', 'nonmember', 'title_field', 'chapter', 'chapter_field', 'category',
                'assignment', 'reading', 'history', 'tracker', 'saved_search', 'feed', 'merge', 'custom_details')),
            outcome TEXT NOT NULL CHECK (outcome IN ('stored', 'changed', 'unchanged', 'kept_local', 'partial', 'linked', 'removed',
                'source_excluded', 'unsupported', 'not_selected', 'unclear', 'no_reading_selected', 'needs_title', 'needs_categories',
                'needs_member', 'missing_record', 'unknown_time', 'needs_choice', 'repeated', 'unstorable')),
            count INTEGER NOT NULL CHECK (count > 0),
            PRIMARY KEY (attempt_id, record, outcome)
        ) STRICT
        """,
        """
        INSERT INTO import_receipt_count_15 (attempt_id, record, outcome, count)
            SELECT attempt_id, record, outcome, count FROM import_receipt_count ORDER BY rowid
        """,
        "DROP TABLE import_receipt_count",
        "ALTER TABLE import_receipt_count_15 RENAME TO import_receipt_count",
        "ALTER TABLE imported_source ADD COLUMN shown_label TEXT CHECK (shown_label IS NULL OR shown_label IS label)",
        """
        UPDATE imported_source SET shown_label = label WHERE label IS NOT NULL AND EXISTS (
            SELECT 1 FROM imported_edition i JOIN edition e ON e.id = i.edition_id
            WHERE i.collection_id = imported_source.collection_id AND i.source_key = imported_source.source_key
                AND e.removed_at IS NULL AND NOT EXISTS (
                    SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id
                    WHERE m.edition_id = e.id AND k.hidden = 1
                )
        )
        """,
        "CREATE INDEX imported_saved_search_source ON imported_saved_search (collection_id, source_key)",
        "PRAGMA user_version = 15",
        "UPDATE import_receipt SET mode = 'merge', merge_version = 1, decision_sha256 = '${"e".repeat(64)}' WHERE attempt_id = 'b'",
        "INSERT INTO import_receipt_count VALUES ('b', 'title', 'kept_local', 2)",
    )

    private val version16 = version15 + listOf(
        """
        CREATE TABLE disconnected_series (
            series_id TEXT NOT NULL PRIMARY KEY REFERENCES series (id),
            origin INTEGER NOT NULL
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_remote_edition (
            edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id),
            origin INTEGER NOT NULL,
            refreshed_at INTEGER NOT NULL,
            added INTEGER NOT NULL CHECK (added IN (0, 1))
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_remote_chapter (
            chapter_id TEXT NOT NULL PRIMARY KEY,
            edition_id TEXT NOT NULL REFERENCES disconnected_remote_edition (edition_id),
            name TEXT CHECK (name <> ''),
            position INTEGER NOT NULL CHECK (position >= 0),
            listed INTEGER NOT NULL CHECK (listed IN (0, 1)),
            FOREIGN KEY (chapter_id, edition_id) REFERENCES chapter (id, edition_id)
        ) STRICT
        """,
        "CREATE UNIQUE INDEX disconnected_remote_chapter_order ON disconnected_remote_chapter (edition_id, position) WHERE listed = 1",
        """
        CREATE TABLE disconnected_remote_chapter_group (
            chapter_id TEXT NOT NULL REFERENCES disconnected_remote_chapter (chapter_id),
            position INTEGER NOT NULL CHECK (position >= 0),
            name TEXT NOT NULL CHECK (name <> ''),
            PRIMARY KEY (chapter_id, position)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_saved_search (
            id TEXT NOT NULL PRIMARY KEY,
            origin INTEGER NOT NULL,
            name TEXT NOT NULL CHECK (name <> '' AND name = trim(name)),
            query TEXT NOT NULL,
            UNIQUE (origin, name)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_saved_search_filter (
            search_id TEXT NOT NULL REFERENCES disconnected_saved_search (id) ON DELETE CASCADE,
            position INTEGER NOT NULL CHECK (position >= 0),
            kind TEXT NOT NULL CHECK (kind IN ('option', 'text', 'toggle', 'include', 'sort')),
            label TEXT CHECK ((label IS NOT NULL) = (kind IN ('option', 'text', 'sort'))),
            number INTEGER CHECK ((number IS NULL) = (kind = 'text') AND (number >= 0 OR number IS NULL)),
            among INTEGER CHECK ((among IS NOT NULL) = (kind IN ('option', 'sort')) AND (among > number OR among IS NULL)),
            ascending INTEGER CHECK ((ascending IS NOT NULL) = (kind = 'sort') AND (ascending IN (0, 1) OR ascending IS NULL)),
            PRIMARY KEY (search_id, position),
            CHECK (kind <> 'toggle' OR number <= 1),
            CHECK (kind <> 'include' OR number <= 2)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_saved_search_filter_step (
            search_id TEXT NOT NULL,
            position INTEGER NOT NULL,
            depth INTEGER NOT NULL CHECK (depth >= 0),
            name TEXT NOT NULL,
            earlier INTEGER NOT NULL CHECK (earlier >= 0),
            among INTEGER NOT NULL CHECK (among > earlier),
            PRIMARY KEY (search_id, position, depth),
            FOREIGN KEY (search_id, position) REFERENCES disconnected_saved_search_filter (search_id, position) ON DELETE CASCADE
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_imported_source (
            collection_id TEXT NOT NULL REFERENCES import_collection (id),
            origin INTEGER NOT NULL,
            label TEXT CHECK (label <> '' AND instr(label, char(0)) = 0),
            shown_label TEXT CHECK (shown_label IS NULL OR shown_label IS label),
            PRIMARY KEY (collection_id, origin)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_imported_edition (
            edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id),
            collection_id TEXT NOT NULL,
            origin INTEGER NOT NULL,
            added INTEGER NOT NULL CHECK (added IN (0, 1)),
            in_library INTEGER CHECK (in_library IN (0, 1)),
            title TEXT,
            artist TEXT,
            author TEXT,
            description TEXT,
            status INTEGER,
            notes TEXT,
            added_at_ms INTEGER,
            membership_changed_at_s INTEGER,
            changed_at_s INTEGER,
            legacy_viewer INTEGER,
            viewer_flags INTEGER,
            chapter_flags INTEGER,
            update_strategy INTEGER,
            has_details INTEGER CHECK (has_details IN (0, 1)),
            UNIQUE (collection_id, edition_id),
            FOREIGN KEY (collection_id, origin) REFERENCES disconnected_imported_source (collection_id, origin)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_imported_edition_text (
            edition_id TEXT NOT NULL REFERENCES disconnected_imported_edition (edition_id),
            kind TEXT NOT NULL CHECK (kind IN ('genre', 'excluded_translator')),
            position INTEGER NOT NULL CHECK (position >= 0),
            value TEXT NOT NULL,
            PRIMARY KEY (edition_id, kind, position)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_imported_chapter (
            chapter_id TEXT NOT NULL PRIMARY KEY,
            edition_id TEXT NOT NULL REFERENCES disconnected_imported_edition (edition_id),
            position INTEGER NOT NULL CHECK (position >= 0),
            source_order INTEGER,
            name TEXT,
            translation TEXT,
            number_bits INTEGER CHECK (number_bits BETWEEN -2147483648 AND 2147483647),
            fetched_at_ms INTEGER,
            uploaded_at_ms INTEGER,
            changed_at_s INTEGER,
            generation INTEGER NOT NULL CHECK (generation >= 0),
            read INTEGER CHECK (read IN (0, 1)),
            bookmarked INTEGER CHECK (bookmarked IN (0, 1)),
            last_page INTEGER,
            read_at INTEGER,
            read_duration_ms INTEGER,
            UNIQUE (edition_id, position),
            CHECK (read_duration_ms IS NULL OR read_at IS NOT NULL),
            FOREIGN KEY (chapter_id, edition_id) REFERENCES chapter (id, edition_id)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_imported_edition_category (
            collection_id TEXT NOT NULL,
            edition_id TEXT NOT NULL,
            imported_category_id TEXT NOT NULL,
            PRIMARY KEY (edition_id, imported_category_id),
            FOREIGN KEY (collection_id, edition_id) REFERENCES disconnected_imported_edition (collection_id, edition_id),
            FOREIGN KEY (collection_id, imported_category_id) REFERENCES imported_category (collection_id, id)
        ) STRICT
        """,
        """
        CREATE TABLE disconnected_imported_saved_search (
            id TEXT NOT NULL PRIMARY KEY CHECK (id <> '' AND instr(id, char(0)) = 0),
            collection_id TEXT NOT NULL,
            origin INTEGER NOT NULL,
            source_written INTEGER NOT NULL CHECK (source_written IN (0, 1)),
            name TEXT NOT NULL CHECK (name <> '' AND instr(name, char(0)) = 0),
            query TEXT CHECK (instr(query, char(0)) = 0),
            filters TEXT CHECK (instr(filters, char(0)) = 0),
            FOREIGN KEY (collection_id, origin) REFERENCES disconnected_imported_source (collection_id, origin)
        ) STRICT
        """,
        """
        CREATE TABLE recovery_receipt (
            attempt_id TEXT NOT NULL PRIMARY KEY CHECK (attempt_id <> '' AND instr(attempt_id, char(0)) = 0),
            content_sha256 TEXT NOT NULL CHECK (length(CAST(content_sha256 AS BLOB)) = 64 AND instr(content_sha256, char(0)) = 0
                AND content_sha256 NOT GLOB '*[^0-9a-f]*'),
            applied_at INTEGER NOT NULL
        ) STRICT
        """,
        "PRAGMA user_version = 16",
        "INSERT INTO series (id, title) VALUES ('recovered', 'Remote')",
        "INSERT INTO edition (id, series_id) VALUES ('restored', 'recovered')",
        "INSERT INTO disconnected_remote_edition VALUES ('restored', 42, 100, 1)",
        "INSERT INTO disconnected_saved_search VALUES ('inactive', 42, 'Saved', 'Query')",
    )

    private val version17 = version16 + listOf(
        """
        CREATE TABLE reconnected_edition (
            edition_id TEXT NOT NULL PRIMARY KEY REFERENCES remote_edition (edition_id),
            origin INTEGER NOT NULL
        ) STRICT
        """,
        "CREATE INDEX reconnected_origin ON reconnected_edition (origin)",
        "PRAGMA user_version = 17",
    )

    @Test
    fun version17KeepsEveryRowAndStartsWithoutDownloadedChapters() = libraryTest { path ->
        rawExecute(path, *version17.toTypedArray())
        val before = version15Rows(path)
        val revision = withRawConnection(path) { it.rows("SELECT chapter_id, id FROM manifest_revision ORDER BY rowid LIMIT 1").single() }
        val (chapter, revisionId) = revision.split("|")

        withLibrary(path) {}

        assertEquals(before, version15Rows(path))
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM offline_copy"))
            assertEquals(0, db.long("SELECT count(*) FROM offline_page"))
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL(
                "INSERT INTO offline_copy (id, chapter_id, manifest_revision_id, state, kept, created_at, account_token) " +
                    "VALUES ('0f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', '$chapter', '$revisionId', 'partial', 0, 1, 'unknown')",
            )
            db.execSQL(
                "INSERT INTO offline_page SELECT '0f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', manifest_revision_id, id, 1, 1 FROM page " +
                    "WHERE manifest_revision_id = '$revisionId' LIMIT 1",
            )
        }
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion17LeavesTheFileUntouched() = libraryTest { path ->
        rawExecute(path, *version17.toTypedArray(), "CREATE TABLE offline_page (existing TEXT)")
        val before = version15Rows(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { db ->
            assertEquals(17, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM sqlite_schema WHERE name IN ('manifest_revision_in_chapter', 'page_in_revision', 'offline_copy')"))
        }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private val version18 = version17 + listOf(
        "CREATE UNIQUE INDEX manifest_revision_in_chapter ON manifest_revision (chapter_id, id)",
        "CREATE UNIQUE INDEX page_in_revision ON page (manifest_revision_id, id)",
        """
        CREATE TABLE offline_copy (
            id TEXT NOT NULL PRIMARY KEY CHECK (length(CAST(id AS BLOB)) = 36 AND instr(id, char(0)) = 0
                AND id GLOB '????????-????-????-????-????????????' AND length(replace(id, '-', '')) = 32
                AND replace(id, '-', '') NOT GLOB '*[^0-9a-f]*'),
            chapter_id TEXT NOT NULL,
            manifest_revision_id TEXT NOT NULL,
            state TEXT NOT NULL CHECK (state IN ('partial', 'complete', 'releasing')),
            kept INTEGER NOT NULL DEFAULT 0 CHECK (kept IN (0, 1)),
            created_at INTEGER NOT NULL,
            UNIQUE (chapter_id, manifest_revision_id),
            UNIQUE (id, manifest_revision_id),
            FOREIGN KEY (chapter_id, manifest_revision_id) REFERENCES manifest_revision (chapter_id, id)
        ) STRICT
        """,
        """
        CREATE TABLE offline_page (
            copy_id TEXT NOT NULL,
            manifest_revision_id TEXT NOT NULL,
            page_id TEXT NOT NULL,
            byte_count INTEGER NOT NULL CHECK (byte_count > 0),
            stored_at INTEGER NOT NULL,
            PRIMARY KEY (copy_id, page_id),
            FOREIGN KEY (copy_id, manifest_revision_id) REFERENCES offline_copy (id, manifest_revision_id),
            FOREIGN KEY (page_id, manifest_revision_id) REFERENCES page (id, manifest_revision_id)
        ) STRICT
        """,
        "INSERT INTO offline_copy SELECT '0f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', chapter_id, id, 'partial', 1, 7 FROM manifest_revision ORDER BY rowid LIMIT 1",
        "INSERT INTO offline_page SELECT c.id, c.manifest_revision_id, p.id, 3, 8 FROM offline_copy c JOIN page p ON p.manifest_revision_id = c.manifest_revision_id ORDER BY p.ordinal LIMIT 1",
        "PRAGMA user_version = 18",
    )

    @Test
    fun version18KeepsEveryRowAndStartsWithoutDownloadRequests() = libraryTest { path ->
        rawExecute(path, *version18.toTypedArray())
        val before = version15Rows(path)
        val (chapter, revision) = withRawConnection(path) { it.rows("SELECT chapter_id, manifest_revision_id FROM offline_copy").single() }.split("|")
        assertEquals(1, withRawConnection(path) { it.long("SELECT count(*) FROM offline_page") })

        withLibrary(path) {}

        assertEquals(before, version15Rows(path))
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM download_request"))
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL(
                "INSERT INTO download_request VALUES ('1f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', '$chapter', '$revision', 0, 1, 'queued', NULL, 0, NULL, 'person', 9)",
            )
        }
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion18LeavesTheFileUntouched() = libraryTest { path ->
        rawExecute(path, *version18.toTypedArray(), "CREATE TABLE download_request_order (existing TEXT)")
        val before = version15Rows(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { db ->
            assertEquals(18, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM sqlite_schema WHERE name = 'download_request'"))
        }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private val version19 = version18.dropLast(1) + listOf(
        """
        CREATE TABLE download_request (
            id TEXT NOT NULL PRIMARY KEY CHECK (length(CAST(id AS BLOB)) = 36 AND instr(id, char(0)) = 0
                AND id GLOB '????????-????-????-????-????????????' AND length(replace(id, '-', '')) = 32
                AND replace(id, '-', '') NOT GLOB '*[^0-9a-f]*'),
            chapter_id TEXT NOT NULL UNIQUE REFERENCES chapter (id),
            manifest_revision_id TEXT,
            position INTEGER NOT NULL CHECK (position >= 0),
            sequence INTEGER NOT NULL UNIQUE CHECK (sequence >= 1),
            state TEXT NOT NULL CHECK (state IN ('queued', 'waiting', 'failed', 'paused')),
            reason TEXT,
            attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
            next_attempt_at INTEGER,
            origin TEXT NOT NULL CHECK (origin IN ('person', 'rule')),
            requested_at INTEGER NOT NULL,
            CHECK ((state = 'queued') = (reason IS NULL)),
            CHECK (state <> 'waiting' OR reason IN ('sign_in_needed', 'site_not_approved', 'source_unavailable',
                'source_turned_off', 'runtime_unsupported', 'account_changed')),
            CHECK (state <> 'paused' OR reason IN ('by_person', 'edition_removed')),
            CHECK (state <> 'failed' OR reason IN ('retries_exhausted', 'pages_changed')),
            CHECK (next_attempt_at IS NULL OR state = 'queued'),
            FOREIGN KEY (chapter_id, manifest_revision_id) REFERENCES manifest_revision (chapter_id, id)
        ) STRICT
        """,
        "CREATE INDEX download_request_order ON download_request (position, sequence)",
        "INSERT INTO chapter (id, edition_id) SELECT 'c-download', edition_id FROM chapter WHERE id = (SELECT chapter_id FROM offline_copy)",
        """
        INSERT INTO download_request SELECT '1f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', chapter_id, manifest_revision_id, 0, 1, 'queued', NULL, 2, 40,
            'rule', 9 FROM offline_copy
        """,
        "INSERT INTO download_request VALUES ('2f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', 'c-download', NULL, 1, 2, 'paused', 'by_person', 0, NULL, 'person', 10)",
        "PRAGMA user_version = 19",
    )

    @Test
    fun version19KeepsEveryRowAndStartsWithDefaultDeviceSettings() = libraryTest { path ->
        rawExecute(path, *version19.toTypedArray())
        val before = version15Rows(path)
        val edition = withRawConnection(path) { db ->
            assertEquals(2, db.long("SELECT count(*) FROM download_request"))
            assertEquals(1, db.long("SELECT count(*) FROM offline_page"))
            db.texts("SELECT edition_id FROM chapter WHERE id = 'c-download'").single()
        }

        withLibrary(path) { db ->
            assertEquals(true, db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertEquals(false, db.read { it.settings[DeviceSetting.DownloadsPaused] })
            assertEquals(false, db.read { it.settings.onlyUnmetered(EditionId(edition)) })
        }

        assertEquals(before, version15Rows(path))
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM device_setting"))
            assertEquals(0, db.long("SELECT count(*) FROM download_rule"))
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('$edition', 1)")
            db.execSQL("INSERT INTO device_setting VALUES ('unmetered_only', 'false')")
        }
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion19LeavesTheFileUntouched() = libraryTest { path ->
        rawExecute(path, *version19.toTypedArray(), "CREATE TABLE download_rule (existing TEXT)")
        val before = version15Rows(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { db ->
            assertEquals(19, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM sqlite_schema WHERE name = 'device_setting'"))
        }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private val version20 = version19.dropLast(1) + listOf(
        """
        CREATE TABLE device_setting (
            key TEXT NOT NULL PRIMARY KEY CHECK (key <> '' AND instr(key, char(0)) = 0),
            value TEXT NOT NULL CHECK (instr(value, char(0)) = 0)
        ) STRICT
        """,
        """
        CREATE TABLE download_rule (
            edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id),
            only_unmetered INTEGER NOT NULL CHECK (only_unmetered IN (0, 1))
        ) STRICT
        """,
        "INSERT INTO device_setting VALUES ('unmetered_only', 'false'), ('downloads_paused', 'true'), ('retired', 'x')",
        "INSERT INTO download_rule SELECT edition_id, 1 FROM chapter WHERE id = 'c-download'",
        "PRAGMA user_version = 20",
    )

    private fun rowsBesideRules(path: String) = version15Rows(path).filterNot { it.startsWith("download_rule|") }

    @Test
    fun version20KeepsSettingsAndRulesAndStartsWithoutRefreshRuns() = libraryTest { path ->
        rawExecute(path, *version20.toTypedArray())
        val before = rowsBesideRules(path)
        val edition = withRawConnection(path) { db ->
            assertEquals(3, db.long("SELECT count(*) FROM device_setting"))
            db.texts("SELECT edition_id FROM download_rule").single()
        }

        withLibrary(path) { db ->
            assertEquals(false, db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertEquals(true, db.read { it.settings[DeviceSetting.DownloadsPaused] })
            assertEquals(true, db.read { it.settings.onlyUnmetered(EditionId(edition)) })
            assertEquals(NewChapterRule.Off, db.read { it.settings.newChapters(EditionId(edition)) })
            assertEquals(RefreshInterval.Off, db.read { it.settings[DeviceSetting.RefreshSchedule] })
            assertEquals(null, db.read { it.refresh.unfinishedRun() })
            assertEquals(emptySet(), db.read { it.refresh.exclusions() })
        }

        assertEquals(before, rowsBesideRules(path))
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(listOf("$edition|1|off"), db.rows("SELECT * FROM download_rule"))
            for (table in listOf("refresh_run", "refresh_result", "refresh_exclusion", "refresh_hidden_category")) {
                assertEquals(0, db.long("SELECT count(*) FROM $table"), table)
            }
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("UPDATE download_rule SET new_chapters = 'queue'")
            db.execSQL("INSERT INTO refresh_run (trigger, started_at) VALUES ('scheduled', 1)")
            db.execSQL("INSERT INTO refresh_result VALUES (1, '$edition', 'refreshed', 2)")
            db.execSQL("INSERT INTO refresh_exclusion VALUES ('$edition')")
        }
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion20LeavesTheFileUntouched() = libraryTest { path ->
        rawExecute(path, *version20.toTypedArray(), "CREATE TABLE refresh_hidden_category (existing TEXT)")
        val before = version15Rows(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { db ->
            assertEquals(20, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM sqlite_schema WHERE name = 'refresh_run'"))
            assertEquals(listOf("edition_id", "only_unmetered"), db.texts("SELECT name FROM pragma_table_info('download_rule')"))
        }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private val version21 = version20.dropLast(1) + listOf(
        """
        CREATE TABLE refresh_run (
            id INTEGER NOT NULL PRIMARY KEY CHECK (id >= 1),
            trigger TEXT NOT NULL CHECK (trigger IN ('scheduled', 'manual')),
            started_at INTEGER NOT NULL,
            finished_at INTEGER CHECK (finished_at >= started_at),
            notified INTEGER NOT NULL DEFAULT 0 CHECK (notified IN (0, 1)),
            CHECK (notified = 0 OR finished_at IS NOT NULL)
        ) STRICT
        """,
        "CREATE UNIQUE INDEX refresh_run_unfinished ON refresh_run (notified) WHERE finished_at IS NULL",
        """
        CREATE TABLE refresh_result (
            run_id INTEGER NOT NULL REFERENCES refresh_run (id),
            edition_id TEXT NOT NULL REFERENCES edition (id),
            outcome TEXT NOT NULL CHECK (outcome IN ('refreshed', 'sign_in_needed', 'site_not_approved', 'source_unavailable',
                'source_turned_off', 'runtime_unsupported', 'source_failed', 'listing_refused', 'skipped')),
            new_chapters INTEGER NOT NULL CHECK (new_chapters >= 0),
            CHECK (outcome = 'refreshed' OR new_chapters = 0),
            PRIMARY KEY (run_id, edition_id)
        ) STRICT
        """,
        "CREATE INDEX refresh_result_edition ON refresh_result (edition_id)",
        "CREATE TABLE refresh_exclusion (edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id)) STRICT",
        "CREATE TABLE refresh_hidden_category (category_id TEXT NOT NULL PRIMARY KEY REFERENCES category (id)) STRICT",
        "ALTER TABLE download_rule ADD COLUMN new_chapters TEXT NOT NULL DEFAULT 'off' CHECK (new_chapters IN ('off', 'queue'))",
        // Beside the copy with a page from version 18: one with none, and one being deleted that still has a page.
        """
        INSERT INTO offline_copy SELECT '2f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', chapter_id, id, 'partial', 0, 9 FROM manifest_revision
        WHERE id NOT IN (SELECT manifest_revision_id FROM offline_copy) ORDER BY rowid LIMIT 1
        """,
        """
        INSERT INTO offline_copy SELECT '3f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0', chapter_id, id, 'releasing', 0, 9 FROM manifest_revision
        WHERE id NOT IN (SELECT manifest_revision_id FROM offline_copy) AND id IN (SELECT manifest_revision_id FROM page) ORDER BY rowid LIMIT 1
        """,
        """
        INSERT INTO offline_page SELECT c.id, c.manifest_revision_id, p.id, 3, 9 FROM offline_copy c
        JOIN page p ON p.manifest_revision_id = c.manifest_revision_id WHERE c.id = '3f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0' ORDER BY p.ordinal LIMIT 1
        """,
        "PRAGMA user_version = 21",
    )

    @Test
    fun version21GivesCopiesWithPagesAnUnknownAccount() = libraryTest { path ->
        rawExecute(path, *version21.toTypedArray())
        val before = version15Rows(path)
        withRawConnection(path) { db ->
            assertEquals(3, db.long("SELECT count(*) FROM offline_copy"))
            assertEquals(2, db.long("SELECT count(DISTINCT copy_id) FROM offline_page"))
        }

        withLibrary(path) { db ->
            val copies = db.read { reader -> reader.offline.all().associate { it.copy.id.value.take(1) to it.copy.accountToken } }
            assertEquals(mapOf("0" to AccountToken.Unknown, "2" to null, "3" to null), copies)
        }

        assertEquals(before, version15Rows(path))
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(
                listOf("0f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0|unknown", "2f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0|NULL", "3f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0|NULL"),
                db.rows("SELECT id, account_token FROM offline_copy ORDER BY id"),
            )
            db.execSQL("UPDATE offline_copy SET account_token = '${"0a".repeat(16)}' WHERE id LIKE '0%'")
        }
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion21LeavesTheFileUntouched() = libraryTest { path ->
        rawExecute(path, *version21.toTypedArray(), "CREATE TRIGGER refuse_tokens BEFORE UPDATE ON offline_copy BEGIN SELECT RAISE(ABORT, 'refused'); END")
        val before = version15Rows(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { db ->
            assertEquals(21, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM pragma_table_info('offline_copy') WHERE name = 'account_token'"))
        }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    private val version22 = version21.dropLast(1) + listOf(
        """
        ALTER TABLE offline_copy ADD COLUMN account_token TEXT CHECK (account_token IN ('legacy', 'unknown', 'none')
            OR (length(CAST(account_token AS BLOB)) = 32 AND instr(account_token, char(0)) = 0 AND account_token NOT GLOB '*[^0-9a-f]*'))
        """,
        """
        UPDATE offline_copy SET account_token = 'unknown'
        WHERE state <> 'releasing' AND EXISTS (SELECT 1 FROM offline_page p WHERE p.copy_id = offline_copy.id)
        """,
        "INSERT INTO chapter_completion VALUES ('c41', 1, 'r41')",
        "PRAGMA user_version = 22",
    )

    @Test
    fun version22KeepsDownloadsWithoutInventingEligibility() = libraryTest { path ->
        rawExecute(path, *version22.toTypedArray())
        val before = version15Rows(path)
        val accounts = withRawConnection(path) { it.rows("SELECT id, account_token FROM offline_copy ORDER BY id") }
        withLibrary(path) {}
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(3, db.long("SELECT count(*) FROM offline_copy WHERE eligible_since IS NULL"))
            assertEquals(4, db.long("SELECT count(*) FROM chapter_completion WHERE rereading = 0"))
            assertEquals(accounts, db.rows("SELECT id, account_token FROM offline_copy ORDER BY id"))
        }
        assertEquals(before, version15Rows(path))
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion22RollsBackEligibility() = libraryTest { path ->
        rawExecute(path, *version22.toTypedArray(), "INSERT INTO chapter_bookmark VALUES ('missing-chapter')")
        val before = version15Rows(path)
        val schema = schemaOf(path)
        assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path, PackageFormat.Apk) }
        withRawConnection(path) { assertEquals(22, it.long("PRAGMA user_version")) }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
    }

    internal val version23 = version22.dropLast(1) + listOf(
        "ALTER TABLE offline_copy ADD COLUMN eligible_since INTEGER",
        "ALTER TABLE chapter_completion ADD COLUMN rereading INTEGER NOT NULL DEFAULT 0 CHECK (rereading IN (0, 1))",
        "UPDATE offline_copy SET eligible_since = 77 WHERE id LIKE '0%'",
        "UPDATE chapter_completion SET rereading = 1 WHERE chapter_id = 'c41' AND generation = 1",
        "INSERT INTO device_setting VALUES ('download_retention', 'last:2')",
        "PRAGMA user_version = 23",
    )

    /** Every row of every table, with every column. */
    private fun everyRow(path: String) = withRawConnection(path) { connection ->
        connection.texts("SELECT name FROM sqlite_schema WHERE type = 'table' ORDER BY name").flatMap { table ->
            connection.rows("SELECT rowid, * FROM $table ORDER BY rowid").map { "$table|$it" }
        }
    }

    @Test
    fun version23KeepsProgressDownloadsAndRetentionAndStartsWithoutReadingLayouts() = libraryTest { path ->
        rawExecute(path, *version23.toTypedArray())
        val before = everyRow(path)
        withRawConnection(path) { db ->
            assertEquals(listOf(true, true, true, true), listOf("reading_progress", "chapter_completion", "offline_copy", "offline_page").map { db.long("SELECT count(*) FROM $it") > 0 })
            assertEquals(1, db.long("SELECT count(*) FROM offline_copy WHERE eligible_since IS NOT NULL"))
        }

        withLibrary(path) {}

        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM edition_reading_layout"))
            assertEquals(listOf("download_retention|last:2"), db.rows("SELECT key, value FROM device_setting WHERE key = 'download_retention'"))
            assertEquals(emptyList(), db.texts("SELECT \"table\" FROM pragma_foreign_key_check"))
        }
        assertEquals(before, everyRow(path))
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        for (table in listOf("edition_reading_layout", "offline_copy", "chapter_completion", "device_setting")) {
            assertEquals(statementOf(fresh, table), statementOf(path, table), table)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    /** Every statement in the file's schema, so that a failed upgrade can be shown to leave none behind. */
    private fun everyStatement(path: String) = withRawConnection(path) { it.rows("SELECT type, name, sql FROM sqlite_schema ORDER BY type, name") }

    @Test
    fun brokenReferencesAfterTheVersion23StepRollItBack() = libraryTest { path ->
        // Foreign keys are off on a raw connection, so the orphan is stored and only the final check finds it.
        rawExecute(path, *version23.toTypedArray(), "INSERT INTO chapter_bookmark VALUES ('missing-chapter')")
        val before = everyRow(path)
        val statements = everyStatement(path)
        val problems = integrityProblems(path)
        assertEquals(1, problems.size)

        val failure = assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals("The library has 1 broken reference.", failure.message)
        withRawConnection(path) { db ->
            assertEquals(23, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM sqlite_schema WHERE name = 'edition_reading_layout'"))
        }
        assertEquals(statements, everyStatement(path))
        assertEquals(before, everyRow(path))
        assertEquals(problems, integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion23LeavesTheFileUntouched() = libraryTest { path ->
        // An index named as the table the upgrade creates, so the upgrade fails.
        rawExecute(path, *version23.toTypedArray(), "CREATE INDEX edition_reading_layout ON edition (series_id)")
        val before = everyRow(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { db ->
            assertEquals(23, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM sqlite_schema WHERE type = 'table' AND name = 'edition_reading_layout'"))
        }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, everyRow(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun version16KeepsRecoveredOriginsDisconnected() = libraryTest { path ->
        rawExecute(path, *version16.toTypedArray())
        val before = version15Rows(path)
        withLibrary(path) { db ->
            assertEquals(null, db.read { it.remote.remoteEdition(EditionId("restored")) })
        }
        assertEquals(before, version15Rows(path))
        withRawConnection(path) { db ->
            assertEquals(24, db.long("PRAGMA user_version"))
            assertEquals(0, db.long("SELECT count(*) FROM reconnected_edition"))
        }
        val fresh = "$path-fresh"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion16LeavesOriginsUntouched() = libraryTest { path ->
        rawExecute(path, *version16.toTypedArray(), "CREATE INDEX reconnected_origin ON edition (series_id)")
        val before = version15Rows(path)
        val schema = schemaOf(path)
        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }
        withRawConnection(path) { assertEquals(16, it.long("PRAGMA user_version")) }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    /** Every row, using the columns that existed before the download account and retention upgrades. */
    private fun version15Rows(path: String) = withRawConnection(path) { connection ->
        connection.texts("SELECT name FROM sqlite_schema WHERE type = 'table' ORDER BY name").flatMap { table ->
            val columns = when (table) {
                "offline_copy" -> "id, chapter_id, manifest_revision_id, state, kept, created_at"
                "chapter_completion" -> "chapter_id, generation, manifest_revision_id"
                else -> "*"
            }
            connection.rows("SELECT rowid, $columns FROM $table ORDER BY rowid").map { "$table|$it" }
        }
    }

    @Test
    fun version15KeepsEveryRowAndStartsWithoutRecoveredSourcesOrReceipts() = libraryTest { path ->
        rawExecute(path, *version15.toTypedArray())
        val before = version15Rows(path)

        withLibrary(path) {}

        assertEquals(before, version15Rows(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM recovery_receipt"))
        }
        val fresh = path.removeSuffix("library.db") + "fresh.db"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeFromVersion15RollsBackAllDisconnectedTables() = libraryTest { path ->
        rawExecute(path, *version15.toTypedArray(), "CREATE TABLE recovery_receipt (existing TEXT)")
        val before = version15Rows(path)
        val schema = schemaOf(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        withRawConnection(path) { assertEquals(15, it.long("PRAGMA user_version")) }
        assertEquals(schema, schemaOf(path))
        assertEquals(before, version15Rows(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    /** The statement that made [name] without its line breaks, so that its checks are compared too. */
    private fun statementOf(path: String, name: String) =
        withRawConnection(path) { it.texts("SELECT sql FROM sqlite_schema WHERE name = '$name'").single() }.trim().replace(Regex("\\s+"), " ")

    @Test
    fun version14KeepsEveryRowAndOrdersItsReceiptsAsTheyWereStored() = libraryTest { path ->
        rawExecute(path, *(version14 + version14Rows).toTypedArray())
        val before = version14Columns(path)

        withLibrary(path) {}

        assertEquals(before, version14Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(listOf("1|attempt", "2|c", "3|a", "4|b"), connection.rows("SELECT sequence, attempt_id FROM import_commit ORDER BY sequence"))
            assertEquals(List(4) { "fresh|NULL|NULL" }, connection.rows("SELECT mode, merge_version, decision_sha256 FROM import_receipt"))
        }
        val fresh = path.removeSuffix("library.db") + "fresh.db"
        withLibrary(fresh) {}
        assertEquals(schemaOf(fresh), schemaOf(path))
        for (table in listOf("import_receipt", "import_commit", "import_receipt_count", "imported_source", "imported_saved_search", "imported_saved_search_source")) {
            assertEquals(statementOf(fresh, table), statementOf(path, table))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun version14GrantsOnlyNamesThatAVisibleTitleSupports() = libraryTest { path ->
        rawExecute(path, *(version14 + version14Rows).toTypedArray())
        withLibrary(path) {}
        withRawConnection(path) { connection ->
            assertEquals(
                listOf("other|71|Elsewhere|Elsewhere", "other|73|NULL|NULL", "profile|0|NULL|NULL", "profile|70|Visible|Visible", "profile|71|Hidden|NULL", "profile|72|Removed|NULL",
                    "profile|73|Searched|NULL", "profile|74|NULL|NULL", "profile|75|Both|Both", "profile|76|Nonmember|Nonmember"),
                connection.rows("SELECT collection_id, source_key, label, shown_label FROM imported_source ORDER BY collection_id, source_key"),
            )
        }
        withLibrary(path) { db ->
            val names = db.read { it.display.members() }.filter { it.title in setOf("v", "h", "r", "b1", "x") }.associate { it.title to it.origin }
            assertEquals(
                mapOf(
                    "v" to ImportedOrigin("70", "Visible"), "h" to ImportedOrigin("71", null), "r" to ImportedOrigin("72", null),
                    "b1" to ImportedOrigin("75", "Both"), "x" to ImportedOrigin("71", "Elsewhere"),
                ),
                names,
            )
        }
    }

    @Test
    fun failedUpgradeLeavesTheVersion14FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version14 + version14Rows).toTypedArray())
        // The name of the last thing the upgrade adds, so everything before it was done already.
        rawExecute(path, "CREATE TABLE imported_saved_search_source (other TEXT) STRICT")
        val before = version14Columns(path)
        val tables = listOf("import_receipt", "import_receipt_count", "imported_source")
        val statements = tables.map { statementOf(path, it) }

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version14Columns(path))
        assertEquals(statements, tables.map { statementOf(path, it) })
        withRawConnection(path) { connection ->
            assertEquals(14, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM sqlite_schema WHERE name LIKE 'import_commit%' OR name LIKE '%_15'"))
        }
    }

    @Test
    fun version12LibraryIsUpgradedKeepingEveryRowWithoutInventingImports() = libraryTest { path ->
        rawExecute(path, *(version12 + version12Rows).toTypedArray())
        val before = version12Columns(path)

        withLibrary(path) {}

        assertEquals(before, version12Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(24, connection.long("PRAGMA user_version"))
            for (table in listOf("import_collection", "imported_edition", "imported_chapter", "imported_category", "import_receipt")) {
                assertEquals(0, connection.long("SELECT count(*) FROM $table"), table)
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun failedUpgradeLeavesTheVersion12FileUnchanged() = libraryTest { path ->
        rawExecute(path, *(version12 + version12Rows).toTypedArray())
        rawExecute(path, "CREATE TABLE import_receipt_count (other TEXT) STRICT")
        val before = version12Columns(path)

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals(before, version12Columns(path))
        withRawConnection(path) { connection ->
            assertEquals(12, connection.long("PRAGMA user_version"))
            assertEquals(0, connection.long("SELECT count(*) FROM sqlite_schema WHERE name IN ('import_collection', 'imported_chapter_read_at')"))
        }
    }

    @Test
    fun importingUnchangedPagesAfterTheUpgradeRecordsTheirOrientationWithoutANewRevision() = libraryTest { path ->
        rawExecute(path, *(version6 + version6Rows).toTypedArray())
        fun chapter41(orientation: PageOrientation?) = LocalEditionImport(
            "Standard series",
            "Standard",
            "local/Standard",
            listOf(
                LocalChapterImport(
                    fileReference = "local/Standard/Ch. 41.cbz",
                    number = "41",
                    translation = null,
                    pages = listOf(LocalPageImport("1.png", 0, "1".repeat(64), size = PageSize(800, 1200, 100), orientation = orientation)),
                    grantReference = "grant:1",
                    displayName = "Ch. 41.cbz",
                    kind = ChapterKind.Archive,
                ),
            ),
        )

        withLibrary(path) { db ->
            val first = db.write { it.importEdition(chapter41(PageOrientation.Rotate90)) }.chapters.single()
            val second = db.write { it.importEdition(chapter41(PageOrientation.Normal)) }.chapters.single()

            assertEquals(ChapterImportResult(ChapterId("c41"), ManifestRevisionId("r41"), ChapterImportOutcome.Unchanged), first)
            assertEquals(first, second)
            val page = db.read { it.manifestRevisions(ChapterId("c41")) }.single().pages.single()
            assertEquals(PageId("p41"), page.id)
            assertEquals(PageOrientation.Rotate90, page.orientation)
            assertEquals(PageSize(800, 1200, 100), page.size)
        }
        withRawConnection(path) { connection ->
            assertEquals(1, connection.long("SELECT count(*) FROM page WHERE orientation IS NOT NULL"))
            assertEquals(5, connection.long("SELECT count(*) FROM page"))
        }
    }

    @Test
    fun pagedPositionsAreKeptWithTheirModeAndDirection() = libraryTest { path ->
        rawExecute(path, *(version6 + version6Rows).toTypedArray())
        val modes = listOf(
            ReadingMode.SinglePage to ReadingDirection.RightToLeft,
            ReadingMode.TwoPages to ReadingDirection.LeftToRight,
            ReadingMode.TwoPages to ReadingDirection.TopToBottom,
        )

        for ((mode, direction) in modes) {
            val position = ReadingPosition(PageAnchor(PageId("p42a2"), 0.0), mode, direction)
            withLibrary(path) { db -> db.write { it.saveReadingPosition(ReadingPositionUpdate(ChapterId("c42a"), 0, ManifestRevisionId("r42a"), position)) } }

            assertEquals(position, withLibrary(path) { db -> db.read { it.readingProgress(ChapterId("c42a")).position } })
        }
    }

    @Test
    fun version1LibraryIsUpgradedKeepingEveryRowAndIdentity() = libraryTest { path ->
        createVersion1(path)

        withLibrary(path) { db -> assertEquals(expectedAfterUpgrade, db.contents()) }

        withRawConnection(path) { connection -> assertEquals(24, connection.long("PRAGMA user_version")) }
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

        assertFailsWith<SQLiteException> { LibraryDatabase.open(path, PackageFormat.Apk) }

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
