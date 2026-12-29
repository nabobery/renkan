package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import kotlin.time.Instant

data class OutsideCounts(val visible: Int = 0, val hidden: Int = 0)

data class CategoryImpact(val category: CategoryRecord, val assignments: Int, val revealed: Int, val outside: Int, val removed: Int)

data class ImportedOrigin(val sourceKey: String, val label: String?)

/**
 * A title outside the library. [follows] is the source its collection follows, or null when it follows
 * none yet, and [linked] whether the title itself is linked to a source.
 */
data class OutsideTitle(
    val editionId: EditionId,
    val seriesTitle: String,
    val origin: ImportedOrigin,
    val follows: SourceInstanceId? = null,
    val linked: Boolean = false,
    val hasFile: Boolean = false,
)

data class ListingPage<T>(val rows: List<T>, val hasNext: Boolean)

/** Whether a file is bound to the edition or to one of its chapters, which a link to a source would lose. */
private const val HAS_FILE = """(
    EXISTS (SELECT 1 FROM local_file_binding b WHERE b.edition_id = e.id)
    OR EXISTS (SELECT 1 FROM chapter c JOIN local_file_binding b ON b.chapter_id = c.id WHERE c.edition_id = e.id)
)"""

internal class Member(
    val title: String,
    val edition: EditionRecord,
    val origin: ImportedOrigin?,
    val collection: ImportCollectionId?,
    val hasFile: Boolean,
)

internal class ListedChapter(
    val id: ChapterId,
    val name: String?,
    val number: String?,
    val translation: String?,
    val generation: Long,
    val bookmark: Boolean,
    val claim: ImportedReadingFacts?,
    val readAt: Instant?,
    /** Which group of a title linked to a source this is, or null for a title that is not linked. */
    val group: ChapterGroup? = null,
    /** Whether the edition came from a backup, which every chapter of a linked title shares. */
    val imported: Boolean = true,
)

internal class OutsideDetails(val title: OutsideTitle, val chapters: ListingPage<ListedChapter>)

internal class DownloadDetails(
    val id: DownloadRequestId,
    val hidden: Boolean,
    val source: SourceInstanceId?,
    val title: String,
    val chapter: String,
    val pages: Int,
    val kept: Int,
)

internal class ListedHistory(
    val chapterId: ChapterId,
    val editionId: EditionId,
    val title: String,
    val editionName: String?,
    val name: String?,
    val number: String?,
    val translation: String?,
    val fileName: String?,
    val readAt: Instant,
    val hidden: Boolean,
    val fromBackup: Boolean,
    val disconnected: Boolean,
    val imported: Boolean,
    /** Every page of the chapter's current revision is downloaded on this device. */
    val downloaded: Boolean = false,
    /** Null for a chapter that opens independently of a source listing, including one with a bound file. */
    val unlisted: Boolean?,
)

private const val PAGE_SIZE = 50
/** Whether `e` is in a category with `hidden = 1`. */
internal const val HIDDEN = """
    EXISTS (SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id
            WHERE m.edition_id = e.id AND k.hidden = 1)
"""
private const val ORIGIN = "LEFT JOIN imported_edition i ON i.edition_id = e.id"

/** Whether `e` came from an import, is outside the library and was not removed. */
internal const val OUTSIDE = "i.edition_id IS NOT NULL AND NOT $EDITION_ADDED AND e.removed_at IS NULL"

/**
 * Whether `e` shows in the listing of outside titles that [hiddenCategory] selects: without one the
 * visible titles, and with one the members of that live hidden category.
 */
internal fun outsideVisibility(hiddenCategory: CategoryId?): String = if (hiddenCategory == null) {
    "NOT $HIDDEN"
} else {
    """
    EXISTS (SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id
            WHERE m.edition_id = e.id AND k.hidden = 1 AND k.id = ?)
    """
}

/** Projections of live assignments and imported facts, confined to a single library transaction. */
class LibraryDisplay internal constructor(private val connection: SQLiteConnection, private val requireActive: () -> Unit) {
    internal fun seriesTitle(id: SeriesId): String =
        list("SELECT title FROM series WHERE id = ?", id.value) { it.getText(0) }.single()

    /**
     * The names that sources may show in lists, by collection and source ID. A name needs its own permission and, now, a
     * title that uses the source and is neither removed nor hidden. Otherwise lists show the exact ID. With [of], only the
     * source of that title.
     */
    private fun sourceNames(of: EditionId? = null): Map<Pair<String, String>, String> = list(
        """
        SELECT src.collection_id, src.source_key, src.shown_label FROM imported_source src
        WHERE src.shown_label IS NOT NULL AND EXISTS (
            SELECT 1 FROM imported_edition i JOIN edition e ON e.id = i.edition_id
            WHERE i.collection_id = src.collection_id AND i.source_key = src.source_key AND e.removed_at IS NULL AND NOT $HIDDEN
        ) ${if (of == null) "" else "AND (src.collection_id, src.source_key) = (SELECT collection_id, source_key FROM imported_edition WHERE edition_id = ?)"}
        """,
        *listOfNotNull(of?.value).toTypedArray(),
    ) { (it.getText(0) to it.getText(1)) to it.getText(2) }.toMap()

    private fun SQLiteStatement.origin(column: Int, names: Map<Pair<String, String>, String>): ImportedOrigin? =
        textOrNull(column)?.let { collection -> getText(column + 1).let { key -> ImportedOrigin(key, names[collection to key]) } }

    internal fun members(): List<Member> {
        val names = sourceNames()
        return list(
            """
            SELECT s.title, e.id, e.series_id, e.name, e.favorite, e.removed_at, i.collection_id, i.source_key, $HAS_FILE
            FROM series s JOIN edition e ON e.series_id = s.id $ORIGIN
            WHERE $EDITION_ADDED ORDER BY s.rowid, e.rowid
            """,
        ) {
            val record = EditionRecord(EditionId(it.getText(1)), SeriesId(it.getText(2)), it.textOrNull(3), it.getLong(4) == 1L, it.time(5), added = true)
            Member(it.getText(0), record, it.origin(6, names), it.textOrNull(6)?.let(::ImportCollectionId), it.getLong(8) == 1L)
        }
    }

    /** The library's own row of [editionId], or null when the library has no such edition. */
    internal fun member(editionId: EditionId): Member? {
        val names = sourceNames(editionId)
        return list(
            """
            SELECT s.title, e.id, e.series_id, e.name, e.favorite, e.removed_at, i.collection_id, i.source_key, $EDITION_ADDED, $HAS_FILE
            FROM series s JOIN edition e ON e.series_id = s.id $ORIGIN
            WHERE e.id = ?
            """,
            editionId.value,
        ) {
            val record = EditionRecord(
                EditionId(it.getText(1)), SeriesId(it.getText(2)), it.textOrNull(3), it.getLong(4) == 1L, it.time(5), it.getLong(8) == 1L,
            )
            Member(it.getText(0), record, it.origin(6, names), it.textOrNull(6)?.let(::ImportCollectionId), it.getLong(9) == 1L)
        }.singleOrNull()
    }

    fun outsideCounts(): OutsideCounts {
        val counts = list(
            """
            SELECT $HIDDEN AS concealed, count(*) FROM imported_edition i JOIN edition e ON e.id = i.edition_id
            WHERE $OUTSIDE GROUP BY concealed
            """,
        ) { (it.getLong(0) == 1L) to it.getLong(1).toInt() }.toMap()
        return OutsideCounts(counts[false] ?: 0, counts[true] ?: 0)
    }

    fun outsideTitles(hiddenCategory: CategoryId?, page: Int): ListingPage<OutsideTitle> =
        outside(hiddenCategory, null, page).page()

    internal fun outsideDetails(id: EditionId, hiddenCategory: CategoryId?, page: Int): OutsideDetails? {
        val title = outside(hiddenCategory, id, 0).singleOrNull() ?: return null
        // A title linked to a source shows the chapters it lists now, ones it dropped, and ones only the backup has.
        val shown = if (hasSource(id)) linkedChapters(id, page) else chapters(id, page)
        return OutsideDetails(title, shown.page())
    }

    /** Whether [id] follows a source, so its chapters come from that source as much as from the backup. */
    private fun hasSource(id: EditionId): Boolean =
        list("SELECT 1 FROM remote_edition WHERE edition_id = ?", id.value) { true }.isNotEmpty()

    private fun outside(hiddenCategory: CategoryId?, id: EditionId?, page: Int): List<OutsideTitle> {
        val visibility = outsideVisibility(hiddenCategory)
        val arguments = listOfNotNull(hiddenCategory?.value, id?.value)
        val selected = if (id == null) "" else "AND e.id = ?"
        val names = sourceNames(id)
        return list(
            """
            SELECT e.id, s.title, i.collection_id, i.source_key,
                (SELECT y.source_instance_id FROM imported_edition x JOIN remote_edition y ON y.edition_id = x.edition_id
                 WHERE x.collection_id = i.collection_id LIMIT 1),
                EXISTS (SELECT 1 FROM remote_edition y WHERE y.edition_id = e.id),
                $HAS_FILE
            FROM edition e JOIN series s ON s.id = e.series_id $ORIGIN
            WHERE $OUTSIDE AND $visibility $selected ORDER BY e.rowid LIMIT ? OFFSET ?
            """,
            *arguments.toTypedArray(), PAGE_SIZE + 1, offset(page),
        ) {
            OutsideTitle(
                EditionId(it.getText(0)),
                it.getText(1),
                checkNotNull(it.origin(2, names)),
                it.textOrNull(4)?.let(::SourceInstanceId),
                it.getLong(5) == 1L,
                it.getLong(6) == 1L,
            )
        }
    }

    internal fun chapters(id: EditionId, page: Int? = null): List<ListedChapter> = list(
        """
        SELECT c.id, i.name, c.number, c.translation, ifnull(p.generation, 0), b.chapter_id,
            i.generation, i.read, i.last_page, i.read_at
        FROM imported_chapter i JOIN chapter c ON c.id = i.chapter_id
        LEFT JOIN chapter_bookmark b ON b.chapter_id = c.id
        LEFT JOIN reading_progress p ON p.chapter_id = c.id
        WHERE i.edition_id = ? ORDER BY i.position LIMIT ? OFFSET ?
        """,
        id.value, if (page == null) -1 else PAGE_SIZE + 1, offset(page ?: 0),
    ) { row ->
        val generation = row.getLong(4)
        val facts = ImportedReadingFacts(
            isRead = if (row.isNull(7)) null else row.getLong(7) == 1L,
            lastPage = if (row.isNull(8)) null else row.getLong(8),
        )
        ListedChapter(
            ChapterId(row.getText(0)), row.textOrNull(1), row.textOrNull(2), row.textOrNull(3), generation, !row.isNull(5),
            facts.takeIf { it.isClaim && generation == row.getLong(6) }, row.time(9),
        )
    }

    /**
     * The chapters of [editionId], a title linked to a source, in the one order the library lists and
     * reads them in: the chapters the source lists now in its order, then the ones it listed before by
     * their last place and the order they were stored, then the ones only the backup has in the order
     * it gave them.
     */
    internal fun linkedChapters(id: EditionId, page: Int? = null): List<ListedChapter> = list(
        """
        SELECT c.id, CASE WHEN i.chapter_id IS NOT NULL THEN i.name ELSE r.name END, c.number, c.translation, ifnull(p.generation, 0), b.chapter_id,
            i.generation, i.read, i.last_page, i.read_at,
            EXISTS (SELECT 1 FROM imported_edition x WHERE x.edition_id = c.edition_id), r.chapter_id IS NOT NULL, r.listed, r.position
        FROM chapter c
        LEFT JOIN imported_chapter i ON i.chapter_id = c.id
        LEFT JOIN remote_chapter r ON r.chapter_id = c.id
        LEFT JOIN reading_progress p ON p.chapter_id = c.id
        LEFT JOIN chapter_bookmark b ON b.chapter_id = c.id
        WHERE c.edition_id = ?
        ORDER BY
            CASE WHEN r.listed = 1 THEN 0 WHEN r.chapter_id IS NOT NULL THEN 1 ELSE 2 END,
            CASE WHEN r.listed = 1 THEN r.position END,
            CASE WHEN r.listed = 0 THEN r.position END,
            CASE WHEN r.listed = 0 THEN r.rowid END,
            CASE WHEN r.chapter_id IS NULL THEN i.position END
        LIMIT ? OFFSET ?
        """,
        id.value, if (page == null) -1 else PAGE_SIZE + 1, offset(page ?: 0),
    ) { row ->
        val generation = row.getLong(4)
        val facts = ImportedReadingFacts(
            isRead = if (row.isNull(7)) null else row.getLong(7) == 1L,
            lastPage = if (row.isNull(8)) null else row.getLong(8),
        )
        val listed = if (row.isNull(12)) null else row.getLong(12) == 1L
        ListedChapter(
            ChapterId(row.getText(0)), row.textOrNull(1), row.textOrNull(2), row.textOrNull(3), generation, !row.isNull(5),
            facts.takeIf { it.isClaim && generation == row.getLong(6) }, row.time(9),
            group = when {
                listed == true -> ChapterGroup.Listed
                row.getLong(11) == 1L -> ChapterGroup.NoLongerListed
                else -> ChapterGroup.FromImportOnly
            },
            imported = row.getLong(10) == 1L,
        )
    }

    internal fun downloadDetails(running: DownloadRequestId?): Map<DownloadRequestId, DownloadDetails> = list(
        """
        SELECT d.id, r.source_instance_id, s.title, CASE WHEN i.chapter_id IS NOT NULL THEN i.name ELSE rc.name END, c.number, c.translation, $HIDDEN,
            CASE WHEN d.id = ?1 THEN (SELECT count(*) FROM page WHERE manifest_revision_id = d.manifest_revision_id) ELSE 0 END,
            CASE WHEN d.id = ?1 THEN (
                SELECT count(*) FROM offline_page WHERE copy_id = (
                    SELECT id FROM offline_copy WHERE chapter_id = d.chapter_id AND manifest_revision_id = d.manifest_revision_id
                )
            ) ELSE 0 END
        FROM download_request d JOIN chapter c ON c.id = d.chapter_id
        JOIN edition e ON e.id = c.edition_id JOIN series s ON s.id = e.series_id
        LEFT JOIN remote_edition r ON r.edition_id = e.id
        LEFT JOIN remote_chapter rc ON rc.chapter_id = c.id
        LEFT JOIN imported_chapter i ON i.chapter_id = c.id
        """,
        running?.value,
    ) {
        val hidden = it.getLong(6) == 1L
        val name = it.textOrNull(3)?.takeIf(String::isNotBlank)
            ?: it.textOrNull(4)?.takeIf(String::isNotBlank)?.let { number -> "Chapter $number" }
            ?: "Chapter"
        val translation = it.textOrNull(5)?.takeIf(String::isNotBlank)
        DownloadDetails(
            DownloadRequestId(it.getText(0)), hidden, if (hidden) null else it.textOrNull(1)?.let(::SourceInstanceId),
            if (hidden) "Hidden title" else it.getText(2),
            if (hidden) "Hidden chapter" else listOfNotNull(name, translation).joinToString(" · "),
            it.getLong(7).toInt(), it.getLong(8).toInt(),
        )
    }.associateBy { it.id }

    internal fun history(limit: Int, includeHidden: Boolean): List<ListedHistory> {
        val visible = if (includeHidden) "1" else "NOT $HIDDEN"
        return list(
            """
            WITH recent AS (
                SELECT h.chapter_id, h.read_at, 0 AS imported, h.rowid AS sequence
                FROM reading_history h JOIN chapter c ON c.id = h.chapter_id JOIN edition e ON e.id = c.edition_id
                WHERE e.removed_at IS NULL AND $visible
                UNION ALL
                SELECT i.chapter_id, i.read_at, 1, i.rowid FROM imported_chapter i JOIN edition e ON e.id = i.edition_id
                WHERE i.read_at IS NOT NULL AND e.removed_at IS NULL AND $visible
                    AND NOT EXISTS (SELECT 1 FROM reading_history h WHERE h.chapter_id = i.chapter_id)
                ORDER BY 2 DESC, 3, 4 DESC LIMIT ?
            )
            SELECT c.id, e.id, s.title, e.name, CASE WHEN i.chapter_id IS NOT NULL THEN i.name ELSE r.name END, c.number, c.translation, b.display_name,
                h.read_at, $HIDDEN, h.imported,
                CASE
                    WHEN EXISTS (SELECT 1 FROM imported_edition x WHERE x.edition_id = e.id)
                        AND EXISTS (SELECT 1 FROM remote_edition v WHERE v.edition_id = e.id)
                        THEN CASE WHEN r.listed = 1 THEN 0 ELSE 1 END
                    WHEN i.chapter_id IS NOT NULL AND NOT EXISTS (
                        SELECT 1 FROM manifest_revision m WHERE m.chapter_id = c.id
                    ) THEN 1
                    ELSE 0
                END,
                CASE WHEN EXISTS (SELECT 1 FROM imported_edition x WHERE x.edition_id = e.id) THEN 1 ELSE 0 END,
                EXISTS (
                    SELECT 1 FROM offline_copy o
                    WHERE o.chapter_id = c.id AND o.state = 'complete' AND o.manifest_revision_id =
                        (SELECT m.id FROM manifest_revision m WHERE m.chapter_id = c.id ORDER BY m.revision DESC LIMIT 1)
                ),
                CASE WHEN b.chapter_id IS NULL THEN r.listed = 0 END
            FROM recent h JOIN chapter c ON c.id = h.chapter_id JOIN edition e ON e.id = c.edition_id
            JOIN series s ON s.id = e.series_id LEFT JOIN remote_chapter r ON r.chapter_id = c.id
            LEFT JOIN imported_chapter i ON i.chapter_id = c.id LEFT JOIN local_file_binding b ON b.chapter_id = c.id
            ORDER BY h.read_at DESC, h.imported, h.sequence DESC
            """,
            limit,
        ) {
            ListedHistory(
                ChapterId(it.getText(0)), EditionId(it.getText(1)), it.getText(2), it.textOrNull(3), it.textOrNull(4), it.textOrNull(5),
                it.textOrNull(6), it.textOrNull(7), Instant.fromEpochMilliseconds(it.getLong(8)), it.getLong(9) == 1L, it.getLong(10) == 1L,
                it.getLong(11) == 1L, it.getLong(12) == 1L, it.getLong(13) == 1L, if (it.isNull(14)) null else it.getLong(14) == 1L,
            )
        }
    }

    fun categoryImpact(id: CategoryId): CategoryImpact? = list(
        """
        WITH assigned AS (
            SELECT e.id, e.removed_at, $EDITION_ADDED AS member,
                NOT EXISTS (SELECT 1 FROM edition_category x JOIN category k ON k.id = x.category_id
                            WHERE x.edition_id = e.id AND k.hidden = 1 AND k.id <> m.category_id) AS last
            FROM edition_category m JOIN edition e ON e.id = m.edition_id WHERE m.category_id = ?
        )
        SELECT k.name, k.hidden, count(a.id),
            count(*) FILTER (WHERE k.hidden AND a.last AND a.member AND a.removed_at IS NULL),
            count(*) FILTER (WHERE k.hidden AND a.last AND NOT a.member),
            count(*) FILTER (WHERE k.hidden AND a.last AND a.removed_at IS NOT NULL)
        FROM category k LEFT JOIN assigned a ON 1 WHERE k.id = ? GROUP BY k.id
        """,
        id.value, id.value,
    ) {
        CategoryImpact(CategoryRecord(id, it.getText(0), it.getLong(1) == 1L), it.getLong(2).toInt(), it.getLong(3).toInt(), it.getLong(4).toInt(), it.getLong(5).toInt())
    }.singleOrNull()

    private fun offset(page: Int): Long {
        require(page >= 0)
        return page.toLong() * PAGE_SIZE
    }

    private fun <T> List<T>.page() = ListingPage(take(PAGE_SIZE), size > PAGE_SIZE)

    private fun SQLiteStatement.time(index: Int) = if (isNull(index)) null else Instant.fromEpochMilliseconds(getLong(index))

    private fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }
}
