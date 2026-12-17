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
import app.renkan.library.storage.StoredLink
import app.renkan.library.storage.StoredMatch
import app.renkan.library.storage.StoredSearch
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun acceptingOneOfTwoValuesLeavesTheOther() = decoding {
        val plan = title { text(4, "B"); text(6, "E") }
        val accepted = MergePlan(plan.facts, plan.choices.change(items = setOf(MergeItem.Title(0, TitleValue.Artist))))
        assertEquals(mapOf(MergeOutcome.Partial to 1), accepted.of(ImportRecord.Title))
        assertEquals(mapOf(KeptLocal to 1), accepted.of(ImportRecord.TitleField))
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
        for ((stored, incoming, outcome) in listOf(Triple(0f, -0f, KeptLocal), Triple(null, 0f, Unchanged), Triple(42.1f, 42.1f, Unchanged))) {
            val contents = komikku { series(7, "s") { chapter("c") { float(9, incoming) } } }
            val plan = MergePlan(contents.compareWith(FakeLibrary(mapOf(storedTitle("s", storedChapter("c", 0, number = stored))))), consenting(T))
            assertEquals(mapOf(outcome to 1), plan.of(ImportRecord.Chapter))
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
