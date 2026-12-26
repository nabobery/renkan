package app.renkan.library.refresh

import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RefreshOutcome
import app.renkan.library.storage.RefreshOutcome.ListingRefused
import app.renkan.library.storage.RefreshOutcome.Refreshed
import app.renkan.library.storage.RefreshOutcome.RuntimeUnsupported
import app.renkan.library.storage.RefreshOutcome.SignInNeeded
import app.renkan.library.storage.RefreshOutcome.SiteNotApproved
import app.renkan.library.storage.RefreshOutcome.Skipped
import app.renkan.library.storage.RefreshOutcome.SourceFailed
import app.renkan.library.storage.RefreshOutcome.SourceTurnedOff
import app.renkan.library.storage.RefreshOutcome.SourceUnavailable
import app.renkan.library.storage.RefreshResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RefreshNoticeTest {
    private var next = 0

    private fun result(outcome: RefreshOutcome, newChapters: Int = 0, id: String = "edition-${next++}") =
        RefreshResult(EditionId(id), outcome, newChapters)

    private fun notice(vararg results: RefreshResult, hidden: Set<EditionId> = emptySet()) = refreshNotice(results.toList(), hidden)

    @Test
    fun aRunWithNothingNewAndNothingWrongShowsNothing() {
        assertNull(notice())
        assertNull(notice(result(Refreshed), result(Refreshed), result(Skipped), result(SourceTurnedOff)))
    }

    @Test
    fun newChaptersAreCountedWithTheTitlesTheyAreIn() {
        assertEquals(RefreshNotice("Library refreshed", "1 new chapter in 1 title"), notice(result(Refreshed, 1)))
        assertEquals(RefreshNotice("Library refreshed", "2 new chapters in 1 title"), notice(result(Refreshed, 2), result(Refreshed)))
        assertEquals(
            RefreshNotice("Library refreshed", "12 new chapters in 4 titles"),
            notice(result(Refreshed, 3), result(Refreshed, 3), result(Refreshed, 5), result(Refreshed, 1), result(Refreshed, 0)),
        )
    }

    @Test
    fun eachOutcomeIsToldOrLeftOut() {
        val told = mapOf(
            SignInNeeded to ("1 title requires sign-in" to "2 titles require sign-in"),
            SiteNotApproved to ("1 title requires website approval" to "2 titles require website approval"),
            SourceUnavailable to ("1 title could not be refreshed" to "2 titles could not be refreshed"),
            RuntimeUnsupported to ("1 title could not be refreshed" to "2 titles could not be refreshed"),
            SourceFailed to ("1 title could not be refreshed" to "2 titles could not be refreshed"),
            ListingRefused to ("1 title could not be refreshed" to "2 titles could not be refreshed"),
        )
        val silent = setOf(Refreshed, Skipped, SourceTurnedOff)
        assertEquals(RefreshOutcome.entries.toSet(), told.keys + silent)
        for ((outcome, texts) in told) {
            assertEquals(RefreshNotice("Library not fully refreshed", texts.first), notice(result(outcome)), "$outcome")
            assertEquals(
                RefreshNotice("Library not fully refreshed", texts.second),
                notice(result(outcome), result(outcome)),
                "$outcome",
            )
        }
        for (outcome in silent) {
            assertNull(notice(result(outcome)), "$outcome")
        }
    }

    @Test
    fun outcomesThatCouldNotRefreshAreCountedTogether() {
        assertEquals(
            "4 titles could not be refreshed",
            notice(result(SourceUnavailable), result(RuntimeUnsupported), result(SourceFailed), result(ListingRefused))?.text,
        )
    }

    @Test
    fun newChaptersComeFirstThenSigningInThenWebsitesThenFailures() {
        val notice = notice(
            result(SourceFailed),
            result(SiteNotApproved),
            result(SignInNeeded),
            result(SignInNeeded),
            result(Refreshed, 12),
            result(Skipped),
        )
        assertEquals(
            RefreshNotice(
                "Library refreshed",
                "12 new chapters in 1 title, 2 titles require sign-in, 1 title requires website approval, 1 title could not be refreshed",
            ),
            notice,
        )
    }

    @Test
    fun aRunWhereEveryTitleFailedDoesNotClaimThereAreNoNewChapters() {
        assertEquals(
            RefreshNotice("Library not fully refreshed", "1 title requires sign-in, 2 titles could not be refreshed"),
            notice(result(SignInNeeded), result(SourceFailed), result(ListingRefused), result(Skipped), result(SourceTurnedOff)),
        )
    }

    @Test
    fun aRunWhereSomeTitlesRefreshedWithNothingNewSaysNoNewChaptersWereFound() {
        assertEquals(
            RefreshNotice("Library not fully refreshed", "No new chapters found, 1 title could not be refreshed"),
            notice(result(Refreshed), result(Refreshed), result(SourceFailed)),
        )
        assertEquals(
            RefreshNotice("Library not fully refreshed", "No new chapters found, 1 title requires website approval"),
            notice(result(SiteNotApproved), result(Refreshed)),
        )
    }

    @Test
    fun aMixedRunWithNewChaptersIsRefreshedAndTellsItsFailures() {
        assertEquals(
            RefreshNotice("Library refreshed", "2 new chapters in 1 title, 1 title could not be refreshed"),
            notice(result(Refreshed, 2), result(Refreshed), result(SourceUnavailable)),
        )
    }

    @Test
    fun hiddenTitlesAreNeitherNamedNorCounted() {
        val hidden = EditionId("hidden-edition")
        val alsoHidden = EditionId("hidden-failed")
        val shown = notice(
            RefreshResult(hidden, Refreshed, 7),
            RefreshResult(alsoHidden, SignInNeeded),
            result(Refreshed, 2),
            hidden = setOf(hidden, alsoHidden),
        )
        assertEquals(RefreshNotice("Library refreshed", "2 new chapters in 1 title"), shown)

        assertNull(notice(RefreshResult(hidden, Refreshed, 7), RefreshResult(alsoHidden, SourceFailed), hidden = setOf(hidden, alsoHidden)))
        assertNull(notice(RefreshResult(hidden, Refreshed, 7), result(Skipped), result(SourceTurnedOff), hidden = setOf(hidden)))

        assertEquals(
            RefreshNotice("Library not fully refreshed", "1 title could not be refreshed"),
            notice(RefreshResult(hidden, Refreshed), result(SourceFailed), hidden = setOf(hidden)),
        )
    }

    @Test
    fun noticesNameNoTitleOrSource() {
        // This line stops compiling if the function's parameter types change.
        val word: (List<RefreshResult>, Set<EditionId>) -> RefreshNotice? = ::refreshNotice

        val marker = "Moonlit Garden"
        val results = RefreshOutcome.entries.map { outcome ->
            RefreshResult(EditionId("$marker ${outcome.name}"), outcome, if (outcome == Refreshed) 3 else 0)
        }
        val noticed = assertNotNull(word(results, emptySet()))
        for (text in listOf(noticed.title, noticed.text)) {
            assertFalse("Moonlit" in text || "Garden" in text, text)
            for (outcome in RefreshOutcome.entries) {
                assertFalse(outcome.name in text, text)
            }
        }
    }

    @Test
    fun everyNoticeIsMadeOfFixedPhrasesAndCounts() {
        val titles = setOf("Library refreshed", "Library not fully refreshed")
        val fixed = setOf("No new chapters found")
        val counted = listOf(
            "title requires sign-in" to "titles require sign-in",
            "title requires website approval" to "titles require website approval",
            "title could not be refreshed" to "titles could not be refreshed",
        )
        val newChapters = Regex("([0-9]+) (new chapters?) in ([0-9]+) (titles?)")
        var seen = 0
        for (outcome in RefreshOutcome.entries) for (count in listOf(1, 2, 12)) for (chapters in listOf(null, 0, 1, 2, 12)) {
            val results = List(count) { result(outcome) } + listOfNotNull(chapters?.let { result(Refreshed, it) })
            val notice = refreshNotice(results, emptySet()) ?: continue
            seen++
            assertTrue(notice.title in titles, notice.title)
            for (fragment in notice.text.split(", ")) {
                if (fragment in fixed) continue
                val match = newChapters.matchEntire(fragment)
                if (match != null) {
                    val (chapterCount, chapterWord, titleCount, titleWord) = match.destructured
                    assertEquals(if (chapterCount == "1") "new chapter" else "new chapters", chapterWord, fragment)
                    assertEquals(if (titleCount == "1") "title" else "titles", titleWord, fragment)
                    continue
                }
                val number = assertNotNull(fragment.substringBefore(' ').toIntOrNull(), "'$fragment' in $notice")
                assertTrue(number > 0, "a count of 0 is left out: $notice")
                val rest = fragment.substringAfter(' ')
                val forms = assertNotNull(counted.firstOrNull { rest == it.first || rest == it.second }, "'$fragment' in $notice")
                assertEquals(if (number == 1) forms.first else forms.second, rest, "agreement in $notice")
            }
        }
        assertTrue(seen > 0)
    }
}
