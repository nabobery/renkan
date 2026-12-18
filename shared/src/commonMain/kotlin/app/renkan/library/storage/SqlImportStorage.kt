package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.activation.Sha256
import app.renkan.backup.ValidatedSearch
import app.renkan.backup.hasFreshContent
import app.renkan.backup.safeName
import app.renkan.backup.searchTupleOrder
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Whether edition `e` is in the library or was removed from it. One that was only read from a source, or
 * that a backup kept outside the other app's library, is neither. Each of its origins has to allow it.
 */
internal const val EDITION_ADDED =
    """
    (NOT EXISTS (SELECT 1 FROM remote_edition WHERE edition_id = e.id AND added = 0)
        AND NOT EXISTS (SELECT 1 FROM imported_edition WHERE edition_id = e.id AND added = 0))
    """

private const val GENRE = "genre"
private const val EXCLUDED_TRANSLATOR = "excluded_translator"

/** Reads what was imported within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlImportReader(private val connection: SQLiteConnection, private val requireActive: () -> Unit) : ImportReader {

    override fun isFresh(): Boolean = list(
        """
        SELECT EXISTS (SELECT 1 FROM series) OR EXISTS (SELECT 1 FROM edition) OR EXISTS (SELECT 1 FROM category)
            OR EXISTS (SELECT 1 FROM import_collection)
        """,
    ) { it.getLong(0) == 0L }.single()

    override fun receipt(id: ImportAttemptId): ImportReceipt? = receipts("WHERE r.attempt_id = ?", id.value).singleOrNull()

    override fun receipts(): List<ImportReceipt> = receipts("ORDER BY r.applied_at DESC, r.rowid DESC")

    private fun receipts(condition: String, vararg arguments: Any?): List<ImportReceipt> =
        list(
            """
            SELECT r.attempt_id, r.collection_id, c.format, r.content_sha256, r.adapter_version, r.app, r.applied_at
            FROM import_receipt r JOIN import_collection c ON c.id = r.collection_id $condition
            """,
            *arguments,
        ) { row ->
            val attempt = ImportAttempt(
                id = ImportAttemptId(row.getText(0)),
                collection = ImportCollectionId(row.getText(1)),
                format = ImportFormat.entries.single { it.code == row.getText(2) },
                sha256 = Sha256(row.getText(3)),
                adapterVersion = row.getLong(4).toInt(),
                app = row.textOrNull(5),
                groups = groups(row.getText(0)),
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
    connection: SQLiteConnection,
    requireActive: () -> Unit,
    private val guard: WriteGuard,
    private val library: LibraryWriter,
) : SqlImportReader(connection, requireActive), ImportWriter {

    override fun restoreFresh(attempt: ImportAttempt, restore: FreshRestore, at: Instant): ImportReceipt = guard.run {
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

        execute("INSERT INTO import_collection (id, format) VALUES (?, ?)", attempt.collection.value, attempt.format.code)
        val stored = FreshImport(attempt, restore).store()
        if (!hasFreshContent(stored[ImportRecord.Title] ?: 0, stored[ImportRecord.Nonmember] ?: 0, stored[ImportRecord.Category] ?: 0)) {
            throw NothingToImportException()
        }
        val confirmed = counts.mapValues { (_, outcomes) -> outcomes[ImportOutcome.Stored] ?: 0 }.filterValues { it != 0 }
        check(stored == confirmed) { "The import would store $stored instead of $confirmed." }
        storeReceipt(attempt, counts, at)
        return checkNotNull(receipt(attempt.id))
    }

    /** The rows of one import, and how many there are of each kind. */
    private inner class FreshImport(private val attempt: ImportAttempt, private val restore: FreshRestore) {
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
            return stored
        }

        private fun storeSource(key: String) {
            if (!knownSources.add(key)) return
            val label = labels[key]?.takeIf { it.safeName() }
            execute("INSERT INTO imported_source (collection_id, source_key, label) VALUES (?, ?, ?)", attempt.collection.value, key, label)
        }

        private fun storeSearch(search: ValidatedSearch) {
            requireGroup(ImportGroup.SavedSearches)
            storeSource(search.sourceKey)
            execute(
                """
                INSERT INTO imported_saved_search (id, collection_id, source_key, source_written, name, query, filters)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                newId(), attempt.collection.value, search.sourceKey, search.sourceWritten.toLong(), search.name, search.query, search.filters,
            )
            count(ImportRecord.SavedSearch)
        }

        private fun store(category: ImportedCategoryFacts): StoredCategory {
            val isHidden = category.isHidden == true
            val live = try {
                library.createCategory(category.name)
            } catch (_: CategoryNameTakenException) {
                // Its message has the name, which nothing about an import may repeat.
                error("The library can't tell two categories of the import apart.")
            }
            if (isHidden) library.setCategoryHidden(live, true)
            val id = newId()
            execute(
                """
                INSERT INTO imported_category (id, collection_id, category_id, name, source_order, source_category_id, flags, hidden)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, attempt.collection.value, live.value, category.name, category.order, category.id, category.flags, category.isHidden.toLong(),
            )
            count(ImportRecord.Category)
            return StoredCategory(id, live, isHidden)
        }

        private fun store(title: TitleRestore, categories: List<StoredCategory>) {
            requireGroup(ImportGroup.Titles)
            check(!title.mustStayHidden || categories.any { it.isHidden }) { "A title hidden in the other app would be shown." }
            val facts = title.facts
            storeSource(facts.sourceKey)
            val seriesId = newId()
            val editionId = newId()
            execute("INSERT INTO series (id, title) VALUES (?, ?)", seriesId, title.shownTitle)
            execute("INSERT INTO edition (id, series_id) VALUES (?, ?)", editionId, seriesId)
            execute(
                """
                INSERT INTO imported_edition (
                    edition_id, collection_id, source_key, series_key, added, in_library, title, artist, author, description, status, notes,
                    added_at_ms, membership_changed_at_s, changed_at_s, legacy_viewer, viewer_flags, chapter_flags, update_strategy, has_details
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                editionId, attempt.collection.value, facts.sourceKey, facts.seriesKey, title.added.toLong(), facts.isInLibrary.toLong(),
                facts.title, facts.artist, facts.author, facts.description, facts.status, facts.notes,
                facts.addedAtMilliseconds, facts.membershipChangedAtSeconds, facts.changedAtSeconds,
                facts.legacyViewer, facts.viewerFlags, facts.chapterFlags, facts.updateStrategy, facts.hasDetails.toLong(),
            )
            count(if (title.added) ImportRecord.Title else ImportRecord.Nonmember)
            storeTexts(editionId, GENRE, facts.genres)
            storeTexts(editionId, EXCLUDED_TRANSLATOR, facts.excludedTranslators)
            for (category in categories) {
                // Not through setCategoryMembership, which refuses a title outside the library. This says who may see it.
                execute("INSERT INTO edition_category (edition_id, category_id) VALUES (?, ?)", editionId, category.live.value)
                execute(
                    "INSERT INTO imported_edition_category (collection_id, edition_id, imported_category_id) VALUES (?, ?, ?)",
                    attempt.collection.value, editionId, category.id,
                )
                count(ImportRecord.Assignment)
            }
            title.chapters.sortedByDescending { it.facts.order ?: 0 }.forEachIndexed { position, chapter -> store(editionId, position, chapter) }
        }

        private fun storeTexts(editionId: String, kind: String, values: List<String>) = values.forEachIndexed { position, value ->
            requireWholeText(value, "Text of a title")
            execute("INSERT INTO imported_edition_text (edition_id, kind, position, value) VALUES (?, ?, ?, ?)", editionId, kind, position, value)
        }

        private fun store(editionId: String, position: Int, chapter: ChapterRestore) {
            val facts = chapter.facts
            val reading = facts.reading
            val history = facts.history
            if (reading != null) requireGroup(ImportGroup.Reading)
            if (history != null) requireGroup(ImportGroup.History)
            val chapterId = newId()
            execute("INSERT INTO chapter (id, edition_id, number, translation) VALUES (?, ?, ?, ?)", chapterId, editionId, chapter.shownNumber, chapter.shownTranslation)
            execute(
                """
                INSERT INTO imported_chapter (
                    chapter_id, edition_id, chapter_key, position, source_order, name, translation, number_bits, fetched_at_ms, uploaded_at_ms, changed_at_s,
                    generation, read, bookmarked, last_page, read_at, read_duration_ms
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?)
                """,
                chapterId, editionId, facts.key, position, facts.order, facts.name, facts.translation, facts.number?.toRawBits(),
                facts.fetchedAtMilliseconds, facts.uploadedAtMilliseconds, facts.changedAtSeconds,
                reading?.isRead.toLong(), reading?.isBookmarked.toLong(), reading?.lastPage, history?.readAtMilliseconds, history?.durationMilliseconds,
            )
            count(ImportRecord.Chapter)
            val isBookmarked = reading?.isBookmarked == true
            if (isBookmarked) library.setBookmark(ChapterId(chapterId), true)
            if (isBookmarked || reading?.isClaim == true) count(ImportRecord.Reading)
            if (history != null) count(ImportRecord.History)
        }

        private fun requireGroup(group: ImportGroup) = require(group in attempt.groups) { "The import has records of $group, which was not chosen." }

        private fun count(record: ImportRecord) {
            stored[record] = (stored[record] ?: 0) + 1
        }
    }

    private class StoredCategory(val id: String, val live: CategoryId, val isHidden: Boolean)

    private fun storeReceipt(attempt: ImportAttempt, counts: ImportCounts, at: Instant) {
        execute(
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, app, applied_at) VALUES (?, ?, ?, ?, ?, ?)",
            attempt.id.value, attempt.collection.value, attempt.sha256.hex, attempt.adapterVersion, attempt.app, at.toEpochMilliseconds(),
        )
        for (group in attempt.groups) execute("INSERT INTO import_receipt_group (attempt_id, name) VALUES (?, ?)", attempt.id.value, group.code)
        for ((record, outcomes) in counts) for ((outcome, count) in outcomes) {
            execute("INSERT INTO import_receipt_count (attempt_id, record, outcome, count) VALUES (?, ?, ?, ?)", attempt.id.value, record.code, outcome.code, count)
        }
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

    private fun Boolean?.toLong(): Long? = this?.let { if (it) 1 else 0 }

    private fun newId(): String = Uuid.random().toString()
}
