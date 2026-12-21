package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.backup.ExportCategory
import app.renkan.backup.ExportProjection
import app.renkan.backup.ExportTitle

internal class ExportLimits(val read: MergeLimits, val maxPatternNodes: Int, val maxScanSteps: Long) {
    init {
        require(maxPatternNodes >= 0 && maxScanSteps >= 0)
    }
}

internal sealed interface ExportScope {
    class Collection(val id: ImportCollectionId) : ExportScope
    class Library(val profile: SourceInstanceId? = null) : ExportScope
}

internal class SqlExportReader(
    private val connection: SQLiteConnection,
    private val stored: StoredLibrary,
    private val budget: MergeBudget,
) {
    private val withheld = mutableListOf<String>()
    private val titles = mutableListOf<ExportTitle>()
    private val labels = mutableMapOf<String, String>()
    private var omittedTitles = 0

    fun read(scope: ExportScope, limits: ExportLimits): ExportProjection {
        val collection = (scope as? ExportScope.Collection)?.id
        val categories = stored.categories().associateBy { it.id }
        val baselines = mutableMapOf<CategoryId, ExportCategory>()
        val searches = when (scope) {
            is ExportScope.Collection -> {
                require(stored.hasFormat(scope.id, ImportFormat.Android) == true)
                rows(
                    """
                    SELECT octet_length(category_id), category_id, source_order, flags FROM imported_category
                    WHERE collection_id = ? AND category_id IS NOT NULL
                    """, scope.id.value,
                ) { row ->
                    val id = CategoryId(row.getText(1))
                    val name = categories.getValue(id).name
                    baselines[id] = if (id in baselines) ExportCategory(name) else ExportCategory(name, row.optional(2) ?: 0, row.optional(3))
                }
                imported(scope.id)
                stored.searches(scope.id).onEach { budget.keep(it.sourceKey, it.name, it.query, it.filters) }
            }
            is ExportScope.Library -> {
                nativeTitles(scope.profile)
                emptyList()
            }
        }
        val visible = categories.filterValues { !it.hidden }.mapValues { (id, category) ->
            budget.keep(category.name, id.value)
            baselines[id] ?: ExportCategory(category.name)
        }
        val queried = mutableSetOf<String>()
        if (collection != null) titles.forEach { title ->
            budget.ensureActive()
            val key = title.facts.sourceKey
            if (queried.add(key)) stored.source(collection, key)?.shownAs?.let { label ->
                budget.keep(label)
                labels[key] = label
            }
        }
        return ExportProjection(titles, visible, labels, searches, withheld, omittedTitles, limits)
    }

    private fun imported(collection: ImportCollectionId) {
        rows(
            """
            SELECT octet_length(source_key) + octet_length(series_key) + octet_length(edition_id), source_key, series_key, edition_id
            FROM imported_edition WHERE collection_id = ? ORDER BY rowid
            """, collection.value,
        ) { row ->
            val source = row.getText(1)
            val key = row.getText(2)
            val edition = EditionId(row.getText(3))
            val match = if (stored.isHidden(edition)) null else stored.title(collection, source, key)
            if (match !is StoredMatch.Open) {
                omit(key)
                rows("SELECT octet_length(chapter_key), chapter_key FROM imported_chapter WHERE edition_id = ?", edition.value) {
                    withhold(it.getText(1))
                }
                return@rows
            }
            val title = match.title
            val facts = title.facts
            budget.keep(key, source, title.shownTitle, facts.artist, facts.author, facts.description, facts.notes, facts.title)
            for (text in facts.genres + facts.excludedTranslators) budget.keep(text)
            budget.keepPlaces(title.categories.size)
            val chapters = title.chapters.map { chapter ->
                budget.ensureActive()
                val original = chapter.facts
                budget.keep(original.key, original.name, original.translation)
                val active = chapter.generation == (chapter.currentGeneration ?: 0L)
                val reading = original.reading.takeIf { active }
                original.copy(
                    reading = ImportedReadingFacts(reading?.isRead == true, chapter.isBookmarked, reading?.lastPage),
                    history = if (chapter.hasLocalHistory) localHistory(chapter.id) else original.history.takeIf { active },
                )
            }
            titles.add(ExportTitle(facts, title.shownTitle, title.added, title.categories, chapters))
        }
    }

    private fun localHistory(id: ChapterId): ImportedHistoryFacts? {
        var history: ImportedHistoryFacts? = null
        rows("SELECT 0, read_at FROM reading_history WHERE chapter_id = ?", id.value) {
            history = ImportedHistoryFacts(it.getLong(1), null)
        }
        return history
    }

    private fun nativeTitles(profile: SourceInstanceId?) {
        rows(
            """
            SELECT octet_length(r.edition_id) + octet_length(r.series_key) + octet_length(s.title) + octet_length(r.source_instance_id),
                r.edition_id, r.series_key, s.title, r.source_instance_id, i.source_id, r.added, e.removed_at, r.edition_key IS NOT NULL,
                EXISTS (SELECT 1 FROM imported_edition b WHERE b.edition_id = r.edition_id)
            FROM remote_edition r JOIN source_instance i ON i.id = r.source_instance_id
            JOIN edition e ON e.id = r.edition_id JOIN series s ON s.id = e.series_id ORDER BY r.rowid
            """,
        ) { row ->
            val instance = SourceInstanceId(row.getText(4))
            if (profile != null && instance != profile) return@rows
            val id = EditionId(row.getText(1))
            val key = row.getText(2)
            if (!row.isNull(7) || row.getLong(8) != 0L || row.getLong(9) != 0L || stored.isHidden(id)) {
                omit(key)
                rows("SELECT octet_length(chapter_key), chapter_key FROM remote_chapter WHERE edition_id = ?", id.value) { withhold(it.getText(1)) }
                return@rows
            }
            val titleStart = budget.textBytes - row.getLong(0)
            val name = row.getText(3)
            val source = row.getLong(5).toString()
            budget.keep(source, key, name, instance.value)
            val memberships = mutableSetOf<CategoryId>()
            rows("SELECT octet_length(category_id), category_id FROM edition_category WHERE edition_id = ?", id.value, titleStart = titleStart) {
                val category = it.getText(1)
                budget.keep(category)
                memberships.add(CategoryId(category))
            }
            val facts = ImportedTitleFacts(source, key, title = name)
            titles.add(ExportTitle(facts, name, row.getLong(6) == 1L, memberships, nativeChapters(id, titleStart), instance))
        }
    }

    private fun nativeChapters(edition: EditionId, titleStart: Long): List<ImportedChapterFacts> = buildList {
        rows(
            """
            SELECT octet_length(r.chapter_key) + ifnull(octet_length(r.name), 0) + ifnull(octet_length(c.number), 0)
                + ifnull(octet_length(c.translation), 0), r.chapter_key, r.name, c.number, c.translation, r.listed,
                b.chapter_id IS NOT NULL, d.chapter_id IS NOT NULL, page.ordinal, h.read_at
            FROM remote_chapter r JOIN chapter c ON c.id = r.chapter_id
            LEFT JOIN reading_progress p ON p.chapter_id = c.id
            LEFT JOIN chapter_completion d ON d.chapter_id = c.id AND d.generation = ifnull(p.generation, 0)
            LEFT JOIN chapter_bookmark b ON b.chapter_id = c.id
            LEFT JOIN reading_history h ON h.chapter_id = c.id
            LEFT JOIN page ON page.id = p.page_id AND page.manifest_revision_id = p.manifest_revision_id
                AND p.manifest_revision_id = (SELECT id FROM manifest_revision WHERE chapter_id = c.id ORDER BY revision DESC LIMIT 1)
            WHERE r.edition_id = ? ORDER BY r.position
            """, edition.value, titleStart = titleStart,
        ) { row ->
            val key = row.getText(1)
            if (row.getLong(5) == 0L || row.isNull(2)) {
                withhold(key)
            } else {
                val name = row.getText(2)
                val translation = row.textOrNull(4)
                budget.keep(key, name, translation)
                add(ImportedChapterFacts(
                    key, name, translation, row.textOrNull(3)?.toFloatOrNull(),
                    reading = ImportedReadingFacts(row.getLong(7) == 1L, row.getLong(6) == 1L, row.optional(8)),
                    history = row.optional(9)?.let { ImportedHistoryFacts(it, null) },
                ))
            }
        }
    }

    private fun omit(key: String) {
        omittedTitles++
        withhold(key)
    }

    private fun withhold(key: String) {
        budget.keep(key)
        withheld.add(key)
    }

    private fun SQLiteStatement.optional(column: Int) = if (isNull(column)) null else getLong(column)

    /** Each query reports its row's UTF-8 size first, before any text crosses into Kotlin. */
    private fun rows(sql: String, vararg args: String, titleStart: Long? = null, accept: (SQLiteStatement) -> Unit) {
        budget.query()
        connection.prepare(sql).use { statement ->
            statement.bindAll(*args)
            while (statement.step()) {
                budget.visit()
                budget.titleText(statement.getLong(0), before = titleStart?.let { budget.textBytes - it } ?: 0L)
                accept(statement)
            }
        }
    }
}
