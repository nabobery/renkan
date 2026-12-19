package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Keeps the names and files of titles that came from a backup apart from the ordinary paths. */
class ImportedGuardsTest {

    /** A title from a backup with one chapter, as a restore stores it, optionally hidden or removed. */
    private fun keepAway(path: String, key: String, title: String, added: Boolean = true, hidden: Boolean = false, removed: Boolean = false) {
        val statements = mutableListOf(
            "INSERT INTO import_collection (id, format) VALUES ('c', 'android') ON CONFLICT DO NOTHING",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7') ON CONFLICT DO NOTHING",
            "INSERT INTO series (id, title) VALUES ('s-$key', '$title')",
            "INSERT INTO edition (id, series_id) VALUES ('e-$key', 's-$key')",
            "INSERT INTO chapter (id, edition_id, number) VALUES ('ch-$key', 'e-$key', '1')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e-$key', 'c', '7', '/$key', ${if (added) 1 else 0})",
        )
        if (hidden) {
            statements += "INSERT INTO category (id, name, hidden) VALUES ('cat-private', 'Private', 1) ON CONFLICT DO NOTHING"
            statements += "INSERT INTO edition_category (edition_id, category_id) VALUES ('e-$key', 'cat-private')"
        }
        rawExecute(path, *statements.toTypedArray())
        if (removed) rawExecute(path, "UPDATE edition SET removed_at = 1700000000000 WHERE id = 'e-$key'")
    }

    /** Every row these guards could write, to show that a refused write stored nothing. */
    private fun snapshot(path: String): List<String> = withRawConnection(path) { connection ->
        listOf(
            "import_collection", "imported_source", "imported_edition", "category", "edition_category", "series", "edition", "chapter",
            "manifest_revision", "page", "local_file_binding",
        ).flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table $it" } }
    }

    @Test
    fun aHiddenTitleFromABackupIsNotCountedUnderItsName() = libraryTest { path ->
        withLibrary(path) {}
        keepAway(path, "hidden", "Kept title", hidden = true)
        keepAway(path, "visible", "Kept title")
        rawExecute(
            path,
            "INSERT INTO series (id, title) VALUES ('s-ordinary', 'Kept title')",
            "INSERT INTO edition (id, series_id) VALUES ('e-ordinary', 's-ordinary')",
            "INSERT INTO category (id, name, hidden) VALUES ('cat-ordinary', 'Hidden', 1)",
            "INSERT INTO edition_category (edition_id, category_id) VALUES ('e-ordinary', 'cat-ordinary')",
        )

        withLibrary(path) { db ->
            assertEquals(
                listOf(EditionId("e-visible"), EditionId("e-ordinary")),
                db.read { it.remote.editionsTitled("  kept TITLE ") },
            )
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesATitleFromABackupWhoseFileIsItsContainer() = libraryTest { path ->
        val kept = withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Kept", "local/Kept")) } }
        rawExecute(
            path,
            "INSERT INTO import_collection (id, format) VALUES ('c', 'android')",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('${kept.editionId.value}', 'c', '7', '/kept', 1)",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { it.importEdition(singleChapterEdition("Kept", "local/Kept")) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesAFileOfATitleFromABackupThatTheImportLeavesOut() = libraryTest { path ->
        val other = withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) } }
        keepAway(path, "kept", "Kept elsewhere")
        rawExecute(
            path,
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('b-skipped', 'local/Other/skipped.cbz', 'ch-kept')",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { writer ->
                    writer.importEdition(
                        singleChapterEdition("Other", "local/Other"),
                        mapOf("local/Other/chapter.cbz" to other.chapters.single().manifestRevisionId),
                        excluded = listOf("local/Other/skipped.cbz"),
                    )
                }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesAContainerBoundToAChapterOfATitleFromABackup() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) } }
        keepAway(path, "kept", "Kept elsewhere")
        rawExecute(
            path,
            "UPDATE local_file_binding SET edition_id = NULL, chapter_id = 'ch-kept' WHERE access_reference = 'local/Other'",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesAChapterBoundToATitleFromABackupAsItsContainer() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) } }
        keepAway(path, "kept", "Kept elsewhere")
        rawExecute(
            path,
            "UPDATE local_file_binding SET edition_id = 'e-kept', chapter_id = NULL WHERE access_reference = 'local/Other/chapter.cbz'",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesAChapterOfAPageLessTitleFromABackupWhileComparing() = libraryTest { path ->
        withLibrary(path) {}
        // A title from a backup has chapters without pages, so it has no revision to compare.
        keepAway(path, "kept", "Kept elsewhere")
        rawExecute(
            path,
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('b-paging', 'local/Paging/chapter.cbz', 'ch-kept')",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { writer ->
                    writer.importEdition(singleChapterEdition("Paging", "local/Paging"), mapOf("local/Paging/chapter.cbz" to null))
                }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aCaughtRefusalOfATitleFromABackupStillCommitsNothing() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) } }
        keepAway(path, "kept", "Kept elsewhere")
        rawExecute(
            path,
            "UPDATE local_file_binding SET edition_id = NULL, chapter_id = 'ch-kept' WHERE access_reference = 'local/Other'",
        )
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { writer ->
                    try {
                        writer.importEdition(singleChapterEdition("Other", "local/Other"))
                    } catch (_: ImportedFilesConflictException) {
                        // Caught here, but the write must store nothing.
                    }
                    runCatching { writer.createCategory("Inserted") }
                }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesATitleFromABackupWhoseChapterFileIsBound() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) } }
        keepAway(path, "kept", "Kept elsewhere")
        rawExecute(path, "UPDATE local_file_binding SET chapter_id = 'ch-kept' WHERE access_reference = 'local/Other/chapter.cbz'")
        val before = snapshot(path)

        withLibrary(path) { db ->
            assertFailsWith<ImportedFilesConflictException> {
                db.write { it.importEdition(singleChapterEdition("Other", "local/Other")) }
            }
        }

        assertEquals(before, snapshot(path))
        assertEquals(emptyList(), integrityProblems(path))
    }
}
