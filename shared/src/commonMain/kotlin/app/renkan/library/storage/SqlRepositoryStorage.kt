package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentKind
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Reads repositories within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlRepositoryReader(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
) : RepositoryReader {

    override fun repositories(): List<RepositoryRecord> =
        list("$REPOSITORY_QUERY ORDER BY r.rowid") { it.toRepository() }

    override fun repository(id: RepositoryId): RepositoryRecord? =
        list("$REPOSITORY_QUERY WHERE r.id = ?", id.value) { it.toRepository() }.singleOrNull()

    override fun catalog(id: RepositoryId): SourceCatalog? {
        val repository = repository(id) ?: return null
        val published = repository.published ?: return null
        val mirrors = HashMap<Long, MutableList<String>>()
        list("SELECT source_id, url FROM catalog_source_mirror WHERE repository_id = ? ORDER BY source_id, position", id.value) {
            mirrors.getOrPut(it.getLong(0)) { ArrayList() }.add(it.getText(1))
        }
        val sources = HashMap<Long, MutableList<CatalogSource>>()
        list(
            """
            SELECT package_position, source_id, name, language, home_url, message
            FROM catalog_source WHERE repository_id = ? ORDER BY package_position, position
            """,
            id.value,
        ) {
            val sourceId = it.getLong(1)
            sources.getOrPut(it.getLong(0)) { ArrayList() }.add(
                CatalogSource(SourceId(sourceId), it.getText(2), it.getText(3), it.getText(4), mirrors[sourceId].orEmpty(), it.textOrNull(5)),
            )
        }
        val packages = list(
            """
            SELECT position, name, package_name, apk_url, icon_url, jar_url, extension_library, version_code, version_name, content_warning
            FROM catalog_package WHERE repository_id = ? ORDER BY position
            """,
            id.value,
        ) {
            CatalogPackage(
                name = it.getText(1),
                packageName = it.getText(2),
                apkUrl = it.getText(3),
                iconUrl = it.getText(4),
                jarUrl = it.getText(5),
                extensionLibrary = it.getText(6),
                versionCode = it.getLong(7),
                versionName = it.getText(8),
                contentWarning = ContentWarning.of(it.getLong(9)),
                sources = sources[it.getLong(0)].orEmpty(),
            )
        }
        return SourceCatalog(published, packages, repository.separateListUrl)
    }

    override fun repositoriesListing(packageName: String): List<RepositoryRecord> = list(
        """
        $REPOSITORY_QUERY
        WHERE r.enabled = 1 AND EXISTS (SELECT 1 FROM catalog_package p WHERE p.repository_id = r.id AND p.package_name = ?)
        ORDER BY r.rowid
        """,
        packageName,
    ) { it.toRepository() }

    override fun approvedOrigins(id: RepositoryId): Set<String> =
        list("SELECT origin FROM repository_approved_origin WHERE repository_id = ?", id.value) { it.getText(0) }.toSet()

    override fun contentChoices(): ContentChoices {
        val choices = list("SELECT kind, value FROM catalog_choice ORDER BY kind, value") { it.getText(0) to it.getText(1) }
        return ContentChoices(
            languages = choices.filter { it.first == LANGUAGE }.mapTo(LinkedHashSet()) { it.second },
            content = choices.filter { it.first == CONTENT }.mapTo(LinkedHashSet()) { ContentKind.fromCode(it.second) },
        )
    }

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    protected fun execute(sql: String, vararg arguments: Any?) {
        list(sql, *arguments) {}
    }

    /** Prepares [sql] once and lets [block] run it with different arguments. */
    protected fun executeMany(sql: String, block: (PreparedRun) -> Unit) {
        requireActive()
        connection.prepare(sql).use { statement ->
            block(PreparedRun { arguments ->
                statement.reset()
                statement.clearBindings()
                statement.bindAll(*arguments)
                statement.step()
            })
        }
    }

    protected fun interface PreparedRun {
        fun with(vararg arguments: Any?)
    }

    private fun SQLiteStatement.toRepository(): RepositoryRecord {
        val snapshot = getLong(3)
        return RepositoryRecord(
            id = RepositoryId(getText(0)),
            address = getText(1),
            enabled = getLong(2) == 1L,
            snapshot = snapshot,
            published = if (snapshot == 0L) null else CatalogRepository(getText(4), getText(5), getText(6), getText(7), textOrNull(8), textOrNull(9)),
            separateListUrl = textOrNull(10),
            refreshedAt = if (isNull(11)) null else Instant.fromEpochMilliseconds(getLong(11)),
            packageCount = getLong(12).toInt(),
            sourceCount = getLong(13).toInt(),
            failure = textOrNull(14)?.let { RepositoryFailure(RefreshProblem.fromCode(it), Instant.fromEpochMilliseconds(getLong(15))) },
        )
    }

    protected companion object {
        const val LANGUAGE = "language"
        const val CONTENT = "content"

        private const val REPOSITORY_QUERY =
            """
            SELECT r.id, r.address, r.enabled, r.snapshot, r.name, r.badge_label, r.signing_key, r.website, r.discord, r.icon_url,
                r.separate_list_url, r.refreshed_at,
                (SELECT count(*) FROM catalog_package p WHERE p.repository_id = r.id),
                (SELECT count(*) FROM catalog_source s WHERE s.repository_id = r.id),
                r.failure, r.failed_at
            FROM source_repository r
            """
    }
}

/**
 * [settling] runs a change, ends the requests of sources that can no longer use what they did, and
 * keeps the transaction from committing when either fails.
 */
internal class SqlRepositoryWriter(connection: SQLiteConnection, requireActive: () -> Unit, private val settling: (() -> Unit) -> Unit) :
    SqlRepositoryReader(connection, requireActive), RepositoryWriter {

    override fun addRepository(address: String): RepositoryId {
        if (list("SELECT 1 FROM source_repository WHERE address = ?", address) {}.isNotEmpty()) throw RepositoryExistsException(address)
        val id = RepositoryId(Uuid.random().toString())
        execute("INSERT INTO source_repository (id, address) VALUES (?, ?)", id.value, address)
        return id
    }

    override fun beginRefresh(id: RepositoryId): RefreshTicket =
        list(
            "UPDATE source_repository SET request = request + 1 WHERE id = ? AND enabled = 1 RETURNING request, snapshot",
            id.value,
        ) { RefreshTicket(id, it.getLong(0), it.getLong(1)) }.singleOrNull() ?: stale("The repository was removed or is disabled.")

    override fun activateCatalog(ticket: RefreshTicket, catalog: SourceCatalog, at: Instant) = settling {
        val id = ticket.repositoryId.value
        val published = catalog.repository
        val replaced = list(
            """
            UPDATE source_repository SET request = request + 1, snapshot = snapshot + 1, name = ?, badge_label = ?, signing_key = ?,
                website = ?, discord = ?, icon_url = ?, separate_list_url = ?, refreshed_at = ?, failure = NULL, failed_at = NULL
            WHERE $TICKET_HOLDS RETURNING 1
            """,
            published.name, published.badgeLabel, published.signingKey, published.website, published.discord, published.iconUrl,
            catalog.separateListUrl, at.toEpochMilliseconds(), id, ticket.request, ticket.snapshot,
        ) {}
        if (replaced.isEmpty()) endedTicket()

        execute("DELETE FROM catalog_package WHERE repository_id = ?", id)
        executeMany("INSERT INTO catalog_package VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)") { insert ->
            catalog.packages.forEachIndexed { position, extension ->
                insert.with(
                    id, position, extension.packageName, extension.name, extension.apkUrl, extension.iconUrl, extension.jarUrl,
                    extension.extensionLibrary, extension.versionCode, extension.versionName, extension.contentWarning.code,
                )
            }
        }
        executeMany("INSERT INTO catalog_source VALUES (?, ?, ?, ?, ?, ?, ?, ?)") { insert ->
            catalog.packages.forEachIndexed { packagePosition, extension ->
                extension.sources.forEachIndexed { position, source ->
                    insert.with(id, source.id.value, packagePosition, position, source.name, source.language, source.homeUrl, source.message)
                }
            }
        }
        executeMany("INSERT INTO catalog_source_mirror VALUES (?, ?, ?, ?)") { insert ->
            catalog.sources.forEach { source ->
                source.mirrorUrls.forEachIndexed { position, url -> insert.with(id, source.id.value, position, url) }
            }
        }
    }

    override fun recordRefreshFailure(ticket: RefreshTicket, reason: RefreshProblem, at: Instant) {
        val recorded = list(
            "UPDATE source_repository SET request = request + 1, failure = ?, failed_at = ? WHERE $TICKET_HOLDS RETURNING 1",
            reason.code, at.toEpochMilliseconds(), ticket.repositoryId.value, ticket.request, ticket.snapshot,
        ) {}
        if (recorded.isEmpty()) endedTicket()
    }

    override fun setRepositoryEnabled(id: RepositoryId, enabled: Boolean) = settling {
        val changed = list(
            """
            UPDATE source_repository SET enabled = ?1, request = request + 1, snapshot = snapshot + (?1 = 0 AND snapshot > 0)
            WHERE id = ?2 RETURNING 1
            """,
            if (enabled) 1 else 0, id.value,
        ) {}
        if (changed.isEmpty()) stale("The repository was removed.")
        if (!enabled) execute("DELETE FROM extension_probe WHERE repository_id = ?", id.value)
    }

    override fun removeRepository(id: RepositoryId) = settling { execute("DELETE FROM source_repository WHERE id = ?", id.value) }

    override fun approveOrigin(id: RepositoryId, origin: String) {
        if (repository(id) == null) stale("The repository was removed.")
        execute("INSERT INTO repository_approved_origin VALUES (?, ?) ON CONFLICT DO NOTHING", id.value, origin)
    }

    override fun setContentChoices(choices: ContentChoices) = settling {
        execute("DELETE FROM catalog_choice")
        choices.languages.forEach { execute("INSERT INTO catalog_choice VALUES (?, ?)", LANGUAGE, it) }
        choices.content.forEach { execute("INSERT INTO catalog_choice VALUES (?, ?)", CONTENT, it.code) }
    }

    private fun endedTicket(): Nothing = stale("The repository was refreshed again, disabled or removed meanwhile.")

    private fun stale(message: String): Nothing {
        val failure = LibraryStaleStateException(message)
        settling { throw failure }
        throw failure
    }

    private companion object {
        const val TICKET_HOLDS = "id = ? AND enabled = 1 AND request = ? AND snapshot = ?"
    }
}
