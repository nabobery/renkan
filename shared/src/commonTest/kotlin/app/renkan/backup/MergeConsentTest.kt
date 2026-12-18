package app.renkan.backup

import app.renkan.backup.MergeOutcome.NeedsCategories
import app.renkan.backup.MergeOutcome.NeedsChoice
import app.renkan.backup.MergeOutcome.Stored
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.StoredMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Each agreement about hidden records has a number that says what it covers before anything is agreed to. */
class MergeConsentTest {
    private enum class Consent { Changes, Creates, Hides }

    private val live = listOf(live("x", "Secret", true), live("z", "Secret 2", true), live("y", "Open"))
    private val baselines = listOf(baseline("bx", "x", "Secret", true), baseline("bz", "z", "Secret 2", true), baseline("by", "y", "Open"))
    private val shownS = storedTitle("S", storedChapter("c", 0))
    private val hiddenS = storedTitle("S", storedChapter("c", 0), categories = setOf("x"), baselines = setOf("bx"))
    private val withoutOrigin = storedTitle("S", storedChapter("c", 0), categories = setOf("x"))

    private fun library(vararg titles: Pair<Pair<String, String>, StoredMatch>) = FakeLibrary(titles.toMap(), live, baselines)

    /** [titles] by key, each filed under the categories called so. */
    private suspend fun file(vararg titles: Pair<String, List<String>>, extra: Fields = {}) = komikku {
        val names = listOf("Secret", "Secret 2", "Open", "Fresh")
        for (name in titles.flatMap { it.second }.distinct()) category(name, names.indexOf(name).toLong()) { if (name != "Open") varint(900, 1) }
        for ((key, categories) in titles) series(7, key) {
            for (name in categories) varint(17, names.indexOf(name).toLong())
            chapter("c") { varint(4, 1) }
            message(104) { text(1, "c"); varint(2, 5) }
        }
        extra()
    }

    private fun MergeFacts.with(consents: Set<Consent>, vararg groups: PreviewGroup = arrayOf(T, K)) = MergePlan(
        this, MergeChoices(groups.toSet()).change(
            changesHidden = Consent.Changes in consents, createsHiddenCategories = Consent.Creates in consents, hidesShownTitles = Consent.Hides in consents,
        ),
    )

    private val everyConsent = (0 until 8).map { mask -> Consent.entries.filterTo(HashSet()) { mask and (1 shl it.ordinal) != 0 } }

    private fun numbers(categories: Int = 0, titles: Int = 0, filed: Int = 0, hidden: Int = 0) = HiddenCounts(categories, titles, filed, hidden)

    private fun MergePlan.filed() = effectsOf<MergeEffect.FileTitle>().map { Triple(it.title, it.category, it.isFiled) }.toSet()

    private class Case(val name: String, val facts: MergeFacts, val numbers: HiddenCounts, val needs: Map<Triple<Int, Int, Boolean>, Set<Consent>>)

    @Test
    fun theNumbersHoldBeforeAndAfterEachConsentAndCoverWhatItNeeds() = decoding {
        val into = setOf(Consent.Changes)
        val create = setOf(Consent.Creates)
        val cases = listOf(
            Case("a shown title into a hidden category", file("S" to listOf("Secret")).compareWith(library(shownS)), numbers(filed = 1, hidden = 1), mapOf(Triple(0, 0, false) to into + Consent.Hides)),
            Case("a shown title into a new one", file("S" to listOf("Fresh")).compareWith(library(shownS)), numbers(categories = 1, hidden = 1), mapOf(Triple(0, 0, false) to create + Consent.Hides)),
            Case("a new title into a hidden category", file("N" to listOf("Secret")).compareWith(library()), numbers(filed = 1), mapOf(Triple(0, 0, false) to into)),
            Case("a new title into a new one", file("N" to listOf("Fresh")).compareWith(library()), numbers(categories = 1), mapOf(Triple(0, 0, false) to create)),
            Case("a hidden title without its origin", file("S" to listOf("Secret")).compareWith(library(withoutOrigin)), numbers(titles = 1), mapOf(Triple(0, 0, true) to into)),
            Case("a hidden title into another", file("S" to listOf("Secret", "Secret 2")).compareWith(library(hiddenS)), numbers(titles = 1), mapOf(Triple(0, 1, false) to into)),
            Case(
                "a shown and a new title", file("S" to listOf("Secret"), "N" to listOf("Secret")).compareWith(library(shownS)), numbers(filed = 2, hidden = 1),
                mapOf(Triple(0, 0, false) to into + Consent.Hides, Triple(1, 0, false) to into),
            ),
            Case(
                "one title in many, some twice", file("N" to listOf("Secret", "Secret", "Secret 2", "Fresh")).compareWith(library()), numbers(categories = 1, filed = 1),
                mapOf(Triple(0, 0, false) to into, Triple(0, 1, false) to into, Triple(0, 2, false) to create),
            ),
        )
        for (case in cases) for (consents in everyConsent) {
            val plan = case.facts.with(consents)
            assertEquals(case.numbers, plan.hidden, "${case.name} with $consents")
            assertEquals(case.needs.filterValues { consents.containsAll(it) }.keys, plan.filed(), "${case.name} with $consents")
        }
    }

    @Test
    fun whatNoConsentCanChangeIsNotCounted() = decoding {
        val contents = file("S" to listOf("Secret"), "N" to listOf("Secret"))
        val none = numbers()
        fun with(facts: MergeFacts, vararg groups: PreviewGroup) = facts.with(Consent.entries.toSet(), *groups)
        // Only Titles adds N, and only Categories files either.
        assertEquals(numbers(filed = 1, hidden = 1), with(contents.compareWith(library(shownS)), K).hidden)
        for (groups in listOf(arrayOf(T), arrayOf(T, R, H), arrayOf(R, H), emptyArray())) assertEquals(none, with(contents.compareWith(library(shownS)), *groups).hidden)
        assertEquals(none, with(contents.compareWith(library(withoutOrigin)), T, R, H).hidden)
        assertEquals(none, with(contents.compareWith(library(shownS), into(setOf("7"))), T, K).hidden)
        val only = file("S" to listOf("Secret"))
        for (closed in listOf(StoredMatch.Removed(EditionId("e")), StoredMatch.Linked(EditionId("e"), emptySet()), StoredMatch.Unclear(EditionId("e")))) {
            assertEquals(none, with(only.compareWith(library(("7" to "S") to closed)), T, K).hidden)
        }
        val undone = with(only.compareWith(library(storedTitle("S", storedChapter("c", 0), baselines = setOf("bx")))), T, K)
        assertEquals(none to emptySet(), undone.hidden to undone.filed())
        val outside = komikku { category("Secret", 0) { varint(900, 1) }; series(7, "N") { varint(17, 0); varint(100, 0); chapter("c") { varint(4, 1) } } }.compareWith(library())
        assertEquals(none, with(outside, T, K).hidden)
        assertEquals(numbers(filed = 1), with(outside, T, K, R).hidden)
    }

    @Test
    fun aHiddenTitleCountsOnlyForWhatWasChosenOfIt() = decoding {
        val empty = komikku { category("Secret", 0) { varint(900, 1) }; series(7, "S") { chapter("c") }; generatedSearch(7) }.compareWith(library(hiddenS))
        val full = file("S" to listOf("Secret")) { generatedSearch(7) }.compareWith(library(hiddenS))
        fun MergeFacts.titles(group: PreviewGroup) = with(emptySet(), group).hidden.titles
        assertEquals(listOf(1, 0, 0, 0, 0), listOf(T, K, R, H, Q).map { empty.titles(it) })
        assertEquals(listOf(1, 1, 1, 1, 0), listOf(T, K, R, H, Q).map { full.titles(it) })
        // Nothing is left out that agreeing would change.
        for (group in listOf(T, K, R, H)) {
            val all = MergePlan(full, consenting(group))
            assertTrue(all.effects.isEmpty() || all.hidden.titles == 1, "$group")
        }
    }

    @Test
    fun aMissingOriginIsAllThatAgreeingAddsToAHiddenTitle() = decoding {
        val facts = file("S" to listOf("Secret", "Secret 2", "Fresh")).compareWith(library(withoutOrigin))
        val declined = facts.with(emptySet(), T, K, R, H)
        assertEquals(emptyList(), declined.effects)
        assertEquals(mapOf(NeedsChoice to 2, NeedsCategories to 1), declined.of(ImportRecord.Assignment))
        val withoutCategories = facts.with(Consent.entries.toSet(), T, R, H)
        assertEquals(emptyList(), withoutCategories.effects)
        val accepted = facts.with(Consent.entries.toSet(), T, K, R, H)
        assertEquals(setOf(Triple(0, 0, true)), accepted.filed())
        assertTrue(accepted.effects.all { it is MergeEffect.FileTitle || it is MergeEffect.StoreCategory })
        assertEquals(mapOf(Stored to 1, NeedsCategories to 2), accepted.of(ImportRecord.Assignment))
        for (record in listOf(ImportRecord.Title, ImportRecord.Chapter, ImportRecord.Reading, ImportRecord.History)) assertEquals(mapOf(NeedsCategories to 1), accepted.of(record), "$record")
        val replay = file("S" to listOf("Secret")).compareWith(library(hiddenS)).with(Consent.entries.toSet())
        assertEquals(emptyList(), replay.effects)
        // Protected from then on, though what else changes about it still has to be agreed to.
        val later = file("S" to listOf("Secret")).compareWith(library(hiddenS))
        assertEquals(mapOf(NeedsChoice to 1), later.with(emptySet(), K, H).of(ImportRecord.History))
        assertEquals(mapOf(Stored to 1), later.with(setOf(Consent.Changes), K, H).of(ImportRecord.History))
    }

    @Test
    fun equalNumbersDoNotMakeEqualDecisions() = decoding {
        suspend fun plan(s: String, n: String) = file("S" to listOf(s), "N" to listOf(n)).compareWith(library(shownS)).with(Consent.entries.toSet())
        val one = plan("Secret", "Secret 2")
        val other = plan("Secret 2", "Secret")
        assertEquals(one.hidden, other.hidden)
        assertEquals(one.counts, other.counts)
        val here = file("S" to listOf("Secret"), "N" to listOf("Open"))
        val asStored = here.compareWith(library(shownS)).with(Consent.entries.toSet())
        // The same file where N is known and S isn't.
        val reversed = here.compareWith(library(storedTitle("N", storedChapter("c", 0)))).with(Consent.entries.toSet())
        assertNotEquals(asStored.effects, reversed.effects)
        assertEquals(listOf(numbers(filed = 1, hidden = 1), numbers(filed = 1)), listOf(asStored, reversed).map { it.hidden })
    }
}
