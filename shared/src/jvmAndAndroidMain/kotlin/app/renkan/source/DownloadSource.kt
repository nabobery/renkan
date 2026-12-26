package app.renkan.source

import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageSink
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PageToKeep
import app.renkan.library.storage.SourceInstanceId
import kotlin.time.Instant
import kotlinx.coroutines.flow.StateFlow

/**
 * Where downloads get the pages of a chapter. Downloads give way to everything the person asks a
 * source for: a call waits while another source serves the person, and one under way ends with
 * [SourcePreemptedException] when the person or a trial needs the process for something else.
 */
interface DownloadSource {
    /**
     * Opens [chapterId] for a download, asking the source for its pages first when the library knows
     * none. The opening keeps the permission and the account it began with.
     *
     * @throws SourceFailure when the source does not answer or may not be asked.
     * @throws SourcePreemptedException when the person needed the source meanwhile.
     * @throws AccountChangedException when the source got another account meanwhile.
     * @throws ChapterChangedException when the chapter's pages changed meanwhile.
     * @throws ChapterNotListedException when the source no longer lists the chapter. The source was not asked.
     */
    suspend fun openForDownload(chapterId: ChapterId): DownloadOpening

    /** The source whose downloads pause together with those of [chapterId], or null when it comes from none. */
    suspend fun group(chapterId: ChapterId): SourceInstanceId?

    /**
     * Counts the changes after which a download that waits for its source may go on, or has to end:
     * another account, a site approved or removed, or a permission that may have ended.
     */
    val sourceChanges: StateFlow<Long>

    /** Whether a download waits for its turn, because the person or another source has the process. */
    val waitingForTurn: StateFlow<Boolean>

    /**
     * The account [source] makes its requests as now, to show the person when they are asked to go on as it.
     *
     * @throws SourceFailure when the source or how it signs in cannot be read.
     */
    suspend fun account(source: SourceInstanceId): AccountToken

    /**
     * Runs [write] in one library write while [source] has the account [shown], which the person was shown, so nothing
     * is confirmed as an account that the source no longer has.
     *
     * @throws AccountChangedException when it has another now. Nothing was written.
     * @throws SourceFailure when the source or how it signs in cannot be read.
     */
    suspend fun <T> asAccount(source: SourceInstanceId, shown: AccountToken, write: (LibraryWriter) -> T): T
}

/** One opening of a chapter for a download, of the pages of [revision], as the source's account [token]. */
interface DownloadOpening : AutoCloseable {
    val revision: ManifestRevisionId
    val token: AccountToken

    /**
     * Streams [page] into [sink] through the checks of reading, and establishes its digest when it
     * has none. After any failed read the source is asked for the pages again, since their addresses
     * may have expired.
     *
     * @throws AccountChangedException once the source got another account, also for every later read.
     * @throws SourcePreemptedException when the person needed the source meanwhile. Nothing was established.
     * @throws ChapterContainerException with [app.renkan.library.index.ContainerProblem.EntryTooLarge] or
     *   [app.renkan.library.index.ContainerProblem.TotalTooLarge] when the page is larger than a page or a read may be.
     * @throws ChapterNotListedException once the source no longer lists the chapter. The source was not asked.
     * @throws SourceFailure with [SourceProblem.Unavailable] when the digest could not be stored, also because the chapter
     *   has other pages than this opening's revision now.
     */
    suspend fun read(page: PageReference, sink: PageSink): CheckedImage

    /**
     * Records that [copy] of this opening's revision has [page] in a file of [byteCount] bytes, as the account [token], and
     * returns the copy's state then. The record is one library write that also checks the permission and the account the
     * opening began with, so nothing is kept once either ended, also when its bytes arrived before.
     *
     * @throws AccountChangedException once the source has another account, also one not stored yet, or when the copy has
     *   pages of another account. When the copy's pages are not the source's account, the chapter's request waits for
     *   the person, as far as the library can store that.
     * @throws SourceFailure with [SourceProblem.Unavailable] once the opening's permission ended.
     * @throws OfflineCopyStaleException when [copy] is not of this opening's revision, is being deleted, or that revision
     *   is no longer the chapter's, or when the page has another digest or size than the library recorded.
     */
    suspend fun keep(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState

    override fun close()
}

/** A download's call ended because the person, or a trial, needed the source's process. It says nothing about the page or the source. */
class SourcePreemptedException(cause: Throwable? = null) : Exception("The source was needed for something the person asked for.", cause)

/** The source's last listing of the title did not have the chapter, so a download does not ask the source for it. */
class ChapterNotListedException : Exception("The source no longer lists the chapter.")

/** The chapter's title left the library, so its source is asked nothing more for it and nothing it sent is stored. */
class TitleNotInLibraryException : Exception("The chapter's title is not in the library.")

/** The source has another account than an opening began with or the person was shown, so nothing more is read or stored as that one. */
class AccountChangedException(cause: Throwable? = null) : Exception("The source got another account.", cause)
