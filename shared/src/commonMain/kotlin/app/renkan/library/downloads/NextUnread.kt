package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId

/**
 * What [NextUnread] needs to know of one chapter of a title. [completed] is about the chapter's current
 * generation only, and [claimed] about an imported read claim that is still active.
 */
data class NextUnreadChapter(
    val id: ChapterId,
    val listed: Boolean,
    val completed: Boolean,
    val claimed: Boolean,
    /** A complete copy of the current revision exists on the device, whether or not it is kept. */
    val downloaded: Boolean,
    /** A download request for the chapter exists, in any state. */
    val requested: Boolean,
    val awaitingAccount: Boolean = false,
) {
    val needsDownload: Boolean get() = !downloaded && !requested
    val unread: Boolean get() = listed && !completed && !claimed
}

/** Picks the chapters of one title to download next. */
object NextUnread {
    /**
     * Up to [count] chapters of [chapters] that are unread, in the order given. A chapter already
     * downloaded or requested is skipped and does not count toward [count]. [chapters] is the title's
     * chapter order at the time of the request; earlier unread chapters come before later ones even when
     * a later chapter is completed.
     */
    fun pick(chapters: List<NextUnreadChapter>, count: Int): List<ChapterId> {
        require(count > 0) { "A count must be positive" }
        require(chapters.distinctBy { it.id }.size == chapters.size) { "A chapter is given more than once" }
        return chapters.asSequence()
            .filter { it.unread && it.needsDownload }
            .take(count)
            .map { it.id }
            .toList()
    }
}
