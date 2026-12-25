package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState
import kotlin.time.Duration
import kotlin.time.Instant

/** How long this device keeps downloaded copies of the current revisions of chapters the person has read. */
sealed interface Retention {
    /** Copies of current revisions stay until the person releases them. */
    data object Off : Retention

    /** A copy goes once it has been eligible for [delay]. */
    data class AfterDelay(val delay: Duration) : Retention {
        init {
            require(delay.isPositive() && delay.isFinite()) { "A delay must be positive and finite" }
        }
    }

    /** Each title keeps the copies of its [count] eligible chapters furthest in chapter order. */
    data class LastPerTitle(val count: Int) : Retention {
        init {
            require(count > 0) { "A count must be positive" }
        }
    }
}

/** A title's downloaded chapters. [chapters] is the title's chapter order, earliest first. */
data class RetentionTitle(val edition: EditionId, val removed: Boolean, val chapters: List<RetentionChapter>)

/** What [RetentionPolicy] needs to know of one chapter and its downloaded copies. */
data class RetentionChapter(
    val id: ChapterId,
    val bookmarked: Boolean,
    /**
     * The chapter was completed in its current generation. An imported read claim alone does not count, so a
     * chapter with only such a claim is unread here.
     */
    val read: Boolean,
    /** The person opened the chapter again after completing it. */
    val rereading: Boolean,
    /** The reader has the chapter open now. */
    val open: Boolean,
    val copies: List<RetentionCopy>,
)

data class RetentionCopy(
    val id: OfflineCopyId,
    val state: OfflineCopyState,
    /** The copy is of the chapter's current revision. */
    val currentRevision: Boolean,
    val kept: Boolean,
    /** When the copy became eligible to go after a delay, or null when it is not eligible or that is not known. */
    val eligibleSince: Instant?,
)

/** Decides which downloaded copies to release. */
object RetentionPolicy {
    /**
     * The copies of [titles] to release now, in the order given. A copy of an older revision goes once the
     * chapter's current copy is complete, whatever [retention] is. Copies already being released are not returned.
     */
    fun release(titles: List<RetentionTitle>, retention: Retention, now: Instant): List<OfflineCopyId> {
        val chapters = titles.flatMap { it.chapters }
        val copies = chapters.flatMap { it.copies }
        require(titles.distinctBy { it.edition }.size == titles.size) { "A title is given more than once" }
        require(chapters.distinctBy { it.id }.size == chapters.size) { "A chapter is given more than once" }
        require(copies.distinctBy { it.id }.size == copies.size) { "A copy is given more than once" }
        require(chapters.all { chapter -> chapter.copies.count { it.currentRevision } <= 1 }) { "A chapter has more than one current copy" }

        val released = HashSet<OfflineCopyId>()
        for (title in titles) {
            if (title.removed) continue
            val eligible = ArrayList<RetentionCopy>()
            for (chapter in title.chapters) {
                if (chapter.open) continue
                val current = chapter.copies.firstOrNull { it.currentRevision }
                if (current != null && current.state == OfflineCopyState.Complete) {
                    chapter.copies.filter { it.replaceable() }.mapTo(released) { it.id }
                    if (!current.kept && chapter.read && !chapter.bookmarked && !chapter.rereading) eligible += current
                }
            }
            released += when (retention) {
                Retention.Off -> emptyList<RetentionCopy>()
                is Retention.AfterDelay -> eligible.filter { copy -> copy.eligibleSince?.let { now - it >= retention.delay } == true }
                is Retention.LastPerTitle -> eligible.dropLast(retention.count)
            }.map { it.id }
        }
        return copies.map { it.id }.filter { it in released }
    }

    private fun RetentionCopy.replaceable() = !currentRevision && state != OfflineCopyState.Releasing && !kept
}
