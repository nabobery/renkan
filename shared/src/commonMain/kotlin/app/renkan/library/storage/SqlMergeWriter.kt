package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import app.renkan.backup.IncomingValues
import app.renkan.backup.MergeEffect
import app.renkan.backup.MergeFacts
import app.renkan.backup.MergeResult
import app.renkan.backup.Placement
import app.renkan.backup.ReviewedMerge
import app.renkan.backup.TitleMatch
import app.renkan.backup.TitleValue
import app.renkan.backup.facts
import app.renkan.backup.hasReadingFacts
import app.renkan.backup.shownTitle
import kotlin.time.Instant

/** The library is no longer what the person decided about, so nothing of the merge was stored. It names no record. */
internal class MergeStaleException : Exception("The library changed since the merge was reviewed.")

internal class SqlMergeWriter(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
    private val guard: WriteGuard,
    private val library: SqlLibraryWriter,
) {
    fun merge(reviewed: ReviewedMerge, at: Instant): ImportReceipt = guard.run {
        val attempt = reviewed.attempt
        library.imports.receipt(attempt.id)?.let { return@run if (it.attempt == attempt) it else throw ImportAttemptMismatchException() }
        require(reviewed.result == MergeResult.Changes) { "The merge has nothing to write." }
        // Once the transaction may write, it runs to its end.
        val budget = MergeBudget(reviewed.limits) {}
        val facts = library.merges(budget).use { reviewed.recheck(it, budget) } ?: throw MergeStaleException()
        SqlImportRows(connection, requireActive, library, attempt.collection).use { rows ->
            if (reviewed.isSeparate) rows.storeCollection(attempt.format)
            MergeApplication(rows, attempt.collection, facts, reviewed.effects).run {
                store()
                verify(reviewed.counts)
            }
            rows.storeReceipt(attempt, reviewed.counts, at)
        }
        val stored = checkNotNull(library.imports.receipt(attempt.id))
        check(stored == ImportReceipt(attempt, Instant.fromEpochMilliseconds(at.toEpochMilliseconds()), reviewed.counts)) { "The library didn't keep the receipt of the merge." }
        stored
    }
}

/** Applies [effects] once. They were compared with [facts] within the same transaction. */
private class MergeApplication(
    private val rows: SqlImportRows,
    private val collection: ImportCollectionId,
    private val facts: MergeFacts,
    private val effects: List<MergeEffect>,
) {
    private val snapshot = facts.contents.snapshot
    private val values = IncomingValues(facts.contents)
    private val categories = HashMap<Int, StoredCategory>()
    private val editions = HashMap<Int, EditionId>()

    /** New chapters whose reading was chosen, and the last-read record of each, until the chapter takes them. */
    private val readings = of<MergeEffect.StoreReading>().mapTo(HashSet()) { it.title to it.chapter }
    private val histories = of<MergeEffect.StoreHistory>().filter { it.chapter == null }.associateTo(HashMap()) { (it.title to snapshot.series[it.title].history[it.history].chapterKey) to it.history }

    private val done = HashMap<ImportRecord, Int>()
    private val touchedTitles = HashSet<Int>()
    private val touchedChapters = HashSet<ChapterId>()
    private var readingsStored = 0

    private inline fun <reified T : MergeEffect> of() = effects.filterIsInstance<T>()

    private fun count(record: ImportRecord) {
        done[record] = (done[record] ?: 0) + 1
    }

    fun store() {
        storeCategories()
        for (effect in of<MergeEffect.StoreSource>()) rows.storeSource(effect.source, effect.label, effect.isShown)
        // What hides a title comes before anything else under it.
        val filings = of<MergeEffect.FileTitle>()
        filings.filter { it.edition != null }.forEach(::file)
        for (effect in of<MergeEffect.StoreTitle>()) {
            val title = values.title(effect.title)
            editions[effect.title] = rows.storeTitle(title, title.shownTitle, added = snapshot.series[effect.title].isInLibrary.value)
            touchedTitles.add(effect.title)
            count(ImportRecord.Title)
        }
        filings.filter { it.edition == null }.forEach(::file)
        move(of<MergeEffect.MoveChapter>().map { it.shift })
        storeChapters()
        of<MergeEffect.ChangeTitle>().forEach(::change)
        of<MergeEffect.SetClaim>().forEach(::claim)
        of<MergeEffect.SetBookmark>().forEach(::bookmark)
        of<MergeEffect.StoreHistory>().forEach(::history)
        for (effect in of<MergeEffect.StoreSearch>()) {
            rows.storeSearch(values.search(effect.search))
            count(ImportRecord.SavedSearch)
        }
        for (effect in of<MergeEffect.LabelSource>()) rows.executeOne(
            """
            UPDATE imported_source SET label = ?, shown_label = ?
            WHERE collection_id = ? AND source_key = ? AND shown_label IS NULL AND (label IS NULL OR label = ?)
            """,
            effect.label, effect.label, collection.value, effect.source, effect.label,
        )
    }

    private fun storeCategories() {
        // The library lists them in the order they were created, so they come in the order of the other app, as in a fresh import.
        val stored = of<MergeEffect.StoreCategory>().associateBy { it.category }
        val reused = of<MergeEffect.ReuseCategory>().associateBy { it.category }
        for (position in (stored.keys + reused.keys).sortedWith(compareBy({ snapshot.categories[it].order.value }, { it }))) {
            val facts = values.category(position)
            categories[position] = stored[position]?.let { rows.createCategory(facts, it.name) } ?: rows.storeCategory(facts, reused.getValue(position).live)
            count(ImportRecord.Category)
        }
    }

    private fun file(effect: MergeEffect.FileTitle) {
        rows.fileTitle(effect.edition ?: editions.getValue(effect.title), categories[effect.category] ?: known(effect.category), effect.isFiled)
        touchedTitles.add(effect.title)
        count(ImportRecord.Assignment)
    }

    private fun known(category: Int): StoredCategory {
        val match = checkNotNull(facts.categories[category])
        val baseline = checkNotNull(match.exact)
        return StoredCategory(baseline.id, checkNotNull(match.mapped).id, baseline.hidden)
    }

    /** Every chapter leaves its place before one takes it. The places in between are above any that a comparison accepts. */
    private fun move(shifts: List<Placement.Shift>) {
        fun move(chapter: ChapterId, from: Long, to: Long) =
            rows.executeOne("UPDATE imported_chapter SET position = ? WHERE chapter_id = ? AND position = ?", to, chapter.value, from)
        for (shift in shifts) move(shift.chapter, shift.from.toLong(), BETWEEN + shift.to)
        for (shift in shifts) move(shift.chapter, BETWEEN + shift.to, shift.to.toLong())
    }

    private fun storeChapters() {
        for ((title, chapters) in of<MergeEffect.StoreChapter>().groupBy { it.title }) for (effect in chapters.sortedBy { it.position }) {
            val chapter = snapshot.series[title].chapters[effect.chapter]
            val takesReading = readings.remove(title to effect.chapter)
            val history = histories.remove(title to chapter.key)
            rows.storeChapter(effect.edition ?: editions.getValue(title), effect.position, values.chapter(title, effect.chapter, takesReading, history))
            touchedTitles.add(title)
            count(ImportRecord.Chapter)
            if (takesReading && chapter.hasReadingFacts) readingsStored++
            if (history != null) count(ImportRecord.History)
        }
        check(readings.isEmpty() && histories.isEmpty()) { "Reading of the import belongs to no new chapter." }
    }

    private fun change(effect: MergeEffect.ChangeTitle) {
        val edition = effect.edition.value
        val title = values.title(effect.title)
        fun set(column: String, value: Any?) = rows.executeOne("UPDATE imported_edition SET $column = ? WHERE edition_id = ?", value, edition)
        for (value in effect.values) when (value) {
            TitleValue.Title -> {
                set("title", title.title)
                rows.executeOne("UPDATE series SET title = ? WHERE id = (SELECT series_id FROM edition WHERE id = ?)", title.shownTitle, edition)
            }
            TitleValue.Artist -> set("artist", title.artist)
            TitleValue.Author -> set("author", title.author)
            TitleValue.Description -> set("description", title.description)
            TitleValue.Status -> set("status", title.status)
            TitleValue.Genres -> {
                val old = open(effect.title).differences.single { it.value == value }.stored as List<*>
                for (position in old.indices) rows.executeOne("DELETE FROM imported_edition_text WHERE edition_id = ? AND kind = ? AND position = ?", edition, GENRE, position)
                rows.storeTexts(effect.edition, GENRE, title.genres)
            }
            TitleValue.Notes -> error("Notes are never replaced.")
        }
        touchedTitles.add(effect.title)
        count(ImportRecord.Title)
    }

    private fun open(title: Int) = facts.titles[title] as TitleMatch.Open

    private fun claim(effect: MergeEffect.SetClaim) {
        rows.executeOne(
            "UPDATE imported_chapter SET read = ?, last_page = ? WHERE chapter_id = ? AND generation = ?",
            effect.read.toLong(), effect.lastPage, effect.chapter.value, effect.generation,
        )
        touchedChapters.add(effect.chapter)
    }

    private fun bookmark(effect: MergeEffect.SetBookmark) {
        rows.setBookmark(effect.chapter, effect.bookmarked)
        rows.executeOne("UPDATE imported_chapter SET bookmarked = ? WHERE chapter_id = ?", effect.bookmarked.toLong(), effect.chapter.value)
        touchedChapters.add(effect.chapter)
    }

    private fun history(effect: MergeEffect.StoreHistory) {
        val chapter = effect.chapter ?: return
        val history = snapshot.series[effect.title].history[effect.history].facts()
        rows.executeOne("UPDATE imported_chapter SET read_at = ?, read_duration_ms = ? WHERE chapter_id = ?", history.readAtMilliseconds, history.durationMilliseconds, chapter.value)
        touchedTitles.add(effect.title)
        count(ImportRecord.History)
    }

    /** Requires that as many records were written as [counts] says, and that a hidden category holds each title that must not show. */
    fun verify(counts: ImportCounts) {
        for ((position, match) in facts.titles.withIndex()) (match as? TitleMatch.Open)?.chapters?.forEachIndexed { at, chapter ->
            if (chapter == null || chapter.id !in touchedChapters) return@forEachIndexed
            touchedTitles.add(position)
            if (snapshot.series[position].chapters[at].hasReadingFacts) readingsStored++
        }
        done[ImportRecord.Reading] = readingsStored
        // Both kinds of title are written the same way.
        val expected = HashMap<ImportRecord, Int>()
        for ((record, outcomes) in counts) {
            val kind = if (record == ImportRecord.Nonmember) ImportRecord.Title else record
            if (kind in counted) expected[kind] = (expected[kind] ?: 0) + writing.sumOf { outcomes[it] ?: 0 }
        }
        for (record in counted) check((done[record] ?: 0) == (expected[record] ?: 0)) { "The merge wrote another number of records than was reviewed." }
        for (title in touchedTitles) if (title in facts.privateTitles) {
            val edition = editions[title] ?: open(title).editionId
            val isHidden = rows.list(
                "SELECT EXISTS (SELECT 1 FROM edition_category m JOIN category k ON k.id = m.category_id WHERE m.edition_id = ? AND k.hidden = 1)", edition.value,
            ) { it.getLong(0) == 1L }.single()
            check(isHidden) { "Nothing would hide a title of the merge." }
        }
    }

    private companion object {
        const val BETWEEN = 1L shl 31
        val writing = listOf(ImportOutcome.Stored, ImportOutcome.Changed, ImportOutcome.Partial)
        val counted = listOf(
            ImportRecord.Title, ImportRecord.Category, ImportRecord.Assignment, ImportRecord.Chapter, ImportRecord.Reading, ImportRecord.History, ImportRecord.SavedSearch,
        )
    }
}
