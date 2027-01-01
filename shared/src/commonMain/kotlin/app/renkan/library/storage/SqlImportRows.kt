package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.backup.ValidatedSearch
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal const val GENRE = "genre"
internal const val EXCLUDED_TRANSLATOR = "excluded_translator"

/** A category of an import: [id] of its record and the library's own that titles are filed under. */
internal class StoredCategory(val id: String, val live: CategoryId, val isHidden: Boolean)

/**
 * Stores single records of one import into [collection], the same way whether it is the first or a merge. Uses
 * [library] for what an import shares with every other write. Each change is prepared once and kept until [close],
 * which the write must call before its transaction ends.
 */
internal class SqlImportRows(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
    private val library: LibraryWriter,
    private val collection: ImportCollectionId,
) : AutoCloseable {
    private val changes = HashMap<String, SQLiteStatement>()

    fun storeCollection(format: ImportFormat) = executeOne("INSERT INTO import_collection (id, format) VALUES (?, ?)", collection.value, format.code)

    /** With [isShown], a title that may be shown came with [label]. */
    fun storeSource(key: String, label: String?, isShown: Boolean) = executeOne(
        "INSERT INTO imported_source (collection_id, source_key, label, shown_label) VALUES (?, ?, ?, ?)", collection.value, key, label, label.takeIf { isShown },
    )

    fun storeSearch(search: ValidatedSearch) = executeOne(
        """
        INSERT INTO imported_saved_search (id, collection_id, source_key, source_written, name, query, filters)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """,
        newId(), collection.value, search.sourceKey, search.sourceWritten.toLong(), search.name, search.query, search.filters,
    )

    /** Adds a category called [name] to the library for [facts]. */
    fun createCategory(facts: ImportedCategoryFacts, name: String): StoredCategory {
        val isHidden = facts.isHidden == true
        val live = try {
            library.createCategory(name)
        } catch (_: CategoryNameTakenException) {
            // Its message has the name, which nothing about an import may repeat.
            error("The library can't tell two categories of the import apart.")
        }
        if (isHidden) library.setCategoryHidden(live, true)
        val isStored = list("SELECT name = ? AND hidden = ? FROM category WHERE id = ?", name.trim(), isHidden.toLong(), live.value) { it.getLong(0) == 1L }.singleOrNull()
        check(isStored == true) { "The library didn't keep a category." }
        return storeCategory(facts, live)
    }

    /** Records [facts] as the origin of the library's category [live]. */
    fun storeCategory(facts: ImportedCategoryFacts, live: CategoryId): StoredCategory {
        val id = newId()
        executeOne(
            """
            INSERT INTO imported_category (id, collection_id, category_id, name, source_order, source_category_id, flags, hidden)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, collection.value, live.value, facts.name, facts.order, facts.id, facts.flags, facts.isHidden.toLong(),
        )
        return StoredCategory(id, live, facts.isHidden == true)
    }

    fun storeTitle(facts: ImportedTitleFacts, shownTitle: String, added: Boolean): EditionId {
        val seriesId = newId()
        val edition = EditionId(newId())
        executeOne("INSERT INTO series (id, title) VALUES (?, ?)", seriesId, shownTitle)
        executeOne("INSERT INTO edition (id, series_id) VALUES (?, ?)", edition.value, seriesId)
        executeOne(
            """
            INSERT INTO imported_edition (
                edition_id, collection_id, source_key, series_key, added, in_library, title, artist, author, description, status, notes,
                added_at_ms, membership_changed_at_s, changed_at_s, legacy_viewer, viewer_flags, chapter_flags, update_strategy, has_details
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            edition.value, collection.value, facts.sourceKey, facts.seriesKey, added.toLong(), facts.isInLibrary.toLong(),
            facts.title, facts.artist, facts.author, facts.description, facts.status, facts.notes,
            facts.addedAtMilliseconds, facts.membershipChangedAtSeconds, facts.changedAtSeconds,
            facts.legacyViewer, facts.viewerFlags, facts.chapterFlags, facts.updateStrategy, facts.hasDetails.toLong(),
        )
        storeTexts(edition, GENRE, facts.genres)
        storeTexts(edition, EXCLUDED_TRANSLATOR, facts.excludedTranslators)
        return edition
    }

    fun storeTexts(edition: EditionId, kind: String, values: List<String>) = values.forEachIndexed { position, value ->
        requireWholeText(value, "Text of a title")
        executeOne("INSERT INTO imported_edition_text (edition_id, kind, position, value) VALUES (?, ?, ?, ?)", edition.value, kind, position, value)
    }

    /** With [isFiled] the library has the title there already, and only the record of the import is missing. */
    fun fileTitle(edition: EditionId, category: StoredCategory, isFiled: Boolean = false) {
        // Not through setCategoryMembership, which refuses a title outside the library. This says who may see it.
        if (!isFiled) executeOne("INSERT INTO edition_category (edition_id, category_id) VALUES (?, ?)", edition.value, category.live.value)
        executeOne(
            "INSERT INTO imported_edition_category (collection_id, edition_id, imported_category_id) VALUES (?, ?, ?)",
            collection.value, edition.value, category.id,
        )
    }

    fun storeChapter(edition: EditionId, position: Int, chapter: ChapterRestore) {
        val facts = chapter.facts
        val reading = facts.reading
        val history = facts.history
        val id = ChapterId(newId())
        executeOne("INSERT INTO chapter (id, edition_id, number, translation) VALUES (?, ?, ?, ?)", id.value, edition.value, chapter.shownNumber, chapter.shownTranslation)
        executeOne(
            """
            INSERT INTO imported_chapter (
                chapter_id, edition_id, chapter_key, position, source_order, name, translation, number_bits, fetched_at_ms, uploaded_at_ms, changed_at_s,
                generation, read, bookmarked, last_page, read_at, read_duration_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?)
            """,
            id.value, edition.value, facts.key, position, facts.order, facts.name, facts.translation, facts.number?.toRawBits(),
            facts.fetchedAtMilliseconds, facts.uploadedAtMilliseconds, facts.changedAtSeconds,
            reading?.isRead.toLong(), reading?.isBookmarked.toLong(), reading?.lastPage, history?.readAtMilliseconds, history?.durationMilliseconds,
        )
        if (reading?.isBookmarked == true) setBookmark(id, true)
    }

    fun setBookmark(chapter: ChapterId, bookmarked: Boolean) {
        library.setBookmark(chapter, bookmarked)
        check(library.isBookmarked(chapter) == bookmarked) { "The library didn't keep a bookmark." }
    }

    /** Stores the receipt of [attempt] as the import after every other. */
    fun storeReceipt(attempt: ImportAttempt, counts: ImportCounts, at: Instant) {
        executeOne(
            """
            INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, app, applied_at, mode, merge_version, decision_sha256)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            attempt.id.value, attempt.collection.value, attempt.sha256.hex, attempt.adapterVersion, attempt.app, at.toEpochMilliseconds(),
            if (attempt.decisions == null) "fresh" else "merge", attempt.decisions?.version, attempt.decisions?.sha256?.hex,
        )
        for (group in attempt.groups) executeOne("INSERT INTO import_receipt_group (attempt_id, name) VALUES (?, ?)", attempt.id.value, group.code)
        for ((record, outcomes) in counts) for ((outcome, count) in outcomes) {
            executeOne("INSERT INTO import_receipt_count (attempt_id, record, outcome, count) VALUES (?, ?, ?, ?)", attempt.id.value, record.code, outcome.code, count)
        }
        executeOne("INSERT INTO import_commit (sequence, attempt_id) SELECT ifnull(max(sequence), 0) + 1, ? FROM import_commit", attempt.id.value)
    }

    /** Runs [sql] and requires that it changed exactly one row, which SQLite alone doesn't report as an error. */
    fun executeOne(sql: String, vararg arguments: Any?) {
        requireActive()
        val statement = changes.getOrPut(sql) { connection.prepare("$sql RETURNING 1") }
        var changed = 0
        try {
            statement.bindAll(*arguments)
            while (statement.step()) changed++
            statement.reset()
            statement.clearBindings()
        } catch (failure: Throwable) {
            // A statement that failed is not reused.
            changes.remove(sql)
            try {
                statement.close()
            } catch (closing: Throwable) {
                failure.addSuppressed(closing)
            }
            throw failure
        }
        check(changed == 1) { "One change of the import met $changed rows." }
    }

    fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    override fun close() {
        var failure: Throwable? = null
        for (statement in changes.values) {
            try {
                statement.close()
            } catch (closing: Throwable) {
                failure?.addSuppressed(closing) ?: run { failure = closing }
            }
        }
        changes.clear()
        failure?.let { throw it }
    }

    private fun newId(): String = Uuid.random().toString()
}

internal fun Boolean?.toLong(): Long? = this?.let { if (it) 1 else 0 }
