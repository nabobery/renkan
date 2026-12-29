package app.renkan.backup

import kotlinx.coroutines.flow.StateFlow

/**
 * Shows what a backup file holds and what importing it would leave out. Nothing is imported, and neither
 * the library nor the file changes. One file is open at a time, and opening another drops the earlier one.
 */
interface BackupPreviews {
    val state: StateFlow<BackupState>

    /** Asks for a file and reads it. */
    fun choose()

    /** Reads the chosen file as a backup of [app], one of [BackupState.AppNeeded.choices]. Ignored otherwise. */
    fun readAs(app: AndroidBackupApp)

    /** Only changes the choice that displayed [BackupState.Shown.result], even if the same file is picked again. */
    fun select(result: Int, group: PreviewGroup, selected: Boolean)

    /** Shows the page of titles at [index], or the nearest there is. */
    fun showPage(index: Int)

    /** Stops reading, and drops the copy of the file and everything read from it. */
    fun close()

    /** What was chosen last, so that something else can wait until nothing of it is left. */
    fun current(): PreviewWork
}

fun interface PreviewWork {
    /**
     * Closes the preview unless another file was chosen since, and returns once its cleanup is done. It neither
     * closes a later choice nor waits for it.
     */
    suspend fun end()
}

/** Holds nothing the backup hides, so every part of it may be shown, read aloud or logged without its titles and names. */
sealed interface BackupState {
    data class Idle(val problem: PreviewProblem? = null) : BackupState
    data class Working(val step: PreviewStep) : BackupState

    /** The file reads differently for each of [choices], so the person says which one made it. */
    data class AppNeeded(val choices: Set<AndroidBackupApp>) : BackupState
    /** [result] tells what one choice shows from what the next one does, even when both files hold the same. */
    data class Shown(val result: Int, val preview: BackupPreview) : BackupState

    /** The file is compared with a library that has content, as [RestoreFrame.merge] says. */
    data object Merging : BackupState
}

enum class PreviewStep { Choosing, Copying, Reading, Closing }

/** Why there is no preview. It says nothing about what the file holds. */
enum class PreviewProblem {
    /** A kind of file Renkan does not preview, whichever app made it. */
    UnsupportedFormat,

    /** Damaged, incomplete or no backup. */
    Unreadable,
    TooLarge,
    NotEnoughMemory,

    /** The disk that holds the library has too little free space for the write, or it could not be checked. */
    NotEnoughSpace,

    /** Its size differed from the one its provider gave. */
    Incomplete,

    /** It could not be opened or copied. */
    Unavailable,

    /** The library no longer matches the one reviewed for a fresh import. */
    LibraryChanged,

    /** The import was turned down because a chapter was open, opening or closing in a reader window of its own. */
    ReadersOpen,
}

/**
 * What is known about the file the preview was read from. With [isSizeKnown] the copy is as long as the
 * provider said, which does not show that the file was whole before. Only a checksum shows that.
 */
data class BackupEvidence(val encoding: BackupEncoding, val isSizeKnown: Boolean)

/** Kinds of records a person can leave out. */
enum class PreviewGroup { Titles, Categories, Reading, History, Trackers, SavedSearches, Feeds, MergedSeries, CustomDetails }

/** Why a record is left out. The first that applies is given, in this order. */
enum class Omission {
    /** Renkan can't import this kind of record yet. */
    Unsupported,
    NotSelected,

    /** What it is, or who may see it, is unclear. [BackupPreview.blocked] has the reasons for most titles. */
    Unclear,

    /** A title outside the other app's library, without reading or history that is selected. */
    NoReadingSelected,
    NeedsTitle,

    /** It is hidden there, and without its category it would show. */
    NeedsCategories,

    /** Merges a title that is left out. */
    NeedsMember,

    /** Refers to a chapter or title the file does not hold. */
    MissingRecord,

    /** A last-read record without a time Renkan can use, such as one the other app cleared. */
    UnknownTime,

    /** A category whose name the library can't tell from another one in the file. */
    NeedsChoice,

    Unstorable,

    /** A later identical search or a repeated category assignment. */
    Repeated,
}

data class PreviewSelection(val groups: Set<PreviewGroup>, val page: Int = 0)

/** [included] and the counts of [omitted] add up to [inFile]. */
data class RecordCount(val inFile: Int, val included: Int, val omitted: Map<Omission, Int>)

/** One that is not [isSupported] includes nothing, whatever is selected. */
data class GroupCount(val group: PreviewGroup, val count: RecordCount, val isSupported: Boolean)

/** [visible] categories that clash, the first of them in [names], and [hidden] ones, which have no name here. */
data class CategoryConflicts(val names: List<String>, val visible: Int, val hidden: Int)

/** [title] is null when the file has none, and [source] for the other device's own files. Titles can repeat, so only [position] tells them apart. */
data class TitleRow(val position: Int, val title: String?, val source: String?, val chapters: Int, val isMember: Boolean)

/** A page of the titles that may be shown. [visible], [hidden] and [blocked] add up to every title in the file. */
data class TitlePage(val index: Int, val rows: List<TitleRow>, val visible: Int, val hidden: Int, val blocked: Int) {
    companion object {
        const val ROWS = 50
    }
}

data class BackupPreview(
    val evidence: BackupEvidence,
    /** Whose layout the file was read with, or null when it does not tell. */
    val app: AndroidBackupApp?,
    val hasEarlyRecords: Boolean,
    val selection: PreviewSelection,
    /** One for each [PreviewGroup]. [PreviewGroup.Titles] counts only those in the other app's library. */
    val groups: List<GroupCount>,
    /** Titles the other app kept only for their reading data. */
    val nonmembers: RecordCount,
    val chapters: RecordCount,
    /** Individual fields left out of retained records. */
    val titleFields: Map<Omission, Int>,
    val chapterFields: Map<Omission, Int>,
    /** Title and saved-search references to nonlocal sources without a usable unique name. */
    val unnamedReferences: Int,
    /** Titles that can't be imported, by reason. One can have several. */
    val blocked: Map<BlockReason, Int>,
    /** Categories of the file whose names the library can't tell apart. */
    val clashesInFile: CategoryConflicts,
    /** How often titles are filed under categories. [Omission.NeedsChoice] counts those under one of [clashesInFile]. Naming a category again counts as [Omission.Repeated]. */
    val assignments: RecordCount,
    /** Categories the library already has by name. Null while that can't be compared. */
    val conflicts: CategoryConflicts?,
    /** What the decoder left out of the whole file, whatever is selected. Never add these to [groups]. */
    val losses: List<BackupLoss>,
    val unusedFields: List<UnusedField>,
    val titles: TitlePage,
    /** Sources the file names that no listed title uses. */
    val unlistedSources: Int,
) {
    val hasFreshContent: Boolean get() = hasFreshContent(
        groups.firstOrNull { it.group == PreviewGroup.Titles }?.count?.included ?: 0,
        nonmembers.included,
        groups.firstOrNull { it.group == PreviewGroup.Categories }?.count?.included ?: 0,
    )
}

internal fun hasFreshContent(titles: Int, nonmembers: Int, categories: Int) = titles > 0 || nonmembers > 0 || categories > 0
