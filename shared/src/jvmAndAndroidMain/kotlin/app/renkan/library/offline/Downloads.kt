package app.renkan.library.offline

import app.renkan.library.ChapterRequirement
import app.renkan.library.RemoteChapters
import app.renkan.library.titleInLibrary
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadRequestStaleException
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.source.ChapterNotListedException
import app.renkan.source.TitleNotInLibraryException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What the person asks of a chapter's download from the library or the reader. Each only asks the queue for a download,
 * through the requests it keeps, and never downloads anything itself. See ADR 0032.
 */
class Downloads(
    private val database: suspend () -> LibraryDatabase,
    private val store: suspend () -> OfflineStore?,
    private val remote: RemoteChapters?,
    private val onRequested: suspend () -> Unit = {},
    private val clock: () -> Instant = Clock.System::now,
) {
    /** Held while a title leaves the library, and by [downloadAgain] from its last check of the title until it asked for it. */
    private val membership = Mutex()

    /** Runs [removal], which may take titles out of the library, while no [downloadAgain] is deleting pages or asking for them. */
    suspend fun <T> removingTitles(removal: suspend () -> T): T = membership.withLock { removal() }

    /**
     * Forgets the pages of [chapterId]'s download of its current pages whose files no longer hold what was kept, and asks
     * for the chapter again as the person, so only those are downloaded again. A request that failed is retried and one
     * the person paused is resumed. Any other request stays as it is, so one that waits for the person to confirm another
     * account keeps waiting. Returns the request.
     *
     * @throws DownloadRequestStaleException when the chapter's edition is not in the library. Nothing is forgotten then,
     *   also when the title is removed while the pages are read back.
     */
    suspend fun downloadAgain(chapterId: ChapterId): DownloadRequest {
        val db = database()
        // The queue takes only chapters of editions in the library, so a request it would refuse drops no pages first.
        suspend fun requireInLibrary() {
            if (!db.read { it.titleInLibrary(chapterId) }) throw DownloadRequestStaleException("The chapter's title is not in the library.")
        }
        requireInLibrary()
        val copy = db.read { reader -> reader.manifestRevisions(chapterId).lastOrNull()?.let { reader.offline.copyOf(chapterId, it.id) } }
        var held = false
        // From the last check of the title until the request is written, the title stays in the library.
        suspend fun holdTitle() {
            if (!held) {
                membership.lock()
                held = true
                requireInLibrary()
            }
        }
        val (request, changed) = try {
            if (copy != null && copy.state != OfflineCopyState.Releasing) {
                try {
                    store()?.dropDamaged(copy.id, beforeDeleting = { holdTitle() })
                } catch (_: OfflineCopyStaleException) {
                    // The download is being deleted, so the chapter is downloaded again from its first page.
                }
            }
            holdTitle()
            enqueueAgain(db, chapterId)
        } finally {
            if (held) membership.unlock()
        }
        if (changed) notifyQueue()
        return request
    }

    private suspend fun enqueueAgain(db: LibraryDatabase, chapterId: ChapterId): Pair<DownloadRequest, Boolean> =
        db.write { writer ->
            val previous = writer.downloads.requestFor(chapterId)
            val request = writer.downloads.enqueue(listOf(chapterId), DownloadOrigin.Person, clock()).single()
            when (request.status) {
                is DownloadStatus.Failed -> writer.downloads.retry(request.id, DownloadState.Failed)
                DownloadStatus.Paused(DownloadPause.ByPerson) -> writer.downloads.resume(request.id, request.status)
                else -> Unit
            }
            val current = checkNotNull(writer.downloads.request(request.id))
            current to (current != previous)
        }

    /**
     * Points the download of [chapterId] that failed because its source lists other pages at the pages the library has
     * now, first asking the source for them when the library still has the pages the download began with, and retries it.
     * The copy of the earlier pages stays.
     *
     * @throws java.io.IOException when the source does not answer.
     */
    suspend fun useNewPages(chapterId: ChapterId): NewDownloadPages {
        val db = database()
        // The queue takes only chapters of titles in the library, so the source is asked nothing for one outside it.
        val (request, current, listed) = db.read { reader ->
            Triple(reader.downloads.requestFor(chapterId), reader.manifestRevisions(chapterId).lastOrNull(), reader.remote.isListed(chapterId))
                .takeIf { reader.titleInLibrary(chapterId) }
        } ?: return NewDownloadPages.Stale
        if (request == null || current == null || request.status != DownloadStatus.Failed(DownloadFailure.PagesChanged)) return NewDownloadPages.Stale
        // A source that no longer lists the chapter is asked nothing of it.
        if (listed != true) return NewDownloadPages.NotListed
        var pages = current.id
        if (request.revisionId == current.id) {
            val remote = remote ?: return NewDownloadPages.Stale
            try {
                remote.open(chapterId, replacing = current.id, requires = setOf(ChapterRequirement.Listed, ChapterRequirement.InLibrary)).close()
            } catch (_: ChapterNotListedException) {
                return NewDownloadPages.NotListed
            } catch (_: TitleNotInLibraryException) {
                return NewDownloadPages.Stale
            }
            pages = db.read { it.manifestRevisions(chapterId).last().id }
            if (pages == current.id) return NewDownloadPages.SamePages
        }
        // Pointed at the new pages, the request is retried in the same write, so it never waits on pages it won't download.
        try {
            db.write { writer ->
                val now = writer.downloads.request(request.id)
                val stillFailed = now != null && now.status == request.status && now.revisionId == request.revisionId
                if (!stillFailed || writer.remote.isListed(chapterId) != true || !writer.titleInLibrary(chapterId)) throw DownloadRequestStaleException("The download changed.")
                if (!writer.downloads.usePages(request.id, DownloadState.Failed, pages)) throw DownloadRequestStaleException("The download changed.")
                // Throwing rolls back the new pages too, so the request stays as the person saw it.
                if (!writer.downloads.retry(request.id, DownloadState.Failed)) throw DownloadRequestStaleException("The download can't be retried.")
            }
        } catch (_: DownloadRequestStaleException) {
            return NewDownloadPages.Stale
        }
        notifyQueue()
        return NewDownloadPages.Queued
    }

    private suspend fun notifyQueue() {
        try {
            onRequested()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // The request is committed and the queue can pick it up on its next wake.
        }
    }
}

/** How [Downloads.useNewPages] ended. */
enum class NewDownloadPages {
    /** The download was pointed at the pages the library has now, and queued again. */
    Queued,

    /** The source lists the pages the download began with, so nothing changed. */
    SamePages,

    /** The source no longer lists the chapter, so it was asked nothing and nothing changed. */
    NotListed,

    /** The download no longer failed for that reason, or its title left the library, so nothing changed. */
    Stale,
}
