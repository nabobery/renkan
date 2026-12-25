package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.activation.RuntimePackage
import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import app.renkan.source.FilterChoice
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
import app.renkan.source.SourceQuery
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Reads remote sources within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlRemoteLibraryReader(private val connection: SQLiteConnection, private val requireActive: () -> Unit) :
    RemoteLibraryReader {

    override fun sources(): List<SourceInstance> = list("$SOURCE_QUERY ORDER BY rowid") { it.toSource() }

    override fun source(id: SourceInstanceId): SourceInstance? = list("$SOURCE_QUERY WHERE id = ?", id.value) { it.toSource() }.singleOrNull()

    override fun sourceTicket(id: SourceInstanceId): SourceTicket =
        list(
            """
            SELECT connection, digest FROM (SELECT i.connection, i.enabled, $USABLE_EXTENSION AS digest FROM source_instance i WHERE i.id = ?)
            WHERE enabled = 1 AND digest IS NOT NULL
            """,
            id.value,
        ) { SourceTicket(id, it.getLong(0), Sha256(it.getText(1))) }.singleOrNull() ?: stale("The source is off or no longer connected.")

    override fun siteOrigins(id: SourceInstanceId): Set<SiteOrigin> =
        list("SELECT origin FROM source_origin WHERE source_instance_id = ? ORDER BY rowid", id.value) { SiteOrigin.stored(it.getText(0)) }.toSet()

    override fun remoteEdition(editionId: EditionId): RemoteEdition? =
        list("SELECT source_instance_id, series_key, edition_key, refreshed_at FROM remote_edition WHERE edition_id = ?", editionId.value) {
            RemoteEdition(
                editionId, SourceInstanceId(it.getText(0)), it.getText(1), it.textOrNull(2), Instant.fromEpochMilliseconds(it.getLong(3)),
            )
        }.singleOrNull()

    override fun remoteEditionOf(chapterId: ChapterId): EditionId? =
        list("SELECT edition_id FROM remote_chapter WHERE chapter_id = ?", chapterId.value) { EditionId(it.getText(0)) }.singleOrNull()

    override fun isListed(chapterId: ChapterId): Boolean? =
        list("SELECT listed FROM remote_chapter WHERE chapter_id = ?", chapterId.value) { it.getLong(0) == 1L }.singleOrNull()

    override fun remoteChapters(editionId: EditionId): List<RemoteChapter> {
        val groups = list(
            "SELECT g.chapter_id, g.name FROM remote_chapter_group g JOIN remote_chapter r ON r.chapter_id = g.chapter_id WHERE r.edition_id = ? ORDER BY g.position",
            editionId.value,
        ) { it.getText(0) to it.getText(1) }.groupBy({ it.first }, { it.second })
        return list(
            """
            SELECT r.chapter_id, r.chapter_key, r.name, r.position, r.listed, c.number FROM remote_chapter r JOIN chapter c ON c.id = r.chapter_id
            WHERE r.edition_id = ? ORDER BY r.position, r.listed DESC, r.rowid
            """,
            editionId.value,
        ) {
            RemoteChapter(
                ChapterId(it.getText(0)), it.getText(1), it.textOrNull(2), it.getLong(3).toInt(), it.getLong(4) == 1L,
                it.textOrNull(5), groups[it.getText(0)].orEmpty(),
            )
        }
    }

    override fun savedSearches(source: SourceInstanceId): List<SavedSearch> {
        val steps = list(
            """
            SELECT t.search_id, t.position, t.name, t.earlier, t.among FROM saved_search_filter_step t JOIN saved_search s ON s.id = t.search_id
            WHERE s.source_instance_id = ? ORDER BY t.depth
            """,
            source.value,
        ) { (it.getText(0) to it.getLong(1)) to FilterStep(it.getText(2), it.getLong(3).toInt(), it.getLong(4).toInt()) }.groupBy({ it.first }, { it.second })
        val filters = list(
            """
            SELECT f.search_id, f.position, f.kind, f.label, f.number, f.among, f.ascending FROM saved_search_filter f JOIN saved_search s ON s.id = f.search_id
            WHERE s.source_instance_id = ? ORDER BY f.position
            """,
            source.value,
        ) {
            val value = when (val kind = it.getText(2)) {
                "option" -> FilterValue.Option(FilterStep(it.getText(3), it.getLong(4).toInt(), it.getLong(5).toInt()))
                "text" -> FilterValue.Text(it.getText(3))
                "toggle" -> FilterValue.Toggle(it.getLong(4) == 1L)
                "include" -> FilterValue.Include(IncludeRule.entries[it.getLong(4).toInt()])
                "sort" -> FilterValue.Sort(FilterStep(it.getText(3), it.getLong(4).toInt(), it.getLong(5).toInt()), it.getLong(6) == 1L)
                else -> error("No filter is of kind $kind.")
            }
            it.getText(0) to FilterChoice(steps[it.getText(0) to it.getLong(1)].orEmpty(), value)
        }.groupBy({ it.first }, { it.second })
        return list("SELECT id, name, query FROM saved_search WHERE source_instance_id = ? ORDER BY rowid", source.value) {
            SavedSearch(SavedSearchId(it.getText(0)), it.getText(1), SourceQuery.Search(it.getText(2), filters[it.getText(0)].orEmpty()))
        }
    }

    override fun editionsTitled(title: String): List<EditionId> {
        val wanted = title.comparable()
        return list(
            """
            SELECT e.id, s.title FROM edition e JOIN series s ON s.id = e.series_id
            WHERE e.removed_at IS NULL AND $EDITION_ADDED
                AND NOT ($HIDDEN AND (
                    EXISTS (SELECT 1 FROM imported_edition i WHERE i.edition_id = e.id)
                    OR EXISTS (SELECT 1 FROM disconnected_imported_edition i WHERE i.edition_id = e.id)
                ))
            ORDER BY e.rowid
            """,
        ) { EditionId(it.getText(0)) to it.getText(1) }.filter { it.second.comparable() == wanted }.map { it.first }
    }

    override fun isInLibrary(source: SourceInstanceId, seriesKey: String, editionKey: String?): Boolean = list(
        """
        SELECT 1 FROM remote_edition m JOIN edition e ON e.id = m.edition_id
        WHERE m.source_instance_id = ? AND m.series_key = ? AND m.edition_key IS ? AND m.added = 1 AND e.removed_at IS NULL
        """,
        source.value, seriesKey, editionKey,
    ) {}.isNotEmpty()

    /** Without differences in case or in the white space between words, whichever characters that is made of. */
    private fun String.comparable(): String =
        map { if (it.isWhitespace()) ' ' else it }.joinToString("").split(' ').filter { it.isNotEmpty() }.joinToString(" ").lowercase()

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    /** Whether [editionId] is out of the library, or null when the library has no such edition. */
    internal fun removedOf(editionId: EditionId): Boolean? =
        list("SELECT removed_at IS NOT NULL FROM edition WHERE id = ?", editionId.value) { it.getLong(0) == 1L }.singleOrNull()

    /** The format the collection of an import is written in, or null when the library has no such collection. */
    internal fun importFormatOf(collection: ImportCollectionId): ImportFormat? =
        list("SELECT format FROM import_collection WHERE id = ?", collection.value) { it.getText(0) }.singleOrNull()
            ?.let { code -> ImportFormat.entries.singleOrNull { it.code == code } }

    /** Whether any file or folder on this device is bound to [editionId] or to one of its chapters. */
    internal fun editionHasAFile(editionId: EditionId): Boolean = list(
        """
        SELECT 1 FROM local_file_binding b
        WHERE b.edition_id = ? OR EXISTS (SELECT 1 FROM chapter c WHERE c.id = b.chapter_id AND c.edition_id = ?) LIMIT 1
        """,
        editionId.value, editionId.value,
    ) { true }.isNotEmpty()

    /** Whether an edition of [source] other than [except] holds [seriesKey], under any edition key. */
    internal fun ownedBy(source: SourceInstanceId, seriesKey: String, except: EditionId): Boolean = list(
        "SELECT 1 FROM remote_edition WHERE source_instance_id = ? AND series_key = ? AND edition_id <> ? LIMIT 1",
        source.value, seriesKey, except.value,
    ) { true }.isNotEmpty()

    internal fun RemoteEditionListing.snapshot(): RemoteEditionListing = copy(chapters = chapters.toList())

    protected fun stale(message: String): Nothing = throw LibraryStaleStateException(message)

    /**
     * What linking [editionId] to [source] with [listing] would do, as [linkImportedEdition] would write
     * it. The checks are the same ones, read without writing, and each refusal says which it is.
     */
    override fun sourceLinkOffer(
        editionId: EditionId,
        source: SourceInstanceId,
        listing: RemoteEditionListing,
        hiddenCategory: CategoryId?,
    ): SourceLinkOffer {
        val snapshot = try {
            listing.snapshot()
        } catch (_: IllegalArgumentException) {
            return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        }
        val imports = SqlImportReader(connection, requireActive)
        val imported = imports.title(editionId) ?: return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        if (importFormatOf(imported.collection) != ImportFormat.Android) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        val configured = source(source) ?: return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        // The key the backup holds is compared as text, so another spelling of one ID names no source.
        val stated = SourceId.parse(imported.facts.sourceKey)
        if (stated == null || stated != configured.configuration.sourceId) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        if (removedOf(editionId) != false) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        if (!showsInListing(editionId, hiddenCategory)) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        if (editionHasAFile(editionId) || remoteEdition(editionId) != null) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        val collectionSource = imports.collectionSource(imported.collection)
        if (collectionSource != null && collectionSource != source) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        if (snapshot.seriesKey != imported.facts.seriesKey) return SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)
        if (ownedBy(source, snapshot.seriesKey, except = editionId)) return SourceLinkOffer.Refused(SourceLinkRefusal.KeptSeparately)
        val keys = imports.chapters(editionId).map { it.facts.key }
        if (keys.isNotEmpty() && snapshot.chapters.none { it.key in keys }) return SourceLinkOffer.Refused(SourceLinkRefusal.NoChapterInCommon)
        return SourceLinkOffer.Offer(sourceLinkCounts(keys, snapshot))
    }

    /**
     * Whether [editionId] shows in the listing that reveals [hiddenCategory]: the members of that live
     * hidden category with one, and the editions outside every hidden category without one.
     */
    internal fun showsInListing(editionId: EditionId, hiddenCategory: CategoryId?): Boolean = if (hiddenCategory == null) {
        list("SELECT 1 FROM edition e WHERE e.id = ? AND NOT $HIDDEN", editionId.value) { true }.isNotEmpty()
    } else {
        list(
            """
            SELECT 1 FROM edition e JOIN edition_category m ON m.edition_id = e.id JOIN category k ON k.id = m.category_id
            WHERE e.id = ? AND k.hidden = 1 AND k.id = ?
            """,
            editionId.value, hiddenCategory.value,
        ) { true }.isNotEmpty()
    }

    private fun SQLiteStatement.toSource() = SourceInstance(
        id = SourceInstanceId(getText(0)),
        configuration = SourceConfiguration(
            getText(1), SourceId(getLong(2)), textOrNull(3)?.let(SourceServer::stored), SourceProfileId(getText(4)),
        ),
        repositoryId = textOrNull(5)?.let(::RepositoryId),
        repositoryAddress = getText(6),
        signer = Sha256(getText(7)),
        labels = SourceLabels(textOrNull(8), getText(9), textOrNull(10)),
        enabled = getLong(11) == 1L,
        connection = getLong(12),
    )

    protected companion object {
        /** The digest of the version that source `i` can use now, or null. */
        const val USABLE_EXTENSION =
            """
            (SELECT v.digest FROM extension_version v JOIN source_repository r ON r.id = v.repository_id AND r.enabled = 1
            WHERE v.package_name = i.package_name AND v.role = 'active' AND v.repository_id = i.repository_id AND v.signer = i.signer)
            """

        /** The digest of the Runtime that extensions can use now, or null. */
        const val USABLE_RUNTIME =
            """
            (SELECT v.digest FROM extension_version v JOIN source_repository r ON r.id = v.repository_id AND r.enabled = 1
            WHERE v.package_name = '${RuntimePackage.NAME}' AND v.role = 'active')
            """

        private const val SOURCE_QUERY =
            """
            SELECT id, package_name, source_id, server, profile_id, repository_id, repository_address, signer,
                name, language, profile_name, enabled, connection
            FROM source_instance
            """
    }
}

/** Runs a write and keeps its transaction from committing when the write fails. */
internal interface WriteGuard {
    fun <T> run(write: () -> T): T
}

internal class SqlRemoteLibraryWriter(
    connection: SQLiteConnection,
    requireActive: () -> Unit,
    private val guard: WriteGuard,
    /** What was imported, so a title from a backup is linked by the facts the library holds for it. */
    private val imports: () -> ImportReader,
) : SqlRemoteLibraryReader(connection, requireActive), RemoteLibraryWriter {

    /**
     * Ends the requests of every source whose repository is gone or whose usable extension differs
     * from when this last ran, and of all sources when the usable Runtime does. The library does not
     * know which extensions use the Runtime, and a request that is ended needlessly only has to be
     * made again. Running this after each change of a repository or an active version, and before each
     * commit, makes going away and coming back two changes, so a request from before both stays ended
     * although the source looks the same again. A catalog refresh, a check of the active version, and
     * a trial of another one that fails change nothing here.
     */
    fun settleConnections() = guard.run {
        execute(
            """
            UPDATE source_instance AS i SET
                connection = connection + 1, connected_repository_id = repository_id, extension = $USABLE_EXTENSION, runtime = $USABLE_RUNTIME
            WHERE connected_repository_id IS NOT repository_id OR extension IS NOT $USABLE_EXTENSION OR runtime IS NOT $USABLE_RUNTIME
            """,
        )
    }

    // Reads settle first, so a connection or ticket read after a change in the same transaction outlives its commit.

    override fun sources(): List<SourceInstance> {
        settleConnections()
        return super.sources()
    }

    override fun source(id: SourceInstanceId): SourceInstance? {
        settleConnections()
        return super.source(id)
    }

    override fun sourceTicket(id: SourceInstanceId): SourceTicket {
        settleConnections()
        return super.sourceTicket(id)
    }

    override fun addSource(configuration: SourceConfiguration, origin: SourceOrigin, labels: SourceLabels, sites: Set<SiteOrigin>): SourceInstanceId = guard.run {
        require(configuration.server == null || sites.isEmpty()) { "A source on a server uses no other sites." }
        val address = approvedAddress(configuration, origin)
        requireUnused(configuration, origin, except = null)
        val id = SourceInstanceId(newId())
        execute(
            """
            INSERT INTO source_instance
                (id, package_name, source_id, server, profile_id, repository_id, repository_address, signer, name, language, profile_name)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id.value, configuration.packageName, configuration.sourceId.value, configuration.server?.address, configuration.profile.value,
            origin.repositoryId.value, address, origin.signer.hex, labels.name, labels.language, labels.profileName,
        )
        sites.forEach { approveSite(id, it) }
        settleConnections()
        id
    }

    override fun approveSite(id: SourceInstanceId, site: SiteOrigin) = guard.run {
        require(requireSource(id).configuration.server == null) { "A source on a server uses no other sites." }
        val known = siteOrigins(id)
        if (site in known) return@run
        require(known.size < MAX_SITES) { "A source may use $MAX_SITES sites." }
        execute("INSERT INTO source_origin (source_instance_id, origin) VALUES (?, ?)", id.value, site.address)
    }

    override fun removeSite(id: SourceInstanceId, site: SiteOrigin) = guard.run {
        if (site !in siteOrigins(id)) return@run
        execute("DELETE FROM source_origin WHERE source_instance_id = ? AND origin = ?", id.value, site.address)
        endPermission(id)
    }

    override fun endPermission(id: SourceInstanceId) = guard.run {
        requireSource(id)
        execute("UPDATE source_instance SET connection = connection + 1 WHERE id = ?", id.value)
    }

    override fun saveSearch(source: SourceInstanceId, name: String, query: SourceQuery.Search): SavedSearchId = guard.run {
        requireSource(source)
        val known = list("SELECT id FROM saved_search WHERE source_instance_id = ? AND name = ?", source.value, name) { it.getText(0) }.singleOrNull()
        val id = known ?: newId()
        if (known == null) {
            execute("INSERT INTO saved_search (id, source_instance_id, name, query) VALUES (?, ?, ?, ?)", id, source.value, name, query.text)
        } else {
            execute("UPDATE saved_search SET query = ? WHERE id = ?", query.text, id)
            execute("DELETE FROM saved_search_filter WHERE search_id = ?", id)
        }
        query.filters.forEachIndexed { position, choice ->
            val (kind, label, number, among, ascending) = when (val value = choice.value) {
                is FilterValue.Option -> listOf("option", value.option.name, value.option.earlier, value.option.among, null)
                is FilterValue.Text -> listOf("text", value.text, null, null, null)
                is FilterValue.Toggle -> listOf("toggle", null, if (value.on) 1 else 0, null, null)
                is FilterValue.Include -> listOf("include", null, value.rule.ordinal, null, null)
                is FilterValue.Sort -> listOf("sort", value.option.name, value.option.earlier, value.option.among, if (value.ascending) 1 else 0)
            }
            execute(
                "INSERT INTO saved_search_filter (search_id, position, kind, label, number, among, ascending) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, position, kind, label, number, among, ascending,
            )
            choice.path.forEachIndexed { depth, step ->
                execute(
                    "INSERT INTO saved_search_filter_step (search_id, position, depth, name, earlier, among) VALUES (?, ?, ?, ?, ?, ?)",
                    id, position, depth, step.name, step.earlier, step.among,
                )
            }
        }
        SavedSearchId(id)
    }

    override fun deleteSavedSearch(id: SavedSearchId) = guard.run { execute("DELETE FROM saved_search WHERE id = ?", id.value) }

    override fun setSourceLabels(id: SourceInstanceId, labels: SourceLabels) = guard.run {
        requireSource(id)
        execute(
            "UPDATE source_instance SET name = ?, language = ?, profile_name = ? WHERE id = ?",
            labels.name, labels.language, labels.profileName, id.value,
        )
    }

    override fun setSourceEnabled(id: SourceInstanceId, enabled: Boolean) = guard.run {
        requireSource(id)
        execute(
            "UPDATE source_instance SET enabled = ?1, connection = connection + 1 WHERE id = ?2 AND enabled <> ?1",
            if (enabled) 1 else 0, id.value,
        )
    }

    override fun reconnectSource(id: SourceInstanceId, expectedConnection: Long, origin: SourceOrigin) = guard.run {
        val source = requireSource(id)
        if (source.connection != expectedConnection) stale("The source was turned off or on or connected again meanwhile.")
        val address = approvedAddress(source.configuration, origin)
        requireUnused(source.configuration, origin, except = id)
        execute(
            """
            UPDATE source_instance SET repository_id = ?, repository_address = ?, signer = ?, enabled = 1, connection = connection + 1
            WHERE id = ?
            """,
            origin.repositoryId.value, address, origin.signer.hex, id.value,
        )
        settleConnections()
    }

    override fun addEdition(ticket: SourceTicket, listing: RemoteEditionListing, at: Instant): RemoteAddResult = guard.run {
        val edition = listing.snapshot()
        requireCurrent(ticket)
        val known = storedEdition(ticket.sourceId, edition)
        if (known == null) {
            val (seriesId, editionId) = create(ticket.sourceId, edition, added = true, at)
            return@run RemoteAddResult(seriesId, editionId, RemoteAddOutcome.Added)
        }
        // What a backup says about the library is only changed by Add to library and Restore.
        if (known.imported) {
            if (known.isMember) return@run RemoteAddResult(known.seriesId, known.id, RemoteAddOutcome.AlreadyInLibrary, imported = true)
            throw ImportedEditionException()
        }
        val outcome = when {
            !known.added -> RemoteAddOutcome.Added
            known.removed -> RemoteAddOutcome.Restored
            else -> return@run RemoteAddResult(known.seriesId, known.id, RemoteAddOutcome.AlreadyInLibrary)
        }
        execute("UPDATE remote_edition SET added = 1 WHERE edition_id = ?", known.id.value)
        execute("UPDATE edition SET removed_at = NULL WHERE id = ?", known.id.value)
        store(known.id, edition, at)
        RemoteAddResult(known.seriesId, known.id, outcome)
    }

    override fun keepForReading(ticket: SourceTicket, listing: RemoteEditionListing, at: Instant): EditionId = guard.run {
        val edition = listing.snapshot()
        requireCurrent(ticket)
        storedEdition(ticket.sourceId, edition)?.id ?: create(ticket.sourceId, edition, added = false, at).second
    }

    override fun linkImportedEdition(link: SourceLinkWrite): SourceLink = guard.run {
        val listing = link.listing.snapshot()
        requireCurrent(link.ticket)
        val imported = imports().title(link.editionId) ?: notEligible()
        if (imported.collection != link.collection) notEligible()
        if (importFormatOf(imported.collection) != ImportFormat.Android) notEligible()
        val source = requireSource(link.ticket.sourceId)
        // The key the backup holds is compared as text, so another spelling of one ID names no source.
        val stated = SourceId.parse(imported.facts.sourceKey)
        if (stated == null || stated != source.configuration.sourceId) notEligible()
        val removed = removedOf(link.editionId) ?: notEligible()
        if (removed) notEligible()
        // A title outside the library changes only while the hidden category that shows it is revealed.
        if (!showsInListing(link.editionId, link.hiddenCategory)) notEligible()
        if (remoteEdition(link.editionId) != null) stale("The title has a source already.")
        if (editionHasAFile(link.editionId)) notEligible()
        val collectionSource = imports().collectionSource(link.collection)
        if (collectionSource != null && collectionSource != link.ticket.sourceId) notEligible()
        if (listing.seriesKey != imported.facts.seriesKey) stale("The listing is of another title.")
        if (ownedBy(link.ticket.sourceId, listing.seriesKey, except = link.editionId)) throw SourceLinkOwnedException()
        val importedKeys = imports().chapters(link.editionId).mapTo(HashSet()) { it.facts.key }
        if (importedKeys.isNotEmpty() && listing.chapters.none { it.key in importedKeys }) throw SourceLinkNoOverlapException()
        // The person confirmed these numbers, so a listing or a title that gives others is not what they agreed to.
        if (sourceLinkCounts(importedKeys, listing) != link.counts) stale("The library changed since the chapters were counted.")
        execute(
            """
            INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            link.editionId.value, link.ticket.sourceId.value, listing.seriesKey, listing.editionKey, link.at.toEpochMilliseconds(),
            if (imported.added) 1 else 0,
        )
        store(link.editionId, listing, link.at)
        checkNotNull(imports().importedLink(link.editionId)) { "The library lost the link it stored." }
    }

    override fun beginRefresh(editionId: EditionId): EditionRefreshTicket = guard.run {
        val edition = edition(editionId)
        if (edition == null || !edition.added || edition.removed) stale("The edition is not in the library.")
        beginUpdate(edition)
    }

    override fun beginOpening(editionId: EditionId): EditionRefreshTicket = guard.run {
        beginUpdate(edition(editionId) ?: stale("The edition has no source."))
    }

    override fun refreshEdition(ticket: EditionRefreshTicket, listing: RemoteEditionListing, at: Instant): RefreshedEdition = guard.run {
        val edition = listing.snapshot()
        requireCurrent(ticket.source)
        val stored = remoteEdition(ticket.editionId) ?: stale("The edition has no source.")
        require(stored.seriesKey == edition.seriesKey && stored.editionKey == edition.editionKey) { "The listing is of another edition." }
        val current = list(
            "SELECT 1 FROM remote_edition WHERE edition_id = ? AND source_instance_id = ? AND request = ?",
            ticket.editionId.value, ticket.source.sourceId.value, ticket.request,
        ) {}
        if (current.isEmpty()) stale("The edition was refreshed again or removed meanwhile.")
        RefreshedEdition(store(ticket.editionId, edition, at))
    }

    override fun storePages(ticket: SourceTicket, chapterId: ChapterId, replacing: ManifestRevisionId?, pageCount: Int): ManifestRevision = guard.run {
        require(pageCount > 0) { "A chapter needs at least one page." }
        requireCurrent(ticket, chapterId)
        val current = currentRevision(chapterId)
        if (current?.first != replacing) stale("The chapter has other pages than the caller saw.")
        val revision = ManifestRevision(
            ManifestRevisionId(newId()),
            chapterId,
            (current?.second ?: 0) + 1,
            List(pageCount) { PageReference(PageId(newId()), it, (it + 1).toString(), it, contentSha256 = null, failure = null) },
            publicationDate = null,
        )
        execute("INSERT INTO manifest_revision (id, chapter_id, revision) VALUES (?, ?, ?)", revision.id.value, chapterId.value, revision.revision)
        for (page in revision.pages) {
            execute(
                "INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal) VALUES (?, ?, ?, ?, ?)",
                page.id.value, revision.id.value, page.ordinal, page.entryName, page.sourceOrdinal,
            )
        }
        revision
    }

    override fun establishPage(
        ticket: SourceTicket,
        chapterId: ChapterId,
        revisionId: ManifestRevisionId,
        pageId: PageId,
        sha256: String,
        size: PageSize,
        orientation: PageOrientation,
    ): String = guard.run {
        requireCurrent(ticket, chapterId)
        if (currentRevision(chapterId)?.first != revisionId) stale("The chapter has other pages than the caller saw.")
        execute(
            """
            UPDATE page SET content_sha256 = ?, width = ?, height = ?, byte_count = ?, orientation = ?
            WHERE id = ? AND manifest_revision_id = ? AND content_sha256 IS NULL AND failure IS NULL
            """,
            sha256, size.width, size.height, size.byteCount, orientation.code, pageId.value, revisionId.value,
        )
        list("SELECT content_sha256 FROM page WHERE id = ? AND manifest_revision_id = ?", pageId.value, revisionId.value) { it.textOrNull(0) }
            .singleOrNull() ?: stale("The chapter has no such page.")
    }

    private fun currentRevision(chapterId: ChapterId): Pair<ManifestRevisionId, Int>? =
        list("SELECT id, revision FROM manifest_revision WHERE chapter_id = ? ORDER BY revision DESC LIMIT 1", chapterId.value) {
            ManifestRevisionId(it.getText(0)) to it.getLong(1).toInt()
        }.singleOrNull()

    /**
     * Stores what [listing] says about [editionId], keeping every identity, and ends its earlier refreshes. Returns
     * the chapters it listed for the first time.
     */
    private fun store(editionId: EditionId, listing: RemoteEditionListing, at: Instant): List<ChapterId> {
        val imported = hasImportedOrigin(editionId)
        // A title from a backup keeps the name the file gave it, and so does the series it belongs to.
        if (!seriesCameFromABackup(editionId)) {
            execute("UPDATE series SET title = ? WHERE id = (SELECT series_id FROM edition WHERE id = ?)", listing.seriesTitle, editionId.value)
        }
        if (!imported) execute("UPDATE edition SET name = ? WHERE id = ?", listing.editionName, editionId.value)
        execute("UPDATE remote_edition SET request = request + 1, refreshed_at = ? WHERE edition_id = ?", at.toEpochMilliseconds(), editionId.value)
        return storeChapters(editionId, listing)
    }

    /** Stores the chapters [listing] has and returns those listed for the first time, in its order. */
    internal fun storeChapters(editionId: EditionId, listing: RemoteEditionListing): List<ChapterId> {
        val known = remoteChapters(editionId).associate { it.key to it.chapterId }
        val fromBackup = importedChapterKeys(editionId)
        // A key another chapter of this edition already holds is a contradiction, not a rename of one chapter.
        fromBackup.forEach { (key, chapterId) -> if (known[key] != null && known[key] != chapterId) throw LinkedChapterKeyException() }
        // Positions are unique among listed chapters, so all leave the order before any takes a new place.
        execute("UPDATE remote_chapter SET listed = 0 WHERE edition_id = ?", editionId.value)
        val added = mutableListOf<ChapterId>()
        listing.chapters.forEachIndexed { position, chapter ->
            val listed = known[chapter.key]
            val reused = listed ?: fromBackup[chapter.key]
            val chapterId = when {
                listed != null -> {
                    // What the backup said about a chapter it has stays as it was.
                    if (fromBackup[chapter.key] == null) {
                        execute("UPDATE chapter SET number = ?, translation = ? WHERE id = ?", chapter.number, chapter.translation, listed.value)
                    }
                    execute("UPDATE remote_chapter SET name = ?, position = ?, listed = 1 WHERE chapter_id = ?", chapter.name, position, listed.value)
                    execute("DELETE FROM remote_chapter_group WHERE chapter_id = ?", listed.value)
                    listed
                }
                // The source lists a chapter the backup has, for the first time: it keeps its ID and its facts.
                reused != null -> {
                    execute(
                        "INSERT INTO remote_chapter (chapter_id, edition_id, chapter_key, name, position, listed) VALUES (?, ?, ?, ?, ?, 1)",
                        reused.value, editionId.value, chapter.key, chapter.name, position,
                    )
                    reused.also(added::add)
                }
                else -> {
                    val created = ChapterId(newId())
                    execute("INSERT INTO chapter (id, edition_id, number, translation) VALUES (?, ?, ?, ?)", created.value, editionId.value, chapter.number, chapter.translation)
                    execute(
                        "INSERT INTO remote_chapter (chapter_id, edition_id, chapter_key, name, position, listed) VALUES (?, ?, ?, ?, ?, 1)",
                        created.value, editionId.value, chapter.key, chapter.name, position,
                    )
                    created.also(added::add)
                }
            }
            chapter.groups.forEachIndexed { index, group ->
                execute("INSERT INTO remote_chapter_group (chapter_id, position, name) VALUES (?, ?, ?)", chapterId.value, index, group)
            }
        }
        return added
    }

    /**
     * An edition the source lists. [added] is the source's word and [importedAdded] the import's about
     * the library, and [imported] says whether there is an import at all.
     */
    private class StoredEdition(
        val id: EditionId,
        val seriesId: SeriesId,
        val source: SourceInstanceId,
        val added: Boolean,
        val removed: Boolean,
        val imported: Boolean,
        val importedAdded: Boolean,
    ) {
        /** Whether it is in the library, which needs both origins to allow it and nothing to have removed it. */
        val isMember get() = added && importedAdded && !removed
    }

    private fun edition(id: EditionId): StoredEdition? = storedEditions("e.id = ?", id.value).singleOrNull()

    /** The edition of [source] that the keys of [listing] name, in the library or not. */
    private fun storedEdition(source: SourceInstanceId, listing: RemoteEditionListing): StoredEdition? = storedEditions(
        "m.source_instance_id = ? AND m.series_key = ? AND m.edition_key IS ?", source.value, listing.seriesKey, listing.editionKey,
    ).singleOrNull()

    private fun storedEditions(condition: String, vararg arguments: Any?): List<StoredEdition> =
        list(
            """
            SELECT e.id, e.series_id, m.source_instance_id, m.added, e.removed_at IS NOT NULL,
                coalesce(i.edition_id, d.edition_id) IS NOT NULL, coalesce(i.added, d.added, 0)
            FROM remote_edition m JOIN edition e ON e.id = m.edition_id LEFT JOIN imported_edition i ON i.edition_id = e.id
            LEFT JOIN disconnected_imported_edition d ON d.edition_id = e.id
            WHERE $condition
            """,
            *arguments,
        ) {
            StoredEdition(
                EditionId(it.getText(0)), SeriesId(it.getText(1)), SourceInstanceId(it.getText(2)), it.getLong(3) == 1L, it.getLong(4) == 1L,
                it.getLong(5) == 1L, it.getLong(6) == 1L,
            )
        }

    private fun beginUpdate(edition: StoredEdition): EditionRefreshTicket {
        val source = sourceTicket(edition.source)
        val request = list("UPDATE remote_edition SET request = request + 1 WHERE edition_id = ? RETURNING request", edition.id.value) { it.getLong(0) }
        return EditionRefreshTicket(source, edition.id, request.single())
    }

    private fun create(source: SourceInstanceId, listing: RemoteEditionListing, added: Boolean, at: Instant): Pair<SeriesId, EditionId> {
        val seriesId = seriesOf(source, listing.seriesKey) ?: SeriesId(newId()).also {
            execute("INSERT INTO series (id, title) VALUES (?, ?)", it.value, listing.seriesTitle)
        }
        val editionId = EditionId(newId())
        execute("INSERT INTO edition (id, series_id) VALUES (?, ?)", editionId.value, seriesId.value)
        execute(
            """
            INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            editionId.value, source.value, listing.seriesKey, listing.editionKey, at.toEpochMilliseconds(), if (added) 1 else 0,
        )
        store(editionId, listing, at)
        return seriesId to editionId
    }

    private fun seriesOf(source: SourceInstanceId, seriesKey: String): SeriesId? =
        list(
            """
            SELECT DISTINCT e.series_id FROM remote_edition m JOIN edition e ON e.id = m.edition_id
            WHERE m.source_instance_id = ? AND m.series_key = ?
            """,
            source.value, seriesKey,
        ) { SeriesId(it.getText(0)) }.singleOrNull()

    private fun requireCurrent(ticket: SourceTicket) {
        if (sourceTicket(ticket.sourceId) != ticket) stale("The source was changed or connected again meanwhile.")
    }

    /** Also that [chapterId] is a chapter of the ticket's source. */
    private fun requireCurrent(ticket: SourceTicket, chapterId: ChapterId) {
        requireCurrent(ticket)
        val owner = remoteEditionOf(chapterId)?.let(::remoteEdition)?.sourceId
        if (owner != ticket.sourceId) stale("The chapter is not from this source.")
    }

    /** Whether [editionId] came from a backup, whose names and chapters the library keeps apart. */
    private fun hasImportedOrigin(editionId: EditionId): Boolean =
        edition(editionId)?.imported == true

    /** Whether the series of [editionId] has a title from a backup among its editions. */
    private fun seriesCameFromABackup(editionId: EditionId): Boolean = list(
        """
        SELECT 1 FROM edition e WHERE e.series_id = (SELECT series_id FROM edition WHERE id = ?)
            AND (EXISTS (SELECT 1 FROM imported_edition i WHERE i.edition_id = e.id)
                OR EXISTS (SELECT 1 FROM disconnected_imported_edition d WHERE d.edition_id = e.id)) LIMIT 1
        """,
        editionId.value,
    ) { true }.isNotEmpty()

    /** The chapter keys [editionId] has from a backup, by the ID of each chapter. */
    private fun importedChapterKeys(editionId: EditionId): Map<String, ChapterId> =
        list(
            """
            SELECT chapter_key, chapter_id FROM imported_chapter WHERE edition_id = ?
            UNION ALL
            SELECT r.chapter_key, r.chapter_id FROM remote_chapter r
            JOIN disconnected_imported_chapter d ON d.chapter_id = r.chapter_id WHERE r.edition_id = ?
            """,
            editionId.value, editionId.value,
        ) {
            it.getText(0) to ChapterId(it.getText(1))
        }.toMap()

    private fun notEligible(): Nothing = throw SourceLinkNotEligibleException()

    private fun requireSource(id: SourceInstanceId): SourceInstance = source(id) ?: stale("There is no source $id.")

    /**
     * The address of [origin]'s repository, once its version of the package is the active one and its
     * catalog lists the source for that version, which is what activating it checked. A catalog that
     * moved on to another version says nothing of the active one. The Runtime is listed with a
     * source it does not have.
     */
    private fun approvedAddress(configuration: SourceConfiguration, origin: SourceOrigin): String =
        list(
            """
            SELECT r.address FROM source_repository r JOIN extension_version v ON v.repository_id = r.id
            JOIN catalog_package p ON p.repository_id = r.id AND p.package_name = v.package_name AND p.version_code = v.version_code
            JOIN catalog_source s ON s.repository_id = r.id AND s.package_position = p.position
            WHERE r.id = ? AND r.enabled = 1 AND v.package_name = ? AND v.role = 'active' AND v.signer = ?
            AND s.source_id = ? AND v.package_name <> '${RuntimePackage.NAME}'
            """,
            origin.repositoryId.value, configuration.packageName, origin.signer.hex, configuration.sourceId.value,
        ) { it.getText(0) }.singleOrNull() ?: stale("The extension is not approved from this repository and signer, or the repository does not list this source for its active version.")

    private fun requireUnused(configuration: SourceConfiguration, origin: SourceOrigin, except: SourceInstanceId?) {
        sources().firstOrNull {
            it.id != except && it.configuration == configuration && it.repositoryId == origin.repositoryId && it.signer == origin.signer
        }?.let { throw SourceInstanceExistsException(it.id) }
    }


    private fun execute(sql: String, vararg arguments: Any?) {
        list(sql, *arguments) {}
    }

    private fun newId(): String = Uuid.random().toString()
}
