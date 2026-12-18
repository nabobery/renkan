package app.renkan.library.storage

import app.renkan.backup.ANDROID_RESTORE_VERSION
import app.renkan.backup.BackupContents
import app.renkan.backup.BackupLimits
import app.renkan.backup.CategoryChoice
import app.renkan.backup.ClaimState
import app.renkan.backup.Fields
import app.renkan.backup.H
import app.renkan.backup.IncomingRecords
import app.renkan.backup.K
import app.renkan.backup.MergeChoices
import app.renkan.backup.MergeComparison
import app.renkan.backup.MergeDestination
import app.renkan.backup.MergeEffect
import app.renkan.backup.MergeFacts
import app.renkan.backup.MergeItem
import app.renkan.backup.MergeOutcome
import app.renkan.backup.MergePlan
import app.renkan.backup.MergeResult
import app.renkan.backup.MergeScope
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewSelection
import app.renkan.backup.Q
import app.renkan.backup.R
import app.renkan.backup.SupportedGroups
import app.renkan.backup.T
import app.renkan.backup.TitleMatch
import app.renkan.backup.TitleValue
import app.renkan.backup.amplyLimited
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.compareDestination
import app.renkan.backup.consenting
import app.renkan.backup.effectsOf
import app.renkan.backup.everyGroup
import app.renkan.backup.float
import app.renkan.backup.freshRestoreOf
import app.renkan.backup.generatedSearch
import app.renkan.backup.groupsOf
import app.renkan.backup.importGroups
import app.renkan.backup.into
import app.renkan.backup.komikku
import app.renkan.backup.maskOrder
import app.renkan.backup.mergePreviewOf
import app.renkan.backup.of
import app.renkan.backup.previewOf
import app.renkan.backup.separately
import app.renkan.backup.series
import app.renkan.backup.someCollection
import app.renkan.backup.source
import app.renkan.backup.totals
import app.renkan.backup.totalsOf
import app.renkan.catalog.ProtoWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The comparison against real rows. Each library starts as a fresh import, and what no writer makes yet is added by hand. */
class MergeProjectionTest {
    private suspend fun seed(path: String, groups: Set<PreviewGroup> = SupportedGroups, fields: Fields) = seed(path, komikku(fields), groups)

    private suspend fun seed(path: String, contents: BackupContents, groups: Set<PreviewGroup> = SupportedGroups) {
        val shown = previewOf(contents, PreviewSelection(groups), emptyList())
        val attempt = ImportFixture.attempt(collection = someCollection, adapterVersion = ANDROID_RESTORE_VERSION, groups = shown.importGroups())
        val restore = freshRestoreOf(contents, shown, BackupLimits())
        withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
    }

    /** Compares and requires that every row stays as it was. */
    private suspend fun comparison(path: String, contents: BackupContents, scope: MergeScope = into(), limits: MergeLimits = amplyLimited): MergeComparison {
        assertEquals(emptyList(), integrityProblems(path))
        val before = libraryRows(path)
        val found = withLibrary(path) { compareDestination(contents, scope, it, limits) }
        assertEquals(before, libraryRows(path))
        return found
    }

    private suspend fun compared(path: String, contents: BackupContents, scope: MergeScope = into()): MergeFacts =
        assertIs<MergeComparison.Ready>(comparison(path, contents, scope)).facts

    private fun ProtoWriter.read(key: String, time: Long, duration: Long? = null) = message(104) { text(1, key); varint(2, time); duration?.let { varint(3, it) } }

    @Test
    fun everyChoiceOfGroupsCountsTheSameOnStoredMembersAndOthers() {
        for (isMember in listOf(true, false)) libraryTest { path ->
            seed(path) { series(7, "S") { if (!isMember) varint(100, 0); chapter("C") { if (!isMember) varint(5, 1) } } }
            val contents = everyGroup(isMember)
            val facts = compared(path, contents)
            for (mask in 0 until 32) {
                val plan = MergePlan(facts, consenting(*groupsOf(mask, maskOrder).toTypedArray()))
                assertEquals(totalsOf(mask, hasBookmark = !isMember), plan.totals(), "mask $mask, member $isMember")
            }
        }
    }

    @Test
    fun importingTheSameFileAgainChangesNothing() = libraryTest { path ->
        val contents = komikku {
            category("Hidden", 1) { varint(900, 1) }; category(" Open ", 2)
            source(7, "Site")
            series(7, "S") {
                varint(17, 1); varint(17, 2); text(3, " Title "); text(4, ""); text(6, "D\u0000"); text(7, ""); text(7, "g"); varint(8, 0); text(110, "note"); text(108, "t")
                chapter("a") { float(9, Float.fromBits(0x7fc01234)); varint(4, 1); varint(5, 1); varint(10, 3); text(3, "") }
                chapter("b") { varint(6, -1); varint(4, 0) }
                read("a", -5, 0); read("b", 0)
            }
            series(7, "open") { varint(17, 2); chapter("a") { float(9, -0f) } }
            series(0, "S") { varint(100, 0); chapter("a") { varint(5, 1) } }
            generatedSearch(); generatedSearch(7, query = "")
        }
        seed(path, contents)
        val facts = compared(path, contents)
        for (mask in 1 until 32) {
            val plan = MergePlan(facts, consenting(*groupsOf(mask, maskOrder).toTypedArray()))
            assertEquals(emptyList(), plan.effects, "mask $mask")
            assertEquals(MergeResult.Unchanged, plan.result, "mask $mask")
            assertTrue((plan.totals().keys - setOf(MergeOutcome.Unchanged, MergeOutcome.NotSelected, MergeOutcome.UnknownTime)).isEmpty(), "mask $mask ${plan.totals()}")
            assertEquals(0, plan.detailDifferences)
        }
    }

    @Test
    fun newReleasesJoinStoredChaptersByTheirPositions() = libraryTest { path ->
        fun ProtoWriter.release(key: String, order: Long) = chapter(key) { varint(10, order) }
        seed(path) { series(7, "s") { release("a", 0); release("b", 1); release("c", 2) } }
        val contents = komikku { series(7, "s") { listOf("a", "b", "x", "c", "d").forEachIndexed { order, key -> release(key, order.toLong()) } } }
        val plan = MergePlan(compared(path, contents), consenting(T))
        assertEquals(listOf("x" to 2, "d" to 0).toSet(), plan.effectsOf<MergeEffect.StoreChapter>().map { contents.snapshot.series[0].chapters[it.chapter].key to it.position }.toSet())
        val stored = withRawConnection(path) { it.rows("SELECT chapter_id, position FROM imported_chapter ORDER BY position") }
        val moved = plan.effectsOf<MergeEffect.MoveChapter>().map { "${it.shift.chapter.value}|${it.shift.from}" to it.shift.to }
        assertEquals(stored.zip(listOf(1, 3, 4)), moved)
    }

    @Test
    fun onlyTheSameKeyOfTheSameSourceInTheChosenCollectionMatches() = libraryTest { path ->
        val keys = listOf("42 A", "é", "Key", " key", "/same")
        seed(path) { keys.forEach { series(7, it) { text(3, "Same") } }; series(8, "other") }
        rawExecute(
            path, "INSERT INTO import_collection VALUES ('b', 'android')", "INSERT INTO imported_source VALUES ('b', '9', 'Elsewhere')",
            "UPDATE imported_edition SET collection_id = 'b', source_key = '9' WHERE series_key = 'other'",
        )
        val incoming = keys + listOf("42 B", "e\u0301", "key", "other")
        val contents = komikku { incoming.forEach { series(7, it) { text(3, "Same") } }; series(9, "other"); series(0, "/same"); series(Long.MIN_VALUE, "/same") }
        val facts = compared(path, contents)
        assertEquals(keys.indices.toSet(), facts.titles.indices.filter { facts.titles[it] != null }.toSet())
        assertEquals(null, facts.sources["9"])
        assertEquals(mapOf(MergeOutcome.Unchanged to 5, MergeOutcome.Stored to 7), MergePlan(facts, consenting(T)).of(ImportRecord.Title))
    }

    private val links = mapOf(
        "INSERT INTO local_file_binding (id, access_reference, edition_id) SELECT 'f', 'ref', edition_id FROM imported_edition WHERE series_key = 's'" to StoredLink.EditionFile,
        "INSERT INTO local_file_binding (id, access_reference, chapter_id) SELECT 'f', 'ref', chapter_id FROM imported_chapter WHERE chapter_key = 'sibling'" to StoredLink.ChapterFile,
        "INSERT INTO remote_edition SELECT edition_id, 'i', 'k', NULL, 0, 1, 1 FROM imported_edition WHERE series_key = 's'" to StoredLink.RemoteEdition,
        "INSERT INTO manifest_revision (id, chapter_id, revision) SELECT 'm', chapter_id, 1 FROM imported_chapter WHERE chapter_key = 'sibling'" to StoredLink.Pages,
    )

    @Test
    fun anyOtherWayToATitleClosesAllOfIt() {
        val instance = "INSERT INTO source_instance (id, package_name, source_id, profile_id, repository_address, signer, language) VALUES ('i', 'p', 1, 'x', 'a', '${"a".repeat(64)}', 'en')"
        val unlisted = "INSERT INTO remote_chapter SELECT chapter_id, edition_id, 'c', NULL, 0, 0 FROM imported_chapter WHERE chapter_key = 'sibling'"
        val (file, _, remote, _) = links.keys.toList()
        val cases: List<Triple<List<String>, MergeOutcome, Set<StoredLink>?>> = links.map { (sql, link) -> Triple(listOf(sql), MergeOutcome.Linked, setOf(link)) } + listOf(
            Triple(listOf(remote, unlisted), MergeOutcome.Linked, setOf(StoredLink.RemoteEdition, StoredLink.RemoteChapter)),
            Triple(listOf(remote, file), MergeOutcome.Unclear, null),
            Triple(listOf("DELETE FROM imported_chapter WHERE chapter_key = 'sibling'"), MergeOutcome.Unclear, null),
            Triple(listOf("UPDATE imported_chapter SET position = 2147483647 WHERE chapter_key = 'sibling'"), MergeOutcome.Unclear, null),
            Triple(listOf("UPDATE edition SET removed_at = 5 WHERE id IN (SELECT edition_id FROM imported_edition WHERE series_key = 's')", file), MergeOutcome.Removed, null),
        )
        for ((edits, outcome, found) in cases) libraryTest { path ->
            seed(path) { series(7, "s") { chapter("c"); chapter("sibling") }; series(7, "free") { chapter("c") } }
            rawExecute(path, instance, *edits.toTypedArray())
            val contents = komikku { for (key in listOf("s", "free")) series(7, key) { chapter("c") { varint(4, 1) }; chapter("new"); read("c", 5) } }
            val facts = compared(path, contents)
            val closed = assertIs<TitleMatch.Closed>(facts.titles[0])
            if (found != null) assertEquals(found, assertIs<StoredMatch.Linked>(closed.stored).links)
            val plan = MergePlan(facts, consenting(T, K, R, H))
            assertEquals(mapOf(outcome to 5, MergeOutcome.Unchanged to 2, MergeOutcome.Stored to 3), plan.totals(), "$edits")
            assertTrue(plan.effectsOf<MergeEffect.StoreChapter>().all { it.title == 1 })
        }
    }

    private class Claims(val seeded: Fields, val edit: String?, val state: ClaimState, val generation: Long = 0)

    private val here = "SELECT chapter_id FROM imported_chapter"

    @Test
    fun storedReadingDecidesWhatTheFileMayChange() {
        fun says(read: Boolean? = null, page: Long? = null): Fields = { read?.let { varint(4, if (it) 1 else 0) }; page?.let { varint(6, it) } }
        val reset = "INSERT INTO reading_progress (chapter_id, generation) SELECT chapter_id, 1 FROM imported_chapter"
        val cases = listOf(
            Claims(says(), null, ClaimState.Missing),
            Claims(says(read = false), null, ClaimState.Replaceable),
            Claims(says(page = 0), null, ClaimState.Replaceable),
            Claims(says(page = -1), null, ClaimState.Replaceable),
            Claims(says(page = 3), null, ClaimState.Equal),
            Claims(says(read = true, page = 3), null, ClaimState.Equal),
            Claims(says(page = 4), null, ClaimState.Replaceable),
            Claims(says(), "INSERT INTO reading_progress (chapter_id, generation) SELECT chapter_id, 0 FROM imported_chapter", ClaimState.Protected),
            Claims(says(), reset, ClaimState.Protected),
            Claims(says(read = false), reset, ClaimState.Protected),
            Claims(says(page = 3), reset, ClaimState.Protected),
            Claims(says(page = 4), reset, ClaimState.Protected),
            Claims(says(), "INSERT INTO reading_history SELECT chapter_id, 900 FROM imported_chapter", ClaimState.Protected),
            Claims(says(), "UPDATE imported_chapter SET read_at = 900", ClaimState.Replaceable),
            Claims(says(page = 4), "UPDATE imported_chapter SET generation = 1; $reset", ClaimState.Replaceable, generation = 1),
        )
        for ((at, case) in cases.withIndex()) libraryTest { path ->
            seed(path) { series(7, "s") { chapter("c") { case.seeded(this) } } }
            case.edit?.split("; ")?.let { rawExecute(path, *it.toTypedArray()) }
            val contents = komikku { series(7, "s") { chapter("c") { varint(6, 3) } } }
            val facts = compared(path, contents)
            val stored = assertIs<TitleMatch.Open>(facts.titles[0]).chapters[0]?.reading
            assertEquals(case.state, stored?.claim(contents.snapshot.series[0].chapters[0]), "case $at")
            // A chapter without a number can't be told from others, so only the bulk choice applies here.
            val filled = MergePlan(facts, MergeChoices(setOf(R)).change(fillsMissingReading = true)).effectsOf<MergeEffect.SetClaim>()
            assertEquals(if (case.state == ClaimState.Missing) 1 else 0, filled.size, "case $at")
            assertEquals(case.generation, stored?.generation)
        }
    }

    @Test
    fun acceptedItemsNameTheStoredChapterAndItsGeneration() = libraryTest { path ->
        seed(path) {
            series(7, "s") {
                for ((i, key) in listOf("a", "b").withIndex()) chapter(key) { varint(6, 3); varint(5, 1); float(9, i + 1f); varint(10, i.toLong()) }
                read("a", 1000)
            }
        }
        rawExecute(path, "DELETE FROM chapter_bookmark WHERE chapter_id IN ($here WHERE chapter_key = 'a')")
        val contents = komikku { series(7, "s") { for (key in listOf("a", "b")) chapter(key) { varint(4, 1); varint(5, 1) }; read("a", 2000) } }
        val facts = compared(path, contents)
        val ids = withRawConnection(path) { it.texts("$here ORDER BY chapter_key") }.map(::ChapterId)
        val none = MergePlan(facts, consenting(R, H))
        assertEquals(mapOf(MergeOutcome.KeptLocal to 2), none.of(ImportRecord.Reading))
        assertEquals(mapOf(MergeOutcome.KeptLocal to 1), none.of(ImportRecord.History))
        assertEquals(emptyList(), none.effects)
        fun taking(vararg items: MergeItem) = MergePlan(facts, none.choices.change(items = items.toSet()))
        for (at in 0..1) assertEquals(listOf<MergeEffect>(MergeEffect.SetClaim(ids[at], true, 3, 0)), taking(MergeItem.Claim(0, at)).effects)
        assertEquals(listOf<MergeEffect>(MergeEffect.SetBookmark(ids[0], true)), taking(MergeItem.Bookmark(0, 0), MergeItem.Bookmark(0, 1)).effects)
        val history = taking(MergeItem.History(0, 0))
        assertEquals(listOf<MergeEffect>(MergeEffect.StoreHistory(ids[0], 0, 0)), history.effects)
        assertEquals(mapOf(MergeOutcome.Changed to 1), history.of(ImportRecord.History))
    }

    @Test
    fun whatThePersonDidWithCategoriesStands() {
        val file: Fields = {
            category("X", 0) { varint(900, 1) }; category("Y", 1)
            series(7, "S") { varint(17, 0); varint(17, 1); chapter("c") }
        }
        class Case(val act: (LibraryWriter, CategoryId, CategoryId, EditionId) -> Unit, val x: MergeOutcome, val y: MergeOutcome, val isProtected: Boolean)
        val cases = listOf(
            Case({ _, _, _, _ -> }, MergeOutcome.Unchanged, MergeOutcome.Unchanged, true),
            Case({ w, x, _, s -> w.setCategoryMembership(s, x, false) }, MergeOutcome.Unchanged, MergeOutcome.Unchanged, false),
            Case({ w, x, _, _ -> w.renameCategory(x, "Z") }, MergeOutcome.NeedsChoice, MergeOutcome.Unchanged, false),
            Case({ w, x, _, _ -> w.setCategoryHidden(x, false) }, MergeOutcome.NeedsChoice, MergeOutcome.Unchanged, false),
            Case({ w, x, _, _ -> w.deleteCategory(x) }, MergeOutcome.KeptLocal, MergeOutcome.Unchanged, false),
            Case({ w, x, _, s -> w.deleteCategory(x); w.createCategory("X").also { w.setCategoryHidden(it, true); w.setCategoryMembership(s, it, true) } }, MergeOutcome.KeptLocal, MergeOutcome.Unchanged, false),
            Case({ w, _, y, _ -> w.setCategoryHidden(y, true) }, MergeOutcome.Unchanged, MergeOutcome.NeedsChoice, true),
        )
        for ((at, case) in cases.withIndex()) libraryTest { path ->
            seed(path, fields = file)
            withLibrary(path) { db ->
                db.write { writer ->
                    val (x, y) = listOf("X", "Y").map { name -> writer.categories().single { it.name == name }.id }
                    case.act(writer, x, y, writer.editions(writer.series().single().id).single().id)
                }
            }
            val contents = komikku { file(); series(7, "N") { varint(17, 0) } }
            val facts = compared(path, contents)
            val plan = MergePlan(facts, consenting(T, K))
            val expected = listOf(case.x, case.y).groupingBy { it }.eachCount()
            assertEquals(expected, plan.of(ImportRecord.Category), "case $at")
            assertEquals(case.isProtected, assertIs<TitleMatch.Open>(facts.titles[0]).isProtected, "case $at")
            assertTrue(plan.effectsOf<MergeEffect.StoreCategory>().isEmpty())
            val filed = if (case.x == MergeOutcome.Unchanged) listOf(MergeEffect.FileTitle(null, 1, 0, isFiled = false)) else emptyList()
            assertEquals(filed, plan.effectsOf<MergeEffect.FileTitle>(), "case $at")
            assertEquals(case.x == MergeOutcome.Unchanged, plan.effectsOf<MergeEffect.StoreTitle>().isNotEmpty(), "case $at")
        }
    }

    @Test
    fun ambiguousOriginsAndOtherNamesAreReadFromTheirRows() = libraryTest { path ->
        seed(path) { category("X", 0) { varint(900, 1) }; category("Y", 1); category("Unfiled", 2); series(7, "S") { varint(17, 1) } }
        rawExecute(
            path, "INSERT INTO imported_category SELECT 'twin', collection_id, category_id, name, 9, NULL, NULL, hidden FROM imported_category WHERE name = 'X'",
            "INSERT INTO category VALUES ('mine', 'Taken', 0)", "INSERT INTO category VALUES ('é', 'É', 0)",
        )
        val contents = komikku { listOf("X" to 0, "Y" to 1, " taken" to 2, "é" to 3).forEach { (name, order) -> category(name, order.toLong()) { if (name == "X") varint(900, 1) } } }
        val facts = compared(path, contents)
        val plan = MergePlan(facts, consenting(K))
        assertEquals(mapOf(MergeOutcome.NeedsChoice to 2, MergeOutcome.Unchanged to 1, MergeOutcome.Stored to 1), plan.of(ImportRecord.Category))
        val reused = MergePlan(facts, plan.choices.change(categories = mapOf(2 to CategoryChoice.Reuse)))
        assertEquals(listOf(MergeEffect.ReuseCategory(2, CategoryId("mine")), MergeEffect.StoreCategory(3, "é", false)), reused.effects)
    }

    @Test
    fun aCategoryThatTakesTheNameAfterwardsChangesTheBasis() {
        val contents = suspend { komikku { category("Fresh", 1) { varint(900, 1) }; series(7, "N") { varint(17, 1) } } }
        for (isHidden in listOf(false, true)) libraryTest { path ->
            seed(path) { series(7, "other") }
            val before = MergePlan(compared(path, contents()), consenting(T, K))
            assertEquals(1, before.effectsOf<MergeEffect.StoreCategory>().size)
            withLibrary(path) { db -> db.write { writer -> writer.createCategory("FRESH").also { writer.setCategoryHidden(it, isHidden) } } }
            val after = MergePlan(compared(path, contents()), consenting(T, K))
            assertNotEquals(before.basis, after.basis)
            assertEquals(emptyList(), after.effects)
        }
    }

    @Test
    fun aSeparateCollectionMatchesNothingAndOnlyTellsThatSomethingRepeats() = libraryTest { path ->
        seed(path) {
            category("Secret", 0) { varint(900, 1) }
            series(7, "shown"); series(7, "hidden") { varint(17, 0) }; series(7, "gone")
        }
        rawExecute(path, "UPDATE edition SET removed_at = 5 WHERE id IN (SELECT edition_id FROM imported_edition WHERE series_key = 'gone')")
        for ((key, overlaps) in listOf("shown" to true, "hidden" to false, "gone" to false, "new" to false)) {
            val facts = compared(path, komikku { series(7, key) }, separately)
            assertEquals(overlaps, facts.overlaps, key)
            assertEquals(listOf<TitleMatch?>(null), facts.titles)
            assertEquals(mapOf(MergeOutcome.Stored to 1), MergePlan(facts, consenting(T)).of(ImportRecord.Title))
        }
        val lost = compared(path, komikku { category("secret", 0); series(7, "new") { varint(17, 0) } }, separately)
        for (groups in listOf(arrayOf(T), arrayOf(T, K))) assertEquals(mapOf(MergeOutcome.NeedsCategories to 1), MergePlan(lost, consenting(*groups)).of(ImportRecord.Title))
        val twice = compared(path, komikku { repeat(2) { series(7, "shown") }; category("Private", 1) { varint(900, 1) }; series(7, "gone") { varint(17, 1) } }, separately)
        assertEquals(false, twice.overlaps)
    }

    @Test
    fun searchesMatchOnlyWithinTheirCollectionAndByTheirExactText() = libraryTest { path ->
        val forms: Fields = {
            generatedSearch(); generatedSearch(0); generatedSearch(0, query = ""); generatedSearch(0, filters = "")
            generatedSearch(0, query = "", filters = "[]"); generatedSearch(7, name = "\uE000"); generatedSearch(7, name = "\uD800\uDC00")
        }
        seed(path) { category("K"); forms() }
        rawExecute(path, "INSERT INTO import_collection VALUES ('b', 'android')", "INSERT INTO imported_source VALUES ('b', '0', NULL)",
            "INSERT INTO imported_saved_search VALUES ('other', 'b', '0', 1, 'Only there', NULL, NULL)")
        val more: Fields = { forms(); generatedSearch(0, name = "Only there"); generatedSearch(0, filters = "[]") }
        for (fields in listOf(more, { generatedSearch(0, filters = "[]"); generatedSearch(0, name = "Only there"); forms() })) {
            val plan = MergePlan(compared(path, komikku(fields)), consenting(Q))
            assertEquals(mapOf(MergeOutcome.Unchanged to 7, MergeOutcome.Stored to 2), plan.of(ImportRecord.SavedSearch))
        }
        val there = compared(path, komikku(more), into().copy(destination = MergeDestination.Existing(ImportCollectionId("b"))))
        assertEquals(mapOf(MergeOutcome.Unchanged to 1, MergeOutcome.Stored to 8), MergePlan(there, consenting(Q)).of(ImportRecord.SavedSearch))
    }

    @Test
    fun aSourceWithoutALabelGetsTheOneOfAVisibleTitle() = libraryTest { path ->
        seed(path) { category("Secret", 0) { varint(900, 1) }; series(7, "s"); series(8, "t") { varint(17, 0) }; source(9, "Kept"); series(9, "u") }
        val contents = komikku { category("Secret", 0) { varint(900, 1) }; series(7, "s"); series(8, "t") { varint(17, 0) }; series(9, "u"); listOf(7L, 8L, 9L).forEach { source(it, "New $it") } }
        val plan = MergePlan(compared(path, contents), consenting(T))
        assertEquals(listOf<MergeEffect>(MergeEffect.LabelSource("7", "New 7")), plan.effects)
    }

    @Test
    fun theBasisFollowsExactValuesAndNothingElse() = libraryTest { path ->
        val long = "x".repeat(300)
        seed(path) { series(7, "s") { text(6, long + "a"); chapter("c"); read("c", 1000) }; series(7, "other") { text(6, "o") } }
        val contents = komikku { series(7, "s") { text(6, "New"); chapter("c"); read("c", 2000) } }
        suspend fun plan() = MergePlan(compared(path, contents), MergeChoices(setOf(T, R, H)))
        val first = plan()
        assertEquals(mapOf(MergeOutcome.KeptLocal to 1), first.of(ImportRecord.History))
        assertEquals(setOf(TitleValue.Description), assertIs<TitleMatch.Open>(first.facts.titles[0]).differences.map { it.value }.toSet())
        rawExecute(path, "UPDATE imported_edition SET description = 'changed' WHERE series_key = 'other'", "UPDATE imported_edition SET author = 'A'", "UPDATE edition SET favorite = 1")
        assertEquals(first.basis, plan().basis)
        rawExecute(path, "UPDATE imported_edition SET description = '${long}b' WHERE series_key = 's'")
        val second = plan()
        assertNotEquals(first.basis, second.basis)
        rawExecute(path, "UPDATE imported_chapter SET read_at = 1500")
        val third = plan()
        assertNotEquals(second.basis, third.basis)
        assertEquals(listOf(first.counts, first.counts), listOf(second.counts, third.counts))
        rawExecute(path, "UPDATE series SET title = 'Renamed' WHERE id IN (SELECT e.series_id FROM edition e JOIN imported_edition i ON i.edition_id = e.id WHERE i.series_key = 's')")
        assertNotEquals(third.basis, plan().basis)
    }

    @Test
    fun theBasisFollowsTheExactDetailsThatTheFileStates() = libraryTest { path ->
        seed(path) { series(7, "s") { varint(106, 1); varint(101, 1); chapter("c") { varint(11, 1); varint(7, 1) } } }
        val contents = komikku { series(7, "s") { varint(106, 90); chapter("c") { varint(11, 90) } } }
        suspend fun plan(groups: Set<PreviewGroup> = setOf(T)) = MergePlan(compared(path, contents), MergeChoices(groups))
        val first = plan()
        assertEquals(2, first.detailDifferences)
        rawExecute(path, "UPDATE imported_edition SET chapter_flags = 2", "UPDATE imported_chapter SET fetched_at_ms = 2")
        assertEquals(first.basis, plan().basis)
        val bases = mutableListOf(first.basis)
        val off = plan(setOf(R)).basis
        for (edit in listOf("imported_edition SET changed_at_s = 2", "imported_edition SET changed_at_s = NULL", "imported_chapter SET changed_at_s = 2", "imported_chapter SET changed_at_s = NULL")) {
            rawExecute(path, "UPDATE $edit")
            val next = plan()
            assertEquals(first.counts to 2, next.counts to next.detailDifferences)
            bases.add(next.basis)
        }
        assertEquals(5, bases.distinct().size)
        assertEquals(off, plan(setOf(R)).basis)
    }

    @Test
    fun aWrittenZeroIsNoMissingChapterNumber() = libraryTest { path ->
        seed(path) { series(7, "s") { chapter("absent"); chapter("zero") { float(9, 0f) }; chapter("negative") { float(9, -0f) } } }
        suspend fun chapters(number: Float?) =
            MergePlan(compared(path, komikku { series(7, "s") { for (key in listOf("absent", "zero", "negative")) chapter(key) { number?.let { float(9, it) } } } }), consenting(T)).of(ImportRecord.Chapter)
        assertEquals(mapOf(MergeOutcome.Unchanged to 3), chapters(null))
        for (number in listOf(0f, -0f)) assertEquals(mapOf(MergeOutcome.Unchanged to 1, MergeOutcome.KeptLocal to 2), chapters(number), "$number")
    }

    @Test
    fun otherDestinationsAreRefusedAndUnansweredOnesReadNothing() = libraryTest { path ->
        seed(path) { series(7, "s") }
        rawExecute(path, "INSERT INTO import_collection VALUES ('other', 'aidoku')")
        val contents = komikku { series(7, "s") }
        fun existing(id: String) = into().copy(destination = MergeDestination.Existing(ImportCollectionId(id)))
        assertEquals(MergeComparison.Refused.NoSuchCollection, comparison(path, contents, existing("A")))
        assertEquals(MergeComparison.Refused.OtherFormat, comparison(path, contents, existing("other")))
        val nothing = MergeLimits(0, 0, 0, 0, 0)
        assertEquals(MergeComparison.Pending.Destination, comparison(path, contents, into().copy(destination = null), nothing))
        assertEquals(MergeComparison.Pending.SameProfile, comparison(path, contents, into().copy(isSameProfile = false), nothing))
        assertEquals(MergeComparison.Refused.TooLarge, comparison(path, contents, limits = nothing))
    }

    @Test
    fun eachLimitHoldsToTheLastUnit() = libraryTest { path ->
        val description = "ß漫📖"
        seed(path) {
            category("X", 0) { varint(900, 1) }; category("Y", 1); source(7, "Label")
            series(7, "s") { varint(17, 1); text(3, "Title"); text(6, description); text(7, "genre"); chapter("c1") { text(3, "T"); float(9, 1f) }; chapter("c2") }
            generatedSearch(7, query = "query")
        }
        val contents = komikku { category("X", 0) { varint(900, 1) }; series(7, "s") { text(6, "Other"); chapter("c1"); chapter("c2"); chapter("c3") }; series(7, "missing"); generatedSearch(7) }
        val used = withLibrary(path) { db ->
            val incoming = IncomingRecords(contents, into()) {}
            db.readMerge(amplyLimited) { library, budget -> incoming.read(library, budget).let { budget } }
        }
        // The title as imported and as shown, its description and genre, and the two chapters with the number shown for one.
        // IDs count as well.
        val ids = withRawConnection(path) { db ->
            db.long("SELECT (SELECT sum(octet_length(id)) FROM chapter) + (SELECT octet_length(id) FROM edition) + (SELECT sum(octet_length(category_id)) FROM edition_category) + (SELECT sum(octet_length(imported_category_id)) FROM imported_edition_category)")
        }
        val titleBytes = ids + 2L * "Title".length + description.encodeToByteArray().size + "genre".length + "c1c1T1T".length + "c2c2".length
        val exact = MergeLimits(used.queries, used.rows, used.textBytes, titleBytes, used.keptBytes)
        assertIs<MergeComparison.Ready>(comparison(path, contents, limits = exact))
        val short = listOf(
            exact.copy(maxQueries = exact.maxQueries - 1), exact.copy(maxRows = exact.maxRows - 1), exact.copy(maxTextBytes = exact.maxTextBytes - 1),
            exact.copy(maxTitleBytes = exact.maxTitleBytes - 1), exact.copy(maxKeptBytes = exact.maxKeptBytes - 1),
        )
        for (limits in short) assertEquals(MergeComparison.Refused.TooLarge, comparison(path, contents, limits = limits), "$limits")
        // Searches of another collection are looked at too, since no index leads past them.
        rawExecute(path, "INSERT INTO import_collection VALUES ('b', 'android')", "INSERT INTO imported_source VALUES ('b', '7', NULL)",
            *Array(20) { "INSERT INTO imported_saved_search VALUES ('s$it', 'b', '7', 1, 'n', NULL, NULL)" })
        assertEquals(MergeComparison.Refused.TooLarge, comparison(path, contents, limits = exact))
        assertEquals(MergeComparison.Refused.TooLarge, comparison(path, contents, limits = exact.copy(maxRows = exact.maxRows + 19)))
        assertIs<MergeComparison.Ready>(comparison(path, contents, limits = exact.copy(maxRows = exact.maxRows + 20)))
    }

    @Test
    fun theRoundTripOfAnotherAppChangesNothing() {
        fun export(isFirst: Boolean): Fields = {
            for (t in 0 until 7) series(7, "t$t") {
                varint(106, if (isFirst) 1 else 2)
                if (isFirst && t < 3) varint(107, 5)
                if (t < 4) varint(109, if (isFirst || t > 1) 1 else 2)
                for (c in 0 until if (t < 6) 3 else 2) chapter("c$c") { varint(10, 9L - c); if (isFirst && t < 2) varint(11, 5) }
            }
        }
        for (isFirst in listOf(true, false)) libraryTest { path ->
            seed(path, fields = export(isFirst))
            val plan = MergePlan(compared(path, komikku(export(!isFirst))), consenting(T))
            assertEquals(mapOf(MergeOutcome.Unchanged to 27), plan.totals())
            assertEquals(mapOf(MergeOutcome.Unsupported to 4), plan.of(ImportRecord.TitleField))
            assertEquals(if (isFirst) 7 else 13, plan.detailDifferences)
            assertEquals(emptyList(), plan.effects)
        }
    }

    @Test
    fun privateRowsOfTheLibraryReachNoScreen() = libraryTest { path ->
        seed(path) { category("Secret", 0) { varint(900, 1) }; series(7, "Word1") { text(3, "Word2"); varint(17, 0); chapter("Word3", "Word4") }; source(7, "Word5"); series(8, "Word6") { text(3, "Seen") } }
        withLibrary(path) { db -> db.write { writer -> writer.renameCategory(writer.categories().single().id, "Word7") } }
        val contents = komikku { series(7, "Word1") { text(3, "Word8"); chapter("Word3") { varint(4, 1) } }; series(8, "Word6") }
        val plan = MergePlan(compared(path, contents), consenting(T, K, R, H, Q))
        val preview = mergePreviewOf(plan, 0)
        assertEquals(listOf("Seen"), preview.page.rows.map { it.name })
        val told = listOf(preview, plan.basis, plan.facts, plan.facts.titles, plan.facts.categories, plan.facts.sources, plan.effects).joinToString()
        assertTrue("Word" !in told && "Secret" !in told, told)
    }

    @Test
    fun numbersBeyondWhatTheLibraryCountsCloseTheTitle() {
        for (column in listOf("status", "legacy_viewer", "viewer_flags", "chapter_flags", "update_strategy")) libraryTest { path ->
            seed(path) { series(7, "s") { varint(8, 2) } }
            rawExecute(path, "UPDATE imported_edition SET $column = 4294967298")
            assertIs<StoredMatch.Unclear>(assertIs<TitleMatch.Closed>(compared(path, komikku { series(7, "s") { varint(8, 2) } }).titles[0]).stored, column)
        }
    }

    @Test
    fun anEntryThatMergesAHiddenTitleStaysPrivateHoweverThatOneIsClosed() {
        val ofS = "SELECT edition_id FROM imported_edition WHERE series_key = 'S'"
        val closing = listOf(
            "UPDATE imported_edition SET status = 4294967298 WHERE series_key = 'S'", "UPDATE edition SET removed_at = 5 WHERE id IN ($ofS)",
            "INSERT INTO local_file_binding (id, access_reference, edition_id) SELECT 'f', 'ref', edition_id FROM imported_edition WHERE series_key = 'S'",
        )
        for (isHidden in listOf(true, false)) for (edit in closing) libraryTest { path ->
            seed(path) { category("K", 0) { if (isHidden) varint(900, 1) }; series(7, "S") { varint(17, 0) } }
            rawExecute(path, edit)
            val contents = komikku {
                series(7, "S")
                series(0, "entry") { message(600) { (1..5).forEach { varint(it, 0) }; text(6, "m"); text(7, "S"); varint(8, 7) } }
            }
            val plan = MergePlan(compared(path, contents), consenting(T, K))
            assertIs<TitleMatch.Closed>(plan.facts.titles[0])
            assertEquals(if (isHidden) emptyList() else listOf(1), mergePreviewOf(plan, 0).page.rows.map { it.title }, edit)
            assertEquals(if (isHidden) 0 else 1, plan.effectsOf<MergeEffect.StoreTitle>().size, edit)
        }
    }

    @Test
    fun aHiddenNameCountsAlsoBesideAVisibleOneThatLooksTheSame() = libraryTest { path ->
        seed(path) { series(7, "other") }
        // SQLite trims only spaces, so it can hold two names that the app takes for one.
        rawExecute(path, "INSERT INTO category VALUES ('a', 'Secret', 0)", "INSERT INTO category VALUES ('b', char(9) || 'SECRET', 1)")
        val contents = komikku { category("Secret", 0); series(7, "N") { varint(17, 0) } }
        val facts = compared(path, contents)
        val plan = MergePlan(facts, consenting(T, K).change(categories = mapOf(0 to CategoryChoice.Reuse)))
        assertEquals(emptyList(), plan.effects)
        assertEquals(emptyList(), plan.categoryQuestions())
        rawExecute(path, "UPDATE category SET hidden = 0")
        val open = MergePlan(compared(path, contents), plan.choices)
        assertEquals(mapOf(MergeOutcome.NeedsChoice to 1), open.of(ImportRecord.Category))
        assertEquals(listOf(false), open.categoryQuestions().map { it.canReuse })
    }

    @Test
    fun lookingForAnOverlapCostsTheSameWhateverIsHidden() = libraryTest { path ->
        seed(path) { category("X", 0) { varint(900, 1) }; series(7, "s") { varint(17, 0) } }
        rawExecute(path, *Array(200) { "INSERT INTO category VALUES ('k$it', 'K$it', 0)" })
        rawExecute(path, *Array(200) { "INSERT INTO edition_category SELECT edition_id, 'k$it' FROM imported_edition" })
        suspend fun used(key: String) = withLibrary(path) { db ->
            val incoming = IncomingRecords(komikku { series(7, key) }, separately) {}
            db.readMerge(amplyLimited) { library, budget -> incoming.read(library, budget); listOf(budget.queries, budget.rows, budget.textBytes) }
        }
        assertEquals(used("absent"), used("s"))
        // 201 categories, 201 assignments looked at for three reasons, and one collection looked at for four.
        assertEquals(201L + 3 * 201 + 4, used("s")[1])
    }

    @Test
    fun anOverlapFoundEarlyCostsAsMuchAsOneFoundLate() = libraryTest { path ->
        seed(path) { category("K", 0); series(7, "s") { varint(17, 0) }; series(7, "t") }
        val contents = komikku { series(7, "s"); series(7, "t") }
        val used = listOf(0, 1).map { hidden ->
            rawExecute(path, "UPDATE category SET hidden = $hidden")
            withLibrary(path) { db ->
                val incoming = IncomingRecords(contents, separately) {}
                db.readMerge(amplyLimited) { library, budget ->
                    assertTrue(assertIs<IncomingRecords.Read>(incoming.read(library, budget)).overlaps)
                    listOf(budget.queries, budget.rows, budget.textBytes, budget.keptBytes)
                }
            }
        }
        assertEquals(used[0], used[1])
    }

    @Test
    fun aLongEditionIdCountsForItsTitle() = libraryTest { path ->
        seed(path) { series(7, "s") { chapter("c") } }
        val long = "i".repeat(4096)
        rawExecute(
            path, "UPDATE edition SET id = '$long'",
            *listOf("chapter", "imported_edition", "imported_chapter").map { "UPDATE $it SET edition_id = '$long'" }.toTypedArray(),
        )
        val contents = komikku { series(7, "s") }
        for (isRemoved in listOf(false, true)) {
            if (isRemoved) rawExecute(path, "UPDATE edition SET removed_at = 5")
            for (short in listOf(amplyLimited.copy(maxTitleBytes = 4095), amplyLimited.copy(maxTextBytes = 4095))) {
                assertEquals(MergeComparison.Refused.TooLarge, comparison(path, contents, limits = short), "removed $isRemoved")
            }
            assertIs<MergeComparison.Ready>(comparison(path, contents, limits = amplyLimited.copy(maxTitleBytes = 4200)))
        }
    }
}
