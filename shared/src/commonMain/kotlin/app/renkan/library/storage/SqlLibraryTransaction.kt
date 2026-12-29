package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.backup.ReviewedMerge
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.ChapterImportOutcome.Created
import app.renkan.library.storage.ChapterImportOutcome.Revised
import app.renkan.library.storage.ChapterImportOutcome.Unchanged
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal fun SQLiteStatement.bindAll(vararg arguments: Any?) {
    arguments.forEachIndexed { index, argument ->
        when (argument) {
            null -> bindNull(index + 1)
            is String -> bindText(index + 1, argument)
            is Int -> bindLong(index + 1, argument.toLong())
            is Long -> bindLong(index + 1, argument)
            is Double -> bindDouble(index + 1, argument)
            else -> error("Unsupported argument type ${argument::class}")
        }
    }
}

internal fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)

/** What the other app said about one chapter, as [SqlLibraryReader.claimedPlace] reads it. */
private class StoredClaim(
    val read: Boolean?,
    val lastPage: Long?,
    val translation: String?,
    val generation: Long,
    val formatCode: String,
)

internal open class SqlLibraryReader(private val connection: SQLiteConnection, packageFormat: PackageFormat) : LibraryReader {

    private var active = true

    fun end() {
        active = false
    }

    /** Throws when the transaction must not commit, even though its block returned. */
    open fun checkCommittable() {
        requireActive()
        check(connection.inTransaction()) { "SQLite has rolled back the transaction." }
    }

    /** Finishes what the transaction stores once its block returned, and throws when it must not commit. */
    open fun prepareCommit() = checkCommittable()

    protected fun requireActive() = check(active) { "The transaction has ended." }

    override val catalog: RepositoryReader = SqlRepositoryReader(connection, ::requireActive)

    override val activation: ActivationReader = SqlActivationReader(connection, packageFormat, ::requireActive)

    override val remote: SqlRemoteLibraryReader = SqlRemoteLibraryReader(connection, ::requireActive)

    override val display = LibraryDisplay(connection, ::requireActive)

    override val imports: ImportReader = SqlImportReader(connection, ::requireActive)

    override val offline: OfflineCopiesReader = SqlOfflineCopiesReader(connection, ::requireActive)

    override val downloads: DownloadRequestsReader = SqlDownloadsReader(connection, ::requireActive)

    override val settings: DeviceSettingsReader = SqlDeviceSettingsReader(connection, ::requireActive)

    override val refresh: RefreshReader = SqlRefreshReader(connection, ::requireActive)

    fun merges(budget: MergeBudget) = SqlMergeReader(connection, ::requireActive, budget)

    override fun series(): List<SeriesRecord> =
        list("SELECT id, title, source_id, source_series_key FROM series ORDER BY rowid") {
            val source = it.textOrNull(2)?.let { sourceId -> SourceReference(sourceId, it.getText(3)) }
            SeriesRecord(SeriesId(it.getText(0)), it.getText(1), source)
        }

    override fun editions(seriesId: SeriesId): List<EditionRecord> =
        list("$EDITION_QUERY WHERE e.series_id = ? ORDER BY e.rowid", seriesId.value) { it.toEdition() }

    override fun edition(editionId: EditionId): EditionRecord? =
        list("$EDITION_QUERY WHERE e.id = ?", editionId.value) { it.toEdition() }.singleOrNull()

    override fun chapters(editionId: EditionId): List<ChapterRecord> =
        list("SELECT id, number, translation FROM chapter WHERE edition_id = ? ORDER BY rowid", editionId.value) {
            ChapterRecord(ChapterId(it.getText(0)), editionId, it.textOrNull(1), it.textOrNull(2))
        }

    override fun manifestRevisions(chapterId: ChapterId): List<ManifestRevision> =
        list(
            "SELECT id, revision, publication_date FROM manifest_revision WHERE chapter_id = ? ORDER BY revision",
            chapterId.value,
        ) {
            Triple(ManifestRevisionId(it.getText(0)), it.getLong(1).toInt(), it.textOrNull(2)?.let(PublicationDate::parse))
        }.map { (id, revision, date) -> ManifestRevision(id, chapterId, revision, pages(id), date) }

    override fun localFileBindings(): List<LocalFileBinding> =
        list("SELECT $BINDING_COLUMNS FROM local_file_binding ORDER BY rowid") { it.toLocalFileBinding() }

    override fun localFileBinding(accessReference: String): LocalFileBinding? =
        list("SELECT $BINDING_COLUMNS FROM local_file_binding WHERE access_reference = ?", accessReference) {
            it.toLocalFileBinding()
        }.singleOrNull()

    override fun hasFileBindings(): Boolean =
        list("SELECT 1 FROM local_file_binding LIMIT 1") { true }.isNotEmpty()

    override fun chapterBinding(chapterId: ChapterId): LocalFileBinding? =
        list("SELECT $BINDING_COLUMNS FROM local_file_binding WHERE chapter_id = ?", chapterId.value) {
            it.toLocalFileBinding()
        }.singleOrNull()

    override fun chapterEdition(chapterId: ChapterId): EditionId? =
        list("SELECT edition_id FROM chapter WHERE id = ?", chapterId.value) { EditionId(it.getText(0)) }.singleOrNull()

    override fun editionHidden(editionId: EditionId): Boolean =
        list("SELECT $HIDDEN FROM edition e WHERE e.id = ?", editionId.value) { it.getLong(0) == 1L }.singleOrNull() ?: false

    override fun outsideImportedEdition(chapterId: ChapterId): EditionId? = list(
        """
        SELECT e.id FROM chapter c JOIN edition e ON e.id = c.edition_id
            JOIN imported_edition i ON i.edition_id = e.id
        WHERE c.id = ? AND e.removed_at IS NULL AND NOT $EDITION_ADDED
        """,
        chapterId.value,
    ) { EditionId(it.getText(0)) }.singleOrNull()

    override fun readingProgress(chapterId: ChapterId): ReadingProgress =
        list(
            """
            SELECT generation, manifest_revision_id, page_id, page_offset, mode, direction, furthest_page_id, furthest_offset
            FROM reading_progress WHERE chapter_id = ?
            """,
            chapterId.value,
        ) {
            val position = it.textOrNull(2)?.let { pageId ->
                ReadingPosition(
                    PageAnchor(PageId(pageId), it.getDouble(3)),
                    ReadingMode.fromCode(it.getText(4)),
                    ReadingDirection.fromCode(it.getText(5)),
                )
            }
            ReadingProgress(
                chapterId = chapterId,
                generation = it.getLong(0),
                revisionId = it.textOrNull(1)?.let(::ManifestRevisionId),
                position = position,
                furthest = it.textOrNull(6)?.let { pageId -> PageAnchor(PageId(pageId), it.getDouble(7)) },
            )
        }.singleOrNull()?.let { it.copy(completed = isCompleted(chapterId, it.generation)) }
            ?: ReadingProgress(chapterId, 0, null, null, null, completed = isCompleted(chapterId, 0))

    override fun claimedPlace(chapterId: ChapterId): ClaimedPlace? {
        val claim = list(
            """
            SELECT i.read, i.last_page, i.translation, i.generation, k.format
            FROM imported_chapter i JOIN imported_edition e ON e.edition_id = i.edition_id
                JOIN import_collection k ON k.id = e.collection_id
            WHERE i.chapter_id = ?
            """,
            chapterId.value,
        ) {
            StoredClaim(
                read = if (it.isNull(0)) null else it.getLong(0) == 1L,
                lastPage = if (it.isNull(1)) null else it.getLong(1),
                translation = it.textOrNull(2),
                generation = it.getLong(3),
                formatCode = it.getText(4),
            )
        }.singleOrNull() ?: return null
        val generation = readingProgress(chapterId).generation
        val revisions = manifestRevisions(chapterId)
        val match = claimedMatch(chapterId)
        val facts = ClaimedPlaceFacts(
            format = ImportFormat.entries.firstOrNull { format -> format.code == claim.formatCode },
            storedPage = claim.lastPage,
            claimedRead = claim.read,
            claimActive = claim.generation == generation,
            match = match,
            importedTranslation = claim.translation,
            linkedTranslation = if (match == ClaimedMatch.Source) sourceGroups(chapterId) else null,
            revisions = revisions.map { it.revision },
            pageCount = revisions.lastOrNull()?.pages?.size ?: 0,
            readHere = readHere(chapterId),
        )
        val page = facts.page() ?: return null
        return ClaimedPlace(revisions.last().id, generation, page)
    }

    /** Which chapter the claim is about: the source's chapter, the file chosen for it, or neither. */
    private fun claimedMatch(chapterId: ChapterId): ClaimedMatch = when {
        list(
            """
            SELECT 1 FROM remote_chapter c JOIN remote_edition e ON e.edition_id = c.edition_id
            WHERE c.chapter_id = ? AND c.listed = 1
            """,
            chapterId.value,
        ) { true }.isNotEmpty() -> ClaimedMatch.Source
        list("SELECT 1 FROM local_file_binding WHERE chapter_id = ?", chapterId.value) { true }.isNotEmpty() -> ClaimedMatch.ChosenFile
        else -> ClaimedMatch.None
    }

    /** The groups the source names for [chapterId], joined by ", ", or null when it names none. */
    private fun sourceGroups(chapterId: ChapterId): String? =
        list("SELECT name FROM remote_chapter_group WHERE chapter_id = ? ORDER BY position", chapterId.value) { it.getText(0) }
            .joinToString(", ")
            .ifEmpty { null }

    /** Whether anything was ever read or saved for [chapterId] here, in any generation. */
    private fun readHere(chapterId: ChapterId): Boolean =
        list(
            "SELECT 1 FROM reading_progress WHERE chapter_id = ? AND (page_id IS NOT NULL OR furthest_page_id IS NOT NULL)",
            chapterId.value,
        ) { true }.isNotEmpty() ||
            list("SELECT 1 FROM chapter_completion WHERE chapter_id = ?", chapterId.value) { true }.isNotEmpty() ||
            list("SELECT 1 FROM reading_history WHERE chapter_id = ?", chapterId.value) { true }.isNotEmpty()

    override fun categories(): List<CategoryRecord> =
        list("SELECT id, name, hidden FROM category ORDER BY rowid") {
            CategoryRecord(CategoryId(it.getText(0)), it.getText(1), it.getLong(2) == 1L)
        }

    override fun categoriesOf(editionId: EditionId): List<CategoryId> =
        list(
            """
            SELECT c.id FROM edition_category m JOIN category c ON c.id = m.category_id
            WHERE m.edition_id = ? ORDER BY c.rowid
            """,
            editionId.value,
        ) { CategoryId(it.getText(0)) }

    override fun readingLayout(editionId: EditionId): ReadingLayout? =
        list("SELECT mode, direction FROM edition_reading_layout WHERE edition_id = ?", editionId.value) {
            ReadingLayout(ReadingMode.fromCode(it.getText(0)), ReadingDirection.fromCode(it.getText(1)))
        }.singleOrNull()

    override fun isBookmarked(chapterId: ChapterId): Boolean =
        list("SELECT 1 FROM chapter_bookmark WHERE chapter_id = ?", chapterId.value) { true }.isNotEmpty()

    override fun readingHistory(limit: Int, includeHidden: Boolean): List<ReadingHistoryEntry> =
        list(
            """
            SELECT h.chapter_id, h.read_at FROM reading_history h
            JOIN chapter c ON c.id = h.chapter_id JOIN edition e ON e.id = c.edition_id
            WHERE e.removed_at IS NULL AND (? OR NOT EXISTS (
                SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id
                WHERE m.edition_id = e.id AND k.hidden = 1
            ))
            ORDER BY h.read_at DESC, h.rowid DESC LIMIT ?
            """,
            if (includeHidden) 1 else 0,
            limit,
        ) { ReadingHistoryEntry(ChapterId(it.getText(0)), Instant.fromEpochMilliseconds(it.getLong(1))) }

    private fun isCompleted(chapterId: ChapterId, generation: Long): Boolean =
        list("SELECT 1 FROM chapter_completion WHERE chapter_id = ? AND generation = ?", chapterId.value, generation) { true }.isNotEmpty()

    private fun pages(revisionId: ManifestRevisionId): List<PageReference> =
        list(
            """
            SELECT id, ordinal, entry_name, source_ordinal, content_sha256, failure, width, height, byte_count, orientation
            FROM page WHERE manifest_revision_id = ? ORDER BY ordinal
            """,
            revisionId.value,
        ) {
            PageReference(
                id = PageId(it.getText(0)),
                ordinal = it.getLong(1).toInt(),
                entryName = it.getText(2),
                sourceOrdinal = if (it.isNull(3)) null else it.getLong(3).toInt(),
                contentSha256 = it.textOrNull(4),
                failure = it.textOrNull(5)?.let(PageFailure::fromCode),
                size = if (it.isNull(6) || it.isNull(7) || it.isNull(8)) {
                    null
                } else {
                    PageSize(it.getLong(6).toInt(), it.getLong(7).toInt(), it.getLong(8))
                },
                orientation = if (it.isNull(9)) null else PageOrientation.fromCode(it.getLong(9).toInt()),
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

    private fun SQLiteStatement.toEdition() = EditionRecord(
        id = EditionId(getText(0)),
        seriesId = SeriesId(getText(1)),
        name = textOrNull(2),
        favorite = getLong(3) == 1L,
        removedAt = if (isNull(4)) null else Instant.fromEpochMilliseconds(getLong(4)),
        added = getLong(5) == 1L,
    )

    private fun SQLiteStatement.toLocalFileBinding() = LocalFileBinding(
        id = FileBindingId(getText(0)),
        accessReference = getText(1),
        editionId = textOrNull(2)?.let(::EditionId),
        chapterId = textOrNull(3)?.let(::ChapterId),
        fileModifiedAt = if (isNull(4)) null else Instant.fromEpochMilliseconds(getLong(4)),
        grantReference = textOrNull(5),
        displayName = textOrNull(6),
        kind = textOrNull(7)?.let(ChapterKind::fromCode),
    )

    private companion object {
        const val EDITION_QUERY =
            """
            SELECT e.id, e.series_id, e.name, e.favorite, e.removed_at, $EDITION_ADDED
            FROM edition e
            """

        const val BINDING_COLUMNS =
            "id, access_reference, edition_id, chapter_id, file_modified_at, grant_reference, display_name, kind"
    }
}

internal class SqlLibraryWriter(connection: SQLiteConnection, packageFormat: PackageFormat) : SqlLibraryReader(connection, packageFormat), LibraryWriter {

    override val catalog: RepositoryWriter = SqlRepositoryWriter(connection, ::requireActive, ::settling)

    override val activation: ActivationWriter = SqlActivationWriter(connection, packageFormat, ::requireActive, ::settling)

    private val guard = object : WriteGuard {
        override fun <T> run(write: () -> T): T = poisonOnFailure(write)
    }

    override val remote: SqlRemoteLibraryWriter = SqlRemoteLibraryWriter(connection, ::requireActive, guard, imports = { imports })

    override val imports: ImportWriter = SqlImportWriter(connection, ::requireActive, guard, library = this)

    override val offline: OfflineCopiesWriter = SqlOfflineCopiesWriter(connection, ::requireActive, guard)

    override val downloads: DownloadRequestsWriter = SqlDownloadsWriter(connection, ::requireActive, guard)

    override val settings: DeviceSettingsWriter = SqlDeviceSettingsWriter(connection, ::requireActive, guard)

    override val refresh: RefreshWriter = SqlRefreshWriter(connection, ::requireActive, guard)

    private val merging = SqlMergeWriter(connection, ::requireActive, guard, library = this)

    private var importFailure: Throwable? = null

    fun merge(reviewed: ReviewedMerge, at: Instant): ImportReceipt = merging.merge(reviewed, at)

    /** Runs [change] of what sources can use, and ends the requests it leaves without that, whatever the same write does next. */
    private fun settling(change: () -> Unit) = poisonOnFailure {
        change()
        remote.settleConnections()
    }

    override fun checkCommittable() {
        importFailure?.let { throw it }
        super.checkCommittable()
    }

    override fun prepareCommit() {
        super.prepareCommit()
        remote.settleConnections()
    }

    override fun importEdition(edition: LocalEditionImport): EditionImportResult = poisonOnFailure {
        importSnapshot(edition.snapshot())
    }

    override fun importEdition(
        edition: LocalEditionImport,
        expectedRevisions: Map<String, ManifestRevisionId?>,
        excluded: Collection<String>,
    ): EditionImportResult =
        poisonOnFailure {
            val snapshot = edition.snapshot()
            // Before the comparison, since a chapter of a title from a backup has no revision to compare.
            refuseKeptFiles(snapshot, excluded)
            for (chapter in snapshot.chapters) {
                require(chapter.fileReference in expectedRevisions) { "No expected revision for ${chapter.fileReference}." }
                val current = localFileBinding(chapter.fileReference)?.chapterId?.let(::currentRevisionId)
                if (current != expectedRevisions[chapter.fileReference]) {
                    stale("${chapter.fileReference} changed in the library since it was compared.")
                }
            }
            importSnapshot(snapshot)
        }

    override fun relinkChapter(relink: ChapterRelink): ChapterImportResult = poisonOnFailure {
        val chapter = relink.chapter.copy(pages = relink.chapter.pages.toList())
        val binding = chapterBinding(relink.chapterId)
        if (binding == null || binding.accessReference != relink.expectedReference) {
            stale("The chapter is no longer bound to ${relink.expectedReference}.")
        }
        val current = manifestRevisions(relink.chapterId).last()
        if (current.id != relink.expectedRevision) stale("The chapter has a revision the caller did not compare.")
        if (chapter.fileReference != binding.accessReference && localFileBinding(chapter.fileReference) != null) {
            conflict("${chapter.fileReference} is already bound.")
        }
        val unchanged = current.hasContentOf(chapter)
        if (!unchanged && !relink.allowNewRevision) conflict("The pages differ from the chapter's current revision.")
        execute(
            """
            UPDATE local_file_binding
            SET access_reference = ?, file_modified_at = ?, grant_reference = ?, display_name = ?, kind = ?
            WHERE id = ?
            """,
            chapter.fileReference, chapter.fileModifiedAt?.toEpochMilliseconds(), chapter.grantReference,
            chapter.displayName, chapter.kind?.code, binding.id.value,
        )
        if (unchanged) {
            addMissingDetails(current, chapter)
            ChapterImportResult(relink.chapterId, current.id, Unchanged)
        } else {
            ChapterImportResult(relink.chapterId, insertManifest(relink.chapterId, current.revision + 1, chapter), Revised)
        }
    }

    override fun linkChapter(link: ChapterLink): ChapterImportResult = poisonOnFailure {
        val chapter = link.chapter.copy(pages = link.chapter.pages.toList())
        val editionId = chapterEdition(link.chapterId) ?: stale("The library has no chapter ${link.chapterId}.")
        if (!hasImportedOrigin(editionId)) stale("The chapter did not come from a backup.")
        val record = edition(editionId) ?: stale("The library has no edition $editionId.")
        if (record.removedAt != null) stale("The edition was removed.")
        if (remote.remoteEdition(editionId) != null) stale("The edition has a source.")
        if (!remote.showsInListing(editionId, link.hiddenCategory)) stale("The edition is not in the listing that showed it.")
        if (manifestRevisions(link.chapterId).isNotEmpty()) stale("The chapter has pages.")
        if (chapterBinding(link.chapterId) != null) stale("The chapter has a file.")
        if (readingProgress(link.chapterId).generation != link.expectedGeneration) {
            throw ReadingStateResetException("The chapter's reading state was started over.")
        }
        if (localFileBinding(chapter.fileReference) != null) conflict("${chapter.fileReference} is already bound.")
        bind(
            chapter.fileReference,
            chapterId = link.chapterId,
            fileModifiedAt = chapter.fileModifiedAt,
            grant = chapter.grantReference,
            displayName = chapter.displayName,
            kind = chapter.kind,
        )
        ChapterImportResult(link.chapterId, insertManifest(link.chapterId, 1, chapter), Created)
    }

    override fun addMissingPageDetails(
        chapterId: ChapterId,
        expectedReference: String,
        expectedRevision: ManifestRevisionId,
        chapter: LocalChapterImport,
    ): Boolean = poisonOnFailure {
        val current = manifestRevisions(chapterId).lastOrNull()
        val matches = chapterBinding(chapterId)?.accessReference == expectedReference &&
            current != null && current.id == expectedRevision && current.hasContentOf(chapter)
        if (matches) addMissingDetails(current, chapter)
        matches
    }

    override fun saveReadingPosition(update: ReadingPositionUpdate): ReadingProgress = poisonOnFailure {
        val stored = readingProgress(update.chapterId)
        if (stored.generation != update.generation) throw ReadingStateResetException("The chapter's reading state was started over.")
        val revisions = manifestRevisions(update.chapterId)
        val current = revisions.lastOrNull() ?: stale("The chapter has no pages.")
        if (current.id != update.revisionId) stale("The chapter has a revision the reader did not open.")
        val anchor = update.position.anchor
        if (current.pages.none { it.id == anchor.pageId }) stale("The position is not in the chapter's current revision.")
        if (current.pages.none { it.id == update.furthest.pageId }) stale("The furthest point is not in the chapter's current revision.")
        val earlier = stored.furthest?.let { current.carry(it, revisions) }
        val furthest = listOfNotNull(earlier, update.furthest, anchor).maxBy { current.order(it) }
        execute(
            """
            INSERT INTO reading_progress
                (chapter_id, generation, manifest_revision_id, page_id, page_offset, mode, direction, furthest_page_id, furthest_offset)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (chapter_id) DO UPDATE SET
                manifest_revision_id = excluded.manifest_revision_id, page_id = excluded.page_id,
                page_offset = excluded.page_offset, mode = excluded.mode, direction = excluded.direction,
                furthest_page_id = excluded.furthest_page_id, furthest_offset = excluded.furthest_offset
            """,
            update.chapterId.value, update.generation, current.id.value, anchor.pageId.value, anchor.offset,
            update.position.mode.code, update.position.direction.code, furthest.pageId.value, furthest.offset,
        )
        if (update.completed) {
            execute(
                "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                update.chapterId.value, update.generation, current.id.value,
            )
        }
        execute(
            """
            INSERT INTO reading_history (chapter_id, read_at) VALUES (?, ?)
            ON CONFLICT (chapter_id) DO UPDATE SET read_at = max(read_at, excluded.read_at)
            """,
            update.chapterId.value, update.readAt.toEpochMilliseconds(),
        )
        ReadingProgress(update.chapterId, update.generation, current.id, update.position, furthest, stored.completed || update.completed)
    }

    override fun resetReading(chapterId: ChapterId, expectedGeneration: Long, expectedRevision: ManifestRevisionId?): ReadingProgress = poisonOnFailure {
        val stored = readingProgress(chapterId)
        if (stored.generation != expectedGeneration) throw ReadingStateResetException("The chapter's reading state was started over.")
        val current = manifestRevisions(chapterId).lastOrNull() ?: stale("The library has no chapter $chapterId.")
        if (expectedRevision != null && current.id != expectedRevision) stale("The chapter has a revision the caller did not see.")
        val generation = expectedGeneration + 1
        execute(
            """
            INSERT INTO reading_progress (chapter_id, generation) VALUES (?, ?)
            ON CONFLICT (chapter_id) DO UPDATE SET
                generation = excluded.generation, manifest_revision_id = NULL, page_id = NULL, page_offset = NULL,
                mode = NULL, direction = NULL, furthest_page_id = NULL, furthest_offset = NULL
            """,
            chapterId.value, generation,
        )
        execute("UPDATE offline_copy SET eligible_since = NULL WHERE chapter_id = ?", chapterId.value)
        ReadingProgress(chapterId, generation, null, null, null)
    }

    override fun markRead(chapterId: ChapterId, expectedRevision: ManifestRevisionId, expectedGeneration: Long): ReadingProgress = poisonOnFailure {
        val stored = readingProgress(chapterId)
        if (stored.generation != expectedGeneration) throw ReadingStateResetException("The chapter's reading state was started over.")
        val current = manifestRevisions(chapterId).lastOrNull() ?: stale("The library has no chapter $chapterId.")
        if (current.id != expectedRevision) stale("The chapter has a revision the caller did not see.")
        execute(
            "INSERT INTO chapter_completion (chapter_id, generation, manifest_revision_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            chapterId.value, expectedGeneration, current.id.value,
        )
        stored.copy(completed = true)
    }

    override fun setFavorite(editionId: EditionId, favorite: Boolean) = poisonOnFailure {
        requireEdition(editionId)
        execute("UPDATE edition SET favorite = ? WHERE id = ?", if (favorite) 1 else 0, editionId.value)
    }

    override fun setReadingLayout(editionId: EditionId, layout: ReadingLayout) = poisonOnFailure {
        if (list("SELECT 1 FROM edition WHERE id = ?", editionId.value) { true }.isEmpty()) stale("The library has no edition $editionId.")
        execute(
            """
            INSERT INTO edition_reading_layout (edition_id, mode, direction) VALUES (?, ?, ?)
            ON CONFLICT (edition_id) DO UPDATE SET mode = excluded.mode, direction = excluded.direction
            """,
            editionId.value, layout.mode.code, layout.direction.code,
        )
    }

    override fun clearReadingLayout(editionId: EditionId) = poisonOnFailure {
        execute("DELETE FROM edition_reading_layout WHERE edition_id = ?", editionId.value)
    }

    override fun setBookmark(chapterId: ChapterId, bookmarked: Boolean) = poisonOnFailure {
        if (list("SELECT 1 FROM chapter WHERE id = ?", chapterId.value) { true }.isEmpty()) stale("The library has no chapter $chapterId.")
        if (bookmarked) {
            execute("INSERT INTO chapter_bookmark (chapter_id) VALUES (?) ON CONFLICT DO NOTHING", chapterId.value)
        } else {
            execute("DELETE FROM chapter_bookmark WHERE chapter_id = ?", chapterId.value)
        }
    }

    override fun removeEdition(editionId: EditionId, removedAt: Instant): Unit = poisonOnFailure {
        if (requireEdition(editionId) != null) stale("The edition was already removed.")
        execute("UPDATE edition SET removed_at = ? WHERE id = ?", removedAt.toEpochMilliseconds(), editionId.value)
        execute("UPDATE remote_edition SET request = request + 1 WHERE edition_id = ?", editionId.value)
        downloads.pauseFor(editionId)
    }

    override fun restoreEdition(editionId: EditionId) = poisonOnFailure {
        if (requireEdition(editionId) == null) stale("The edition is in the library.")
        execute("UPDATE edition SET removed_at = NULL WHERE id = ?", editionId.value)
    }

    override fun createCategory(name: String): CategoryId = poisonOnFailure {
        val trimmed = categoryName(name, except = null)
        val categoryId = CategoryId(newId())
        execute("INSERT INTO category (id, name) VALUES (?, ?)", categoryId.value, trimmed)
        categoryId
    }

    override fun renameCategory(categoryId: CategoryId, name: String) = poisonOnFailure {
        requireCategory(categoryId)
        execute("UPDATE category SET name = ? WHERE id = ?", categoryName(name, except = categoryId), categoryId.value)
    }

    override fun setCategoryHidden(categoryId: CategoryId, hidden: Boolean) = poisonOnFailure {
        requireCategory(categoryId)
        execute("UPDATE category SET hidden = ? WHERE id = ?", if (hidden) 1 else 0, categoryId.value)
    }

    override fun deleteCategory(categoryId: CategoryId) = poisonOnFailure {
        requireCategory(categoryId)
        execute("DELETE FROM edition_category WHERE category_id = ?", categoryId.value)
        execute("DELETE FROM refresh_hidden_category WHERE category_id = ?", categoryId.value)
        execute("DELETE FROM category WHERE id = ?", categoryId.value)
    }

    override fun setCategoryMembership(editionId: EditionId, categoryId: CategoryId, member: Boolean) = poisonOnFailure {
        requireEdition(editionId)
        requireCategory(categoryId)
        if (member) {
            execute("INSERT INTO edition_category (edition_id, category_id) VALUES (?, ?) ON CONFLICT DO NOTHING", editionId.value, categoryId.value)
        } else {
            execute("DELETE FROM edition_category WHERE edition_id = ? AND category_id = ?", editionId.value, categoryId.value)
        }
    }

    /** Returns when [editionId] was removed, or null while it is in the library. One that was never added is in neither state. */
    private fun requireEdition(editionId: EditionId): Instant? =
        list(
            "SELECT e.removed_at FROM edition e WHERE e.id = ? AND $EDITION_ADDED",
            editionId.value,
        ) {
            if (it.isNull(0)) null else Instant.fromEpochMilliseconds(it.getLong(0))
        }.ifEmpty { stale("The library has no edition $editionId.") }.single()

    private fun requireCategory(categoryId: CategoryId) {
        if (list("SELECT 1 FROM category WHERE id = ?", categoryId.value) { true }.isEmpty()) stale("The library has no category $categoryId.")
    }

    /** [name] trimmed, once no category other than [except] has it. */
    private fun categoryName(name: String, except: CategoryId?): String {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "A category name cannot be blank." }
        val taken = list("SELECT id FROM category WHERE name = ?", trimmed) { CategoryId(it.getText(0)) }.any { it != except }
        if (taken) throw CategoryNameTakenException(trimmed)
        return trimmed
    }

    /** Where [anchor], a point in a page of this revision, lies in reading order. */
    private fun ManifestRevision.order(anchor: PageAnchor): Double =
        pages.first { it.id == anchor.pageId }.ordinal + anchor.offset

    /** Runs [block] and keeps the transaction from committing when it fails. */
    private inline fun <T> poisonOnFailure(block: () -> T): T {
        checkCommittable()
        return try {
            block()
        } catch (failure: Throwable) {
            importFailure = failure
            throw failure
        }
    }

    private fun importSnapshot(edition: LocalEditionImport): EditionImportResult {
        val containerBinding = edition.containerReference?.let(::localFileBinding)
        val chapterBindings = edition.chapters.map { localFileBinding(it.fileReference) }
        // Before the roles of the references are judged, so a title from a backup is refused as such.
        refuseKeptFiles(listOfNotNull(containerBinding) + chapterBindings.filterNotNull())
        if (containerBinding != null && containerBinding.editionId == null) {
            conflict("${containerBinding.accessReference} is bound to a chapter, not an edition.")
        }
        chapterBindings.filterNotNull().firstOrNull { it.chapterId == null }?.let {
            conflict("${it.accessReference} is bound to an edition, not a chapter.")
        }

        val boundEditions = buildSet {
            containerBinding?.editionId?.let(::add)
            chapterBindings.forEach { binding -> binding?.chapterId?.let { add(editionOf(it)) } }
        }
        if (boundEditions.size > 1) conflict("The references belong to ${boundEditions.size} different editions.")

        val sourceSeries = edition.source?.let(::seriesWithSource)
        val boundEdition = boundEditions.singleOrNull()
        var restored = false
        val seriesId: SeriesId
        val editionId: EditionId
        if (boundEdition != null) {
            seriesId = seriesOf(boundEdition)
            if (edition.source != null && sourceSeries != seriesId) {
                conflict("The references belong to a series with a different source reference.")
            }
            editionId = boundEdition
            if (requireEdition(boundEdition) != null) {
                execute("UPDATE edition SET removed_at = NULL WHERE id = ?", boundEdition.value)
                restored = true
            }
        } else {
            seriesId = sourceSeries ?: insertSeries(edition.seriesTitle, edition.source)
            editionId = EditionId(newId())
            execute("INSERT INTO edition (id, series_id, name) VALUES (?, ?, ?)", editionId.value, seriesId.value, edition.editionName)
        }
        if (edition.containerReference != null && containerBinding == null) {
            bind(edition.containerReference, editionId = editionId)
        }
        val chapters = edition.chapters.zip(chapterBindings) { chapter, binding ->
            importChapter(editionId, chapter, binding?.chapterId)
        }
        return EditionImportResult(seriesId, editionId, chapters, restored)
    }

    private fun importChapter(editionId: EditionId, chapter: LocalChapterImport, knownChapter: ChapterId?): ChapterImportResult {
        if (knownChapter == null) {
            val chapterId = ChapterId(newId())
            execute(
                "INSERT INTO chapter (id, edition_id, number, translation) VALUES (?, ?, ?, ?)",
                chapterId.value, editionId.value, chapter.number, chapter.translation,
            )
            bind(
                chapter.fileReference,
                chapterId = chapterId,
                fileModifiedAt = chapter.fileModifiedAt,
                grant = chapter.grantReference,
                displayName = chapter.displayName,
                kind = chapter.kind,
            )
            return ChapterImportResult(chapterId, insertManifest(chapterId, 1, chapter), Created)
        }
        execute(
            """
            UPDATE local_file_binding
            SET file_modified_at = coalesce(?, file_modified_at), grant_reference = ?, display_name = ?, kind = ?
            WHERE access_reference = ?
            """,
            chapter.fileModifiedAt?.toEpochMilliseconds(), chapter.grantReference, chapter.displayName, chapter.kind?.code,
            chapter.fileReference,
        )
        val current = manifestRevisions(knownChapter).last()
        if (current.hasContentOf(chapter)) {
            addMissingDetails(current, chapter)
            return ChapterImportResult(knownChapter, current.id, Unchanged)
        }
        return ChapterImportResult(knownChapter, insertManifest(knownChapter, current.revision + 1, chapter), Revised)
    }

    /**
     * Records the sizes and orientations [chapter] found for pages of [revision] that have none, as
     * for pages indexed before the library kept them. Only pages whose digest matches are updated,
     * and a recorded size or orientation is never replaced.
     */
    private fun addMissingDetails(revision: ManifestRevision, chapter: LocalChapterImport) {
        revision.pages.zip(chapter.pages) { stored, found ->
            if (stored.contentSha256 == null || stored.contentSha256 != found.contentSha256) return@zip
            val size = found.size
            if (stored.size == null && size != null) {
                execute(
                    "UPDATE page SET width = ?, height = ?, byte_count = ? WHERE id = ? AND width IS NULL",
                    size.width, size.height, size.byteCount, stored.id.value,
                )
            }
            val orientation = found.orientation
            if (stored.orientation == null && orientation != null) {
                execute("UPDATE page SET orientation = ? WHERE id = ? AND orientation IS NULL", orientation.code, stored.id.value)
            }
        }
    }

    private fun insertSeries(title: String, source: SourceReference?): SeriesId {
        val seriesId = SeriesId(newId())
        execute(
            "INSERT INTO series (id, title, source_id, source_series_key) VALUES (?, ?, ?, ?)",
            seriesId.value, title, source?.sourceId, source?.seriesKey,
        )
        return seriesId
    }

    private fun insertManifest(chapterId: ChapterId, revision: Int, chapter: LocalChapterImport): ManifestRevisionId {
        val revisionId = ManifestRevisionId(newId())
        execute(
            "INSERT INTO manifest_revision (id, chapter_id, revision, publication_date) VALUES (?, ?, ?, ?)",
            revisionId.value, chapterId.value, revision, chapter.publicationDate?.toString(),
        )
        chapter.pages.forEachIndexed { ordinal, page ->
            execute(
                """
                INSERT INTO page
                    (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure, width, height, byte_count, orientation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                newId(), revisionId.value, ordinal, page.entryName, page.sourceOrdinal, page.contentSha256, page.failure?.code,
                page.size?.width, page.size?.height, page.size?.byteCount, page.orientation?.code,
            )
        }
        return revisionId
    }

    private fun bind(
        accessReference: String,
        editionId: EditionId? = null,
        chapterId: ChapterId? = null,
        fileModifiedAt: Instant? = null,
        grant: String? = null,
        displayName: String? = null,
        kind: ChapterKind? = null,
    ) {
        execute(
            """
            INSERT INTO local_file_binding
                (id, access_reference, edition_id, chapter_id, file_modified_at, grant_reference, display_name, kind)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            newId(), accessReference, editionId?.value, chapterId?.value, fileModifiedAt?.toEpochMilliseconds(),
            grant, displayName, kind?.code,
        )
    }

    private fun currentRevisionId(chapterId: ChapterId): ManifestRevisionId =
        list("SELECT id FROM manifest_revision WHERE chapter_id = ? ORDER BY revision DESC LIMIT 1", chapterId.value) {
            ManifestRevisionId(it.getText(0))
        }.single()

    private fun editionOf(chapterId: ChapterId): EditionId =
        chapterEdition(chapterId) ?: error("The library has no chapter $chapterId.")

    /** Whether [editionId] came from a backup, whose files and names the library keeps apart. */
    private fun hasImportedOrigin(editionId: EditionId): Boolean =
        list("SELECT 1 FROM imported_edition WHERE edition_id = ?", editionId.value) { true }.isNotEmpty()

    /**
     * Refuses [edition]'s own references and the [excluded] ones it leaves out of a folder or the
     * folder no longer lists, when one of them is bound to a title that came from a backup. Such a
     * title keeps its own files, linked one chapter at a time, so nothing here binds or changes them,
     * whichever role a reference takes.
     */
    private fun refuseKeptFiles(edition: LocalEditionImport, excluded: Collection<String>) {
        val references = listOfNotNull(edition.containerReference) + edition.chapters.map { it.fileReference } + excluded
        refuseKeptFiles(references.mapNotNull(::localFileBinding))
    }

    /** Refuses [bindings] when one of them belongs to a title that came from a backup. */
    private fun refuseKeptFiles(bindings: Collection<LocalFileBinding>) {
        val kept = bindings.any { binding ->
            val edition = binding.editionId ?: binding.chapterId?.let(::editionOf)
            edition != null && hasImportedOrigin(edition)
        }
        if (kept) throw ImportedFilesConflictException()
    }

    private fun seriesOf(editionId: EditionId): SeriesId =
        list("SELECT series_id FROM edition WHERE id = ?", editionId.value) { SeriesId(it.getText(0)) }.single()

    private fun seriesWithSource(source: SourceReference): SeriesId? =
        list(
            "SELECT id FROM series WHERE source_id = ? AND source_series_key = ?",
            source.sourceId, source.seriesKey,
        ) { SeriesId(it.getText(0)) }.singleOrNull()

    private fun conflict(message: String): Nothing {
        throw LibraryImportConflictException(message)
    }

    private fun stale(message: String): Nothing {
        throw LibraryStaleStateException(message)
    }

    private fun newId(): String = Uuid.random().toString()
}
