package app.renkan.library

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.reader.ChapterReader
import kotlinx.coroutines.flow.StateFlow

/**
 * The library on this device as the interface shows it, with the actions of a platform that can
 * choose local files. One action runs at a time. An action started while another runs is ignored.
 */
interface LocalLibrary {
    val state: StateFlow<LibraryState>

    /** Asks for a CBZ or ZIP chapter file and adds it. */
    fun addFile()

    /** Asks for a folder and adds it as one chapter of images, or as a series of chapters. */
    fun addFolder()

    /** Reads every bound chapter again and compares its pages with the library. */
    fun rescan()

    /** Asks for the file or folder that now holds [chapterId] and points the chapter at it. */
    fun relink(chapterId: ChapterId)

    /** Stops the running action. What it already committed stays. */
    fun cancel()

    /** The chapter open for reading, or null while the library is shown. */
    val reader: StateFlow<ChapterReader?>

    /**
     * Opens [chapterId] for reading at its saved place, alongside any running action. Does nothing
     * while a chapter is open or when this platform cannot show pages.
     */
    fun openChapter(chapterId: ChapterId)

    /** Closes the open chapter, keeping its last settled place, and shows the library again. */
    fun closeChapter()
}

/**
 * [loaded] is false until the library was first read. [writable] is false when the library could
 * not be opened, and then no action can start. [activity] is the running action, and [question] a
 * decision it waits for. [notice] describes how the last action ended.
 */
data class LibraryState(
    val loaded: Boolean = false,
    val writable: Boolean = true,
    val editions: List<LibraryEdition> = emptyList(),
    val activity: LibraryActivity? = null,
    val question: LibraryQuestion? = null,
    val notice: String? = null,
)

data class LibraryEdition(
    val id: EditionId,
    val seriesTitle: String,
    val editionName: String?,
    val chapters: List<LibraryChapter>,
)

/**
 * [failedPages] counts pages of the current revision that cannot be shown. [read] says the chapter
 * was read to its end since its reading progress last started over.
 */
data class LibraryChapter(
    val id: ChapterId,
    val title: String,
    val pageCount: Int,
    val failedPages: Int,
    val availability: ChapterAvailability,
    val read: Boolean = false,
)

enum class ChapterAvailability {
    /** Not read since the app started. */
    Unchecked,

    /** Read and matching the library. */
    Ready,

    /** Missing, or this app can no longer open it. */
    Unavailable,

    /** Readable, with pages that differ from the library's, which were kept. */
    Changed,

    /**
     * Readable, with the same pages as far as they could be read. Pages that could not be read in
     * the file or in the library cannot be compared, so the chapter is not known to match.
     */
    Unverified,
}

enum class LibraryActivity { Adding, Checking, Relinking }

/** A decision the running action waits for. [answer] receives true for the confirming choice. */
class LibraryQuestion(
    val title: String,
    val message: String,
    val confirmLabel: String,
    val dismissLabel: String,
    val answer: (Boolean) -> Unit,
)
