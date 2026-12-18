package app.renkan.backup

import app.renkan.backup.MergeOutcome.KeptLocal
import app.renkan.backup.MergeOutcome.NeedsCategories
import app.renkan.backup.MergeOutcome.NeedsChoice
import app.renkan.backup.MergeOutcome.Repeated
import app.renkan.backup.MergeOutcome.Stored
import app.renkan.backup.MergeOutcome.Unchanged
import app.renkan.library.storage.CategoryRecord
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.StoredBaseline
import app.renkan.library.storage.StoredMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MergeCategoryTest {
    private val bothLive = listOf(live("x", "Secret", true), live("y", "Open"))
    private val bothKnown = listOf(baseline("bx", "x", "Secret", true), baseline("by", "y", "Open"))

    private val hiddenS = storedTitle("S", storedChapter("c", 0), categories = setOf("x"), baselines = setOf("bx"))
    private val shownS = storedTitle("S", storedChapter("c", 0))

    private fun library(
        title: Pair<Pair<String, String>, StoredMatch>? = hiddenS,
        live: List<CategoryRecord> = bothLive,
        baselines: List<StoredBaseline> = bothKnown,
        shown: Set<Pair<String, String>> = emptySet(),
    ) = FakeLibrary(listOfNotNull(title).toMap(), live, baselines, shown = shown)

    /** S and a new N under a category called [name]. */
    private suspend fun file(name: String = "Secret", hidden: Boolean? = true, order: Long = 0, withS: Boolean = true, extra: Fields = {}) = komikku {
        category(name, order) { hidden?.let { varint(900, if (it) 1 else 0) }; varint(3, 9); varint(100, 5) }
        extra()
        if (withS) series(7, "S") { varint(17, order); chapter("c") { varint(4, 1) }; message(104) { text(1, "c"); varint(2, 5) } }
        series(7, "N") { varint(17, order); chapter("d") }
    }

    private fun MergePlan.titles() = of(ImportRecord.Title)
    private fun MergePlan.assignments() = of(ImportRecord.Assignment)
    private fun MergePlan.categories() = of(ImportRecord.Category)

    @Test
    fun orderIdAndFlagsDoNotTellCategoriesApart() = decoding {
        val contents = file(order = 1) { category("Open", 0) { varint(3, 77) } }
        val plan = MergePlan(contents.compareWith(library()), consenting(T, K))
        assertEquals(mapOf(Unchanged to 2), plan.categories())
        assertEquals(mapOf(Unchanged to 1, Stored to 1), plan.titles())
        assertEquals(mapOf(Unchanged to 1, Stored to 1), plan.assignments())
    }

    @Test
    fun aNewHiddenCategoryNeedsCategoriesAndItsOwnConsent() = decoding {
        for (scope in listOf(into(), separately)) {
            val facts = file(name = "Fresh secret", withS = false).compareWith(library(null), scope)
            val refused = MergePlan(facts, consenting(T, K).change(createsHiddenCategories = false))
            assertEquals(mapOf(NeedsChoice to 1), refused.categories())
            assertEquals(mapOf(NeedsCategories to 1), refused.titles())
            assertEquals(mapOf(NeedsChoice to 1), refused.assignments())
            assertTrue(refused.effects.isEmpty())
            assertEquals(1, refused.hidden.newCategories)
            val accepted = MergePlan(facts, MergeChoices(setOf(T, K)).change(createsHiddenCategories = true))
            assertEquals(listOf(Stored, Stored, Stored), listOf(accepted.categories(), accepted.titles(), accepted.assignments()).map { it.keys.single() })
            assertEquals(MergeEffect.StoreCategory(0, "Fresh secret", true), accepted.effects.first())
            assertEquals(mapOf(NeedsCategories to 1), MergePlan(facts, consenting(T)).titles())
        }
    }

    @Test
    fun aTakenNameStopsAHiddenCategoryWhateverHasIt() = decoding {
        val contents = file(name = "Fresh", withS = false)
        val free = MergePlan(contents.compareWith(library(null)), consenting(T, K))
        val taken = listOf(
            library(null, live = listOf(live("z", "fresh"))), library(null, live = listOf(live("z", "FRESH", true))),
            library(null, baselines = listOf(baseline("b", null, " fresh "))), library(null, baselines = listOf(baseline("b", null, "Fresh", true))),
        )
        for (library in taken) {
            val plan = MergePlan(contents.compareWith(library), consenting(T, K))
            assertFalse(Stored in plan.categories() || Stored in plan.titles())
            assertTrue(plan.effects.isEmpty())
            assertNotEquals(free.basis, plan.basis)
        }
    }

    @Test
    fun unfilingUnhidingAndDeletingAreNotUndone() = decoding {
        val contents = file()
        val unfiled = MergePlan(contents.compareWith(library(storedTitle("S", storedChapter("c", 0), baselines = setOf("bx")))), consenting(T, K, R, H))
        assertEquals(mapOf(KeptLocal to 1, Stored to 1), unfiled.assignments())
        assertTrue(unfiled.effectsOf<MergeEffect.FileTitle>().none { it.edition != null })
        val unhidden = MergePlan(contents.compareWith(library(live = listOf(live("x", "Secret"), live("y", "Open")))), consenting(T, K, R, H))
        assertEquals(mapOf(NeedsChoice to 1), unhidden.categories())
        assertTrue(unhidden.effects.isEmpty())
        for (live in listOf(listOf(live("y", "Open")), listOf(live("y", "Open"), live("again", "Secret", true)))) {
            val deleted = MergePlan(contents.compareWith(library(shownS, live, listOf(baseline("bx", null, "Secret", true)))), consenting(T, K, R, H))
            assertEquals(mapOf(KeptLocal to 1), deleted.categories())
            assertEquals(mapOf(KeptLocal to 2), deleted.assignments())
            assertEquals(mapOf(NeedsCategories to 2), deleted.titles())
            assertTrue(deleted.effects.isEmpty())
        }
    }

    @Test
    fun anUnfiledOpenCategoryStaysUnfiledAndAnExistingFilingGetsItsOrigin() = decoding {
        val contents = komikku { category("Open", 1); series(7, "S") { varint(17, 1); varint(17, 1) } }
        suspend fun facts(categories: Set<String>, baselines: Set<String>) = contents.compareWith(library(storedTitle("S", categories = categories, baselines = baselines)))
        assertEquals(mapOf(Unchanged to 1, Repeated to 1), MergePlan(facts(setOf("y"), setOf("by")), consenting(K)).assignments())
        val unfiled = MergePlan(facts(emptySet(), setOf("by")), consenting(K))
        assertEquals(mapOf(KeptLocal to 1, Repeated to 1), unfiled.assignments())
        assertTrue(unfiled.effects.isEmpty())
        for (isFiled in listOf(true, false)) {
            val facts = facts(if (isFiled) setOf("y") else emptySet(), emptySet())
            val added = MergePlan(facts, consenting(K))
            assertEquals(mapOf(Stored to 1, Repeated to 1), added.assignments())
            assertEquals(isFiled, added.effectsOf<MergeEffect.FileTitle>().single().isFiled)
            assertEquals(0, added.hidden.newlyHidden)
            assertEquals(mapOf(NeedsChoice to 1, Repeated to 1), MergePlan(facts, MergeChoices(setOf(K))).assignments())
        }
    }

    @Test
    fun hidingATitleThatShowsIsItsOwnConsent() = decoding {
        for (name in listOf("Secret", "Fresh")) {
            val facts = file(name = name).compareWith(library(shownS))
            val refused = MergePlan(facts, consenting(K, R).change(hidesShownTitles = false))
            assertEquals(1, refused.assignments()[NeedsChoice])
            assertTrue(refused.effectsOf<MergeEffect.FileTitle>().isEmpty())
            val accepted = MergePlan(facts, consenting(K, R))
            assertEquals(1, accepted.assignments()[Stored])
            assertEquals(listOf(1, 1), listOf(refused, accepted).map { it.hidden.newlyHidden })
            // It wasn't protected when it was compared, so nothing else of it changes in the same import.
            assertEquals(mapOf(NeedsCategories to 1), accepted.of(ImportRecord.Reading))
        }
    }

    @Test
    fun hiddenTitlesChangeOnlyWithIntactProtectionAndConsent() = decoding {
        val contents = file()
        val facts = contents.compareWith(library())
        for (groups in listOf(arrayOf(R, H), arrayOf(T, K, R, H))) {
            val accepted = MergePlan(facts, consenting(*groups))
            assertEquals(mapOf(Stored to 1), accepted.of(ImportRecord.History))
            assertFalse(accepted.isOffered(MergeItem.Claim(0, 0)))
            val refused = MergePlan(facts, consenting(*groups).change(changesHidden = false))
            assertEquals(mapOf(NeedsChoice to 1), refused.of(ImportRecord.History))
        }
        val renamed = contents.compareWith(library(live = listOf(live("x", "Renamed", true))))
        assertEquals(mapOf(NeedsCategories to 1), MergePlan(renamed, consenting(H)).of(ImportRecord.History))
        val unfiledExtra = contents.compareWith(library(storedTitle("S", storedChapter("c", 0), categories = setOf("x"))))
        assertEquals(mapOf(NeedsCategories to 1), MergePlan(unfiledExtra, consenting(H)).of(ImportRecord.History))
    }

    @Test
    fun aRenameInTheOtherAppIsANewCategory() = decoding {
        val open = MergePlan(file(name = "Opened", hidden = null).compareWith(library(shownS)), consenting(T, K))
        assertEquals(mapOf(Stored to 1), open.categories())
        val facts = file(name = "Moved").compareWith(library())
        val refused = MergePlan(facts, consenting(T, K, R, H).change(createsHiddenCategories = false))
        assertEquals(mapOf(NeedsChoice to 1), refused.categories())
        assertEquals(mapOf(Unchanged to 1, NeedsCategories to 1), refused.titles())
        assertEquals(mapOf(NeedsChoice to 2), refused.assignments())
        assertEquals(mapOf(Stored to 1), refused.of(ImportRecord.History))
        val accepted = MergePlan(facts, consenting(T, K, R, H))
        assertEquals(mapOf(Stored to 2), accepted.assignments())
        assertEquals(0, accepted.hidden.newlyHidden)
    }

    @Test
    fun losingTheHiddenFlagNeverShowsATitleWithOrWithoutCategories() = decoding {
        val contents = file(hidden = null)
        val shadows = listOf(
            library(), library(shownS, live = listOf(live("y", "Open")), baselines = listOf(baseline("bx", null, "Secret", true))),
            library(live = listOf(live("x", "Renamed", true))), library(shownS, live = listOf(live("z", "secret ", true)), baselines = emptyList()),
            library(shownS, live = emptyList(), baselines = listOf(baseline("bx", null, "SECRET", true))),
        )
        for ((at, library) in shadows.withIndex()) for (groups in listOf(arrayOf(T, R, H), arrayOf(T, K, R, H))) {
            val plan = MergePlan(contents.compareWith(library), consenting(*groups))
            // Only in the first does the hidden category still hide S as it was imported.
            assertEquals(if (at == 0) mapOf(Unchanged to 1, NeedsCategories to 1) else mapOf(NeedsCategories to 2), plan.titles(), "case $at")
            assertTrue(plan.effectsOf<MergeEffect.StoreTitle>().isEmpty() && plan.effectsOf<MergeEffect.StoreCategory>().isEmpty())
            if (K in groups) assertEquals(mapOf(NeedsChoice to 1), plan.categories())
            assertTrue(mergePreviewOf(plan, 0).page.rows.isEmpty())
        }
        for (groups in listOf(arrayOf(T), arrayOf(T, K))) {
            val separate = MergePlan(file(hidden = null, withS = false).compareWith(library(), separately), consenting(*groups))
            assertEquals(mapOf(NeedsCategories to 1), separate.titles())
        }
        val written = MergePlan(file(name = "Open", hidden = false).compareWith(library(shownS)), consenting(T, K))
        assertEquals(mapOf(Unchanged to 1), written.categories())
    }

    @Test
    fun anEntryThatMergesAPrivateTitleIsPrivateToo() = decoding {
        val contents = komikku {
            category("Secret", 0)
            series(7, "S") { varint(17, 0) }
            series(0, "entry") { message(600) { (1..5).forEach { varint(it, 0) }; text(6, "m"); text(7, "S"); varint(8, 7) } }
            series(7, "clean")
        }
        val plan = MergePlan(contents.compareWith(library()), consenting(T, K))
        assertEquals(mapOf(Unchanged to 1, NeedsCategories to 1, Stored to 1), plan.titles())
        assertEquals(listOf(2), mergePreviewOf(plan, 0).page.rows.map { it.title })
    }

    @Test
    fun aVisibleNameIsReusedRenamedOrSkippedAndTheReuseHolds() = decoding {
        val contents = file(name = " open", hidden = null, withS = false)
        val facts = contents.compareWith(library(null, live = listOf(live("y", "Open")), baselines = listOf(baseline("by", "y", "Open"))))
        fun chosen(choice: CategoryChoice?) = MergePlan(facts, consenting(T, K).change(categories = choice?.let { mapOf(0 to it) }.orEmpty()))
        assertEquals(mapOf(NeedsChoice to 1), chosen(null).categories())
        assertEquals(mapOf(Stored to 1), chosen(null).titles())
        assertEquals(mapOf(MergeOutcome.NotSelected to 1), chosen(CategoryChoice.Skip).categories())
        assertEquals(MergeEffect.ReuseCategory(0, live("y", "").id), chosen(CategoryChoice.Reuse).effects.first())
        assertEquals(MergeEffect.StoreCategory(0, "Other", false), chosen(CategoryChoice.Rename(" Other ")).effects.first())
        val replay = contents.compareWith(library(null, live = listOf(live("y", "Open")), baselines = listOf(baseline("by", "y", "Open"), baseline("b2", "y", " open"))))
        assertEquals(mapOf(Unchanged to 1), MergePlan(replay, consenting(T, K)).categories())
    }

    @Test
    fun aCategoryThatAnExactMatchHasIsNotOfferedForAnotherName() = decoding {
        for (names in listOf(listOf("Open", " open"), listOf(" open", "Open"))) {
            val contents = komikku { names.forEachIndexed { at, name -> category(name, at.toLong()) }; series(7, "a") { varint(17, 0) }; series(7, "b") { varint(17, 1) } }
            val exact = names.indexOf("Open")
            val other = 1 - exact
            val facts = contents.compareWith(library(null, live = listOf(live("y", "Open")), baselines = listOf(baseline("by", "y", "Open"))))
            fun chosen(choice: CategoryChoice?) = MergePlan(facts, consenting(T, K).change(categories = choice?.let { mapOf(other to it) }.orEmpty()))
            assertEquals(listOf(CategoryQuestion(other, "open", canReuse = false, isUnanswered = true)), chosen(null).categoryQuestions())
            // An answer that was given before, or that no screen offers, takes nothing from the exact match.
            val stale = chosen(CategoryChoice.Reuse)
            assertEquals(mapOf(Unchanged to 1, NeedsChoice to 1), stale.categories())
            assertEquals(mapOf(Stored to 1, NeedsChoice to 1), stale.assignments())
            assertEquals(listOf(exact), stale.effectsOf<MergeEffect.FileTitle>().map { it.category })
            assertEquals(emptyList(), stale.effectsOf<MergeEffect.ReuseCategory>())
            assertEquals(listOf(CategoryQuestion(other, "open", canReuse = false, isUnanswered = true)), stale.categoryQuestions())
            assertEquals(mapOf(Unchanged to 1, Stored to 1), chosen(CategoryChoice.Rename("Other")).categories())
            assertEquals(mapOf(Unchanged to 1, MergeOutcome.NotSelected to 1), chosen(CategoryChoice.Skip).categories())
        }
        // The exact match keeps what it became under a new name, and the old name is another category now.
        val moved = listOf(live("y", "Moved"), live("z", "Open"))
        val facts = komikku { category("Open", 0); category("moved", 1); category("open", 2) }
            .compareWith(library(null, live = moved, baselines = listOf(baseline("by", "y", "Open"))))
        val plan = MergePlan(facts, consenting(K).change(categories = mapOf(1 to CategoryChoice.Reuse, 2 to CategoryChoice.Reuse)))
        assertEquals(listOf(1 to false, 2 to true), plan.categoryQuestions().map { it.category to it.canReuse })
        assertEquals(listOf<MergeEffect>(MergeEffect.ReuseCategory(2, moved[1].id)), plan.effects)
        // Two that only resemble it can each have it until both want it.
        val alike = komikku { category("OPEN", 0); category("open", 1) }.compareWith(library(null, live = listOf(live("y", "Open")), baselines = emptyList()))
        assertEquals(listOf(true, true), MergePlan(alike, consenting(K)).categoryQuestions().map { it.canReuse })
        assertEquals(mapOf(Stored to 1, NeedsChoice to 1), MergePlan(alike, consenting(K).change(categories = mapOf(1 to CategoryChoice.Reuse))).categories())
    }

    @Test
    fun everyCategoryQuestionHasAPageOfItsOwn() = decoding {
        val contents = komikku {
            for (at in 0 until 41) category("c$at", at.toLong())
            for (at in 0 until 30) category("Word$at", 100L + at)
            for (at in 0 until TitlePage.ROWS + 1) series(7, "t$at")
        }
        val open = List(41) { live("l$it", "C$it") }
        val plan = MergePlan(contents.compareWith(library(null, live = open + List(30) { live("h$it", "word$it", true) }, baselines = emptyList())), consenting(T, K))
        fun asked(plan: MergePlan, page: Int, titles: Int = 0) = mergePreviewOf(plan, titles, page).let { it.categoryPage to it.categories.map { question -> question.category } }
        val pages = listOf(0 to (0 until 20).toList(), 1 to (20 until 40).toList(), 2 to listOf(40))
        assertEquals(pages, (0..2).map { asked(plan, it) })
        assertEquals(pages[0], asked(plan, -1))
        for (page in listOf(3, 214_748_365, Int.MAX_VALUE)) assertEquals(pages[2], asked(plan, page))
        // Answered questions stay where they are, so that an answer can be changed.
        val answered = MergePlan(plan.facts, plan.choices.change(categories = (0 until 20).associateWith { CategoryChoice.Skip }))
        assertEquals(pages, (0..2).map { asked(answered, it) })
        assertEquals(setOf(false), mergePreviewOf(answered, 0, 0).categories.mapTo(HashSet()) { it.isUnanswered })
        // Titles turn their own pages, and neither kind tells of what is hidden.
        val both = mergePreviewOf(plan, 1, 2)
        assertEquals(1 to listOf(TitlePage.ROWS), both.page.index to both.page.rows.map { it.title })
        assertEquals(pages[2] to 41, asked(plan, 2, titles = 1) to both.categoryQuestions)
        assertEquals(mergePreviewOf(plan, 1, 0).page, both.page)
        assertFalse((0..2).any { "word" in mergePreviewOf(plan, 0, it).toString().lowercase() })
        val off = mergePreviewOf(MergePlan(plan.facts, consenting(T)), 0, 2)
        assertEquals(Triple(0, 0, emptyList<CategoryQuestion>()), Triple(off.categoryPage, off.categoryQuestions, off.categories))
    }

    @Test
    fun twoCategoriesNeverBecomeOneAndAmbiguousOriginsAreNotChosen() = decoding {
        val two = komikku { category("A", 1); category("B", 2); category("Third", 3); category("Fourth", 4) }
        val live = listOf(live("l", "Both"), live("3", "third"), live("4", "fourth"))
        val facts = two.compareWith(library(null, live, listOf(baseline("a", "l", "A"), baseline("b", "l", "B"))))
        val renamed = mapOf(2 to CategoryChoice.Rename("New"), 3 to CategoryChoice.Rename(" new "))
        assertEquals(mapOf(NeedsChoice to 4), MergePlan(facts, consenting(K).change(categories = renamed)).categories())
        val twins = file(withS = false).compareWith(library(null, baselines = bothKnown + baseline("bx2", "x", "Secret", true)))
        assertEquals(mapOf(NeedsChoice to 1), MergePlan(twins, consenting(T, K)).categories())
    }

    @Test
    fun aTakenRenameGetsOneAnswerAndLeavesTheHiddenCountsAlone() = decoding {
        val contents = komikku {
            category("Taken", 1); category("Fresh secret", 2) { varint(900, 1) }; category("Third", 3)
            series(7, "N") { varint(17, 2) }
        }
        val facts = contents.compareWith(library(null, live = bothLive + live("t", "taken")))
        val before = MergePlan(facts, consenting(T, K))
        for (name in listOf("fresh SECRET ", "secret", "open", "third", " ")) {
            val after = MergePlan(facts, before.choices.change(categories = mapOf(0 to CategoryChoice.Rename(name))))
            assertEquals(before.counts, after.counts, "a taken name")
            assertEquals(before.hidden, after.hidden)
            assertEquals(before.effects, after.effects)
            assertEquals(mergePreviewOf(before, 0).copy(revision = 0), mergePreviewOf(after, 0).copy(revision = 0))
        }
    }

    @Test
    fun whatIsHiddenIsOnlyCountedInWhatAScreenGets() = decoding {
        val contents = komikku {
            category("Word1", 1) { varint(900, 1) }; category("Word2", 2) { varint(900, 1) }; category("word3", 3); category("Open", 4)
            series(7, "Word4") { text(3, "Word5"); varint(17, 1); chapter("Word6", "Word7") }
            series(7, "Word8") { text(3, "Word9"); varint(17, 2) }
            series(7, "Word10") { text(3, "Word11"); varint(17, 3) }
            series(7, "shown") { text(3, "Visible"); varint(17, 4) }
            series(9, "Word4 local") { text(3, "Word12") }
        }
        val local = ("9" to "Word4 local") to (storedTitle("Word4 local", shown = "Word13", categories = setOf("x")).second)
        val library = FakeLibrary(mapOf(local), listOf(live("x", "Word1", true), live("w", "Word3", true)), listOf(baseline("b", "x", "Word1", true)), mapOf("9" to "Word14"))
        for (choices in listOf(consenting(T, K, R, H, Q), MergeChoices(setOf(T, K)), MergeChoices(setOf(T)))) {
            val plan = MergePlan(contents.compareWith(library), choices)
            val preview = mergePreviewOf(plan, 0)
            assertEquals(listOf("Visible"), preview.page.rows.map { it.name })
            val told = listOf(preview, plan.facts, plan.basis, plan.choices, plan.effects, plan.facts.titles, plan.facts.categories).joinToString { it.toString() }
            assertFalse("word" in told.lowercase(), told)
            assertFalse((0..4).any { title -> TitleValue.entries.any { title != 3 && plan.isOffered(MergeItem.Title(title, it)) } })
        }
    }

    @Test
    fun theSourceOfAVisibleTitleIsNamedOnceAndAPrivateNameIsNeverReplaced() = decoding {
        val contents = komikku { series(7, "S"); source(7, "Site") }
        suspend fun plan(label: String?, vararg groups: PreviewGroup) = MergePlan(contents.compareWith(FakeLibrary(mapOf(shownS), labels = mapOf("7" to label))), consenting(*groups))
        val named = plan(null, T)
        assertEquals(listOf<MergeEffect>(MergeEffect.LabelSource("7", "Site")), named.effects)
        assertEquals(MergeResult.Changes, named.result)
        assertEquals(mapOf(Unchanged to 1), named.totals() - MergeOutcome.NotSelected)
        for (plan in listOf(plan("Site", T), plan("Other", T), plan(null, K, R, H))) assertTrue(plan.effects.isEmpty())
        assertEquals(MergeResult.Unchanged, plan("Other", T).result)
        val hidden = MergePlan(contents.compareWith(library()), consenting(T))
        assertTrue(hidden.effects.isEmpty())
        // A name that an older library kept without saying where it came from.
        suspend fun unproven(label: String, vararg groups: PreviewGroup) =
            MergePlan(contents.compareWith(FakeLibrary(mapOf(shownS), labels = mapOf("7" to label), permitted = emptySet())), consenting(*groups)).effects
        assertEquals(listOf<MergeEffect>(MergeEffect.LabelSource("7", "Site")), unproven("Site", T))
        for (effects in listOf(unproven("Other", T), unproven("Site", K, R, H, Q))) assertEquals(emptyList(), effects)
    }

    @Test
    fun storedLabelsShowOnlyWithTheirOwnEvidence() {
        val known = LabelEvidence("Site", "Site")
        fun label(file: String? = null, stored: LabelEvidence? = known, visible: Boolean = true, shown: Boolean = true, source: String = "7") = sourceLabel(source, file, stored, visible, shown)
        assertEquals("LabelEvidence", "${LabelEvidence("Private", null)}")
        assertEquals(SourceLabelDecision(ShownSource.Stored("Site"), false), label())
        assertEquals(ShownSource.Id("7"), label(stored = LabelEvidence("Site", null)).shown)
        assertEquals(ShownSource.Id("7"), label(stored = LabelEvidence("Private", "Site")).shown)
        assertEquals(ShownSource.Id("7"), label(visible = false).shown)
        assertEquals(ShownSource.Id("7"), label(stored = null).shown)
        assertEquals(SourceLabelDecision(ShownSource.Stored("Site"), false), label(file = "Other"))
        assertEquals(SourceLabelDecision(ShownSource.FromFile("Site"), true), label(file = "Site", stored = LabelEvidence("Site", null)))
        assertEquals(SourceLabelDecision(ShownSource.FromFile("Site"), true), label(file = "Site", stored = null))
        assertEquals(SourceLabelDecision(ShownSource.FromFile("Q"), false), label(file = "Q", stored = LabelEvidence("P", null)))
        assertEquals(SourceLabelDecision(null, false), label(file = "Site", shown = false))
        assertEquals(SourceLabelDecision(ShownSource.DeviceFiles, false), label(file = "Site", source = "0"))
    }

    @Test
    fun anUndoneFilingStaysUndoneUnderAnotherSpelling() = decoding {
        val contents = komikku { category("reading", 1); series(7, "S") { varint(17, 1) }; series(7, "T") { varint(17, 1) } }
        val titles = mapOf(storedTitle("S", baselines = setOf("b")), storedTitle("T"))
        val facts = contents.compareWith(FakeLibrary(titles, listOf(live("r", "Reading")), listOf(baseline("b", "r", "Reading"))))
        val plan = MergePlan(facts, consenting(K).change(categories = mapOf(0 to CategoryChoice.Reuse)))
        assertEquals(mapOf(KeptLocal to 1, Stored to 1), plan.assignments())
        assertEquals(listOf(1), plan.effectsOf<MergeEffect.FileTitle>().map { it.title })
    }

    @Test
    fun namesThatClashInTheFileAreSettledByRenamingOrSkipping() = decoding {
        val contents = komikku { category("Work", 1); category(" work ", 2); series(7, "a") { varint(17, 1) }; series(7, "b") { varint(17, 2) } }
        val facts = contents.compareWith(FakeLibrary())
        fun plan(vararg choices: Pair<Int, CategoryChoice>) = MergePlan(facts, consenting(T, K).change(categories = choices.toMap()))
        val open = plan()
        assertEquals(mapOf(NeedsChoice to 2), open.categories())
        assertEquals(listOf(0 to true, 1 to true), open.categoryQuestions().map { it.category to it.isUnanswered })
        val renamed = plan(1 to CategoryChoice.Rename("Other"))
        assertEquals(listOf(MergeEffect.StoreCategory(0, "Work", false), MergeEffect.StoreCategory(1, "Other", false)), renamed.effectsOf<MergeEffect.StoreCategory>())
        assertEquals(mapOf(Stored to 2), renamed.assignments())
        assertEquals(mapOf(Stored to 1, MergeOutcome.NotSelected to 1), plan(0 to CategoryChoice.Skip).categories())
        assertEquals(mapOf(NeedsChoice to 2), plan(1 to CategoryChoice.Rename("WORK")).categories())
        assertEquals(mapOf(NeedsChoice to 2), plan(0 to CategoryChoice.Reuse, 1 to CategoryChoice.Reuse).categories())
        // The next import finds each by the name it had in the file.
        val replay = FakeLibrary(live = listOf(live("w", "Work"), live("o", "Other")), baselines = listOf(baseline("1", "w", "Work"), baseline("2", "o", " work ")))
        assertEquals(mapOf(Unchanged to 2), MergePlan(contents.compareWith(replay), consenting(K)).categories())
        val private = MergePlan(contents.compareWith(FakeLibrary(live = listOf(live("w", "WORK", true)))), plan(1 to CategoryChoice.Rename("Other")).choices)
        assertEquals(mapOf(NeedsChoice to 2), private.categories())
        assertEquals(emptyList(), private.categoryQuestions())
    }

    @Test
    fun aSeparateCollectionTellsOfNoOverlapWithWhatItWithholds() = decoding {
        val shown = setOf("7" to "S", "0" to "entry")
        val contents = komikku {
            category("Secret", 0)
            series(7, "S") { varint(17, 0) }
            series(0, "entry") { message(600) { (1..5).forEach { varint(it, 0) }; text(6, "m"); text(7, "S"); varint(8, 7) } }
        }
        assertFalse(contents.compareWith(library(null, shown = shown), separately).overlaps)
        assertTrue(contents.compareWith(FakeLibrary(shown = shown), separately).overlaps)
    }

    @Test
    fun newLabelsComeInTheOrderOfTheFile() = decoding {
        val ids = (20L downTo 1L).map { it * 7919 }
        val contents = komikku { for (id in ids) { series(id, "s"); source(id, "Site $id") } }
        val known = ids.associate { storedTitle("s", facts = ImportedTitleFacts("$it", "s")) }
        assertEquals(ids.map { "$it" }, MergePlan(contents.compareWith(FakeLibrary(known)), consenting(T)).effectsOf<MergeEffect.LabelSource>().map { it.source })
    }
}
