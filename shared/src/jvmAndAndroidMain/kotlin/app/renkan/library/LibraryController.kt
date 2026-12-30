package app.renkan.library

import app.renkan.catalog.PackageFormat
import app.renkan.library.ChapterAvailability.Changed
import app.renkan.library.ChapterAvailability.Ready
import app.renkan.library.ChapterAvailability.Unavailable
import app.renkan.library.ChapterAvailability.Unchecked
import app.renkan.library.ChapterAvailability.Unresolved
import app.renkan.library.ChapterAvailability.Unverified
import app.renkan.library.LibraryActivity.Adding
import app.renkan.library.LibraryActivity.Checking
import app.renkan.library.LibraryActivity.Linking
import app.renkan.library.LibraryActivity.Relinking
import app.renkan.library.access.AccessNotKeptException
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.FolderChildren
import app.renkan.library.access.FolderTooLargeException
import app.renkan.library.access.GrantStore
import app.renkan.library.access.ListingIncompleteException
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.LocationTimeout
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.access.TreePermissions
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.EntryNames
import app.renkan.library.index.EntryRole
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.offline.DownloadStorageController
import app.renkan.library.offline.DownloadUnavailableException
import app.renkan.library.offline.Downloads
import app.renkan.library.offline.NewDownloadPages
import app.renkan.library.offline.OfflineChapters
import app.renkan.library.offline.OfflineStore
import app.renkan.library.offline.ReaderAdmission
import app.renkan.library.offline.StoredPageUnreadableException
import app.renkan.library.storage.CategoryImpact
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadRequestStaleException
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.ImportedCollectionFacts
import app.renkan.library.storage.ImportedSeriesMatch
import app.renkan.library.storage.OfflineCopy
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkNoOverlapException
import app.renkan.library.storage.SourceLinkNotEligibleException
import app.renkan.library.storage.SourceLinkOffer
import app.renkan.library.storage.SourceLinkOwnedException
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.SourceLinkSourceChangedException
import app.renkan.library.storage.SourceLinkWrite
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ListingPage
import app.renkan.library.storage.OutsideCounts
import app.renkan.library.storage.ListedChapter
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryNameTakenException
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ChapterRecord
import app.renkan.library.storage.ChapterImportOutcome
import app.renkan.library.storage.ChapterKind
import app.renkan.library.storage.ChapterLink
import app.renkan.library.storage.ChapterRelink
import app.renkan.library.storage.ClaimedPlace
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportedFilesConflictException
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryImportConflictException
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalFileBinding
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ReadingProgress
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ListedHistory
import app.renkan.library.storage.Member
import app.renkan.library.storage.UnsupportedLibraryDatabaseException
import app.renkan.library.storage.carry
import app.renkan.library.storage.hasContentOf
import app.renkan.library.storage.lacksDetailsOf
import app.renkan.reader.ChapterReader
import app.renkan.reader.ChapterOrigin
import app.renkan.reader.ChapterUnavailableException
import app.renkan.reader.LoadedChapter
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderSession
import app.renkan.source.SourceFailure
import app.renkan.source.explanation
import app.renkan.source.sourceProblem
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Adds, rescans and relinks local chapters, one action at a time.
 *
 * Each action picks or locates documents and indexes them before any transaction, compares them
 * with what the library holds, asks the person when pages differ, and then writes in one
 * transaction that checks the library still holds what was compared. Identity never follows a
 * title, a file name or matching pages alone: a chapter moves to another file only through an
 * explicit relink, and a relink without the same digest for every page is confirmed first. Pages
 * that could not be read have no digest, so they never show that a chapter is unchanged.
 *
 * Grants are reconciled from committed bindings after every action and at start, whether the action
 * finished, failed or was cancelled before or after its commit, so a grant nothing uses is released
 * and one a committed binding uses is kept.
 *
 * With [reading], each reader can open a chapter while actions run. By default there is one reader.
 * With [multipleReaders], opening an occupied chapter returns its reader for focus. Opening waits
 * for the previous chapter to close, so its last place is saved first. Saving a place writes
 * directly to the library, which never holds a transaction while files are read, so it does not
 * wait for an action to finish. Once a chapter closes, whether the library records it as read is
 * shown, without waiting for an action either. When an action relinks the open chapter, the reader
 * looks it up again at once, even while an earlier look-up still waits for the previous file.
 *
 * [beforeReading] is asked when a chapter opens, and must neither wait nor take long. What it
 * returns then ends work that gives way to reading, such as checking a backup, and the chapter
 * reads nothing until that returned.
 *
 * Changes to how the library is organized run one at a time in the order they were asked for, on
 * their own queue, so they neither wait for nor are ignored during an action. Each commits in one
 * transaction and is then shown. What a change made while an action runs says is shown at once and
 * again after the action's own outcome once it ends. Removing and restoring an edition are refused
 * while an action runs, and from when one of them is accepted until the last one accepted is shown,
 * [LibraryState.canStartAction] is false and an action asked for is ignored, so an import or rescan
 * never works on an edition that leaves or returns meanwhile. A removed edition keeps its bindings,
 * so its grants are kept, and rescans and the listing leave it out. Whatever is shown is read after
 * the commits it reflects, under one lock, so a later listing never gives way to an earlier one.
 * When the open chapter's progress starts over, it stops saving and says so, apart from a chapter
 * whose pages changed.
 */
class LibraryController internal constructor(
    internal val databasePath: String,
    val packageFormat: PackageFormat,
    private val documents: LocalDocuments,
    private val picker: ChapterPicker,
    private val grants: GrantStore,
    private val scope: CoroutineScope,
    private val indexer: LocalChapterIndexer,
    private val afterCommit: suspend () -> Unit,
    private val reading: PageReading? = null,
    private val remoteChapters: RemoteChapters? = null,
    private val links: RemoteLinks? = null,
    private val beforeReading: () -> suspend () -> Unit = { {} },
    private val onEditionRemoved: suspend (EditionId) -> Unit = {},
    private val offline: OfflineChapters? = null,
    private val downloads: Downloads? = null,
    offlineStore: (suspend () -> OfflineStore?)? = null,
    private val multipleReaders: Boolean = false,
    open: suspend (String) -> LibraryDatabase = { LibraryDatabase.open(it, packageFormat) },
) : LocalLibrary {

    constructor(
        databasePath: String,
        packageFormat: PackageFormat,
        documents: LocalDocuments,
        picker: ChapterPicker,
        grants: GrantStore,
        scope: CoroutineScope,
        reading: PageReading? = null,
        remoteChapters: RemoteChapters? = null,
        links: RemoteLinks? = null,
        onEditionRemoved: suspend (EditionId) -> Unit = {},
        beforeReading: () -> suspend () -> Unit = { {} },
        offline: OfflineChapters? = null,
        downloads: Downloads? = null,
        offlineStore: (suspend () -> OfflineStore?)? = null,
        multipleReaders: Boolean = false,
    ) : this(
        databasePath, packageFormat, documents, picker, grants, scope, LocalChapterIndexer(), {}, reading, remoteChapters, links, beforeReading,
        onEditionRemoved = onEditionRemoved, offline = offline, downloads = downloads, offlineStore = offlineStore, multipleReaders = multipleReaders,
    )

    private val mutableState = LibraryPublications(LibraryState(readsSources = reading != null && remoteChapters != null))
    override val state: StateFlow<LibraryState> = mutableState
    internal val restoreLifetime get() = mutableState.publications.value.restoreLifetime

    internal fun bindRestores() {
        mutableState.startRestoreLifetime { it }
    }

    private val database = CompletableDeferred<LibraryDatabase>()

    /**
     * An open blocked in file I/O can outlive cancellation. Shutdown waits for the opener to finish
     * so it can close the file. If [scope] is cancelled before the opener starts, cancelling [database]
     * on completion releases callers waiting for it.
     */
    private val databaseOpening = scope.launch(Dispatchers.IO) {
        try {
            val opened = open(databasePath)
            if (!database.complete(opened)) withContext(NonCancellable) { runCatching { opened.close() } }
        } catch (failure: Throwable) {
            database.completeExceptionally(failure)
        }
    }.also { job -> job.invokeOnCompletion { database.cancel() } }
    private val serial = Mutex()
    internal val backupTrees = (grants as? TreePermissions)?.let { permissions ->
        TreeAccess(permissions, TreeJournal(File("$databasePath.backup-tree").toPath()), serial) {
            database.await().read { reader -> reader.localFileBindings().mapNotNullTo(HashSet()) { it.grantReference } }
        }
    }

    /**
     * The library's open database, for storage that shares its file, such as extension repositories.
     * SQLite accepts one writer, so nothing else opens the file. It closes with the library, so such
     * users stop first.
     *
     * @throws Exception when the library could not be opened.
     */
    suspend fun openDatabase(): LibraryDatabase = database.await()

    /** What the last check found for each chapter. Actions write it while edits and closing chapters publish it. */
    private val availability = ConcurrentHashMap<ChapterId, ChapterAvailability>()

    /** Held while an action starts or a removal or restore is accepted, so neither misses the other. */
    private val admission = Any()
    private val downloadJobs = SupervisorJob(scope.coroutineContext[Job])
    private val downloadScope = CoroutineScope(scope.coroutineContext + downloadJobs)

    /**
     * Removals and restores accepted and not yet shown, during which no action starts and
     * [LibraryState.savingEditionChange] is true. Guarded by [admission].
     */
    private var admitted = 0

    /** Changes to the library's organization accepted and not yet shown. Guarded by [admission]. */
    private var unshownEdits = 0

    /** What changes wait for while a merge writes, or null when none does. Guarded by [admission]. */
    private var claim: CompletableDeferred<Unit>? = null

    /** Set when closing starts, after which no [RestoreListing.write] or [RestoreListing.claim] is accepted. Guarded by [admission]. */
    private var restoreWritesClosed = false

    /** Completes when the accepted [RestoreListing] write ends, which closing waits for. Guarded by [admission]. */
    private var activeRestoreWrite: CompletableDeferred<Unit>? = null
    @Volatile
    private var running: Job? = null

    /** The action the library runs, or ran last, so a window can tell whether an action it started is still the current one. */
    internal val runningAction: Job? get() = synchronized(admission) { running }

    /**
     * Held from reading the library's chapters until showing them, so what is shown never goes
     * back to an earlier read. Never held while waiting for an action.
     */
    private val listing = Mutex()

    /** The chapter the running action relinked, whose open reader reads it again once the library shows it. Guarded by [serial]. */
    private var relinked: ChapterId? = null

    private val singleReader = newOwner()
    override val reader: StateFlow<ChapterReader?> = singleReader.reader

    private val openReaders = MutableStateFlow<List<ReaderHandle>>(emptyList())
    internal val readers = openReaders.asStateFlow()

    // Only the latest request matters, so a slow window never holds up an open.
    private val focusing = MutableSharedFlow<ReaderHandle>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** With [multipleReaders], the reader each [openChapter] opened or found open, whose window comes to the front. */
    internal val focusRequests: SharedFlow<ReaderHandle> = focusing.asSharedFlow()

    private val owners = mutableSetOf<ReaderOwner>()
    private val stopLookups = CompletableDeferred<Unit>()
    private val importsOpening = mutableSetOf<CompletableDeferred<Unit>>()
    private val openings = mutableSetOf<Opening>()
    private val closings = mutableSetOf<Closing>()
    private var restoring: RestoreListing? = null

    // ReaderAdmission calls the supplier under the same monitor as reserve, attach and detach.
    private val sessions = ReaderAdmission {
        buildSet {
            openings.forEach { add(it.chapter) }
            owners.forEach { add(checkNotNull(it.attached).chapterId) }
            closings.forEach { if (!it.saved) add(it.session.chapterId) }
        }
    }

    private val retention = offlineStore?.let { store ->
        DownloadStorageController(store, scope, ::openDatabase, sessions, onReleased = { publishListing() })
    }
    override val downloadStorage: DownloadStorage? get() = retention

    fun downloadCompleted() {
        retention?.schedule()
    }

    /** Closing of the library, after which no chapter opens. Guarded by [sessions]. */
    private var shutdown: Job? = null

    /** A layout asked for an edition and not saved yet, where null asks for none. */
    private class LayoutRequest(val layout: ReadingLayout?)

    /**
     * The layouts asked for and not saved yet, by edition. A later request replaces an earlier one. Its lock is held
     * while a request is recorded and its change queued, so changes are saved in the order they were asked for.
     */
    private val layoutRequests = HashMap<EditionId, LayoutRequest>()

    /** Changes to how the library is organized, which [editor] applies in the order they were asked for. */
    private val edits = Channel<Edit>(Channel.UNLIMITED)
    private val editor: Job

    init {
        running = scope.launch {
            serial.withLock {
                try {
                    io { documents.discardStagedCopies() }
                } catch (_: IOException) {
                    // A copy that cannot be deleted now is tried again at the next start.
                }
                val notice = try {
                    database.await()
                    null
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    describe(failure)
                }
                withContext(NonCancellable) { settle() }
                mutableState.update { it.copy(loaded = true, writable = notice == null, notice = notice ?: it.notice) }
            }
        }
        editor = scope.launch {
            for (edit in edits) apply(edit)
        }
    }

    override fun addFile() = start(Adding) {
        val file = picker.pickArchive() ?: return@start null
        val chapter = indexChapter(file)
        commit(LocalEditionImport(file.name.withoutArchiveExtension(), null, null, listOf(chapter)))
    }

    /**
     * Adds the chapters in a folder as one edition, skipping files that cannot be read and the links
     * and special files the listing leaves out. A folder or one of its subfolders with more entries
     * than the limit is refused before any chapter is read.
     */
    override fun addFolder() = start(Adding) {
        val folder = picker.pickFolder() ?: return@start null
        val limit = indexer.limits.maxEntries
        val listing = documents.children(folder, limit)
        val children = listing.documents.filterNot { it.name.startsWith(".") }
        val chapterDocuments = children
            .filter { it.isArchive() || (it.isFolder && documents.children(it, limit).documents.any { child -> child.isPage() }) }
            .sortedWith(compareBy(NaturalPageOrder) { it.name })
        if (chapterDocuments.isEmpty()) {
            if (children.none { it.isPage() }) return@start "No chapters found in “${folder.name}”."
            val chapter = indexChapter(folder)
            return@start commit(LocalEditionImport(folder.name, null, null, listOf(chapter)), leftOut = listing.leftOut(imported = emptySet()), folder = folder)
        }
        val unreadable = mutableListOf<UnreadableChapterException>()
        val chapters = chapterDocuments.mapNotNull { document ->
            try {
                indexChapter(document)
            } catch (failure: UnreadableChapterException) {
                unreadable += failure
                null
            }
        }
        if (chapters.isEmpty()) return@start "No chapters in “${folder.name}” could be read."
        val imported = chapters.mapTo(HashSet()) { it.fileReference }
        commit(LocalEditionImport(folder.name, null, folder.reference, chapters), unreadable, listing.leftOut(imported), folder)
    }

    override fun rescan() {
        startRescan()
    }

    private fun startRescan() = startAction(Checking) {
        val db = database.await()
        val bound = db.read { reader -> reader.boundChapters() }
        val changed = mutableListOf<Pair<BoundChapter, LocalChapterImport>>()
        // Unchanged chapters with pages added before the library recorded their sizes or orientations.
        val incomplete = mutableListOf<Pair<BoundChapter, LocalChapterImport>>()
        for (chapter in bound) {
            val kind = chapter.binding.kind ?: ChapterKind.Archive
            val found = try {
                documents.locate(chapter.binding.accessReference, chapter.binding.grantReference, kind == ChapterKind.Folder)
                    ?.takeIf { it.reference == chapter.binding.accessReference }
                    ?.let { indexChapter(it) }
            } catch (_: UnreadableChapterException) {
                null
            }
            availability[chapter.id] = when {
                found == null -> Unavailable
                !chapter.current.hasContentOf(found) -> Changed.also { changed += chapter to found }
                chapter.current.isProvenBy(found) -> Ready
                else -> Unverified
            }
            if (found != null && chapter.current.hasContentOf(found) && chapter.current.lacksDetailsOf(found)) incomplete += chapter to found
            publishAvailability()
        }
        if (incomplete.isNotEmpty()) {
            db.write { writer ->
                incomplete.forEach { (chapter, found) -> writer.addMissingPageDetails(chapter.id, chapter.binding.accessReference, chapter.current.id, found) }
            }
        }
        if (changed.isNotEmpty() && askToUpdate(changed.size)) {
            db.write { writer ->
                changed.forEach { (chapter, found) ->
                    writer.relinkChapter(ChapterRelink(chapter.id, chapter.binding.accessReference, chapter.current.id, found, allowNewRevision = true))
                }
            }
            changed.forEach { (chapter, found) -> availability[chapter.id] = found.checkedAvailability() }
            afterCommit()
            return@startAction "Updated ${chapters(changed.size)}."
        }
        val unavailable = bound.count { availability[it.id] == Unavailable }
        val unverified = bound.count { availability[it.id] == Unverified }
        when {
            unavailable > 0 -> "${chapters(unavailable)} can't be opened. Use Relink to find ${if (unavailable == 1) "it" else "them"}."
            changed.isNotEmpty() -> "${chapters(changed.size)} ${if (changed.size == 1) "has" else "have"} changed pages."
            unverified > 0 ->
                "${chapters(unverified)} ${if (unverified == 1) "has" else "have"} pages that can't be read, " +
                    "so ${if (unverified == 1) "it" else "they"} couldn't be fully checked."
            state.value.editions.any { it.importedFrom != null } -> "Finished checking local files."
            else -> "All chapters are ready."
        }
    }

    override fun relink(chapterId: ChapterId) {
        startRelink(chapterId)
    }

    private fun startRelink(chapterId: ChapterId) = startAction(Relinking) {
        val db = database.await()
        val chapter = db.read { reader -> reader.boundChapter(chapterId) } ?: return@startAction "This chapter has no file to relink."
        val kind = chapter.binding.kind ?: ChapterKind.Archive
        val document = (if (kind == ChapterKind.Folder) picker.pickFolder() else picker.pickArchive()) ?: return@startAction null
        val found = indexChapter(document)
        if (document.reference != chapter.binding.accessReference && db.read { it.localFileBinding(document.reference) } != null) {
            return@startAction "“${document.name}” is already in your library."
        }
        val samePages = chapter.current.isProvenBy(found)
        if (!samePages) {
            val title = chapter.title()
            val accepted = ask(
                title = "Use these pages?",
                message = "The pages in “${document.name}” don't match “$title”. Use them as a new version of this chapter?",
                confirmLabel = "Use new pages",
                dismissLabel = "Cancel",
            )
            if (!accepted) return@startAction null
        }
        currentCoroutineContext().ensureActive()
        // Once written, the open reader must learn of the new binding, even if the action is cancelled meanwhile.
        withContext(NonCancellable) {
            db.write { it.relinkChapter(ChapterRelink(chapterId, chapter.binding.accessReference, chapter.current.id, found, allowNewRevision = !samePages)) }
            availability[chapterId] = found.checkedAvailability()
            relinked = chapterId
        }
        afterCommit()
        "Relinked “${chapter.title()}”."
    }

    override fun linkFile(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) =
        start(Linking) { link(chapter, hiddenCategory, listingVersion, agreement, picker::pickArchive) }

    override fun linkFolder(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) =
        start(Linking) { link(chapter, hiddenCategory, listingVersion, agreement, picker::pickFolder) }

    /**
     * Links the file or folder [pick] chooses as the pages of [chapter], a chapter of a title that came
     * from a backup, as [LocalLibrary.linkFile] says. Choosing and reading the file happen outside every
     * transaction. The listing is checked under [listing], and the agreement and the closing of the
     * library inside the write, as [addToLibrary] checks them, so neither is missed while it waits.
     */
    private suspend fun link(
        chapter: LibraryChapter,
        hiddenCategory: CategoryId?,
        listingVersion: Long,
        agreement: Agreement,
        pick: suspend () -> LocalDocument?,
    ): String? {
        val document = pick() ?: return null
        val found = try {
            indexChapter(document)
        } catch (failure: UnreadableChapterException) {
            return describe(failure)
        }
        currentCoroutineContext().ensureActive()
        val db = database.await()
        // Held while the listing is checked and the link is written, so no other one is published between.
        val notice = listing.withLock {
            val state = mutableState.value
            val shown = state.agreesToListing(listingVersion)
            if (!shown) {
                LINK_CHANGED
            } else {
                withContext(NonCancellable) {
                    try {
                        val written = db.write { writer ->
                            // Checked in the transaction, since the window can close while the write waits for the database.
                            val agreed = agreement.active && synchronized(admission) { !restoreWritesClosed }
                            if (agreed) writer.linkChapter(ChapterLink(chapter.id, chapter.generation, found, hiddenCategory))
                            agreed
                        }
                        if (!written) return@withContext LINK_CHANGED
                    } catch (_: LibraryImportConflictException) {
                        return@withContext LINK_REFUSED
                    } catch (_: LibraryStaleStateException) {
                        return@withContext LINK_CHANGED
                    } catch (_: Exception) {
                        // Only a new transaction can establish what the library holds after a failed response.
                    }
                    try {
                        val binding = db.read { it.chapterBinding(chapter.id) }
                        if (binding?.accessReference == found.fileReference) {
                            availability[chapter.id] = found.checkedAvailability()
                            LINKED_FILE
                        } else {
                            "The chapter wasn't linked."
                        }
                    } catch (_: Exception) {
                        "Renkan couldn't confirm whether the chapter was linked. Check the library before linking again."
                    }
                }
            }
        }
        if (notice == LINKED_FILE) afterCommit()
        return notice
    }

    override suspend fun importedTitlesFor(source: SourceInstanceId, seriesKey: String): List<ImportedSeriesMatch> =
        database.await().read { reader -> reader.imports.seriesMatches(source, seriesKey) }

    override suspend fun importedCollectionOf(editionId: EditionId): ImportedCollectionFacts? =
        database.await().read { reader -> reader.imports.collectionOf(editionId) }

    override suspend fun sourceLinkOffer(
        editionId: EditionId,
        source: SourceInstanceId,
        listing: RemoteEditionListing,
        hiddenCategory: CategoryId?,
    ): SourceLinkOffer = database.await().read { reader -> reader.remote.sourceLinkOffer(editionId, source, listing, hiddenCategory) }

    override suspend fun linkSource(
        link: SourceLinkRequest,
        hiddenCategory: CategoryId?,
        listingVersion: Long,
        agreement: Agreement,
    ): SourceLinkOutcome {
        val answered = CompletableDeferred<SourceLinkOutcome>()
        // Admission and registration are one step, so closing waits for a link that was admitted.
        val action = startAction(Linking) {
            val outcome = linkSourceNow(link, hiddenCategory, listingVersion, agreement)
            answered.complete(outcome)
            outcome.words
        } ?: return SourceLinkOutcome.NotStarted
        // This action ends even when the library closes under it, and nothing written is abandoned.
        action.join()
        return if (answered.isCompleted) answered.getCompleted() else SourceLinkOutcome.NotStarted
    }

    /**
     * Writes the link of [link], a title from a backup and the listing the person found, as [linkFile]
     * writes a file: the listing is checked under [listing], and the agreement, the closing and the
     * listing another time are checked in the write, which the source runs under the account and sites
     * it found the title with. The link is read back in a new transaction, and an outcome that can't
     * be read is said, never retried.
     */
    private suspend fun linkSourceNow(link: SourceLinkRequest, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement): SourceLinkOutcome {
        val db = database.await()
        val writer = links ?: return SourceLinkOutcome.Refused(SOURCE_LINK_REFUSED)
        // Held while the listing is checked and the link is written, so no other one is published between.
        return listing.withLock {
            if (!mutableState.value.agreesToListing(listingVersion)) return@withLock SourceLinkOutcome.Refused(SOURCE_LINK_CHANGED)
            withContext(NonCancellable) {
                try {
                    val agreed = writer.linkFrom(link) { w ->
                        // Checked in the transaction, since the window can close while the write waits for the database.
                        val current = agreement.active && synchronized(admission) { !restoreWritesClosed }
                        if (current) {
                            val collection = w.imports.title(link.editionId)?.collection ?: throw SourceLinkNotEligibleException()
                            w.remote.linkImportedEdition(
                                SourceLinkWrite(link.ticket, link.editionId, collection, link.listing, link.counts, hiddenCategory, Clock.System.now()),
                            )
                        }
                        current
                    }
                    if (!agreed) return@withContext SourceLinkOutcome.Refused(SOURCE_LINK_CHANGED)
                } catch (refused: SourceLinkSourceChangedException) {
                    return@withContext SourceLinkOutcome.Refused(refused.message ?: SOURCE_LINK_CHANGED)
                } catch (refused: SourceLinkOwnedException) {
                    return@withContext SourceLinkOutcome.Refused(refused.message ?: SOURCE_LINK_REFUSED)
                } catch (refused: SourceLinkNoOverlapException) {
                    return@withContext SourceLinkOutcome.Refused(refused.message ?: SOURCE_LINK_REFUSED)
                } catch (refused: SourceLinkNotEligibleException) {
                    return@withContext SourceLinkOutcome.Refused(refused.message ?: SOURCE_LINK_REFUSED)
                } catch (_: LibraryStaleStateException) {
                    return@withContext SourceLinkOutcome.Refused(SOURCE_LINK_CHANGED)
                } catch (_: Exception) {
                    // The response was lost. Only the read-back can say what the library holds now.
                }
                // A new transaction, which is what turns a lost response into an answer either way.
                val link = try {
                    db.read { it.imports.importedLink(link.editionId) }
                } catch (_: Exception) {
                    return@withContext SourceLinkOutcome.Unknown(SOURCE_LINK_UNCONFIRMED)
                }
                if (link == null) return@withContext SourceLinkOutcome.Refused(SOURCE_LINK_REFUSED)
                val title = try {
                    db.read { it.imports.collectionOf(link.editionId) }?.title
                } catch (_: Exception) {
                    null
                }
                SourceLinkOutcome.Linked(link.editionId, if (title == null) SOURCE_LINKED else "Linked “$title” to its source.")
            }
        }
    }

    override fun cancel() {
        running?.cancel()
    }

    override fun setFavorite(editionId: EditionId, favorite: Boolean) = edit { db ->
        db.write { it.setFavorite(editionId, favorite) }
        null
    }

    /**
     * Shows [layout] for [editionId] at once and opens its chapters with it until the queued change saves it. A
     * change that fails, or that a closing library refuses, is forgotten, and the listing that follows shows what is stored.
     */
    override fun setReadingLayout(editionId: EditionId, layout: ReadingLayout?) {
        val request = LayoutRequest(layout)
        synchronized(layoutRequests) {
            layoutRequests[editionId] = request
            edit(refused = { forget(editionId, request) }) { db ->
                try {
                    // Written while no listing is read, so every listing read before it was shown while the request was kept.
                    listing.withLock {
                        db.write { if (layout == null) it.clearReadingLayout(editionId) else it.setReadingLayout(editionId, layout) }
                    }
                } finally {
                    forget(editionId, request)
                }
                null
            }
        }
        if (multipleReaders) for (owner in outsideReaders()) owner.edition.update { it?.withLayoutRequest() }
        mutableState.update { it.withLayoutRequests() }
    }

    private fun forget(editionId: EditionId, request: LayoutRequest) {
        synchronized(layoutRequests) { if (layoutRequests[editionId] === request) layoutRequests.remove(editionId) }
    }

    private fun layoutRequest(editionId: EditionId): LayoutRequest? = synchronized(layoutRequests) { layoutRequests[editionId] }

    private fun List<LibraryEdition>.withLayoutRequests(): List<LibraryEdition> = map { it.withLayoutRequest() }

    private fun LibraryEdition.withLayoutRequest(): LibraryEdition = layoutRequest(id)?.let { copy(readingLayout = it.layout) } ?: this

    private fun LibraryState.withLayoutRequests(): LibraryState =
        copy(editions = editions.withLayoutRequests(), removed = removed.withLayoutRequests(), unlisted = unlisted?.withLayoutRequest())

    override fun setBookmark(chapterId: ChapterId, bookmarked: Boolean) = edit { db ->
        db.write { it.setBookmark(chapterId, bookmarked) }
        null
    }

    /**
     * Marks [chapter] read as [LocalLibrary.markRead] says, while the library still holds a chapter of
     * a title that was not removed and that the person can see. The chapter needs no listing here, so
     * one the Outside window shows is marked too.
     */
    override fun markRead(chapter: LibraryChapter) = markRead(chapter, null, Agreement())

    override fun markRead(chapter: LibraryChapter, hiddenCategory: CategoryId?, agreement: Agreement) {
        val revision = chapter.revision ?: return
        edit { db ->
            mark(chapter) {
                db.write { writer ->
                    if (!writer.canMark(chapter.id, hiddenCategory, agreement)) throw LibraryStaleStateException("Chapter is not visible")
                    writer.markRead(chapter.id, revision, chapter.generation)
                }
                retention?.schedule()
            }
        }
    }

    /** Starts [chapter] over as [LocalLibrary.markUnread] says, as [markRead] writes its mark. */
    override fun markUnread(chapter: LibraryChapter) = markUnread(chapter, null, Agreement())

    override fun markUnread(chapter: LibraryChapter, hiddenCategory: CategoryId?, agreement: Agreement) {
        val revision = chapter.revision ?: return
        edit { db ->
            mark(chapter) {
                db.write { writer ->
                    if (!writer.canMark(chapter.id, hiddenCategory, agreement)) {
                        throw LibraryStaleStateException("Chapter is not visible")
                    } else {
                        writer.resetReading(chapter.id, chapter.generation, revision)
                        markedUnread(chapter)
                    }
                }
            }
        }
    }

    /**
     * What [markUnread] says once it wrote its mark: the chapter's own name for one of the library's,
     * and fixed words for one from a backup, whose name belongs to the app it came from.
     */
    private fun markedUnread(chapter: LibraryChapter): String =
        if (chapter.imported) IMPORTED_MARKED_UNREAD else "Marked “${chapter.title}” unread."

    /**
     * Whether [chapterId] can be marked now: the library holds its chapter and its edition, and the
     * edition was not removed. A title the library lists is marked as before, also in a hidden category
     * the person revealed. A title outside the library is marked only when it is in no hidden category
     * or belongs to the hidden category the Outside window still reveals. A hiding or a removal that
     * committed while the mark waited is seen inside the write, as is a chapter the library no longer has.
     */
    private fun LibraryReader.canMark(chapterId: ChapterId, hiddenCategory: CategoryId?, agreement: Agreement): Boolean {
        if (!agreement.active) return false
        val editionId = chapterEdition(chapterId) ?: return false
        val record = edition(editionId) ?: return false
        if (record.removedAt != null) return false
        val shown = mutableState.value
        if (shown.editions.any { edition -> edition.chapters.any { it.id == chapterId } }) return true
        if (hiddenCategory == null) return !editionHidden(editionId)
        return hiddenCategory in categoriesOf(editionId) && categories().any { it.id == hiddenCategory && it.hidden }
    }

    override fun removeEdition(editionId: EditionId) {
        val edition = state.value.editions.firstOrNull { it.id == editionId } ?: return
        val title = if (edition.importedFrom == null) edition.label() else "Imported title"
        editAlone(refusal = "“$title” wasn't removed because another action was running. Try again.") { db ->
            removingTitles { db.write { it.removeEdition(editionId, Clock.System.now()) } }
            if (edition.fromSource) {
                try {
                    onEditionRemoved(editionId)
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    // The removal and the pause of its requests have already committed.
                }
            }
            val kept = if (edition.importedFrom != null) {
                "Renkan keeps the imported chapters and reading data so you can restore them."
            } else if (edition.fromSource) {
                "Renkan keeps its reading data so you can restore it. Nothing changed at its source."
            } else {
                "Its files stay on this device, and Renkan keeps access to them and their reading data so you can restore it."
            }
            Outcome("Removed “$title” from your library. $kept", undo = editionId)
        }
    }

    override fun restoreEdition(editionId: EditionId) {
        val edition = state.value.removed.firstOrNull { it.id == editionId } ?: return
        val title = if (edition.importedFrom == null) edition.label() else "Imported title"
        editAlone(refusal = "“$title” wasn't restored because another action was running. Try again.") { db ->
            db.write { it.restoreEdition(editionId) }
            Outcome("Restored “$title” to your library.")
        }
    }

    override fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement) {
        val changed = "The library changed, so the title wasn't added. Try again."
        editAlone(refusal = "“Imported title” wasn't added because another action was running. Try again.") { db ->
            // Held while the listing and the agreement are checked and the title is written, so no other one is published between.
            val added = listing.withLock {
                val state = mutableState.value
                val shown = state.agreesToListing(listingVersion)
                if (!shown) {
                    false
                } else {
                    try {
                        db.write { writer ->
                            // Checked in the transaction, since the window can close while the write waits for the database.
                            val agreed = agreement.active && synchronized(admission) { !restoreWritesClosed }
                            if (agreed) writer.imports.addToLibrary(editionId, hiddenCategory)
                            agreed
                        }
                    } catch (_: LibraryStaleStateException) {
                        false
                    }
                }
            }
            if (added) Outcome("Added “Imported title” to your library.") else Outcome(changed)
        }
    }

    override fun createCategory(name: String) {
        if (name.isBlank()) return show(NAME_NEEDED)
        edit { db ->
            db.write { it.createCategory(name) }
            null
        }
    }

    override fun renameCategory(categoryId: CategoryId, name: String) {
        if (name.isBlank()) return show(NAME_NEEDED)
        edit { db ->
            db.write { it.renameCategory(categoryId, name) }
            null
        }
    }

    override fun hideCategory(categoryId: CategoryId) = privacyEdit { it.setCategoryHidden(categoryId, true) }

    override suspend fun categoryImpact(id: CategoryId) = database.await().read { it.display.categoryImpact(id) }

    override fun confirmCategoryChange(impact: CategoryImpact, delete: Boolean) = privacyEdit { writer ->
        val id = impact.category.id
        if (writer.display.categoryImpact(id) != impact) throw LibraryStaleStateException("Category changed")
        if (delete) writer.deleteCategory(id) else writer.setCategoryHidden(id, false)
    }

    override fun setCategoryMember(editionId: EditionId, categoryId: CategoryId, member: Boolean) =
        privacyEdit { it.setCategoryMembership(editionId, categoryId, member) }

    private fun privacyEdit(write: (LibraryWriter) -> Unit) = edit { db ->
        listing.withLock {
            staleReaders()
            mutableState.update { it.staleListing(updatingPrivacy = true) }
            db.write(write)
        }
        null
    }

    override fun retryListing() {
        scope.launch { publishListing() }
    }

    override suspend fun outsideTitles(hiddenCategory: CategoryId?, page: Int) =
        database.await().read { it.display.outsideTitles(hiddenCategory, page) }

    override suspend fun outsideDetails(id: EditionId, hiddenCategory: CategoryId?, page: Int) =
        database.await().read { reader ->
            reader.display.outsideDetails(id, hiddenCategory, page)?.let { details ->
                OutsideTitleDetails(details.title, ListingPage(details.chapters.rows.map { it.listed(reader) }, details.chapters.hasNext))
            }
        }

    override fun clearImportedReading(chapter: LibraryChapter) = edit { db ->
        db.write { it.imports.discardReading(chapter.id, chapter.generation) }
        Outcome("Cleared imported reading. Bookmarks and history are unchanged.")
    }

    /**
     * Runs [write], which marks [chapter], and refuses with a notice when its pages were replaced or
     * its progress started over since it was shown.
     */
    private suspend fun mark(chapter: LibraryChapter, write: suspend () -> Any?): Outcome? = try {
        (write() as? String)?.let(::Outcome)
    } catch (_: LibraryStaleStateException) {
        Outcome(
            if (chapter.imported) {
                IMPORTED_MARK_CHANGED
            } else {
                "“${chapter.title}” changed since the library showed it, so it wasn't marked. Try again."
            },
        )
    }

    /**
     * Queues [apply], which returns what to show once it committed, or null to leave the notice as
     * it is. [refused] runs instead when the library is closing and takes no more changes.
     */
    private fun edit(refused: () -> Unit = {}, apply: suspend (LibraryDatabase) -> Outcome?) {
        synchronized(admission) { unshownEdits++ }
        queue(Edit(alone = false, apply, refused))
    }

    /** Queues an [edit] that is accepted already. Only a library that is closing refuses one, and it shows nothing more. */
    private fun queue(edit: Edit) {
        if (edits.trySend(edit).isFailure) {
            edit.refused()
            finish(edit)
        }
    }

    /**
     * Queues [apply] as [edit] does, to run while no action does, and keeps actions from starting
     * until its outcome is shown. While an action runs, shows [refusal] instead.
     */
    private fun editAlone(refusal: String, apply: suspend (LibraryDatabase) -> Outcome?) {
        val accepted = synchronized(admission) {
            (mutableState.value.activity == null).also { idle ->
                if (idle) {
                    unshownEdits++
                    if (admitted++ == 0) mutableState.update { it.copy(savingEditionChange = true) }
                }
            }
        }
        if (!accepted) return show(refusal)
        queue(Edit(alone = true, apply))
    }

    /** Ends an accepted [edit] once it is shown or could not be queued. */
    private fun finish(edit: Edit) {
        synchronized(admission) {
            unshownEdits--
            if (edit.alone && --admitted == 0) mutableState.update { it.copy(savingEditionChange = false) }
        }
    }

    private suspend fun apply(edit: Edit) {
        try {
            synchronized(admission) { claim }?.await()
            val duringAction = mutableState.value.activity != null
            val outcome = try {
                val db = database.await()
                // An edit alone waits only for the start of the library or the settling of the last action.
                if (edit.alone) serial.withLock { edit.apply(db) } else edit.apply(db)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Outcome(describe(failure))
            }
            withContext(NonCancellable) {
                publishListing(outcome, duringAction)
                checkOpenSessions(relinked = null)
            }
        } finally {
            finish(edit)
        }
    }

    private fun show(notice: String) {
        mutableState.update { it.showing(Outcome(notice), afterAction = it.activity != null) }
    }

    /** A queued change to how the library is organized, which runs [alone] when no action may run with it. */
    private class Edit(val alone: Boolean, val apply: suspend (LibraryDatabase) -> Outcome?, val refused: () -> Unit = {})

    /** What a change leaves shown: its [notice], and the edition it removed, which [undo] restores. */
    private class Outcome(val notice: String, val undo: EditionId? = null)

    /**
     * Shows [outcome] in place of the notice, with its Undo or none, or after the notice when it came
     * [afterAction], so neither is lost. An Undo shown stays with the text that offers it.
     */
    private fun LibraryState.showing(outcome: Outcome, afterAction: Boolean): LibraryState {
        val earlier = notice?.takeIf { afterAction }
        return when {
            earlier == null -> copy(notice = outcome.notice, undoableRemoval = outcome.undo)
            earlier.endsWith(outcome.notice) -> this
            else -> copy(notice = "$earlier ${outcome.notice}", undoableRemoval = outcome.undo ?: undoableRemoval)
        }
    }

    /** Opens [chapterId] as [LocalLibrary.openChapter] says, and also does nothing once the library is closing. */
    override fun openChapter(chapterId: ChapterId) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val opened = openReader(chapterId)
            if (multipleReaders && opened != null) focusing.emit(opened)
        }
    }

    override fun closeChapter() = singleReader.close()

    override fun openAdjacentChapter(from: ChapterId, forward: Boolean) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { ownerOf(from)?.adjacent(from, forward) }
    }

    private fun ownerOf(chapterId: ChapterId): ReaderOwner? = if (!multipleReaders) singleReader else synchronized(sessions) {
        owners.firstOrNull { it.attached?.chapterId == chapterId }
    }

    override fun useNewPages(chapterId: ChapterId) {
        ownerOf(chapterId)?.useNewPages(chapterId)
    }

    override fun downloadAgain(chapterId: ChapterId) {
        ownerOf(chapterId)?.downloadAgain(chapterId)
    }

    /**
     * Opens the chapter of [editionId] that [chapterKey] names, once that title is linked to a source,
     * so a chapter the person asked to read opens where the title was linked. The source's own rows
     * come first, since it can list a chapter the backup never had; the backup's follow.
     */
    internal suspend fun openImportedChapter(editionId: EditionId, chapterKey: String): Boolean =
        openImportedReader(editionId, chapterKey) != null

    // Shutdown can end chapter lookups while accepted edits still need the database to open.
    private suspend fun databaseForLookup(): LibraryDatabase? = select {
        stopLookups.onAwait { null }
        database.onAwait { it }
    }

    /** The source or import key must be resolved before there is a chapter id to reserve. */
    internal suspend fun openImportedReader(editionId: EditionId, chapterKey: String): ReaderHandle? {
        val resolving = CompletableDeferred<Unit>()
        synchronized(sessions) {
            if (shutdown != null || restoring != null) return null
            importsOpening.add(resolving)
        }
        try {
            val chapter = try {
                databaseForLookup()?.read { reader ->
                    reader.remote.remoteChapters(editionId).firstOrNull { it.key == chapterKey }?.chapterId
                        ?: reader.imports.chapters(editionId).firstOrNull { it.facts.key == chapterKey }?.chapterId
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return null
            val opened = openReader(chapter)
            return if (multipleReaders) opened else singleReader.takeIf { reader.value?.chapterId == chapter }
        } finally {
            synchronized(sessions) { importsOpening.remove(resolving) }
            resolving.complete(Unit)
        }
    }

    /** Opens [chapterId] as [openChapter] does, unless the caller is cancelled before it is open. */
    internal suspend fun openWhileWanted(chapterId: ChapterId) = openReader(chapterId)

    /** Runs [removal] while no Download again deletes pages of a title it checked is in the library, or asks for it. */
    private suspend fun <T> removingTitles(removal: suspend () -> T): T = downloads.let { if (it != null) it.removingTitles(removal) else removal() }

    private fun launchDownloadRequest(admit: () -> Boolean = { true }, action: suspend (Downloads) -> Unit) {
        val downloads = downloads ?: return
        synchronized(admission) {
            if (restoreWritesClosed || !admit()) return
            downloadScope.launch { action(downloads) }
        }
    }

    override fun useNewDownloadPages(chapterId: ChapterId) {
        launchDownloadRequest { downloads ->
            val notice = try {
                when (downloads.useNewPages(chapterId)) {
                    NewDownloadPages.Queued -> DOWNLOADING_NEW_PAGES
                    NewDownloadPages.SamePages -> DOWNLOAD_PAGES_SAME
                    NewDownloadPages.NotListed -> DOWNLOAD_NOT_LISTED
                    NewDownloadPages.Stale -> DOWNLOAD_CHANGED
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                describe(failure)
            }
            publishListing(Outcome(notice))
        }
    }

    private class Opening(val owner: ReaderOwner, val chapter: ChapterId, val leaving: ReaderSession?) {
        val finished = CompletableDeferred<Unit>()
    }

    private class Closing(val session: ReaderSession, val previous: Job?) {
        val finished = CompletableDeferred<Unit>()
        var saved = false
    }

    /** Only the controller may transfer a chapter between owners. A handle always acts on its own visit. */
    private class ReaderOwner(
        private val navigate: suspend (ReaderOwner, ChapterId, Boolean) -> ReaderHandle?,
        private val replace: (ReaderOwner, ChapterId) -> Unit,
        private val repair: (ReaderOwner, ChapterId) -> Unit,
        private val leave: (ReaderOwner) -> Unit,
        private val rescanning: () -> Job?,
        private val relinking: (ChapterId) -> Job?,
    ) : ReaderHandle {
        override suspend fun adjacent(from: ChapterId, forward: Boolean) = navigate(this, from, forward)
        override fun rescan() = rescanning()
        override fun relink(chapterId: ChapterId) = relinking(chapterId)
        override fun useNewPages(chapterId: ChapterId) = replace(this, chapterId)
        override fun downloadAgain(chapterId: ChapterId) = repair(this, chapterId)
        override fun close() = leave(this)

        // Guarded by sessions. A closing may outlive an adjacent move in the same reader.
        var attached: ReaderSession? = null
        var opening: Opening? = null
        var closing: Job? = null

        // Retain the lookup id under the listing mutex even when a stale listing must hide the rows.
        var outside: EditionId? = null
        val edition = MutableStateFlow<LibraryEdition?>(null)
        val request = MutableStateFlow<DownloadAgainState?>(null)
        val shown = MutableStateFlow<ReaderSession?>(null)
        val publishing = Any()
        override val reader = shown.asStateFlow()
        override val unlisted = edition.asStateFlow()
        override val downloadAgain = request.asStateFlow()
    }

    private fun newOwner() = ReaderOwner(::navigate, ::replacePages, ::repairDownload, ::closeReader, ::startRescan, ::startRelink)

    /** Returns the handle to focus, whether this request opened it or found an existing reader. */
    internal suspend fun openReader(chapterId: ChapterId): ReaderHandle? =
        open(chapterId, if (multipleReaders) newOwner() else singleReader)

    private fun ReaderOwner.listing(): LibraryState =
        if (multipleReaders) state.value.copy(unlisted = edition.value) else state.value

    private suspend fun navigate(owner: ReaderOwner, from: ChapterId, forward: Boolean): ReaderHandle? {
        val leaving = synchronized(sessions) { owner.attached } ?: return null
        if (leaving.chapterId != from) return null
        val next = owner.listing().adjacentChapter(from, forward) ?: return null
        return open(next.id, owner, leaving, forward)
    }

    private fun replacePages(owner: ReaderOwner, chapterId: ChapterId) {
        val leaving = synchronized(sessions) { owner.attached } ?: return
        val (shown, revision) = leaving.shownRevision ?: return
        if (shown != chapterId || owner.listing().editionOf(chapterId)?.fromSource != true) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            open(chapterId, owner, leaving, replacing = revision)
        }
    }

    private suspend fun open(
        chapterId: ChapterId,
        owner: ReaderOwner,
        leaving: ReaderSession? = null,
        forward: Boolean = true,
        replacing: ManifestRevisionId? = null,
    ): ReaderHandle? {
        val reading = reading ?: return null
        val caller = currentCoroutineContext()
        val opening = Opening(owner, chapterId, leaving)
        while (true) {
            caller.ensureActive()
            val wait = synchronized(sessions) {
                caller.ensureActive()
                if (shutdown != null || restoring != null || owner.attached !== leaving) return null
                if (multipleReaders && leaving != null && owner.opening != null) return null
                val pending = if (multipleReaders) {
                    val existing = owners.firstOrNull { it.attached?.chapterId == chapterId }
                    val openingChapter = openings.firstOrNull { it.chapter == chapterId }
                    when {
                        openingChapter != null -> openingChapter.finished
                        existing != null && existing !== owner -> return existing
                        else -> closings.firstOrNull { it.session.chapterId == chapterId }?.finished
                    }
                } else null
                if (pending == null) {
                    owner.opening = opening
                    openings.add(opening)
                }
                pending
            } ?: break
            wait.await()
        }

        try {
            val rows = owner.listing()
            val edition = if (leaving != null) {
                rows.editionOf(chapterId)
            } else {
                rows.editions.firstOrNull { title -> title.chapters.any { it.id == chapterId } }
            }
            if (leaving == null && (edition == null || sessions.isReserved(chapterId))) {
                return lookUpAndOpen(opening, reading)
            }
            val chapter = edition?.chapters?.firstOrNull { it.id == chapterId } ?: return null
            if (replacing == null && !rows.canOpen(edition, chapter)) return null
            val carried = leaving?.let { CarriedLayout(it.readingLayout, atEnd = !forward) }
            return attach(opening, chapter, reading, carried, replacing)
        } finally {
            synchronized(sessions) {
                if (owner.opening === opening) owner.opening = null
                openings.remove(opening)
            }
            opening.finished.complete(Unit)
        }
    }

    /** Called under sessions, both before publishing an outside title and at the point of attachment. */
    private fun Opening.current() = shutdown == null && owner.opening === this && owner.attached === leaving

    private suspend fun lookUpAndOpen(opening: Opening, reading: PageReading): ReaderHandle? = listing.withLock {
        val owner = opening.owner
        val chapterId = opening.chapter
        val outsideIds = outsideIds()
        val (edition, listed) = try {
            databaseForLookup()?.read { reader ->
                val editionId = reader.remote.remoteEditionOf(chapterId)
                    ?: reader.outsideImportedEdition(chapterId)
                    ?: return@read null
                val outside = reader.unlistedEdition(editionId)
                if (outside != null) return@read outside to null
                val listed = reader.listing(outsideIds)
                listed.editions.first { it.id == editionId } to listed
            } ?: return null
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            staleReaders()
            mutableState.update { it.staleListing() }
            if (synchronized(sessions) { opening.current() }) show(describe(failure))
            return null
        }
        val chapter = edition.chapters.firstOrNull { it.id == chapterId } ?: return null
        if (!state.value.canOpen(edition, chapter) || !synchronized(sessions) { opening.current() }) return null
        val previous = owner.outside
        val shown = owner.listing().unlisted
        if (listed == null) {
            owner.outside = edition.id
            owner.showOutside(edition.withAvailability().withLayoutRequest())
        } else {
            showReaders(listed)
            mutableState.update { it.showing(listed) }
        }
        var attached = false
        try {
            attach(opening, chapter, reading).also { attached = it != null }
        } finally {
            if (!attached && listed == null) {
                owner.outside = previous
                owner.showOutside(shown)
            }
        }
    }

    private fun ReaderOwner.publishDownloadAgain() {
        if (!multipleReaders) mutableState.update { it.copy(downloadAgain = request.value) }
    }

    private fun ReaderOwner.forgetDownloadAgain() {
        request.value = null
        publishDownloadAgain()
    }

    private fun ReaderOwner.beginDownloadAgain(asking: DownloadAgainState): Boolean {
        val before = request.value
        val current = reader.value
        if (before?.pending == true || (multipleReaders && current?.chapterId != asking.chapterId)) return false
        if (!request.compareAndSet(before, asking)) return false
        if (multipleReaders && synchronized(sessions) { attached !== current }) {
            request.update { if (it === asking) null else it }
            return false
        }
        publishDownloadAgain()
        return true
    }

    private fun repairDownload(owner: ReaderOwner, chapterId: ChapterId) {
        val asking = DownloadAgainState(chapterId, pending = true)
        launchDownloadRequest(admit = { owner.beginDownloadAgain(asking) }) { downloads ->
            var outcome = DOWNLOAD_NOT_ASKED
            try {
                outcome = try {
                    val request = downloads.downloadAgain(chapterId)
                    if (request.status == DownloadStatus.Waiting(DownloadWait.AccountChanged)) DOWNLOAD_AWAITS_ACCOUNT else DOWNLOADING_AGAIN
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: DownloadRequestStaleException) {
                    DOWNLOAD_NOT_IN_LIBRARY
                } catch (_: StoredPageUnreadableException) {
                    DOWNLOAD_NOT_CHECKED
                } catch (_: Exception) {
                    DOWNLOAD_NOT_ASKED
                }
            } finally {
                val result = DownloadAgainState(chapterId, pending = false, outcome)
                owner.request.update { if (it === asking) result else it }
                owner.publishDownloadAgain()
            }
            publishListing()
        }
    }

    private suspend fun attach(
        opening: Opening,
        chapter: LibraryChapter,
        reading: PageReading,
        carried: CarriedLayout? = null,
        replacing: ManifestRevisionId? = null,
    ): ReaderHandle? {
        val owner = opening.owner
        val caller = currentCoroutineContext()
        val ready = CompletableDeferred<Job?>()
        val endEarlierWork = beforeReading()
        val completed = AtomicBoolean(false)
        val session = ReaderSession(
            title = chapter.title,
            chapterId = chapter.id,
            resources = reading.resources,
            imaging = reading.imaging,
            scope = scope,
            load = {
                ready.await()?.join()
                endEarlierWork()
                val loaded = loadChapter(chapter.id, carried, replacing)
                if (retention != null && loaded.completed && !completed.get()) {
                    try {
                        database.await().write { it.offline.rereading(chapter.id, loaded.generation) }
                        completed.set(true)
                    } catch (failure: Throwable) {
                        loaded.pages.close()
                        throw failure
                    }
                }
                loaded
            },
            save = { update ->
                database.await().write { it.saveReadingPosition(update) }
                if (update.completed && completed.compareAndSet(false, true)) retention?.schedule()
            },
            mark = { id, revision, generation ->
                database.await().write { it.markRead(id, revision, generation) }
                if (completed.compareAndSet(false, true)) retention?.schedule()
            },
            recheckClaimedPlace = { database.await().read { it.claimedPlace(chapter.id) } },
            carriedLayout = carried?.layout,
        )
        var installed = false
        var closing: Closing? = null
        try {
            val previous = sessions.admit(chapter.id) {
                if (!opening.current() || !caller.isActive) return@admit null
                if (multipleReaders && owners.any { it !== owner && it.attached?.chapterId == chapter.id }) return@admit null
                closing = opening.leaving?.let { detach(owner, it) }
                owner.attached = session
                owners.add(owner)
                installed = true
                owner.closing
            }
            if (!installed) return null
            closing?.let { startClosing(it) }
            ready.complete(previous)
            if (opening.leaving != null) owner.forgetDownloadAgain()
            publishSession(owner)
            // The load waits on ready. Keep other opens of this chapter waiting for the same save.
            if (multipleReaders && replacing != null) previous?.join()
            return owner
        } finally {
            if (!installed) withContext(NonCancellable) { session.close() }
        }
    }

    private fun closeReader(owner: ReaderOwner) {
        val closing = synchronized(sessions) {
            owner.opening = null
            detach(owner, owner.attached ?: return)
        }
        startClosing(closing)
        owner.forgetDownloadAgain()
        publishSession(owner)
    }

    /** Register before publishing or dispatching so neither a reopen nor shutdown can miss the save. */
    private fun detach(owner: ReaderOwner, session: ReaderSession): Closing {
        owner.attached = null
        owners.remove(owner)
        return Closing(session, owner.closing).also {
            owner.closing = it.finished
            closings.add(it)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun startClosing(closing: Closing) {
        scope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                try {
                    closing.previous?.join()
                    closing.session.close()
                    synchronized(sessions) { closing.saved = true }
                    retention?.schedule()
                    publishListing()
                } finally {
                    synchronized(sessions) { closings.remove(closing) }
                    closing.finished.complete(Unit)
                }
            }
        }
    }

    private fun publishSession(owner: ReaderOwner) {
        // Only publications of this handle take turns. No observer runs under the admission monitor.
        synchronized(owner.publishing) {
            owner.shown.value = synchronized(sessions) { owner.attached }
            if (multipleReaders) openReaders.update { current ->
                when {
                    owner.shown.value == null -> current - owner
                    owner in current -> current
                    else -> current + owner
                }
            }
        }
    }

    private suspend fun closeReaders() {
        stopLookups.complete(Unit)
        val active = synchronized(sessions) { owners.toList() }
        active.forEach { it.close() }
        downloadJobs.cancelAndJoin()
        singleReader.forgetDownloadAgain()
        val pending = synchronized(sessions) { openings.map { it.finished } + closings.map { it.finished } + importsOpening }
        pending.joinAll()
    }

    private suspend fun checkOpenSessions(relinked: ChapterId?) {
        val active = synchronized(sessions) { owners.map { it to checkNotNull(it.attached) } }
        for ((owner, session) in active) owner.checkOpenSession(session, relinked)
    }

    private suspend fun ReaderOwner.checkOpenSession(session: ReaderSession, relinked: ChapterId?) {
        val db = try {
            database.await()
        } catch (_: Exception) {
            return
        }
        val generation = runCatching { db.read { it.readingProgress(session.chapterId).generation } }.getOrNull()
        if (synchronized(sessions) { attached !== session }) return
        if (generation != null && session.markReset(generation)) return
        val shown = session.shownRevision
        if (shown == null) {
            if (session.chapterId == relinked) session.reopen()
            return
        }
        val (chapterId, revision) = shown
        val current = try {
            db.read { it.manifestRevisions(chapterId).lastOrNull()?.id }
        } catch (_: Exception) {
            return
        }
        if (synchronized(sessions) { attached !== session }) return
        when {
            current != revision -> session.markChanged()
            chapterId == relinked -> session.reopen()
        }
    }

    /**
     * What one transaction reads before a chapter opens: its reading progress, its revisions and the
     * page the other app stopped on, or null when the reader may not offer it.
     */
    private class StoredChapter(
        val progress: ReadingProgress,
        val revisions: List<ManifestRevision>,
        val claimedPlace: ClaimedPlace?,
        /** The download of the current revision, and whether the chapter's source still lists it, or null for no source's. */
        val copy: OfflineCopy? = null,
        val listed: Boolean? = null,
        /** The layout the person chose for the chapter's edition on this device, which comes before any other. */
        val chosenLayout: ReadingLayout? = null,
    )

    /**
     * The layout a chapter opened from another one keeps, or null when the other one had none yet and
     * the chapter opens in its own saved layout, and whether it opens at its end instead of its start.
     */
    private class CarriedLayout(val layout: Pair<ReadingMode, ReadingDirection>?, val atEnd: Boolean)

    /** The layout asked for [chapterId]'s edition and not saved yet, or else the one stored for it. */
    private fun LibraryReader.chosenLayout(chapterId: ChapterId): ReadingLayout? {
        val edition = chapterEdition(chapterId) ?: return null
        // A request is forgotten only once its write committed, and this read never overlaps that write.
        layoutRequest(edition)?.let { return it.layout }
        return readingLayout(edition)
    }

    /**
     * The current revision of [chapterId], where reading starts in it, its layout, and its pages. A
     * saved place in an earlier revision carries over only to the page with the same image. A
     * chapter opened from another one starts at its start or end instead. It opens in the layout
     * chosen for its edition, or else the [carried] one, or else the one saved with its place
     * (ADR 0044). A chapter without a file is asked for at its source, which may first give it
     * pages, or others than [replacing].
     */
    private suspend fun loadChapter(chapterId: ChapterId, carried: CarriedLayout?, replacing: ManifestRevisionId?): LoadedChapter {
        val db = database.await()
        val (binding, stored) = db.read { reader ->
            val revisions = reader.manifestRevisions(chapterId)
            reader.chapterBinding(chapterId) to StoredChapter(
                reader.readingProgress(chapterId), revisions, reader.claimedPlace(chapterId),
                copy = revisions.lastOrNull()?.let { reader.offline.copyOf(chapterId, it.id) },
                listed = reader.remote.isListed(chapterId),
                chosenLayout = reader.chosenLayout(chapterId),
            )
        }
        if (binding != null) {
            return loadChapter(chapterId, carried, stored, ChapterOrigin.Files) {
                documents.openPages(binding.accessReference, binding.grantReference, binding.kind == ChapterKind.Folder, indexer)
            }
        }
        // New pages come from the source, and the download of the earlier ones stays as it is.
        if (replacing == null) loadDownloaded(chapterId, carried, stored)?.let { return it }
        if (stored.listed != null && (!stored.listed || remoteChapters == null)) {
            throw DownloadUnavailableException(listed = stored.listed)
        }
        val remote = remoteChapters ?: throw ChapterUnavailableException("The chapter has no file.")
        val pages = remote.open(chapterId, replacing)
        val loaded = try {
            // Read again, since opening it may have stored its pages, and may have made the claim offerable.
            val reopened = db.read { reader ->
                StoredChapter(
                    reader.readingProgress(chapterId), reader.manifestRevisions(chapterId), reader.claimedPlace(chapterId),
                    chosenLayout = reader.chosenLayout(chapterId),
                )
            }
            loadChapter(chapterId, carried, reopened, ChapterOrigin.Source) { pages }
        } catch (failure: Throwable) {
            pages.close()
            throw failure
        }
        if (loaded.revision.id != stored.revisions.lastOrNull()?.id) scope.launch { publishListing() }
        return loaded
    }

    /**
     * [chapterId] read from its download of the current revision, or null when it has none that can be read now. The
     * pages it lacks come from its source while the source lists the chapter, which is checked again before each request.
     * Without an available source, every page must be in the download when the store leases it.
     */
    private suspend fun loadDownloaded(chapterId: ChapterId, carried: CarriedLayout?, stored: StoredChapter): LoadedChapter? {
        val copy = stored.copy ?: return null
        val current = stored.revisions.last()
        val remote = remoteChapters?.takeIf { stored.listed != false }
        val pages = offline?.open(
            copy, current.pages.size, remote?.let { { it.open(chapterId, requires = setOf(ChapterRequirement.Listed)) } },
            wholeOnly = remote == null,
        ) ?: return null
        try {
            return loadChapter(chapterId, carried, stored, ChapterOrigin.Download(pages)) { pages }
        } catch (failure: Throwable) {
            pages.close()
            throw failure
        }
    }

    private suspend fun loadChapter(
        chapterId: ChapterId,
        carried: CarriedLayout?,
        stored: StoredChapter,
        origin: ChapterOrigin,
        open: suspend () -> ChapterPages,
    ): LoadedChapter {
        val progress = stored.progress
        val current = stored.revisions.lastOrNull() ?: throw ChapterUnavailableException("The library has no chapter $chapterId.")
        val saved = progress.position
        val start = if (carried == null) saved?.anchor?.let { current.carry(it, stored.revisions) } else null
        // The session checks the revision and the generation again when the person accepts.
        val claimedPlace = stored.claimedPlace?.takeIf { start == null && carried?.atEnd != true }
        val layout = stored.chosenLayout?.let { it.mode to it.direction }
            ?: carried?.layout
            ?: saved?.let { it.mode to it.direction }
            ?: (ReadingMode.Continuous to ReadingDirection.TopToBottom)
        return LoadedChapter(
            chapterId, progress.generation, current, start, open(), progress.completed,
            mode = layout.first,
            direction = layout.second,
            atEnd = carried?.atEnd == true,
            origin = origin,
            claimedPlace = claimedPlace,
        )
    }

    /** Shows what was stored from a source, with [notice] about it, and tells the open chapter. */
    internal suspend fun showStored(notice: String?): Long? {
        val version = publishListing(notice?.let(::Outcome))
        checkOpenSessions(relinked = null)
        return version
    }

    /** Held through disposal of the decoded input and mapped rows, before any waiting relist. */
    internal inner class RestoreListing {
        suspend fun invalidate() {
            listing.lock(this)
            staleReaders()
            mutableState.startRestoreLifetime { it.staleListing(updatingRestore = true) }
        }

        private var claimed: CompletableDeferred<Unit>? = null

        /** Whether the last [write] or [claim] was refused because a chapter was open, or closing, in a reader of its own. */
        var refusedForReaders = false
            private set

        /**
         * Runs [apply] while the library still shows the listing of [version] and no action runs, or
         * returns null. [probe] runs before that is decided, and [promote] decides with it.
         */
        suspend fun <T> write(version: Long, probe: suspend () -> Unit, promote: () -> Boolean, apply: suspend () -> T): T? =
            writeAdmitted(version, probe, admit = promote, apply)

        /**
         * Runs [apply] as [write] does, unless a change to the library's organization is accepted and
         * not shown yet. Until [release], no action starts, and changes asked for wait without a lock.
         */
        suspend fun <T> claim(version: Long, probe: suspend () -> Unit, promote: () -> Boolean, apply: suspend () -> T): T? =
            writeAdmitted(
                version,
                probe,
                admit = {
                    (unshownEdits == 0 && promote()).also { admitted ->
                        if (admitted) {
                            claimed = CompletableDeferred<Unit>().also { claim = it }
                            mutableState.update { it.copy(savingImport = true) }
                        }
                    }
                },
                apply,
            )

        private suspend fun <T> writeAdmitted(version: Long, probe: suspend () -> Unit, admit: () -> Boolean, apply: suspend () -> T): T? {
            listing.lock(this)
            probe()
            refusedForReaders = false
            if (multipleReaders) synchronized(sessions) {
                if (shutdown != null) return null
                if (owners.isNotEmpty() || openings.isNotEmpty() || importsOpening.isNotEmpty() || closings.isNotEmpty()) {
                    refusedForReaders = true
                    return null
                }
                restoring = this
            }
            var accepted = false
            val written = synchronized(admission) {
                val state = mutableState.value
                accepted = !restoreWritesClosed && state.loaded && state.categoriesCurrent &&
                    state.listingVersion == version && state.canStartAction && admit()
                if (accepted && claim == null) CompletableDeferred<Unit>().also { activeRestoreWrite = it } else null
            }
            if (!accepted) {
                releaseReaders()
                return null
            }
            return withContext(NonCancellable) {
                try {
                    staleReaders()
                    mutableState.startRestoreLifetime { it.staleListing(updatingRestore = true) }
                    apply()
                } finally {
                    if (written != null) {
                        synchronized(admission) { if (activeRestoreWrite === written) activeRestoreWrite = null }
                        written.complete(Unit)
                    }
                }
            }
        }

        fun release() {
            claimed?.let { ended ->
                claimed = null
                synchronized(admission) {
                    claim = null
                    mutableState.update { it.copy(savingImport = false) }
                }
                ended.complete(Unit)
            }
            releaseReaders()
            if (listing.holdsLock(this)) listing.unlock(this)
        }

        private fun releaseReaders() {
            if (multipleReaders) synchronized(sessions) {
                if (restoring === this) restoring = null
            }
        }
    }

    /**
     * Stops the running action, closes the open chapter after saving its last settled place, and
     * closes the library, as [closeInBackground] does. Cancelling the caller stops only its wait.
     */
    suspend fun close() = closeInBackground().join()

    /**
     * Starts closing the library on its own scope, the first time it is called, and returns that
     * closing. From then on no chapter opens, no action starts, and no restore write or merge is
     * accepted. Closing waits for every chapter to close, including one whose closing started just
     * before, so its last settled place is saved before the library closes, and for every change to
     * the library's organization asked for before it started, even when the database opens only
     * meanwhile. It cancels and joins reader download requests, and cancels an action admitted before
     * it. Once those changes and any restore write or merge accepted before then finish, it cancels
     * a database that is still opening and waits for that open to stop, then for the cancelled action
     * to end, and closes the file if it opened anyway.
     * Later calls return the same job, so an application can quit once it completes without
     * waiting on its interface thread or closing twice.
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun closeInBackground(): Job {
        // Not under sessions, so that the two locks are never held together.
        synchronized(admission) { restoreWritesClosed = true }
        val finished = CompletableDeferred<Unit>()
        synchronized(sessions) {
            shutdown?.let { return it }
            shutdown = finished
        }
        scope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                closeReaders()
                // The action's cleanup waits for the database, so it is joined only once the open ended.
                val action = running
                action?.cancel()
                edits.close()
                editor.join()
                synchronized(admission) { claim ?: activeRestoreWrite }?.await()
                databaseOpening.cancelAndJoin()
                action?.join()
                serial.withLock {
                    retention?.close()
                    database.cancel()
                    if (!database.isCancelled) runCatching { database.await().close() }
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause == null) finished.complete(Unit) else finished.completeExceptionally(cause)
        }
        return finished
    }

    /**
     * Runs [action] after earlier actions once the library is open, then reconciles grants and
     * reloads the library. [action] returns the notice to show, or null for none. Starting while an
     * action runs, while a restore or merge is being written, once closing began, or when the library
     * could not be opened, does nothing.
     *
     * Admitting the action and registering it as the running one are one step, so closing sees every
     * action it has to wait for. Launching under [admission] relies on [scope] dispatching the action
     * rather than running it in place. The action ends with its cleanup however it stops, even when it is
     * cancelled before it starts or while it waits for an earlier action.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun start(activity: LibraryActivity, action: suspend () -> String?) {
        startAction(activity, action)
    }

    /**
     * [start], saying which job runs, so a caller that has to report its own action's outcome can wait
     * for it. Null when nothing was admitted.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun startAction(activity: LibraryActivity, action: suspend () -> String?): Job? {
        return synchronized(admission) {
            if (restoreWritesClosed || activeRestoreWrite != null) return null
            while (true) {
                val current = mutableState.value
                if (!current.canStartAction) return null
                if (mutableState.compareAndSet(current, current.copy(activity = activity, notice = null, undoableRemoval = null))) break
            }
            scope.launch(start = CoroutineStart.ATOMIC) {
                var notice: String? = null
                try {
                    serial.withLock {
                        notice = try {
                            database.await()
                            ensureActive()
                            action()
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            describe(failure)
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        serial.withLock { settle() }
                        // What changes made meanwhile said follows the action's own outcome, with the removal its Undo restores.
                        mutableState.update { it.copy(activity = null, question = null, notice = listOfNotNull(notice, it.notice).joinToString(" ").ifEmpty { null }) }
                    }
                }
            }.also { running = it }
        }
    }

    /**
     * Imports [edition] as a whole. When chapters already in the library have other pages, the
     * person decides whether to update them, and declining leaves the library as it was. An
     * edition whose files are already in different editions is refused before anything is asked,
     * and so is one that would leave a chapter of the library among [leftOut], the references and
     * names of the folder's entries that are not imported, in another edition. The same holds for a
     * chapter of the library whose reference places it directly inside the chosen [folder] although
     * the folder no longer lists it. Files of a title that came from a backup are refused first of
     * all, naming nothing. [unreadable] chapters of the folder were skipped.
     */
    private suspend fun commit(
        edition: LocalEditionImport,
        unreadable: List<UnreadableChapterException> = emptyList(),
        leftOut: Map<String, String> = emptyMap(),
        folder: LocalDocument? = null,
    ): String {
        val db = database.await()
        val check = db.read { reader ->
            val missing = folder?.let { reader.missingFrom(it, edition, leftOut) }.orEmpty()
            // Before anything else, because every other refusal names a chapter of the folder or of the library.
            if (reader.bindsKeptTitle(edition, leftOut + missing)) return@read ImportCheck(keptSeparately = true)
            val current = edition.chapters.associate { chapter ->
                chapter.fileReference to reader.localFileBinding(chapter.fileReference)?.chapterId?.let { reader.manifestRevisions(it).last() }
            }
            ImportCheck(current, reader.splitsEditions(edition), reader.separatedFromItsEdition(edition, leftOut + missing), missing)
        }
        val current = check.current
        if (check.keptSeparately) return KEPT_SEPARATELY_FILES
        if (check.arrangedElsewhere) return describe(LibraryImportConflictException("The files belong to different editions."))
        check.separated?.let { separated ->
            val missing = check.missing[separated]
            if (folder != null && missing != null) {
                return "“$missing” from your library is no longer in “${folder.name}”. Put it back, or use Rescan and Relink to find it, then add the folder again."
            }
            val failure = unreadable.firstOrNull { it.reference == separated }
            return describe(failure ?: UnreadableChapterException(leftOut.getValue(separated), separated, cause = null))
        }
        val changed = edition.chapters.count { chapter -> current[chapter.fileReference]?.hasContentOf(chapter) == false }
        if (changed > 0 && !askToUpdate(changed)) return "Kept your library as it was."
        val result = db.write { writer ->
            writer.importEdition(
                edition,
                edition.chapters.associate { it.fileReference to current[it.fileReference]?.id },
                excluded = leftOut.keys + check.missing.keys,
            )
        }
        result.chapters.zip(edition.chapters) { outcome, chapter -> availability[outcome.chapterId] = chapter.checkedAvailability() }
        afterCommit()
        val created = result.chapters.count { it.outcome == ChapterImportOutcome.Created }
        val revised = result.chapters.count { it.outcome == ChapterImportOutcome.Revised }
        val restored = if (result.restored) db.read { reader -> reader.series().first { it.id == result.seriesId }.title } else null
        val outcome = listOfNotNull(
            "Restored “$restored” to your library.".takeIf { restored != null },
            "Added ${chapters(created)}.".takeIf { created > 0 },
            "Updated ${chapters(revised)}.".takeIf { revised > 0 },
            "${if (unreadable.size == 1) "1 file" else "${unreadable.size} files"} couldn't be read.".takeIf { unreadable.isNotEmpty() },
        )
        return if (outcome.isEmpty()) "Already in your library." else outcome.joinToString(" ")
    }

    private suspend fun askToUpdate(count: Int): Boolean = ask(
        title = "Update changed chapters?",
        message = if (count == 1) {
            "1 chapter now has different pages."
        } else {
            "$count chapters now have different pages."
        },
        confirmLabel = "Update",
        dismissLabel = "Keep current",
    )

    private suspend fun ask(title: String, message: String, confirmLabel: String, dismissLabel: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val question = LibraryQuestion(title, message, confirmLabel, dismissLabel) { answer.complete(it) }
        mutableState.update { it.copy(question = question) }
        try {
            return answer.await()
        } finally {
            mutableState.update { if (it.question === question) it.copy(question = null) else it }
        }
    }

    private suspend fun indexChapter(document: LocalDocument): LocalChapterImport {
        val index = try {
            documents.index(document, indexer)
        } catch (failure: ListingIncompleteException) {
            throw failure
        } catch (failure: ChapterContainerException) {
            throw UnreadableChapterException(document, isChapter = false, failure)
        } catch (failure: IOException) {
            throw UnreadableChapterException(document, isChapter = true, failure)
        }
        return index.toImport(document.reference, chapterNumber(document.name), translation = null)
            .copy(grantReference = document.grant, displayName = document.name, kind = if (document.isFolder) ChapterKind.Folder else ChapterKind.Archive)
    }

    /** Releases unowned grants, then shows the library as committed. */
    private suspend fun settle() {
        val db = try {
            database.await()
        } catch (_: Exception) {
            return
        }
        if (backupTrees != null) backupTrees.settle() else try {
            val held = grants.held()
            if (held.isNotEmpty()) {
                val used = db.read { reader -> reader.localFileBindings().mapNotNullTo(HashSet()) { it.grantReference } }
                (held - used).forEach { grant -> runCatching { grants.release(grant) } }
            }
        } catch (_: Exception) {
            // Without a reliable view of the bindings, keeping every grant is the safe choice.
        }
        publishListing()
        checkOpenSessions(relinked = relinked.also { relinked = null })
    }

    /**
     * Reads the library and shows it, together with the [outcome] of a change, which follows the
     * notice of an action when the change was made [duringAction] or one runs now. Reading and
     * showing hold [listing] together, so what is shown never goes back to an earlier read. When the
     * library cannot be read, imported titles are withheld.
     */
    private suspend fun publishListing(outcome: Outcome? = null, duringAction: Boolean = false): Long? {
        val db = try {
            database.await()
        } catch (_: Exception) {
            outcome?.let { shown -> mutableState.update { it.showing(shown, duringAction || it.activity != null) } }
            return null
        }
        return listing.withLock {
            val listed = try {
                val unlisted = outsideIds()
                db.read { reader -> reader.listing(unlisted) }
            } catch (_: Exception) {
                null
            }
            if (listed == null) staleReaders() else showReaders(listed)
            mutableState.update { current ->
                val updated = listed?.let { current.showing(it) } ?: current.staleListing()
                val shown = outcome?.let { updated.showing(it, duringAction || updated.activity != null) } ?: updated
                shown.copy(loaded = true)
            }
            if (listed == null) null else mutableState.value.listingVersion
        }
    }

    private fun outsideReaders() = if (multipleReaders) synchronized(sessions) { owners.toList() } else listOf(singleReader)

    private fun outsideIds() = outsideReaders().mapNotNullTo(mutableSetOf()) { it.outside }

    private fun ReaderOwner.showOutside(edition: LibraryEdition?) {
        this.edition.value = edition
        if (!multipleReaders) mutableState.update { it.copy(unlisted = edition) }
    }

    private fun showReaders(listed: Listing) {
        for (owner in outsideReaders()) {
            val listedEdition = listed.unlisted[owner.outside]?.withAvailability()
            owner.edition.update { listedEdition?.withLayoutRequest() }
        }
    }

    private fun staleReaders() {
        for (owner in outsideReaders()) {
            owner.edition.update { it?.takeIf { title -> title.importedFrom == null } }
        }
    }

    private fun LibraryState.staleListing(updatingPrivacy: Boolean = false, updatingRestore: Boolean = false) = copy(
        categoriesCurrent = false,
        updatingPrivacy = updatingPrivacy,
        updatingRestore = updatingRestore,
        listingVersion = listingVersion + 1,
        editions = editions.filter { it.importedFrom == null },
        removed = removed.filter { it.importedFrom == null },
        history = history.filterNot { it.imported },
        unlisted = unlisted?.takeIf { it.importedFrom == null },
        outside = OutsideCounts(),
    )

    private fun LibraryState.showing(listed: Listing): LibraryState = copy(
        editions = listed.editions.withAvailability().withLayoutRequests(),
        removed = listed.removed.withLayoutRequests(),
        unlisted = singleReader.edition.value?.withLayoutRequest(),
        categories = listed.categories,
        categoriesCurrent = true,
        updatingPrivacy = false,
        updatingRestore = false,
        history = listed.history,
        outside = listed.outside,
        hasLocalFiles = listed.hasLocalFiles,
        listingVersion = listingVersion + 1,
    )

    private fun publishAvailability() {
        for (owner in outsideReaders()) owner.edition.update { it?.withAvailability() }
        mutableState.update { it.copy(editions = it.editions.withAvailability(), unlisted = it.unlisted?.withAvailability()) }
    }

    /**
     * These editions with what the last check found, from one copy of [availability]. Called within
     * each update of the state, which is computed again when another update won, so a status
     * recorded before its publication is never replaced by an older one.
     */
    private fun List<LibraryEdition>.withAvailability(): List<LibraryEdition> {
        val found = HashMap(availability)
        return map { edition -> edition.copy(chapters = edition.chapters.map { if (it.revision == null) it else it.copy(availability = found[it.id] ?: Unchecked) }) }
    }

    private fun LibraryEdition.withAvailability(): LibraryEdition = listOf(this).withAvailability().single()

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun describe(failure: Exception): String = when (failure) {
        is UnreadableChapterException ->
            if (failure.isChapter) "Renkan couldn't read “${failure.name}”." else "“${failure.name}” isn't a chapter Renkan can open."
        is AccessNotKeptException -> "Renkan can't keep access to “${failure.name}”. Choose it from another location."
        is ListingIncompleteException -> "“${failure.name}” isn't fully available yet. Try again in a moment."
        is FolderTooLargeException -> "“${failure.name}” has too many files to add."
        is ImportedFilesConflictException -> KEPT_SEPARATELY_FILES
        is LibraryImportConflictException -> "Those files are already in your library in a different arrangement."
        is LibraryStaleStateException -> "The library changed while this was running. Try again."
        is CategoryNameTakenException -> "A category named “${failure.name}” already exists."
        is UnsupportedLibraryDatabaseException -> "Renkan can't open the library on this device."
        // Before files, since a source that did not answer fails as an IOException too.
        is SourceFailure -> failure.sourceProblem().explanation()
        is LocationTimeout -> failure.notice
        is IOException -> "Renkan couldn't read the files."
        else -> "Something went wrong. Try again."
    }

    /** The document [name] at [reference] could not be read as a chapter. [isChapter] is false when it is not a chapter Renkan can open. */
    private class UnreadableChapterException(val name: String, val reference: String, val isChapter: Boolean = true, cause: Exception?) :
        Exception(name, cause) {
        constructor(document: LocalDocument, isChapter: Boolean, cause: Exception) : this(document.name, document.reference, isChapter, cause)
    }

    /**
     * What [commit] read before deciding: the [current] revision of each chapter's bound file, whether
     * the files are [arrangedElsewhere], the reference whose chapter would be [separated] from its
     * edition, the references and names of the chapters [missing] from the chosen folder, and whether
     * one of the files is [keptSeparately] by a title that came from a backup.
     */
    private class ImportCheck(
        val current: Map<String, ManifestRevision?> = emptyMap(),
        val arrangedElsewhere: Boolean = false,
        val separated: String? = null,
        val missing: Map<String, String> = emptyMap(),
        val keptSeparately: Boolean = false,
    )

    private class BoundChapter(val id: ChapterId, val binding: LocalFileBinding, val current: ManifestRevision) {
        fun title() = chapterTitle(binding, number = null)
    }

    /**
     * Whether [edition]'s container and chapter files are bound to more than one edition, or a
     * container reference is bound to a chapter or a chapter reference to an edition.
     */
    private fun LibraryReader.splitsEditions(edition: LocalEditionImport): Boolean {
        val container = edition.containerReference?.let(::localFileBinding)
        val chapterBindings = edition.chapters.mapNotNull { localFileBinding(it.fileReference) }
        if ((container != null && container.editionId == null) || chapterBindings.any { it.chapterId == null }) return true
        if (chapterBindings.isEmpty()) return false
        return boundEditions(edition).size > 1
    }

    /**
     * The first reference of [leftOut] that is a chapter of the library in another edition than the
     * one [edition] is imported into, which is a new edition when none of its files is bound yet.
     * Leaving such a chapter out would separate it from the rest of its folder.
     */
    private fun LibraryReader.separatedFromItsEdition(edition: LocalEditionImport, leftOut: Map<String, String>): String? {
        val bound = leftOut.keys.mapNotNull { reference -> localFileBinding(reference)?.chapterId?.let { reference to it } }
        if (bound.isEmpty()) return null
        val editionOfChapter = editionOfChapter()
        val target = boundEditions(edition, editionOfChapter)
        return bound.firstOrNull { (_, chapterId) -> target != setOfNotNull(editionOfChapter[chapterId]) }?.first
    }

    /**
     * The references and names of the chapters of the library that their references place directly
     * inside [folder], which is imported as [edition], although they are neither imported nor among
     * [leftOut]. The platform tells this from the references alone, so no file is read here.
     */
    private fun LibraryReader.missingFrom(folder: LocalDocument, edition: LocalEditionImport, leftOut: Map<String, String>): Map<String, String> {
        val listed = leftOut.keys + edition.chapters.map { it.fileReference }
        return localFileBindings()
            .filter { it.chapterId != null && it.accessReference !in listed }
            .mapNotNull { binding -> documents.nameInFolder(folder, binding.accessReference)?.let { binding.accessReference to it } }
            .toMap()
    }

    /**
     * Whether [edition]'s container or chapter files, or one of the [others] a folder leaves out or
     * no longer lists, is bound to a title that came from a backup. Such files are linked one chapter
     * at a time, so a folder or file that would bind or change them is refused.
     */
    private fun LibraryReader.bindsKeptTitle(edition: LocalEditionImport, others: Map<String, String>): Boolean {
        val references = listOfNotNull(edition.containerReference) + edition.chapters.map { it.fileReference } + others.keys
        val bindings = references.mapNotNull(::localFileBinding)
        if (bindings.isEmpty()) return false
        val editionOfChapter = editionOfChapter()
        return bindings.any { binding ->
            val target = binding.editionId ?: binding.chapterId?.let(editionOfChapter::get)
            target != null && imports.title(target) != null
        }
    }

    /** The editions that [edition]'s container and chapter files are bound to. */
    private fun LibraryReader.boundEditions(
        edition: LocalEditionImport,
        editionOfChapter: Map<ChapterId, EditionId> = editionOfChapter(),
    ): Set<EditionId> {
        val editions = edition.chapters.mapNotNullTo(HashSet()) { chapter ->
            localFileBinding(chapter.fileReference)?.chapterId?.let(editionOfChapter::get)
        }
        edition.containerReference?.let(::localFileBinding)?.editionId?.let(editions::add)
        return editions
    }

    private fun LibraryReader.editionOfChapter(): Map<ChapterId, EditionId> = buildMap {
        series().flatMap { editions(it.id) }.forEach { record -> chapters(record.id).forEach { put(it.id, record.id) } }
    }

    private fun LibraryReader.boundChapter(chapterId: ChapterId): BoundChapter? =
        chapterBinding(chapterId)?.let { binding ->
            manifestRevisions(chapterId).lastOrNull()?.let { current -> BoundChapter(chapterId, binding, current) }
        }

    /**
     * The bound chapters of every edition that is not removed, whether it is in the library or kept
     * outside it, so a chapter linked to a file is checked wherever it is read.
     */
    private fun LibraryReader.boundChapters(): List<BoundChapter> =
        series().flatMap { editions(it.id) }.filter { it.removedAt == null }
            .flatMap { chapters(it.id) }.mapNotNull { boundChapter(it.id) }

    /** The library as [LibraryState] shows it, before chapters are checked. */
    private class Listing(
        val editions: List<LibraryEdition>,
        val removed: List<LibraryEdition>,
        val unlisted: Map<EditionId, LibraryEdition>,
        val categories: List<LibraryCategory>,
        val history: List<LibraryHistoryEntry>,
        val outside: OutsideCounts,
        val hasLocalFiles: Boolean,
    )

    /** Read outside editions only for readers that need their chapter lists. */
    private fun LibraryReader.listing(unlisted: Set<EditionId>): Listing {
        val followed = mutableMapOf<ImportCollectionId, SourceInstanceId?>()
        val added = display.members().map { libraryEdition(it, followed) }
        return Listing(
            editions = added.filter { it.removedAt == null },
            removed = added.filter { it.removedAt != null }.sortedByDescending { it.removedAt },
            unlisted = unlisted.mapNotNull { unlistedEdition(it, followed) }.associateBy { it.id },
            categories = categories().map { LibraryCategory(it.id, it.name, it.hidden) },
            outside = display.outsideCounts(),
            hasLocalFiles = hasFileBindings(),
            history = recentHistory().map { entry ->
                // A chapter from a backup keeps its imported name, as the library lists it, after a file is linked.
                val title = entry.name?.takeIf { entry.imported && it.isNotBlank() }
                    ?: entry.fileName?.withoutArchiveExtension()
                    ?: entry.name?.takeUnless { it.isBlank() }
                    ?: chapterTitle(null, entry.number)
                LibraryHistoryEntry(
                    entry.chapterId, entry.editionId,
                    if (entry.disconnected && !entry.translation.isNullOrBlank()) "$title · ${entry.translation}" else title,
                    entry.title, entry.editionName, entry.readAt, entry.hidden, entry.fromBackup, entry.disconnected,
                    entry.imported, entry.downloaded, entry.unlisted,
                )
            },
        )
    }

    private fun ListedChapter.disconnected() = LibraryChapter(
        id, name?.takeIf { it.isNotBlank() } ?: chapterTitle(null, number), pageCount = 0, failedPages = 0,
        availability = ChapterAvailability.Disconnected, bookmarked = bookmark, generation = generation, revision = null,
        translation = translation, number = number, claim = claim, importedDate = readAt, imported = imported, group = group,
        unlisted = group == ChapterGroup.NoLongerListed,
    )

    /**
     * The chapter as the library shows it, with the pages of the file linked to it, or disconnected
     * when none is. [reader] reads what the library holds for it now.
     */
    private fun ListedChapter.listed(reader: LibraryReader): LibraryChapter {
        // A chapter the source lists opens through the source, so it is only without pages for now.
        val current = reader.manifestRevisions(id).lastOrNull()
            ?: return disconnected().let { if (group == ChapterGroup.Listed) it.copy(availability = Unresolved) else it }
        val progress = reader.readingProgress(id)
        return disconnected().copy(
            pageCount = current.pages.size,
            failedPages = current.pages.count { it.failure != null },
            availability = availability[id] ?: Unchecked,
            read = progress.completed,
            started = progress.position != null,
            revision = current.id,
            download = reader.downloadOf(id, current.id),
            downloadPagesChanged = reader.downloadPagesChanged(id),
        )
    }

    /** How much of [revision] of [chapterId] a download on this device has, or null when none does. */
    private fun LibraryReader.downloadOf(chapterId: ChapterId, revision: ManifestRevisionId): ChapterDownload? =
        when (offline.copyOf(chapterId, revision)?.state) {
            OfflineCopyState.Complete -> ChapterDownload.Complete
            OfflineCopyState.Partial -> ChapterDownload.Partial
            OfflineCopyState.Releasing, null -> null
        }

    private fun LibraryReader.downloadPagesChanged(chapterId: ChapterId): Boolean =
        downloads.requestFor(chapterId)?.status == DownloadStatus.Failed(DownloadFailure.PagesChanged)

    /**
     * The edition [editionId] as the library shows it while it is not listed there: one from a source
     * that was never added or is removed, or one from a backup that shows outside the library. A title
     * from a backup keeps its imported origin, so it reads with its own chapter names and order.
     */
    private fun LibraryReader.unlistedEdition(
        editionId: EditionId,
        followed: MutableMap<ImportCollectionId, SourceInstanceId?> = mutableMapOf(),
    ): LibraryEdition? {
        val member = display.member(editionId) ?: return null
        if (member.edition.added && member.edition.removedAt == null) return null
        return libraryEdition(member, followed)
    }

    /**
     * The chapters read most recently, then those outside hidden categories that this leaves out, so
     * [LibraryState.historyFor] has as many as it shows either way, in the order they were read.
     */
    private fun LibraryReader.recentHistory(): List<ListedHistory> {
        val all = display.history(LibraryState.HISTORY_LENGTH, includeHidden = true)
        val listed = all.mapTo(HashSet()) { it.chapterId }
        return all + display.history(LibraryState.HISTORY_LENGTH, includeHidden = false).filterNot { it.chapterId in listed }
    }

    /**
     * The edition as the library shows it. Its chapters are in the one order the library lists and
     * reads them in: by title, counting numbers by value so 1, 1.5, 2 and 10 follow each other,
     * then by translation, then in the order they were added. Chapters from a source are in the
     * source's order instead. Chapters are never merged, so each translation of a chapter keeps its
     * own entry.
     */
    private fun LibraryReader.libraryEdition(
        member: Member,
        followed: MutableMap<ImportCollectionId, SourceInstanceId?>,
    ): LibraryEdition {
        val edition = member.edition
        val source = remote.remoteEdition(edition.id)?.let { remote.source(it.sourceId) }
        val importedSource = member.collection?.let { collection ->
            if (collection !in followed) followed[collection] = imports.followedSource(edition.id)
            followed[collection]
        }
        return LibraryEdition(
            id = edition.id,
            seriesTitle = member.title,
            importedFrom = member.origin,
            editionName = edition.name,
            chapters = if (member.origin != null) {
                // A title linked to a source lists its chapters in three groups; one that is not keeps the backup's order.
                val listed = if (source == null) display.chapters(edition.id) else display.linkedChapters(edition.id)
                listed.map { it.listed(this) }
            } else titledChapters(edition.id).map { (chapter, title, listed) ->
                val current = manifestRevisions(chapter.id).lastOrNull()
                val pages = current?.pages.orEmpty()
                val progress = readingProgress(chapter.id)
                LibraryChapter(
                    id = chapter.id,
                    title = title,
                    pageCount = pages.size,
                    failedPages = pages.count { it.failure != null },
                    availability = if (current == null) Unresolved else Unchecked,
                    read = progress.completed,
                    bookmarked = isBookmarked(chapter.id),
                    started = progress.position != null,
                    generation = progress.generation,
                    revision = current?.id,
                    translation = chapter.translation.takeIf { source != null },
                    listedBySource = listed == true,
                    download = current?.let { downloadOf(chapter.id, it.id) },
                    downloadPagesChanged = downloadPagesChanged(chapter.id),
                    unlisted = listed == false,
                    hasFile = chapterBinding(chapter.id) != null,
                )
            },
            favorite = edition.favorite,
            categories = categoriesOf(edition.id).toSet(),
            removedAt = edition.removedAt,
            sourceName = source?.displayName,
            sourceId = source?.id,
            importedSource = importedSource,
            hasFile = member.hasFile,
            readingLayout = readingLayout(edition.id),
        )
    }

    private data class TitledChapter(val chapter: ChapterRecord, val title: String, val listed: Boolean?)

    /** The chapters of [editionId] with their titles, in the order the library lists them. */
    private fun LibraryReader.titledChapters(editionId: EditionId): List<TitledChapter> {
        val chapters = chapters(editionId)
        if (remote.remoteEdition(editionId) != null) {
            val records = chapters.associateBy { it.id }
            return remote.remoteChapters(editionId).map { entry ->
                val record = records.getValue(entry.chapterId)
                TitledChapter(record, entry.name ?: chapterTitle(binding = null, record.number), entry.listed)
            }
        }
        return chapters.map { TitledChapter(it, chapterTitle(chapterBinding(it.id), it.number), listed = null) }.sortedWith(
            compareBy<TitledChapter, String>(NaturalPageOrder) { it.title }.thenBy(nullsFirst(NaturalPageOrder)) { it.chapter.translation },
        )
    }

    private companion object {
        const val DOWNLOADING_AGAIN = "The damaged pages are queued to download again."
        const val DOWNLOAD_AWAITS_ACCOUNT = "The source now uses a different account. This download waits for you to confirm it, which Renkan can't do yet."
        const val DOWNLOAD_NOT_IN_LIBRARY = "Add the title to your library to download it again."
        const val DOWNLOAD_NOT_CHECKED = "This device couldn't read the download to find its damaged pages. Nothing was deleted. Try again."
        const val DOWNLOAD_NOT_ASKED = "The download couldn't be asked for. Try again."
        const val DOWNLOADING_NEW_PAGES = "The chapter's new pages will be downloaded."
        const val DOWNLOAD_NOT_LISTED = "Its source no longer lists the chapter, so its new pages can't be downloaded."
        const val DOWNLOAD_CHANGED = "The download changed meanwhile, so nothing was changed. Try again from the chapter."
        const val DOWNLOAD_PAGES_SAME = "The source lists the same pages, so nothing changed."
        const val NAME_NEEDED = "Enter a name for the category."

        /** Shown when files of a title from a backup would be bound or changed, naming nothing of it. */
        const val KEPT_SEPARATELY_FILES = "Those files are kept separately in your library, so they weren't added."

        /** Shown once a chapter of a title from a backup has the pages of its file, naming neither. */
        const val LINKED_FILE = "Linked 1 chapter."

        /** Shown when a link's listing, revealed category or agreement no longer stood, naming nothing. */
        const val LINK_CHANGED = "The library changed, so the chapter wasn't linked. Try again."

        /** Shown when the chapter or the chosen file cannot be linked, naming nothing. */
        const val LINK_REFUSED = "This chapter can't be linked."

        /** Shown once a link was written and read back. The name is the one the backup gave the title. */
        const val SOURCE_LINKED = "Linked to its source."

        const val SOURCE_LINK_CHANGED = "The library changed, so the title wasn't linked. Try again."

        const val SOURCE_LINK_REFUSED = "The title can't be linked to this source."

        /** Shown when the link was written but could not be read back. Nothing is tried again. */
        const val SOURCE_LINK_UNCONFIRMED = "Renkan couldn't confirm whether the title was linked. Check the library before linking again."

        /** Shown once a chapter from a backup was started over, naming nothing of it or its title. */
        const val IMPORTED_MARKED_UNREAD = "Marked the chapter unread."

        /** Shown when a chapter from a backup is no longer as it was shown, naming nothing of it. */
        const val IMPORTED_MARK_CHANGED = "The chapter changed since the library showed it, so it wasn't marked. Try again."

        fun LibraryEdition.label(): String = editionName?.let { "$seriesTitle ($it)" } ?: seriesTitle

        val chapterNumber = Regex("""(?i)\bch(?:apter)?\.?\s*(\d+(?:\.\d+)?)""")

        fun chapterNumber(name: String): String? = chapterNumber.find(name)?.groupValues?.get(1)

        fun chapterTitle(binding: LocalFileBinding?, number: String?): String =
            binding?.displayName?.withoutArchiveExtension() ?: number?.let { "Chapter $it" } ?: "Chapter"

        fun chapters(count: Int) = if (count == 1) "1 chapter" else "$count chapters"

        /**
         * The references and names of the entries of this listing that are not [imported], links and
         * special files included, so a chapter of the library at one of them is not separated unseen.
         */
        fun FolderChildren.leftOut(imported: Set<String>): Map<String, String> =
            documents.filterNot { it.reference in imported }.associate { it.reference to it.name } +
                skipped.associate { it.reference to it.name }

        fun String.withoutArchiveExtension(): String =
            if (endsWith(".cbz", ignoreCase = true) || endsWith(".zip", ignoreCase = true)) dropLast(4) else this

        fun LocalDocument.isArchive() = !isFolder && (name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".zip", ignoreCase = true))

        fun LocalDocument.isPage() = !isFolder && EntryNames.role(name) == EntryRole.Page

        /** The same pages as [chapter], each with a digest, so the content is known to be unchanged. */
        fun ManifestRevision.isProvenBy(chapter: LocalChapterImport): Boolean =
            hasContentOf(chapter) && pages.all { it.contentSha256 != null }

        /**
         * How a chapter stands once these pages are its current ones: ready when every page has a
         * digest, so the next check can tell whether the content changed, and otherwise not fully checked.
         */
        fun LocalChapterImport.checkedAvailability(): ChapterAvailability = if (pages.all { it.contentSha256 != null }) Ready else Unverified
    }
}

internal fun LibraryState.agreesToListing(version: Long): Boolean =
    loaded && categoriesCurrent && !updatingPrivacy && !updatingRestore && listingVersion == version

/** One reader visit across chapter changes. An occupied neighbour returns its own handle for focus. */
internal interface ReaderHandle {
    val reader: StateFlow<ChapterReader?>
    val unlisted: StateFlow<LibraryEdition?>
    val downloadAgain: StateFlow<DownloadAgainState?>
    suspend fun adjacent(from: ChapterId, forward: Boolean): ReaderHandle?

    /** Checks the library's files as [LibraryController.rescan] does, returning the action once the library admits it, or null. */
    fun rescan(): Job?

    /** Relinks [chapterId] as [LibraryController.relink] does, returning the action once the library admits it, or null. */
    fun relink(chapterId: ChapterId): Job?
    fun useNewPages(chapterId: ChapterId)
    fun downloadAgain(chapterId: ChapterId)
    fun close()
}
