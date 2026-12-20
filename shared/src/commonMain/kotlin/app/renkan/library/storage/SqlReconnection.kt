package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import app.renkan.library.Agreement

internal enum class ReconnectionResult { Reconnected, AlreadyReconnected, Unknown }

/** Only an explicit pairing of every formerly remote chapter can give the edition live keys. */
internal class ReviewedReconnection private constructor(
    private val database: SQLiteConnection,
    private val edition: EditionId,
    private val ticket: SourceTicket,
    private val listing: RemoteEditionListing,
    private val keys: Map<ChapterId, String>,
    private val agreement: Agreement,
    private val hiddenCategory: CategoryId?,
    private val sites: Set<SiteOrigin>,
) {
    private val source = ticket.sourceId
    private val id = edition.value
    private val origin = database.prepare("SELECT origin FROM disconnected_remote_edition WHERE edition_id = ?").use {
        it.bindText(1, id)
        requireMatch(it.step())
        it.getLong(0)
    }

    private fun generations() = database.prepare(
        """
        SELECT c.chapter_id, coalesce(p.generation, 0)
        FROM disconnected_remote_chapter c LEFT JOIN reading_progress p ON p.chapter_id = c.chapter_id
        WHERE c.edition_id = ?
        """,
    ).use { rows ->
        rows.bindText(1, id)
        buildMap { while (rows.step()) put(ChapterId(rows.getText(0)), rows.getLong(1)) }
    }

    private val reviewed = generations()

    private fun checkCurrent(remote: SqlRemoteLibraryReader) {
        requireMatch(agreement.active && remote.sourceTicket(source) == ticket && remote.siteOrigins(source).containsAll(sites))
        requireMatch(remote.removedOf(edition) == false && remote.showsInListing(edition, hiddenCategory))
        requireMatch(remote.remoteEdition(edition) == null && !remote.editionHasAFile(edition))
        requireMatch(!remote.ownedBy(source, listing.seriesKey, edition))
        database.prepare(
            """
            SELECT 1 FROM reconnected_edition x JOIN remote_edition m ON m.edition_id = x.edition_id
            WHERE x.origin = ? AND m.source_instance_id <> ?
            UNION ALL
            SELECT 1 FROM remote_edition m JOIN reconnected_edition x ON x.edition_id = m.edition_id
            WHERE m.source_instance_id = ? AND x.origin <> ? LIMIT 1
            """,
        ).use {
            it.bindAll(origin, source.value, source.value, origin)
            requireMatch(!it.step())
        }
    }

    private var submitted = false

    fun submittedTo(connection: SQLiteConnection): Boolean {
        requireMatch(connection === database)
        return submitted
    }

    fun stored(remote: RemoteLibraryReader): Boolean {
        val live = remote.remoteEdition(edition) ?: return false
        if (live.sourceId != source || live.seriesKey != listing.seriesKey || live.editionKey != listing.editionKey) return false
        database.prepare("SELECT origin FROM reconnected_edition WHERE edition_id = ?").use {
            it.bindText(1, id)
            if (!it.step() || it.getLong(0) != origin) return false
        }
        val chapters = remote.remoteChapters(edition)
        return chapters.size == keys.size && chapters.all { keys[it.chapterId] == it.key }
    }

    fun confirm(connection: SQLiteConnection, remote: SqlRemoteLibraryWriter, ensureActive: () -> Unit) {
        requireMatch(!submittedTo(connection))
        checkCurrent(remote)
        requireMatch(generations() == reviewed)
        execute(
            """
            INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added)
            SELECT edition_id, ?, ?, ?, refreshed_at, added FROM disconnected_remote_edition WHERE edition_id = ? AND origin = ?
            """,
            source.value, listing.seriesKey, listing.editionKey, id, origin, expected = 1,
        )
        execute("INSERT INTO reconnected_edition (edition_id, origin) VALUES (?, ?)", id, origin, expected = 1)
        database.prepare(
            "INSERT INTO remote_chapter (chapter_id, edition_id, chapter_key, position, listed) VALUES (?, ?, ?, 0, 0)",
        ).use { insert ->
            for ((chapter, key) in keys) {
                ensureActive()
                insert.bindAll(chapter.value, id, key)
                insert.step()
                insert.reset()
            }
        }
        remote.storeChapters(edition, listing)
        val connected = remote.remoteChapters(edition)
        requireMatch(connected.size == keys.size)
        connected.forEachIndexed { position, chapter ->
            val selected = listing.chapters[position]
            requireMatch(chapter.listed && chapter.position == position && keys[chapter.chapterId] == selected.key)
            requireMatch(chapter.key == selected.key && chapter.name == selected.name && chapter.groups == selected.groups)
        }
        execute(
            """
            DELETE FROM disconnected_remote_chapter_group WHERE chapter_id IN
                (SELECT chapter_id FROM disconnected_remote_chapter WHERE edition_id = ?)
            """,
            id,
        )
        execute("DELETE FROM disconnected_remote_chapter WHERE edition_id = ?", id, expected = keys.size)
        execute("DELETE FROM disconnected_remote_edition WHERE edition_id = ?", id, expected = 1)
        requireMatch(agreement.active)
        ensureActive()
        submitted = true
    }

    private fun execute(sql: String, vararg arguments: Any?, expected: Int? = null) {
        database.prepare(sql).use {
            it.bindAll(*arguments)
            it.step()
        }
        if (expected != null) database.prepare("SELECT changes()").use {
            requireMatch(it.step() && it.getLong(0) == expected.toLong())
        }
    }

    companion object {
        fun review(
            connection: SQLiteConnection,
            remote: SqlRemoteLibraryReader,
            edition: EditionId,
            ticket: SourceTicket,
            listing: RemoteEditionListing,
            keys: Map<ChapterId, String>,
            agreement: Agreement,
            hiddenCategory: CategoryId?,
            sites: Set<SiteOrigin>,
        ): ReviewedReconnection {
            val picked = keys.toMap()
            val chosenKeys = picked.values.toSet()
            requireMatch(chosenKeys.size == picked.size)
            val chapters = listing.chapters.filter { it.key in chosenKeys }.map { it.copy(groups = it.groups.toList()) }
            requireMatch(chapters.size == picked.size && chapters.map { it.key }.toSet() == chosenKeys)
            val selected = listing.copy(chapters = chapters)
            return ReviewedReconnection(connection, edition, ticket, selected, picked, agreement, hiddenCategory, sites.toSet()).also {
                it.checkCurrent(remote)
                requireMatch(it.reviewed.keys == picked.keys)
            }
        }

        private fun requireMatch(matches: Boolean) {
            if (!matches) throw LibraryStaleStateException("The title or source no longer matches.")
        }
    }
}
