package app.renkan.source

import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageSink
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.SourceInstanceId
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
     */
    suspend fun openForDownload(chapterId: ChapterId): DownloadOpening

    /** The source whose downloads pause together with those of [chapterId], or null when it comes from none. */
    suspend fun group(chapterId: ChapterId): SourceInstanceId?

    /**
     * Counts the changes after which a download that waits for its source may go on, or has to end:
     * another account, a site approved or removed, or a permission that may have ended.
     */
    val sourceChanges: StateFlow<Long>
}

/** One opening of a chapter for a download, of the pages of [revision]. */
interface DownloadOpening : AutoCloseable {
    val revision: ManifestRevisionId

    /**
     * Streams [page] into [sink] through the checks of reading, and establishes its digest when it
     * has none. After any failed read the source is asked for the pages again, since their addresses
     * may have expired.
     *
     * @throws AccountChangedException once the source got another account, also for every later read.
     * @throws SourcePreemptedException when the person needed the source meanwhile. Nothing was established.
     */
    suspend fun read(page: PageReference, sink: PageSink): CheckedImage

    override fun close()
}

/** A download's call ended because the person, or a trial, needed the source's process. It says nothing about the page or the source. */
class SourcePreemptedException(cause: Throwable? = null) : Exception("The source was needed for something the person asked for.", cause)

/** The source got another account after the opening began, so nothing more is read or stored through it. */
class AccountChangedException(cause: Throwable? = null) : Exception("The source got another account.", cause)
