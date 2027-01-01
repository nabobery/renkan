package app.renkan.library.offline

import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ContainerProblem
import app.renkan.library.index.PageReadException
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageReference
import app.renkan.source.AccountChangedException
import app.renkan.source.ChapterNotListedException
import app.renkan.source.DownloadOpening
import app.renkan.source.DownloadSource
import app.renkan.source.SourceFailure
import app.renkan.source.SourcePreemptedException
import app.renkan.source.SourceProblem
import app.renkan.source.sourceProblem
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.delay

/** What the last try of a page that failed every try found. */
sealed interface ChapterDownloadFault {
    /** The source's response was not the page: cut short, damaged, a web page, or not what it said it was. */
    data class Damaged(val failure: PageFailure) : ChapterDownloadFault

    /** The source did not answer with the page. */
    data class Source(val problem: SourceProblem) : ChapterDownloadFault
}

/** How a download of a chapter ended. Pages kept before it ended stay kept, except when [Released]. */
sealed interface ChapterDownloadResult {
    /** Every page of the chapter's revision is kept. */
    data object Complete : ChapterDownloadResult

    /**
     * The source can't be asked until [reason] changes. Spends no attempt. A download never tells
     * [DownloadWait.SourceTurnedOff] from [DownloadWait.SourceUnavailable], which the source's row does.
     */
    data class Waiting(val reason: DownloadWait) : ChapterDownloadResult

    /** The person, or a trial, needed the source's process. Spends no attempt. */
    data object Preempted : ChapterDownloadResult

    /** The source sent other pages than the chapter has: other bytes, or another number of pages. The copy stays as it is. */
    data object Changed : ChapterDownloadResult

    /** The library has other pages for the chapter now, so this download of the ones before ended. */
    data object Superseded : ChapterDownloadResult

    /** The source no longer lists the chapter, so it was asked for nothing more of it. */
    data object NotListed : ChapterDownloadResult

    /** The download is being deleted. */
    data object Released : ChapterDownloadResult

    /** The device has no room for the next page and the margin the library needs. */
    data object StorageFull : ChapterDownloadResult

    /** The device refused the page's file, or gave back other bytes than were written. */
    data object StorageUnavailable : ChapterDownloadResult

    /** A page, or the chapter's listing, failed on every try, or a page is too large in bytes or in its image's dimensions. Spends an attempt. */
    data class Failed(val fault: ChapterDownloadFault) : ChapterDownloadResult
}

/** How often a page is tried, and how long to wait after each failed try but the last. */
data class PageTries(val tries: Int = 3, val waits: List<Duration> = listOf(2.seconds, 4.seconds)) {
    init {
        require(tries >= 1 && waits.size >= tries - 1 && waits.none { it.isNegative() })
    }
}

/**
 * Downloads chapters from their sources into [store], one page at a time, through [source]'s openings for downloads.
 * A page is kept only through its opening, in the library write that checks the opening's permission and account.
 * [wait] waits between the tries of a page, and [clock] dates a new copy.
 */
class ChapterDownloader(
    private val source: DownloadSource,
    private val store: OfflineStore,
    private val library: LibraryDatabase,
    private val tries: PageTries = PageTries(),
    private val wait: suspend (Duration) -> Unit = { delay(it) },
    private val clock: () -> Instant = Clock.System::now,
) {
    /**
     * Keeps the pages of [chapterId]'s current revision that its copy lacks, in page order, and says how that ended.
     * [admit] gets the opening once the chapter is open, before anything is kept or read, and what it throws other than
     * the failures of a download ends the download with that. Cancelling it keeps the pages kept so far.
     */
    suspend fun download(chapterId: ChapterId, admit: suspend (DownloadOpening) -> Unit = {}): ChapterDownloadResult {
        var revision: ManifestRevisionId? = null
        return try {
            trying { source.openForDownload(chapterId) }.use { opening ->
                revision = opening.revision
                admit(opening)
                keepMissing(chapterId, opening).also { if (it == ChapterDownloadResult.Complete) store.onCompleted() }
            }
        } catch (failure: Throwable) {
            outcomeOf(failure, chapterId, revision)
        }
    }

    private suspend fun keepMissing(chapterId: ChapterId, opening: DownloadOpening): ChapterDownloadResult {
        val copy = library.write { it.offline.begin(chapterId, opening.revision, clock()) }
        store.lease(copy.id).use { lease ->
            var state = copy.state
            var missing = missing(chapterId, copy.id, opening.revision)
            while (missing.isNotEmpty()) {
                for (page in missing) state = trying { keep(lease, opening, page) }
                if (state == OfflineCopyState.Complete) break
                // A repair forgot pages kept before, while this download ran, so they are kept again.
                missing = missing(chapterId, copy.id, opening.revision)
            }
            check(state == OfflineCopyState.Complete || missing.isEmpty()) { "The copy lacks pages after every page was kept." }
            return ChapterDownloadResult.Complete
        }
    }

    /** The pages of [revision] of [chapterId] that [copy] has no row for, in page order. */
    private suspend fun missing(chapterId: ChapterId, copy: OfflineCopyId, revision: ManifestRevisionId): List<PageReference> = library.read { reader ->
        val kept = reader.offline.copy(copy)?.pages.orEmpty().mapTo(HashSet()) { it.pageId }
        val pages = reader.manifestRevisions(chapterId).firstOrNull { it.id == revision }?.pages
            ?: throw OfflineCopyStaleException("The chapter has other pages now.")
        pages.filter { it.id !in kept }
    }

    private suspend fun keep(lease: OfflineLease, opening: DownloadOpening, page: PageReference): OfflineCopyState =
        store.sink(lease, page.id).use { sink ->
            opening.read(page, sink)
            store.keep(lease, sink) { copy, kept, byteCount, at -> opening.keep(copy, kept, byteCount, at) }
        }

    /** Runs [block] until it succeeds, fails other than by a fault of the page or its source, or used every try. */
    private suspend fun <T> trying(block: suspend () -> T): T {
        var tried = 0
        while (true) {
            try {
                return block()
            } catch (failure: Exception) {
                tried++
                if (!failure.isFault() || tried == tries.tries) throw failure
            }
            wait(tries.waits[tried - 1])
        }
    }

    private fun Exception.isFault(): Boolean =
        (this is PageReadException && failure != PageFailure.ImageTooLarge) || (this is IOException && (this !is SourceFailure || waitsFor() == null && problem != SourceProblem.TooLarge))

    private suspend fun outcomeOf(failure: Throwable, chapterId: ChapterId, revision: ManifestRevisionId?): ChapterDownloadResult = when (failure) {
        is CancellationException -> throw failure
        is SourcePreemptedException -> ChapterDownloadResult.Preempted
        is AccountChangedException -> ChapterDownloadResult.Waiting(DownloadWait.AccountChanged)
        is ChapterChangedException -> ChapterDownloadResult.Changed
        is OfflineCopyStaleException -> staleOutcome(failure, chapterId, revision)
        is OfflineStorageException -> when (failure.failure) {
            OfflineStorageFailure.Full -> ChapterDownloadResult.StorageFull
            OfflineStorageFailure.Unavailable -> ChapterDownloadResult.StorageUnavailable
        }
        is ChapterNotListedException -> ChapterDownloadResult.NotListed
        is SourceFailure -> sourceOutcome(failure, chapterId, revision)
        is ChapterContainerException -> if (failure.problem == ContainerProblem.EntryTooLarge || failure.problem == ContainerProblem.TotalTooLarge) ChapterDownloadResult.Failed(ChapterDownloadFault.Source(SourceProblem.TooLarge)) else throw failure
        is PageReadException -> ChapterDownloadResult.Failed(ChapterDownloadFault.Damaged(failure.failure))
        is IOException -> ChapterDownloadResult.Failed(ChapterDownloadFault.Source(failure.sourceProblem()))
        else -> throw failure
    }

    /** The library refuses to store what an opening read once the chapter has other pages, which the source sees as unavailable. */
    private suspend fun sourceOutcome(failure: SourceFailure, chapterId: ChapterId, revision: ManifestRevisionId?): ChapterDownloadResult {
        if (failure.problem == SourceProblem.Unavailable && revision != null && library.read { it.manifestRevisions(chapterId).lastOrNull()?.id } != revision) {
            return ChapterDownloadResult.Superseded
        }
        return failure.waitsFor()?.let(ChapterDownloadResult::Waiting) ?: ChapterDownloadResult.Failed(ChapterDownloadFault.Source(failure.problem))
    }

    /** Tells from the rows whether the chapter got other pages or its download is being deleted. */
    private suspend fun staleOutcome(failure: OfflineCopyStaleException, chapterId: ChapterId, revision: ManifestRevisionId?): ChapterDownloadResult {
        val (current, copy) = library.read { reader ->
            reader.manifestRevisions(chapterId).lastOrNull()?.id to revision?.let { reader.offline.copyOf(chapterId, it) }
        }
        return when {
            revision == null -> throw failure
            current != revision -> ChapterDownloadResult.Superseded
            copy == null || copy.state == OfflineCopyState.Releasing -> ChapterDownloadResult.Released
            else -> throw failure
        }
    }

    private fun SourceFailure.waitsFor(): DownloadWait? = when (sourceProblem()) {
        SourceProblem.SignInNeeded -> DownloadWait.SignInNeeded
        SourceProblem.OriginNotApproved -> DownloadWait.SiteNotApproved
        SourceProblem.Unavailable, SourceProblem.PermissionDenied, SourceProblem.HostUnsupported -> DownloadWait.SourceUnavailable
        SourceProblem.RuntimeUnsupported -> DownloadWait.RuntimeUnsupported
        SourceProblem.KeyStoreLocked, SourceProblem.KeyStoreDenied, SourceProblem.KeyStoreUnavailable, SourceProblem.KeyStoreUnreadable -> DownloadWait.SourceUnavailable
        else -> null
    }
}
