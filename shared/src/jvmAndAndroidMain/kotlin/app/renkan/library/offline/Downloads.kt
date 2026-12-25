package app.renkan.library.offline

import app.renkan.library.ChapterRequirement
import app.renkan.library.RemoteChapters
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadRequestStaleException
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.source.ChapterNotListedException
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * What the person asks of a chapter's download from the library or the reader. Each only asks the queue for a download,
 * through the requests it keeps, and never downloads anything itself. See ADR 0032.
 */
class Downloads(
    private val database: suspend () -> LibraryDatabase,
    private val store: suspend () -> OfflineStore?,
    private val remote: RemoteChapters?,
    private val clock: () -> Instant = Clock.System::now,
) {
    /**
     * Forgets the pages of [chapterId]'s download of its current pages whose files no longer hold what was kept, and asks
     * for the chapter again as the person, so only those are downloaded again. A request that failed is retried and one
     * the person paused is resumed. Any other request stays as it is, so one that waits for the person to confirm another
     * account keeps waiting. Returns the request.
     *
     * @throws DownloadRequestStaleException when the chapter's edition is not in the library. Nothing is forgotten then.
     */
    suspend fun downloadAgain(chapterId: ChapterId): DownloadRequest {
        val db = database()
        val copy = db.read { reader ->
            // The queue takes only chapters of editions in the library, so a request it would refuse drops no pages first.
            if (!reader.inLibrary(chapterId)) throw DownloadRequestStaleException("The chapter's title is not in the library.")
            reader.manifestRevisions(chapterId).lastOrNull()?.let { reader.offline.copyOf(chapterId, it.id) }
        }
        if (copy != null && copy.state != OfflineCopyState.Releasing) {
            try {
                store()?.dropDamaged(copy.id)
            } catch (_: OfflineCopyStaleException) {
                // The download is being deleted, so the chapter is downloaded again from its first page.
            }
        }
        return db.write { writer ->
            val request = writer.downloads.enqueue(listOf(chapterId), DownloadOrigin.Person, clock()).single()
            when (request.status) {
                is DownloadStatus.Failed -> writer.downloads.retry(request.id, DownloadState.Failed)
                DownloadStatus.Paused(DownloadPause.ByPerson) -> writer.downloads.resume(request.id, DownloadState.Paused)
                else -> Unit
            }
            writer.downloads.request(request.id)!!
        }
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
        val (request, current, listed) = db.read { Triple(it.downloads.requestFor(chapterId), it.manifestRevisions(chapterId).lastOrNull(), it.remote.isListed(chapterId)) }
        if (request == null || current == null || request.status != DownloadStatus.Failed(DownloadFailure.PagesChanged)) return NewDownloadPages.Stale
        // A source that no longer lists the chapter is asked nothing of it.
        if (listed != true) return NewDownloadPages.NotListed
        var pages = current.id
        if (request.revisionId == current.id) {
            val remote = remote ?: return NewDownloadPages.Stale
            try {
                remote.open(chapterId, replacing = current.id, requires = setOf(ChapterRequirement.Listed)).close()
            } catch (_: ChapterNotListedException) {
                return NewDownloadPages.NotListed
            }
            pages = db.read { it.manifestRevisions(chapterId).last().id }
            if (pages == current.id) return NewDownloadPages.SamePages
        }
        // Pointed at the new pages, the request is retried in the same write, so it never waits on pages it won't download.
        return try {
            db.write { writer ->
                val now = writer.downloads.request(request.id)
                val stillFailed = now != null && now.status == request.status && now.revisionId == request.revisionId
                if (!stillFailed || writer.remote.isListed(chapterId) != true || !writer.inLibrary(chapterId)) throw DownloadRequestStaleException("The download changed.")
                if (!writer.downloads.usePages(request.id, DownloadState.Failed, pages)) throw DownloadRequestStaleException("The download changed.")
                // Throwing rolls back the new pages too, so the request stays as the person saw it.
                if (!writer.downloads.retry(request.id, DownloadState.Failed)) throw DownloadRequestStaleException("The download can't be retried.")
            }
            NewDownloadPages.Queued
        } catch (_: DownloadRequestStaleException) {
            NewDownloadPages.Stale
        }
    }

    /** Whether [chapterId]'s edition is in the library, which is all the queue takes. */
    private fun LibraryReader.inLibrary(chapterId: ChapterId): Boolean =
        chapterEdition(chapterId)?.let(::edition)?.let { it.removedAt == null && it.added } == true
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
