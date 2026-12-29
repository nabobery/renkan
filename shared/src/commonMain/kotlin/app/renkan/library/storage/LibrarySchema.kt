package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal object LibrarySchema {

    const val VERSION = 24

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
        // Extension repositories the person added, the last catalog each one published, the other
        // origins each may be fetched from, and which languages and content to list. A source ID is
        // unique within one repository only, and never refers to a series or a chapter.
        listOf(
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
        ),
        // The versions of extension packages that may run, each with the approval it runs under, and
        // the candidate whose code may be running. Removing a repository ends its approvals but
        // keeps the record of what was active. It deletes its probes, so a late result finds none.
        listOf(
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
        ),
        // Sources the person configured, and the editions and chapters added from them by the keys
        // each source gives them. Keys are unique within one source instance only. Removing a
        // repository disconnects its sources and keeps everything added from them. A source's
        // connected_repository_id, extension and runtime are its repository, and the digests of the
        // extension version and the Keiyoushi Runtime it could use, when its connection last grew.
        // An edition that is not added was only read: it has reading state and is not in the library.
        listOf(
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
        ),
        // The groups behind a chapter one by one, since a source may need them to find its pages and
        // a name may hold a comma. Earlier versions only kept the text shown for them.
        // Saved searches belong to one source instance. A filter is named by the steps that lead to
        // it, and its value is kept as chosen, so one the source no longer has is told apart.
        listOf(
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
        ),
        // The sites a person let a website source use, each an exact scheme, host and port.
        listOf(
            """
            CREATE TABLE source_origin (
                source_instance_id TEXT NOT NULL REFERENCES source_instance (id),
                origin TEXT NOT NULL CHECK (origin GLOB 'http*://?*' AND substr(origin, instr(origin, '://') + 3) NOT GLOB '*[^a-z0-9._:-]*'),
                PRIMARY KEY (source_instance_id, origin)
            ) STRICT
            """,
        ),
        // What an import kept of a backup from another app. A collection is one library or profile of that
        // app. A source is named as the app names it, which connects nothing. The imported tables hold what
        // the file said: null is a value it left out or a group that was not chosen, which the receipt tells.
        // number_bits are those of a 32-bit float, since SQLite stores a NaN as null. last_page is as stored,
        // also when it is 0 or negative, and the collection's format says where it counts from. category_id
        // is the category made from an imported one, until the person deletes that. Both sides of an
        // assignment share its collection. length, GLOB and the driver on iOS stop at a NUL, so keys refuse one.
        listOf(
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
        ),
        listOf(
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
        ),
        // Merges into a collection. decision_sha256 stands for what the person agreed to under merge_version of the
        // rules. import_commit orders the receipts, since neither a clock nor a row ID does. shown_label is the stored
        // label once a title that may be shown had it, and any other text ends that permission.
        listOf(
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
        ),
        // An origin is an opaque group within a copy. Series, remote sources and imported sources
        // have separate namespaces. None is a key that can be used to contact a source.
        listOf(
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
        ),
        // The live keys stay in remote_edition. Keep the original grouping with still-disconnected
        // titles and inactive searches when a later copy is made.
        listOf(
            """
            CREATE TABLE reconnected_edition (
                edition_id TEXT NOT NULL PRIMARY KEY REFERENCES remote_edition (edition_id),
                origin INTEGER NOT NULL
            ) STRICT
            """,
            "CREATE INDEX reconnected_origin ON reconnected_edition (origin)",
        ),
        // Downloaded chapters, on this device only. A copy is of one revision and is named by its own ID,
        // which names its folder. Its pages can only be pages of that revision. Rows decide which files
        // are kept, and a copy being deleted is released before its rows go. See ADR 0029.
        listOf(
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
        ),
        // Chapters the person or a rule asked to download, on this device only. Each request has an ID
        // of its own, so a request that was cancelled and asked for again is not the same one. Positions
        // may repeat while they shift, and the order of asking breaks ties. Every state but queued says
        // why, in a fixed set of words. See ADR 0030.
        listOf(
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
        ),
        // Settings of this device, and titles that download on unmetered networks only. The writer checks the
        // keys, so later settings need no new table. Neither table is backed up. See ADR 0031.
        listOf(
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
        ),
        // Refreshing the library, on this device only. A run is finished or not, and is notified only once
        // finished. Each title gets one result per run in a fixed set of words. Finishing a run deletes the
        // runs before it, so the latest finished run and the unfinished one stay. See ADR 0035.
        listOf(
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
            // An unfinished run is never notified, so this admits one unfinished run at a time.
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
        ),
        // The account a copy's pages were downloaded as, which the copy gets with its first page and loses with its last.
        // Copies that have pages now were downloaded as an account nobody knows, and copies being deleted have none.
        listOf(
            """
            ALTER TABLE offline_copy ADD COLUMN account_token TEXT CHECK (account_token IN ('legacy', 'unknown', 'none')
                OR (length(CAST(account_token AS BLOB)) = 32 AND instr(account_token, char(0)) = 0 AND account_token NOT GLOB '*[^0-9a-f]*'))
            """,
            """
            UPDATE offline_copy SET account_token = 'unknown'
            WHERE state <> 'releasing' AND EXISTS (SELECT 1 FROM offline_page p WHERE p.copy_id = offline_copy.id)
            """,
        ),
        listOf(
            "ALTER TABLE offline_copy ADD COLUMN eligible_since INTEGER",
            "ALTER TABLE chapter_completion ADD COLUMN rereading INTEGER NOT NULL DEFAULT 0 CHECK (rereading IN (0, 1))",
        ),
        // The layout a person chose for an edition's chapters, on this device only and never backed up. A continuous
        // column reads top to bottom. Like the edition's other rows, deleting an edition that has one is refused. See ADR 0044.
        listOf(
            """
            CREATE TABLE edition_reading_layout (
                edition_id TEXT NOT NULL PRIMARY KEY REFERENCES edition (id),
                mode TEXT NOT NULL,
                direction TEXT NOT NULL,
                CHECK ((mode = 'continuous' AND direction = 'top_to_bottom')
                    OR (mode IN ('single_page', 'two_pages') AND direction IN ('left_to_right', 'right_to_left', 'top_to_bottom')))
            ) STRICT
            """,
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
