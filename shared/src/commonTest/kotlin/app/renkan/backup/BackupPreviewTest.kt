package app.renkan.backup

import app.renkan.backup.Omission.MissingRecord
import app.renkan.backup.Omission.NeedsCategories
import app.renkan.backup.Omission.NeedsChoice
import app.renkan.backup.Omission.NeedsMember
import app.renkan.backup.Omission.NeedsTitle
import app.renkan.backup.Omission.NoReadingSelected
import app.renkan.backup.Omission.NotSelected
import app.renkan.backup.Omission.Repeated
import app.renkan.backup.Omission.Unclear
import app.renkan.catalog.proto
import app.renkan.library.LibraryCategory
import app.renkan.library.storage.CategoryId
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupPreviewTest {

    @Test
    fun unusableLabelsAndTitlesNeverReachThePreview() = decoding {
        val shown = preview {
            source(7, "unsafe\u0000label")
            source(8, "unsafe\nlabel")
            series(7, "a") { text(3, "unsafe\u0000title") }
            series(8, "b")
        }
        assertEquals(listOf("7", "8"), shown.titles.rows.map { it.source })
        assertNull(shown.titles.rows.first().title)
    }

    @Test
    fun aSelectionCannotChangeAfterItWasCounted() = decoding {
        val groups = DefaultGroups.toMutableSet()
        val contents = androidContents(decoded { series(1, "a") })
        val decisions = RestoreDecisions(contents, groups)
        val shown = previewOf(contents, PreviewSelection(groups), emptyList())
        groups.clear()
        assertEquals(DefaultGroups, shown.selection.groups)
        assertNull(decisions.title(0))
    }

    private val everything = PreviewGroup.entries.toSet()

    private suspend fun preview(
        groups: Set<PreviewGroup> = everything,
        library: List<LibraryCategory>? = emptyList(),
        page: Int = 0,
        supported: Set<PreviewGroup> = SupportedGroups,
        fields: Fields,
    ): BackupPreview = previewOf(androidContents(decoded(fields = fields)), PreviewSelection(groups, page), library, supported)

    private fun BackupPreview.count(group: PreviewGroup) = groups.single { it.group == group }.count

    private fun hidden(name: String, order: Long): Fields = { category(name, order) { varint(900, 1) } }

    @Test
    fun nothingOfAHiddenTitleIsShown() = decoding {
        val fields: Fields = {
            hidden("SECRET category", 1)()
            category("Open", 2)
            source(7, "SECRET source")
            source(8, "Shared")
            source(9, "SECRET unreferenced")
            series(7, "SECRET key") {
                text(3, "SECRET title"); text(110, "SECRET note"); text(800, "SECRET custom")
                text(9, "https://secret.example/SECRET")
                varint(17, 1); varint(17, 2)
                chapter("SECRET chapter")
                message(104) { text(1, "SECRET chapter"); varint(2, 1_699_999_999_123) }
                message(18) { varint(1, 1); varint(2, 2); text(5, "SECRET tracker") }
            }
            series(8, "open") { text(3, "Visible"); varint(17, 2) }
            message(600) { text(1, "SECRET search"); text(2, "SECRET query"); varint(4, 7) }
        }
        for (groups in listOf(everything, everything - PreviewGroup.Categories, emptySet())) {
            val shown = preview(groups, fields = fields)
            assertFalse("SECRET" in shown.toString(), "$groups")
            assertFalse("1699999999123" in shown.toString(), "$groups")
            assertEquals(listOf("Visible"), shown.titles.rows.map { it.title })
            assertEquals(listOf("Shared"), shown.titles.rows.map { it.source })
            assertEquals(1, shown.titles.hidden)
            assertEquals(0, shown.titles.blocked)
        }
    }

    @Test
    fun aHiddenTitleIsIncludedWithItsCategoryAndLeftOutWithoutIt() = decoding {
        val fields: Fields = { hidden("Private", 0)(); series(1, "a") { varint(17, 0); chapter("x") { varint(4, 1) } }; series(1, "b") }
        assertEquals(RecordCount(2, 2, emptyMap()), preview(fields = fields).count(PreviewGroup.Titles))
        val without = preview(everything - PreviewGroup.Categories, fields = fields)
        assertEquals(RecordCount(2, 1, mapOf(NeedsCategories to 1)), without.count(PreviewGroup.Titles))
        assertEquals(0, without.count(PreviewGroup.Reading).included)
    }

    @Test
    fun doubtAboutVisibilityWithholds() = decoding {
        val cases = mapOf<String, Fields>(
            "missing category" to { category("Open", 1); series(1, "a") { text(3, "SECRET"); varint(17, 1); varint(17, 9) } },
            "shared order" to { category("Open", 1); hidden("Private", 1)(); series(1, "a") { text(3, "SECRET"); varint(17, 1) } },
            "one hidden copy" to {
                hidden("Private", 1)()
                series(1, "a") { text(3, "SECRET") }
                series(1, "a") { text(3, "SECRET"); varint(17, 1) }
            },
            "storage would join the names" to { hidden("SECRET ", 1)(); category("secret", 2); series(1, "a") { text(3, "SECRET"); varint(17, 2) } },
            "merges a hidden title" to {
                hidden("Private", 1)()
                series(1, "member") { varint(17, 1) }
                series(0, "merged") {
                    text(3, "SECRET")
                    message(600) { (1..5).forEach { varint(it, 0) }; text(6, "merged"); text(7, "member"); varint(8, 1) }
                }
            },
        )
        cases.forEach { (name, fields) ->
            val shown = preview(fields = fields)
            assertEquals(emptyList(), shown.titles.rows, name)
            assertFalse(shown.toString().contains("SECRET", ignoreCase = true), name)
        }
    }

    @Test
    fun unrelatedTitlesStayEligibleAndEveryCountAddsUp() = decoding {
        val fields: Fields = {
            category("Open", 1)
            series(1, "twice") { chapter("x") }
            series(1, "twice") { chapter("x") }
            series(2, "twice") {
                text(3, "Other source"); varint(17, 1)
                chapter("x"); chapter("x"); chapter("y") { varint(4, 1) }
                listOf("x", "y", "gone").forEach { message(104) { text(1, it); varint(2, 5) } }
            }
        }
        for (group in PreviewGroup.entries) for (groups in listOf(everything, everything - group, setOf(group))) {
            preview(groups, fields = fields).groups.forEach { (kind, count) -> assertEquals(count.inFile, count.included + count.omitted.values.sum(), "$groups $kind $count") }
        }
        val all = preview(fields = fields)
        assertEquals(RecordCount(3, 1, mapOf(Unclear to 2)), all.count(PreviewGroup.Titles))
        assertEquals(RecordCount(3, 1, mapOf(Unclear to 1, MissingRecord to 1)), all.count(PreviewGroup.History))
        assertEquals(0, preview(everything - PreviewGroup.Titles, fields = fields).count(PreviewGroup.History).included)
        assertEquals(listOf(2), all.titles.rows.map { it.position }, "blocked titles are counted, not listed")
        assertEquals(2, all.titles.blocked)
        assertEquals(mapOf(BlockReason.SameSeriesKey to 2), all.blocked)
    }

    @Test
    fun onlyStorageNamesConflictAndHiddenOnesAreCounted() = decoding {
        val library = listOf(LibraryCategory(CategoryId("1"), "Reading", hidden = false), LibraryCategory(CategoryId("2"), "Quiet", hidden = true))
        val fields: Fields = { category(" reading ", 1); category("quiet", 2); hidden("Mine", 3)(); category("New", 4) }
        assertEquals(CategoryConflicts(listOf("reading"), visible = 1, hidden = 1), preview(library = library, fields = fields).conflicts)
        assertEquals(CategoryConflicts(emptyList(), 0, 0), preview(everything - PreviewGroup.Categories, library, fields = fields).conflicts)
        assertEquals(CategoryConflicts(emptyList(), 0, 0), preview(library = emptyList(), fields = fields).conflicts)
        assertNull(preview(library = null, fields = fields).conflicts)
    }

    @Test
    fun storedNamesAreOrderedAsTheirFoldedTextIs() {
        val names = listOf("", " ", "a", " A", "a ", "B", "b\u2003", "ab", "a b", "A B\n", "Ä", "ä", "\u212A", "k", "K", "[", "_")
        fun folded(name: String) = name.trim().map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
        for (one in names) for (other in names) assertEquals(folded(one).compareTo(folded(other)).sign, storedNameOrder.compare(one, other).sign, "'$one' '$other'")
    }

    private fun open(name: String) = LibraryCategory(CategoryId(name), name, hidden = false)

    @Test
    fun namesMatchAsStorageMatchesThem() = decoding {
        // Trimmed like the writer, and only ASCII letters ignore case.
        assertEquals(1, preview(library = listOf(open("reading")), fields = { category("\u2003READING\n", 1) }).conflicts?.visible)
        for ((own, other) in listOf("ä" to "Ä", "\u212A" to "k", "a  b" to "a b")) {
            assertEquals(0, preview(library = listOf(open(own)), fields = { category(other, 1) }).conflicts?.visible, other)
        }
    }

    @Test
    fun conflictDetailsAreBounded() = decoding {
        val names = (1..30).map { "$it" + "x".repeat(5_000) }
        val conflicts = preview(library = names.map(::open), fields = { names.forEachIndexed { at, name -> category(name, at.toLong()) } }).conflicts!!
        assertEquals(30, conflicts.visible)
        assertEquals(20, conflicts.names.size)
        assertTrue(conflicts.names.all { it.length < 1_000 })
    }

    @Test
    fun openNamesStorageWouldJoinNeedAChoiceAndHideNoTitle() = decoding {
        val shown = preview(library = null) { category("Reading", 1); category("reading ", 2); series(1, "a") { text(3, "Shown"); varint(17, 2) } }
        assertEquals(listOf("Shown"), shown.titles.rows.map { it.title })
        assertEquals(2, shown.clashesInFile.visible)
        assertNull(shown.conflicts)
    }

    @Test
    fun nonmembersAreCountedApartAndNeedTheirReadingData() = decoding {
        val fields: Fields = {
            series(1, "member")
            series(1, "read") { varint(100, 0); chapter("x") { varint(4, 1) } }
            series(1, "opened") { varint(100, 0); chapter("x"); message(104) { text(1, "x"); varint(2, 5) } }
            series(1, "empty") { varint(100, 0); chapter("x") }
        }
        fun included(preview: BackupPreview) = preview.nonmembers.included
        val all = preview(fields = fields)
        assertEquals(1, all.count(PreviewGroup.Titles).inFile)
        assertEquals(3, all.nonmembers.inFile)
        assertEquals(2, included(all))
        assertEquals(1, included(preview(everything - PreviewGroup.History, fields = fields)))
        assertEquals(1, included(preview(everything - PreviewGroup.Reading, fields = fields)))
        assertEquals(0, included(preview(everything - PreviewGroup.Reading - PreviewGroup.History, fields = fields)))
        assertEquals(0, included(preview(everything - PreviewGroup.Titles, fields = fields)))
        assertEquals(listOf(true, false, false, false), all.titles.rows.map { it.isMember })
    }

    @Test
    fun lossesOfTheWholeFileStayWhateverIsSelected() = decoding {
        val fields: Fields = {
            message(104) { text(1, "SECRET setting") }
            message(106) { text(1, "SECRET store") }
            text(99, "SECRET unknown")
            source(3, null)
            series(1, "a") { text(803, "SECRET"); message(104) { text(1, "gone"); varint(2, 0) } }
        }
        val report = decoded(fields = fields).report
        assertTrue(report.losses.map { it.group }.containsAll(listOf(BackupGroup.Backup, BackupGroup.Settings, BackupGroup.ExtensionStores, BackupGroup.Sources)))
        for (groups in listOf(everything, emptySet())) {
            val shown = preview(groups, fields = fields)
            assertEquals(report.losses, shown.losses)
            assertFalse("SECRET" in shown.toString())
        }
    }

    @Test
    fun pagesAreBoundedAndReachTheLastTitle() = decoding {
        val fields: Fields = { repeat(101) { series(1, "$it") { text(3, "T$it") } } }
        assertEquals(50, preview(fields = fields).titles.rows.size)
        val last = preview(page = 2, fields = fields).titles
        assertEquals(listOf("T100"), last.rows.map { it.title })
        assertEquals(101, last.visible)
    }

    @Test
    fun namesThatNeedAChoiceAreNotAlsoCountedAsInTheLibrary() = decoding {
        val library = listOf(LibraryCategory(CategoryId("1"), "Reading", hidden = false))
        val both = preview(library = library, fields = { category("Reading", 1); category("reading ", 2) })
        assertEquals(CategoryConflicts(emptyList(), 0, 0), both.conflicts)
        assertEquals(2, both.clashesInFile.visible)
        assertEquals(mapOf(NeedsChoice to 2), both.count(PreviewGroup.Categories).omitted)
        assertEquals(CategoryConflicts(listOf("Reading"), 1, 0), preview(library = library, fields = { category("Reading", 1) }).conflicts)
        assertEquals(CategoryConflicts(emptyList(), 0, hidden = 1), preview(library = library, fields = hidden("Reading", 1)).conflicts)
    }

    @Test
    fun longTextIsCutBetweenCodePoints() = decoding {
        // The odd letter puts the limit of 200 inside a pair.
        val title = preview { series(1, "a") { text(3, "a" + "😀".repeat(20_000)) } }.titles.rows.single().title
        assertEquals("a" + "😀".repeat(99) + "…", title)
    }

    private fun merge(member: String, source: Long = 1): Fields = { message(600) { (1..5).forEach { varint(it, 0) }; text(6, "merged"); text(7, member); varint(8, source) } }

    @Test
    fun anEntryKeepsItsMembersOnlyTogether() = decoding {
        fun fields(vararg members: String): Fields = {
            hidden("Private", 1)()
            series(1, "a"); series(1, "b"); series(1, "quiet") { varint(17, 1) }
            series(0, "merged") { members.forEach { merge(it)() } }
        }
        suspend fun count(vararg members: String, groups: Set<PreviewGroup> = everything) = preview(groups, supported = everything, fields = fields(*members)).count(PreviewGroup.MergedSeries)
        assertEquals(RecordCount(2, 2, emptyMap()), count("a", "b"))
        assertEquals(RecordCount(2, 0, mapOf(Unclear to 2)), count("a", "gone"))
        assertEquals(RecordCount(2, 0, mapOf(NeedsTitle to 2)), count("a", "b", groups = everything - PreviewGroup.Titles))
        // The entry has no hidden category of its own, so importing it would show what its member hides.
        assertEquals(RecordCount(2, 0, mapOf(Unclear to 2)), count("a", "quiet"))
        assertEquals(RecordCount(2, 0, mapOf(Unclear to 2)), count("a", "quiet", groups = everything - PreviewGroup.Categories))
        val hiddenEntry = preview(supported = everything) { hidden("Private", 1)(); series(0, "merged") { varint(17, 1); merge("gone")() } }
        assertEquals(RecordCount(1, 0, mapOf(Unclear to 1)), hiddenEntry.count(PreviewGroup.MergedSeries))
        val unread = preview(supported = everything) { series(1, "read") { varint(100, 0) }; series(0, "merged") { merge("read")() } }
        assertEquals(RecordCount(1, 0, mapOf(NeedsMember to 1)), unread.count(PreviewGroup.MergedSeries))
    }

    /** The member could be hidden in the other app, and only its own record would say so. */
    @Test
    fun anEntryMergingATitleTheFileLacksIsWithheldWithWhateverMergesIt() = decoding {
        val shown = preview {
            category("Open", 1)
            source(1, "Shared"); source(5, "SECRET merging"); source(6, "SECRET above")
            series(1, "open") { text(3, "Visible"); varint(17, 1) }
            series(5, "merged") { text(3, "SECRET title"); varint(17, 1); merge("open")(); merge("gone")() }
            series(6, "above") { text(3, "SECRET parent"); varint(17, 1); merge("merged", source = 5)() }
        }
        assertEquals(listOf("Visible" to "Shared"), shown.titles.rows.map { it.title to it.source })
        assertFalse("SECRET" in shown.toString())
        assertEquals(2, shown.titles.hidden)
        assertEquals(2, shown.unlistedSources)
        assertEquals(RecordCount(3, 1, mapOf(Unclear to 2)), shown.count(PreviewGroup.Titles))
    }

    /** Its own hidden category hides the entry, but nothing in the file says what the missing title was hidden by. */
    @Test
    fun aHiddenCategoryDoesNotMakeUpForAMissingMember() = decoding {
        val read: Fields = { chapter("x") { varint(4, 1) }; message(104) { text(1, "x"); varint(2, 5) } }
        val fields: Fields = {
            hidden("Private", 1)()
            series(1, "entry") { text(3, "SECRET"); varint(17, 1); merge("gone")(); merge("sibling")(); read() }
            series(1, "parent") { text(3, "SECRET"); varint(17, 1); merge("entry")(); read() }
            series(1, "sibling") { text(3, "Visible"); read() }
            series(1, "quiet") { varint(17, 1); read() }
            series(1, "known") { varint(17, 1); merge("quiet")(); read() }
        }
        for (groups in listOf(everything, everything - PreviewGroup.Categories, everything - PreviewGroup.MergedSeries, everything - PreviewGroup.Titles)) {
            val decisions = RestoreDecisions(androidContents(decoded(fields = fields)), groups, everything)
            for (title in 0..1) {
                val name = "$title of $groups"
                assertEquals(if (PreviewGroup.Titles in groups) Unclear else NotSelected, decisions.title(title), name)
                assertEquals(listOf(Unclear, Unclear, Unclear), listOf(decisions.chapter(title, 0), decisions.reading(title, 0), decisions.history(title, 0)), name)
            }
        }
        val decisions = RestoreDecisions(androidContents(decoded(fields = fields)), everything)
        for (title in 2..4) assertEquals(listOf(null, null, null), listOf(decisions.title(title), decisions.reading(title, 0), decisions.history(title, 0)), "$title")
        val shown = preview(fields = fields)
        assertEquals(listOf("Visible"), shown.titles.rows.map { it.title })
        assertFalse("SECRET" in shown.toString())
        assertEquals(RecordCount(5, 3, mapOf(Unclear to 2)), shown.count(PreviewGroup.Titles))
    }

    @Test
    fun whatBelongsToATitleGoesWithIt() = decoding {
        val fields: Fields = {
            series(1, "a") { message(18) { varint(1, 1); varint(2, 2) }; text(800, "Own") }
            series(1, "read") { varint(100, 0); message(18) { varint(1, 1); varint(2, 2) } }
            series(1, "plain")
            message(600) { text(1, "Search") }
            message(610) { varint(1, 1) }
        }
        val all = preview(supported = everything, fields = fields)
        assertEquals(RecordCount(2, 1, mapOf(NoReadingSelected to 1)), all.count(PreviewGroup.Trackers))
        assertEquals(RecordCount(1, 1, emptyMap()), all.count(PreviewGroup.CustomDetails))
        assertEquals(RecordCount(1, 0, mapOf(NoReadingSelected to 1)), all.nonmembers)
        val without = preview(everything - PreviewGroup.Titles, supported = everything, fields = fields)
        assertEquals(RecordCount(2, 0, mapOf(NotSelected to 2)), without.count(PreviewGroup.Titles))
        assertEquals(RecordCount(1, 0, mapOf(NotSelected to 1)), without.nonmembers)
        assertEquals(mapOf(NeedsTitle to 1), without.count(PreviewGroup.CustomDetails).omitted)
        listOf(PreviewGroup.SavedSearches, PreviewGroup.Feeds).forEach { assertEquals(RecordCount(1, 1, emptyMap()), without.count(it)) }
    }

    @Test
    fun categoriesStorageWouldJoinAreLeftForAChoiceAndNeverCombined() = decoding {
        val fields: Fields = {
            category("Reading", 1); category("reading ", 2); category("Other", 3); category(" ", 4); category("Same", 5); category("Same", 6)
            series(1, "a") { varint(17, 1); varint(17, 2); varint(17, 3) }
            series(1, "b") { varint(17, 4) }
        }
        val shown = preview(fields = fields)
        assertEquals(RecordCount(6, 1, mapOf(Unclear to 3, NeedsChoice to 2)), shown.count(PreviewGroup.Categories))
        assertEquals(CategoryConflicts(listOf("Reading", "reading"), visible = 2, hidden = 0), shown.clashesInFile)
        assertEquals(RecordCount(4, 1, mapOf(Unclear to 1, NeedsChoice to 2)), shown.assignments)
        assertEquals(RecordCount(4, 0, mapOf(NotSelected to 4)), preview(everything - PreviewGroup.Categories, fields = fields).assignments)
        assertEquals(mapOf(BlockReason.InvalidIdentity to 1), shown.blocked)
        assertEquals(listOf(0), shown.titles.rows.map { it.position })
    }

    /** A backup may name one category twice for a title, and the library files it there once. */
    @Test
    fun aRepeatedCategoryOfOneTitleIsTakenOnceAndCounted() = decoding {
        val fields: Fields = {
            category("First", 0); hidden("Private", 1)(); category("Same", 2); category("same", 3)
            series(1, "packed") { bytes(17, proto { listOf(0L, 0, 2, 0, 2).forEach(::rawVarint) }) }
            series(1, "mixed") { listOf(1L, 0, 1).forEach { varint(17, it) } }
            series(1, "plain") { varint(17, 0) }
            series(1, "unresolved") { varint(17, 9); varint(17, 9) }
        }
        val contents = androidContents(decoded(fields = fields))
        assertEquals(listOf(0L, 0, 2, 0, 2), contents.snapshot.series[0].categoryOrders)
        val decisions = RestoreDecisions(contents, everything)
        fun assignments(title: Int) = contents.snapshot.series[title].categoryOrders.indices.map { decisions.assignment(title, it) }
        assertEquals(listOf(null, Repeated, NeedsChoice, Repeated, Repeated), assignments(0))
        assertEquals(listOf(null, null, Repeated), assignments(1))
        assertEquals(listOf<Omission?>(null), assignments(2))
        assertEquals(listOf<Omission?>(Unclear, Unclear), assignments(3))

        for (page in 0..1) {
            assertEquals(RecordCount(11, 4, mapOf(Unclear to 2, NeedsChoice to 1, Repeated to 4)), preview(page = page, fields = fields).assignments)
            assertEquals(RecordCount(11, 0, mapOf(NotSelected to 11)), preview(everything - PreviewGroup.Categories, page = page, fields = fields).assignments)
            assertEquals(RecordCount(11, 0, mapOf(Unclear to 2, NeedsTitle to 9)), preview(everything - PreviewGroup.Titles, page = page, fields = fields).assignments)
        }
        assertEquals(RecordCount(4, 3, mapOf(Unclear to 1)), preview(fields = fields).count(PreviewGroup.Titles))
    }

    /** A hidden copy decides for every category the library or the file can't tell from it. */
    @Test
    fun doubtSpreadsThroughNamesAndOrders() = decoding {
        val shown = preview {
            category("SECRET a", 1); hidden("SECRET b", 1)(); category("SECRET A", 2); category("Open", 3)
            series(1, "a") { text(3, "SECRET"); varint(17, 2) }
            series(1, "b") { text(3, "Shown"); varint(17, 3) }
        }
        assertEquals(listOf("Shown"), shown.titles.rows.map { it.title })
        assertFalse("SECRET" in shown.toString())
        assertEquals(mapOf(Unclear to 3), shown.count(PreviewGroup.Categories).omitted)
    }

    @Test
    fun sourcesAreLabelledOnlyByTheirOwnSingleLabel() = decoding {
        val shown = preview {
            source(0, "Local"); source(5, "One"); source(5, "Two"); source(6, null); source(7, "SECRET")
            listOf(0L, 5L, 6L, 8L).forEach { series(it, "a") }
        }
        assertEquals(listOf(null, "5", "6", "8"), shown.titles.rows.map { it.source })
        assertEquals(1, shown.unlistedSources)
    }

    @Test
    fun aPageThatDoesNotExistIsTheNearestOne() = decoding {
        val fields: Fields = { repeat(51) { series(1, "$it") } }
        assertEquals(1, preview(page = Int.MAX_VALUE, fields = fields).titles.index)
        assertEquals(0, preview(page = -1, fields = fields).titles.index)
        assertEquals(TitlePage(0, emptyList(), 0, 0, 0), preview(page = 3) { category("Open", 1) }.titles)
    }
}
