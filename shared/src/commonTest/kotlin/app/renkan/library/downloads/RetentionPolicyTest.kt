package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class RetentionPolicyTest {

    private val since = Instant.fromEpochMilliseconds(1_800_000_000_000)
    private val delay = Retention.AfterDelay(1.days)
    private val later = since + 2.days

    private fun id(n: Int) = OfflineCopyId("00000000-0000-0000-0000-" + n.toString().padStart(12, '0'))

    private fun copy(
        n: Int,
        state: OfflineCopyState = OfflineCopyState.Complete,
        currentRevision: Boolean = true,
        kept: Boolean = false,
        eligibleSince: Instant? = since,
    ) = RetentionCopy(id(n), state, currentRevision, kept, eligibleSince)

    private fun old(n: Int, state: OfflineCopyState = OfflineCopyState.Complete, kept: Boolean = false) =
        copy(n, state, currentRevision = false, kept = kept, eligibleSince = null)

    private fun chapter(
        n: Int,
        bookmarked: Boolean = false,
        read: Boolean = true,
        rereading: Boolean = false,
        open: Boolean = false,
        copies: List<RetentionCopy> = listOf(copy(n)),
    ) = RetentionChapter(ChapterId("c$n"), bookmarked, read, rereading, open, copies)

    private fun title(vararg chapters: RetentionChapter, edition: String = "e", removed: Boolean = false) =
        RetentionTitle(EditionId(edition), removed, chapters.toList())

    private fun released(retention: Retention, now: Instant, vararg titles: RetentionTitle): List<OfflineCopyId> =
        RetentionPolicy.release(titles.toList(), retention, now)

    /**
     * Chapter 1 is [protected]; chapters 2 and 3 are plain. Under a delay every plain copy goes; keeping the
     * last one per title keeps chapter 3 and releases chapter 2.
     */
    private fun assertProtects(protected: RetentionChapter) {
        val plain = title(chapter(1), chapter(2), chapter(3))
        val changed = title(protected, chapter(2), chapter(3))

        assertEquals(listOf(id(1), id(2), id(3)), released(delay, later, plain))
        assertEquals(listOf(id(2), id(3)), released(delay, later, changed))

        assertEquals(listOf(id(1), id(2)), released(Retention.LastPerTitle(1), later, plain))
        assertEquals(listOf(id(2)), released(Retention.LastPerTitle(1), later, changed))
    }

    @Test
    fun aKeptCopyIsNotReleased() = assertProtects(chapter(1, copies = listOf(copy(1, kept = true))))

    @Test
    fun aBookmarkedChapterIsNotReleased() = assertProtects(chapter(1, bookmarked = true))

    @Test
    fun anUnreadChapterIsNotReleased() = assertProtects(chapter(1, read = false))

    @Test
    fun aChapterBeingReadAgainIsNotReleased() = assertProtects(chapter(1, rereading = true))

    @Test
    fun aChapterOpenInTheReaderIsNotReleased() = assertProtects(chapter(1, open = true))

    @Test
    fun aPartialCopyOfTheCurrentRevisionIsNotReleased() =
        assertProtects(chapter(1, copies = listOf(copy(1, OfflineCopyState.Partial))))

    @Test
    fun aCopyAlreadyBeingReleasedIsNotReturnedAgain() =
        assertProtects(chapter(1, copies = listOf(copy(1, OfflineCopyState.Releasing))))

    @Test
    fun aRemovedEditionKeepsAllItsCopiesWhileAnotherEditionLoses() {
        fun library(removed: Boolean) = arrayOf(
            title(chapter(1), chapter(2, copies = listOf(old(12), copy(2))), edition = "a", removed = removed),
            title(chapter(3), chapter(4), edition = "b"),
        )
        assertEquals(listOf(id(3), id(4)), released(delay, later, *library(removed = true)))
        assertEquals(listOf(id(1), id(12), id(2), id(3), id(4)), released(delay, later, *library(removed = false)))

        assertEquals(listOf(id(3)), released(Retention.LastPerTitle(1), later, *library(removed = true)))
        assertEquals(listOf(id(1), id(12), id(3)), released(Retention.LastPerTitle(1), later, *library(removed = false)))
    }

    @Test
    fun aDelayReleasesExactlyWhenItEnds() {
        assertEquals(listOf(id(1)), released(delay, since + 1.days, title(chapter(1))))
        assertEquals(emptyList(), released(delay, since + 1.days - 1.milliseconds, title(chapter(1))))
    }

    @Test
    fun aCopyWithNoEligibleTimeIsNotReleasedAfterADelay() {
        val unknown = chapter(1, copies = listOf(copy(1, eligibleSince = null)))
        assertEquals(emptyList(), released(delay, later, title(unknown)))
        assertEquals(listOf(id(1)), released(delay, later, title(chapter(1))))
    }

    @Test
    fun aClockThatWentBackReleasesNothing() {
        assertEquals(listOf(id(1)), released(delay, since + 1.days, title(chapter(1))))
        assertEquals(emptyList(), released(delay, since - 1.days, title(chapter(1))))
        val short = Retention.AfterDelay(1.milliseconds)
        assertEquals(emptyList(), released(short, since - 1.milliseconds, title(chapter(1))))
        assertEquals(listOf(id(1)), released(short, since + 1.milliseconds, title(chapter(1))))
    }

    @Test
    fun keepingTheLastCopiesKeepsTheLatestInTheGivenChapterOrder() {
        val inOrder = title(chapter(1), chapter(2), chapter(3), chapter(4))
        val reordered = title(chapter(3), chapter(1), chapter(4), chapter(2))
        assertEquals(listOf(id(1), id(2)), released(Retention.LastPerTitle(2), later, inOrder))
        assertEquals(listOf(id(3), id(1)), released(Retention.LastPerTitle(2), later, reordered))
    }

    @Test
    fun keepingMoreCopiesThanATitleHasReleasesNone() {
        val copies = title(chapter(1), chapter(2), chapter(3))
        assertEquals(emptyList(), released(Retention.LastPerTitle(5), later, copies))
        assertEquals(listOf(id(1)), released(Retention.LastPerTitle(2), later, copies))
    }

    @Test
    fun protectedCopiesDoNotCountTowardTheLastCopies() {
        val copies = title(chapter(1), chapter(2), chapter(3, bookmarked = true), chapter(4), chapter(5, read = false), chapter(6))
        assertEquals(listOf(id(1), id(2)), released(Retention.LastPerTitle(2), later, copies))
    }

    @Test
    fun keepingTheLastCopiesIgnoresTheEligibleTime() {
        val copies = title(
            chapter(1, copies = listOf(copy(1, eligibleSince = null))),
            chapter(2, copies = listOf(copy(2, eligibleSince = later))),
            chapter(3),
        )
        assertEquals(listOf(id(1), id(2)), released(Retention.LastPerTitle(1), since, copies))
    }

    @Test
    fun eachTitleKeepsItsOwnLastCopies() {
        val a = title(chapter(1), chapter(3), edition = "a")
        val b = title(chapter(2), chapter(4), chapter(5), edition = "b")
        assertEquals(listOf(id(1), id(2), id(4)), released(Retention.LastPerTitle(1), later, a, b))
    }

    @Test
    fun anOldRevisionIsReleasedOnceItsReplacementIsComplete() {
        val unread = title(chapter(1, read = false, copies = listOf(old(11), copy(1))))
        val read = title(chapter(1, copies = listOf(old(11), copy(1))))
        assertEquals(listOf(id(11)), released(Retention.Off, later, unread))
        assertEquals(listOf(id(11)), released(delay, later, unread))
        assertEquals(listOf(id(11), id(1)), released(delay, later, read))
        assertEquals(listOf(id(11)), released(Retention.LastPerTitle(1), later, read))
    }

    @Test
    fun anOldRevisionStaysWhileItsReplacementIsPartial() {
        val partial = title(chapter(1, copies = listOf(old(11), copy(1, OfflineCopyState.Partial))))
        val complete = title(chapter(1, copies = listOf(old(11), copy(1, OfflineCopyState.Complete))))
        assertEquals(emptyList(), released(Retention.Off, later, partial))
        assertEquals(listOf(id(11)), released(Retention.Off, later, complete))
    }

    @Test
    fun anOldRevisionStaysWhileItsReplacementIsBeingReleased() {
        val releasing = title(chapter(1, copies = listOf(old(11), copy(1, OfflineCopyState.Releasing))))
        val complete = title(chapter(1, copies = listOf(old(11), copy(1, OfflineCopyState.Complete))))
        assertEquals(emptyList(), released(Retention.Off, later, releasing))
        assertEquals(listOf(id(11)), released(Retention.Off, later, complete))
    }

    @Test
    fun anOldRevisionWithNoCurrentCopyStays() {
        assertEquals(emptyList(), released(Retention.Off, later, title(chapter(1, copies = listOf(old(11))))))
        assertEquals(listOf(id(11)), released(Retention.Off, later, title(chapter(1, copies = listOf(old(11), copy(1))))))
    }

    @Test
    fun anOldRevisionIsReleasedWhateverTheChapterIsAt() {
        val copies = title(
            chapter(1, read = false, copies = listOf(old(11), copy(1))),
            chapter(2, bookmarked = true, copies = listOf(old(12), copy(2))),
            chapter(3, rereading = true, copies = listOf(old(13), copy(3))),
            chapter(4, read = false, copies = listOf(old(14, OfflineCopyState.Partial), copy(4))),
        )
        assertEquals(listOf(id(11), id(12), id(13), id(14)), released(Retention.Off, since, copies))
    }

    @Test
    fun aKeptOldRevisionIsNotReleased() {
        val kept = title(chapter(1, read = false, copies = listOf(old(11, kept = true), copy(1))))
        val unkept = title(chapter(1, read = false, copies = listOf(old(11), copy(1))))
        assertEquals(listOf(id(11)), released(Retention.Off, later, unkept))
        assertEquals(listOf(id(11)), released(delay, later, unkept))
        assertEquals(listOf(id(11)), released(Retention.LastPerTitle(1), later, unkept))
        assertEquals(emptyList(), released(Retention.Off, later, kept))
        assertEquals(emptyList(), released(delay, later, kept))
        assertEquals(emptyList(), released(Retention.LastPerTitle(1), later, kept))
    }

    @Test
    fun anOldRevisionOfAnOpenChapterStays() {
        val open = title(chapter(1, read = false, open = true, copies = listOf(old(11), copy(1))))
        val closed = title(chapter(1, read = false, open = false, copies = listOf(old(11), copy(1))))
        assertEquals(emptyList(), released(Retention.Off, later, open))
        assertEquals(listOf(id(11)), released(Retention.Off, later, closed))
    }

    @Test
    fun anOldRevisionAlreadyBeingReleasedIsNotReturnedAgain() {
        val releasing = title(chapter(1, read = false, copies = listOf(old(11, OfflineCopyState.Releasing), copy(1))))
        assertEquals(emptyList(), released(Retention.Off, later, releasing))
        assertEquals(listOf(id(11)), released(Retention.Off, later, title(chapter(1, read = false, copies = listOf(old(11), copy(1))))))
    }

    @Test
    fun anOldRevisionDoesNotCountTowardTheLastCopies() {
        val copies = title(chapter(1), chapter(2), chapter(3), chapter(4, copies = listOf(old(14), copy(4))))
        assertEquals(listOf(id(1), id(2), id(3), id(14)), released(Retention.LastPerTitle(1), later, copies))
        assertEquals(listOf(id(1), id(2), id(14)), released(Retention.LastPerTitle(2), later, copies))
    }

    @Test
    fun turnedOffRetentionReleasesNothingElse() {
        val copies = title(
            chapter(1),
            chapter(2, copies = listOf(copy(2, eligibleSince = since - 365.days))),
            chapter(3, copies = listOf(old(13))),
        )
        assertEquals(emptyList(), released(Retention.Off, later + 365.days, copies))
        assertEquals(listOf(id(1), id(2)), released(delay, later + 365.days, copies))
    }

    @Test
    fun invalidSettingsAreRejected() {
        assertFailsWith<IllegalArgumentException> { Retention.AfterDelay(Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { Retention.AfterDelay((-1).days) }
        assertFailsWith<IllegalArgumentException> { Retention.AfterDelay(Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { Retention.LastPerTitle(0) }
        assertFailsWith<IllegalArgumentException> { Retention.LastPerTitle(-1) }
        Retention.AfterDelay(1.milliseconds)
        Retention.LastPerTitle(1)
    }

    @Test
    fun inconsistentLibrariesAreRejected() {
        assertFailsWith<IllegalArgumentException> {
            released(delay, later, title(chapter(1), chapter(2, copies = listOf(copy(1)))))
        }
        assertFailsWith<IllegalArgumentException> {
            released(delay, later, title(chapter(1, copies = listOf(copy(1), copy(2)))))
        }
        assertFailsWith<IllegalArgumentException> {
            released(delay, later, title(chapter(1), edition = "a"), title(chapter(1, copies = listOf(copy(2))), edition = "b"))
        }
        assertFailsWith<IllegalArgumentException> {
            released(delay, later, title(chapter(1), edition = "a"), title(chapter(2), edition = "a"))
        }
        assertEquals(
            listOf(id(1), id(2)),
            released(delay, later, title(chapter(1), edition = "a"), title(chapter(2), edition = "b")),
        )
    }
}
