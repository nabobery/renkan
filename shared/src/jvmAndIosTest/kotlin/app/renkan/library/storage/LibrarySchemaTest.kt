package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import app.renkan.catalog.PackageFormat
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
            assertEquals(24, connection.long("PRAGMA user_version"))
            assertEquals(renkanApplicationId, connection.long("PRAGMA application_id"))
            assertEquals(
                listOf(
                    "catalog_choice", "catalog_package", "catalog_source", "catalog_source_mirror", "category", "chapter", "chapter_bookmark",
                    "chapter_completion", "device_setting", "disconnected_imported_chapter", "disconnected_imported_edition", "disconnected_imported_edition_category",
                    "disconnected_imported_edition_text", "disconnected_imported_saved_search", "disconnected_imported_source",
                    "disconnected_remote_chapter", "disconnected_remote_chapter_group", "disconnected_remote_edition", "disconnected_saved_search",
                    "disconnected_saved_search_filter", "disconnected_saved_search_filter_step", "disconnected_series",
                    "download_request", "download_rule", "edition", "edition_category", "edition_reading_layout", "extension_probe", "extension_version", "import_collection", "import_commit", "import_receipt",
                    "import_receipt_count", "import_receipt_group", "imported_category", "imported_chapter", "imported_edition", "imported_edition_category",
                    "imported_edition_text", "imported_saved_search", "imported_source", "local_file_binding",
                    "manifest_revision", "offline_copy", "offline_page", "page", "reading_history", "reading_progress", "reconnected_edition", "recovery_receipt",
                    "refresh_exclusion", "refresh_hidden_category", "refresh_result", "refresh_run", "remote_chapter", "remote_chapter_group", "remote_edition", "repository_approved_origin",
                    "saved_search", "saved_search_filter", "saved_search_filter_step", "series", "source_instance", "source_origin", "source_repository",
                ),
                connection.texts("SELECT name FROM pragma_table_list WHERE schema = 'main' AND strict = 1 ORDER BY name"),
            )
        }
    }

    @Test
    fun disconnectedRecordsKeepRelationshipsWithoutConnectingToASource() = libraryTest { path ->
        withLibrary(path) {}
        val digest = "f".repeat(64)
        val valid = listOf(
            "INSERT INTO series (id, title) VALUES ('s', 'Series')",
            "INSERT INTO edition (id, series_id) VALUES ('e', 's'), ('f', 's'), ('g', 's')",
            "INSERT INTO chapter (id, edition_id) VALUES ('c', 'e'), ('d', 'e'), ('b', 'f'), ('a', 'g')",
            "INSERT INTO disconnected_series VALUES ('s', 1)",
            "INSERT INTO disconnected_remote_edition VALUES ('e', 9, 100, 1), ('f', 9, 200, 0)",
            "INSERT INTO disconnected_remote_chapter VALUES ('c', 'e', 'Chapter', 0, 1), ('d', 'e', NULL, 0, 0)",
            "INSERT INTO disconnected_remote_chapter_group VALUES ('c', 0, 'Group')",
            "INSERT INTO disconnected_saved_search VALUES ('q', 9, 'Name', ''), ('r', 10, 'Name', '')",
            "INSERT INTO disconnected_saved_search_filter VALUES ('q', 0, 'sort', 'Date', 0, 1, 0)",
            "INSERT INTO disconnected_saved_search_filter_step VALUES ('q', 0, 0, 'Date', 0, 1)",
            "INSERT INTO import_collection VALUES ('i', 'android'), ('j', 'android')",
            "INSERT INTO imported_category (id, collection_id, name) VALUES ('k', 'i', 'Shelf'), ('m', 'j', 'Shelf')",
            "INSERT INTO disconnected_imported_source VALUES ('i', 7, 'Label', 'Label'), ('j', 8, NULL, NULL)",
            "INSERT INTO disconnected_imported_edition (edition_id, collection_id, origin, added) VALUES ('e', 'i', 7, 1), ('f', 'i', 7, 0)",
            "INSERT INTO disconnected_imported_edition_text VALUES ('e', 'genre', 0, 'Mystery')",
            "INSERT INTO disconnected_imported_edition_category VALUES ('i', 'e', 'k')",
            "INSERT INTO disconnected_imported_chapter (chapter_id, edition_id, position, generation) VALUES ('c', 'e', 0, 0)",
            "INSERT INTO disconnected_imported_saved_search VALUES ('q', 'i', 7, 0, 'First', NULL, NULL), ('r', 'i', 7, 1, 'Next', '', '[]')",
            "INSERT INTO recovery_receipt VALUES ('attempt', '$digest', 1), ('again', '$digest', 2)",
        )
        val invalid = listOf(
            "INSERT INTO disconnected_series VALUES ('s', 2)",
            "INSERT INTO disconnected_series VALUES ('missing', 2)",
            "INSERT INTO disconnected_remote_edition VALUES ('e', 4, 10, 0)",
            "INSERT INTO disconnected_remote_edition VALUES ('missing', 4, 10, 0)",
            "UPDATE disconnected_remote_edition SET added = 2",
            "INSERT INTO disconnected_remote_chapter VALUES ('c', 'e', NULL, 2, 0)",
            "INSERT INTO disconnected_remote_chapter VALUES ('b', 'e', NULL, 2, 0)",
            "INSERT INTO disconnected_remote_chapter VALUES ('a', 'g', NULL, 2, 0)",
            "UPDATE disconnected_remote_chapter SET listed = 1 WHERE chapter_id = 'd'",
            "UPDATE disconnected_remote_chapter SET listed = -1",
            "UPDATE disconnected_remote_chapter SET name = ''",
            "UPDATE disconnected_remote_chapter SET position = -1",
            "INSERT INTO disconnected_remote_chapter_group VALUES ('c', 0, 'Other')",
            "INSERT INTO disconnected_remote_chapter_group VALUES ('b', 0, 'Other')",
            "UPDATE disconnected_remote_chapter_group SET position = -1",
            "UPDATE disconnected_remote_chapter_group SET name = ''",
            "INSERT INTO disconnected_saved_search VALUES ('q', 10, 'Other', '')",
            "INSERT INTO disconnected_saved_search VALUES ('x', 9, 'Name', '')",
            "UPDATE disconnected_saved_search SET name = ' '",
            "UPDATE disconnected_saved_search SET name = ''",
            "INSERT INTO disconnected_saved_search_filter VALUES ('q', 0, 'text', '', NULL, NULL, NULL)",
            "INSERT INTO disconnected_saved_search_filter VALUES ('x', 0, 'text', '', NULL, NULL, NULL)",
            "UPDATE disconnected_saved_search_filter SET position = -1",
            "UPDATE disconnected_saved_search_filter SET kind = 'unknown', label = NULL, ascending = NULL, among = NULL",
            "UPDATE disconnected_saved_search_filter SET label = NULL",
            "UPDATE disconnected_saved_search_filter SET number = -1",
            "UPDATE disconnected_saved_search_filter SET number = NULL",
            "UPDATE disconnected_saved_search_filter SET among = 0",
            "UPDATE disconnected_saved_search_filter SET among = NULL",
            "UPDATE disconnected_saved_search_filter SET ascending = 2",
            "UPDATE disconnected_saved_search_filter SET ascending = NULL",
            "INSERT INTO disconnected_saved_search_filter VALUES ('q', 1, 'include', NULL, 3, NULL, NULL)",
            "INSERT INTO disconnected_saved_search_filter VALUES ('q', 1, 'toggle', NULL, 2, NULL, NULL)",
            "INSERT INTO disconnected_saved_search_filter_step VALUES ('q', 0, 0, 'Other', 0, 1)",
            "INSERT INTO disconnected_saved_search_filter_step VALUES ('q', 1, 0, 'Other', 0, 1)",
            "UPDATE disconnected_saved_search_filter_step SET depth = -1",
            "UPDATE disconnected_saved_search_filter_step SET earlier = -1",
            "UPDATE disconnected_saved_search_filter_step SET among = 0",
            "INSERT INTO disconnected_imported_source VALUES ('i', 7, NULL, NULL)",
            "INSERT INTO disconnected_imported_source VALUES ('missing', 7, NULL, NULL)",
            "UPDATE disconnected_imported_source SET label = '', shown_label = NULL",
            "UPDATE disconnected_imported_source SET label = 'a' || char(0), shown_label = NULL",
            "UPDATE disconnected_imported_source SET shown_label = 'Other'",
            "INSERT INTO disconnected_imported_edition (edition_id, collection_id, origin, added) VALUES ('e', 'j', 8, 1)",
            "INSERT INTO disconnected_imported_edition (edition_id, collection_id, origin, added) VALUES ('missing', 'j', 8, 1)",
            "UPDATE disconnected_imported_edition SET origin = 8",
            "UPDATE disconnected_imported_edition SET added = 2",
            "UPDATE disconnected_imported_edition SET has_details = 2",
            "UPDATE disconnected_imported_edition SET in_library = 2",
            "INSERT INTO disconnected_imported_edition_text VALUES ('g', 'genre', 1, 'Novel')",
            "INSERT INTO disconnected_imported_edition_text VALUES ('e', 'genre', 0, 'Novel')",
            "UPDATE disconnected_imported_edition_text SET kind = 'unknown'",
            "UPDATE disconnected_imported_edition_text SET position = -1",
            "INSERT INTO disconnected_imported_edition_category VALUES ('i', 'e', 'k')",
            "INSERT INTO disconnected_imported_edition_category VALUES ('j', 'e', 'm')",
            "INSERT INTO disconnected_imported_edition_category VALUES ('i', 'e', 'm')",
            "INSERT INTO disconnected_imported_chapter (chapter_id, edition_id, position, generation) VALUES ('c', 'e', 1, 0)",
            "INSERT INTO disconnected_imported_chapter (chapter_id, edition_id, position, generation) VALUES ('d', 'e', 0, 0)",
            "INSERT INTO disconnected_imported_chapter (chapter_id, edition_id, position, generation) VALUES ('a', 'g', 0, 0)",
            "INSERT INTO disconnected_imported_chapter (chapter_id, edition_id, position, generation) VALUES ('b', 'e', 1, 0)",
            "UPDATE disconnected_imported_chapter SET position = -1",
            "UPDATE disconnected_imported_chapter SET generation = -1",
            "UPDATE disconnected_imported_chapter SET number_bits = 2147483648",
            "UPDATE disconnected_imported_chapter SET read = 2",
            "UPDATE disconnected_imported_chapter SET bookmarked = 2",
            "UPDATE disconnected_imported_chapter SET read_duration_ms = 1",
            "UPDATE disconnected_imported_saved_search SET id = 'r' WHERE id = 'q'",
            "UPDATE disconnected_imported_saved_search SET id = '' WHERE id = 'q'",
            "UPDATE disconnected_imported_saved_search SET id = 'a' || char(0) WHERE id = 'q'",
            "UPDATE disconnected_imported_saved_search SET origin = 8",
            "UPDATE disconnected_imported_saved_search SET source_written = 2",
            "UPDATE disconnected_imported_saved_search SET name = ''",
            "UPDATE disconnected_imported_saved_search SET name = 'a' || char(0)",
            "UPDATE disconnected_imported_saved_search SET query = 'a' || char(0)",
            "UPDATE disconnected_imported_saved_search SET filters = 'a' || char(0)",
            "INSERT INTO recovery_receipt VALUES ('attempt', '${"c".repeat(64)}', 3)",
            "INSERT INTO recovery_receipt VALUES ('', '$digest', 3)",
            "INSERT INTO recovery_receipt VALUES ('a' || char(0), '$digest', 3)",
            "INSERT INTO recovery_receipt VALUES ('next', 'ffff', 3)",
            "INSERT INTO recovery_receipt VALUES ('next', '${"G".repeat(64)}', 3)",
            "INSERT INTO recovery_receipt VALUES ('next', '${digest.take(63)}' || char(0), 3)",
        )
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            valid.forEach(connection::execSQL)
            for (sql in invalid) {
                val failure = assertFailsWith<SQLiteException>(sql) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty(), "$sql: ${failure.message}")
            }
            for (table in listOf("source_instance", "remote_edition", "saved_search", "imported_source", "import_receipt")) {
                assertEquals(0, connection.long("SELECT count(*) FROM $table"))
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun completionRequiresABooleanRereadFlag() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            connection.execSQL(
                "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) SELECT chapter_id, 0, id FROM manifest_revision LIMIT 1",
            )
            assertEquals(0, connection.long("SELECT rereading FROM chapter_completion"))
            connection.execSQL("UPDATE chapter_completion SET rereading = 1")
            for (value in listOf("-1", "2", "NULL")) {
                val failure = assertFailsWith<SQLiteException> { connection.execSQL("UPDATE chapter_completion SET rereading = $value") }
                assertTrue("constraint failed" in failure.message.orEmpty(), failure.message)
            }
            assertEquals(1, connection.long("SELECT rereading FROM chapter_completion"))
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
    fun schemaRejectsRepositoryRowsThatBreakCatalogRules() = libraryTest { path ->
        withLibrary(path) {}
        val catalogColumns = "name, badge_label, signing_key, website, refreshed_at"
        val validRows = listOf(
            "INSERT INTO source_repository (id, address) VALUES ('r0', 'https://never.example/index.pb')",
            "INSERT INTO source_repository (id, address, snapshot, $catalogColumns) VALUES ('r1', 'https://one.example/index.pb', 1, '', '', 'key', '', 0)",
            "INSERT INTO source_repository (id, address, snapshot, $catalogColumns) VALUES ('r2', 'https://two.example/index.pb', 1, '', '', 'key', '', 0)",
            packageRow("r1", 0, "app.one"),
            // Another repository may list the same package and the same source.
            packageRow("r2", 0, "app.one"),
            sourceRow("r1", Long.MIN_VALUE, 0, 0),
            sourceRow("r2", Long.MIN_VALUE, 0, 0),
            "INSERT INTO catalog_source_mirror VALUES ('r1', (-9223372036854775807 - 1), 0, 'https://mirror.example')",
            "INSERT INTO repository_approved_origin VALUES ('r1', 'https://other.example')",
            "INSERT INTO catalog_choice VALUES ('language', ''), ('content', 'nsfw')",
        )
        val invalidRows = mapOf(
            "two repositories with one ID" to "INSERT INTO source_repository (id, address) VALUES ('r0', 'https://three.example/index.pb')",
            "two repositories at one address" to "INSERT INTO source_repository (id, address) VALUES ('r3', 'https://one.example/index.pb')",
            "empty address" to "INSERT INTO source_repository (id, address) VALUES ('r4', '')",
            "enabled that is neither 0 nor 1" to "UPDATE source_repository SET enabled = 2 WHERE id = 'r0'",
            "negative request" to "UPDATE source_repository SET request = -1 WHERE id = 'r0'",
            "negative snapshot" to "UPDATE source_repository SET snapshot = -1 WHERE id = 'r1'",
            "catalog without a refresh time" to "UPDATE source_repository SET refreshed_at = NULL WHERE id = 'r1'",
            "refresh time without a catalog" to "UPDATE source_repository SET refreshed_at = 1 WHERE id = 'r0'",
            "catalog without a signing key" to "UPDATE source_repository SET signing_key = NULL WHERE id = 'r1'",
            "empty signing key" to "UPDATE source_repository SET signing_key = '' WHERE id = 'r1'",
            "failure without a time" to "UPDATE source_repository SET failure = 'unreachable' WHERE id = 'r1'",
            "empty failure" to "UPDATE source_repository SET failure = '', failed_at = 1 WHERE id = 'r1'",
            "package of a missing repository" to packageRow("no-repository", 0, "app.two"),
            "package named twice in one repository" to packageRow("r1", 1, "app.one"),
            "two packages at one position" to packageRow("r1", 0, "app.two"),
            "package without a name" to packageRow("r1", 2, ""),
            "negative package position" to packageRow("r1", -1, "app.two"),
            "source of a missing package" to sourceRow("r1", 5, 9, 0),
            "source ID twice in one repository" to sourceRow("r1", Long.MIN_VALUE, 0, 1),
            "two sources at one position" to sourceRow("r1", 6, 0, 0),
            "negative source position" to sourceRow("r1", 7, 0, -1),
            "source ID that is text" to sourceRow("r1", "'x'", 0, 1),
            "mirror of a missing source" to "INSERT INTO catalog_source_mirror VALUES ('r1', 99, 0, 'https://mirror.example')",
            "two mirrors at one position" to "INSERT INTO catalog_source_mirror VALUES ('r1', (-9223372036854775807 - 1), 0, 'https://again.example')",
            "negative mirror position" to "INSERT INTO catalog_source_mirror VALUES ('r1', (-9223372036854775807 - 1), -1, 'https://again.example')",
            "approval for a missing repository" to "INSERT INTO repository_approved_origin VALUES ('no-repository', 'https://other.example')",
            "approval recorded twice" to "INSERT INTO repository_approved_origin VALUES ('r1', 'https://other.example')",
            "approval of nothing" to "INSERT INTO repository_approved_origin VALUES ('r1', '')",
            "choice of an unknown kind" to "INSERT INTO catalog_choice VALUES ('mood', 'good')",
            "unknown content choice" to "INSERT INTO catalog_choice VALUES ('content', 'anything')",
            "choice made twice" to "INSERT INTO catalog_choice VALUES ('language', '')",
        )

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            validRows.forEach(connection::execSQL)
            for ((case, sql) in invalidRows) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty() || "cannot store" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsExtensionRowsThatBreakActivationRules() = libraryTest { path ->
        withLibrary(path) {}
        val digest = "ab".repeat(32)
        fun version(name: String = "app.two", role: String = "active", repository: String = "'r1'", signer: Any = "'$digest'", code: Any = 1, bytes: Any = "'$digest'") =
            "INSERT INTO extension_version VALUES ('$name', '$role', $repository, $signer, $code, $bytes)"
        fun probe(name: String = "app.two", repository: String = "'r1'", signer: Any = "'$digest'", code: Any = 1, bytes: Any = "'$digest'") =
            "INSERT INTO extension_probe VALUES ('$name', $repository, $signer, $code, $bytes)"
        val validRows = listOf(
            "INSERT INTO source_repository (id, address) VALUES ('r1', 'https://one.example/index.pb')",
            version("app.one"),
            version("app.one", role = "last_good", repository = "NULL", code = "(-9223372036854775807 - 1)"),
            probe("app.one"),
        )
        val invalidRows = mapOf(
            "two active versions of one package" to version("app.one"),
            "two probes of one package" to probe("app.one"),
            "unknown role" to version(role = "newest"),
            "version without a package" to version(name = ""),
            "version of a missing repository" to version(repository = "'r9'"),
            "version with a short signer" to version(signer = "'ab'"),
            "version with an uppercase signer" to version(signer = "'${digest.uppercase()}'"),
            "version without a signer" to version(signer = "NULL"),
            "version code that is text" to version(code = "'x'"),
            "version with a digest that is not hexadecimal" to version(bytes = "'${"zz".repeat(32)}'"),
            "version without a digest" to version(bytes = "NULL"),
            "probe without a package" to probe(name = ""),
            "probe without a repository" to probe(repository = "NULL"),
            "probe of a missing repository" to probe(repository = "'r9'"),
            "probe with a short signer" to probe(signer = "'ab'"),
            "probe with a digest that is not hexadecimal" to probe(bytes = "'${"zz".repeat(32)}'"),
            "probe without a version code" to probe(code = "NULL"),
        )

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            validRows.forEach(connection::execSQL)
            for ((case, sql) in invalidRows) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty() || "cannot store" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsRemoteRowsThatBreakIdentityRules() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        val smallest = "(-9223372036854775807 - 1)"
        fun source(
            id: String = "x", packageName: String = "app.one", sourceId: Any = 7, server: String = "NULL", profile: String = "default",
            repository: String = "'r1'", address: String = "https://one.example/index.pb", signer: String = "ab".repeat(32),
            name: String = "NULL", profileName: String = "NULL", enabled: Int = 1, connection: Int = 1,
        ) = "INSERT INTO source_instance (id, package_name, source_id, server, profile_id, repository_id, repository_address, signer, " +
            "name, language, profile_name, enabled, connection) VALUES ('$id', '$packageName', $sourceId, $server, '$profile', $repository, " +
            "'$address', '$signer', $name, '', $profileName, $enabled, $connection)"
        fun edition(id: String = "e3", source: String = "i1", series: String = "/x", key: String = "NULL", request: Int = 0, added: Any = 1) =
            "INSERT INTO remote_edition VALUES ('$id', '$source', '$series', $key, $request, 0, $added)"
        fun chapter(id: String = "c4", edition: String = "e1", key: String = "/x", name: String = "NULL", position: Int = 9, listed: Int = 1) =
            "INSERT INTO remote_chapter VALUES ('$id', '$edition', '$key', $name, $position, $listed)"
        fun group(chapter: String = "c1", position: Int = 9, name: String = "Group") = "INSERT INTO remote_chapter_group VALUES ('$chapter', $position, '$name')"
        fun search(id: String = "q9", source: String = "i1", name: String = "Other") = "INSERT INTO saved_search VALUES ('$id', '$source', '$name', '')"
        fun filter(position: Int = 9, kind: String = "toggle", label: String = "NULL", number: Any = 1, ascending: Any = "NULL", search: String = "q1", among: Any = if (kind == "option" || kind == "sort") 4 else "NULL") =
            "INSERT INTO saved_search_filter VALUES ('$search', $position, '$kind', $label, $number, $among, $ascending)"
        fun step(position: Int = 0, depth: Int = 9, earlier: Int = 0, among: Int = 1) = "INSERT INTO saved_search_filter_step VALUES ('q1', $position, $depth, 'Type', $earlier, $among)"
        fun site(source: String = "i1", origin: String = "https://other.example") = "INSERT INTO source_origin VALUES ('$source', '$origin')"
        val validRows = listOf(
            "INSERT INTO source_repository (id, address) VALUES ('r1', 'https://one.example/index.pb'), ('r2', 'https://two.example/index.pb')",
            "INSERT INTO series (id, title) VALUES ('s1', 'Remote')",
            "INSERT INTO edition (id, series_id) VALUES ('e1', 's1'), ('e2', 's1'), ('e3', 's1')",
            "INSERT INTO chapter (id, edition_id) VALUES ('c1', 'e1'), ('c2', 'e1'), ('c3', 'e1'), ('c4', 'e1'), ('c5', 'e2'), ('c6', 'e3')",
            source("i1", sourceId = smallest),
            // Each differs from the first in one part of its configuration or origin.
            source("i2", sourceId = Long.MAX_VALUE),
            source("i3", sourceId = smallest, server = "'http://library.example/a'"),
            source("i4", sourceId = smallest, profile = "second"),
            source("i5", sourceId = smallest, repository = "'r2'"),
            source("i6", sourceId = smallest, signer = "cd".repeat(32)),
            source("i7", sourceId = smallest, packageName = "app.two"),
            // Sources that lost their repository may repeat a configuration.
            source("i8", sourceId = smallest, repository = "NULL"),
            source("i9", sourceId = smallest, repository = "NULL"),
            edition("e1", series = "/one"),
            edition("e2", series = "/one", key = "'color'", added = 0),
            "INSERT INTO reconnected_edition VALUES ('e1', 9), ('e2', 9)",
            chapter("c1", key = "/1", position = 0),
            chapter("c2", key = "/2", position = 0, listed = 0),
            chapter("c3", key = "/3", position = 0, listed = 0),
            // Another edition may use the same keys and places.
            chapter("c5", edition = "e2", key = "/1", position = 0),
            group(position = 0), group(position = 1), group("c5", position = 0),
            search("q1", name = "Mine"), search("q2", source = "i2", name = "Mine"),
            filter(0, "option", "'Books'", 3), filter(1, "text", "''", "NULL"), filter(2, "toggle", number = 0), filter(3, "include", number = 2),
            filter(4, "sort", "'Name'", 0, 1),
            step(depth = 0), step(depth = 1),
            site(origin = "https://manga.example"), site("i2", "https://manga.example"), site(origin = "https://manga.example:8443"), site(origin = "http://127.0.0.1:8080"),
        )
        val invalidRows = mapOf(
            "second origin for the same edition" to "INSERT INTO reconnected_edition VALUES ('e1', 10)",
            "reconnected edition without remote keys" to "INSERT INTO reconnected_edition VALUES ('e3', 9)",
            "missing origin" to "UPDATE reconnected_edition SET origin = NULL",
            "second source with one configuration" to source(sourceId = smallest),
            "second source with one server" to source(sourceId = smallest, server = "'http://library.example/a'"),
            "source without a package" to source(packageName = ""),
            "reserved source ID" to source(sourceId = 0),
            "source ID that is text" to source(sourceId = "'x'"),
            "empty server" to source(server = "''"),
            "server with a credential" to source(server = "'https://reader:secret@library.example'"),
            "server with a query" to source(server = "'https://library.example?token=1'"),
            "server with a fragment" to source(server = "'https://library.example#token'"),
            "source without a profile" to source(profile = ""),
            "source of a missing repository" to source(repository = "'none'"),
            "source without an origin address" to source(address = ""),
            "source with a short signer" to source(signer = "ab"),
            "source with an uppercase signer" to source(signer = "AB".repeat(32)),
            "source with an empty name" to source(name = "''"),
            "profile with an empty name" to source(profileName = "''"),
            "enabled that is neither 0 nor 1" to source(enabled = 2),
            "source never connected" to source(connection = 0),
            "source named twice" to source("i1"),
            "source with a short extension digest" to "UPDATE source_instance SET extension = 'ab' WHERE id = 'i1'",
            "source with an extension digest that is not hexadecimal" to "UPDATE source_instance SET extension = '${"zz".repeat(32)}' WHERE id = 'i1'",
            "source with a short Runtime digest" to "UPDATE source_instance SET runtime = 'ab' WHERE id = 'i1'",
            "source deleted below its edition" to "DELETE FROM source_instance WHERE id = 'i1'",
            "second edition with the same keys" to edition(series = "/one"),
            "second edition with the same edition key" to edition(series = "/one", key = "'color'"),
            "edition mapped twice" to edition("e1"),
            "mapping of a missing edition" to edition("none"),
            "edition of a missing source" to edition(source = "none"),
            "edition without a series key" to edition(series = ""),
            "edition with an empty key" to edition(key = "''"),
            "negative request" to edition(request = -1),
            "added that is neither 0 nor 1" to edition(added = 2),
            "edition that does not say whether it was added" to edition(added = "NULL"),
            "chapter key twice in one edition" to chapter(key = "/1"),
            "chapter mapped twice" to chapter("c1"),
            "two listed chapters at one position" to chapter(position = 0),
            "mapping of a missing chapter" to chapter("none"),
            "chapter of a local edition" to chapter("c6", edition = "e3"),
            "chapter mapped to another edition than its own" to chapter(edition = "e2"),
            "chapter without a key" to chapter(key = ""),
            "chapter with an empty name" to chapter(name = "''"),
            "negative chapter position" to chapter(position = -1),
            "listed that is neither 0 nor 1" to chapter(listed = 2),
            "two groups at one place" to group(position = 0),
            "negative group position" to group(position = -1),
            "group without a name" to group(name = ""),
            "group of a chapter from files" to group("c4"),
            "chapter deleted below its groups" to "DELETE FROM remote_chapter WHERE chapter_id = 'c1'",
            "two searches of one name" to search(name = "Mine"),
            "search without a name" to search(name = ""),
            "search name with surrounding spaces" to search(name = " Padded "),
            "search of a missing source" to search(source = "none"),
            "search named twice" to search("q1"),
            "filter of a missing search" to filter(search = "none"),
            "two filters at one place" to filter(0),
            "negative filter position" to filter(-1),
            "filter of an unknown kind" to filter(kind = "other"),
            "option without a label" to filter(kind = "option"),
            "option without its place" to filter(kind = "option", label = "'Books'", number = "NULL"),
            "negative option" to filter(kind = "option", label = "'Books'", number = -1),
            "option without the number of its name" to filter(kind = "option", label = "'Books'", among = "NULL"),
            "option beyond those of its name" to filter(kind = "option", label = "'Books'", among = 1),
            "toggle among options" to filter(among = 4),
            "text without any" to filter(kind = "text", number = "NULL"),
            "text with a number" to filter(kind = "text", label = "'x'"),
            "toggle with a label" to filter(label = "'x'"),
            "toggle without a state" to filter(number = "NULL"),
            "toggle that is neither 0 nor 1" to filter(number = 2),
            "toggle with a direction" to filter(ascending = 1),
            "rule beyond the known ones" to filter(kind = "include", number = 3),
            "sort without a direction" to filter(kind = "sort", label = "'Name'"),
            "sort with an unknown direction" to filter(kind = "sort", label = "'Name'", ascending = 2),
            "step of a missing filter" to step(position = 8),
            "two steps at one depth" to step(depth = 0),
            "negative depth" to step(depth = -1),
            "negative count of earlier filters" to step(earlier = -1),
            "step beyond the filters of its name" to step(earlier = 1),
            "site approved twice" to site(origin = "https://manga.example"),
            "site of a missing source" to site("none"),
            "site without an address" to site(origin = ""),
            "site without a host" to site(origin = "https://"),
            "site of another kind" to site(origin = "ftp://manga.example"),
            "site with a path" to site(origin = "https://manga.example/a"),
            "site with a credential" to site(origin = "https://name@manga.example"),
            "site with a query" to site(origin = "https://manga.example?a"),
            "site for every subdomain" to site(origin = "https://*.manga.example"),
            "site in capital letters" to site(origin = "https://Manga.example"),
        )

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            validRows.forEach(connection::execSQL)
            for ((case, sql) in invalidRows) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty() || "cannot store" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
            // The rows each case changes one part of are themselves valid.
            listOf(source(), edition(), chapter(), group(), search(), filter(), step(), site()).forEach(connection::execSQL)
            connection.execSQL("DELETE FROM saved_search WHERE id = 'q1'")
            assertEquals(0, connection.long("SELECT (SELECT count(*) FROM saved_search_filter) + (SELECT count(*) FROM saved_search_filter_step)"))
            connection.execSQL("DELETE FROM source_repository WHERE id = 'r1'")
            assertEquals(0, connection.long("SELECT count(*) FROM source_instance WHERE repository_id = 'r1'"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsImportedRowsThatBreakOriginRules() = libraryTest { path ->
        withLibrary(path) {}
        val digest = "a".repeat(64)
        val nul = "'x' || char(0) || 'y'"
        val titleColumns = "edition_id, collection_id, source_key, series_key, added"
        fun title(id: String = "e3", collection: String = "x1", source: String = "-7", key: String = "'/b'", added: Any = 1) =
            "INSERT INTO imported_edition ($titleColumns) VALUES ('$id', '$collection', '$source', $key, $added)"
        fun chapter(id: String = "c5", edition: String = "e1", key: String = "'/5'", position: Int = 5, generation: Int = 0, column: String = "read", value: Any = 1) =
            "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation, $column) VALUES ('$id', '$edition', $key, $position, $generation, $value)"
        fun category(id: String = "'m2'", collection: String = "x1", live: String = "NULL", name: String = "'Name'", hidden: Any = "NULL") =
            "INSERT INTO imported_category (id, collection_id, category_id, name, hidden) VALUES ($id, '$collection', $live, $name, $hidden)"
        fun assignment(collection: String, edition: String, category: String) = "INSERT INTO imported_edition_category VALUES ($collection, '$edition', '$category')"
        fun source(collection: String = "x1", key: String = "'8'", label: String = "NULL", shown: String = "NULL") =
            "INSERT INTO imported_source (collection_id, source_key, label, shown_label) VALUES ('$collection', $key, $label, $shown)"
        fun text(edition: String = "e1", kind: String = "genre", position: Int = 1) = "INSERT INTO imported_edition_text VALUES ('$edition', '$kind', $position, '')"
        fun receipt(id: String = "'t2'", collection: String = "x1", sha256: String = "'$digest'", adapter: Int = 1, app: String = "NULL",
                    mode: String = "fresh", version: String = "NULL", decisions: String = "NULL") =
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, app, applied_at, mode, merge_version, decision_sha256) " +
                "VALUES ($id, '$collection', $sha256, $adapter, $app, 0, '$mode', $version, $decisions)"
        fun merge(id: String = "'t2'", version: String = "1", decisions: String = "'$digest'") = receipt(id, mode = "merge", version = version, decisions = decisions)
        fun commit(sequence: String = "2", attempt: String = "t0") = "INSERT INTO import_commit (sequence, attempt_id) VALUES ($sequence, '$attempt')"
        fun group(attempt: String = "t1", name: String = "history") = "INSERT INTO import_receipt_group VALUES ('$attempt', '$name')"
        fun count(attempt: String = "t1", record: String = "history", outcome: String = "unknown_time", count: Int = 1) =
            "INSERT INTO import_receipt_count VALUES ('$attempt', '$record', '$outcome', $count)"
        fun search(id: String = "'a3'", collection: String = "'x1'", key: String = "'0'", written: String = "0",
                   name: String = "'Same'", query: String = "NULL", filters: String = "NULL") =
            "INSERT INTO imported_saved_search VALUES ($id, $collection, $key, $written, $name, $query, $filters)"
        val validRows = listOf(
            "INSERT INTO series (id, title) VALUES ('s1', 'A')",
            "INSERT INTO edition (id, series_id) VALUES ('e1', 's1'), ('e2', 's1'), ('e3', 's1'), ('e4', 's1')",
            "INSERT INTO chapter (id, edition_id) VALUES ('c1', 'e1'), ('c2', 'e1'), ('c3', 'e2'), ('c4', 'e4'), ('c5', 'e1')",
            "INSERT INTO category (id, name, hidden) VALUES ('k1', 'Hidden', 1)",
            "INSERT INTO import_collection VALUES ('x1', 'android'), ('x2', 'android')",
            source(key = "'0'"), source(key = "'-7'", label = "'Site'"), source(key = "'-9'", label = "'Shown'", shown = "'Shown'"), source("x2", "'-7'"),
            search("'a1'"), search("'a2'", written = "1", query = "''", filters = "'[]'"),
            title("e1", key = "'/a'"),
            // Another collection may use the same source and key.
            title("e2", "x2", key = "'/a'", added = 0),
            chapter("c1", key = "'/1'", position = 0, column = "last_page", value = 0),
            chapter("c2", key = "'/2'", position = 1, column = "last_page", value = -3),
            category("'m1'", live = "'k1'", name = "' Hidden '", hidden = 1), category("'m8'"), category("'m9'", "x2"),
            assignment("'x1'", "e1", "m1"),
            text(position = 0), receipt("'t0'"), receipt("'t1'"), commit("1", "t1"), group(name = "titles"), count(record = "title", outcome = "stored"),
        )
        val check = "CHECK constraint failed"
        val unique = "UNIQUE constraint failed"
        val reference = "FOREIGN KEY constraint failed"
        val missing = "NOT NULL constraint failed"
        val digestCheck = "$check: length(CAST(content_sha256 AS BLOB)) = 64"
        val invalidRows = mapOf(
            "repeated search ID" to (search("'a1'") to unique),
            "null search ID" to (search("NULL") to missing),
            "blank search ID" to (search("''") to check),
            "NUL search ID" to (search(nul) to check),
            "null search collection" to (search(collection = "NULL") to missing),
            "null search source" to (search(key = "NULL") to missing),
            "another collection's source" to (search(collection = "'x2'") to reference),
            "missing search source" to (search(key = "'9'", written = "1") to reference),
            "null search presence" to (search(written = "NULL") to missing),
            "invalid search presence" to (search(written = "2") to check),
            "unwritten nonzero source" to (search(key = "'-7'") to check),
            "null search name" to (search(name = "NULL") to missing),
            "empty search name" to (search(name = "''") to check),
            "NUL search name" to (search(name = nul) to check),
            "NUL query" to (search(query = nul) to check),
            "NUL filters" to (search(filters = nul) to check),
            "collection without an ID" to ("INSERT INTO import_collection VALUES (NULL, 'android')" to missing),
            "repeated collection ID" to ("INSERT INTO import_collection VALUES ('x1', 'android')" to "$unique: import_collection.id"),
            "NUL in a collection ID" to ("INSERT INTO import_collection VALUES ($nul, 'android')" to "$check: id"),
            "collection without a format" to ("INSERT INTO import_collection VALUES ('x3', '')" to "$check: format"),
            "NUL in a format" to ("INSERT INTO import_collection VALUES ('x3', $nul)" to "$check: format"),
            "source ID that is not text" to (source(key = "x'37'") to "cannot store BLOB"),
            "repeated source" to (source(key = "'-7'") to unique),
            "empty source ID" to (source(key = "''") to "$check: source_key"),
            "NUL in a source ID" to (source(key = nul) to "$check: source_key"),
            "empty label" to (source(label = "''") to "$check: label"),
            "NUL in a label" to (source(label = nul) to "$check: label"),
            "source of a missing collection" to (source("x9") to reference),
            "name that may be shown but isn't the stored one" to (source(label = "'Site'", shown = "'site'") to "$check: shown_label"),
            "name that may be shown without a stored one" to (source(shown = "'Site'") to "$check: shown_label"),
            "stored name changed without its permission" to ("UPDATE imported_source SET label = 'New' WHERE source_key = '-9'" to "$check: shown_label"),
            "second origin of an edition" to (title("e1", "x2") to "$unique: imported_edition.edition_id"),
            "second edition of an origin" to (title(key = "'/a'") to "$unique: imported_edition.collection_id"),
            "title of a missing edition" to (title("e9") to reference),
            "title of a source its collection does not have" to (title(collection = "x2", source = "0") to reference),
            "empty series key" to (title(key = "''") to "$check: series_key"),
            "NUL in a series key" to (title(key = nul) to "$check: series_key"),
            "added that is neither 0 nor 1" to (title(added = 2) to "$check: added"),
            "title without membership" to (title(added = "NULL") to missing),
            "stated membership that is neither 0 nor 1" to ("UPDATE imported_edition SET in_library = 2" to "$check: in_library"),
            "stated details that are neither 0 nor 1" to ("UPDATE imported_edition SET has_details = 2" to "$check: has_details"),
            "text of an unknown kind" to (text(kind = "tag") to "$check: kind"),
            "repeated text position" to (text(position = 0) to unique),
            "negative text position" to (text(position = -1) to "$check: position"),
            "text of a title that was not imported" to (text("e4") to reference),
            "second origin of a chapter" to (chapter("c1") to "$unique: imported_chapter.chapter_id"),
            "chapter of another edition" to (chapter("c3") to reference),
            "chapter of a title that was not imported" to (chapter("c4", "e4") to reference),
            "repeated chapter key" to (chapter(key = "'/1'") to "$unique: imported_chapter.edition_id, imported_chapter.chapter_key"),
            "repeated chapter position" to (chapter(position = 1) to "$unique: imported_chapter.edition_id, imported_chapter.position"),
            "empty chapter key" to (chapter(key = "''") to "$check: chapter_key"),
            "NUL in a chapter key" to (chapter(key = nul) to "$check: chapter_key"),
            "negative chapter position" to (chapter(position = -1) to "$check: position"),
            "negative generation of a claim" to (chapter(generation = -1) to "$check: generation"),
            "read that is neither 0 nor 1" to (chapter(value = 2) to "$check: read"),
            "bookmarked that is neither 0 nor 1" to (chapter(column = "bookmarked", value = 2) to "$check: bookmarked"),
            "number beyond 32 bits" to (chapter(column = "number_bits", value = 2147483648) to "$check: number_bits"),
            "duration without a time" to (chapter(column = "read_duration_ms", value = 5) to "$check: read_duration_ms"),
            "repeated category ID" to (category("'m1'") to unique),
            "NUL in a category ID" to (category(nul) to "$check: id"),
            "category without a name" to (category(name = "''") to "$check: name"),
            "NUL in a category name" to (category(name = nul) to "$check: name"),
            "hidden that is neither 0 nor 1" to (category(hidden = 2) to "$check: hidden"),
            "missing live category" to (category(live = "'k9'") to reference),
            "category of a missing collection" to (category(collection = "x9") to reference),
            "repeated assignment" to (assignment("'x1'", "e1", "m1") to unique),
            "assignment without a collection" to (assignment("NULL", "e2", "m9") to missing),
            "title under another collection's category" to (assignment("'x2'", "e2", "m1") to reference),
            "category under another collection's title" to (assignment("'x1'", "e2", "m1") to reference),
            "assignment of a title that was not imported" to (assignment("'x1'", "e4", "m1") to reference),
            "repeated attempt" to (receipt("'t1'") to unique),
            "NUL in an attempt ID" to (receipt(nul) to "$check: attempt_id"),
            "receipt of a missing collection" to (receipt(collection = "x9") to reference),
            "short digest" to (receipt(sha256 = "'abc'") to digestCheck),
            "digest in capital letters" to (receipt(sha256 = "'${digest.uppercase()}'") to digestCheck),
            "digest with more after a NUL" to (receipt(sha256 = "'$digest' || char(0) || 'x'") to digestCheck),
            "digest cut by a NUL" to (receipt(sha256 = "'${digest.drop(1)}' || char(0)") to digestCheck),
            "adapter version 0" to (receipt(adapter = 0) to "$check: adapter_version"),
            "empty app" to (receipt(app = "''") to "$check: app"),
            "NUL in an app" to (receipt(app = nul) to "$check: app"),
            "unknown mode" to (receipt(mode = "other") to "$check: "),
            "fresh receipt with a merge version" to (receipt(version = "1") to "$check: (merge_version"),
            "fresh receipt with a decision digest" to (receipt(decisions = "'$digest'") to "$check: (decision_sha256"),
            "merge without a version" to (merge(version = "NULL") to "$check: (merge_version"),
            "merge version 0" to (merge(version = "0") to "$check: (merge_version"),
            "merge without a digest" to (merge(decisions = "NULL") to "$check: (decision_sha256"),
            "short decision digest" to (merge(decisions = "'abc'") to "$check: (decision_sha256"),
            "decision digest in capital letters" to (merge(decisions = "'${digest.uppercase()}'") to "$check: (decision_sha256"),
            "decision digest with another letter" to (merge(decisions = "'${digest.drop(1)}g'") to "$check: (decision_sha256"),
            "decision digest cut by a NUL" to (merge(decisions = "'${digest.drop(1)}' || char(0)") to "$check: (decision_sha256"),
            "commit number 0" to (commit("0") to "$check: sequence"),
            "repeated commit number" to (commit("1") to unique),
            "second commit of an attempt" to (commit(attempt = "t1") to unique),
            "commit of a missing receipt" to (commit(attempt = "t9") to reference),
            "repeated group" to (group(name = "titles") to unique),
            "group that can't be stored" to (group(name = "trackers") to "$check: name"),
            "group of a missing receipt" to (group("t9") to reference),
            "repeated count" to (count(record = "title", outcome = "stored") to unique),
            "count of nothing" to (count(count = 0) to "$check: count"),
            "count of an unknown record" to (count(record = "titles") to "$check: record"),
            "count with an unknown outcome" to (count(outcome = "lost") to "$check: outcome"),
            "count of a missing receipt" to (count("t9") to reference),
            "deleting a chapter that has an origin" to ("DELETE FROM chapter WHERE id = 'c1'" to reference),
        )

        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            validRows.forEach(connection::execSQL)
            for ((case, row) in invalidRows) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(row.first) }
                assertTrue(row.second in failure.message.orEmpty(), "$case: ${failure.message}")
            }
            // The rows each case changes one part of are themselves valid.
            listOf(
                "INSERT INTO import_collection VALUES ('x3', 'android')", source(), title(), chapter(), category(), text(), receipt(app = "'komikku'"),
                receipt("'t3'", sha256 = "'${"0123456789abcdef".repeat(4)}'"), merge("'t4'"), commit("2", "t0"), commit("9", "t2"),
                source(key = "'9'", label = "'Site'", shown = "'Site'"), group(), group(name = "saved_searches"), count(), assignment("'x1'", "e1", "m8"), assignment("'x2'", "e2", "m9"),
            ).forEach(connection::execSQL)
            connection.execSQL("DELETE FROM import_receipt_count")
            for (record in ImportRecord.entries) for (outcome in mergeOutcomes) connection.execSQL(count(record = record.code, outcome = outcome))
            connection.execSQL("DELETE FROM category WHERE id = 'k1'")
            assertEquals(listOf("NULL| Hidden |1"), connection.rows("SELECT category_id, name, hidden FROM imported_category WHERE id = 'm1'"))
            assertEquals(1, connection.long("SELECT count(*) FROM imported_edition_category WHERE imported_category_id = 'm1'"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    private val mergeOutcomes = listOf(
        "stored", "changed", "unchanged", "kept_local", "partial", "linked", "removed", "source_excluded", "unsupported", "not_selected", "unclear", "no_reading_selected",
        "needs_title", "needs_categories", "needs_member", "missing_record", "unknown_time", "needs_choice", "repeated", "unstorable",
    )

    private fun packageRow(repository: String, position: Int, name: String) =
        "INSERT INTO catalog_package VALUES ('$repository', $position, '$name', '', '', '', '', '1.6', 1, '1', 0)"

    private fun sourceRow(repository: String, id: Any, packagePosition: Int, position: Int) =
        "INSERT INTO catalog_source VALUES ('$repository', ${if (id == Long.MIN_VALUE) "(-9223372036854775807 - 1)" else id}, $packagePosition, $position, '', '', '', NULL)"

    @Test
    fun newerSchemaIsRefusedWithoutChangingTheFile() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        rawExecute(path, "PRAGMA user_version = 25")

        val failure = assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals("The library uses schema version 25. This build supports version 24.", failure.message)
        withRawConnection(path) { connection ->
            assertEquals(25, connection.long("PRAGMA user_version"))
            assertEquals(5, connection.long("SELECT count(*) FROM chapter"))
        }
        rawExecute(path, "PRAGMA user_version = 24")
        assertEquals(SyntheticSeed.standard.chapters.size, withLibrary(path) { it.counts() }.chapters)
    }

    @Test
    fun databaseFromAnotherApplicationIsRefusedWithoutChangingIt() = libraryTest { path ->
        rawExecute(path, "CREATE TABLE notes (body TEXT)", "INSERT INTO notes VALUES ('kept')")

        assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path, PackageFormat.Apk) }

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

        assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path, PackageFormat.Apk) }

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
    fun schemaRejectsDownloadRequestsThatBreakQueueRules() = libraryTest { path ->
        withLibrary(path) {}
        val reasons = mapOf(
            "waiting" to listOf("sign_in_needed", "site_not_approved", "source_unavailable", "source_turned_off", "runtime_unsupported", "account_changed"),
            "paused" to listOf("by_person", "edition_removed"),
            "failed" to listOf("retries_exhausted", "pages_changed"),
        )
        val stated = reasons.flatMap { (state, words) -> words.map { state to it } }
        fun id(index: Int) = index.toString(16).padStart(8, '0') + "-4b5a-4968-8776-a5b4c3d2e1f0"
        fun request(
            id: String = id(99),
            chapter: String = "spare",
            revision: String = "NULL",
            position: Any = 0,
            sequence: Any = 99,
            state: String = "'queued'",
            reason: String = "NULL",
            attempts: Any = 0,
            next: Any = "NULL",
            origin: String = "'person'",
            at: Any = 1,
        ) = "INSERT INTO download_request (id, chapter_id, manifest_revision_id, position, sequence, state, reason, attempts, next_attempt_at, origin, requested_at) " +
            "VALUES ('$id', '$chapter', $revision, $position, $sequence, $state, $reason, $attempts, $next, $origin, $at)"
        val chapters = List(stated.size + 3) { "c$it" } + "spare"
        val valid = listOf(
            "INSERT INTO series (id, title) VALUES ('s', 'Series')",
            "INSERT INTO edition (id, series_id) VALUES ('e', 's')",
            "INSERT INTO chapter (id, edition_id) VALUES ${chapters.joinToString { "('$it', 'e')" }}",
            "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('r0', 'c0', 1), ('r1', 'c1', 1)",
            request(id(0), "c0", revision = "'r0'", sequence = 1),
            request(id(1), "c1", revision = "'r1'", position = 0, sequence = 2, attempts = 3, next = 50, origin = "'rule'"),
            request(id(2), "c2", position = 2, sequence = 3),
        ) + stated.mapIndexed { index, (state, reason) ->
            request(id(index + 3), "c${index + 3}", position = index + 3, sequence = index + 4, state = "'$state'", reason = "'$reason'", attempts = 1)
        }
        val invalid = mapOf(
            "ID that is not a UUID" to request(id = "request"),
            "ID in upper case" to request(id = id(99).uppercase()),
            "ID taken" to request(id = id(0)),
            "second request for one chapter" to request(chapter = "c0"),
            "missing chapter" to request(chapter = "missing"),
            "missing revision" to request(revision = "'missing'"),
            "revision of another chapter" to request(revision = "'r0'"),
            "negative position" to request(position = -1),
            "missing position" to request(position = "NULL"),
            "sequence taken" to request(sequence = 1),
            "sequence below one" to request(sequence = 0),
            "missing sequence" to request(sequence = "NULL"),
            "unknown state" to request(state = "'running'"),
            "missing state" to request(state = "NULL"),
            "queued with a reason" to request(reason = "'by_person'"),
            "unknown reason" to request(state = "'waiting'", reason = "'offline'"),
            "negative attempts" to request(attempts = -1),
            "missing attempts" to request(attempts = "NULL"),
            "unknown origin" to request(origin = "'schedule'"),
            "missing origin" to request(origin = "NULL"),
            "missing request time" to request(at = "NULL"),
            "chapter forgotten under its request" to "DELETE FROM chapter WHERE id = 'c2'",
            "revision forgotten under its request" to "DELETE FROM manifest_revision WHERE id = 'r0'",
        ) + reasons.keys.associate { state -> "$state without a reason" to request(state = "'$state'") } +
            reasons.keys.associate { state -> "$state with a backoff time" to request(state = "'$state'", reason = "'${reasons.getValue(state).first()}'", next = 5) } +
            reasons.flatMap { (state, _) ->
                stated.filter { it.first != state }.map { (other, reason) -> "$state with a reason for $other: $reason" to request(state = "'$state'", reason = "'$reason'") }
            }
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            valid.forEach(connection::execSQL)
            for ((case, sql) in invalid) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
            assertEquals(stated.size + 3L, connection.long("SELECT count(*) FROM download_request"))
            assertEquals(2, connection.long("SELECT count(*) FROM download_request WHERE position = 0"), "positions may repeat")
            connection.execSQL("UPDATE download_request SET position = position + 1")
            assertEquals(listOf(id(0), id(1), id(2)), connection.texts("SELECT id FROM download_request ORDER BY position, sequence LIMIT 3"))
            connection.execSQL("DELETE FROM download_request WHERE id = '${id(2)}'")
            connection.execSQL("DELETE FROM chapter WHERE id = 'c2'")
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsDeviceSettingsAndDownloadRulesThatBreakTheirRules() = libraryTest { path ->
        withLibrary(path) {}
        val valid = listOf(
            "INSERT INTO series (id, title) VALUES ('s', 'Series')",
            "INSERT INTO edition (id, series_id) VALUES ('e', 's'), ('f', 's'), ('g', 's')",
            "INSERT INTO device_setting VALUES ('unmetered_only', 'false')",
            "INSERT INTO device_setting VALUES ('a key a later build adds', '')",
            "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('e', 1)",
            "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('f', 0)",
        )
        val invalid = mapOf(
            "empty key" to "INSERT INTO device_setting VALUES ('', 'true')",
            "key with NUL" to "INSERT INTO device_setting VALUES ('unmetered' || char(0), 'true')",
            "missing key" to "INSERT INTO device_setting VALUES (NULL, 'true')",
            "key taken" to "INSERT INTO device_setting VALUES ('unmetered_only', 'true')",
            "blob as key" to "INSERT INTO device_setting VALUES (x'6b', 'true')",
            "missing value" to "INSERT INTO device_setting VALUES ('downloads_paused', NULL)",
            "value with NUL" to "INSERT INTO device_setting VALUES ('downloads_paused', 'true' || char(0))",
            "blob as value" to "INSERT INTO device_setting VALUES ('downloads_paused', x'74')",
            "missing edition" to "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('missing', 1)",
            "no edition" to "INSERT INTO download_rule (edition_id, only_unmetered) VALUES (NULL, 1)",
            "second rule for one edition" to "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('e', 0)",
            "rule other than 0 or 1" to "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('g', 2)",
            "missing rule" to "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('g', NULL)",
            "text as rule" to "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('g', 'yes')",
            "edition deleted under its rule" to "DELETE FROM edition WHERE id = 'e'",
        )
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            valid.forEach(connection::execSQL)
            for ((case, sql) in invalid) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty() || "cannot store" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
            assertEquals(listOf("a key a later build adds|", "unmetered_only|false"), connection.rows("SELECT key, value FROM device_setting ORDER BY key"))
            assertEquals(listOf("e|1", "f|0"), connection.rows("SELECT edition_id, only_unmetered FROM download_rule ORDER BY edition_id"))
            connection.execSQL("UPDATE edition SET removed_at = 5 WHERE id = 'e'")
            assertEquals(listOf("e|1"), connection.rows("SELECT edition_id, only_unmetered FROM download_rule WHERE edition_id = 'e'"))
            connection.execSQL("DELETE FROM edition WHERE id = 'g'")
            connection.execSQL("DELETE FROM download_rule WHERE edition_id = 'f'")
            connection.execSQL("DELETE FROM edition WHERE id = 'f'")
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsReadingLayoutsThatBreakTheirRules() = libraryTest { path ->
        withLibrary(path) {}
        val valid = listOf(
            "INSERT INTO series (id, title) VALUES ('s', 'Series')",
            "INSERT INTO edition (id, series_id) VALUES ('e', 's'), ('f', 's'), ('g', 's'), ('h', 's'), ('i', 's'), ('j', 's'), ('k', 's'), ('m', 's')",
            "INSERT INTO edition_reading_layout VALUES ('e', 'continuous', 'top_to_bottom')",
            "INSERT INTO edition_reading_layout VALUES ('f', 'single_page', 'left_to_right')",
            "INSERT INTO edition_reading_layout VALUES ('g', 'single_page', 'right_to_left')",
            "INSERT INTO edition_reading_layout VALUES ('h', 'single_page', 'top_to_bottom')",
            "INSERT INTO edition_reading_layout VALUES ('i', 'two_pages', 'left_to_right')",
            "INSERT INTO edition_reading_layout VALUES ('j', 'two_pages', 'right_to_left')",
            "INSERT INTO edition_reading_layout VALUES ('k', 'two_pages', 'top_to_bottom')",
        )
        val invalid = mapOf(
            "second layout for one edition" to "INSERT INTO edition_reading_layout VALUES ('e', 'single_page', 'left_to_right')",
            "missing edition" to "INSERT INTO edition_reading_layout VALUES ('missing', 'single_page', 'left_to_right')",
            "no edition" to "INSERT INTO edition_reading_layout VALUES (NULL, 'single_page', 'left_to_right')",
            "blob as edition" to "INSERT INTO edition_reading_layout VALUES (x'6d', 'single_page', 'left_to_right')",
            "missing mode" to "INSERT INTO edition_reading_layout VALUES ('m', NULL, 'left_to_right')",
            "missing direction" to "INSERT INTO edition_reading_layout VALUES ('m', 'single_page', NULL)",
            "continuous left to right" to "INSERT INTO edition_reading_layout VALUES ('m', 'continuous', 'left_to_right')",
            "continuous right to left" to "INSERT INTO edition_reading_layout VALUES ('m', 'continuous', 'right_to_left')",
            "unknown mode" to "INSERT INTO edition_reading_layout VALUES ('m', 'webtoon', 'top_to_bottom')",
            "empty mode" to "INSERT INTO edition_reading_layout VALUES ('m', '', 'top_to_bottom')",
            "unknown direction for single page" to "INSERT INTO edition_reading_layout VALUES ('m', 'single_page', 'bottom_to_top')",
            "unknown direction for two pages" to "INSERT INTO edition_reading_layout VALUES ('m', 'two_pages', '')",
            "integer as mode" to "INSERT INTO edition_reading_layout VALUES ('m', 1, 'top_to_bottom')",
            "updated into a continuous pair it refuses" to "UPDATE edition_reading_layout SET mode = 'continuous' WHERE edition_id = 'f'",
            "edition deleted under its layout" to "DELETE FROM edition WHERE id = 'e'",
        )
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            valid.forEach(connection::execSQL)
            for ((case, sql) in invalid) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                val message = failure.message.orEmpty()
                assertTrue(listOf("constraint failed", "cannot store").any { it in message }, "$case: $message")
            }
            assertEquals(7, connection.long("SELECT count(*) FROM edition_reading_layout"))
            assertEquals("single_page|left_to_right", connection.rows("SELECT mode, direction FROM edition_reading_layout WHERE edition_id = 'f'").single())
            connection.execSQL("UPDATE edition SET removed_at = 5 WHERE id = 'e'")
            assertEquals(1, connection.long("SELECT count(*) FROM edition_reading_layout WHERE edition_id = 'e'"))
            connection.execSQL("DELETE FROM edition WHERE id = 'm'")
            connection.execSQL("DELETE FROM edition_reading_layout WHERE edition_id = 'f'")
            connection.execSQL("DELETE FROM edition WHERE id = 'f'")
            assertEquals(6, connection.long("SELECT count(*) FROM edition_reading_layout"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsRefreshRowsThatBreakTheirRules() = libraryTest { path ->
        withLibrary(path) {}
        val valid = listOf(
            "INSERT INTO series (id, title) VALUES ('s', 'Series')",
            "INSERT INTO edition (id, series_id) VALUES ('e', 's'), ('f', 's'), ('g', 's'), ('h', 's')",
            "INSERT INTO category (id, name, hidden) VALUES ('k', 'Shelf', 1), ('m', 'Box', 0), ('n', 'Gone', 1)",
            "INSERT INTO refresh_run (id, trigger, started_at, finished_at, notified) VALUES (1, 'scheduled', 10, 20, 1)",
            "INSERT INTO refresh_run (id, trigger, started_at, finished_at) VALUES (2, 'manual', 30, 30)",
            "INSERT INTO refresh_run (id, trigger, started_at) VALUES (3, 'manual', 40)",
            "INSERT INTO refresh_result VALUES (1, 'e', 'refreshed', 3)",
            "INSERT INTO refresh_result VALUES (1, 'f', 'refreshed', 0)",
            "INSERT INTO refresh_result VALUES (3, 'e', 'source_failed', 0)",
            "INSERT INTO refresh_result VALUES (3, 'f', 'skipped', 0)",
            "INSERT INTO refresh_exclusion VALUES ('e')",
            "INSERT INTO refresh_hidden_category VALUES ('k')",
            "INSERT INTO refresh_hidden_category VALUES ('m')",
            "INSERT INTO download_rule (edition_id, only_unmetered) VALUES ('e', 1)",
            "INSERT INTO download_rule VALUES ('f', 0, 'queue')",
        )
        val invalid = mapOf(
            "run ID of 0" to "INSERT INTO refresh_run (id, trigger, started_at, finished_at) VALUES (0, 'manual', 1, 1)",
            "run ID taken" to "INSERT INTO refresh_run (id, trigger, started_at, finished_at) VALUES (1, 'manual', 1, 1)",
            "text as run ID" to "INSERT INTO refresh_run (id, trigger, started_at, finished_at) VALUES ('nine', 'manual', 1, 1)",
            "unknown trigger" to "INSERT INTO refresh_run (trigger, started_at, finished_at) VALUES ('boot', 1, 1)",
            "missing trigger" to "INSERT INTO refresh_run (trigger, started_at, finished_at) VALUES (NULL, 1, 1)",
            "missing start" to "INSERT INTO refresh_run (trigger, started_at, finished_at) VALUES ('manual', NULL, 1)",
            "text as start" to "INSERT INTO refresh_run (trigger, started_at, finished_at) VALUES ('manual', 'now', 1)",
            "finished before its start" to "INSERT INTO refresh_run (trigger, started_at, finished_at) VALUES ('manual', 5, 4)",
            "second unfinished run" to "INSERT INTO refresh_run (trigger, started_at) VALUES ('scheduled', 50)",
            "notified before finishing" to "UPDATE refresh_run SET notified = 1 WHERE id = 3",
            "notified other than 0 or 1" to "UPDATE refresh_run SET notified = 2 WHERE id = 2",
            "missing notified" to "UPDATE refresh_run SET notified = NULL WHERE id = 2",
            "run deleted under its results" to "DELETE FROM refresh_run WHERE id = 1",
            "result of a missing run" to "INSERT INTO refresh_result VALUES (9, 'g', 'skipped', 0)",
            "result of a missing edition" to "INSERT INTO refresh_result VALUES (1, 'missing', 'skipped', 0)",
            "result without a run" to "INSERT INTO refresh_result VALUES (NULL, 'g', 'skipped', 0)",
            "result without an edition" to "INSERT INTO refresh_result VALUES (1, NULL, 'skipped', 0)",
            "second result for a title in a run" to "INSERT INTO refresh_result VALUES (1, 'e', 'skipped', 0)",
            "unknown outcome" to "INSERT INTO refresh_result VALUES (1, 'g', 'updated', 0)",
            "missing outcome" to "INSERT INTO refresh_result VALUES (1, 'g', NULL, 0)",
            "negative new chapters" to "INSERT INTO refresh_result VALUES (1, 'g', 'refreshed', -1)",
            "missing new chapters" to "INSERT INTO refresh_result VALUES (1, 'g', 'refreshed', NULL)",
            "text as new chapters" to "INSERT INTO refresh_result VALUES (1, 'g', 'refreshed', 'two')",
            "new chapters of a failed title" to "INSERT INTO refresh_result VALUES (1, 'g', 'source_failed', 1)",
            "new chapters of a skipped title" to "INSERT INTO refresh_result VALUES (1, 'g', 'skipped', 2)",
            "excluded missing edition" to "INSERT INTO refresh_exclusion VALUES ('missing')",
            "exclusion without an edition" to "INSERT INTO refresh_exclusion VALUES (NULL)",
            "second exclusion" to "INSERT INTO refresh_exclusion VALUES ('e')",
            "blob as exclusion" to "INSERT INTO refresh_exclusion VALUES (x'65')",
            "missing category included" to "INSERT INTO refresh_hidden_category VALUES ('missing')",
            "inclusion without a category" to "INSERT INTO refresh_hidden_category VALUES (NULL)",
            "category included twice" to "INSERT INTO refresh_hidden_category VALUES ('k')",
            "category deleted under its inclusion" to "DELETE FROM category WHERE id = 'k'",
            "unknown new chapter rule" to "INSERT INTO download_rule VALUES ('g', 0, 'download')",
            "missing new chapter rule" to "INSERT INTO download_rule VALUES ('g', 0, NULL)",
            "integer as new chapter rule" to "INSERT INTO download_rule VALUES ('g', 0, 1)",
            "edition deleted under its result" to "DELETE FROM download_rule WHERE edition_id = 'f'; DELETE FROM edition WHERE id = 'f'",
            "edition deleted under its exclusion" to "DELETE FROM refresh_result WHERE edition_id = 'e'; DELETE FROM download_rule WHERE edition_id = 'e'; DELETE FROM edition WHERE id = 'e'",
        )
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            valid.forEach(connection::execSQL)
            for ((case, sql) in invalid) {
                val failure = assertFailsWith<SQLiteException>(case) {
                    connection.execSQL("SAVEPOINT attempt")
                    try {
                        sql.split("; ").forEach(connection::execSQL)
                    } finally {
                        connection.execSQL("ROLLBACK TO attempt")
                        connection.execSQL("RELEASE attempt")
                    }
                }
                val message = failure.message.orEmpty()
                assertTrue(listOf("constraint failed", "cannot store", "datatype mismatch").any { it in message }, "$case: $message")
            }
            assertEquals(
                listOf("1|scheduled|10|20|1", "2|manual|30|30|0", "3|manual|40|NULL|0"),
                connection.rows("SELECT id, trigger, started_at, finished_at, notified FROM refresh_run ORDER BY id"),
            )
            assertEquals(4, connection.long("SELECT count(*) FROM refresh_result"))
            assertEquals(listOf("e|1|off", "f|0|queue"), connection.rows("SELECT * FROM download_rule ORDER BY edition_id"))
            connection.execSQL("UPDATE edition SET removed_at = 5 WHERE id = 'e'")
            assertEquals(1, connection.long("SELECT count(*) FROM refresh_exclusion WHERE edition_id = 'e'"))
            connection.execSQL("UPDATE category SET hidden = 0 WHERE id = 'k'")
            assertEquals(listOf("k", "m"), connection.texts("SELECT category_id FROM refresh_hidden_category ORDER BY category_id"))
            connection.execSQL("DELETE FROM edition WHERE id = 'h'")
            connection.execSQL("DELETE FROM category WHERE id = 'n'")
            connection.execSQL("DELETE FROM refresh_result WHERE run_id = 1")
            connection.execSQL("DELETE FROM refresh_run WHERE id = 1")
            connection.execSQL("INSERT INTO refresh_run (trigger, started_at, finished_at) VALUES ('scheduled', 60, 70)")
            assertEquals(4, connection.long("SELECT max(id) FROM refresh_run"))
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun schemaRejectsOfflineRowsThatBreakCopyRules() = libraryTest { path ->
        withLibrary(path) {}
        val first = "0f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0"
        val second = "1f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0"
        val third = "2f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0"
        val unused = "3f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0"
        fun copy(id: String = unused, chapter: String = "d", revision: String = "r4", state: String = "'partial'", kept: Any = 0, at: Any = 4, token: String = "NULL") =
            "INSERT INTO offline_copy (id, chapter_id, manifest_revision_id, state, kept, created_at, account_token) " +
                "VALUES ('$id', '$chapter', '$revision', $state, $kept, $at, $token)"
        val token = "0123456789abcdef".repeat(2)
        fun page(copy: String = first, revision: String = "r1", page: String = "p2", bytes: Any = 5, at: Any = 1) =
            "INSERT INTO offline_page (copy_id, manifest_revision_id, page_id, byte_count, stored_at) VALUES ('$copy', '$revision', '$page', $bytes, $at)"
        val valid = listOf(
            "INSERT INTO series (id, title) VALUES ('s', 'Series')",
            "INSERT INTO edition (id, series_id) VALUES ('e', 's')",
            "INSERT INTO chapter (id, edition_id) VALUES ('c', 'e'), ('d', 'e')",
            "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('r1', 'c', 1), ('r2', 'c', 2), ('r3', 'd', 1), ('r4', 'd', 2)",
            "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name) VALUES ('p1', 'r1', 0, '1'), ('p2', 'r1', 1, '2'), ('p3', 'r2', 0, '1'), ('p4', 'r3', 0, '1')",
            copy(first, "c", "r1", at = 1, token = "'$token'"),
            copy(second, "c", "r2", state = "'complete'", kept = 1, at = 2, token = "'unknown'"),
            copy(third, "d", "r3", state = "'releasing'", at = 3, token = "'legacy'"),
            page(page = "p1", bytes = 10),
            page(copy = second, revision = "r2", page = "p3", bytes = 1, at = 2),
        )
        val invalid = mapOf(
            "copy ID that is not a UUID" to copy(id = "copy"),
            "copy ID in upper case" to copy(id = unused.uppercase()),
            "copy ID with braces" to copy(id = "{${unused.drop(2)}}"),
            "copy ID with a dash out of place" to copy(id = unused.replaceRange(8, 10, "a-")),
            "copy ID with a dash for a digit" to copy(id = unused.replaceRange(0, 1, "-")),
            "copy ID with a NUL" to copy(id = "${unused.dropLast(1)}' || char(0) || '"),
            "copy ID taken" to copy(id = first),
            "second copy of one revision" to copy(chapter = "c", revision = "r1"),
            "revision of another chapter" to copy(chapter = "c", revision = "r3"),
            "missing revision" to copy(revision = "missing"),
            "missing chapter" to copy(chapter = "missing"),
            "unknown state" to copy(state = "'ready'"),
            "missing state" to copy(state = "NULL"),
            "kept that is neither 0 nor 1" to copy(kept = 2),
            "missing creation time" to copy(at = "NULL"),
            "empty account" to copy(token = "''"),
            "account of 31 characters" to copy(token = "'${token.drop(1)}'"),
            "account of 33 characters" to copy(token = "'${token}0'"),
            "account in upper case" to copy(token = "'${token.uppercase()}'"),
            "account with a NUL" to copy(token = "'${token.dropLast(1)}' || char(0)"),
            "account that is another word" to copy(token = "'signed_out'"),
            "account that is not text" to copy(token = "1"),
            "page kept twice in one copy" to page(page = "p1"),
            "page of another revision" to page(page = "p3"),
            "page under another revision than its copy's" to page(revision = "r2", page = "p3"),
            "page of a missing copy" to page(copy = unused),
            "missing page" to page(page = "missing"),
            "empty page" to page(bytes = 0),
            "negative size" to page(bytes = -1),
            "missing size" to page(bytes = "NULL"),
            "missing storage time" to page(at = "NULL"),
            "copy moved to another revision under its pages" to "UPDATE offline_copy SET manifest_revision_id = 'r4', chapter_id = 'd' WHERE id = '$first'",
            "copy forgotten before its pages" to "DELETE FROM offline_copy WHERE id = '$first'",
        )
        withRawConnection(path) { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            valid.forEach(connection::execSQL)
            for ((case, sql) in invalid) {
                val failure = assertFailsWith<SQLiteException>(case) { connection.execSQL(sql) }
                assertTrue("constraint failed" in failure.message.orEmpty(), "$case: ${failure.message}")
            }
            for (value in listOf("'yesterday'", "0.5")) {
                val failure = assertFailsWith<SQLiteException> { connection.execSQL("UPDATE offline_copy SET eligible_since = $value") }
                assertTrue("INTEGER column offline_copy.eligible_since" in failure.message.orEmpty(), failure.message)
            }
            connection.execSQL("UPDATE offline_copy SET eligible_since = 123 WHERE id = '$second'")
            assertEquals(123, connection.long("SELECT eligible_since FROM offline_copy WHERE id = '$second'"))
            assertEquals(listOf("$first|p1|10", "$second|p3|1"), connection.rows("SELECT copy_id, page_id, byte_count FROM offline_page ORDER BY copy_id"))
            assertEquals(listOf("partial", "complete", "releasing"), connection.texts("SELECT state FROM offline_copy ORDER BY created_at"))
            connection.execSQL("DELETE FROM offline_page WHERE copy_id = '$first'")
            connection.execSQL("DELETE FROM offline_copy WHERE id = '$first'")
            connection.execSQL(copy(first, "c", "r1"))
        }
        assertEquals(emptyList(), integrityProblems(path))
        rawExecute(path, "UPDATE offline_copy SET account_token = 'none' WHERE id = '$first'")
        assertEquals(listOf("offline_copy $first has an account without pages"), integrityProblems(path))
        rawExecute(path, "UPDATE offline_copy SET account_token = NULL WHERE id = '$first'", page(page = "p1", bytes = 10))
        assertEquals(listOf("offline_copy $first has pages without an account"), integrityProblems(path))
        rawExecute(path, "UPDATE offline_copy SET state = 'releasing' WHERE id = '$first'")
        assertEquals(emptyList(), integrityProblems(path), "a copy being deleted keeps what it had")
    }

    @Test
    fun brokenReferencesAreRefusedWithoutChangingTheFile() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.importEdition(SyntheticSeed.standard) } }
        rawExecute(path, "INSERT INTO chapter (id, edition_id) VALUES ('orphan', 'missing-edition')")

        val failure = assertFailsWith<UnsupportedLibraryDatabaseException> { LibraryDatabase.open(path, PackageFormat.Apk) }

        assertEquals("The library has 1 broken reference.", failure.message)
        withRawConnection(path) { connection ->
            assertEquals(listOf("orphan"), connection.texts("SELECT id FROM chapter WHERE edition_id = 'missing-edition'"))
        }
    }
}
