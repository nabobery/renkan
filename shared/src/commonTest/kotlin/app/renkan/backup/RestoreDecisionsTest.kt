package app.renkan.backup

import app.renkan.backup.Omission.MissingRecord
import app.renkan.backup.Omission.NoReadingSelected
import app.renkan.backup.Omission.Unclear
import app.renkan.backup.Omission.UnknownTime
import app.renkan.backup.Omission.Unsupported
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a writer asks row by row must be what the preview counted. */
class RestoreDecisionsTest {

    private val everything = PreviewGroup.entries.toSet()

    private fun history(key: String, time: Long): Fields = { message(104) { text(1, key); varint(2, time) } }
    private fun merge(member: String): Fields = { message(600) { (1..5).forEach { varint(it, 0) }; text(6, "merged"); text(7, member); varint(8, 1) } }
    private fun tracker(): Fields = { message(18) { varint(1, 1); varint(2, 2) } }

    /** Every kind of exclusion and dependency at once. */
    private val mixed: Fields = {
        category("Open", 1); category("Private", 2) { varint(900, 1) }; category("Twice", 3); category("twice ", 4); category(" ", 5)
        category("Same", 6); category("Same", 7); category("quiet", 8) { varint(900, 1) }; category("Quiet", 9)
        series(1, "plain") {
            varint(17, 1); varint(17, 3)
            chapter("read") { varint(4, 1) }; chapter("marked") { varint(5, 1) }; chapter("new"); chapter("twice") { varint(4, 1) }; chapter("twice"); chapter(" ") { varint(4, 1) }
            listOf("read" to 5L, "new" to 0L, "gone" to 5L, "gone too" to 0L, "twice" to 0L, " " to 0L, "marked" to 5L, "marked" to 6L).forEach { (key, time) -> history(key, time)() }
            tracker()(); text(800, "Own"); varint(17, 1); varint(17, 3)
        }
        series(1, "hidden") { varint(17, 2); chapter("a") { varint(4, 1) }; history("a", 5)(); tracker()() }
        series(1, "lost") { varint(17, 99); chapter("a") { varint(4, 1) }; history("a", 5)() }
        series(1, "copy") { chapter("a") { varint(4, 1) } }
        series(1, "copy") { history("a", 5)() }
        series(1, "joined") { varint(17, 9); chapter("a") { varint(6, 3) } }
        series(1, "outside, read") { varint(100, 0); chapter("a") { varint(4, 1) } }
        series(1, "outside, opened") { varint(100, 0); chapter("a"); history("a", 5)() }
        series(1, "outside, cleared") { varint(100, 0); chapter("a"); history("a", 0)(); tracker()() }
        series(1, "outside") { varint(100, 0); varint(17, 1) }
        series(0, "merges both") { merge("plain")(); merge("outside")() }
        series(0, "merges hidden") { merge("hidden")(); chapter("a") { varint(4, 1) } }
        series(0, "merges blocked") { merge("copy")() }
        series(0, "merges missing") { merge("nowhere")() }
        message(600) { text(1, "Search") }
        message(610) { varint(1, 1) }
    }

    @Test
    fun mixedBlockedAndHiddenRecordsAgreeAcrossEveryFreshSelection() = decoding {
        val contents = androidContents(decoded(AndroidBackupApp.Komikku, fields = mixed))
        for (mask in 0 until 32) {
            val groups = SupportedGroups.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val shown = previewOf(contents, PreviewSelection(groups, 7), emptyList())
            if (!shown.hasFreshContent) continue
            val restore = freshRestoreOf(contents, shown, BackupLimits())
            val titles = restore.titles.toList()
            assertTrue(titles.none { it.facts.seriesKey in setOf("copy", "joined", "lost", "merges hidden", "merges missing", "merges blocked") })
            assertEquals(PreviewGroup.Titles in groups && PreviewGroup.Categories in groups, titles.any { it.mustStayHidden })
            assertTrue(titles.filter { it.mustStayHidden }.all { title -> title.categories.any { restore.categories[it].isHidden == true } })
            assertEquals(shown.chapters.included, titles.sumOf { it.chapters.size })
        }
    }

    private class Counter {
        private var inFile = 0
        private var included = 0
        private val omitted = HashMap<Omission, Int>()
        fun add(omission: Omission?) {
            inFile++
            if (omission == null) included++ else omitted[omission] = (omitted[omission] ?: 0) + 1
        }
        fun count() = RecordCount(inFile, included, omitted)
    }

    @Test
    fun everyRowDecidedAloneAddsUpToThePreview() = decoding {
        val contents = androidContents(decoded(AndroidBackupApp.Komikku, fields = mixed))
        val selections = listOf(everything, emptySet()) + everything.map { everything - it } + everything.map { setOf(it) } + everything.map { setOf(PreviewGroup.Titles, it) }
        for (supported in listOf(SupportedGroups, everything)) for (groups in selections) {
            val decisions = RestoreDecisions(contents, groups, supported)
            val counters = PreviewGroup.entries.associateWith { Counter() }
            val nonmembers = Counter()
            val assignments = Counter()
            contents.snapshot.series.forEachIndexed { title, series ->
                (if (series.isInLibrary.value) counters.getValue(PreviewGroup.Titles) else nonmembers).add(decisions.title(title))
                series.chapters.forEachIndexed { at, chapter -> if (chapter.hasReadingFacts) counters.getValue(PreviewGroup.Reading).add(decisions.reading(title, at)) }
                series.history.indices.forEach { counters.getValue(PreviewGroup.History).add(decisions.history(title, it)) }
                series.trackers.indices.forEach { counters.getValue(PreviewGroup.Trackers).add(decisions.tracker(title, it)) }
                series.mergedSeries.indices.forEach { counters.getValue(PreviewGroup.MergedSeries).add(decisions.merge(title, it)) }
                if (series.customDetails.hasAny) counters.getValue(PreviewGroup.CustomDetails).add(decisions.customDetails(title))
                series.categoryOrders.indices.forEach { assignments.add(decisions.assignment(title, it)) }
            }
            contents.snapshot.categories.indices.forEach { counters.getValue(PreviewGroup.Categories).add(decisions.category(it)) }
            contents.snapshot.savedSearches.indices.forEach { counters.getValue(PreviewGroup.SavedSearches).add(decisions.savedSearch(it)) }
            contents.snapshot.feeds.indices.forEach { counters.getValue(PreviewGroup.Feeds).add(decisions.feed(it)) }
            for (page in listOf(0, 7)) {
                val preview = previewOf(contents, PreviewSelection(groups, page), emptyList(), supported)
                val name = "$groups of $supported"
                assertEquals(counters.mapValues { it.value.count() }, preview.groups.associate { it.group to it.count }, name)
                assertEquals(nonmembers.count(), preview.nonmembers, name)
                assertEquals(assignments.count(), preview.assignments, name)
            }
            assertTrue(counters.values.all { it.count().inFile > 0 })
        }
    }

    /** The order of reasons counts each record once where several apply. */
    @Test
    fun reasonsOfOneTitlesRowsAreTheFirstThatApply() = decoding {
        val contents = androidContents(decoded(AndroidBackupApp.Komikku, fields = mixed))
        val decisions = RestoreDecisions(contents, everything)
        assertEquals(listOf(null, null, null, Unclear, Unclear, Unclear), (0..5).map { decisions.chapter(0, it) })
        assertEquals(listOf(null, UnknownTime, MissingRecord, MissingRecord, Unclear, Unclear, Unclear, Unclear), (0..7).map { decisions.history(0, it) })
        assertEquals(listOf(null, Omission.NeedsChoice, Omission.Repeated, Omission.Repeated), (0..3).map { decisions.assignment(0, it) })
        assertNull(decisions.title(1), "hidden, with its category")
        assertEquals(Omission.NeedsCategories, RestoreDecisions(contents, everything - PreviewGroup.Categories).title(1))
        assertEquals(Omission.NeedsCategories, RestoreDecisions(contents, everything - PreviewGroup.Categories).chapter(1, 0))
        assertEquals(listOf(Unclear, Unclear, Unclear, Unclear), (2..5).map { decisions.title(it) })
        assertEquals(listOf(null, null, NoReadingSelected, NoReadingSelected), (6..9).map { decisions.title(it) })
        assertEquals(listOf(null, Unclear, Unclear, Unclear), (10..13).map { decisions.title(it) })
        assertEquals(Unclear, decisions.reading(11, 0))
        assertNull(decisions.reading(0, 0))
        assertNull(decisions.reading(0, 1))
    }

    @Test
    fun unsupportedGroupsIncludeNothingAndChangeNothingElse() = decoding {
        val contents = androidContents(decoded(AndroidBackupApp.Komikku, fields = mixed))
        val unsupported = everything - SupportedGroups
        assertEquals(setOf(PreviewGroup.Trackers, PreviewGroup.Feeds, PreviewGroup.MergedSeries, PreviewGroup.CustomDetails), unsupported)
        val with = previewOf(contents, PreviewSelection(everything), emptyList())
        val without = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        for (preview in listOf(with, without)) for (group in unsupported) {
            val count = preview.groups.single { it.group == group }
            assertFalse(count.isSupported)
            assertTrue(count.count.inFile > 0)
            assertEquals(mapOf(Unsupported to count.count.inFile), count.count.omitted)
        }
        assertEquals(without.copy(selection = with.selection), with)
        assertEquals(contents.report.losses, with.losses)
    }

    /** Early and current backups both write 0 for a time the app does not know. */
    @Test
    fun historyWithoutATimeIsLeftOutAndQualifiesNoTitle() = decoding {
        val records = mapOf<String, (Long) -> Fields>(
            "current" to { time -> { message(104) { text(1, "a"); varint(2, time) } } },
            "early" to { time -> { earlyHistory("a", time) } },
        )
        records.forEach { (name, record) ->
            suspend fun preview(inChapter: Fields, time: Long) =
                previewOf(androidContents(decoded { series(1, "s") { varint(100, 0); chapter("a") { inChapter() }; record(time)() } }), PreviewSelection(everything), emptyList())
            val cleared = preview({}, 0)
            assertEquals(RecordCount(1, 0, mapOf(NoReadingSelected to 1)), cleared.nonmembers, name)
            assertEquals(RecordCount(1, 0, mapOf(NoReadingSelected to 1)), cleared.groups.single { it.group == PreviewGroup.History }.count, name)
            assertEquals(1, preview({}, 5).nonmembers.included, name)
            for (fact in listOf<Fields>({ varint(4, 1) }, { varint(5, 1) }, { varint(6, 2) })) {
                val marked = preview(fact, 0)
                assertEquals(1, marked.nonmembers.included, name)
                assertEquals(RecordCount(1, 1, emptyMap()), marked.groups.single { it.group == PreviewGroup.Reading }.count, name)
                assertEquals(RecordCount(1, 0, mapOf(UnknownTime to 1)), marked.groups.single { it.group == PreviewGroup.History }.count, name)
            }
        }
    }
}
