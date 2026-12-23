package app.renkan.backup

import kotlinx.coroutines.flow.StateFlow

/** Shown before paths can be included. Without them no title can be written. */
const val EXPORT_PATHS_WARNING = "Title and chapter paths may contain private text. Anyone with the file can read it."

/** Shown before notes can be included. */
const val EXPORT_NOTES_WARNING = "Notes may contain private text. Anyone with the file can read them."

/** Shown before saved searches can be included. */
const val EXPORT_SEARCHES_WARNING = "Saved searches may contain private text. Anyone with the file can read them."

/** Shown while categories are included. */
const val EXPORT_CATEGORIES_NOTE = "Importing category assignments may replace a title's existing category assignments in the other app."

/** Shown, and acknowledged, before a file for Komikku is prepared. Renkan cannot check the destination. */
const val KOMIKKU_FRESH_LIBRARY_WARNING = "Use this file only with a fresh Komikku library. Restoring it can overwrite dates, move your reading " +
    "position backwards and replace category assignments. Even if your favorites are empty, Komikku can still match titles outside your favorites."

/** Shown, and acknowledged, before a file for Aidoku is prepared. Renkan cannot check the destination. */
const val AIDOKU_RESTORE_WARNING = "Restoring this file in Aidoku replaces its library, categories, chapters and history. Its titles have no " +
    "source in Aidoku and can't update."

/** The app a file is written for. Each one says which choices and warnings apply to it. */
sealed interface ExportTarget {
    /** The app and version the file was checked with. */
    val app: String

    val fileExtension: String

    val savesNotes: Boolean

    val savesSearches: Boolean

    /** Acknowledged before a file is prepared, when there is one. */
    val warning: String?

    data object Mihon : ExportTarget {
        override val app = "Mihon 0.21.3"
        override val fileExtension = "tachibk"
        override val savesNotes = true
        override val savesSearches = false
        override val warning: String? = null
    }

    data object Komikku : ExportTarget {
        override val app = "Komikku 1.14.2"
        override val fileExtension = "tachibk"
        override val savesNotes = true
        override val savesSearches = true
        override val warning = KOMIKKU_FRESH_LIBRARY_WARNING
    }

    data object Aidoku : ExportTarget {
        override val app = "Aidoku 0.9.1"
        override val fileExtension = "aib"
        override val savesNotes = false
        override val savesSearches = false
        override val warning = AIDOKU_RESTORE_WARNING
    }

    companion object {
        val all: List<ExportTarget> = listOf(Mihon, Komikku, Aidoku)

        /** The apps of [all], as a sentence lists them. */
        val apps: String = all.map { it.app }.let { apps -> apps.dropLast(1).joinToString(", ") + " or " + apps.last() }
    }
}

/** What a file is made from: the titles added from sources, or one collection imported from an Android backup. */
sealed interface ExportSource {
    data object Library : ExportSource

    /** [number] follows the order of first imports and never changes. */
    data class Collection(val number: Int, val firstImported: Moment) : ExportSource
}

/**
 * Everything a file is prepared with. Each agreement is separate and off by default. Without [paths] no title can be
 * written, and a target with a [ExportTarget.warning] needs [acknowledged] too.
 */
data class ExportRequest(
    val source: ExportSource,
    val target: ExportTarget,
    val categories: Boolean = true,
    val paths: Boolean = false,
    val notes: Boolean = false,
    val searches: Boolean = false,
    val acknowledged: Boolean = false,
)

/**
 * What the file prepared for [request] holds. [titlesLeftOut] counts titles that are removed, hidden, or can't be
 * written safely. [datesAtRisk] counts titles whose stored add date the target can take over a newer one.
 */
data class ExportReview(
    val request: ExportRequest,
    val titles: Int,
    val chapters: Int,
    val titlesLeftOut: Int,
    val searches: Int,
    val searchesLeftOut: Int,
    val datesAtRisk: Int,
)

sealed interface ExportStep {
    data object Idle : ExportStep
    data object Reading : ExportStep

    /** Saving writes exactly this, or is refused as [ExportProblem.Changed]. */
    data class Reviewed(val review: ExportReview) : ExportStep

    data class Saving(val review: ExportReview) : ExportStep
    data class Saved(val review: ExportReview) : ExportStep
    data class Refused(val problem: ExportProblem) : ExportStep
}

/** Why a file was not prepared or saved. None names a file, a folder or what the library holds. */
enum class ExportProblem {
    NeedsPathAgreement,
    NeedsAcknowledgement,

    /** No title can be written with these choices. */
    NothingToExport,

    /** The library is larger than an export can hold on this device. Nothing was written. */
    TooLarge,

    /** Other work is using the memory an export needs. */
    CapacityUnavailable,

    /** The library changed, or other work started, after the review. Nothing was written. */
    Changed,

    /** The file can't be written there. Any earlier file of that name was left alone. */
    LostAccess,

    /** The chosen name belongs to something other than a backup of this kind, which was left alone. */
    NotABackup,

    /** The file read back differently from what was written, so it was not saved. */
    Invalid,
    Failed,
}

/** [sources] has the library first, then the collections. */
data class ExportState(
    val loaded: Boolean = false,
    val sources: List<ExportSource> = emptyList(),
    val step: ExportStep = ExportStep.Idle,
)

/**
 * Writes a file another app can restore, from the library or one collection, to a place the person chooses. A file is
 * staged next to that place and checked before it replaces anything there.
 */
interface BackupExports {
    val state: StateFlow<ExportState>

    /** The most chapters one export for [target] holds. A larger library is refused before anything is written. */
    fun chapterLimit(target: ExportTarget): Int

    /** Looks for the collections a file can be made from. */
    fun findSources()

    /** Prepares a file for [request] and counts what it holds, without writing anything. */
    fun review(request: ExportRequest)

    /**
     * Asks where to save the reviewed file, checks that the library still gives exactly what was reviewed, and saves
     * it. Ignored unless a review is shown.
     */
    fun save()

    /** Stops reading or saving. A file being saved is removed, and any earlier file of that name is left alone. */
    fun cancel()

    /** Forgets the review or result shown. */
    fun dismiss()
}
