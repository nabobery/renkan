package app.renkan.library.storage

import app.renkan.backup.BackupContents
import app.renkan.backup.CategoryChoice
import app.renkan.backup.Fields
import app.renkan.backup.H
import app.renkan.backup.K
import app.renkan.backup.MergeChoices
import app.renkan.backup.MergeDestination
import app.renkan.backup.MergeItem
import app.renkan.backup.MergeScope
import app.renkan.backup.Q
import app.renkan.backup.R
import app.renkan.backup.T
import app.renkan.backup.TitleValue
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.consenting
import app.renkan.backup.everyGroup
import app.renkan.backup.float
import app.renkan.backup.generatedSearch
import app.renkan.backup.groupsOf
import app.renkan.backup.into
import app.renkan.backup.komikku
import app.renkan.backup.maskOrder
import app.renkan.backup.separately
import app.renkan.backup.series
import app.renkan.backup.source
import app.renkan.catalog.ProtoWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What a confirmed merge leaves in the file, with every other row as it was. */
class MergeStorageTest {
    private fun ProtoWriter.read(key: String, time: Long, duration: Long? = null) = message(104) { text(1, key); varint(2, time); duration?.let { varint(3, it) } }

    private fun scope(collection: String) = MergeScope(MergeDestination.Existing(ImportCollectionId(collection)), isSameProfile = true, isSameDevice = true, emptySet())

    private fun choosing(vararg items: MergeItem) = MergeChoices(setOf(T, R, H)).change(items = items.toSet())

    private val everything = consenting(T, K, R, H, Q)

    /** Merges [contents] and returns which rows changed. */
    private suspend fun merged(path: String, contents: BackupContents, choices: MergeChoices = everything, scope: MergeScope = into(), id: String = "attempt-2", newCollection: String? = null): Map<String, String> {
        val before = libraryRows(path)
        written(path, reviewed(path, contents, choices, scope, id, newCollection))
        assertReplayed(path, contents, choices.change(items = emptySet()), newCollection?.let(::scope) ?: scope)
        return rowChanges(before, libraryRows(path))
    }

    @Test
    fun eachChoiceOfGroupsStoresItsOwnRows() {
        for (isMember in listOf(true, false)) for (mask in 1 until 32) libraryTest { path ->
            seed(path) { series(7, "S") { chapter("C") } }
            // Not in the other app's library, and all of its reading left out.
            if (!isMember) rawExecute(path, "UPDATE imported_edition SET added = 0, in_library = 0")
            val groups = groupsOf(mask, maskOrder)
            fun of(group: Any) = if (group in groups) 1 else 0
            val expected = buildMap {
                fun rows(table: String, added: Int, changed: Int = 0) { if (added + changed > 0) put(table, "-$changed +${added + changed}") }
                for (table in listOf("series", "edition", "imported_edition", "chapter")) rows(table, of(T))
                rows("imported_chapter", of(T), changed = maxOf(of(R), of(H)))
                for (table in listOf("category", "imported_category")) rows(table, of(K))
                for (table in listOf("edition_category", "imported_edition_category")) rows(table, of(K) * (1 + of(T)))
                rows("imported_saved_search", of(Q))
            }
            val contents = everyGroup(isMember)
            assertEquals(expected, merged(path, contents, consenting(*groups.toTypedArray())), "mask $mask, member $isMember")
            assertEquals(listOf("${of(R) * (1 + of(T))}|${of(H) * (1 + of(T))}"), query(path, "SELECT count(*) FILTER (WHERE last_page = 3), count(*) FILTER (WHERE read_at = 9) FROM imported_chapter"))
            assertEquals(groups.size, query(path, "SELECT name FROM import_receipt_group WHERE attempt_id = 'attempt-2'").size)
            // What was left out now still comes in later.
            if (mask == 8) assertTrue(merged(path, contents, id = "attempt-3").isNotEmpty())
        }
    }

    @Test
    fun equalPathsOfOtherSourcesAndCollectionsStayApart() = libraryTest { path ->
        seed(path) { series(7, "/s") { chapter("c") } }
        val sources = listOf(0L, -7L, Long.MIN_VALUE, Long.MAX_VALUE)
        val contents = komikku { for (source in sources) series(source, "/s") { text(3, "Same"); chapter("c") } }
        val rows = listOf("series", "edition", "imported_edition", "chapter", "imported_chapter", "imported_source").associateWith { "-0 +4" } + ("import_collection" to "-0 +1")
        assertEquals(rows.toList().toSet(), merged(path, contents, scope = separately, newCollection = "one").toList().toSet())
        assertEquals(sources.map { "$it" }.sorted(), query(path, "SELECT source_key FROM imported_source WHERE collection_id = 'one' ORDER BY source_key"))
        val one = libraryRows(path)
        assertEquals(rows.toList().toSet(), merged(path, contents, scope = separately, id = "attempt-3", newCollection = "two").toList().toSet())
        assertEquals(emptyList(), one - libraryRows(path).toSet())
    }

    @Test
    fun aMergeLeavesTheReadingLayoutOfAnEditionItChanges() = libraryTest { path ->
        seed(path) { series(7, "s") { chapter("a") } }
        val layout = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        val edition = withLibrary(path) { db ->
            val edition = db.read { r -> r.series().flatMap { r.editions(it.id) }.single().id }
            db.write { it.setReadingLayout(edition, layout) }
            edition
        }
        fun layouts() = query(path, "SELECT edition_id || mode || direction FROM edition_reading_layout")
        val stored = layouts()

        assertEquals(mapOf("chapter" to "-0 +1", "imported_chapter" to "-0 +1"), merged(path, komikku { series(7, "s") { chapter("a"); chapter("b") } }))

        assertEquals(stored, layouts())
        assertEquals(layout, withLibrary(path) { db -> db.read { it.readingLayout(edition) } })
    }

    @Test
    fun newChaptersGoBetweenTheStoredOnesWhoseIdsStay() = libraryTest { path ->
        fun ProtoWriter.list(keys: String) = keys.forEachIndexed { at, key -> chapter("$key") { varint(10, (100 - at).toLong()) } }
        seed(path) { series(7, "s") { list("UAVBW") }; series(7, "other") { list("AB") } }
        val old = query(path, "SELECT chapter_id, chapter_key, source_order FROM imported_chapter ORDER BY rowid")
        assertEquals(mapOf("chapter" to "-0 +3", "imported_chapter" to "-4 +7"), merged(path, komikku { series(7, "s") { list("XAYBZ") } }))
        fun order(key: String) = query(path, "SELECT chapter_key || position FROM imported_chapter i JOIN imported_edition e USING (edition_id) WHERE series_key = '$key' ORDER BY position")
        assertEquals(listOf("U0", "X1", "A2", "V3", "Y4", "B5", "Z6", "W7"), order("s"))
        assertEquals(listOf("A0", "B1"), order("other"))
        assertEquals(old, query(path, "SELECT chapter_id, chapter_key, source_order FROM imported_chapter ORDER BY rowid").take(old.size))
        assertEquals(listOf("X", "Y", "Z"), query(path, "SELECT chapter_key FROM imported_chapter i JOIN chapter c ON c.id = i.chapter_id ORDER BY c.rowid").drop(7))
    }

    private class Reading(val seed: Fields, val file: Fields, val accepts: List<MergeItem>, val row: String, val count: Pair<ImportOutcome, Int>, val fills: Boolean = false, val edit: String? = null)

    @Test
    fun readingChangesOnlyWhereItWasAccepted() {
        val claim = MergeItem.Claim(0, 0)
        val bookmark = MergeItem.Bookmark(0, 0)
        val page: Fields = { varint(6, 3) }
        val cases = listOf(
            Reading({}, page, emptyList(), "0|NULL|3|NULL|0", ImportOutcome.Stored to 1, fills = true),
            Reading({ varint(4, 0) }, page, listOf(claim), "0|0|3|NULL|0", ImportOutcome.Stored to 1, fills = true),
            Reading(page, { varint(4, 1) }, listOf(claim), "0|1|3|NULL|0", ImportOutcome.Changed to 1),
            Reading({ varint(6, 3); varint(5, 1) }, { varint(4, 1); varint(6, 5); varint(5, 0) }, listOf(claim, bookmark), "0|1|5|0|0", ImportOutcome.Changed to 1),
            Reading({ varint(6, 3); varint(5, 0) }, { varint(4, 1); varint(5, 1) }, listOf(claim), "0|1|3|0|0", ImportOutcome.Partial to 1),
            Reading({ varint(5, 1); varint(6, 3) }, { varint(4, 1); varint(5, 1) }, listOf(claim, bookmark), "0|1|3|1|1", ImportOutcome.Changed to 1, edit = "DELETE FROM chapter_bookmark"),
        )
        for ((at, case) in cases.withIndex()) libraryTest { path ->
            seed(path) { series(7, "s") { chapter("c") { float(9, 1f); case.seed(this) } } }
            case.edit?.let { rawExecute(path, it) }
            val contents = komikku { series(7, "s") { chapter("c") { float(9, 1f); case.file(this) } } }
            val merge = reviewed(path, contents, choosing(*case.accepts.toTypedArray()).change(fillsMissingReading = case.fills))
            assertEquals(mapOf(case.count), merge.counts[ImportRecord.Reading], "case $at")
            written(path, merge)
            assertEquals(listOf(case.row), query(path, "SELECT generation, read, last_page, bookmarked, EXISTS (SELECT 1 FROM chapter_bookmark b WHERE b.chapter_id = i.chapter_id) FROM imported_chapter i"), "case $at")
            for (table in listOf("reading_progress", "chapter_completion", "reading_history")) assertEquals(emptyList(), query(path, "SELECT * FROM $table"))
        }
    }

    @Test
    fun anAcceptedLastReadTimeLeavesTheOneOfThisDevice() = libraryTest { path ->
        seed(path) { series(7, "s") { chapter("c") { float(9, 1f) }; chapter("d") { float(9, 2f) }; read("c", 1000, 25); read("d", 1000) } }
        rawExecute(path, "INSERT INTO reading_history SELECT chapter_id, 900 FROM imported_chapter WHERE chapter_key = 'c'")
        val contents = komikku { series(7, "s") { chapter("c") { float(9, 1f) }; chapter("d") { float(9, 2f) }; read("c", 2000); read("d", 1000, 0) } }
        assertEquals(mapOf("imported_chapter" to "-2 +2"), merged(path, contents, choosing(MergeItem.History(0, 0), MergeItem.History(0, 1)), id = "x").also { })
        assertEquals(listOf("c|2000|NULL|900", "d|1000|0|NULL"), query(path, "SELECT chapter_key, i.read_at, read_duration_ms, h.read_at FROM imported_chapter i LEFT JOIN reading_history h USING (chapter_id) ORDER BY chapter_key"))
    }

    @Test
    fun acceptedValuesOfATitleReplaceOnlyThemselves() = libraryTest { path ->
        val old: Fields = { text(3, "Old"); text(4, "A"); text(5, "B"); text(6, "C"); text(7, "one"); text(7, "two"); text(7, "one"); varint(8, 1); text(108, "T") }
        seed(path) { series(7, "s", old); series(7, "t") { text(3, "Second"); text(4, "A"); text(5, "B"); text(6, "C"); varint(8, 1) } }
        val contents = komikku {
            series(7, "s") { text(3, " New "); text(4, "A2"); text(5, "B2"); text(6, "C2"); text(7, "two"); text(7, ""); varint(8, 2); text(108, "U") }
            series(7, "t") { text(3, "Kept"); text(4, "A2") }
        }
        fun rows() = query(path, "SELECT series_key, s.title, i.title, artist, author, description, status FROM imported_edition i JOIN edition e ON e.id = i.edition_id JOIN series s ON s.id = e.series_id ORDER BY series_key")
        fun texts() = query(path, "SELECT series_key, kind, position, value FROM imported_edition_text JOIN imported_edition USING (edition_id) WHERE series_key = 's' ORDER BY 2, 3")
        val merge = reviewed(path, contents, choosing(*(TitleValue.entries - TitleValue.Notes).map { MergeItem.Title(0, it) }.toTypedArray(), MergeItem.Title(1, TitleValue.Artist)))
        assertEquals(mapOf(ImportOutcome.Changed to 1, ImportOutcome.Partial to 1), merge.counts[ImportRecord.Title])
        written(path, merge)
        assertEquals(listOf("s|New| New |A2|B2|C2|2", "t|Second|Second|A2|B|C|1"), rows())
        assertEquals(listOf("s|excluded_translator|0|T", "s|genre|0|two", "s|genre|1|"), texts())
    }

    private fun ProtoWriter.secret(name: String = "Secret", order: Long = 0) = category(name, order) { varint(900, 1) }

    private fun filed(path: String) = query(
        path, "SELECT i.series_key, (SELECT group_concat(name) FROM (SELECT k.name FROM edition_category m JOIN category k ON k.id = m.category_id WHERE m.edition_id = i.edition_id ORDER BY k.name)), " +
            "(SELECT group_concat(name) FROM (SELECT b.name FROM imported_edition_category m JOIN imported_category b ON b.id = m.imported_category_id WHERE m.edition_id = i.edition_id ORDER BY b.name)) FROM imported_edition i ORDER BY series_key",
    )

    @Test
    fun aNewHiddenCategoryHidesWhatComesWithIt() = libraryTest { path ->
        seed(path) { series(7, "s") { chapter("c") } }
        val contents = komikku { secret(); series(7, "n") { varint(17, 0); chapter("c") { varint(6, 1) }; read("c", 5) }; series(7, "s") { varint(17, 0) } }
        val shown = MergeChoices(setOf(T, K, R, H)).change(createsHiddenCategories = true)
        assertEquals("-0 +1", merged(path, contents, shown)["edition_category"])
        assertEquals(listOf("n|Secret|Secret", "s|NULL|NULL"), filed(path))
        assertEquals(listOf("Secret|1"), query(path, "SELECT name, hidden FROM category"))
        withLibrary(path) { db -> assertEquals(emptyList(), db.read { it.display.history(10, includeHidden = false) }) }
        // Hiding what shows is agreed to by itself, and now into a category the collection has.
        val hiding = shown.change(changesHidden = true, hidesShownTitles = true)
        assertEquals(mapOf("edition_category" to "-0 +1", "imported_edition_category" to "-0 +1"), merged(path, contents, hiding, id = "attempt-3"))
    }

    @Test
    fun onlyTheMissingOriginOfAFilingIsAdded() {
        for (isHidden in listOf(false, true)) libraryTest { path ->
            val file: Fields = { category("X", 0) { if (isHidden) varint(900, 1) }; series(7, "s") { varint(17, 0) } }
            seed(path, fields = file)
            rawExecute(path, "DELETE FROM imported_edition_category")
            val agreed = MergeChoices(setOf(K)).change(filesExistingTitles = !isHidden, changesHidden = isHidden)
            val merge = reviewed(path, komikku(file), agreed)
            assertEquals(mapOf(ImportOutcome.Stored to 1), merge.counts[ImportRecord.Assignment])
            val before = libraryRows(path)
            written(path, merge)
            assertEquals(mapOf("imported_edition_category" to "-0 +1"), rowChanges(before, libraryRows(path)))
            assertReplayed(path, komikku(file), everything)
            // The other way round, the person unfiled it.
            rawExecute(path, "DELETE FROM edition_category")
            assertReplayed(path, komikku(file), everything)
        }
    }

    @Test
    fun reusedAndRenamedCategoriesAreFoundByTheirNameInTheFile() = libraryTest { path ->
        seed(path) { category("Other", 0); series(7, "s") }
        rawExecute(path, "INSERT INTO category (id, name) VALUES ('r', 'reading')")
        val contents = komikku { category(" Reading ", 0); category("other", 1); series(7, "s") { varint(17, 0); varint(17, 1) } }
        val choices = consenting(T, K).change(categories = mapOf(0 to CategoryChoice.Reuse, 1 to CategoryChoice.Rename(" Third ")))
        assertEquals(mapOf("category" to "-0 +1", "edition_category" to "-0 +2", "imported_category" to "-0 +2", "imported_edition_category" to "-0 +2"), merged(path, contents, choices))
        assertEquals(listOf("Other|Other", "reading| Reading ", "Third|other"), query(path, "SELECT k.name, i.name FROM imported_category i JOIN category k ON k.id = i.category_id ORDER BY i.rowid"))
        assertReplayed(path, contents, consenting(T, K))
    }

    @Test
    fun aNameAloneIsAWriteWithoutACount() {
        // A source without a name, and one whose name an older library kept without its permission.
        for (stored in listOf("NULL", "'Site'")) libraryTest { path ->
            seed(path) { series(7, "s") { chapter("c") } }
            rawExecute(path, "UPDATE imported_source SET label = $stored, shown_label = NULL")
            val contents = komikku { series(7, "s") { chapter("c") }; source(7, "Site") }
            val merge = reviewed(path, contents, consenting(T))
            assertEquals(setOf(ImportOutcome.Unchanged, ImportOutcome.NotSelected), merge.counts.values.flatMap { it.keys }.toSet() + ImportOutcome.NotSelected)
            val before = libraryRows(path)
            written(path, merge)
            assertEquals(mapOf("imported_source" to "-1 +1"), rowChanges(before, libraryRows(path)))
            assertEquals(listOf("7|Site|Site"), query(path, "SELECT source_key, label, shown_label FROM imported_source"))
            assertReplayed(path, contents, everything)
        }
        for (block in listOf<Fields>({ source(7, "Site"); source(7, "Place") }, { source(7, " ") }, { source(7, "a\u0000") })) libraryTest { path ->
            seed(path) { series(7, "s") }
            assertReplayed(path, komikku { series(7, "s"); block() }, everything)
        }
    }

    @Test
    fun aNewSourceMayBeNamedOnlyByATitleThatShows() = libraryTest { path ->
        seed(path) { series(7, "s") }
        merged(path, komikku { secret(); series(8, "shown"); series(9, "hidden") { varint(17, 0) }; generatedSearch(10); for (id in 8L..10L) source(id, "Site $id") })
        assertEquals(listOf("10|Site 10|NULL", "7|NULL|NULL", "8|Site 8|Site 8", "9|Site 9|NULL"), query(path, "SELECT source_key, label, shown_label FROM imported_source ORDER BY source_key"))
        // A private name is neither replaced nor shown by a title with another one.
        val other = komikku { series(9, "later"); source(9, "Other") }
        merged(path, other, id = "attempt-3")
        assertEquals(listOf("Site 9|NULL"), query(path, "SELECT label, shown_label FROM imported_source WHERE source_key = '9'"))
        assertReplayed(path, other, everything)
    }

    @Test
    fun searchesKeepTheirExactValues() = libraryTest { path ->
        seed(path) { series(7, "s") }
        fun ProtoWriter.variants() { generatedSearch(); generatedSearch(0); generatedSearch(0, query = ""); generatedSearch(0, query = "q"); generatedSearch(7); generatedSearch(7); generatedSearch(7, query = "q") }
        val changes = merged(path, komikku { variants() }, consenting(Q), into())
        assertEquals("-0 +6", changes["imported_saved_search"])
        assertEquals(emptyList(), query(path, "SELECT * FROM saved_search"))
        assertEquals(listOf("0|0|NULL", "0|1|NULL", "0|1|", "0|1|q", "7|1|NULL", "7|1|q"), query(path, "SELECT source_key, source_written, query FROM imported_saved_search ORDER BY 1, 2, 3"))
    }

    @Test
    fun aClosedTitleStaysWhileItsNeighbourIsStored() {
        val closing = listOf(
            "INSERT INTO local_file_binding (id, access_reference, edition_id) SELECT 'f', 'ref', edition_id FROM imported_edition WHERE series_key = 's'",
            "INSERT INTO manifest_revision (id, chapter_id, revision) SELECT 'm', chapter_id, 1 FROM imported_chapter WHERE chapter_key = 'c2'",
            "UPDATE edition SET removed_at = 5 WHERE id = (SELECT edition_id FROM imported_edition WHERE series_key = 's')",
            "UPDATE imported_chapter SET position = 2147483647 WHERE chapter_key = 'c2'",
        )
        for (edit in closing) libraryTest { path ->
            seed(path) { series(7, "s") { chapter("c1"); chapter("c2") }; series(7, "t") { chapter("c") } }
            rawExecute(path, edit)
            val contents = komikku { for (key in listOf("s", "t")) series(7, key) { for (chapter in listOf("new", "c1", "c2", "c")) if (key == "s" || chapter in "new c") chapter(chapter) { varint(6, 3) } } }
            assertEquals(mapOf("chapter" to "-0 +1", "imported_chapter" to "-1 +2"), merged(path, contents, consenting(T, R)), edit)
            assertEquals(emptyList(), query(path, "SELECT 1 FROM imported_chapter JOIN imported_edition USING (edition_id) WHERE series_key = 's' AND last_page IS NOT NULL"))
        }
    }

    @Test
    fun aNewTitleIsStoredAsAFreshImportStoresIt() = libraryTest { path ->
        val title: Fields = {
            text(3, " T "); text(4, ""); text(5, "B\u0000"); text(6, "漫📖"); text(7, "g"); text(7, "x\u0000"); text(7, ""); varint(8, -1); text(108, "t"); text(110, "note"); varint(17, 1); varint(17, 2)
            varint(13, -5); varint(106, 2); varint(101, 6)
            chapter("a") { varint(10, 2); float(9, Float.fromBits(0x7fc01234)); varint(4, 0); varint(6, -3); text(3, "") }
            chapter("b") { varint(10, 9); varint(5, 1); varint(4, 1); text(3, "A"); float(9, -0f) }
            chapter("c") { varint(10, 2) }
            read("b", -1, 0); read("c", 0)
        }
        val file: Fields = { category("Open", 2); secret("Hidden", 1); series(7, "n", title); source(7, "Site"); generatedSearch(8, query = "") }
        val fresh = path.removeSuffix("library.db") + "fresh.db"
        seed(fresh, fields = file)
        seed(path) { series(9, "other") }
        written(path, reviewed(path, komikku(file), everything))
        fun rows(at: String) = listOf(
            "SELECT s.title, i.added, i.in_library, i.source_key, i.series_key, i.title, artist, author, description, status, notes, added_at_ms, membership_changed_at_s, changed_at_s, legacy_viewer, viewer_flags, chapter_flags, update_strategy, has_details FROM imported_edition i JOIN edition e ON e.id = i.edition_id JOIN series s ON s.id = e.series_id WHERE series_key = 'n'",
            "SELECT kind, position, value FROM imported_edition_text ORDER BY 1, 2",
            "SELECT chapter_key, position, source_order, name, i.translation, number_bits, fetched_at_ms, uploaded_at_ms, changed_at_s, generation, read, bookmarked, last_page, read_at, read_duration_ms, c.number, c.translation, EXISTS (SELECT 1 FROM chapter_bookmark b WHERE b.chapter_id = c.id) FROM imported_chapter i JOIN chapter c ON c.id = i.chapter_id ORDER BY c.rowid",
            "SELECT k.name, k.hidden, i.name, source_order, source_category_id, flags, i.hidden FROM imported_category i JOIN category k ON k.id = i.category_id ORDER BY k.rowid",
            "SELECT source_key, label, shown_label FROM imported_source WHERE source_key <> '9' ORDER BY 1",
            "SELECT source_key, source_written, name, query, filters FROM imported_saved_search",
        ).map { query(at, it) } + listOf(filed(at).filter { it.startsWith("n|") })
        assertEquals(rows(fresh), rows(path))
        assertEquals(3, rows(path)[2].size)
    }

    @Test
    fun aNewTitleOutsideTheOtherLibraryStaysOutside() = libraryTest { path ->
        seed(path) { series(7, "s") }
        val contents = komikku { for (key in listOf("m", "n")) series(7, key) { if (key == "m") varint(100, 0); text(3, if (key == "m") " " else "N"); chapter("c") { varint(6, 3) } } }
        merged(path, contents)
        assertEquals(listOf("m|0|0", "n|1|NULL", "s|1|NULL"), query(path, "SELECT series_key, added, in_library FROM imported_edition ORDER BY 1"))
        assertEquals(listOf(" |Untitled", "N|N"), query(path, "SELECT i.title, s.title FROM imported_edition i JOIN edition e ON e.id = i.edition_id JOIN series s ON s.id = e.series_id WHERE series_key <> 's' ORDER BY 1"))
        assertEquals(listOf("stored|1"), query(path, "SELECT outcome, count FROM import_receipt_count WHERE attempt_id = 'attempt-2' AND record = 'nonmember'"))
    }

    @Test
    fun aMergeNeedsDecisionsAndSomethingToWrite() = libraryTest { path ->
        seed(path) { series(7, "s") }
        val before = libraryRows(path)
        val unchanged = reviewed(path, komikku { series(7, "s") }, everything)
        assertFailsWith<IllegalArgumentException> { withLibrary(path) { it.writeMerge(unchanged, mergedAt) } }
        val searches = reviewed(path, komikku { generatedSearch(7) }, everything, separately, newCollection = "new")
        assertFailsWith<IllegalArgumentException> { withLibrary(path) { it.writeMerge(searches, mergedAt) } }
        val attempt = ImportFixture.attempt("fresh", ImportCollectionId("new")).copy(decisions = unchanged.attempt.decisions)
        assertFailsWith<IllegalArgumentException> { withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, ImportFixture.restore(), mergedAt) } } }
        assertEquals(before, libraryRows(path))
    }
}
