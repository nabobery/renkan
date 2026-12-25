package app.renkan.library.downloads

import app.renkan.library.storage.ChapterId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NextUnreadTest {

    private fun chapter(
        id: String,
        listed: Boolean = true,
        completed: Boolean = false,
        claimed: Boolean = false,
        downloaded: Boolean = false,
        requested: Boolean = false,
    ) = NextUnreadChapter(ChapterId(id), listed, completed, claimed, downloaded, requested)

    private fun pick(count: Int, vararg chapters: NextUnreadChapter): List<String> =
        NextUnread.pick(chapters.toList(), count).map { it.value }

    @Test
    fun earlierGapsArePickedBeforeLaterChapters() {
        val picked = pick(
            3,
            chapter("1", completed = true),
            chapter("2"),
            chapter("3", completed = true),
            chapter("4"),
            chapter("5", completed = true),
            chapter("6"),
            chapter("7"),
        )
        assertEquals(listOf("2", "4", "6"), picked)
    }

    @Test
    fun aChapterCompletedOnlyInAnEarlierGenerationIsUnread() {
        val picked = pick(5, chapter("reset"), chapter("read", completed = true), chapter("never"))
        assertEquals(listOf("reset", "never"), picked)
    }

    @Test
    fun unlistedChaptersAreNeverPickedAndRelistedOnesAre() {
        val unlisted = pick(5, chapter("1", listed = false), chapter("2"), chapter("3", listed = false))
        assertEquals(listOf("2"), unlisted)

        val relisted = pick(5, chapter("1"), chapter("2"), chapter("3"))
        assertEquals(listOf("1", "2", "3"), relisted)
    }

    @Test
    fun decimalChaptersFollowTheGivenOrder() {
        val picked = pick(3, chapter("42"), chapter("42.5"), chapter("43"), chapter("44"))
        assertEquals(listOf("42", "42.5", "43"), picked)
    }

    @Test
    fun theGivenOrderWinsOverChapterNumbers() {
        val picked = pick(3, chapter("10"), chapter("9"), chapter("11"), chapter("2"))
        assertEquals(listOf("10", "9", "11"), picked)
    }

    @Test
    fun eachTranslationOfANumberCountsSeparately() {
        val picked = pick(1, chapter("42-en", completed = true), chapter("42-es"), chapter("43-en"))
        assertEquals(listOf("42-es"), picked)

        val both = pick(2, chapter("42-en"), chapter("42-es"), chapter("43-en"))
        assertEquals(listOf("42-en", "42-es"), both)
    }

    @Test
    fun withNoCompletedChapterSelectionStartsAtTheFirst() {
        val picked = pick(5, *(1..12).map { chapter("$it") }.toTypedArray())
        assertEquals(listOf("1", "2", "3", "4", "5"), picked)
    }

    @Test
    fun downloadedAndRequestedChaptersDoNotCountTowardTheNumber() {
        val picked = pick(
            3,
            chapter("1", completed = true),
            chapter("2", downloaded = true),
            chapter("3"),
            chapter("4", requested = true),
            chapter("5", downloaded = true, requested = true),
            chapter("6"),
            chapter("7", requested = true),
            chapter("8"),
            chapter("9"),
        )
        assertEquals(listOf("3", "6", "8"), picked)
    }

    @Test
    fun allRequestedPicksNothing() {
        val picked = pick(5, chapter("1", requested = true), chapter("2", requested = true), chapter("3", requested = true))
        assertEquals(emptyList<String>(), picked)
    }

    @Test
    fun chaptersWithOnlyAnImportedReadClaimAreSkipped() {
        val picked = pick(2, chapter("1", claimed = true), chapter("2"), chapter("3", claimed = true), chapter("4"))
        assertEquals(listOf("2", "4"), picked)
    }

    @Test
    fun askingForMoreThanIsAvailableGivesWhatThereIs() {
        val picked = pick(10, chapter("1"), chapter("2", completed = true), chapter("3"))
        assertEquals(listOf("1", "3"), picked)
    }

    @Test
    fun anEmptyListPicksNothing() {
        assertEquals(emptyList<String>(), pick(1))
    }

    @Test
    fun everythingCompletedPicksNothing() {
        val picked = pick(10, chapter("1", completed = true), chapter("2", completed = true))
        assertEquals(emptyList<String>(), picked)
    }

    @Test
    fun theOfferedCountsAreHonoured() {
        val chapters = (1..20).map { chapter("$it") }.toTypedArray()
        for (count in listOf(1, 5, 10)) assertEquals(count, pick(count, *chapters).size, "count $count")
    }

    @Test
    fun aCountBelowOneIsRejected() {
        for (count in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException>("count $count") { pick(count, chapter("1")) }
        }
    }

    @Test
    fun aChapterGivenTwiceIsRejected() {
        assertFailsWith<IllegalArgumentException> { pick(2, chapter("1"), chapter("2"), chapter("1")) }
    }
}
