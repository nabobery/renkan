package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.backup.DecisionHash
import app.renkan.backup.ExportProjection
import app.renkan.backup.MergeCheck
import app.renkan.backup.MergeResult
import app.renkan.backup.RenkanCopy
import app.renkan.backup.ReviewedMerge
import app.renkan.backup.RowDigest
import app.renkan.backup.copyTextBytes
import app.renkan.backup.validateRows
import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.time.Instant

interface LibraryReader {
    /** The extension repositories the person added and what they published. */
    val catalog: RepositoryReader

    val activation: ActivationReader

    /** Configured sources and what the library has from them. */
    val remote: RemoteLibraryReader

    /** What was imported from backups of other apps. */
    val imports: ImportReader

    /** Chapters downloaded on this device. */
    val offline: OfflineCopiesReader

    /** Chapters asked for to download on this device. */
    val downloads: DownloadRequestsReader

    /** Settings of this device and its titles, never backed up. */
    val settings: DeviceSettingsReader

    /** Refresh runs and what the person chose to refresh on this device, never backed up. */
    val refresh: RefreshReader

    val display: LibraryDisplay

    /** All series in the order they were added. */
    fun series(): List<SeriesRecord>
    fun editions(seriesId: SeriesId): List<EditionRecord>
    fun edition(editionId: EditionId): EditionRecord?
    fun chapters(editionId: EditionId): List<ChapterRecord>

    /** Every manifest revision of the chapter, oldest first. The last one is current. */
    fun manifestRevisions(chapterId: ChapterId): List<ManifestRevision>
    fun localFileBindings(): List<LocalFileBinding>
    fun localFileBinding(accessReference: String): LocalFileBinding?

    /** Whether any file or folder on this device is bound to a chapter, whether or not its title is listed. */
    fun hasFileBindings(): Boolean

    /** The binding of a chapter's file, or null when the chapter has none. */
    fun chapterBinding(chapterId: ChapterId): LocalFileBinding?

    /** The edition of [chapterId], in the library or outside it, or null when the library has no such chapter. */
    fun chapterEdition(chapterId: ChapterId): EditionId?

    /** Whether the library keeps [editionId] out of its default listing, in a category that is hidden. */
    fun editionHidden(editionId: EditionId): Boolean

    /**
     * The edition of [chapterId] when it came from a backup, shows outside the library and was not
     * removed, or null otherwise. Such a title opens where it shows, as one from a source does.
     */
    fun outsideImportedEdition(chapterId: ChapterId): EditionId?

    /** What the library remembers of reading [chapterId], with generation 0 and nothing else for an unread chapter. */
    fun readingProgress(chapterId: ChapterId): ReadingProgress

    /** Where the other app stopped in [chapterId], when the reader may offer to go there (ADR 0021), else null. */
    fun claimedPlace(chapterId: ChapterId): ClaimedPlace?

    /** The layout the person chose for [editionId] on this device, or null when they chose none. Never backed up. */
    fun readingLayout(editionId: EditionId): ReadingLayout?

    /** Every category in the order it was created. */
    fun categories(): List<CategoryRecord>

    /** The categories [editionId] belongs to, in the order they were created. */
    fun categoriesOf(editionId: EditionId): List<CategoryId>

    fun isBookmarked(chapterId: ChapterId): Boolean

    /**
     * Up to [limit] chapters of editions in the library, removed ones left out, with the last time
     * each was read, the most recent first. Unless [includeHidden], chapters of editions in a hidden
     * category are left out before the limit applies.
     */
    fun readingHistory(limit: Int, includeHidden: Boolean = true): List<ReadingHistoryEntry>
}

interface LibraryWriter : LibraryReader {
    override val catalog: RepositoryWriter

    override val activation: ActivationWriter

    override val remote: RemoteLibraryWriter

    override val imports: ImportWriter

    override val offline: OfflineCopiesWriter

    override val downloads: DownloadRequestsWriter

    override val settings: DeviceSettingsWriter

    override val refresh: RefreshWriter

    /**
     * Adds an edition or updates one imported before. Existing chapters are found only through
     * their file bindings, and an existing series also through its [SourceReference].
     *
     * @throws LibraryImportConflictException when the references point at different editions or
     *   series. The enclosing write rolls back and throws it, even when the block catches it.
     * @throws ImportedFilesConflictException when a reference is bound to a title that came from a
     *   backup, whose files are linked one chapter at a time.
     */
    fun importEdition(edition: LocalEditionImport): EditionImportResult

    /**
     * Like [importEdition] after checking what the caller compared: for each chapter's file
     * reference, [expectedRevisions] holds the current revision of the chapter it was bound to, or
     * null when it was not bound. It must name every chapter of [edition]. [excluded] names the
     * references the import leaves out of a folder or the folder no longer lists, which are checked
     * like the others although nothing is imported at them.
     *
     * @throws LibraryStaleStateException when a file is now bound differently or its chapter has
     *   another current revision.
     * @throws ImportedFilesConflictException when one of the references, [excluded] included, is
     *   bound to a title that came from a backup.
     */
    fun importEdition(
        edition: LocalEditionImport,
        expectedRevisions: Map<String, ManifestRevisionId?>,
        excluded: Collection<String> = emptyList(),
    ): EditionImportResult

    /**
     * Applies [relink] and returns the chapter's current revision afterwards.
     *
     * @throws LibraryStaleStateException when the chapter is no longer bound to
     *   [ChapterRelink.expectedReference] or has a revision other than [ChapterRelink.expectedRevision].
     * @throws LibraryImportConflictException when another binding already uses the new reference, or
     *   the pages differ and [ChapterRelink.allowNewRevision] is not set.
     */
    fun relinkChapter(relink: ChapterRelink): ChapterImportResult

    /**
     * Binds [ChapterLink.chapter]'s file to [ChapterLink.chapterId] and stores its pages as the
     * chapter's first revision. The edition must have come from a backup, have no source and not be
     * removed; the chapter must have no pages and no file; the file must have no binding in any role.
     * Reading progress, the generation, claims, membership and every imported fact stay as they were.
     *
     * @throws LibraryStaleStateException when the chapter is not part of an imported edition that is
     *   not removed and has no source, when the chapter has pages or a file, or when its generation is
     *   not [ChapterLink.expectedGeneration]. Nothing is written then.
     * @throws LibraryImportConflictException when the file already has a binding, whichever role it has.
     */
    fun linkChapter(link: ChapterLink): ChapterImportResult

    /**
     * Records the sizes and orientations [chapter] found for pages of [chapterId]'s current revision
     * that have none, as for pages added before the library kept them, keeping every identity,
     * revision and reading state. The caller compared [chapter] with revision [expectedRevision] of
     * the file at [expectedReference]. Only pages with the same digest are updated, and a recorded
     * size or orientation is never replaced. Returns false, changing nothing, when the chapter is no
     * longer bound to that file, has another current revision, or other pages.
     */
    fun addMissingPageDetails(chapterId: ChapterId, expectedReference: String, expectedRevision: ManifestRevisionId, chapter: LocalChapterImport): Boolean

    /**
     * Stores [update] as the chapter's reading position and moves its furthest point to the
     * position when that lies farther in reading order. A furthest point in an earlier revision
     * is first carried to the same page of the current one as [ManifestRevision.carry] does, and
     * dropped when it has no match there. A [ReadingPositionUpdate.completed] update also records
     * the chapter as completed in its generation, once however often it is sent. Returns the
     * progress afterwards.
     *
     * @throws ReadingStateResetException when the chapter's generation is not
     *   [ReadingPositionUpdate.generation].
     * @throws LibraryStaleStateException when the chapter's current revision is not
     *   [ReadingPositionUpdate.revisionId], or the position names a page outside that revision.
     *   Nothing is stored then.
     */
    fun saveReadingPosition(update: ReadingPositionUpdate): ReadingProgress

    /**
     * Starts reading [chapterId] over: a new generation without a position, furthest point or
     * completion. Completions of earlier generations are kept. Returns the progress afterwards.
     *
     * @throws ReadingStateResetException when the chapter's generation is not [expectedGeneration].
     * @throws LibraryStaleStateException when [expectedRevision] is given and is not the chapter's
     *   current revision. Nothing is stored then.
     */
    fun resetReading(chapterId: ChapterId, expectedGeneration: Long, expectedRevision: ManifestRevisionId? = null): ReadingProgress

    /**
     * Records [chapterId] as read in [expectedGeneration] and [expectedRevision], as the person
     * said, keeping its position and furthest point and adding nothing to its history. Returns the
     * progress afterwards.
     *
     * @throws ReadingStateResetException when the chapter's generation is not [expectedGeneration].
     * @throws LibraryStaleStateException when the chapter's current revision is not
     *   [expectedRevision]. Nothing is stored then.
     */
    fun markRead(chapterId: ChapterId, expectedRevision: ManifestRevisionId, expectedGeneration: Long): ReadingProgress

    /**
     * Makes [layout] the one [editionId]'s chapters open with on this device, replacing any chosen before. Reading
     * progress, history and completions stay as they were. Removing the edition keeps the layout.
     *
     * @throws LibraryStaleStateException when the library has no edition [editionId].
     */
    fun setReadingLayout(editionId: EditionId, layout: ReadingLayout)

    /** Forgets the layout chosen for [editionId], if any, and changes nothing else. */
    fun clearReadingLayout(editionId: EditionId)

    /** @throws LibraryStaleStateException when the library has no edition [editionId]. */
    fun setFavorite(editionId: EditionId, favorite: Boolean)

    /** @throws LibraryStaleStateException when the library has no chapter [chapterId]. */
    fun setBookmark(chapterId: ChapterId, bookmarked: Boolean)

    /**
     * Takes [editionId] out of the library at [removedAt]. Its chapters, files, bindings, grants,
     * reading state and history stay, so [restoreEdition], importing its files again or adding it
     * again from its source brings it back with the same identities. A refresh in progress ends, and
     * its download requests are paused as [DownloadRequestsWriter.pauseFor] pauses them, in this write.
     *
     * @throws LibraryStaleStateException when the edition does not exist or is already removed.
     */
    fun removeEdition(editionId: EditionId, removedAt: Instant)

    /** @throws LibraryStaleStateException when [editionId] does not exist or is not removed. */
    fun restoreEdition(editionId: EditionId)

    /**
     * Adds a category named [name] with surrounding spaces trimmed.
     *
     * @throws CategoryNameTakenException when another category has that name, ignoring the case of ASCII letters.
     */
    fun createCategory(name: String): CategoryId

    /** @throws CategoryNameTakenException when another category has that name, ignoring the case of ASCII letters. */
    fun renameCategory(categoryId: CategoryId, name: String)

    fun setCategoryHidden(categoryId: CategoryId, hidden: Boolean)

    /** Deletes the category, its memberships and whether refresh includes it. Its editions stay in the library. */
    fun deleteCategory(categoryId: CategoryId)

    /** @throws LibraryStaleStateException when the edition or the category does not exist. */
    fun setCategoryMembership(editionId: EditionId, categoryId: CategoryId, member: Boolean)
}

/**
 * The library on this device, stored in one SQLite file.
 *
 * One connection performs all work, one transaction at a time. Transaction blocks are not
 * suspending, so file access, decoding and other slow work belong before or after them. A block's
 * reader or writer stops working when the block returns. Cancelling a caller before its transaction
 * begins skips it. A transaction that has begun runs to commit or rollback.
 */
class LibraryDatabase private constructor(private val connection: SQLiteConnection, private val packageFormat: PackageFormat) {

    private val confinement = Dispatchers.IO.limitedParallelism(1)
    private var closed = false
    private val commits = MutableStateFlow(0L)
    internal val changes = commits.asStateFlow()

    suspend fun <T> read(block: (LibraryReader) -> T): T =
        transaction("BEGIN DEFERRED", ::SqlLibraryReader, block)

    /** Reads one commit in insertion order, except for receipts, which have their own commit sequence. */
    internal suspend fun backupSnapshot(limits: SnapshotLimits, selection: BackupSelection = BackupSelection()): List<BackupRow> {
        val context = currentCoroutineContext()
        return read { connection.backupRows(limits, selection) { context.ensureActive() } }
    }

    /**
     * Gives each row of [backupSnapshot] to [visit] inside the same single read, so that the rows need not be held
     * together. Every save waits until the read ends, so [visit] may only stage the rows privately on this device.
     */
    internal suspend fun backupSnapshot(limits: SnapshotLimits, selection: BackupSelection, visit: (BackupRow) -> Unit) {
        val context = currentCoroutineContext()
        read { connection.visitBackupRows(limits, selection, ensureActive = { context.ensureActive() }, visit = visit) }
    }

    internal suspend fun reviewReconnection(
        edition: EditionId,
        ticket: SourceTicket,
        listing: RemoteEditionListing,
        keys: Map<ChapterId, String>,
        agreement: Agreement,
        hiddenCategory: CategoryId? = null,
        sites: Set<SiteOrigin> = emptySet(),
    ): ReviewedReconnection = transaction("BEGIN DEFERRED", ::SqlLibraryReader) { reader ->
        ReviewedReconnection.review(connection, reader.remote, edition, ticket, listing, keys, agreement, hiddenCategory, sites)
    }

    /**
     * Cancellation and withdrawal can stop the transfer through its final check. After that, finish
     * the commit and read the stored match even if the caller is cancelled or the answer is lost.
     */
    internal suspend fun confirmReconnection(review: ReviewedReconnection): ReconnectionResult {
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            withContext(confinement) {
                caller.ensureActive()
                val retry = review.submittedTo(connection)
                val failure = if (retry) null else try {
                    transaction("BEGIN IMMEDIATE", ::SqlLibraryWriter) {
                        review.confirm(connection, it.remote) { caller.ensureActive() }
                    }
                    null
                } catch (failure: Exception) {
                    if (!review.submittedTo(connection)) throw failure
                    failure
                }
                val stored = try {
                    read { review.stored(it.remote) }
                } catch (_: Exception) {
                    null
                }
                when {
                    stored == null -> ReconnectionResult.Unknown
                    !stored -> throw failure ?: LibraryStaleStateException("The title or source no longer matches.")
                    retry -> ReconnectionResult.AlreadyReconnected
                    else -> ReconnectionResult.Reconnected
                }
            }
        }
    }

    /** After an uncertain commit, query only the receipt. A null result means this attempt has no receipt. */
    internal suspend fun recoveryResult(attempt: RecoveryAttempt): RecoveryResult? = read { connection.recoveryResult(attempt) }

    internal suspend fun checkRecovery(attempt: RecoveryAttempt): RecoveryResult? = read { it.checkRecovery(attempt) }

    private fun LibraryReader.checkRecovery(attempt: RecoveryAttempt): RecoveryResult? =
        connection.recoveryResult(attempt) ?: if (imports.isFresh() && !connection.hasRecoveredSearches()) null else RecoveryResult.Occupied

    internal suspend fun recover(attempt: RecoveryAttempt, copy: RenkanCopy, limits: SnapshotLimits, at: Instant): RecoveryResult {
        val context = currentCoroutineContext()
        return recovering(attempt) {
            if (copy.rows.size > limits.rows) throw SnapshotTooLargeException()
            var remaining = limits.textBytes
            for (row in copy.rows) {
                context.ensureActive()
                for (value in row.values) if (value is String) {
                    remaining -= copyTextBytes(value)
                    if (remaining < 0) throw SnapshotTooLargeException()
                }
            }
            validateRows(copy.rows)
            connection.restoreRows(attempt, at, limits, { context.ensureActive() }) { visit -> copy.rows.forEach(visit) }
            check(connection.backupRows(limits, BackupSelection(notes = true, searches = true), recoveredOnly = true) { context.ensureActive() } == copy.rows)
        }
    }

    /**
     * Recovers the rows that [rows] gives, inserting each as it arrives, in one write. [rows] checks each row and throws
     * when its copy proves damaged, and then nothing is kept. The rows read back must match the rows inserted, by
     * [hash], before the write commits.
     */
    internal suspend fun recover(
        attempt: RecoveryAttempt,
        limits: SnapshotLimits,
        at: Instant,
        hash: () -> DecisionHash,
        rows: ((BackupRow) -> Unit) -> Unit,
    ): RecoveryResult {
        val context = currentCoroutineContext()
        return recovering(attempt) {
            val inserted = RowDigest(hash())
            connection.restoreRows(attempt, at, limits, { context.ensureActive() }) { visit ->
                rows { row ->
                    inserted.add(row)
                    visit(row)
                }
            }
            val stored = RowDigest(hash())
            connection.visitRecoveredRows(limits, { context.ensureActive() }, stored::add)
            check(inserted.finish() == stored.finish())
        }
    }

    private suspend fun recovering(attempt: RecoveryAttempt, restore: () -> Unit): RecoveryResult = try {
        write { writer ->
            writer.checkRecovery(attempt) ?: RecoveryResult.Applied.also { restore() }
        }
    } catch (_: SearchConflict) {
        RecoveryResult.Occupied
    }

    /**
     * Commits when [block] returns and rolls back when it throws. A failed import prevents
     * further imports and commit, even if [block] catches the exception.
     */
    suspend fun <T> write(block: (LibraryWriter) -> T): T =
        transaction("BEGIN IMMEDIATE", ::SqlLibraryWriter, block)

    /**
     * Like [read], for a comparison within [limits]. Nothing read by [block] may outlive it except what it
     * returns. Cancelling the caller stops it at the next row, since every save waits for it.
     *
     * @throws MergeTooLargeException when it needs more.
     */
    internal suspend fun <T> readMerge(limits: MergeLimits, block: (StoredLibrary, MergeBudget) -> T): T {
        val context = currentCoroutineContext()
        return transaction("BEGIN DEFERRED", ::SqlLibraryReader) { reader ->
            val budget = MergeBudget(limits) { context.ensureActive() }
            reader.merges(budget).use { block(it, budget) }
        }
    }

    internal suspend fun readExport(scope: ExportScope, limits: ExportLimits): ExportProjection {
        val context = currentCoroutineContext()
        return transaction("BEGIN DEFERRED", ::SqlLibraryReader) { reader ->
            val budget = MergeBudget(limits.read) { context.ensureActive() }
            reader.merges(budget).use { SqlExportReader(connection, it, budget).read(scope, limits) }
        }
    }

    /**
     * Looks for the receipt of [reviewed] and compares again, and writes nothing. It is enough for a merge without
     * effects. Cancelling the caller stops it like [readMerge].
     *
     * @throws MergeTooLargeException when the comparison now needs more than it may use.
     */
    internal suspend fun checkMerge(reviewed: ReviewedMerge): MergeCheck {
        val context = currentCoroutineContext()
        return transaction("BEGIN DEFERRED", ::SqlLibraryReader) { reader ->
            val receipt = reader.imports.receipt(reviewed.attempt.id)
            if (receipt != null) return@transaction if (receipt.attempt == reviewed.attempt) MergeCheck.Applied(receipt) else MergeCheck.Conflict
            val budget = MergeBudget(reviewed.limits) { context.ensureActive() }
            reader.merges(budget).use { reviewed.recheck(it, budget) } ?: return@transaction MergeCheck.Stale
            if (reviewed.result == MergeResult.Changes) MergeCheck.Ready else MergeCheck.Nothing(reviewed.result)
        }
    }

    /**
     * Applies [reviewed] with its receipt, or returns the receipt when the attempt was applied before. A failure before
     * the commit leaves the library as it was, unless a suppressed exception says that the rollback failed too. Cancelling
     * the caller can lose the answer of a merge that was committed, so then only the attempt's receipt tells.
     *
     * @throws ImportAttemptMismatchException when another import used the attempt's ID.
     * @throws MergeStaleException when anything that the decision rests on is different now.
     * @throws MergeTooLargeException when the comparison now needs more than it may use.
     * @throws IllegalArgumentException when [reviewed] has nothing to write.
     */
    internal suspend fun writeMerge(reviewed: ReviewedMerge, at: Instant): ImportReceipt =
        transaction("BEGIN IMMEDIATE", ::SqlLibraryWriter) { it.merge(reviewed, at) }

    /** Waits for earlier transactions, then closes the file. Later calls fail. */
    suspend fun close() {
        withContext(confinement + NonCancellable) {
            if (!closed) {
                closed = true
                connection.close()
            }
        }
    }

    private suspend fun <V : SqlLibraryReader, T> transaction(
        begin: String,
        view: (SQLiteConnection, PackageFormat) -> V,
        block: (V) -> T,
    ): T = withContext(confinement) {
        check(!closed) { "The library database is closed." }
        var writing = false
        connection.inTransaction(begin) {
            val transactionView = view(connection, packageFormat)
            writing = transactionView is SqlLibraryWriter
            try {
                block(transactionView).also { transactionView.prepareCommit() }
            } finally {
                transactionView.end()
            }
        }.also {
            if (writing) commits.value++
        }
    }

    companion object {
        /**
         * Opens the library at [path], creating it when the file is new or empty. When the caller is
         * cancelled before this returns, the file is closed again. Activation records are device-local.
         * Use the same [packageFormat] every time this library opens.
         *
         * @throws UnsupportedLibraryDatabaseException when the file belongs to another application,
         *   has a newer schema or has broken references. The file is left unchanged.
         */
        suspend fun open(path: String, packageFormat: PackageFormat): LibraryDatabase = open(path, BundledSQLiteDriver(), packageFormat)

        internal suspend fun open(path: String, driver: SQLiteDriver, packageFormat: PackageFormat): LibraryDatabase {
            var opened: LibraryDatabase? = null
            try {
                return withContext(Dispatchers.IO) {
                    val connection = driver.open(path)
                    try {
                        LibrarySchema.prepare(connection)
                    } catch (failure: Throwable) {
                        connection.close()
                        throw failure
                    }
                    LibraryDatabase(connection, packageFormat).also { opened = it }
                }
            } catch (failure: Throwable) {
                // The caller was cancelled after the file opened, so nobody else can close it.
                opened?.let { database ->
                    try {
                        withContext(NonCancellable) { database.close() }
                    } catch (closeFailure: Throwable) {
                        failure.addSuppressed(closeFailure)
                    }
                }
                throw failure
            }
        }
    }
}

/** Commits when [block] returns. Rolls back when [block] or the commit fails, unless SQLite already did. */
internal inline fun <T> SQLiteConnection.inTransaction(begin: String, block: () -> T): T {
    execSQL(begin)
    try {
        val result = block()
        execSQL("COMMIT")
        return result
    } catch (failure: Throwable) {
        if (inTransaction()) {
            try {
                execSQL("ROLLBACK")
            } catch (rollbackFailure: Throwable) {
                failure.addSuppressed(rollbackFailure)
            }
        }
        throw failure
    }
}
