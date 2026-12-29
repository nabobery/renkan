package app.renkan.library.access

import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.LocalChapterIndexer
import java.io.IOException
import kotlin.time.Instant

/**
 * A file or folder on this device. [reference] identifies the document however it was reached, so
 * a file chosen directly and the same file inside a chosen folder have one reference. [grant] is the
 * persisted permission that opens it, or null where the platform needs none.
 */
data class LocalDocument(
    val reference: String,
    val grant: String?,
    val name: String,
    val isFolder: Boolean,
    val modifiedAt: Instant?,
)

/**
 * What a folder holds directly. [documents] are its files and folders. [skipped] are the references
 * and names of the links and special files left out of [documents], which are never read, so a
 * caller can still tell that a document it knows by one of those references is no longer usable.
 */
data class FolderChildren(val documents: List<LocalDocument>, val skipped: List<SkippedEntry>)

/** A link or special file a folder listing left out, by the [reference] a document at its place would have. */
data class SkippedEntry(val reference: String, val name: String)

/** How the platform lists, reads and finds documents again. Cancelling a call ends its blocking work. */
interface LocalDocuments {
    /**
     * The files and folders directly inside [folder], reached through its grant. Links and special
     * files are left out but still count towards [limit], and listing stops at the first entry past it.
     *
     * @throws FolderTooLargeException when the folder holds more than [limit] entries.
     * @throws ListingIncompleteException when the platform has not listed the folder completely.
     */
    suspend fun children(folder: LocalDocument, limit: Int): FolderChildren

    /** Indexes [document] as a chapter archive or, when it is a folder, as the page images inside it. */
    suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex

    /**
     * The document at [reference] as it is now, or null when it is gone, has another type, can no
     * longer be opened through [grant], or is now reached through a link.
     */
    suspend fun locate(reference: String, grant: String?, isFolder: Boolean): LocalDocument?

    /**
     * The name of the document at [reference] when the two references show that it is directly
     * inside [folder], and otherwise null. The answer comes from the references alone, without
     * reading anything, so it holds for a document that is gone. Platforms whose references do not
     * show which folder holds a document always answer null.
     */
    fun nameInFolder(folder: LocalDocument, reference: String): String? = null

    /**
     * The pages of the chapter archive or folder at [reference], reached through [grant], for
     * reading them again while the chapter is shown. Opening checks that the document is still
     * there with the same type and reads no page.
     *
     * @throws IOException when the document is gone or can no longer be opened.
     */
    suspend fun openPages(reference: String, grant: String?, isFolder: Boolean, indexer: LocalChapterIndexer): ChapterPages =
        throw IOException("This platform cannot read pages yet.")

    /** Deletes private copies an earlier process staged and could not delete. */
    fun discardStagedCopies() = Unit
}

/** Persisted read permissions this app holds for documents it does not own. */
interface GrantStore {
    fun held(): Set<String>

    fun release(grant: String)
}

/** The system picker. A chosen document's grant is held before a pick returns it. Null means the person cancelled. */
interface ChapterPicker {
    suspend fun pickArchive(): LocalDocument?

    suspend fun pickFolder(): LocalDocument?
}

/** Reading a chosen location didn't finish in time. [started] is false when the lookup never got a thread to run on. */
internal interface LocationTimeout {
    val started: Boolean

    /** What the library says, naming no path and no text from the system. */
    val notice: String get() = if (started) STALLED else NOTICE

    companion object {
        const val NOTICE = "Renkan is still waiting for a drive or network share. Try again shortly."
        const val STALLED = "A drive or network share didn't answer. Check that it's connected."
    }
}

/** The platform did not let this app keep reading the chosen document after a restart. */
class AccessNotKeptException(val name: String) : IOException("Lasting access to $name was not granted.")

/** The platform has not finished listing a folder, or reported an error while listing it. Trying again may succeed. */
class ListingIncompleteException(val name: String) : IOException("$name is not listed completely.")

/** A folder holds more entries than the caller allows, counting the links and special files a listing leaves out. */
class FolderTooLargeException(val name: String) : IOException("$name has too many entries.")
