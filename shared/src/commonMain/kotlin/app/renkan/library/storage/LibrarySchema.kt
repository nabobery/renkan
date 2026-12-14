package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal object LibrarySchema {

    const val VERSION = 1

    /** Marks the file as a Renkan library: "RNKN" in ASCII. */
    private const val APPLICATION_ID = 0x524E4B4E

    /** Text columns are STRICT so SQLite never converts IDs such as `007` into numbers. */
    private val tables = listOf(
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

    /** Enforces foreign keys, then creates the schema in an empty file or checks an existing one. */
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
                version < VERSION ->
                    throw UnsupportedLibraryDatabaseException("The library has unknown schema version $version.")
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
        tables.forEach { connection.execSQL(it.trimIndent()) }
        connection.execSQL("PRAGMA application_id = $APPLICATION_ID")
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
