package app.renkan.backup

import app.renkan.backup.MergeOutcome.Changed
import app.renkan.backup.MergeOutcome.KeptLocal
import app.renkan.backup.MergeOutcome.Linked
import app.renkan.backup.MergeOutcome.NeedsTitle
import app.renkan.backup.MergeOutcome.NotSelected
import app.renkan.backup.MergeOutcome.Removed
import app.renkan.backup.MergeOutcome.SourceExcluded
import app.renkan.backup.MergeOutcome.Stored
import app.renkan.backup.MergeOutcome.Unchanged
import app.renkan.backup.MergeOutcome.Unclear
import app.renkan.backup.MergeOutcome.Unsupported
import app.renkan.catalog.ProtoWriter
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.MergeBudget
import app.renkan.library.storage.MergeTooLargeException
import app.renkan.library.storage.StoredLink
import app.renkan.library.storage.StoredMatch
import app.renkan.library.storage.StoredChapter
import app.renkan.library.storage.StoredSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MergePlanTest {
    private fun ProtoWriter.read(key: String, time: Long, duration: Long? = null) = message(104) { text(1, key); varint(2, time); duration?.let { varint(3, it) } }

    @Test
    fun runsOfNewChaptersGoBeforeTheNextSharedOneAndKeepTheRestInOrder() {
        fun placed(stored: String, incoming: String): Pair<String, Int>? {
            val (added, kept) = placeChapters(stored.length, incoming.map { c -> stored.indexOf(c).takeIf { it >= 0 } }) ?: return null
            val order = CharArray(stored.length + added.size)
            added.forEach { (from, to) -> order[to] = incoming[from] }
            kept.forEachIndexed { from, to -> order[to] = stored[from] }
            return order.concatToString() to kept.withIndex().count { it.index != it.value }
        }
        assertEquals("ACBD" to 0, placed("", "ACBD"))
        assertEquals("ABCD" to 0, placed("AB", "ABCD"))
        assertEquals("XABYZCW" to 3, placed("ABC", "XAYZCW"))
        assertEquals("UXAVYBZW" to 4, placed("UAVBW", "XAYBZ"))
        assertEquals("ABXC" to 1, placed("ABC", "BX"))
        assertNull(placed("AB", "XY"))
        assertNull(placed("ABC", "CXAY"))
        assertNull(placed("ABC", "CBA"))
        for (order in listOf("XABYZCW", "UXAVYBZW", "ABXC")) assertEquals(order to 0, placed(order, order))
    }

    @Test
    fun newReleasesJoinTheListWithoutChangingWhatIsThere() = decoding {
        for (newestFirst in listOf(false, true)) {
            val contents = komikku {
                series(7, "s") {
                    varint(106, 90)
                    listOf("e", "d", "c", "b", "a").forEachIndexed { i, key ->
                        chapter(key) {
                            varint(10, if (newestFirst) 4L - i else i.toLong())
                            if (key in "abc") varint(11, 90)
                            if (key == "a" || key == "b") varint(4, 1)
                            if (key == "c") varint(6, 4)
                        }
                    }
                    read("a", 5); read("b", 6)
                }
            }
            fun at(position: Int) = if (newestFirst) 2 - position else position
            val chapters = listOf(
                storedChapter("a", at(0), read = true, history = ImportedHistoryFacts(5, null), changedAt = 1), storedChapter("b", at(1), changedAt = 1), storedChapter("c", at(2), changedAt = 1),
            )
            val stored = storedTitle("s", *chapters.sortedBy { it.position }.toTypedArray())
            val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(stored))), MergeChoices(setOf(T, R, H)).change(fillsMissingReading = true))
            assertEquals(mapOf(Stored to 5, Unchanged to 6), plan.totals())
            val added = plan.effectsOf<MergeEffect.StoreChapter>().associate { contents.snapshot.series[0].chapters[it.chapter].key to it.position }
            assertEquals(if (newestFirst) mapOf("e" to 0, "d" to 1) else mapOf("d" to 3, "e" to 4), added)
            val moved = plan.effectsOf<MergeEffect.MoveChapter>().map { it.shift.from to it.shift.to }
            assertEquals(if (newestFirst) listOf(0 to 2, 1 to 3, 2 to 4) else emptyList(), moved)
            assertEquals(4, plan.detailDifferences)
        }
    }

    @Test
    fun chaptersWithoutASharedNeighbourAreUnclearWithEverythingReadOfThem() = decoding {
        for ((stored, incoming) in listOf("AB" to "XY", "ABC" to "CXAY")) {
            val contents = komikku {
                series(7, "s") {
                    incoming.forEach { key -> chapter("$key") { if (key in "XY") varint(4, 1) } }
                    incoming.filter { it in "XY" }.forEach { read("$it", 5) }
                }
            }
            val library = FakeLibrary(mapOf(storedTitle("s", *stored.mapIndexed { i, key -> storedChapter("$key", i) }.toTypedArray())))
            val plan = MergePlan(contents.compareWith(library), consenting(T, R, H))
            assertEquals(2, plan.of(ImportRecord.Chapter)[Unclear])
            assertEquals(mapOf(Unclear to 2), plan.of(ImportRecord.Reading))
            assertEquals(mapOf(Unclear to 2), plan.of(ImportRecord.History))
            assertTrue(plan.effects.isEmpty())
        }
    }

    @Test
    fun everyChoiceOfGroupsCountsTheSameOnMembersAndOthers() = decoding {
        for (added in listOf(true, false)) for (hasBookmark in listOf(false, true)) {
            val contents = everyGroup(added)
            val stored = storedTitle("S", storedChapter("C", 0, bookmarked = true.takeIf { hasBookmark }), added = added)
            val facts = contents.compareWith(FakeLibrary(mapOf(stored)))
            for (mask in 0 until 32) {
                val groups = groupsOf(mask, maskOrder)
                val plan = MergePlan(facts, consenting(*groups.toTypedArray()))
                assertEquals(totalsOf(mask, hasBookmark), plan.totals(), "mask $mask, added $added, bookmark $hasBookmark")
                assertEquals(12, plan.totals().values.sum())
                assertEquals(if (added) 2 else 1, plan.of(ImportRecord.Title).values.sum())
                assertEquals(if (added) 0 else 1, plan.of(ImportRecord.Nonmember).values.sum())
                if (T !in groups) assertTrue(plan.effectsOf<MergeEffect.StoreChapter>().isEmpty() && plan.effectsOf<MergeEffect.StoreReading>().isEmpty())
            }
        }
    }

    @Test
    fun aMissingChapterOfAKnownTitleIsNotSelectedAndWhatWasReadOfItNeedsTheTitle() = decoding {
        val contents = komikku {
            series(7, "s") { chapter("c") { varint(6, 3) }; chapter("e") { varint(4, 1) }; read("c", 5); read("e", 6) }
        }
        val facts = contents.compareWith(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0)))))
        val plan = MergePlan(facts, consenting(R, H))
        assertEquals(mapOf(NotSelected to 2), plan.of(ImportRecord.Chapter))
        assertEquals(mapOf(Stored to 1, NeedsTitle to 1), plan.of(ImportRecord.Reading))
        assertEquals(mapOf(Stored to 1, NeedsTitle to 1), plan.of(ImportRecord.History))
        assertEquals(2, plan.effects.size)
        assertEquals(mapOf(NotSelected to 2), MergePlan(facts, MergeChoices(emptySet())).of(ImportRecord.Chapter))
    }

    @Test
    fun linkedRemovedAndContradictoryTitlesChangeNothingBelowThem() = decoding {
        val contents = komikku { series(7, "s") { chapter("c") { varint(4, 1) }; chapter("new"); read("c", 5) } }
        val id = EditionId("e")
        val closed = mapOf(StoredMatch.Removed(id) to Removed, StoredMatch.Linked(id, setOf(StoredLink.Pages)) to Linked, StoredMatch.Unclear(id) to Unclear)
        for ((stored, outcome) in closed) {
            val facts = contents.compareWith(FakeLibrary(mapOf(("7" to "s") to stored)))
            assertEquals(mapOf(outcome to 3), MergePlan(facts, consenting(T)).totals() - NotSelected)
            val plan = MergePlan(facts, consenting(T, K, R, H))
            assertEquals(mapOf(outcome to 5), plan.totals())
            assertTrue(plan.effects.isEmpty())
            assertEquals(mapOf(outcome to 2), MergePlan(facts, consenting(R)).of(ImportRecord.Chapter))
            assertEquals(MergeResult.AllLeftOut, plan.result)
        }
    }

    @Test
    fun excludedSourcesTakeTheirSearchesAndWhateverMergesThemAlong() = decoding {
        val contents = komikku {
            series(1, "c") { chapter("x") }
            series(2, "b") { merges(1, "c") }
            series(2, "a") { merges(2, "b") }
            series(0, "local") { chapter("x") }
            generatedSearch(1); generatedSearch()
        }
        val plan = MergePlan(contents.compareWith(FakeLibrary(), into(setOf("1", "0"))), consenting(T, Q))
        assertEquals(mapOf(SourceExcluded to 2, Unclear to 2), plan.of(ImportRecord.Title))
        assertEquals(mapOf(SourceExcluded to 2), plan.of(ImportRecord.Chapter))
        assertEquals(mapOf(SourceExcluded to 2), plan.of(ImportRecord.SavedSearch))
        assertTrue(plan.effects.isEmpty())
        assertEquals(mapOf(NotSelected to 2), MergePlan(plan.facts, consenting(T)).of(ImportRecord.SavedSearch))
    }

    private fun ProtoWriter.merges(source: Long, key: String) = message(600) { (1..5).forEach { varint(it, 0) }; text(6, "m"); text(7, key); varint(8, source) }

    @Test
    fun nothingIsComparedBeforeThePersonSaidWhereTheFileBelongs() = decoding {
        val contents = komikku { series(0, "s") }
        fun pending(scope: MergeScope) = IncomingRecords(contents, scope) {}.pending()
        assertEquals(MergeComparison.Pending.Destination, pending(into().copy(destination = null)))
        assertEquals(MergeComparison.Pending.SameProfile, pending(into().copy(isSameProfile = false)))
        assertEquals(MergeComparison.Pending.SameDevice, pending(into().copy(isSameDevice = false)))
        assertNull(pending(into(setOf("0")).copy(isSameDevice = false)))
        assertNull(pending(separately))
    }

    @Test
    fun exactKeysTellTitlesApartWhateverTheirNames() = decoding {
        val keys = listOf("42 A", "42 B", "é", "e\u0301", "Key", "key", " key")
        val contents = komikku { keys.forEach { key -> series(7, key) { text(3, "Same") } } }
        val library = FakeLibrary(mapOf(storedTitle("42 A", shown = "Same", facts = ImportedTitleFacts("7", "42 A", title = "Same"))))
        val plan = MergePlan(contents.compareWith(library), consenting(T))
        assertEquals(mapOf(Unchanged to 1, Stored to 6), plan.of(ImportRecord.Title))
        val separate = MergePlan(contents.compareWith(FakeLibrary(library.titles, shown = setOf("7" to "key")), separately), consenting(T))
        assertEquals(mapOf(Stored to 7), separate.of(ImportRecord.Title))
        assertTrue(separate.facts.overlaps)
        assertFalse(plan.facts.overlaps)
    }

    @Test
    fun fourSourcesWithOnePathStayFourTitles() = decoding {
        val ids = listOf(0, -7, Long.MIN_VALUE, Long.MAX_VALUE)
        val contents = komikku { ids.forEach { id -> series(id, "/same") { chapter("c") } }; generatedSearch(-7) }
        val separate = MergePlan(contents.compareWith(FakeLibrary(), separately), consenting(T))
        assertEquals(8, separate.totals()[Stored])
        assertEquals(ids.map { "$it" }.toSet(), separate.effectsOf<MergeEffect.StoreSource>().map { it.source }.toSet())
        val known = ids.associate { id -> storedTitle("/same", storedChapter("c", 0), facts = ImportedTitleFacts("$id", "/same")) }
        assertEquals(8, MergePlan(contents.compareWith(FakeLibrary(known)), consenting(T)).totals()[Unchanged])
        val excluded = MergePlan(contents.compareWith(FakeLibrary(), separately.copy(excludedSources = setOf("-7"))), consenting(T, Q))
        assertEquals(mapOf(Stored to 6, SourceExcluded to 3), excluded.totals())
        assertTrue(excluded.effectsOf<MergeEffect.StoreSource>().none { it.source == "-7" })
    }

    @Test
    fun repeatedRecordsBlockOnlyWhatTheyMakeUnclear() = decoding {
        val contents = komikku {
            repeat(2) { series(7, "twice") { chapter("c") } }
            series(7, "clean") { chapter("c") }
            series(7, "chapters") { repeat(2) { chapter("c") }; read("c", 5) }
            series(7, "history") { chapter("c"); read("c", 5); read("c", 6) }
        }
        val plan = MergePlan(contents.compareWith(FakeLibrary()), consenting(T, H))
        assertEquals(mapOf(Unclear to 2, Stored to 3), plan.of(ImportRecord.Title))
        assertEquals(mapOf(Unclear to 4, Stored to 2), plan.of(ImportRecord.Chapter))
        assertEquals(mapOf(Unclear to 3), plan.of(ImportRecord.History))
    }

    private val facts = ImportedTitleFacts("7", "s", title = "Old", artist = "A", description = "D", genres = listOf("g"), status = 2, notes = "N")

    private suspend fun title(stored: ImportedTitleFacts = facts, fields: Fields): MergePlan {
        val contents = komikku { series(7, "s") { fields() } }
        return MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", facts = stored)))), consenting(T))
    }

    @Test
    fun whatTheFileLeavesOutNeverDiffersAndAWrittenDefaultDoes() = decoding {
        assertEquals(Unchanged, title {}.of(ImportRecord.Title).keys.single())
        assertEquals(Unchanged, title(ImportedTitleFacts("7", "s")) { text(3, ""); varint(8, 0); text(110, ""); text(4, "") }.of(ImportRecord.Title).keys.single())
        assertEquals(Unchanged, title { text(5, "bad\u0000"); text(7, "g"); text(7, "bad\u0000") }.of(ImportRecord.Title).keys.single())
        val offered = mapOf<TitleValue, Pair<Boolean, Fields>>(
            TitleValue.Title to (false to { text(3, "") }),
            TitleValue.Artist to (true to { text(4, "B") }),
            TitleValue.Description to (true to { text(6, "E") }),
            TitleValue.Genres to (true to { text(7, "h") }),
            TitleValue.Status to (true to { varint(8, 0) }),
            TitleValue.Notes to (false to { text(110, "M") }),
        )
        for ((value, case) in offered) {
            val plan = title(fields = case.second)
            val item = MergeItem.Title(0, value)
            assertEquals(mapOf(KeptLocal to 1), plan.of(ImportRecord.Title), "$value")
            assertEquals(case.first, plan.isOffered(item), "$value")
            assertTrue(plan.effects.isEmpty())
            val accepted = MergePlan(plan.facts, plan.choices.change(items = setOf(item)))
            assertEquals(mapOf((if (case.first) Changed else KeptLocal) to 1), accepted.of(ImportRecord.Title), "$value")
            assertEquals(if (case.first) 1 else 0, accepted.effects.size)
        }
        val lossy = title { text(7, "h"); text(7, "bad\u0000") }
        assertFalse(lossy.isOffered(MergeItem.Title(0, TitleValue.Genres)))
        assertEquals(KeptLocal, lossy.of(ImportRecord.Title).keys.single())
    }

    @Test
    fun listsWithNothingThatCanBeKeptAreLeftOut() = decoding {
        val genres = title { text(7, "bad\u0000") }
        assertEquals(mapOf(Unchanged to 1), genres.of(ImportRecord.Title))
        assertFalse(genres.isOffered(MergeItem.Title(0, TitleValue.Genres)))
        val empty = title { text(7, "") }
        assertEquals(mapOf(KeptLocal to 1), empty.of(ImportRecord.Title))
        assertTrue(empty.isOffered(MergeItem.Title(0, TitleValue.Genres)))
        val translated = facts.copy(excludedTranslators = listOf("a"))
        assertEquals(0, title(translated) { text(108, "bad\u0000") }.detailDifferences)
        assertEquals(1, title(translated) { text(108, "bad\u0000"); text(108, "x") }.detailDifferences)
    }

    @Test
    fun acceptingOneOfTwoValuesLeavesTheOther() = decoding {
        val plan = title { text(4, "B"); text(6, "E") }
        val accepted = MergePlan(plan.facts, plan.choices.change(items = setOf(MergeItem.Title(0, TitleValue.Artist))))
        assertEquals(mapOf(MergeOutcome.Partial to 1), accepted.of(ImportRecord.Title))
        assertEquals(mapOf(KeptLocal to 1), accepted.of(ImportRecord.TitleField))
        assertEquals(listOf<MergeEffect>(MergeEffect.ChangeTitle(EditionId("id-s"), 0, setOf(TitleValue.Artist))), accepted.effects)
    }

    @Test
    fun detailsNobodySeesNeverChangeARecord() = decoding {
        val times: Fields = { varint(13, 1); varint(106, 2); varint(107, 3); varint(14, 4); varint(103, 5); varint(101, 6); varint(105, 7); varint(111, 1); text(108, "x") }
        val plan = title(fields = times)
        assertEquals(mapOf(Unchanged to 1), plan.of(ImportRecord.Title))
        assertEquals(1, plan.detailDifferences)
        assertEquals(MergeResult.Unchanged, plan.result)
        assertEquals(0, title { times(); text(6, "E") }.detailDifferences)
    }

    @Test
    fun aRoundTripThroughTheOtherAppChangesNothingInEitherDirection() = decoding {
        fun export(isFirst: Boolean): Fields = {
            for (t in 0 until 7) series(7, "t$t") {
                varint(106, if (isFirst) 1 else 2)
                if (isFirst && t < 3) varint(107, 5)
                if (t < 4) varint(109, if (isFirst || t > 1) 1 else 2)
                val chapters = if (t < 6) 3 else 2
                for (c in 0 until chapters) chapter("c$c") { if (isFirst && t < 2) varint(11, 5) }
            }
        }
        fun stored(isFirst: Boolean) = FakeLibrary((0 until 7).associate { t ->
            val facts = ImportedTitleFacts("7", "t$t", changedAtSeconds = if (isFirst) 1 else 2, membershipChangedAtSeconds = 5L.takeIf { isFirst && t < 3 })
            storedTitle("t$t", *Array(if (t < 6) 3 else 2) { storedChapter("c$it", it, changedAt = 5L.takeIf { isFirst && t < 2 }) }, facts = facts)
        })
        for (isFirst in listOf(true, false)) {
            val plan = MergePlan(komikku(export(!isFirst)).compareWith(stored(isFirst)), consenting(T))
            assertEquals(mapOf(Unchanged to 27), plan.totals())
            assertEquals(mapOf(Unsupported to 4), plan.of(ImportRecord.TitleField))
            assertEquals(if (isFirst) 7 else 13, plan.detailDifferences)
            assertTrue(plan.effects.isEmpty())
        }
    }

    @Test
    fun membershipIsReportedAndNeverChangedInEitherDirection() = decoding {
        for ((isMember, added, written) in listOf(Triple(true, false, false), Triple(false, true, true), Triple(true, false, true), Triple(true, true, false), Triple(false, false, true))) {
            val contents = komikku { series(7, "s") { if (written) varint(100, if (isMember) 1 else 0) } }
            // The raw value of a title promoted later still says what the first file did.
            val stored = storedTitle("s", added = added, facts = ImportedTitleFacts("7", "s", isInLibrary = false))
            val facts = contents.compareWith(FakeLibrary(mapOf(stored)))
            val plan = MergePlan(facts, consenting(T))
            val differs = if (isMember != added) 1 else 0
            assertEquals(mapOf(Unchanged to 1), plan.of(if (isMember) ImportRecord.Title else ImportRecord.Nonmember))
            assertEquals(differs, plan.membershipDifferences)
            assertEquals(if (differs == 1) mapOf(KeptLocal to 1) else emptyMap(), plan.of(ImportRecord.TitleField))
            assertTrue(plan.effects.isEmpty())
            assertEquals(0, MergePlan(facts, consenting(R)).membershipDifferences)
        }
    }

    @Test
    fun chapterNumbersAreComparedByTheirBits() = decoding {
        val cases = listOf(
            Triple(null, null, Unchanged), Triple(0f, null, Unchanged), Triple(42.1f, null, Unchanged),
            // The library shows a written 0 and shows nothing for a number that was left out.
            Triple(null, 0f, KeptLocal), Triple(null, -0f, KeptLocal), Triple(0f, 0f, Unchanged), Triple(-0f, -0f, Unchanged),
            Triple(0f, -0f, KeptLocal), Triple(-0f, 0f, KeptLocal), Triple(42.1f, 42.1f, Unchanged), Triple(42.1f, 42.2f, KeptLocal),
        )
        for ((stored, incoming, outcome) in cases) {
            val contents = komikku { series(7, "s") { chapter("c") { incoming?.let { float(9, it) } } } }
            val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0, number = stored))))), consenting(T))
            assertEquals(mapOf(outcome to 1), plan.of(ImportRecord.Chapter), "$stored, $incoming")
            assertTrue(plan.effects.isEmpty())
        }
    }

    @Test
    fun noStatusIsStatusZeroAndNoTextIsEmptyText() = decoding {
        for ((stored, incoming, outcome) in listOf(Triple(null, null, Unchanged), Triple(null, 0L, Unchanged), Triple(2, null, Unchanged), Triple(0, 0L, Unchanged), Triple(null, 2L, KeptLocal), Triple(2, 0L, KeptLocal))) {
            val plan = title(ImportedTitleFacts("7", "s", status = stored)) { incoming?.let { varint(8, it) } }
            assertEquals(mapOf(outcome to 1), plan.of(ImportRecord.Title), "status $stored, $incoming")
        }
        for ((stored, incoming, outcome) in listOf(Triple(null, null, Unchanged), Triple(null, "", Unchanged), Triple("A", null, Unchanged), Triple("", "", Unchanged), Triple("A", "", KeptLocal), Triple(null, "A", KeptLocal))) {
            val artist = title(ImportedTitleFacts("7", "s", artist = stored)) { incoming?.let { text(4, it) } }
            assertEquals(mapOf(outcome to 1), artist.of(ImportRecord.Title), "artist $stored, $incoming")
            val contents = komikku { series(7, "s") { chapter("c") { incoming?.let { text(3, it) } } } }
            val translation = MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0, translation = stored))))), consenting(T))
            assertEquals(mapOf(outcome to 1), translation.of(ImportRecord.Chapter), "translation $stored, $incoming")
        }
    }

    @Test
    fun emptyUnchangedLeftOutAndChangedSelectionsAreToldApart() = decoding {
        val contents = komikku { series(7, "s"); generatedSearch(7); generatedSearch(7, name = " ") }
        val facts = contents.compareWith(FakeLibrary(mapOf(storedTitle("s"))))
        assertEquals(MergeResult.NothingSelected, MergePlan(facts, MergeChoices(emptySet())).result)
        assertEquals(MergeResult.NoRecords, MergePlan(facts, consenting(H)).result)
        assertEquals(MergeResult.Unchanged, MergePlan(facts, consenting(T)).result)
        assertEquals(MergeResult.Changes, MergePlan(facts, consenting(Q)).result)
        val separate = contents.compareWith(FakeLibrary(), separately)
        assertEquals(MergeResult.NeedsTitleOrCategory, MergePlan(separate, consenting(Q)).result)
        assertEquals(MergeResult.Changes, MergePlan(separate, consenting(T, Q)).result)
        val blank = komikku { generatedSearch(7, name = " ") }.compareWith(FakeLibrary())
        assertEquals(MergeResult.AllLeftOut, MergePlan(blank, consenting(Q)).result)
    }

    @Test
    fun aSkippedCategoryIsLeftOutAndAMissingOneIsNoRecord() = decoding {
        val library = FakeLibrary(live = listOf(live("y", "Open")))
        val facts = komikku { category("open", 1) }.compareWith(library)
        val skipped = consenting(K).change(categories = mapOf(0 to CategoryChoice.Skip))
        val plan = MergePlan(facts, skipped)
        assertEquals(mapOf(MergeOutcome.NotSelected to 1), plan.of(ImportRecord.Category))
        assertEquals(MergeResult.AllLeftOut, plan.result)
        assertEquals(MergeResult.AllLeftOut, MergePlan(komikku { category("a", 1); category("A", 2) }.compareWith(library, separately), skipped.change(categories = mapOf(0 to CategoryChoice.Skip, 1 to CategoryChoice.Skip))).result)
        // The answer says nothing once the group is off, or when the file has no category.
        assertEquals(MergeResult.NoRecords, MergePlan(facts, skipped.change(groups = setOf(H))).result)
        assertEquals(MergeResult.NothingSelected, MergePlan(facts, skipped.change(groups = emptySet())).result)
        assertEquals(MergeResult.NoRecords, MergePlan(komikku { series(7, "s") }.compareWith(library), skipped).result)
        // Beside a title that is the same, it changes nothing about the answer.
        val both = komikku { category("open", 1); series(7, "s") }.compareWith(FakeLibrary(mapOf(storedTitle("s")), live = listOf(live("y", "Open"))))
        assertEquals(MergeResult.Unchanged, MergePlan(both, skipped.change(groups = setOf(T, K))).result)
    }

    @Test
    fun searchesMatchByEveryPartInKotlinsOrder() = decoding {
        val forms: Fields = {
            generatedSearch(); generatedSearch(0); generatedSearch(0, query = ""); generatedSearch(0, filters = "")
            generatedSearch(0, filters = "[]"); generatedSearch(0, query = "", filters = "[]"); generatedSearch()
        }
        fun stored(source: String = "0", written: Boolean = true, name: String = "Synthetic", query: String? = null, filters: String? = null) = StoredSearch(source, written, name, query, filters)
        val known = listOf(stored(written = false), stored(), stored(query = ""), stored(filters = ""), stored(filters = "[]"), stored(query = "", filters = "[]"))
        val contents = komikku(forms)
        suspend fun searches(contents: BackupContents, stored: List<StoredSearch>) = MergePlan(contents.compareWith(FakeLibrary(searches = stored)), consenting(Q)).of(ImportRecord.SavedSearch)
        assertEquals(mapOf(Stored to 6, MergeOutcome.Repeated to 1), searches(contents, emptyList()))
        assertEquals(mapOf(Unchanged to 6, MergeOutcome.Repeated to 1), searches(contents, known))
        assertEquals(mapOf(Unchanged to 6, MergeOutcome.Repeated to 1), searches(contents, known.reversed()))
        val names = listOf("\uE000", "\uD800\uDC00")
        for (order in listOf(names, names.reversed())) {
            val wide = komikku { order.forEach { generatedSearch(7, name = it) }; generatedSearch(7, name = names[1]) }
            assertEquals(mapOf(Unchanged to 2, MergeOutcome.Repeated to 1), searches(wide, names.map { stored("7", name = it) }))
            assertEquals(mapOf(Unchanged to 1, Stored to 1, MergeOutcome.Repeated to 1), searches(wide, listOf(stored("7", name = names[0]))))
        }
    }

    @Test
    fun theBasisHoldsExactValuesAndIgnoresWhatDoesNotMatter() = decoding {
        val long = "x".repeat(250)
        val contents = komikku { series(7, "s") { text(6, "New"); chapter("c"); read("c", 2000) } }
        suspend fun basis(description: String = long + "a", history: Long = 1000, artist: String? = null, groups: Set<PreviewGroup> = setOf(T, H)): MergeBasis {
            val facts = ImportedTitleFacts("7", "s", description = description, artist = artist)
            val stored = storedTitle("s", storedChapter("c", 0, history = ImportedHistoryFacts(history, null)), facts = facts)
            val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(stored))), MergeChoices(groups))
            assertTrue(plan.effects.isEmpty())
            return plan.basis
        }
        assertEquals(basis(), basis())
        assertNotEquals(basis(), basis(description = long + "b"))
        assertNotEquals(basis(), basis(history = 1500))
        assertEquals(basis(), basis(artist = "Not in the file"))
        assertEquals(basis(groups = setOf(T)), basis(history = 1500, groups = setOf(T)))
        assertNotEquals(basis(), MergePlan(contents.compareWith(FakeLibrary()), MergeChoices(setOf(T, H))).basis)
    }

    private suspend fun basisOf(contents: BackupContents, facts: ImportedTitleFacts, chapter: StoredChapter, groups: Set<PreviewGroup> = setOf(T)): MergeBasis {
        val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", chapter, facts = facts)))), MergeChoices(groups))
        assertTrue(plan.effects.isEmpty())
        return plan.basis
    }

    @Test
    fun theBasisHoldsTheExactChapterDetailsThatTheFileStates() = decoding {
        val details = listOf<Triple<String, Fields, (Long?) -> StoredChapter>>(
            Triple("fetched", { varint(7, 90) }, { storedChapter("c", 0, fetchedAt = it) }),
            Triple("uploaded", { varint(8, 90) }, { storedChapter("c", 0, uploadedAt = it) }),
            Triple("changed", { varint(11, 90) }, { storedChapter("c", 0, changedAt = it) }),
        )
        val title = ImportedTitleFacts("7", "s")
        val silent = komikku { series(7, "s") { chapter("c") } }
        for ((name, fields, stored) in details) {
            val contents = komikku { series(7, "s") { chapter("c", fields = fields) } }
            val bases = listOf(null, 1L, 2L, 90L).map { basisOf(contents, title, stored(it)) }
            assertEquals(4, bases.distinct().size, name)
            assertEquals(bases[1], basisOf(contents, title, stored(1)))
            for (value in listOf(1L, 2L)) assertEquals(basisOf(silent, title, stored(null)), basisOf(silent, title, stored(value)), name)
            assertEquals(basisOf(contents, title, stored(1), setOf(R)), basisOf(contents, title, stored(2), setOf(R)), name)
        }
        // One detail that differs doesn't bring in another that the file leaves out, nor do texts.
        val changed = komikku { series(7, "s") { chapter("c") { varint(11, 90); float(9, 2f) } } }
        assertEquals(
            basisOf(changed, title, storedChapter("c", 0, changedAt = 1, number = 1f, uploadedAt = 5, translation = "A")),
            basisOf(changed, title, storedChapter("c", 0, changedAt = 1, number = 1f, uploadedAt = 6, translation = "B")),
        )
    }

    @Test
    fun theBasisHoldsTheExactTitleDetailsThatTheFileStates() = decoding {
        val none = ImportedTitleFacts("7", "s")
        val details = listOf<Triple<String, Fields, List<ImportedTitleFacts>>>(
            Triple("added", { varint(13, 90) }, listOf(none.copy(addedAtMilliseconds = 1), none.copy(addedAtMilliseconds = 2))),
            Triple("changed", { varint(106, 90) }, listOf(none.copy(changedAtSeconds = 1), none.copy(changedAtSeconds = 2))),
            Triple("membership", { varint(107, 90) }, listOf(none.copy(membershipChangedAtSeconds = 1), none.copy(membershipChangedAtSeconds = 2))),
            Triple("legacy viewer", { varint(14, 90) }, listOf(none.copy(legacyViewer = 1), none.copy(legacyViewer = 2))),
            Triple("viewer", { varint(103, 90) }, listOf(none.copy(viewerFlags = 1), none.copy(viewerFlags = 2))),
            Triple("chapter flags", { varint(101, 90) }, listOf(none.copy(chapterFlags = 1), none.copy(chapterFlags = 2))),
            Triple("update", { varint(105, 90) }, listOf(none.copy(updateStrategy = 1), none.copy(updateStrategy = 2))),
            Triple("details", { varint(111, 1) }, listOf(none.copy(hasDetails = false), none.copy(hasDetails = true))),
            Triple("translators", { text(108, "x") }, listOf(none.copy(excludedTranslators = listOf("a")), none.copy(excludedTranslators = listOf("b")))),
        )
        val chapter = storedChapter("c", 0)
        val silent = komikku { series(7, "s") }
        for ((name, fields, stored) in details) {
            val contents = komikku { series(7, "s", fields) }
            assertEquals(3, (stored + none).map { basisOf(contents, it, chapter) }.distinct().size, name)
            assertEquals(basisOf(contents, stored[0], chapter), basisOf(contents, stored[0], chapter), name)
            assertEquals(1, (stored + none).map { basisOf(silent, it, chapter) }.distinct().size, name)
            assertEquals(1, (stored + none).map { basisOf(contents, it, chapter, setOf(K)) }.distinct().size, name)
            assertTrue("90" !in basisOf(contents, stored[0], chapter).titles.toString())
        }
    }

    @Test
    fun everythingKeptOfATitleIsClaimedToTheLastUnit() = decoding {
        val many = 1000
        val searches = List(many) { StoredSearch("7", true, "n$it", null, null) }
        suspend fun kept(fields: Fields, limit: Long = amplyLimited.maxKeptBytes, rest: Fields = {}): Long {
            val budget = MergeBudget(amplyLimited.copy(maxKeptBytes = limit)) {}
            IncomingRecords(komikku { series(7, "s") { chapter("c") { varint(10, 10_000) }; fields() }; rest() }, into()) {}
                .read(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0, name = null))), searches = searches), budget)
            return budget.keptBytes
        }
        val anchor = kept({})
        val shapes = mapOf<String, Pair<Int, Fields>>(
            // A place in the list of chapters and an entry with the new position, then only the place.
            "new chapters" to (100 to { for (at in 0 until many) chapter("n$at") }),
            "repeated chapters" to (8 to { for (at in 0 until many) chapter("twice") }),
            "last-read records" to (8 to { for (at in 0 until many) read("gone$at", 5) }),
        )
        for ((name, shape) in shapes) {
            val (least, fields) = shape
            val all = kept(fields)
            assertTrue(all - anchor >= least.toLong() * many, "$name: $anchor, $all")
            assertFailsWith<MergeTooLargeException>(name) { kept(fields, anchor) }
            assertFailsWith<MergeTooLargeException>(name) { kept(fields, all - 1) }
            assertEquals(all, kept(fields, all), name)
        }
        val others = mapOf<String, Fields>(
            "missing titles" to { for (at in 0 until many) series(7, "n$at") },
            "new categories" to { for (at in 0 until many) category("n$at", at.toLong()) },
            "known searches" to { for (at in 0 until many) generatedSearch(7, name = "n$at") },
        )
        for ((name, rest) in others) {
            val all = kept({}, rest = rest)
            assertTrue(all - anchor >= 8L * many, "$name: $anchor, $all")
            assertFailsWith<MergeTooLargeException>(name) { kept({}, all - 1, rest) }
            assertEquals(all, kept({}, all, rest), name)
        }
    }

    @Test
    fun storedDetailsThatAreKeptAreClaimedToo() = decoding {
        val translator = "t".repeat(1000)
        val facts = ImportedTitleFacts("7", "s", changedAtSeconds = 1, excludedTranslators = listOf(translator))
        suspend fun kept(title: Fields, chapter: Fields): Long {
            val budget = MergeBudget(amplyLimited) {}
            IncomingRecords(komikku { series(7, "s") { chapter("c", fields = chapter); title() } }, into()) {}
                .read(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0, changedAt = 1), facts = facts))), budget)
            return budget.keptBytes
        }
        val none = kept({}, {})
        assertEquals(none, kept({ varint(106, 1) }, { varint(11, 1) }))
        assertTrue(kept({}, { varint(11, 2) }) >= none + 100)
        assertTrue(kept({ text(108, "x") }, {}) >= none + 2 * translator.length)
    }

    @Test
    fun shownSourcesAndTheOrderOfStoredChaptersAreClaimedToo() = decoding {
        val many = 1000
        suspend fun kept(library: FakeLibrary, limit: Long = amplyLimited.maxKeptBytes, fields: Fields): Long {
            val budget = MergeBudget(amplyLimited.copy(maxKeptBytes = limit)) {}
            IncomingRecords(komikku(fields), into()) {}.read(library, budget)
            return budget.keptBytes
        }
        val titles = (1..many).associate { ("$it" to "s") to storedTitle("s").second }
        val sources: Fields = { for (id in 1..many) series(id.toLong(), "s") }
        val named = FakeLibrary(titles, labels = (1..many).associate { "$it" to "Site" })
        val unnamed = kept(FakeLibrary(titles, labels = named.labels, permitted = emptySet()), fields = sources)
        val all = kept(named, fields = sources)
        assertTrue(all - unnamed >= (2L * "Site".length + 100) * many, "$unnamed, $all")
        assertFailsWith<MergeTooLargeException> { kept(named, all - 1, sources) }

        val stored = FakeLibrary(mapOf(storedTitle("s", *Array(many) { storedChapter("c$it", it) })))
        // Nothing moves, since the new chapter comes after every stored one.
        val none = kept(stored) { series(7, "s") { chapter("c999") } }
        val placed = kept(stored) { series(7, "s") { chapter("c999"); chapter("new") } }
        val unplaced = kept(stored) { series(7, "s") { chapter("new") } }
        assertTrue(placed - maxOf(none, unplaced) >= 100L * many, "$none, $unplaced, $placed")
    }

    @Test
    fun newChaptersDependOnWhichChaptersAreStoredAndWhere() = decoding {
        val contents = komikku { series(7, "s") { chapter("a"); chapter("new") } }
        suspend fun basis(vararg stored: StoredChapter, choices: MergeChoices = consenting(T)) = MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", *stored)))), choices).basis
        val lists = listOf(
            arrayOf(storedChapter("a", 0), storedChapter("y", 1)), arrayOf(storedChapter("a", 0), storedChapter("z", 1)), arrayOf(storedChapter("z", 0), storedChapter("a", 1)),
            arrayOf(storedChapter("a", 0), storedChapter("y", 4)), arrayOf(storedChapter("a", 0)),
            arrayOf(storedChapter("y", 0), storedChapter("a", 1)),
        )
        assertEquals(lists.size, lists.map { basis(*it) }.distinct().size)
        assertEquals(1, lists.take(2).map { basis(*it, choices = consenting(R)) }.distinct().size)
    }

    @Test
    fun aChoiceTakenBackIsStillANewRevision() {
        val first = MergeChoices(setOf(T))
        val back = first.change(changesHidden = true).change(changesHidden = false)
        assertNotEquals(first, back)
        assertEquals(2, back.revision)
    }

    @Test
    fun rowsThatLookAlikeOfferNothing() = decoding {
        val contents = komikku { listOf("a", "b", "c").forEach { key -> series(7, key) { text(4, "B") } } }
        val long = "y".repeat(200)
        val stored = mapOf(storedTitle("a", shown = long + "1"), storedTitle("b", shown = long + "2"), storedTitle("c", shown = "Other"))
        val plan = MergePlan(contents.compareWith(FakeLibrary(stored)), consenting(T))
        assertEquals(listOf(false, false, true), (0..2).map { plan.isOffered(MergeItem.Title(it, TitleValue.Artist)) })
    }
}
