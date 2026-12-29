package app.renkan.library

import app.renkan.library.downloads.DownloadStorage
import app.renkan.library.storage.CategoryImpact
import app.renkan.library.storage.ChapterGroup
import app.renkan.library.storage.ImportedCollectionFacts
import app.renkan.library.storage.ImportedSeriesMatch
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceLinkOffer
import app.renkan.library.storage.SourceLinkRefusal
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.ImportedOrigin
import app.renkan.library.storage.ListingPage
import app.renkan.library.storage.OutsideCounts
import app.renkan.library.storage.OutsideTitle
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.ReadingLayout
import app.renkan.library.storage.SourceInstanceId
import app.renkan.reader.ChapterReader
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * The library on this device as the interface shows it, with the actions of a platform that can
 * choose local files. One action runs at a time. An action started while another runs, while a
 * removal or restore is being saved, or while a backup is merged, is ignored, so
 * [LibraryState.canStartAction] says when one can start. An action is also ignored while a restore
 * is being written and once the library began closing, which [LibraryState.canStartAction] doesn't show.
 *
 * Changes that organize the library, such as favorites, categories, bookmarks and read marks, run
 * one after another in the order they were asked for, alongside any running action, and the
 * library shows each once it is saved. While a backup is merged they wait for it. A change that cannot be saved says why in
 * [LibraryState.notice]. What a change says while an action runs is shown with the action's own
 * notice once it ends.
 */
interface LocalLibrary {
    val state: StateFlow<LibraryState>
    val downloadStorage: DownloadStorage? get() = null

    /** Asks for a CBZ or ZIP chapter file and adds it. */
    fun addFile()

    /** Asks for a folder and adds it as one chapter of images, or as a series of chapters. */
    fun addFolder()

    /** Reads every bound chapter again and compares its pages with the library. */
    fun rescan()

    /** Asks for the file or folder that now holds [chapterId] and points the chapter at it. */
    fun relink(chapterId: ChapterId)

    /**
     * Links the chapter file [chapter] of a title from a backup as its pages. [hiddenCategory] is the
     * hidden category the listing that showed the chapter reveals, or null when it showed visible
     * chapters, and [listingVersion] and [agreement] are those of that listing or window. Refused
     * while an action runs, and with a notice, writing nothing, once that listing was replaced, the
     * agreement ended, the library began closing, or the chapter gained pages or a file.
     */
    fun linkFile(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement)

    /** Links a folder of page images [chapter] as its pages, as [linkFile] does. */
    fun linkFolder(chapter: LibraryChapter, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement)

    /** Stops the running action. What it already committed stays. */
    fun cancel()

    /** The chapter open for reading, or null while the library is shown. */
    val reader: StateFlow<ChapterReader?>

    /**
     * Opens [chapterId] for reading at its saved place, alongside any running action. Does nothing
     * while a chapter is open or when this platform cannot show pages. A chapter from a source also
     * opens when its edition was never added or is removed, which neither adds nor restores it, and so
     * does a chapter with a file in a title from a backup that shows outside the library. The library
     * looks such a chapter up first, and the next call that opens or closes a chapter ends that.
     * A chapter whose pages are not known yet opens when [LibraryState.canOpen] it, and the reader
     * asks its source for them.
     */
    fun openChapter(chapterId: ChapterId)

    /** Closes the open chapter, keeping its last settled place, and shows the library again. */
    fun closeChapter()

    /**
     * Opens the chapter after [from] in its edition's order when [forward], or the one before it,
     * in place of [from], keeping the layout it is read in unless the edition has a layout chosen for
     * it with [setReadingLayout], which comes first. The next chapter opens at its start and
     * the previous one at its end. Neither saves a place or counts as read until the person moves.
     * Does nothing unless [from] is the open chapter and has such a neighbour, so a request made
     * for a chapter that was already left changes nothing.
     */
    fun openAdjacentChapter(from: ChapterId, forward: Boolean)

    /**
     * Reads the open chapter [chapterId] again with the pages its source has now, from its first page,
     * and keeps the earlier set. Does nothing unless it is open and shows pages from a source.
     */
    fun useNewPages(chapterId: ChapterId)

    /**
     * Asks for the damaged pages of [chapterId]'s download to be downloaded again: the pages whose files no longer hold
     * what was kept are forgotten, and the chapter is asked for again. A request that failed is retried and one the person
     * paused is resumed. One that waits for the person to confirm another account keeps waiting.
     */
    fun downloadAgain(chapterId: ChapterId) = Unit

    /** Makes the download of [chapterId] that failed because its source lists other pages download the pages it lists now. */
    fun useNewDownloadPages(chapterId: ChapterId) = Unit

    fun setFavorite(editionId: EditionId, favorite: Boolean)

    /**
     * Makes [layout] the one [editionId]'s chapters open with on this device, or forgets the chosen one when it is null,
     * so they open as ADR 0044 orders. Reading progress, history and the layout saved with each chapter's place stay, and
     * a chapter open now keeps its layout. The layout never goes into a backup or an export. [LibraryEdition.readingLayout]
     * shows [layout] at once, and chapters open with it while the change waits to be saved, so a next choice can build on
     * what the listing shows. A change that can't be saved is forgotten, and the listing shows the stored layout again.
     */
    fun setReadingLayout(editionId: EditionId, layout: ReadingLayout?) = Unit

    fun setBookmark(chapterId: ChapterId, bookmarked: Boolean)

    /**
     * Records [chapter], as the library showed it, as read, keeping its place, without adding it to
     * the reading history. Refused with a notice when the chapter's pages were replaced or its
     * progress started over since then, and the library is left as it is.
     */
    fun markRead(chapter: LibraryChapter)

    /** Marks from an Outside window while its revealed category and [agreement] still permit it. */
    fun markRead(chapter: LibraryChapter, hiddenCategory: CategoryId?, agreement: Agreement) = markRead(chapter)

    /**
     * Starts reading [chapter], as the library showed it, over: its place, furthest point and read
     * mark are cleared, and its bookmark, history and earlier reads are kept. Refused with a notice
     * when the chapter's pages were replaced or its progress started over since then. A chapter open
     * for reading stops saving its place and says why.
     */
    fun markUnread(chapter: LibraryChapter)

    /** Resets from an Outside window while its revealed category and [agreement] still permit it. */
    fun markUnread(chapter: LibraryChapter, hiddenCategory: CategoryId?, agreement: Agreement) = markUnread(chapter)

    /**
     * The collection [editionId] came from, with that collection's number and first import day and the
     * source its earlier links follow, or null for an edition that didn't come from a backup.
     */
    suspend fun importedCollectionOf(editionId: EditionId): ImportedCollectionFacts? = null

    /**
     * The imported titles Read or Add would find before storing a new edition of [seriesKey] from
     * [source], each with its collection's number and first import day. Empty when none shows, so
     * nothing is asked about a hidden, removed or otherwise following title.
     */
    suspend fun importedTitlesFor(source: SourceInstanceId, seriesKey: String): List<ImportedSeriesMatch> = emptyList()

    /**
     * What linking [editionId] to [source] with [listing] would do, read without writing: the chapters
     * that match, are new and are missing, or why it can't be linked. [hiddenCategory] is the one
     * hidden category the window that showed the title reveals.
     */
    suspend fun sourceLinkOffer(
        editionId: EditionId,
        source: SourceInstanceId,
        listing: RemoteEditionListing,
        hiddenCategory: CategoryId? = null,
    ): SourceLinkOffer = SourceLinkOffer.Refused(SourceLinkRefusal.NotEligible)

    /**
     * Links the imported title of [link] to the source of its ticket, as an action of the library: it
     * waits for another action, checks again in its write the source and account, the approved sites,
     * the listing [listingVersion] showed, [hiddenCategory], [agreement] and the closing, writes
     * nothing else, and reads the link back in a new transaction.
     *
     * It returns once this call's action ended, with what it did, so a caller never reads another
     * action's notice or an older one. Refusals use fixed words.
     */
    suspend fun linkSource(link: SourceLinkRequest, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement): SourceLinkOutcome =
        SourceLinkOutcome.NotStarted

    /**
     * Takes the edition out of the library without touching its files. Its access to them, its
     * chapters' identities and its reading data are kept, so [restoreEdition], or adding its files
     * again, brings it back. An edition from a source has no files, and nothing changes at the
     * source. Refused while an action runs.
     */
    fun removeEdition(editionId: EditionId)

    /** Brings back an edition from [LibraryState.removed]. Refused while an action runs. */
    fun restoreEdition(editionId: EditionId)

    /**
     * Makes the imported title [editionId] a member of the library, and with it a source that has
     * the title, keeping the membership the file stated. [hiddenCategory] is the hidden category the
     * listing that showed the title reveals, or null when it showed visible titles. Refused while an
     * action runs, and with a notice, writing nothing, once the library changed the listing
     * [listingVersion] showed or [agreement] ended, as it does when the window that showed the title
     * closes, shows another listing or reveals another category, or the library begins closing.
     */
    fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?, listingVersion: Long, agreement: Agreement)

    fun createCategory(name: String)

    fun renameCategory(categoryId: CategoryId, name: String)

    fun hideCategory(categoryId: CategoryId)

    suspend fun categoryImpact(id: CategoryId): CategoryImpact?

    /** Delete or unhide only if the category and disclosure counts still match the warning. */
    fun confirmCategoryChange(impact: CategoryImpact, delete: Boolean)

    fun retryListing()

    /** Discard an active claim at the shown generation, preserving the bookmark and reading date. */
    fun clearImportedReading(chapter: LibraryChapter)

    /** Zero-based pages of nonmembers. Null selects visible titles, an ID selects a live hidden category. */
    suspend fun outsideTitles(hiddenCategory: CategoryId?, page: Int): ListingPage<OutsideTitle>

    /**
     * The title as it shows now, with one page of its chapters. Returns null if the title has left
     * the selected set since the list was shown.
     */
    suspend fun outsideDetails(id: EditionId, hiddenCategory: CategoryId?, page: Int): OutsideTitleDetails?

    fun setCategoryMember(editionId: EditionId, categoryId: CategoryId, member: Boolean)
}

/**
 * A title kept outside the library, with one page of its chapters. [title] is read together with
 * them, so the source name it shows is the one the rest of the library grants it now.
 */
data class OutsideTitleDetails(val title: OutsideTitle, val chapters: ListingPage<LibraryChapter>)

/**
 * [loaded] is false until the library was first read. [writable] is false when the library could
 * not be opened, and then no action can start. [activity] is the running action, and [question] a
 * decision it waits for. [notice] describes how the last action or change ended, followed by what
 * changes made while an action ran said, and [undoableRemoval] is the edition a removal it
 * describes took out, which [LocalLibrary.restoreEdition] brings back. [savingEditionChange] is
 * true from when a removal or restore is accepted until the last one accepted is shown.
 * [savingImport] is true while a backup is merged into the library.
 *
 * [editions] are the editions in the library, including those of hidden categories, and [removed]
 * those taken out of it, the most recently removed first. [unlisted] is the edition whose chapter
 * was opened last: a source edition that was never added or is removed, or an imported title outside
 * the library. Its chapters continue into each other; showing it grants no permission to change it.
 * [history] lists chapters of [editions], and
 * of titles kept outside the library, by when they were last read, the most
 * recent first: at least the [HISTORY_LENGTH] most recent, and the [HISTORY_LENGTH] most recent
 * outside hidden categories. [historyFor] chooses those shown. [readsSources] says whether chapters
 * from a source can be requested here. [categoriesCurrent] is false until the library was first read and
 * during privacy changes and after a failed read. Imported rows are withheld until the next successful read. Neither [loaded] nor [writable] tells that.
 * [updatingPrivacy] is true while a privacy change is saved and read again, when [categories] and
 * local [editions] are still those last read. [updatingRestore] is true while a restore finishes,
 * until the read that follows it settles. Imported rows stay withheld meanwhile, and once both are
 * false, out-of-date categories mean the read failed and can be tried again.
 */
data class LibraryState(
    val loaded: Boolean = false,
    val writable: Boolean = true,
    val editions: List<LibraryEdition> = emptyList(),
    val activity: LibraryActivity? = null,
    val question: LibraryQuestion? = null,
    val notice: String? = null,
    /** The last **Download again** asked from the reader, which the reader shows while its chapter is open. */
    val downloadAgain: DownloadAgainState? = null,
    val removed: List<LibraryEdition> = emptyList(),
    val categories: List<LibraryCategory> = emptyList(),
    val history: List<LibraryHistoryEntry> = emptyList(),
    val undoableRemoval: EditionId? = null,
    val savingEditionChange: Boolean = false,
    val savingImport: Boolean = false,
    val unlisted: LibraryEdition? = null,
    val readsSources: Boolean = false,
    val categoriesCurrent: Boolean = false,
    val outside: OutsideCounts = OutsideCounts(),

    /** Whether a file or folder on this device is bound to any chapter, including one shown outside the library. */
    val hasLocalFiles: Boolean = false,
    val listingVersion: Long = 0,
    val updatingPrivacy: Boolean = false,
    val updatingRestore: Boolean = false,
) {
    /** [categories], or null while they may be out of date. */
    val currentCategories: List<LibraryCategory>? get() = categories.takeIf { categoriesCurrent }

    /** Whether adding, [LocalLibrary.rescan] or [LocalLibrary.relink] can start now. Asked for otherwise, they are ignored. */
    val canStartAction: Boolean get() = writable && activity == null && !savingEditionChange && !savingImport

    /**
     * The chapter after [chapterId] in its edition when [forward], or the one before it, or null when
     * there is none or it cannot be opened. A title linked to a source lists chapters that cannot open,
     * and moving on skips them.
     */
    fun adjacentChapter(chapterId: ChapterId, forward: Boolean): LibraryChapter? {
        val edition = editionOf(chapterId) ?: return null
        val index = edition.chapters.indexOfFirst { it.id == chapterId }
        val onwards = if (forward) edition.chapters.drop(index + 1) else edition.chapters.take(index).asReversed()
        val next = onwards.firstOrNull() ?: return null
        // Every other edition stops at the chapter that follows; a linked one skips the ones that cannot open.
        if (next.group == null) return next.takeIf { canOpen(edition, it) }
        return onwards.firstOrNull { canOpen(edition, it) }
    }

    /** Whether [chapter] of [edition] can open, as the other [canOpen] says. */
    fun canOpen(edition: LibraryEdition, chapter: LibraryChapter): Boolean = canOpen(chapter, edition.fromSource)

    /**
     * Whether [chapter], of an edition [fromSource] or not, can open. A file's chapter opens from its known pages. A
     * source's opens when the source can be read and still lists it, or from a complete download, which asks the source
     * nothing. One only the backup has cannot open, since it has no pages (ADR 0032 amends ADR 0021).
     */
    fun canOpen(chapter: LibraryChapter, fromSource: Boolean): Boolean = when {
        chapter.group == ChapterGroup.FromImportOnly -> false
        !fromSource || chapter.hasFile -> chapter.revision != null
        else -> chapter.download == ChapterDownload.Complete || (readsSources && !chapter.unlisted && chapter.group != ChapterGroup.NoLongerListed)
    }

    /** The edition of [chapterId] in [editions] or [unlisted], or null for another one. */
    fun editionOf(chapterId: ChapterId): LibraryEdition? =
        (editions + listOfNotNull(unlisted)).firstOrNull { edition -> edition.chapters.any { it.id == chapterId } }

    companion object {
        /** How many recently read chapters are shown. */
        const val HISTORY_LENGTH = 50
    }
}

/**
 * [categories] are those the edition belongs to. [removedAt] is set for an edition in
 * [LibraryState.removed]. [chapters] are in the order they are read in, in three groups for a title
 * linked to a source: those it lists now, those it listed before, and those only the backup has.
 * [sourceName] is the source it was added from. A disconnected edition has only [importedFrom],
 * which grants no access.
 */
data class LibraryEdition(
    val id: EditionId,
    val seriesTitle: String,
    val editionName: String?,
    val chapters: List<LibraryChapter>,
    val favorite: Boolean = false,
    val categories: Set<CategoryId> = emptySet(),
    val removedAt: Instant? = null,
    val sourceName: String? = null,
    val sourceId: SourceInstanceId? = null,
    val importedFrom: ImportedOrigin? = null,
    /** The source the title's collection follows, or null when it follows none yet, so its first link picks one. */
    val importedSource: SourceInstanceId? = null,
    /** Whether a file is bound to the edition or to one of its chapters, so linking it a source would lose it. */
    val hasFile: Boolean = false,
    /** The layout the person chose for the edition's chapters on this device, or null when they chose none. */
    val readingLayout: ReadingLayout? = null,
) {
    val fromSource: Boolean get() = sourceName != null
}

/**
 * What a link did, as the call that asked for it sees it. Nothing else says it: a notice published by
 * another action, or by an earlier one, is never this link's own outcome.
 */
sealed interface SourceLinkOutcome {
    /** What the library says about this outcome, in fixed words that name no title, key or address. */
    val words: String

    /** The title is linked, and [words] says so, with the title the library shows. */
    data class Linked(val editionId: EditionId, override val words: String) : SourceLinkOutcome

    /** Nothing was written, for the reason [words] gives. */
    data class Refused(override val words: String) : SourceLinkOutcome

    /** Nothing ran, since another action or the closing had the library. */
    data object NotStarted : SourceLinkOutcome {
        override val words = "The library is busy with something else, so the title wasn't linked. Try again."
    }

    /** The write may have happened, and only a later look can tell. Nothing retries. */
    data class Unknown(override val words: String) : SourceLinkOutcome
}

/**
 * [failedPages] counts pages of the current revision that cannot be shown. [read] says the chapter
 * was read to its end since its reading progress last started over, and [started] that it has a
 * saved place. [revision] is the chapter's current set of pages, and [generation] counts how often
 * its progress started over, so a mark made from this listing is refused once either is out of date.
 * A chapter from a source has no [revision] until its pages are known, and then only takes a bookmark.
 * [imported] marks a chapter of a title that came from a backup, whose name and title belong to the
 * app it came from and so are kept out of what Renkan says about it.
 */
data class LibraryChapter(
    val id: ChapterId,
    val title: String,
    val pageCount: Int,
    val failedPages: Int,
    val availability: ChapterAvailability,
    val read: Boolean = false,
    val bookmarked: Boolean = false,
    val started: Boolean = false,
    val generation: Long = 0,
    val revision: ManifestRevisionId?,
    val translation: String? = null,
    val number: String? = null,
    val claim: ImportedReadingFacts? = null,
    val importedDate: Instant? = null,
    val imported: Boolean = false,
    /** Which group of a linked title's chapters this is, or null for a chapter of an edition that is not linked to a source. */
    val group: ChapterGroup? = null,
    val listedBySource: Boolean = group == ChapterGroup.Listed,
    /** How much of the chapter's current pages is downloaded on this device, or null when none is. */
    val download: ChapterDownload? = null,
    /** The chapter's download failed because its source lists other pages now, which [LocalLibrary.useNewDownloadPages] takes. */
    val downloadPagesChanged: Boolean = false,
    /** The chapter's source listed it before and no longer does, so it is asked nothing more of it. */
    val unlisted: Boolean = false,
    /** A file on this device is linked to the chapter, so it opens from the file's pages, whatever its edition. */
    val hasFile: Boolean = false,
)

/** **Download again** of [chapterId]: [pending] until it ended, and then what came of it in [outcome]. */
data class DownloadAgainState(val chapterId: ChapterId, val pending: Boolean, val outcome: String? = null)

/** How much of a chapter's current pages a download on this device has. */
enum class ChapterDownload {
    /** Some pages, which are read from their files while the source is asked for the others. */
    Partial,

    /** Every page, so the chapter reads and completes without its source, as a file does. */
    Complete,
}


data class LibraryCategory(val id: CategoryId, val name: String, val hidden: Boolean)

/**
 * The last time [chapterId] of [editionId] was read, with the titles to show for it. [imported] is
 * true for a chapter of a title that came from a backup, whether or not it has a file, and whatever
 * [fromBackup] says about which of its two histories was the last read.
 */
data class LibraryHistoryEntry(
    val chapterId: ChapterId,
    val editionId: EditionId,
    val chapterTitle: String,
    val seriesTitle: String,
    val editionName: String?,
    val readAt: Instant,
    val hidden: Boolean = false,
    val fromBackup: Boolean = false,
    val disconnected: Boolean = false,
    val imported: Boolean = false,
    /** Whether every page of the chapter is downloaded, so it opens also when it is [disconnected] or [unlisted]. */
    val downloaded: Boolean = false,
    /** True if the source dropped the chapter, false if it still lists it, null when no source listing applies. */
    val unlisted: Boolean? = null,
) {
    fun canOpen(readsSources: Boolean): Boolean = when {
        downloaded -> true
        disconnected || unlisted == true -> false
        else -> unlisted == null || readsSources
    }
}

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

    /** Listed by its source, with pages this library does not know until it is opened, so it cannot be marked. */
    Unresolved,

    Disconnected,
}

enum class LibraryActivity { Adding, Checking, Relinking, Linking }

/** A decision the running action waits for. [answer] receives true for the confirming choice. */
class LibraryQuestion(
    val title: String,
    val message: String,
    val confirmLabel: String,
    val dismissLabel: String,
    val answer: (Boolean) -> Unit,
)
