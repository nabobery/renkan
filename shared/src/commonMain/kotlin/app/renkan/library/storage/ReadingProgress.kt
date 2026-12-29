package app.renkan.library.storage

import kotlin.time.Clock
import kotlin.time.Instant

/** How pages are laid out while reading. [code] is the stored form. */
enum class ReadingMode(internal val code: String) {
    /** Pages follow one another in a single scrolling column. */
    Continuous("continuous"),

    /** One page at a time, turned as a whole. */
    SinglePage("single_page"),

    /** Two pages side by side, turned together. The first page and wide pages are shown alone. */
    TwoPages("two_pages"),
    ;

    internal companion object {
        fun fromCode(code: String): ReadingMode =
            entries.firstOrNull { it.code == code } ?: throw IllegalStateException("Unknown reading mode $code")
    }
}

/** Which way reading advances. [code] is the stored form. A continuous column always reads top to bottom. */
enum class ReadingDirection(internal val code: String) {
    TopToBottom("top_to_bottom"),
    LeftToRight("left_to_right"),
    RightToLeft("right_to_left"),
    ;

    internal companion object {
        fun fromCode(code: String): ReadingDirection =
            entries.firstOrNull { it.code == code } ?: throw IllegalStateException("Unknown reading direction $code")
    }
}

/**
 * How an edition's chapters are laid out when the person chose one for that edition on this device. A continuous
 * column always reads top to bottom. See ADR 0044.
 */
data class ReadingLayout(val mode: ReadingMode, val direction: ReadingDirection) {
    init {
        require(mode != ReadingMode.Continuous || direction == ReadingDirection.TopToBottom) { "A continuous column reads top to bottom." }
    }
}

/**
 * A point in one page of a manifest revision. [offset] is the part of the page, as displayed,
 * that lies above the point, from 0 at its top edge up to but excluding 1 at its bottom edge.
 */
data class PageAnchor(val pageId: PageId, val offset: Double) {
    init {
        require(offset >= 0.0 && offset < 1.0) { "An offset in a page is at least 0 and less than 1." }
    }
}

/** Where the person was reading: the [anchor] at the top of the view, and how the pages were laid out. */
data class ReadingPosition(val anchor: PageAnchor, val mode: ReadingMode, val direction: ReadingDirection)

/**
 * What the library remembers of reading a chapter.
 *
 * [generation] counts how often the chapter's reading state was started over, and is 0 for a
 * chapter never read. Updates carry the generation they started from, so one from before a reset
 * is refused. [position] is the last settled reading position and [furthest] the farthest point
 * reached in reading order. Both refer to pages of [revisionId], and are null until the person
 * moves through the chapter. [completed] says whether the chapter was read to its end in this
 * generation. Reading it again, even from the start, keeps it completed until a reset.
 */
data class ReadingProgress(
    val chapterId: ChapterId,
    val generation: Long,
    val revisionId: ManifestRevisionId?,
    val position: ReadingPosition?,
    val furthest: PageAnchor?,
    val completed: Boolean = false,
)

/**
 * A settled reading [position] in revision [revisionId] of [chapterId], made by a session that
 * started from [generation], and the [furthest] point that session settled at. Both must name
 * pages of that revision. The library keeps the furthest of [furthest], [position] and the
 * furthest point it held, so a session that reads back and forth between saves loses neither.
 * [completed] records that the session read the chapter to its end. An update without it never
 * takes a completion away. [readAt] is when the person was reading, which the chapter's history
 * keeps unless it already holds a later time.
 */
data class ReadingPositionUpdate(
    val chapterId: ChapterId,
    val generation: Long,
    val revisionId: ManifestRevisionId,
    val position: ReadingPosition,
    val furthest: PageAnchor = position.anchor,
    val completed: Boolean = false,
    val readAt: Instant = Clock.System.now(),
)

/**
 * The page of this revision that holds the same image as [page] of another revision: the only
 * page with its digest, or, when several have it, the only one of those that also has its name.
 * A page without a digest, or with a digest this revision lacks or repeats ambiguously, has no
 * match, so neither a name nor a position alone carries reading progress to changed pages.
 */
fun ManifestRevision.pageMatching(page: PageReference): PageReference? {
    val digest = page.contentSha256 ?: return null
    val sameContent = pages.filter { it.contentSha256 == digest }
    return sameContent.singleOrNull() ?: sameContent.singleOrNull { it.entryName == page.entryName }
}

/**
 * [anchor], which refers to a page of [revisions], moved to the matching page of this revision as
 * [pageMatching] finds it, or null when there is none.
 */
fun ManifestRevision.carry(anchor: PageAnchor, revisions: List<ManifestRevision>): PageAnchor? {
    if (pages.any { it.id == anchor.pageId }) return anchor
    val page = revisions.firstNotNullOfOrNull { revision -> revision.pages.firstOrNull { it.id == anchor.pageId } } ?: return null
    return pageMatching(page)?.let { PageAnchor(it.id, anchor.offset) }
}
