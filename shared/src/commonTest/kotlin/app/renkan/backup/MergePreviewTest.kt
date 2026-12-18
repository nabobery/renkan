package app.renkan.backup

import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedTitleFacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MergePreviewTest {
    private fun MergePlan.row(title: Int) = mergePreviewOf(this, 0).page.rows.single { it.title == title }

    @Test
    fun anOfferedChapterSaysWhatTheFileWouldDo() = decoding {
        val contents = komikku {
            series(7, "S") {
                chapter("off") { varint(5, 0) }
                chapter("on") { varint(5, 1) }
                chapter("read") { varint(4, 1) }
                chapter("unread") { varint(4, 0); varint(6, 3) }
                chapter("page") { varint(6, 7) }
                chapter("same") { varint(4, 1) }
                message(104) { text(1, "read"); varint(2, 9) }
            }
        }
        val stored = storedTitle(
            "S", storedChapter("off", 0, bookmarked = true), storedChapter("on", 1), storedChapter("read", 2, read = false, history = ImportedHistoryFacts(5, null)),
            storedChapter("unread", 3, read = true, page = 1), storedChapter("page", 4, read = true, page = 2), storedChapter("same", 5, read = true),
        )
        val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(stored))), MergeChoices(setOf(T, R, H)))
        val (offers, hasMore) = chapterOffers(plan, 0, 0)
        assertFalse(hasMore)
        assertEquals(
            listOf(
                ChapterOffer(0, "1", null, claim = null, bookmark = false, history = false),
                ChapterOffer(1, "2", null, claim = null, bookmark = true, history = false),
                ChapterOffer(2, "3", null, OfferedClaim(isRead = true, page = null), bookmark = null, history = true),
                ChapterOffer(3, "4", null, OfferedClaim(isRead = false, page = 3), bookmark = null, history = false),
                ChapterOffer(4, "5", null, OfferedClaim(isRead = null, page = 7), bookmark = null, history = false),
            ),
            offers,
        )
        assertTrue(plan.row(0).hasChapterOffers)
        assertFalse(MergePlan(plan.facts, MergeChoices(setOf(T))).row(0).hasChapterOffers)
    }

    @Test
    fun theTitleOfTheFileShowsOnlyBesideAnOfferOfIt() = decoding {
        val contents = komikku {
            series(7, "renamed") { text(3, " In the file "); text(5, "private-author") }
            series(7, "same") { text(3, "Kept") }
            series(7, "new") { text(3, "New") }
        }
        val stored = mapOf(
            storedTitle("renamed", shown = "Here", facts = ImportedTitleFacts("7", "renamed", title = "Here", author = "Someone")),
            storedTitle("same", shown = "Kept", facts = ImportedTitleFacts("7", "same", title = "Kept")),
        )
        val plan = MergePlan(contents.compareWith(FakeLibrary(stored)), MergeChoices(setOf(T)))
        assertEquals(setOf(TitleValue.Title, TitleValue.Author), plan.row(0).offered)
        assertEquals("Here" to "In the file", plan.row(0).name to plan.row(0).fileTitle)
        assertEquals(listOf(null, null), listOf(1, 2).map { plan.row(it).fileTitle })
        assertFalse("private-author" in mergePreviewOf(plan, 0).toString())
        assertNull(MergePlan(plan.facts, MergeChoices(setOf(R))).row(0).fileTitle)
    }

    @Test
    fun aNameForASourceIsCountedByItself() = decoding {
        val contents = komikku { source(7, "Site"); source(8, "Other"); series(7, "S"); series(8, "N") }
        val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("S")))), MergeChoices(setOf(T)))
        assertEquals(1, plan.effectsOf<MergeEffect.LabelSource>().size)
        assertEquals(1, mergePreviewOf(plan, 0).sourceNames)
        assertEquals(0, mergePreviewOf(MergePlan(plan.facts, MergeChoices(emptySet())), 0).sourceNames)
    }

    @Test
    fun categoriesThatLookTheSameKeepTheirPlaceOnEveryPage() = decoding {
        val contents = komikku {
            category("Fav", 0)
            for (at in 1..20) category("c$at", at.toLong())
            category(" Fav ", 21)
            category("fav", 22)
        }
        val facts = contents.compareWith(FakeLibrary(live = List(20) { live("l$it", "C${it + 1}") }))
        val plan = MergePlan(facts, MergeChoices(setOf(K)))
        val questions = (0..1).flatMap { mergePreviewOf(plan, 0, it).categories }
        assertEquals(23, questions.size)
        assertEquals(listOf(0 to 1, 21 to 2), questions.filter { it.name == "Fav" }.map { it.category to it.place })
        assertEquals(setOf<Int?>(null), questions.filter { it.name != "Fav" }.mapTo(HashSet()) { it.place })
    }

    @Test
    fun noAnswerMovesTheNumbersOfHiddenRecords() = decoding {
        val contents = komikku {
            category("Secret", 1) { varint(900, 1) }; category("Fresh", 2) { varint(900, 1) }; category("Open", 3); category("open", 4)
            series(7, "S") { varint(17, 1); varint(17, 3); chapter("c") { varint(4, 1) } }
            series(7, "N") { varint(17, 2) }
            series(7, "M") { varint(17, 1) }
        }
        val library = FakeLibrary(
            mapOf(storedTitle("S", storedChapter("c", 0))), listOf(live("x", "Secret", true), live("y", "OPEN")), listOf(baseline("bx", "x", "Secret", true)),
        )
        val facts = contents.compareWith(library)
        val choices = listOf(null, CategoryChoice.Reuse, CategoryChoice.Skip, CategoryChoice.Rename("Other"), CategoryChoice.Rename("Secret"))
        for (groups in listOf(setOf(T, K), setOf(T, K, R), setOf(K))) {
            val numbers = choices.flatMap { one ->
                choices.map { other ->
                    val answers = listOfNotNull(one?.let { 2 to it }, other?.let { 3 to it }).toMap()
                    MergePlan(facts, MergeChoices(groups).change(categories = answers, items = setOf(MergeItem.Claim(0, 0)))).hidden
                }
            }
            assertEquals(1, numbers.distinct().size, "$groups")
        }
    }

    @Test
    fun aSourceThatIsCalledLikeTheFilesOfADeviceTellsNoTitlesApart() = decoding {
        for ((name, offered) in listOf("Files on the other device" to emptySet(), "Site" to setOf(TitleValue.Author))) {
            val contents = komikku {
                source(7, name)
                for (source in listOf(7L, 0L)) series(source, "S") { text(3, "Same"); text(5, "New") }
            }
            val stored = listOf("7", "0").associate { storedTitle("S", shown = "Same", facts = ImportedTitleFacts(it, "S", title = "Same", author = "Old")) }
            val plan = MergePlan(contents.compareWith(FakeLibrary(stored)), MergeChoices(setOf(T)))
            assertEquals(listOf(offered, offered), mergePreviewOf(plan, 0).page.rows.map { it.offered }, name)
        }
    }
}
