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
        edition: String = "e",
        chapter: String = "$edition-$n",
        position: Int = n,
        state: OfflineCopyState = OfflineCopyState.Complete,
        currentRevision: Boolean = true,
        replacementComplete: Boolean = false,
        kept: Boolean = false,
        bookmarked: Boolean = false,
        read: Boolean = true,
        rereading: Boolean = false,
        open: Boolean = false,
        editionRemoved: Boolean = false,
        eligibleSince: Instant? = since,
    ) = RetentionCopy(
        id(n), EditionId(edition), ChapterId(chapter), position, state, currentRevision, replacementComplete,
        kept, bookmarked, read, rereading, open, editionRemoved, eligibleSince,
    )

    private fun released(retention: Retention, now: Instant, vararg copies: RetentionCopy): List<OfflineCopyId> =
        RetentionPolicy.release(copies.toList(), retention, now)

    /**
     * Copy 1 is changed by [protect]; copies 2 and 3 are plain. Under a delay every plain copy goes; keeping
     * the last one per title keeps copy 3 and releases copy 2.
     */
    private fun assertProtects(protect: (RetentionCopy) -> RetentionCopy) {
        val plain = listOf(copy(1), copy(2), copy(3))
        val changed = listOf(protect(copy(1)), copy(2), copy(3))

        assertEquals(listOf(id(1), id(2), id(3)), RetentionPolicy.release(plain, delay, later))
        assertEquals(listOf(id(2), id(3)), RetentionPolicy.release(changed, delay, later))

        assertEquals(listOf(id(1), id(2)), RetentionPolicy.release(plain, Retention.LastPerTitle(1), later))
        assertEquals(listOf(id(2)), RetentionPolicy.release(changed, Retention.LastPerTitle(1), later))
    }

    @Test
    fun aKeptCopyIsNotReleased() = assertProtects { it.copy(kept = true) }

    @Test
    fun aBookmarkedChapterIsNotReleased() = assertProtects { it.copy(bookmarked = true) }

    @Test
    fun anUnreadChapterIsNotReleased() = assertProtects { it.copy(read = false) }

    @Test
    fun aChapterBeingReadAgainIsNotReleased() = assertProtects { it.copy(rereading = true) }

    @Test
    fun aChapterOpenInTheReaderIsNotReleased() = assertProtects { it.copy(open = true) }

    @Test
    fun aCopyOfARemovedEditionIsNotReleased() = assertProtects { it.copy(editionRemoved = true) }

    @Test
    fun aPartialCopyOfTheCurrentRevisionIsNotReleased() = assertProtects { it.copy(state = OfflineCopyState.Partial) }

    @Test
    fun aCopyAlreadyBeingReleasedIsNotReturnedAgain() = assertProtects { it.copy(state = OfflineCopyState.Releasing) }

    @Test
    fun aDelayReleasesExactlyWhenItEnds() {
        assertEquals(listOf(id(1)), released(delay, since + 1.days, copy(1)))
        assertEquals(emptyList(), released(delay, since + 1.days - 1.milliseconds, copy(1)))
    }

    @Test
    fun aCopyWithNoEligibleTimeIsNotReleasedAfterADelay() {
        assertEquals(emptyList(), released(delay, later, copy(1, eligibleSince = null)))
        assertEquals(listOf(id(1)), released(delay, later, copy(1)))
    }

    @Test
    fun aClockThatWentBackReleasesNothing() {
        assertEquals(emptyList(), released(delay, since - 1.days, copy(1)))
        assertEquals(emptyList(), released(Retention.AfterDelay(1.milliseconds), since - 1.milliseconds, copy(1)))
    }

    @Test
    fun keepingTheLastCopiesKeepsTheLatestInChapterOrder() {
        val copies = arrayOf(copy(1, position = 3), copy(2, position = 1), copy(3, position = 4), copy(4, position = 2))
        assertEquals(listOf(id(2), id(4)), released(Retention.LastPerTitle(2), later, *copies))
    }

    @Test
    fun keepingMoreCopiesThanATitleHasReleasesNone() {
        assertEquals(emptyList(), released(Retention.LastPerTitle(5), later, copy(1), copy(2), copy(3)))
        assertEquals(listOf(id(1)), released(Retention.LastPerTitle(2), later, copy(1), copy(2), copy(3)))
    }

    @Test
    fun protectedCopiesDoNotCountTowardTheLastCopies() {
        val copies = arrayOf(copy(1), copy(2), copy(3, bookmarked = true), copy(4), copy(5, read = false), copy(6))
        assertEquals(listOf(id(1), id(2)), released(Retention.LastPerTitle(2), later, *copies))
    }

    @Test
    fun keepingTheLastCopiesIgnoresTheEligibleTime() {
        val copies = arrayOf(copy(1, eligibleSince = null), copy(2, eligibleSince = later), copy(3))
        assertEquals(listOf(id(1), id(2)), released(Retention.LastPerTitle(1), since, *copies))
    }

    @Test
    fun eachTitleKeepsItsOwnLastCopies() {
        val copies = arrayOf(copy(1, "a"), copy(2, "b"), copy(3, "a"), copy(4, "b"), copy(5, "b"))
        assertEquals(listOf(id(1), id(2), id(4)), released(Retention.LastPerTitle(1), later, *copies))
    }

    @Test
    fun anOldRevisionIsReleasedOnceItsReplacementIsComplete() {
        val waiting = copy(1, chapter = "c", currentRevision = false, replacementComplete = false)
        val replaced = copy(1, chapter = "c", currentRevision = false, replacementComplete = true)
        assertEquals(emptyList(), released(Retention.Off, later, waiting))
        assertEquals(listOf(id(1)), released(Retention.Off, later, replaced))
    }

    @Test
    fun anOldRevisionIsReleasedWhateverTheChapterIsAt() {
        val unread = copy(1, chapter = "c", currentRevision = false, replacementComplete = true, read = false)
        val bookmarked = copy(2, chapter = "d", currentRevision = false, replacementComplete = true, bookmarked = true)
        val rereading = copy(3, chapter = "f", currentRevision = false, replacementComplete = true, rereading = true)
        val partial = copy(4, chapter = "g", currentRevision = false, replacementComplete = true, state = OfflineCopyState.Partial)
        val unknown = copy(5, chapter = "h", currentRevision = false, replacementComplete = true, eligibleSince = null)
        val copies = arrayOf(unread, bookmarked, rereading, partial, unknown)
        assertEquals(listOf(id(1), id(2), id(3), id(4), id(5)), released(Retention.Off, since, *copies))
    }

    @Test
    fun aKeptOldRevisionIsNotReleased() {
        val kept = copy(1, chapter = "c", currentRevision = false, replacementComplete = true, kept = true)
        assertEquals(emptyList(), released(Retention.Off, later, kept))
        assertEquals(emptyList(), released(delay, later, kept))
        assertEquals(emptyList(), released(Retention.LastPerTitle(1), later, kept))
    }

    @Test
    fun anOldRevisionOpenInTheReaderOrOfARemovedEditionIsNotReleased() {
        val open = copy(1, chapter = "c", currentRevision = false, replacementComplete = true, open = true)
        val removed = copy(2, chapter = "d", currentRevision = false, replacementComplete = true, editionRemoved = true)
        val releasing = copy(3, chapter = "f", currentRevision = false, replacementComplete = true, state = OfflineCopyState.Releasing)
        assertEquals(emptyList(), released(Retention.Off, later, open, removed, releasing))
    }

    @Test
    fun anOldRevisionDoesNotCountTowardTheLastCopies() {
        val old = copy(1, chapter = "e-4", position = 4, currentRevision = false, replacementComplete = true)
        val copies = arrayOf(old, copy(2), copy(3), copy(4))
        assertEquals(listOf(id(1), id(2), id(3)), released(Retention.LastPerTitle(1), later, *copies))
    }

    @Test
    fun turnedOffRetentionReleasesNothingElse() {
        val copies = arrayOf(copy(1), copy(2, eligibleSince = since - 365.days), copy(3, currentRevision = false))
        assertEquals(emptyList(), released(Retention.Off, later + 365.days, *copies))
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
    fun inconsistentCopiesAreRejected() {
        assertFailsWith<IllegalArgumentException> { released(delay, later, copy(1), copy(1, chapter = "x", position = 9)) }
        assertFailsWith<IllegalArgumentException> { released(delay, later, copy(1, replacementComplete = true)) }
        assertFailsWith<IllegalArgumentException> { released(delay, later, copy(1, chapter = "c"), copy(2, chapter = "c")) }
        assertFailsWith<IllegalArgumentException> { released(delay, later, copy(1, position = 1), copy(2, position = 1)) }
        assertEquals(listOf(id(1), id(2)), released(delay, later, copy(1, "a", position = 1), copy(2, "b", position = 1)))
    }
}
