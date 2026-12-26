package app.renkan.library.storage

import app.renkan.library.downloads.StoredDownload
import kotlin.jvm.JvmInline
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A downloaded copy of one revision of a chapter. The value names the copy's folder, so it is always a lowercase UUID. */
@JvmInline
value class OfflineCopyId(val value: String) {
    init {
        require(Uuid.parseOrNull(value)?.toString() == value) { "A copy ID is a lowercase UUID." }
    }

    companion object {
        fun random() = OfflineCopyId(Uuid.random().toString())
    }
}

enum class OfflineCopyState(internal val code: String) {
    /** Some pages are missing. More can be added while the revision is current. */
    Partial("partial"),

    /** Every page of the revision is kept. */
    Complete("complete"),

    /** Being deleted: its files go first, then its rows. Nothing is added to it and it is not read. */
    Releasing("releasing"),
}

/**
 * A downloaded copy. [kept] protects it from being deleted to make room, until the person releases it. [accountToken] is
 * the account its pages were downloaded as, and is null exactly while it has none.
 */
data class OfflineCopy(
    val id: OfflineCopyId,
    val chapterId: ChapterId,
    val revisionId: ManifestRevisionId,
    val state: OfflineCopyState,
    val kept: Boolean,
    val createdAt: Instant,
    val accountToken: AccountToken? = null,
)

/** A page a copy has: the file named by [ordinal] in the copy's folder holds [byteCount] bytes with the digest [sha256]. */
data class OfflinePage(val pageId: PageId, val ordinal: Int, val byteCount: Long, val sha256: String)

/** A page of a copy's revision that can be kept: its file is named by [ordinal] and must have the digest [sha256]. */
data class PageToKeep(val pageId: PageId, val ordinal: Int, val sha256: String)

/** A copy with the pages it has, in page order. */
data class OfflineCopyPages(val copy: OfflineCopy, val pages: List<OfflinePage>)

data class DownloadRecord(
    val download: StoredDownload,
    val removed: Boolean,
    val bookmarked: Boolean,
    val read: Boolean,
    val rereading: Boolean,
    val eligibleSince: Instant?,
)

interface OfflineCopiesReader {
    /** One row per copy in chapter order, without loading page data. */
    fun inventory(): List<DownloadRecord>

    /** Every copy with its pages, by copy ID. */
    fun all(): List<OfflineCopyPages>

    fun copy(id: OfflineCopyId): OfflineCopyPages?

    /** The copy of [revisionId], whatever its state. */
    fun copyOf(chapterId: ChapterId, revisionId: ManifestRevisionId): OfflineCopy?

    /** Where [pageId] of the copy's revision goes and the digest it must have, or null when it is not such a page or has no digest yet. */
    fun pageToKeep(copyId: OfflineCopyId, pageId: PageId): PageToKeep?

    /** Where [pageId] of the copy's revision goes, also before it has a digest, or null when it is not such a page or it failed. */
    fun ordinalOf(copyId: OfflineCopyId, pageId: PageId): Int?
}

/**
 * Records which downloaded pages are kept. Rows decide: a file that no row names is deleted, and a row
 * whose file is missing is dropped. See ADR 0029.
 */
interface OfflineCopiesWriter : OfflineCopiesReader {
    fun setKept(copy: OfflineCopyId, kept: Boolean)

    /** Protects a completed chapter opened again, until the next unread generation. */
    fun rereading(chapter: ChapterId, generation: Long)

    fun observeCompletion(copy: OfflineCopyId, now: Instant)

    /**
     * Returns the copy of [revisionId], making a partial one when it has none.
     *
     * @throws OfflineCopyStaleException when [revisionId] is not the chapter's current revision, or its copy is being deleted.
     */
    fun begin(chapterId: ChapterId, revisionId: ManifestRevisionId, at: Instant): OfflineCopy

    /**
     * Records that the copy has [pageId] in a file of [byteCount] bytes with the digest [sha256], downloaded as the account
     * [token], and returns the copy's state then. A copy that has every page of its revision is complete. The first page
     * a copy keeps gives it its account.
     *
     * @throws OfflineCopyStaleException when the copy is missing or being deleted, its revision is no longer current,
     *   the page is not one of its revision's, the page has another digest, none, or another size, or the copy has
     *   pages of another account. Nothing is stored then.
     */
    fun keepPage(
        copyId: OfflineCopyId,
        pageId: PageId,
        sha256: String,
        byteCount: Long,
        at: Instant,
        token: AccountToken = AccountToken.None,
    ): OfflineCopyState

    /**
     * Forgets [pages] of the copy, whose files are missing, so the copy is partial again. A copy left with no page has no
     * account any more. Does nothing for a missing copy.
     */
    fun dropPages(copyId: OfflineCopyId, pages: Collection<PageId>)

    /** Marks the copy for deletion. Returns false when it is missing. */
    fun markReleasing(copyId: OfflineCopyId): Boolean

    /**
     * Deletes the rows of a copy marked for deletion, once its files are gone. Does nothing for a missing copy.
     *
     * @throws IllegalStateException when the copy is not marked for deletion.
     */
    fun forget(copyId: OfflineCopyId)
}

/** The library changed since the caller looked, so the page or copy was not stored. */
class OfflineCopyStaleException(message: String) : LibraryStaleStateException(message)
