package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.library.downloads.NextUnreadChapter
import kotlin.time.Instant

/** The request's chapter belongs to an edition in the library. */
private const val LIVE = "chapter_id IN (SELECT c.id FROM chapter c JOIN edition e ON e.id = c.edition_id WHERE e.removed_at IS NULL AND $EDITION_ADDED)"

/** Reads the download queue within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlDownloadsReader(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
) : DownloadRequestsReader {

    override fun requests(): List<DownloadRequest> = list("$REQUEST_COLUMNS ORDER BY position, sequence") { it.toRequest() }

    override fun request(id: DownloadRequestId): DownloadRequest? =
        list("$REQUEST_COLUMNS WHERE id = ?", id.value) { it.toRequest() }.singleOrNull()

    override fun requestFor(chapterId: ChapterId): DownloadRequest? =
        list("$REQUEST_COLUMNS WHERE chapter_id = ?", chapterId.value) { it.toRequest() }.singleOrNull()

    override fun candidates(editionId: EditionId): List<NextUnreadChapter> = list(
        """
        SELECT r.chapter_id, r.listed, done.chapter_id, i.read,
            EXISTS (
                SELECT 1 FROM offline_copy o WHERE o.chapter_id = r.chapter_id AND o.state = 'complete'
                    AND o.manifest_revision_id = (SELECT id FROM manifest_revision WHERE chapter_id = r.chapter_id ORDER BY revision DESC LIMIT 1)
            ),
            d.id, d.reason
        FROM remote_chapter r
        LEFT JOIN reading_progress p ON p.chapter_id = r.chapter_id
        LEFT JOIN chapter_completion done ON done.chapter_id = r.chapter_id AND done.generation = ifnull(p.generation, 0)
        LEFT JOIN imported_chapter i ON i.chapter_id = r.chapter_id AND i.generation = ifnull(p.generation, 0)
        LEFT JOIN download_request d ON d.chapter_id = r.chapter_id
        WHERE r.edition_id = ? ORDER BY r.position, r.listed DESC, r.rowid
        """,
        editionId.value,
    ) {
        NextUnreadChapter(
            id = ChapterId(it.getText(0)),
            listed = it.getLong(1) == 1L,
            completed = !it.isNull(2),
            claimed = !it.isNull(3) && it.getLong(3) == 1L,
            downloaded = it.getLong(4) == 1L,
            requested = !it.isNull(5),
            awaitingAccount = !it.isNull(6) && it.getText(6) == DownloadWait.AccountChanged.code,
        )
    }

    override fun next(now: Instant, skipping: Set<SourceInstanceId>, metered: Boolean): DownloadRequest? = list(
        """
        $REQUEST_COLUMNS WHERE state = 'queued' AND (next_attempt_at IS NULL OR next_attempt_at <= ?) AND $LIVE
            AND NOT EXISTS (SELECT 1 FROM offline_copy o WHERE o.chapter_id = download_request.chapter_id AND o.state = 'releasing')
            AND (? = 0 OR NOT EXISTS (
                SELECT 1 FROM chapter c JOIN download_rule r ON r.edition_id = c.edition_id
                WHERE c.id = download_request.chapter_id AND r.only_unmetered = 1
            ))
            AND chapter_id NOT IN (
                SELECT c.chapter_id FROM remote_chapter c JOIN remote_edition r ON r.edition_id = c.edition_id
                WHERE r.source_instance_id IN (${skipping.joinToString { "?" }})
            )
        ORDER BY position, sequence LIMIT 1
        """,
        now.toEpochMilliseconds(), if (metered) 1 else 0, *skipping.map { it.value }.toTypedArray(),
    ) { it.toRequest() }.singleOrNull()

    private fun SQLiteStatement.toRequest(): DownloadRequest {
        val reason = if (isNull(5)) null else getText(5)
        val status = when (val state = getText(4)) {
            DownloadState.Queued.code -> DownloadStatus.Queued(if (isNull(7)) null else Instant.fromEpochMilliseconds(getLong(7)))
            DownloadState.Waiting.code -> DownloadStatus.Waiting(DownloadWait.entries.single { it.code == reason })
            DownloadState.Paused.code -> DownloadStatus.Paused(DownloadPause.entries.single { it.code == reason })
            DownloadState.Failed.code -> DownloadStatus.Failed(DownloadFailure.entries.single { it.code == reason })
            else -> error("Unknown download state $state.")
        }
        return DownloadRequest(
            id = DownloadRequestId(getText(0)),
            chapterId = ChapterId(getText(1)),
            revisionId = if (isNull(2)) null else ManifestRevisionId(getText(2)),
            position = getLong(3).toInt(),
            status = status,
            attempts = getLong(6).toInt(),
            origin = DownloadOrigin.entries.single { it.code == getText(8) },
            requestedAt = Instant.fromEpochMilliseconds(getLong(9)),
        )
    }

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    /** Runs [sql] and returns how many rows it changed. */
    protected fun execute(sql: String, vararg arguments: Any?): Int {
        requireActive()
        connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            statement.step()
        }
        return list("SELECT changes()") { it.getLong(0).toInt() }.single()
    }

    private companion object {
        const val REQUEST_COLUMNS =
            "SELECT id, chapter_id, manifest_revision_id, position, state, reason, attempts, next_attempt_at, origin, requested_at FROM download_request"
    }
}

/** Writes the download queue. A failure of any statement makes the whole transaction roll back, through [guard]. */
internal class SqlDownloadsWriter(
    connection: SQLiteConnection,
    requireActive: () -> Unit,
    private val guard: WriteGuard,
) : SqlDownloadsReader(connection, requireActive), DownloadRequestsWriter {

    override fun enqueue(chapters: List<ChapterId>, origin: DownloadOrigin, at: Instant, confirmed: AccountConfirmation?): List<DownloadRequest> = guard.run {
        require(confirmed == null || origin == DownloadOrigin.Person) { "Only the person confirms an account." }
        val asked = chapters.distinct()
        for (chapter in asked) {
            val live = list(
                "SELECT e.removed_at IS NULL AND $EDITION_ADDED FROM chapter c JOIN edition e ON e.id = c.edition_id WHERE c.id = ?",
                chapter.value,
            ) { it.getLong(0) == 1L }.singleOrNull() ?: stale("The library has no such chapter.")
            if (!live) stale("The chapter's title is not in the library.")
            val existing = requestFor(chapter)
            if (existing == null) {
                execute(
                    """
                    INSERT INTO download_request (id, chapter_id, manifest_revision_id, position, sequence, state, attempts, origin, requested_at)
                    VALUES (?, ?, (SELECT id FROM manifest_revision WHERE chapter_id = ? ORDER BY revision DESC LIMIT 1),
                        (SELECT count(*) FROM download_request), (SELECT ifnull(max(sequence), 0) + 1 FROM download_request), 'queued', 0, ?, ?)
                    """,
                    DownloadRequestId.random().value, chapter.value, chapter.value, origin.code, at.toEpochMilliseconds(),
                )
            } else if (origin == DownloadOrigin.Person) {
                execute("UPDATE download_request SET origin = ? WHERE id = ?", origin.code, existing.id.value)
            }
            if (confirmed != null) {
                val request = checkNotNull(requestFor(chapter))
                goOnAs(request, confirmed)
                execute(
                    "UPDATE download_request SET state = 'queued', reason = NULL, next_attempt_at = NULL WHERE id = ? AND $CONFIRMING",
                    request.id.value,
                )
            }
        }
        asked.map { checkNotNull(requestFor(it)) }
    }

    override fun confirm(id: DownloadRequestId, confirmed: AccountConfirmation): Boolean = guard.run {
        val request = request(id) ?: return@run false
        val resumed = execute(
            "UPDATE download_request SET state = 'queued', reason = NULL, next_attempt_at = NULL WHERE id = ? AND $CONFIRMING AND $LIVE",
            id.value,
        ) == 1
        if (resumed) goOnAs(request, confirmed)
        resumed
    }

    /** Makes the pages that [request]'s copy kept count as [confirmed]'s account. */
    private fun goOnAs(request: DownloadRequest, confirmed: AccountConfirmation) {
        val source = list(
            "SELECT r.source_instance_id FROM remote_chapter c JOIN remote_edition r ON r.edition_id = c.edition_id WHERE c.chapter_id = ?",
            request.chapterId.value,
        ) { SourceInstanceId(it.getText(0)) }.singleOrNull()
        if (source != confirmed.source) stale("The chapter is not of the source the person confirmed.")
        val revision = request.revisionId ?: return
        execute(
            "UPDATE offline_copy SET account_token = ? WHERE chapter_id = ? AND manifest_revision_id = ? AND state <> 'releasing' AND account_token IS NOT NULL",
            confirmed.token.value, request.chapterId.value, revision.value,
        )
    }

    override fun finish(id: DownloadRequestId, expected: DownloadState, outcome: DownloadOutcome): Boolean = guard.run {
        if (expected != DownloadState.Queued) return@run false
        val request = request(id)?.takeIf { it.status.state == expected } ?: return@run false
        when (outcome) {
            DownloadOutcome.Downloaded -> delete(request)
            is DownloadOutcome.RetryAt -> return@run execute(
                "UPDATE download_request SET attempts = attempts + 1, next_attempt_at = ? WHERE id = ? AND $LIVE",
                outcome.at.toEpochMilliseconds(), id.value,
            ) == 1
            is DownloadOutcome.Wait -> execute(
                "UPDATE download_request SET state = 'waiting', reason = ?, next_attempt_at = NULL WHERE id = ?",
                outcome.reason.code, id.value,
            )
            is DownloadOutcome.Fail -> execute(
                "UPDATE download_request SET state = 'failed', reason = ?, attempts = attempts + 1, next_attempt_at = NULL WHERE id = ?",
                outcome.reason.code, id.value,
            )
        }
        true
    }

    override fun usePages(id: DownloadRequestId, expected: DownloadState, revisionId: ManifestRevisionId): Boolean = guard.run {
        if (expected != DownloadState.Failed) return@run false
        val request = request(id)?.takeIf { it.status.state == expected } ?: return@run false
        setPages(request, revisionId)
        true
    }

    private fun setPages(request: DownloadRequest, revisionId: ManifestRevisionId) {
        val ofChapter = list("SELECT 1 FROM manifest_revision WHERE id = ? AND chapter_id = ?", revisionId.value, request.chapterId.value) { true }
        if (ofChapter.isEmpty()) stale("The chapter has no such pages.")
        execute("UPDATE download_request SET manifest_revision_id = ? WHERE id = ?", revisionId.value, request.id.value)
    }

    override fun pinPages(id: DownloadRequestId, expected: DownloadState, revisionId: ManifestRevisionId): Boolean = guard.run {
        val request = request(id)?.takeIf { it.status.state == expected && it.revisionId == null } ?: return@run false
        setPages(request, revisionId)
        true
    }

    override fun pause(id: DownloadRequestId, expected: DownloadState): Boolean = guard.run {
        execute(
            """
            UPDATE download_request SET state = 'paused', reason = ?, next_attempt_at = NULL
            WHERE id = ? AND state = ? AND state IN ('queued', 'waiting') AND $NOT_CONFIRMING
            """,
            DownloadPause.ByPerson.code, id.value, expected.code,
        ) == 1
    }

    override fun resume(id: DownloadRequestId, expected: DownloadStatus): Boolean = guard.run {
        val reason = when (expected) {
            is DownloadStatus.Waiting -> expected.reason.code
            is DownloadStatus.Paused -> expected.reason.code
            is DownloadStatus.Queued, is DownloadStatus.Failed -> return@run false
        }
        execute(
            "UPDATE download_request SET state = 'queued', reason = NULL, next_attempt_at = NULL WHERE id = ? AND state = ? AND reason = ? AND $NOT_CONFIRMING AND $LIVE",
            id.value, expected.state.code, reason,
        ) == 1
    }

    override fun retry(id: DownloadRequestId, expected: DownloadState): Boolean = guard.run {
        if (expected != DownloadState.Failed) return@run false
        execute(
            "UPDATE download_request SET state = 'queued', reason = NULL, attempts = 0, next_attempt_at = NULL WHERE id = ? AND state = ? AND $LIVE",
            id.value, expected.code,
        ) == 1
    }

    override fun moveTo(id: DownloadRequestId, expected: DownloadState, position: Int): Boolean = guard.run {
        require(position >= 0) { "A position is counted from 0." }
        val request = request(id)?.takeIf { it.status.state == expected } ?: return@run false
        val last = list("SELECT count(*) - 1 FROM download_request") { it.getLong(0).toInt() }.single()
        val target = minOf(position, last)
        val from = request.position
        when {
            target < from -> execute("UPDATE download_request SET position = position + 1 WHERE position >= ? AND position < ?", target, from)
            target > from -> execute("UPDATE download_request SET position = position - 1 WHERE position > ? AND position <= ?", from, target)
        }
        execute("UPDATE download_request SET position = ? WHERE id = ?", target, id.value)
        true
    }

    override fun cancel(id: DownloadRequestId, expected: DownloadState): Boolean = guard.run {
        val request = request(id)?.takeIf { it.status.state == expected } ?: return@run false
        delete(request)
        true
    }

    override fun pauseAll(): Int = guard.run {
        execute(
            "UPDATE download_request SET state = 'paused', reason = ?, next_attempt_at = NULL WHERE state IN ('queued', 'waiting') AND $NOT_CONFIRMING",
            DownloadPause.ByPerson.code,
        )
    }

    override fun resumeAll(): Int = guard.run {
        execute("UPDATE download_request SET state = 'queued', reason = NULL WHERE state = 'paused' AND reason = ? AND $LIVE", DownloadPause.ByPerson.code)
    }

    override fun pauseFor(editionId: EditionId): Int = guard.run {
        execute(
            """
            UPDATE download_request SET state = 'paused', reason = ?1, next_attempt_at = NULL
            WHERE chapter_id IN (SELECT id FROM chapter WHERE edition_id = ?2)
                AND state IN ('queued', 'waiting', 'paused') AND reason IS NOT ?1 AND $NOT_CONFIRMING
            """,
            DownloadPause.EditionRemoved.code, editionId.value,
        )
    }

    override fun awaitAccount(source: SourceInstanceId, token: AccountToken): Int = guard.run {
        execute(
            """
            UPDATE download_request SET state = 'waiting', reason = ?, next_attempt_at = NULL
            WHERE $NOT_CONFIRMING
                AND chapter_id IN (
                    SELECT c.chapter_id FROM remote_chapter c JOIN remote_edition r ON r.edition_id = c.edition_id
                    WHERE r.source_instance_id = ?
                )
                AND EXISTS (
                    SELECT 1 FROM offline_copy o
                    WHERE o.chapter_id = download_request.chapter_id AND o.manifest_revision_id = download_request.manifest_revision_id
                        AND o.state = 'partial' AND o.account_token <> ?
                )
            """,
            DownloadWait.AccountChanged.code, source.value, token.value,
        )
    }

    override fun resumeWaiting(): Int = guard.run {
        execute(
            "UPDATE download_request SET state = 'queued', reason = NULL, next_attempt_at = NULL WHERE state = 'waiting' AND $NOT_CONFIRMING AND $LIVE",
        )
    }

    /** Deletes the request and closes the gap it leaves in the queue. */
    private fun delete(request: DownloadRequest) {
        execute("DELETE FROM download_request WHERE id = ?", request.id.value)
        execute("UPDATE download_request SET position = position - 1 WHERE position > ?", request.position)
    }

    private fun stale(message: String): Nothing = throw DownloadRequestStaleException(message)

    private companion object {
        /** The request waits for the person to confirm the source's new account, which only [confirm] or their own [enqueue] ends. */
        const val CONFIRMING = "state = 'waiting' AND reason = 'account_changed'"

        const val NOT_CONFIRMING = "NOT ($CONFIRMING)"
    }
}
