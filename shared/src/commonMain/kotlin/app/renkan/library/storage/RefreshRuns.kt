package app.renkan.library.storage

import app.renkan.library.refresh.RefreshCandidate
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/** One run of refreshing the library. IDs grow with each run and are not reused. */
@JvmInline
value class RefreshRunId(val value: Long) {
    init {
        require(value >= 1) { "A refresh run ID is positive." }
    }
}

enum class RefreshTrigger(internal val code: String) {
    Scheduled("scheduled"),
    Manual("manual"),
}

/**
 * What refreshing one title came to, in fixed words that name no title, address or message of a source.
 * Only [Refreshed] stored a listing.
 */
enum class RefreshOutcome(internal val code: String) {
    /** The listing was stored, with or without new chapters. */
    Refreshed("refreshed"),
    SignInNeeded("sign_in_needed"),
    SiteNotApproved("site_not_approved"),

    /** The source, its extension or its repository is missing, or its extension has not passed its trial. */
    SourceUnavailable("source_unavailable"),
    SourceTurnedOff("source_turned_off"),
    RuntimeUnsupported("runtime_unsupported"),

    /** The source answered with an error, did not answer in time, or the network went away. */
    SourceFailed("source_failed"),

    /** The library refused the answer, such as a listing that repeats a chapter key. */
    ListingRefused("listing_refused"),

    /** The title left the library or was excluded while the run went on. */
    Skipped("skipped"),
}

data class RefreshRun(
    val id: RefreshRunId,
    val trigger: RefreshTrigger,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val notified: Boolean,
)

/** [newChapters] counts the chapters the listing added. Every outcome but [RefreshOutcome.Refreshed] adds none. */
data class RefreshResult(val editionId: EditionId, val outcome: RefreshOutcome, val newChapters: Int = 0) {
    init {
        require(newChapters >= 0) { "A count of new chapters is not negative." }
        require(outcome == RefreshOutcome.Refreshed || newChapters == 0) { "Only a refreshed title has new chapters." }
    }
}

/** Refresh runs, their results, excluded titles and opted-in hidden categories, all on this device only. See ADR 0035. */
interface RefreshReader {
    fun unfinishedRun(): RefreshRun?

    fun latestFinishedRun(): RefreshRun?

    /** The results of [run] in the order they were recorded. Empty when the run is gone. */
    fun results(run: RefreshRunId): List<RefreshResult>

    /** The results of [latestFinishedRun], or none. */
    fun latestResults(): List<RefreshResult>

    fun isExcluded(editionId: EditionId): Boolean

    fun exclusions(): Set<EditionId>

    /** Hidden categories whose titles the person lets refresh and its rules include. */
    fun includedHiddenCategories(): Set<CategoryId>

    /**
     * Every edition of a configured source, in the library or not, with what decides whether a run refreshes it,
     * in order of edition ID. Editions of local files and of sources that are no longer configured are left out.
     */
    fun candidates(): List<RefreshCandidate>

    /** What [candidates] says about [editionId], or null when it has no configured source or is missing. */
    fun candidate(editionId: EditionId): RefreshCandidate?
}

interface RefreshWriter : RefreshReader {
    /** Starts a run, or returns the unfinished one unchanged, whatever its trigger, so that a manual refresh joins it. */
    fun beginRun(trigger: RefreshTrigger, at: Instant): RefreshRun

    /**
     * Stores one title's result in [run]. A title already recorded in the run keeps its first result, and
     * this returns false. A title that is removed or not added can only be [RefreshOutcome.Skipped].
     *
     * @throws LibraryStaleStateException when the run is missing or finished, the edition is missing, or a
     *   title outside the library gets an outcome other than [RefreshOutcome.Skipped].
     */
    fun record(run: RefreshRunId, result: RefreshResult): Boolean

    /**
     * Finishes [run] at [at], or at its start when the clock went back, and deletes every other finished run with
     * its results. A run the person started is notified as it finishes, since its results are on screen. Returns
     * false, changing nothing, when the run was already finished.
     *
     * @throws LibraryStaleStateException when the run is missing.
     */
    fun finishRun(run: RefreshRunId, at: Instant): Boolean

    /**
     * Records that the notice of [run] was posted. Returns false when the run is not finished or was already
     * notified.
     *
     * @throws LibraryStaleStateException when the run is missing.
     */
    fun markNotified(run: RefreshRunId): Boolean

    /**
     * Leaves the edition out of refreshing, or with false takes it back. Removing the edition keeps its exclusion.
     *
     * @throws LibraryStaleStateException when excluding an edition that is missing or not in the library.
     */
    fun setExcluded(editionId: EditionId, excluded: Boolean)

    /**
     * Lets refresh and its rules include the titles of a hidden category, or with false stops it. A title of
     * several hidden categories is included only when all of them are. Deleting the category deletes its choice.
     *
     * @throws LibraryStaleStateException when including a category that is missing or not hidden.
     */
    fun setHiddenCategoryIncluded(categoryId: CategoryId, included: Boolean)
}
