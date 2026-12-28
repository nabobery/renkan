package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlin.test.Test
import kotlin.test.assertEquals

class BackupInventoryTest {
    private val deviceOnly = mapOf(
        "reconnected_edition" to "edition_id origin",
        "chapter_completion" to "rereading",
        "offline_copy" to "id chapter_id manifest_revision_id state kept created_at account_token eligible_since",
        "offline_page" to "copy_id manifest_revision_id page_id byte_count stored_at",
        "download_request" to "id chapter_id manifest_revision_id position sequence state reason attempts next_attempt_at origin requested_at",
        "device_setting" to "key value",
        "download_rule" to "edition_id only_unmetered new_chapters",
        "edition_reading_layout" to "edition_id mode direction",
        "refresh_run" to "id trigger started_at finished_at notified",
        "refresh_result" to "run_id edition_id outcome new_chapters",
        "refresh_exclusion" to "edition_id",
        "refresh_hidden_category" to "category_id",
        "recovery_receipt" to "attempt_id content_sha256 applied_at",
        "local_file_binding" to "id access_reference edition_id chapter_id file_modified_at grant_reference display_name kind",
        "source_repository" to "id address enabled request snapshot name badge_label signing_key website discord icon_url separate_list_url refreshed_at failure failed_at",
        "repository_approved_origin" to "repository_id origin",
        "catalog_package" to "repository_id position package_name name apk_url icon_url jar_url extension_library version_code version_name content_warning",
        "catalog_source" to "repository_id source_id package_position position name language home_url message",
        "catalog_source_mirror" to "repository_id source_id position url",
        "catalog_choice" to "kind value",
        "extension_version" to "package_name role repository_id signer version_code digest",
        "extension_probe" to "package_name repository_id signer version_code digest",
        "source_instance" to "id package_name source_id server profile_id repository_id repository_address signer name language profile_name enabled connection connected_repository_id extension runtime",
        "source_origin" to "source_instance_id origin",
        "series" to "source_id source_series_key",
        "remote_edition" to "source_instance_id series_key edition_key request",
        "remote_chapter" to "chapter_key",
        "saved_search" to "source_instance_id",
        "imported_source" to "source_key",
        "imported_edition" to "source_key series_key",
        "imported_chapter" to "chapter_key",
        "imported_saved_search" to "source_key",
    )

    private fun SQLiteConnection.columns() = texts(
        """
        SELECT t.name || '.' || c.name FROM pragma_table_list t, pragma_table_xinfo(t.name) c
        WHERE t.schema = 'main' AND t.type = 'table' AND t.name NOT GLOB 'sqlite_*'
        """,
    ).toSet()

    @Test
    fun everyColumnIsAccountedForAndNewColumnsNeedADecision() = libraryTest { path ->
        withLibrary(path) {}
        val local = deviceOnly.flatMap { (table, names) -> names.split(" ").map { "$table.$it" } }
        val portable = BackupTable.entries.flatMap { table ->
            table.columns.filterNot { it.derived }.map { "${table.table}.${it.name}" }
        }
        val recovered = listOf("disconnected_series.series_id", "disconnected_series.origin") + BackupTable.entries.flatMap { table ->
            val name = table.disconnectedTable ?: return@flatMap emptyList()
            table.columns.map { "$name.${it.name}" }
        }
        val classified = (local + portable + recovered).toSet()
        assertEquals(local.size + portable.size + recovered.size, classified.size)
        withRawConnection(path) { db ->
            assertEquals(emptySet(), classified - db.columns())
            assertEquals(emptySet(), db.columns() - classified)
            db.execSQL("ALTER TABLE chapter ADD COLUMN reading_fact TEXT")
            assertEquals(setOf("chapter.reading_fact"), db.columns() - classified)
        }
    }
}
