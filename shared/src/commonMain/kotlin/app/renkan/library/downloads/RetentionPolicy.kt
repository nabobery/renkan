package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState
import kotlin.time.Duration
import kotlin.time.Instant

/** How long this device keeps downloaded copies of chapters the person has read. */
sealed interface Retention {
    /** Copies stay until the person releases them. */
    data object Off : Retention

    /** A copy goes once it has been eligible for [delay]. */
    data class AfterDelay(val delay: Duration) : Retention {
        init {
            require(delay.isPositive() && delay.isFinite()) { "A delay must be positive and finite" }
        }
    }

    /** Each title keeps the copies of its [count] latest eligible chapters in chapter order. */
    data class LastPerTitle(val count: Int) : Retention {
        init {
            require(count > 0) { "A count must be positive" }
        }
    }
}

/**
 * What [RetentionPolicy] needs to know of one downloaded copy. [read] is about the chapter's current
 * generation only, and [rereading] says the person opened it again after completing it. [position] is the
 * chapter's place in its title's chapter order, later chapters higher.
 */
data class RetentionCopy(
    val id: OfflineCopyId,
    val edition: EditionId,
    val chapterId: ChapterId,
    val position: Int,
    val state: OfflineCopyState,
    /** The copy is of the chapter's current revision. */
    val currentRevision: Boolean,
    /** For a copy of an older revision: the copy of the chapter's current revision is complete. */
    val replacementComplete: Boolean,
    val kept: Boolean,
    val bookmarked: Boolean,
    val read: Boolean,
    val rereading: Boolean,
    /** The reader has the chapter open now. */
    val open: Boolean,
    val editionRemoved: Boolean,
    /** When the copy became eligible to go after a delay, or null when it is not eligible or that is not known. */
    val eligibleSince: Instant?,
) {
    init {
        require(!(currentRevision && replacementComplete)) { "Only a copy of an older revision has a replacement" }
    }
}

/** Decides which downloaded copies to release. */
object RetentionPolicy {
    /**
     * The copies of [copies] to release now, in the order given. A copy of an older revision goes once its
     * replacement is complete, whatever [retention] is. Copies already being released are not returned.
     */
    fun release(copies: List<RetentionCopy>, retention: Retention, now: Instant): List<OfflineCopyId> {
        require(copies.distinctBy { it.id }.size == copies.size) { "A copy is given more than once" }
        val current = copies.filter { it.currentRevision }
        require(current.distinctBy { it.chapterId }.size == current.size) { "A chapter has more than one current copy" }
        require(current.distinctBy { it.edition to it.position }.size == current.size) { "Two chapters of a title share a position" }

        val eligible = current.filter { it.mayGo() && it.state == OfflineCopyState.Complete && it.read && !it.bookmarked && !it.rereading }
        val replaced = copies.filter { !it.currentRevision && it.replacementComplete && it.mayGo() }
        val expired = when (retention) {
            Retention.Off -> emptyList()
            is Retention.AfterDelay -> eligible.filter { copy -> copy.eligibleSince?.let { now - it >= retention.delay } == true }
            is Retention.LastPerTitle -> eligible.groupBy { it.edition }.values.flatMap { title ->
                title.sortedByDescending { it.position }.drop(retention.count)
            }
        }
        val released = (replaced + expired).mapTo(HashSet()) { it.id }
        return copies.map { it.id }.filter { it in released }
    }

    private fun RetentionCopy.mayGo() = state != OfflineCopyState.Releasing && !kept && !open && !editionRemoved
}
