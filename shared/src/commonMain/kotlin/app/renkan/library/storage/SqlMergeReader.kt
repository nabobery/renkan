package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement

/** The chapter itself and its lookups in the four tables that can link it. */
private const val LINK_VISITS = 5L

/** A collection as counted and as asked for a title, and the imported edition and edition found there. */
private const val OVERLAP_VISITS = 4L

/** An assignment as counted and as asked about, and its category. */
private const val ASSIGNMENT_VISITS = 3L

/** An imported edition, the edition, one of its assignments and the category. */
private const val WITNESS_VISITS = 4L

/** The imported chapter, the chapter it became and the four tables of its reading. */
private const val CHAPTER_VISITS = 6L

/** The imported edition, its edition and its series. */
private const val TITLE_VISITS = 3L

/**
 * Reads what a comparison needs within one transaction. It counts rows and measures text before it copies any,
 * and keeps its statements for the next title until [close].
 */
internal class SqlMergeReader(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
    private val budget: MergeBudget,
) : StoredLibrary, AutoCloseable {
    private val statements = HashMap<String, SQLiteStatement>()
    private var hasCountedAssignments = false

    override fun hasFormat(collection: ImportCollectionId, format: ImportFormat): Boolean? {
        budget.visit()
        return list("SELECT format = ? FROM import_collection WHERE id = ?", format.code, collection.value) { it.getLong(0) == 1L }.singleOrNull()
    }

    override fun categories(): List<CategoryRecord> {
        measure("SELECT octet_length(id) + octet_length(name) AS size FROM category LIMIT ?").bytes.let(budget::text)
        return list("SELECT id, name, hidden FROM category ORDER BY rowid") {
            CategoryRecord(CategoryId(it.getText(0)), it.getText(1), it.getLong(2) == 1L)
        }
    }

    override fun baselines(collection: ImportCollectionId): List<StoredBaseline> {
        measure(
            "SELECT octet_length(id) + ifnull(octet_length(category_id), 0) + octet_length(name) AS size FROM imported_category WHERE collection_id = ? LIMIT ?",
            collection.value,
        ).bytes.let(budget::text)
        return list("SELECT id, category_id, name, hidden FROM imported_category WHERE collection_id = ?", collection.value) {
            StoredBaseline(it.getText(0), it.textOrNull(1)?.let(::CategoryId), it.getText(2), !it.isNull(3) && it.getLong(3) == 1L)
        }
    }

    override fun title(collection: ImportCollectionId, sourceKey: String, seriesKey: String): StoredMatch? {
        budget.visit(TITLE_VISITS)
        val found = list(
            """
            SELECT CASE WHEN octet_length(i.edition_id) <= ? THEN i.edition_id END, i.added, e.removed_at IS NOT NULL,
                octet_length(s.title) + $TITLE_TEXT, octet_length(i.edition_id)
            FROM imported_edition i JOIN edition e ON e.id = i.edition_id JOIN series s ON s.id = e.series_id
            WHERE i.collection_id = ? AND i.source_key = ? AND i.series_key = ?
            """,
            budget.titleAllowance, collection.value, sourceKey, seriesKey,
        ) {
            budget.titleText(it.getLong(4))
            Found(EditionId(it.getText(0)), it.getLong(1) == 1L, it.getLong(2) == 1L, it.getLong(3), idBytes = it.getLong(4))
        }.singleOrNull() ?: return null
        val id = found.id.value
        if (found.removed) return StoredMatch.Removed(found.id)
        val chapters = count("SELECT 1 FROM chapter WHERE edition_id = ? LIMIT ?", id, visits = LINK_VISITS)
        val links = links(id)
        val hasLocal = StoredLink.EditionFile in links || StoredLink.ChapterFile in links
        val hasRemote = StoredLink.RemoteEdition in links || StoredLink.RemoteChapter in links
        if (hasLocal && hasRemote) return StoredMatch.Unclear(found.id)
        if (links.isNotEmpty()) return StoredMatch.Linked(found.id, links)
        val imported = measure(
            """
            SELECT octet_length(i.chapter_id) + octet_length(i.chapter_key) + ifnull(octet_length(i.name), 0) + ifnull(octet_length(i.translation), 0)
                + ifnull(octet_length(c.number), 0) + ifnull(octet_length(c.translation), 0) AS size
            FROM imported_chapter i JOIN chapter c ON c.id = i.chapter_id WHERE i.edition_id = ? LIMIT ?
            """,
            id, visits = CHAPTER_VISITS,
        )
        if (imported.rows != chapters) return StoredMatch.Unclear(found.id)
        val texts = measure("SELECT octet_length(value) AS size FROM imported_edition_text WHERE edition_id = ? LIMIT ?", id)
        val categories = measure("SELECT octet_length(category_id) AS size FROM edition_category WHERE edition_id = ? LIMIT ?", id)
        val baselines = measure("SELECT octet_length(imported_category_id) AS size FROM imported_edition_category WHERE edition_id = ? LIMIT ?", id)
        budget.titleText(found.textBytes + imported.bytes + texts.bytes + categories.bytes + baselines.bytes, before = found.idBytes)
        val facts = facts(id, sourceKey, seriesKey) ?: return StoredMatch.Unclear(found.id)
        val stored = chapters(id) ?: return StoredMatch.Unclear(found.id)
        return StoredMatch.Open(
            found.id,
            StoredTitle(
                added = found.added,
                shownTitle = list("SELECT s.title FROM edition e JOIN series s ON s.id = e.series_id WHERE e.id = ?", id) { it.getText(0) }.single(),
                facts = facts,
                categories = list("SELECT category_id FROM edition_category WHERE edition_id = ?", id) { CategoryId(it.getText(0)) }.toSet(),
                baselines = list("SELECT imported_category_id FROM imported_edition_category WHERE edition_id = ?", id) { it.getText(0) }.toSet(),
                chapters = stored,
            ),
        )
    }

    private class Found(val id: EditionId, val added: Boolean, val removed: Boolean, val textBytes: Long, val idBytes: Long)

    /** The caller has counted the edition's chapters, which the joins here walk. */
    private fun links(edition: String): Set<StoredLink> = list(
        """
        SELECT EXISTS (SELECT 1 FROM local_file_binding WHERE edition_id = ?),
            EXISTS (SELECT 1 FROM chapter c JOIN local_file_binding b ON b.chapter_id = c.id WHERE c.edition_id = ?),
            EXISTS (SELECT 1 FROM remote_edition WHERE edition_id = ?),
            EXISTS (SELECT 1 FROM remote_chapter WHERE edition_id = ?),
            EXISTS (SELECT 1 FROM chapter c JOIN manifest_revision m ON m.chapter_id = c.id WHERE c.edition_id = ?)
        """,
        edition, edition, edition, edition, edition,
    ) { row -> StoredLink.entries.filterTo(LinkedHashSet()) { row.getLong(it.ordinal) == 1L } }.single()

    /** Null when a number is more than the library can count, since cutting it could make two values look equal. */
    private fun facts(edition: String, sourceKey: String, seriesKey: String): ImportedTitleFacts? {
        var isCountable = true
        fun SQLiteStatement.int(column: Int): Int? = longOrNull(column)?.let { value -> value.toInt().also { if (it.toLong() != value) isCountable = false } }
        val texts = list("SELECT kind = 'genre', value FROM imported_edition_text WHERE edition_id = ? ORDER BY kind, position", edition) {
            (it.getLong(0) == 1L) to it.getText(1)
        }.groupBy({ it.first }, { it.second })
        val facts = list(
            """
            SELECT in_library, title, artist, author, description, status, notes, added_at_ms, membership_changed_at_s, changed_at_s,
                legacy_viewer, viewer_flags, chapter_flags, update_strategy, has_details
            FROM imported_edition WHERE edition_id = ?
            """,
            edition,
        ) {
            ImportedTitleFacts(
                sourceKey = sourceKey,
                seriesKey = seriesKey,
                isInLibrary = it.longOrNull(0)?.let { value -> value == 1L },
                title = it.textOrNull(1),
                artist = it.textOrNull(2),
                author = it.textOrNull(3),
                description = it.textOrNull(4),
                genres = texts[true].orEmpty(),
                status = it.int(5),
                notes = it.textOrNull(6),
                addedAtMilliseconds = it.longOrNull(7),
                membershipChangedAtSeconds = it.longOrNull(8),
                changedAtSeconds = it.longOrNull(9),
                legacyViewer = it.int(10),
                viewerFlags = it.int(11),
                chapterFlags = it.int(12),
                updateStrategy = it.int(13),
                excludedTranslators = texts[false].orEmpty(),
                hasDetails = it.longOrNull(14)?.let { value -> value == 1L },
            )
        }.single()
        return facts.takeIf { isCountable }
    }

    /** Null when a position is more than the library can count. */
    private fun chapters(edition: String): List<StoredChapter>? {
        var isCountable = true
        val chapters = list(
            """
            SELECT i.chapter_id, i.position, i.chapter_key, i.name, i.translation, i.number_bits, i.read, i.bookmarked, i.last_page,
                i.read_at, i.read_duration_ms, i.generation, p.generation, i.fetched_at_ms, i.uploaded_at_ms, i.changed_at_s,
                EXISTS (SELECT 1 FROM chapter_bookmark WHERE chapter_id = i.chapter_id),
                EXISTS (SELECT 1 FROM reading_history WHERE chapter_id = i.chapter_id),
                EXISTS (SELECT 1 FROM chapter_completion WHERE chapter_id = i.chapter_id), c.number, c.translation
            FROM imported_chapter i JOIN chapter c ON c.id = i.chapter_id LEFT JOIN reading_progress p ON p.chapter_id = i.chapter_id
            WHERE i.edition_id = ? ORDER BY i.position
            """,
            edition,
        ) {
            val position = it.getLong(1)
            if (position >= Int.MAX_VALUE) isCountable = false
            val reading = ImportedReadingFacts(it.longOrNull(6)?.let { value -> value == 1L }, it.longOrNull(7)?.let { value -> value == 1L }, it.longOrNull(8))
            StoredChapter(
                id = ChapterId(it.getText(0)),
                position = position.toInt(),
                facts = ImportedChapterFacts(
                    key = it.getText(2),
                    name = it.textOrNull(3),
                    translation = it.textOrNull(4),
                    number = it.longOrNull(5)?.let { bits -> Float.fromBits(bits.toInt()) },
                    fetchedAtMilliseconds = it.longOrNull(13),
                    uploadedAtMilliseconds = it.longOrNull(14),
                    changedAtSeconds = it.longOrNull(15),
                    reading = reading,
                    history = it.longOrNull(9)?.let { at -> ImportedHistoryFacts(at, it.longOrNull(10)) },
                ),
                generation = it.getLong(11),
                currentGeneration = it.longOrNull(12),
                isBookmarked = it.getLong(16) == 1L,
                hasLocalHistory = it.getLong(17) == 1L,
                hasCompletion = it.getLong(18) == 1L,
                shownNumber = it.textOrNull(19),
                shownTranslation = it.textOrNull(20),
            )
        }
        return chapters.takeIf { isCountable }
    }

    override fun isHidden(edition: EditionId): Boolean {
        count("SELECT 1 FROM edition_category WHERE edition_id = ? LIMIT ?", edition.value, visits = ASSIGNMENT_VISITS)
        return list("SELECT EXISTS (SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id WHERE m.edition_id = ? AND k.hidden = 1)", edition.value) {
            it.getLong(0) == 1L
        }.single()
    }

    override fun source(collection: ImportCollectionId, sourceKey: String): StoredSource? {
        budget.visit()
        val size = list("SELECT ifnull(octet_length(label), 0) + ifnull(octet_length(shown_label), 0) FROM imported_source WHERE collection_id = ? AND source_key = ?", collection.value, sourceKey) { it.getLong(0) }
            .singleOrNull() ?: return null
        budget.text(size)
        return list("SELECT label, shown_label FROM imported_source WHERE collection_id = ? AND source_key = ?", collection.value, sourceKey) {
            StoredSource(it.textOrNull(0), it.textOrNull(1))
        }.single()
    }

    override fun hasShownTitle(collection: ImportCollectionId, sourceKey: String): Boolean {
        var title: Long? = null
        var isOpen = false
        var isShown = false
        // The rows of one edition come together, since its categories can only be looked up after it.
        forEachRow(
            """
            SELECT i.rowid, e.removed_at IS NULL AND ifnull(k.hidden, 0) = 0
            FROM imported_edition i CROSS JOIN edition e ON e.id = i.edition_id
                LEFT JOIN edition_category m ON m.edition_id = e.id LEFT JOIN category k ON k.id = m.category_id
            WHERE i.collection_id = ? AND i.source_key = ? LIMIT ?
            """,
            collection.value, sourceKey, budget.rowProbe(WITNESS_VISITS),
        ) {
            budget.visit(WITNESS_VISITS)
            if (it.getLong(0) != title) {
                isShown = isShown || isOpen
                title = it.getLong(0)
                isOpen = true
            }
            isOpen = isOpen && it.getLong(1) == 1L
        }
        return isShown || isOpen
    }

    override fun searches(collection: ImportCollectionId): List<StoredSearch> {
        measure(
            """
            SELECT octet_length(source_key) + octet_length(name) + ifnull(octet_length(query), 0) + ifnull(octet_length(filters), 0) AS size
            FROM imported_saved_search WHERE collection_id = ? LIMIT ?
            """,
            collection.value,
        ).bytes.let(budget::text)
        return list("SELECT source_key, source_written, name, query, filters FROM imported_saved_search WHERE collection_id = ?", collection.value) {
            StoredSearch(it.getText(0), it.getLong(1) == 1L, it.getText(2), it.textOrNull(3), it.textOrNull(4))
        }
    }

    override fun isShownAnywhere(sourceKey: String, seriesKey: String): Boolean {
        // Each title of the file has other editions, so together they look at no assignment twice.
        if (!hasCountedAssignments) count("SELECT 1 FROM edition_category LIMIT ?", visits = ASSIGNMENT_VISITS)
        hasCountedAssignments = true
        count("SELECT 1 FROM import_collection LIMIT ?", visits = OVERLAP_VISITS)
        return list(
            """
            SELECT EXISTS (
                SELECT 1 FROM import_collection o CROSS JOIN imported_edition i ON i.collection_id = o.id JOIN edition e ON e.id = i.edition_id
                WHERE i.source_key = ? AND i.series_key = ? AND e.removed_at IS NULL AND NOT EXISTS (
                    SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id WHERE m.edition_id = e.id AND k.hidden = 1
                )
            )
            """,
            sourceKey, seriesKey,
        ) { it.getLong(0) == 1L }.single()
    }

    private class Measured(val rows: Long, val bytes: Long)

    private fun count(limited: String, vararg arguments: Any?, visits: Long = 1): Long = probe(limited, arguments, visits) { 0 }.rows

    /** How many rows [limited] has and the sum of their `size`. Each row stands for [visits]. */
    private fun measure(limited: String, vararg arguments: Any?, visits: Long = 1): Measured = probe(limited, arguments, visits) { it.getLong(0) }

    /** Counts here and not in SQLite, which would look at every row before a cancelled caller could stop it. */
    private fun probe(limited: String, arguments: Array<out Any?>, visits: Long, sizeOf: (SQLiteStatement) -> Long): Measured {
        var rows = 0L
        var bytes = 0L
        forEachRow(limited, *arguments, budget.rowProbe(visits)) {
            budget.visit(visits)
            rows++
            bytes += sizeOf(it)
        }
        return Measured(rows, bytes)
    }

    private fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> = buildList { forEachRow(sql, *arguments) { add(row(it)) } }

    private fun forEachRow(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> Unit) {
        requireActive()
        budget.query()
        val statement = statements.getOrPut(sql) { connection.prepare(sql) }
        try {
            statement.bindAll(*arguments)
            while (statement.step()) {
                budget.ensureActive()
                row(statement)
            }
        } finally {
            statement.reset()
            statement.clearBindings()
        }
    }

    override fun close() {
        var failure: Throwable? = null
        for (statement in statements.values) {
            try {
                statement.close()
            } catch (problem: Throwable) {
                failure?.addSuppressed(problem) ?: run { failure = problem }
            }
        }
        statements.clear()
        failure?.let { throw it }
    }

    private fun SQLiteStatement.longOrNull(column: Int): Long? = if (isNull(column)) null else getLong(column)

    private companion object {
        const val TITLE_TEXT = """
            ifnull(octet_length(i.title), 0) + ifnull(octet_length(i.artist), 0) + ifnull(octet_length(i.author), 0)
                + ifnull(octet_length(i.description), 0) + ifnull(octet_length(i.notes), 0)
        """
    }
}
