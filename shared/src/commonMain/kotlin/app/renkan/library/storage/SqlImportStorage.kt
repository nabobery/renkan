package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.activation.Sha256
import app.renkan.backup.ValidatedSearch
import app.renkan.backup.hasFreshContent
import app.renkan.backup.safeName
import app.renkan.backup.searchTupleOrder
import app.renkan.catalog.SourceId
import kotlin.time.Instant

/**
 * Whether edition `e` is in the library or was removed from it. One that was only read from a source, or
 * that a backup kept outside the other app's library, is neither. Each of its origins has to allow it.
 */
internal const val EDITION_ADDED =
    """
    (NOT EXISTS (SELECT 1 FROM remote_edition WHERE edition_id = e.id AND added = 0)
        AND NOT EXISTS (SELECT 1 FROM imported_edition WHERE edition_id = e.id AND added = 0)
        AND NOT EXISTS (SELECT 1 FROM disconnected_remote_edition WHERE edition_id = e.id AND added = 0)
        AND NOT EXISTS (SELECT 1 FROM disconnected_imported_edition WHERE edition_id = e.id AND added = 0))
    """

/** Reads what was imported within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlImportReader(private val connection: SQLiteConnection, private val requireActive: () -> Unit) : ImportReader {

    override fun isFresh(): Boolean = list(
        """
        SELECT EXISTS (SELECT 1 FROM series) OR EXISTS (SELECT 1 FROM edition) OR EXISTS (SELECT 1 FROM category)
            OR EXISTS (SELECT 1 FROM import_collection)
        """,
    ) { it.getLong(0) == 0L }.single()

    override fun receipt(id: ImportAttemptId): ImportReceipt? = receipts("WHERE r.attempt_id = ?", id.value).singleOrNull()

    override fun receipts(): List<ImportReceipt> = receipts("JOIN import_commit o ON o.attempt_id = r.attempt_id ORDER BY o.sequence DESC")

    override fun latestReceipt(): ImportReceipt? =
        receipts("WHERE r.attempt_id = (SELECT attempt_id FROM import_commit ORDER BY sequence DESC LIMIT 1)").singleOrNull()

    override fun collections(limit: Int): List<ImportedCollection> {
        require(limit >= 0)
        return list("SELECT id, format FROM import_collection ORDER BY rowid LIMIT ?", limit) { ImportedCollection(ImportCollectionId(it.getText(0)), format(it.getText(1))) }
    }

    override fun commits(after: Long, limit: Int): List<ImportCommit> {
        require(limit >= 0)
        return list(
            """
            SELECT o.sequence, r.collection_id, r.applied_at FROM import_commit o CROSS JOIN import_receipt r ON r.attempt_id = o.attempt_id
            WHERE o.sequence > ? ORDER BY o.sequence LIMIT ?
            """,
            after, limit,
        ) { ImportCommit(it.getLong(0), ImportCollectionId(it.getText(1)), Instant.fromEpochMilliseconds(it.getLong(2))) }
    }

    override fun shownTitles(collection: ImportCollectionId, maxRows: Int): Int? {
        require(maxRows >= 0)
        val rows = list(
            """
            SELECT count(*) FROM (
                SELECT 1 FROM imported_edition i LEFT JOIN edition_category m ON m.edition_id = i.edition_id WHERE i.collection_id = ? LIMIT ?
            )
            """,
            collection.value, maxRows + 1L,
        ) { it.getLong(0) }.single()
        if (rows > maxRows) return null
        return list(
            """
            SELECT count(*) FROM imported_edition i CROSS JOIN edition e ON e.id = i.edition_id
            WHERE i.collection_id = ? AND e.removed_at IS NULL
                AND NOT EXISTS (SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id WHERE m.edition_id = e.id AND k.hidden = 1)
            """,
            collection.value,
        ) { it.getLong(0).toInt() }.single()
    }

    private fun format(code: String) = ImportFormat.entries.single { it.code == code }

    private fun receipts(condition: String, vararg arguments: Any?): List<ImportReceipt> =
        list(
            """
            SELECT r.attempt_id, r.collection_id, c.format, r.content_sha256, r.adapter_version, r.app, r.applied_at, r.merge_version, r.decision_sha256
            FROM import_receipt r JOIN import_collection c ON c.id = r.collection_id $condition
            """,
            *arguments,
        ) { row ->
            val attempt = ImportAttempt(
                id = ImportAttemptId(row.getText(0)),
                collection = ImportCollectionId(row.getText(1)),
                format = format(row.getText(2)),
                sha256 = Sha256(row.getText(3)),
                adapterVersion = row.getLong(4).toInt(),
                app = row.textOrNull(5),
                groups = groups(row.getText(0)),
                decisions = if (row.isNull(7)) null else MergeDecisionDigest(row.getLong(7).toInt(), Sha256(row.getText(8))),
            )
            ImportReceipt(attempt, Instant.fromEpochMilliseconds(row.getLong(6)), counts(row.getText(0)))
        }

    private fun groups(attempt: String): Set<ImportGroup> =
        list("SELECT name FROM import_receipt_group WHERE attempt_id = ?", attempt) { row -> ImportGroup.entries.single { it.code == row.getText(0) } }.toSet()

    private fun counts(attempt: String): ImportCounts =
        list("SELECT record, outcome, count FROM import_receipt_count WHERE attempt_id = ?", attempt) { row ->
            Triple(ImportRecord.entries.single { it.code == row.getText(0) }, ImportOutcome.entries.single { it.code == row.getText(1) }, row.getLong(2).toInt())
        }.groupBy({ it.first }, { it.second to it.third }).mapValues { it.value.toMap() }

    override fun title(editionId: EditionId): ImportedTitle? {
        val texts = list("SELECT kind, value FROM imported_edition_text WHERE edition_id = ? ORDER BY position", editionId.value) { it.getText(0) to it.getText(1) }
            .groupBy({ it.first }, { it.second })
        return list(
            """
            SELECT e.collection_id, s.label, e.added, e.source_key, e.series_key, e.in_library, e.title, e.artist, e.author, e.description, e.status, e.notes,
                e.added_at_ms, e.membership_changed_at_s, e.changed_at_s, e.legacy_viewer, e.viewer_flags, e.chapter_flags, e.update_strategy, e.has_details
            FROM imported_edition e JOIN imported_source s ON s.collection_id = e.collection_id AND s.source_key = e.source_key
            WHERE e.edition_id = ?
            """,
            editionId.value,
        ) {
            ImportedTitle(
                editionId, ImportCollectionId(it.getText(0)), it.textOrNull(1), added = it.getLong(2) == 1L,
                ImportedTitleFacts(
                    sourceKey = it.getText(3),
                    seriesKey = it.getText(4),
                    isInLibrary = it.booleanOrNull(5),
                    title = it.textOrNull(6),
                    artist = it.textOrNull(7),
                    author = it.textOrNull(8),
                    description = it.textOrNull(9),
                    genres = texts[GENRE].orEmpty(),
                    status = it.longOrNull(10)?.toInt(),
                    notes = it.textOrNull(11),
                    addedAtMilliseconds = it.longOrNull(12),
                    membershipChangedAtSeconds = it.longOrNull(13),
                    changedAtSeconds = it.longOrNull(14),
                    legacyViewer = it.longOrNull(15)?.toInt(),
                    viewerFlags = it.longOrNull(16)?.toInt(),
                    chapterFlags = it.longOrNull(17)?.toInt(),
                    updateStrategy = it.longOrNull(18)?.toInt(),
                    excludedTranslators = texts[EXCLUDED_TRANSLATOR].orEmpty(),
                    hasDetails = it.booleanOrNull(19),
                ),
            )
        }.singleOrNull()
    }

    override fun chapters(editionId: EditionId): List<ImportedChapter> = importedChapters("i.edition_id = ? ORDER BY i.position", editionId.value)

    override fun importedLink(editionId: EditionId): SourceLink? = list(
        """
        SELECT m.source_instance_id, i.collection_id, m.series_key, m.edition_key
        FROM imported_edition i JOIN remote_edition m ON m.edition_id = i.edition_id
        WHERE i.edition_id = ?
        """,
        editionId.value,
    ) {
        SourceLink(editionId, SourceInstanceId(it.getText(0)), ImportCollectionId(it.getText(1)), it.getText(2), it.textOrNull(3))
    }.singleOrNull()

    override fun collectionSource(collection: ImportCollectionId): SourceInstanceId? {
        val found = list(
            """
            SELECT DISTINCT m.source_instance_id FROM imported_edition i JOIN remote_edition m ON m.edition_id = i.edition_id
            WHERE i.collection_id = ? LIMIT 2
            """,
            collection.value,
        ) { SourceInstanceId(it.getText(0)) }
        if (found.size > 1) throw LibraryStaleStateException("The titles of the collection follow different sources.")
        return found.singleOrNull()
    }

    override fun followedSource(editionId: EditionId): SourceInstanceId? = list(
        """
        SELECT (SELECT y.source_instance_id FROM imported_edition x JOIN remote_edition y ON y.edition_id = x.edition_id
                WHERE x.collection_id = i.collection_id LIMIT 1)
        FROM imported_edition i WHERE i.edition_id = ?
        """,
        editionId.value,
    ) { it.textOrNull(0)?.let(::SourceInstanceId) }.singleOrNull()

    override fun collectionOf(editionId: EditionId): ImportedCollectionFacts? = list(
        """
        WITH firsts AS (
            SELECT r.collection_id AS collection_id, min(o.sequence) AS sequence
            FROM import_receipt r JOIN import_commit o ON o.attempt_id = r.attempt_id GROUP BY r.collection_id
        ), numbered AS (
            SELECT a.collection_id,
                (SELECT count(*) FROM firsts b WHERE b.sequence < a.sequence) + 1 AS number
            FROM firsts a
        ), first_day AS (
            SELECT r.collection_id AS collection_id, r.applied_at AS applied_at
            FROM import_receipt r JOIN import_commit o ON o.attempt_id = r.attempt_id
            JOIN firsts f ON f.collection_id = r.collection_id AND f.sequence = o.sequence
        )
        SELECT i.collection_id, s.title, n.number, d.applied_at,
            (SELECT y.source_instance_id FROM imported_edition x JOIN remote_edition y ON y.edition_id = x.edition_id
             WHERE x.collection_id = i.collection_id LIMIT 1)
        FROM imported_edition i
        JOIN edition e ON e.id = i.edition_id
        JOIN series s ON s.id = e.series_id
        JOIN numbered n ON n.collection_id = i.collection_id
        JOIN first_day d ON d.collection_id = i.collection_id
        WHERE i.edition_id = ?
        """,
        editionId.value,
    ) {
        ImportedCollectionFacts(
            editionId, it.getText(1), ImportCollectionId(it.getText(0)), it.getLong(2).toInt(),
            Instant.fromEpochMilliseconds(it.getLong(3)), it.textOrNull(4)?.let(::SourceInstanceId),
        )
    }.singleOrNull()

    override fun seriesMatches(source: SourceInstanceId, seriesKey: String): List<ImportedSeriesMatch> {
        // The text the import stored has to be the one this ID writes, so it is compared as text.
        val sourceId = list("SELECT source_id FROM source_instance WHERE id = ?", source.value) { SourceId(it.getLong(0)) }.singleOrNull()
            ?: return emptyList()
        return list(
            """
            WITH firsts AS (
                SELECT r.collection_id AS collection_id, min(o.sequence) AS sequence
                FROM import_receipt r JOIN import_commit o ON o.attempt_id = r.attempt_id GROUP BY r.collection_id
            ), numbered AS (
                SELECT a.collection_id,
                    (SELECT count(*) FROM firsts b WHERE b.sequence < a.sequence) + 1 AS number
                FROM firsts a
            ), first_day AS (
                SELECT r.collection_id AS collection_id, r.applied_at AS applied_at
                FROM import_receipt r JOIN import_commit o ON o.attempt_id = r.attempt_id
                JOIN firsts f ON f.collection_id = r.collection_id AND f.sequence = o.sequence
            )
            SELECT i.edition_id, i.collection_id, n.number, d.applied_at
            FROM imported_edition i
            JOIN import_collection c ON c.id = i.collection_id AND c.format = ?
            JOIN edition e ON e.id = i.edition_id AND e.removed_at IS NULL
            JOIN numbered n ON n.collection_id = i.collection_id
            JOIN first_day d ON d.collection_id = i.collection_id
            WHERE i.series_key = ? AND i.source_key = ?
                AND NOT EXISTS (SELECT 1 FROM edition_category x JOIN category k ON k.id = x.category_id
                    WHERE x.edition_id = e.id AND k.hidden = 1)
                AND NOT EXISTS (SELECT 1 FROM remote_edition o WHERE o.source_instance_id = ? AND o.series_key = i.series_key)
                AND NOT EXISTS (SELECT 1 FROM local_file_binding b WHERE b.edition_id = e.id
                    OR EXISTS (SELECT 1 FROM chapter g WHERE g.id = b.chapter_id AND g.edition_id = e.id))
                AND (NOT EXISTS (SELECT 1 FROM imported_edition x JOIN remote_edition y ON y.edition_id = x.edition_id
                        WHERE x.collection_id = i.collection_id)
                    OR EXISTS (SELECT 1 FROM imported_edition x JOIN remote_edition y ON y.edition_id = x.edition_id
                        WHERE x.collection_id = i.collection_id AND y.source_instance_id = ?))
            ORDER BY n.number
            """,
            ImportFormat.Android.code, seriesKey, sourceId.toString(), source.value, source.value,
        ) { ImportedSeriesMatch(EditionId(it.getText(0)), ImportCollectionId(it.getText(1)), it.getLong(2).toInt(), Instant.fromEpochMilliseconds(it.getLong(3))) }
    }

    protected fun importedChapters(condition: String, argument: String): List<ImportedChapter> =
        list(
            """
            SELECT i.chapter_id, i.position, i.chapter_key, i.name, i.number_bits, i.source_order, i.fetched_at_ms, i.uploaded_at_ms, i.changed_at_s,
                i.read, i.bookmarked, i.last_page, i.read_at, i.read_duration_ms, i.generation = ifnull(p.generation, 0), i.translation
            FROM imported_chapter i LEFT JOIN reading_progress p ON p.chapter_id = i.chapter_id WHERE $condition
            """,
            argument,
        ) {
            val reading = ImportedReadingFacts(it.booleanOrNull(9), it.booleanOrNull(10), it.longOrNull(11))
            ImportedChapter(
                ChapterId(it.getText(0)), it.getLong(1).toInt(),
                ImportedChapterFacts(
                    key = it.getText(2),
                    name = it.textOrNull(3),
                    translation = it.textOrNull(15),
                    number = it.longOrNull(4)?.let { bits -> Float.fromBits(bits.toInt()) },
                    order = it.longOrNull(5),
                    fetchedAtMilliseconds = it.longOrNull(6),
                    uploadedAtMilliseconds = it.longOrNull(7),
                    changedAtSeconds = it.longOrNull(8),
                    reading = reading.takeIf { facts -> facts != ImportedReadingFacts() },
                    history = it.longOrNull(12)?.let { readAt -> ImportedHistoryFacts(readAt, it.longOrNull(13)) },
                ),
                hasActiveClaim = reading.isClaim && it.getLong(14) == 1L,
            )
        }

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    private fun SQLiteStatement.longOrNull(column: Int): Long? = if (isNull(column)) null else getLong(column)

    private fun SQLiteStatement.booleanOrNull(column: Int): Boolean? = longOrNull(column)?.let { it == 1L }
}

/** Uses [library] for what an import shares with every other write: category names, bookmarks and progress. */
internal class SqlImportWriter(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
    private val guard: WriteGuard,
    private val library: LibraryWriter,
) : SqlImportReader(connection, requireActive), ImportWriter {

    override fun restoreFresh(attempt: ImportAttempt, restore: FreshRestore, at: Instant): ImportReceipt = guard.run {
        require(attempt.decisions == null) { "A fresh import has no merge decisions." }
        val applied = receipt(attempt.id)
        when {
            applied == null -> apply(attempt, restore, at)
            applied.attempt == attempt -> applied
            else -> throw ImportAttemptMismatchException()
        }
    }

    private fun apply(requested: ImportAttempt, restore: FreshRestore, at: Instant): ImportReceipt {
        if (!isFresh()) throw LibraryNotEmptyException()
        // Reading the titles runs the caller's code, which must not change what was confirmed.
        val attempt = requested.copy(groups = requested.groups.toSet())
        val counts = restore.counts.mapValues { it.value.toMap() }

        SqlImportRows(connection, requireActive, library, attempt.collection).use { rows ->
            rows.storeCollection(attempt.format)
            val stored = FreshImport(attempt, restore, rows).store()
            if (!hasFreshContent(stored[ImportRecord.Title] ?: 0, stored[ImportRecord.Nonmember] ?: 0, stored[ImportRecord.Category] ?: 0)) {
                throw NothingToImportException()
            }
            val confirmed = counts.mapValues { (_, outcomes) -> outcomes[ImportOutcome.Stored] ?: 0 }.filterValues { it != 0 }
            check(stored == confirmed) { "The import would store $stored instead of $confirmed." }
            rows.storeReceipt(attempt, counts, at)
        }
        return checkNotNull(receipt(attempt.id))
    }

    /** The rows of one import, and how many there are of each kind. */
    private inner class FreshImport(private val attempt: ImportAttempt, private val restore: FreshRestore, private val rows: SqlImportRows) {
        private val stored = HashMap<ImportRecord, Int>()
        private val knownSources = HashSet<String>()
        private val labels = restore.sourceLabels.toMap()
        private val searches = restore.searches.sortedWith(searchTupleOrder)

        fun store(): Map<ImportRecord, Int> {
            for (i in 1 until searches.size) {
                require(searchTupleOrder.compare(searches[i - 1], searches[i]) != 0) { "The import repeats a saved search." }
            }
            if (restore.categories.isNotEmpty()) requireGroup(ImportGroup.Categories)
            // Categories are listed in the order they were created. A missing order means 0 there.
            val categories = restore.categories.withIndex().sortedBy { it.value.order ?: 0 }.associate { it.index to store(it.value) }
            for (title in restore.titles) store(title, title.categories.map(categories::getValue))
            for (search in searches) storeSearch(search)
            showLabels()
            return stored
        }

        private fun storeSource(key: String) {
            if (knownSources.add(key)) rows.storeSource(key, labels[key]?.takeIf { it.safeName() }, isShown = false)
        }

        /** Lets a label show once a title that shows has its source. A search or a hidden title is not enough. */
        private fun showLabels() = execute(
            """
            UPDATE imported_source SET shown_label = label WHERE collection_id = ? AND label IS NOT NULL AND EXISTS (
                SELECT 1 FROM imported_edition i WHERE i.collection_id = imported_source.collection_id AND i.source_key = imported_source.source_key
                    AND NOT EXISTS (SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id WHERE m.edition_id = i.edition_id AND k.hidden = 1)
            )
            """,
            attempt.collection.value,
        )

        private fun storeSearch(search: ValidatedSearch) {
            requireGroup(ImportGroup.SavedSearches)
            storeSource(search.sourceKey)
            rows.storeSearch(search)
            count(ImportRecord.SavedSearch)
        }

        private fun store(category: ImportedCategoryFacts): StoredCategory = rows.createCategory(category, category.name).also { count(ImportRecord.Category) }

        private fun store(title: TitleRestore, categories: List<StoredCategory>) {
            requireGroup(ImportGroup.Titles)
            check(!title.mustStayHidden || categories.any { it.isHidden }) { "A title hidden in the other app would be shown." }
            storeSource(title.facts.sourceKey)
            val edition = rows.storeTitle(title.facts, title.shownTitle, title.added)
            count(if (title.added) ImportRecord.Title else ImportRecord.Nonmember)
            for (category in categories) {
                rows.fileTitle(edition, category)
                count(ImportRecord.Assignment)
            }
            title.chapters.sortedByDescending { it.facts.order ?: 0 }.forEachIndexed { position, chapter -> store(edition, position, chapter) }
        }

        private fun store(edition: EditionId, position: Int, chapter: ChapterRestore) {
            val reading = chapter.facts.reading
            if (reading != null) requireGroup(ImportGroup.Reading)
            if (chapter.facts.history != null) requireGroup(ImportGroup.History)
            rows.storeChapter(edition, position, chapter)
            count(ImportRecord.Chapter)
            if (reading?.isBookmarked == true || reading?.isClaim == true) count(ImportRecord.Reading)
            if (chapter.facts.history != null) count(ImportRecord.History)
        }

        private fun requireGroup(group: ImportGroup) = require(group in attempt.groups) { "The import has records of $group, which was not chosen." }

        private fun count(record: ImportRecord) {
            stored[record] = (stored[record] ?: 0) + 1
        }
    }

    override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?) = guard.run {
        val shown = list(
            """
            SELECT 1 FROM imported_edition i JOIN edition e ON e.id = i.edition_id
            WHERE i.edition_id = ? AND $OUTSIDE AND ${outsideVisibility(hiddenCategory)}
            """,
            *listOfNotNull(editionId.value, hiddenCategory?.value).toTypedArray(),
        ) { true }
        if (shown.isEmpty()) throw LibraryStaleStateException("The title is not outside the library as the listing showed it.")
        execute("UPDATE imported_edition SET added = 1 WHERE edition_id = ?", editionId.value)
        execute("UPDATE remote_edition SET added = 1 WHERE edition_id = ?", editionId.value)
    }

    override fun discardReading(chapterId: ChapterId, expectedGeneration: Long): ReadingProgress = guard.run {
        if (library.readingProgress(chapterId).generation != expectedGeneration) throw ReadingStateResetException("The chapter's reading state was started over.")
        if (importedChapters("i.chapter_id = ?", chapterId.value).none { it.hasActiveClaim }) throw LibraryStaleStateException("The chapter has no claim to discard.")
        if (library.manifestRevisions(chapterId).isNotEmpty()) throw LibraryStaleStateException("The chapter has pages.")
        val generation = expectedGeneration + 1
        execute(
            "INSERT INTO reading_progress (chapter_id, generation) VALUES (?, ?) ON CONFLICT (chapter_id) DO UPDATE SET generation = excluded.generation",
            chapterId.value, generation,
        )
        ReadingProgress(chapterId, generation, null, null, null)
    }

    private fun execute(sql: String, vararg arguments: Any?) {
        list(sql, *arguments) {}
    }
}
