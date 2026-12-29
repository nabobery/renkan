package app.renkan.backup

import kotlin.time.Instant

/** Where the file could go, as a person tells the collections apart. */
internal sealed interface MergeTarget {
    data class Collection(val number: Int) : MergeTarget
    data object Separate : MergeTarget
}

/** [titles] counts those that show now, and is null when there are too many to count. */
internal data class CollectionRow(val number: Int, val since: Instant, val titles: Int?)

/** [count] collections on all pages, beside [unseen] ones that weren't found yet. With [isTooMany] only a separate one is possible. */
internal data class CollectionPage(
    val index: Int,
    val rows: List<CollectionRow>,
    val count: Int,
    val unseen: Int,
    val canLookFurther: Boolean,
    val isTooMany: Boolean,
) {
    companion object {
        const val ROWS = 50
    }
}

/** A source that a listed title of the file uses. [name] is null for the other device's own files, and [id] tells those of one name apart. */
internal data class MergeSource(val name: String?, val id: String?)

/** Nothing is assumed, so what wasn't answered is null. [excluded] has positions in [MergeFrame.sources]. */
internal data class MergeAnswers(
    val target: MergeTarget? = null,
    val isSameLibrary: Boolean? = null,
    val isSameDevice: Boolean? = null,
    val excluded: Set<Int> = emptySet(),
) {
    val isComplete: Boolean get() = when (target) {
        null -> false
        MergeTarget.Separate -> true
        is MergeTarget.Collection -> isSameLibrary == true && isSameDevice != null
    }

    /** The other device's own files can't be matched then, whatever [excluded] says. */
    val leavesOutDeviceFiles: Boolean get() = target is MergeTarget.Collection && isSameDevice == false
}

internal enum class MergeStage { Asking, Comparing, Compared }

/** How far one press of Review got. */
internal enum class MergeStep {
    /** Nothing is reviewed. */
    Choosing,
    Checking,

    /** The choices are fixed, and only they can be confirmed. */
    Confirm,

    /** Confirmed, and the library may still turn it down. */
    Preparing,

    /** The library was looked at again, and there is nothing to import. */
    Checked,
}

internal enum class MergeProblem {
    NotEnoughMemory,
    TooLarge,
    Unavailable,

    /** The comparison stays, but an import doesn't fit beside it. */
    NoRoomToImport,

    /** The library was changing when the import was confirmed. */
    LibraryBusy,

    /** A chapter is open in a window of its own, which no import may change under it. */
    ReadersOpen,

    /** The disk that holds the library has too little free space for the import, or it could not be checked. */
    NotEnoughSpace,
}

/** A page of the chapters of one listed title that have something to accept. */
internal data class ChapterPage(val title: Int, val index: Int, val offers: List<ChapterOffer>, val hasMore: Boolean)

/**
 * A comparison as it is shown. It has no ID and no record that the library hides, only numbers of them. [preview] can
 * belong to earlier [choices] for a moment, and then it has no numbers to agree to.
 */
internal class MergeFrame(
    /** Null while they can't be read. */
    val collections: CollectionPage?,
    val sources: List<MergeSource>,
    /** Sources named in the file that no listed title uses. */
    val unlistedSources: Int,
    val answers: MergeAnswers,
    val stage: MergeStage,
    val problem: MergeProblem?,
    val choices: MergeChoices,
    val preview: MergePreview?,
    val chapters: ChapterPage?,
    val step: MergeStep,
    /** Whether the file is known to be complete. Another one can only be compared. */
    val isComplete: Boolean,
    /**
     * An opaque UI sequence number of the run of questions and collections this frame belongs to, never a database ID.
     * It stays across page turns and changes with the listing or the file.
     */
    val session: Long = 0L,
    /**
     * An opaque UI sequence number of the comparison shown, never a database ID. Null while [stage] is
     * [MergeStage.Asking]. Each new comparison, also one restarted for another listing, gets a new one.
     */
    val comparison: Long? = null,
) {
    /** What is shown is what the choices lead to, and nothing that only an answer can settle is in the way. */
    val canReview: Boolean get() = isComplete && (step == MergeStep.Choosing || step == MergeStep.Checked) &&
        preview?.run { isAnswerable && revision == choices.revision && result != MergeResult.NeedsTitleOrCategory } == true

    override fun toString() = "MergeFrame($stage)"
}

/** What a person agrees to as a whole. */
internal enum class MergeConsent { FillMissingReading, FileExistingTitles, ChangeHidden, CreateHiddenCategories, HideShownTitles }

internal sealed interface MergeEdit {
    data class Group(val group: PreviewGroup, val isSelected: Boolean) : MergeEdit
    data class Consent(val consent: MergeConsent, val isGiven: Boolean) : MergeEdit
    data class Item(val item: MergeItem, val isAccepted: Boolean) : MergeEdit

    /** Null takes the answer back. */
    data class Category(val category: Int, val choice: CategoryChoice?) : MergeEdit {
        override fun toString() = "Category($category)"
    }
}

/** Each call does nothing once another frame is shown, or when the frame it came from doesn't offer it. */
internal interface MergeActions {
    /** Another target starts with its own questions unanswered. */
    fun answer(answers: MergeAnswers)
    fun showCollections(page: Int)

    /** Reads the collections again, and further back for those that weren't found. */
    fun lookFurther()
    fun compare()

    /** Drops the comparison and all choices but the groups, and returns to the questions. */
    fun reconsider()
    fun change(edit: MergeEdit)
    fun showTitles(page: Int)
    fun showCategories(page: Int)

    /** Null closes them. */
    fun showChapters(title: Int?, page: Int = 0)

    /** Fixes the choices and prepares their import, or looks at the library again when they change nothing. Another choice ends it. */
    fun review()

    /** Imports exactly what was reviewed. */
    fun confirm()

    /** Returns from the review to the choices. */
    fun withdraw()
}

/** A longer name isn't accepted as an answer. */
internal const val LONGEST_NAME = 256
