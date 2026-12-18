package app.renkan.backup

import app.renkan.backup.MergeOutcome.Changed
import app.renkan.backup.MergeOutcome.KeptLocal
import app.renkan.backup.MergeOutcome.NotSelected
import app.renkan.backup.MergeOutcome.Partial
import app.renkan.backup.MergeOutcome.Stored
import app.renkan.backup.MergeOutcome.Unchanged
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.StoredChapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MergeReadingTest {
    private val claim = MergeItem.Claim(0, 0)
    private val bookmark = MergeItem.Bookmark(0, 0)

    private fun says(read: Boolean? = null, page: Long? = null, marked: Boolean? = null): Fields = {
        read?.let { varint(4, if (it) 1 else 0) }
        marked?.let { varint(5, if (it) 1 else 0) }
        page?.let { varint(6, it) }
    }

    private suspend fun plan(stored: StoredChapter, fields: Fields, items: Set<MergeItem> = emptySet(), fills: Boolean = false, groups: Set<PreviewGroup> = setOf(R), time: Long? = null, duration: Long? = null): MergePlan {
        val contents = komikku {
            series(7, "s") {
                chapter("c") { fields() }
                if (time != null) message(104) { text(1, "c"); varint(2, time); duration?.let { varint(3, it) } }
            }
        }
        return MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", stored)))), MergeChoices(groups).change(fillsMissingReading = fills, items = items))
    }

    private fun MergePlan.claims() = effectsOf<MergeEffect.SetClaim>().map { it.read to it.lastPage }
    private fun MergePlan.bookmarks() = effectsOf<MergeEffect.SetBookmark>().map { it.bookmarked }

    private fun chapter(read: Boolean? = null, page: Long? = null, marked: Boolean? = null, live: Boolean = marked == true, current: Long? = null) =
        storedChapter("c", 0, read = read, page = page, bookmarked = marked, isBookmarked = live, current = current)

    @Test
    fun onlyUntouchedChaptersAreFilledTogether() = decoding {
        val empty = plan(chapter(), says(page = 3), fills = true)
        assertEquals(mapOf(Stored to 1), empty.of(ImportRecord.Reading))
        assertEquals(listOf<MergeEffect>(MergeEffect.SetClaim(ChapterId("id-c"), null, 3, 0)), empty.effects)
        assertEquals(mapOf(KeptLocal to 1), plan(chapter(), says(page = 3)).of(ImportRecord.Reading))
        val touched = listOf(
            chapter(read = false), chapter(page = 0), chapter(page = -1), chapter(current = 0), chapter(current = 1),
            storedChapter("c", 0, history = ImportedHistoryFacts(5, null)), storedChapter("c", 0, localHistory = true), storedChapter("c", 0, completed = true),
        )
        for ((at, stored) in touched.withIndex()) {
            val kept = plan(stored, says(page = 3), fills = true)
            assertEquals(mapOf(KeptLocal to 1), kept.of(ImportRecord.Reading), "case $at")
            assertTrue(kept.effects.isEmpty())
        }
    }

    @Test
    fun writtenDefaultsGiveWayOnlyToAnExplicitChoiceOnAnUntouchedChapter() = decoding {
        for (stored in listOf(chapter(read = false), chapter(page = 0), chapter(page = -1))) {
            val accepted = plan(stored, says(page = 3), setOf(claim))
            assertEquals(mapOf(Stored to 1), accepted.of(ImportRecord.Reading))
            assertEquals(listOf(stored.facts.reading?.isRead to 3L), accepted.claims())
        }
        for (current in listOf(0L, 1L)) assertFalse(plan(chapter(read = false, current = current), says(page = 3)).isOffered(claim))
        assertFalse(plan(storedChapter("c", 0, page = 0, localHistory = true), says(page = 3)).isOffered(claim))
        assertFalse(plan(storedChapter("c", 0, page = 0, completed = true), says(page = 3)).isOffered(claim))
    }

    @Test
    fun anActiveClaimKeepsWhatTheFileLeavesOut() = decoding {
        val stored = chapter(page = 3)
        assertEquals(mapOf(Unchanged to 1), plan(stored, says(page = 3)).of(ImportRecord.Reading))
        for (fills in listOf(false, true)) assertEquals(mapOf(KeptLocal to 1), plan(stored, says(read = true), fills = fills).of(ImportRecord.Reading))
        val read = plan(stored, says(read = true), setOf(claim))
        assertEquals(mapOf(Changed to 1), read.of(ImportRecord.Reading))
        assertEquals(listOf(true to 3L), read.claims())
        assertEquals(listOf(true to 5L), plan(stored, says(read = true, page = 5), setOf(claim)).claims())
    }

    @Test
    fun whatWasStartedOverNeverComesBack() = decoding {
        for (said in listOf(says(read = true, page = 5), says(page = 3))) {
            val kept = plan(chapter(page = 3, current = 1), said, setOf(claim), fills = true)
            assertEquals(mapOf(KeptLocal to 1), kept.of(ImportRecord.Reading))
            assertTrue(kept.effects.isEmpty())
        }
    }

    @Test
    fun claimAndBookmarkAreAcceptedApartAndCountAsOneRecord() = decoding {
        val claimOnly = plan(chapter(page = 3, marked = false), says(read = true, marked = true), setOf(claim))
        assertEquals(mapOf(Partial to 1), claimOnly.of(ImportRecord.Reading))
        assertEquals(mapOf(KeptLocal to 1), claimOnly.of(ImportRecord.ChapterField))
        assertEquals(listOf<MergeEffect>(MergeEffect.SetClaim(ChapterId("id-c"), read = true, lastPage = 3, generation = 0)), claimOnly.effects)

        val bookmarkOnly = plan(chapter(page = 3, marked = false, current = 1), says(read = true, marked = true), setOf(claim, bookmark))
        assertEquals(mapOf(Partial to 1), bookmarkOnly.of(ImportRecord.Reading))
        assertEquals(listOf(true), bookmarkOnly.bookmarks())
        assertEquals(emptyList(), bookmarkOnly.claims())

        val both = plan(chapter(page = 3, marked = true), says(read = true, page = 5, marked = false), setOf(claim, bookmark))
        assertEquals(mapOf(Changed to 1), both.of(ImportRecord.Reading))
        assertEquals(listOf(true to 5L) to listOf(false), both.claims() to both.bookmarks())

        val removedHere = plan(chapter(read = true, page = 3, marked = true, live = false, current = 1), says(read = true, page = 3, marked = true))
        assertEquals(mapOf(KeptLocal to 1), removedHere.of(ImportRecord.Reading))
        assertTrue(removedHere.effects.isEmpty())
    }

    @Test
    fun writtenDefaultsAreFieldsAndNeverAReadingRecord() = decoding {
        val marked = chapter(marked = true)
        val removed = plan(marked, says(marked = false), setOf(bookmark))
        assertEquals(mapOf(Changed to 1), removed.of(ImportRecord.ChapterField))
        assertEquals(listOf(false), removed.bookmarks())
        assertEquals(mapOf(KeptLocal to 1), plan(marked, says(marked = false)).of(ImportRecord.ChapterField))
        val silent = plan(marked, says())
        assertEquals(emptyMap(), silent.of(ImportRecord.ChapterField))
        assertTrue(silent.effects.isEmpty())
        for (page in listOf(0L, -1L)) {
            val said = says(read = false, page = page, marked = false)
            val all = plan(chapter(), said, setOf(claim, bookmark))
            assertEquals(mapOf(Changed to 3), all.of(ImportRecord.ChapterField))
            assertEquals(emptyMap(), all.of(ImportRecord.Reading))
            assertEquals(listOf(false to page), all.claims())
            assertEquals(mapOf(NotSelected to 3), plan(chapter(), said, groups = setOf(T)).of(ImportRecord.ChapterField))
            assertEquals(emptyMap(), plan(chapter(read = false, page = page, marked = false), said).of(ImportRecord.ChapterField))
        }
    }

    @Test
    fun chaptersThatLookAlikeOfferNothingAndOthersAreChosenById() = decoding {
        val contents = komikku { series(7, "s") { listOf("a", "b").forEach { chapter(it) { varint(4, 1) } } } }
        fun library(second: String) = FakeLibrary(mapOf(storedTitle("s", storedChapter("a", 0, page = 1, shownNumber = "1"), storedChapter("b", 1, page = 1, shownNumber = second))))
        val alike = MergePlan(contents.compareWith(library("1")), MergeChoices(setOf(R)))
        assertFalse(alike.isOffered(MergeItem.Claim(0, 0)) || alike.isOffered(MergeItem.Claim(0, 1)))
        val facts = contents.compareWith(library("2"))
        val plans = listOf(0, 1).map { MergePlan(facts, MergeChoices(setOf(R)).change(items = setOf(MergeItem.Claim(0, it)))) }
        assertEquals(plans[0].counts, plans[1].counts)
        assertEquals(listOf("id-a", "id-b"), plans.map { it.effectsOf<MergeEffect.SetClaim>().single().chapter.value })
        assertTrue(plans[0].basis != plans[1].basis)
    }

    @Test
    fun aPageOfChaptersBeyondTheLastIsEmptyHoweverFar() = decoding {
        val count = TitlePage.ROWS + 10
        val contents = komikku { series(7, "s") { for (at in 0 until count) chapter("c$at") { varint(4, 1) } } }
        val facts = contents.compareWith(FakeLibrary(mapOf(storedTitle("s", *Array(count) { storedChapter("c$it", it, page = 1) }))))
        val plan = MergePlan(facts, MergeChoices(setOf(R)))
        assertEquals((0 until TitlePage.ROWS).toList() to true, chapterOffers(plan, 0, 0).let { (rows, more) -> rows.map { it.chapter } to more })
        assertEquals((TitlePage.ROWS until count).toList() to false, chapterOffers(plan, 0, 1).let { (rows, more) -> rows.map { it.chapter } to more })
        // The second of these has a first row below zero as an Int and the third one of 4, a row that exists.
        for (page in listOf(2, 42_949_673, 85_899_346, Int.MAX_VALUE)) {
            assertEquals(emptyList<ChapterOffer>() to false, chapterOffers(plan, 0, page), "$page")
            assertEquals(emptyList<ChapterOffer>() to false, chapterOffers(plan, 5, page), "$page")
        }
        for (page in listOf(-1, Int.MIN_VALUE)) assertFailsWith<IllegalArgumentException> { chapterOffers(plan, 0, page) }
    }

    @Test
    fun historyIsComparedAsAPair() = decoding {
        val accept = setOf<MergeItem>(MergeItem.History(0, 0))
        suspend fun history(stored: ImportedHistoryFacts?, time: Long, duration: Long? = null, items: Set<MergeItem> = emptySet()) =
            plan(storedChapter("c", 0, history = stored, localHistory = true), {}, items, groups = setOf(H), time = time, duration = duration)
        assertEquals(mapOf(Stored to 1), history(null, 1000).of(ImportRecord.History))
        assertEquals(mapOf(KeptLocal to 1), history(ImportedHistoryFacts(1000, null), 1000, 0).of(ImportRecord.History))
        assertEquals(mapOf(Changed to 1), history(ImportedHistoryFacts(1000, null), 1000, 0, accept).of(ImportRecord.History))
        assertEquals(mapOf(Changed to 1), history(ImportedHistoryFacts(1000, 25), 2000, null, accept).of(ImportRecord.History))
        assertEquals(mapOf(Unchanged to 1), history(ImportedHistoryFacts(2000, null), 2000, null, accept).of(ImportRecord.History))
        assertEquals(mapOf(MergeOutcome.UnknownTime to 1), history(null, 0).of(ImportRecord.History))
        val lost = komikku { series(7, "s") { chapter("c"); message(104) { text(1, "gone"); varint(2, 5) } } }
        assertEquals(mapOf(MergeOutcome.MissingRecord to 1), MergePlan(lost.compareWith(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0))))), consenting(H)).of(ImportRecord.History))
    }

    @Test
    fun acceptedHistoryLeavesADiscardedClaimAndADeclinedBookmarkAlone() = decoding {
        val stored = storedChapter("c", 0, read = true, bookmarked = false, history = ImportedHistoryFacts(2000, null), current = 1, localHistory = true)
        val plan = plan(stored, says(read = true, marked = true), setOf(MergeItem.History(0, 0)), groups = setOf(R, H), time = 3000)
        assertEquals(mapOf(Changed to 1), plan.of(ImportRecord.History))
        assertEquals(mapOf(KeptLocal to 1), plan.of(ImportRecord.Reading))
        assertEquals(listOf<MergeEffect>(MergeEffect.StoreHistory(ChapterId("id-c"), 0, 0)), plan.effects)
    }
}
