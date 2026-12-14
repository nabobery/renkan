package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal object LibrarySchema {

    const val VERSION = 7

    /** Marks the file as a Renkan library: "RNKN" in ASCII. */
    private const val APPLICATION_ID = 0x524E4B4E

    /**
     * The tables of version 1. A new file gets these and then every migration, so new and upgraded
     * libraries share one schema. Text columns are STRICT so SQLite never converts IDs such as `007`
     * into numbers.
     */
    private val version1 = listOf(
        """
        CREATE TABLE series (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL CHECK (title <> ''),
            source_id TEXT,
            source_series_key TEXT,
            CHECK ((source_id IS NULL) = (source_series_key IS NULL)),
            UNIQUE (source_id, source_series_key)
        ) STRICT
        """,
        """
        CREATE TABLE edition (
            id TEXT NOT NULL PRIMARY KEY,
            series_id TEXT NOT NULL REFERENCES series (id),
            name TEXT
        ) STRICT
        """,
        "CREATE INDEX edition_series ON edition (series_id)",
        """
        CREATE TABLE chapter (
            id TEXT NOT NULL PRIMARY KEY,
            edition_id TEXT NOT NULL REFERENCES edition (id),
            number TEXT,
            translation TEXT
        ) STRICT
        """,
        "CREATE INDEX chapter_edition ON chapter (edition_id)",
        """
        CREATE TABLE manifest_revision (
            id TEXT NOT NULL PRIMARY KEY,
            chapter_id TEXT NOT NULL REFERENCES chapter (id),
            revision INTEGER NOT NULL CHECK (revision >= 1),
            UNIQUE (chapter_id, revision)
        ) STRICT
        """,
        """
        CREATE TABLE page (
            id TEXT NOT NULL PRIMARY KEY,
            manifest_revision_id TEXT NOT NULL REFERENCES manifest_revision (id),
            ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
            entry_name TEXT NOT NULL CHECK (entry_name <> ''),
            UNIQUE (manifest_revision_id, ordinal)
        ) STRICT
        """,
        // Access to files on this device. Never an identity, and never shared with other devices.
        """
        CREATE TABLE local_file_binding (
            id TEXT NOT NULL PRIMARY KEY,
            access_reference TEXT NOT NULL UNIQUE CHECK (access_reference <> ''),
            edition_id TEXT REFERENCES edition (id),
            chapter_id TEXT REFERENCES chapter (id),
            CHECK ((edition_id IS NULL) <> (chapter_id IS NULL))
        ) STRICT
        """,
        "CREATE INDEX local_file_binding_edition ON local_file_binding (edition_id)",
        "CREATE INDEX local_file_binding_chapter ON local_file_binding (chapter_id)",
    )

    /**
     * Statements that upgrade version `n + 1` to `n + 2` at index `n`. Columns added to existing tables
     * are nullable, because earlier versions did not record them.
     */
    private val migrations = listOf(
        // Original entry positions, content digests and failures of pages, publication dates of
        // revisions, and modification times of chapter files.
        listOf(
            """
            ALTER TABLE manifest_revision ADD COLUMN publication_date TEXT
                CHECK (publication_date GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]')
            """,
            "ALTER TABLE page ADD COLUMN source_ordinal INTEGER CHECK (source_ordinal >= 0)",
            """
            ALTER TABLE page ADD COLUMN content_sha256 TEXT
                CHECK (length(content_sha256) = 64 AND content_sha256 NOT GLOB '*[^0-9a-f]*')
            """,
            "ALTER TABLE page ADD COLUMN failure TEXT CHECK (failure <> '')",
            "CREATE UNIQUE INDEX page_source_ordinal ON page (manifest_revision_id, source_ordinal)",
            "ALTER TABLE local_file_binding ADD COLUMN file_modified_at INTEGER",
        ),
        // How this device reaches each bound file: the persisted permission that opens it, the
        // name to show, and whether a chapter is an archive or a folder.
        listOf(
            "ALTER TABLE local_file_binding ADD COLUMN grant_reference TEXT CHECK (grant_reference <> '')",
            "ALTER TABLE local_file_binding ADD COLUMN display_name TEXT CHECK (display_name <> '')",
            "ALTER TABLE local_file_binding ADD COLUMN kind TEXT CHECK (kind IN ('archive', 'folder'))",
            "CREATE INDEX local_file_binding_grant ON local_file_binding (grant_reference)",
        ),
        // Image sizes of pages, and where reading each chapter stopped. Progress refers to pages of
        // one manifest revision. The generation stays when a later reset clears the rest.
        listOf(
            "ALTER TABLE page ADD COLUMN width INTEGER CHECK (width > 0)",
            "ALTER TABLE page ADD COLUMN height INTEGER CHECK (height > 0)",
            "ALTER TABLE page ADD COLUMN byte_count INTEGER CHECK (byte_count > 0)",
            """
            CREATE TABLE reading_progress (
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
            ) STRICT
            """,
            "CREATE INDEX reading_progress_page ON reading_progress (page_id)",
            "CREATE INDEX reading_progress_furthest_page ON reading_progress (furthest_page_id)",
            "CREATE INDEX reading_progress_revision ON reading_progress (manifest_revision_id)",
        ),
        // Chapters read to their end: at most one row per chapter and reading generation, naming the
        // revision that was read. Starting a chapter over begins a generation without one and keeps
        // the rows of earlier generations.
        listOf(
            """
            CREATE TABLE chapter_completion (
                chapter_id TEXT NOT NULL REFERENCES chapter (id),
                generation INTEGER NOT NULL CHECK (generation >= 0),
                manifest_revision_id TEXT NOT NULL REFERENCES manifest_revision (id),
                PRIMARY KEY (chapter_id, generation)
            ) STRICT
            """,
            "CREATE INDEX chapter_completion_revision ON chapter_completion (manifest_revision_id)",
        ),
        // How the person organizes the library: favorite editions, named categories of editions,
        // bookmarked chapters, the last time each chapter was read, and editions removed from the
        // library, which keep every other row so they can be restored.
        listOf(
            "ALTER TABLE edition ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0 CHECK (favorite IN (0, 1))",
            "ALTER TABLE edition ADD COLUMN removed_at INTEGER",
            """
            CREATE TABLE category (
                id TEXT NOT NULL PRIMARY KEY,
                name TEXT NOT NULL COLLATE NOCASE UNIQUE CHECK (name <> '' AND name = trim(name)),
                hidden INTEGER NOT NULL DEFAULT 0 CHECK (hidden IN (0, 1))
            ) STRICT
            """,
            """
            CREATE TABLE edition_category (
                edition_id TEXT NOT NULL REFERENCES edition (id),
                category_id TEXT NOT NULL REFERENCES category (id),
                PRIMARY KEY (edition_id, category_id)
            ) STRICT
            """,
            "CREATE INDEX edition_category_category ON edition_category (category_id)",
            "CREATE TABLE chapter_bookmark (chapter_id TEXT NOT NULL PRIMARY KEY REFERENCES chapter (id)) STRICT",
            """
            CREATE TABLE reading_history (
                chapter_id TEXT NOT NULL PRIMARY KEY REFERENCES chapter (id),
                read_at INTEGER NOT NULL
            ) STRICT
            """,
            "CREATE INDEX reading_history_read_at ON reading_history (read_at)",
        ),
        // How each page image is turned for display, kept apart from its stored size. Pages recorded
        // before this version have none until their files are read again. This version also stores
        // paged reading modes and directions, which earlier versions cannot read.
        listOf(
            "ALTER TABLE page ADD COLUMN orientation INTEGER CHECK (orientation BETWEEN 1 AND 8)",
        ),
    )

    /**
     * Enforces foreign keys, then creates the schema in an empty file or checks an existing one and
     * upgrades it. Creation and upgrades commit together with the checks or not at all.
     */
    fun prepare(connection: SQLiteConnection) {
        connection.execSQL("PRAGMA foreign_keys = ON")
        if (connection.pragma("foreign_keys") != 1L) {
            throw UnsupportedLibraryDatabaseException("This SQLite build cannot enforce foreign keys.")
        }
        connection.inTransaction("BEGIN IMMEDIATE") {
            val version = connection.pragma("user_version")
            val owner = connection.pragma("application_id")
            when {
                version == 0L && owner == 0L && connection.isEmpty() -> create(connection)
                owner != APPLICATION_ID.toLong() ->
                    throw UnsupportedLibraryDatabaseException("The file is not a Renkan library.")
                version > VERSION ->
                    throw UnsupportedLibraryDatabaseException(
                        "The library uses schema version $version. This build supports version $VERSION.",
                    )
                version < 1 ->
                    throw UnsupportedLibraryDatabaseException("The library has unknown schema version $version.")
                version < VERSION -> migrate(connection, from = version.toInt())
            }
            val brokenReferences = connection.prepare("SELECT count(*) FROM pragma_foreign_key_check").use {
                it.step()
                it.getLong(0)
            }
            if (brokenReferences > 0) {
                val noun = if (brokenReferences == 1L) "reference" else "references"
                throw UnsupportedLibraryDatabaseException("The library has $brokenReferences broken $noun.")
            }
        }
    }

    private fun create(connection: SQLiteConnection) {
        version1.forEach { connection.execSQL(it.trimIndent()) }
        connection.execSQL("PRAGMA application_id = $APPLICATION_ID")
        migrate(connection, from = 1)
    }

    private fun migrate(connection: SQLiteConnection, from: Int) {
        check(migrations.size == VERSION - 1) { "Each schema version needs one migration." }
        migrations.drop(from - 1).flatten().forEach { connection.execSQL(it.trimIndent()) }
        connection.execSQL("PRAGMA user_version = $VERSION")
    }

    private fun SQLiteConnection.pragma(name: String): Long = prepare("PRAGMA $name").use {
        it.step()
        it.getLong(0)
    }

    private fun SQLiteConnection.isEmpty(): Boolean = prepare("SELECT count(*) FROM sqlite_schema").use {
        it.step()
        it.getLong(0) == 0L
    }
}
