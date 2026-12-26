package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.library.downloads.StoredDownload
import kotlin.time.Instant

private const val REREADING = Long.MAX_VALUE

/** Reads downloaded copies within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlOfflineCopiesReader(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
) : OfflineCopiesReader {

    override fun inventory(): List<DownloadRecord> = list(
        """
        SELECT o.id, e.id, c.id, s.title, r.name, c.number, m.revision,
               m.revision = (SELECT max(revision) FROM manifest_revision WHERE chapter_id = c.id),
               o.state, o.kept, (SELECT coalesce(sum(byte_count), 0) FROM offline_page WHERE copy_id = o.id),
               e.removed_at IS NOT NULL, b.chapter_id IS NOT NULL, done.chapter_id IS NOT NULL, o.eligible_since,
               $HIDDEN, e.name
        FROM offline_copy o JOIN chapter c ON c.id = o.chapter_id
        JOIN manifest_revision m ON m.id = o.manifest_revision_id
        JOIN edition e ON e.id = c.edition_id JOIN series s ON s.id = e.series_id
        LEFT JOIN remote_chapter r ON r.chapter_id = c.id
        LEFT JOIN chapter_bookmark b ON b.chapter_id = c.id
        LEFT JOIN reading_progress p ON p.chapter_id = c.id
        LEFT JOIN chapter_completion done ON done.chapter_id = c.id AND done.generation = coalesce(p.generation, 0)
        ORDER BY e.rowid, r.position, r.listed DESC, r.rowid, c.rowid, m.revision
        """,
    ) { row ->
        val hidden = row.getLong(15) == 1L
        val since = if (row.isNull(14)) null else row.getLong(14)
        DownloadRecord(
            StoredDownload(
                OfflineCopyId(row.getText(0)), EditionId(row.getText(1)), ChapterId(row.getText(2)),
                if (hidden) "Hidden title" else listOfNotNull(row.getText(3), row.textOrNull(16)).joinToString(" · "),
                if (hidden) "Hidden chapter" else row.textOrNull(4) ?: row.textOrNull(5)?.let { "Chapter $it" } ?: "Chapter",
                row.getLong(6).toInt(), row.getLong(7) == 1L,
                OfflineCopyState.entries.single { it.code == row.getText(8) }, row.getLong(9) == 1L, row.getLong(10),
                removed = row.getLong(11) == 1L,
            ),
            bookmarked = row.getLong(12) == 1L,
            read = row.getLong(13) == 1L,
            rereading = since == REREADING,
            eligibleSince = since?.takeUnless { it == REREADING }?.let(Instant::fromEpochMilliseconds),
        )
    }

    override fun all(): List<OfflineCopyPages> = copies(where = "", arguments = emptyArray())

    override fun copy(id: OfflineCopyId): OfflineCopyPages? = copies("WHERE c.id = ?", arrayOf(id.value)).singleOrNull()

    override fun copyOf(chapterId: ChapterId, revisionId: ManifestRevisionId): OfflineCopy? =
        list("$COPY_COLUMNS WHERE c.chapter_id = ? AND c.manifest_revision_id = ?", chapterId.value, revisionId.value) { it.toCopy() }
            .singleOrNull()

    override fun pageToKeep(copyId: OfflineCopyId, pageId: PageId): PageToKeep? =
        list(
            """
            SELECT p.ordinal, p.content_sha256 FROM offline_copy c JOIN page p ON p.manifest_revision_id = c.manifest_revision_id
            WHERE c.id = ? AND p.id = ? AND p.content_sha256 IS NOT NULL AND p.failure IS NULL
            """,
            copyId.value, pageId.value,
        ) { PageToKeep(pageId, it.getLong(0).toInt(), it.getText(1)) }.singleOrNull()

    override fun ordinalOf(copyId: OfflineCopyId, pageId: PageId): Int? =
        list(
            """
            SELECT p.ordinal FROM offline_copy c JOIN page p ON p.manifest_revision_id = c.manifest_revision_id
            WHERE c.id = ? AND p.id = ? AND p.failure IS NULL
            """,
            copyId.value, pageId.value,
        ) { it.getLong(0).toInt() }.singleOrNull()

    private fun copies(where: String, arguments: Array<Any?>): List<OfflineCopyPages> {
        requireActive()
        val sql = """
            SELECT c.id, c.chapter_id, c.manifest_revision_id, c.state, c.kept, c.created_at, c.account_token, p.id, p.ordinal, o.byte_count, p.content_sha256
            FROM offline_copy c LEFT JOIN offline_page o ON o.copy_id = c.id LEFT JOIN page p ON p.id = o.page_id
            $where ORDER BY c.id, p.ordinal
        """
        return connection.prepare(sql.trimIndent()).use { row ->
            row.bindAll(*arguments)
            buildList {
                var copy: OfflineCopy? = null
                val pages = mutableListOf<OfflinePage>()
                while (row.step()) {
                    if (copy?.id?.value != row.getText(0)) {
                        copy?.let { add(OfflineCopyPages(it, pages.toList())) }
                        copy = row.toCopy()
                        pages.clear()
                    }
                    if (!row.isNull(7)) pages += OfflinePage(PageId(row.getText(7)), row.getLong(8).toInt(), row.getLong(9), row.getText(10))
                }
                copy?.let { add(OfflineCopyPages(it, pages.toList())) }
            }
        }
    }

    protected fun SQLiteStatement.toCopy() = OfflineCopy(
        OfflineCopyId(getText(0)),
        ChapterId(getText(1)),
        ManifestRevisionId(getText(2)),
        OfflineCopyState.entries.single { it.code == getText(3) },
        getLong(4) == 1L,
        Instant.fromEpochMilliseconds(getLong(5)),
        if (isNull(6)) null else AccountToken(getText(6)),
    )

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    protected fun execute(sql: String, vararg arguments: Any?) {
        requireActive()
        connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            statement.step()
        }
    }

    protected fun changes(): Long = list("SELECT changes()") { it.getLong(0) }.single()

    protected companion object {
        const val COPY_COLUMNS = "SELECT c.id, c.chapter_id, c.manifest_revision_id, c.state, c.kept, c.created_at, c.account_token FROM offline_copy c"
    }
}

/** Writes downloaded copies. A failure of any statement makes the whole transaction roll back, through [guard]. */
internal class SqlOfflineCopiesWriter(
    connection: SQLiteConnection,
    requireActive: () -> Unit,
    private val guard: WriteGuard,
) : SqlOfflineCopiesReader(connection, requireActive), OfflineCopiesWriter {

    override fun setKept(copy: OfflineCopyId, kept: Boolean) = guard.run {
        execute("UPDATE offline_copy SET kept = ? WHERE id = ? AND state <> 'releasing'", if (kept) 1 else 0, copy.value)
        if (changes() != 1L) stale("The download is gone.")
    }

    override fun rereading(chapter: ChapterId, generation: Long) = guard.run {
        execute(
            """
            UPDATE offline_copy SET eligible_since = ? WHERE chapter_id = ? AND state <> 'releasing'
            AND EXISTS (SELECT 1 FROM chapter_completion d LEFT JOIN reading_progress p ON p.chapter_id = d.chapter_id
                        WHERE d.chapter_id = offline_copy.chapter_id AND d.generation = ? AND d.generation = coalesce(p.generation, 0))
            """,
            REREADING, chapter.value, generation,
        )
    }

    override fun observeCompletion(copy: OfflineCopyId, now: Instant) = guard.run {
        val observed = now.toEpochMilliseconds().coerceAtMost(REREADING - 1)
        execute("UPDATE offline_copy SET eligible_since = ? WHERE id = ? AND eligible_since IS NULL", observed, copy.value)
    }

    override fun begin(chapterId: ChapterId, revisionId: ManifestRevisionId, at: Instant): OfflineCopy = guard.run {
        if (currentRevision(chapterId) != revisionId) stale("The chapter has other pages now.")
        copyOf(chapterId, revisionId)?.let { existing ->
            if (existing.state == OfflineCopyState.Releasing) stale("The download is being deleted.")
            return@run existing
        }
        val copy = OfflineCopy(OfflineCopyId.random(), chapterId, revisionId, OfflineCopyState.Partial, kept = false, createdAt = at)
        execute(
            """
            INSERT INTO offline_copy (id, chapter_id, manifest_revision_id, state, kept, created_at, eligible_since)
            VALUES (?, ?, ?, ?, 0, ?, (SELECT eligible_since FROM offline_copy WHERE chapter_id = ? AND eligible_since = ? LIMIT 1))
            """,
            copy.id.value, chapterId.value, revisionId.value, copy.state.code, at.toEpochMilliseconds(), chapterId.value, REREADING,
        )
        copy
    }

    override fun keepPage(
        copyId: OfflineCopyId,
        pageId: PageId,
        sha256: String,
        byteCount: Long,
        at: Instant,
        token: AccountToken,
    ): OfflineCopyState = guard.run {
        require(byteCount > 0) { "A kept page has bytes." }
        val copy = list("$COPY_COLUMNS WHERE c.id = ?", copyId.value) { it.toCopy() }.singleOrNull()
            ?: stale("The download was deleted.")
        if (copy.state == OfflineCopyState.Releasing) stale("The download is being deleted.")
        if (currentRevision(copy.chapterId) != copy.revisionId) stale("The chapter has other pages now.")
        val page = list(
            "SELECT content_sha256 IS ? AND failure IS NULL AND ifnull(byte_count = ?, 1) FROM page WHERE id = ? AND manifest_revision_id = ?",
            sha256, byteCount, pageId.value, copy.revisionId.value,
        ) { it.getLong(0) == 1L }.singleOrNull() ?: stale("The chapter has no such page.")
        if (!page) stale("The page has not been read completely, or it has other bytes or another size.")
        if (copy.accountToken != null && copy.accountToken != token) stale("The download has pages of another account.")
        execute("UPDATE offline_copy SET account_token = ? WHERE id = ?", token.value, copyId.value)
        execute(
            """
            INSERT INTO offline_page (copy_id, manifest_revision_id, page_id, byte_count, stored_at) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (copy_id, page_id) DO UPDATE SET byte_count = excluded.byte_count, stored_at = excluded.stored_at
            """,
            copyId.value, copy.revisionId.value, pageId.value, byteCount, at.toEpochMilliseconds(),
        )
        settle(copyId)
    }

    override fun dropPages(copyId: OfflineCopyId, pages: Collection<PageId>) = guard.run {
        if (copy(copyId) == null) return@run
        for (page in pages) execute("DELETE FROM offline_page WHERE copy_id = ? AND page_id = ?", copyId.value, page.value)
        if (settle(copyId) == OfflineCopyState.Partial) {
            execute("UPDATE offline_copy SET eligible_since = NULL WHERE id = ? AND eligible_since <> ?", copyId.value, REREADING)
        }
        Unit
    }

    override fun markReleasing(copyId: OfflineCopyId): Boolean = guard.run {
        execute("UPDATE offline_copy SET state = ? WHERE id = ?", OfflineCopyState.Releasing.code, copyId.value)
        changes() == 1L
    }

    override fun forget(copyId: OfflineCopyId) = guard.run {
        val state = list("SELECT state FROM offline_copy WHERE id = ?", copyId.value) { it.getText(0) }.singleOrNull() ?: return@run
        check(state == OfflineCopyState.Releasing.code) { "Only a download being deleted can be forgotten." }
        execute("DELETE FROM offline_page WHERE copy_id = ?", copyId.value)
        execute("DELETE FROM offline_copy WHERE id = ?", copyId.value)
    }

    /**
     * Makes a copy that is not being deleted complete or partial by the pages it has, and takes its account away once it
     * has none. Returns its state then.
     */
    private fun settle(copyId: OfflineCopyId): OfflineCopyState {
        execute(
            """
            UPDATE offline_copy SET state = CASE
                WHEN (SELECT count(*) FROM page WHERE manifest_revision_id = offline_copy.manifest_revision_id)
                    = (SELECT count(*) FROM offline_page WHERE copy_id = offline_copy.id) THEN 'complete'
                ELSE 'partial' END,
                account_token = CASE WHEN EXISTS (SELECT 1 FROM offline_page WHERE copy_id = offline_copy.id) THEN account_token END
            WHERE id = ? AND state <> 'releasing'
            """,
            copyId.value,
        )
        return list("SELECT state FROM offline_copy WHERE id = ?", copyId.value) { row -> OfflineCopyState.entries.single { it.code == row.getText(0) } }
            .singleOrNull() ?: stale("The download was deleted.")
    }

    private fun currentRevision(chapterId: ChapterId): ManifestRevisionId? =
        list("SELECT id FROM manifest_revision WHERE chapter_id = ? ORDER BY revision DESC LIMIT 1", chapterId.value) {
            ManifestRevisionId(it.getText(0))
        }.singleOrNull()

    private fun stale(message: String): Nothing = throw OfflineCopyStaleException(message)
}
