package app.renkan.backup

import app.renkan.library.storage.ChapterRestore
import app.renkan.library.storage.FreshRestore
import app.renkan.library.storage.ImportCounts
import app.renkan.library.storage.ImportGroup
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedCategoryFacts
import app.renkan.library.storage.ImportedChapterFacts
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.NothingToImportException
import app.renkan.library.storage.TitleRestore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val ANDROID_RESTORE_VERSION = 1

internal fun BackupPreview.importGroups(): Set<ImportGroup> = buildSet {
    selection.groups.mapTo(this) { it.importGroup() }
}

internal fun PreviewGroup.importGroup(): ImportGroup =
    when (this) {
        PreviewGroup.Titles -> ImportGroup.Titles
        PreviewGroup.Categories -> ImportGroup.Categories
        PreviewGroup.Reading -> ImportGroup.Reading
        PreviewGroup.History -> ImportGroup.History
        PreviewGroup.SavedSearches -> ImportGroup.SavedSearches
        PreviewGroup.Trackers, PreviewGroup.Feeds, PreviewGroup.MergedSeries, PreviewGroup.CustomDetails -> error("Unsupported selection")
    }

private val PreviewGroup.record: ImportRecord get() = when (this) {
    PreviewGroup.Titles -> ImportRecord.Title
    PreviewGroup.Categories -> ImportRecord.Category
    PreviewGroup.Reading -> ImportRecord.Reading
    PreviewGroup.History -> ImportRecord.History
    PreviewGroup.SavedSearches -> ImportRecord.SavedSearch
    PreviewGroup.Trackers -> ImportRecord.Tracker
    PreviewGroup.Feeds -> ImportRecord.Feed
    PreviewGroup.MergedSeries -> ImportRecord.Merge
    PreviewGroup.CustomDetails -> ImportRecord.CustomDetails
}

internal val Omission.outcome: ImportOutcome get() = when (this) {
    Omission.Unsupported -> ImportOutcome.Unsupported
    Omission.NotSelected -> ImportOutcome.NotSelected
    Omission.Unclear -> ImportOutcome.Unclear
    Omission.NoReadingSelected -> ImportOutcome.NoReadingSelected
    Omission.NeedsTitle -> ImportOutcome.NeedsTitle
    Omission.NeedsCategories -> ImportOutcome.NeedsCategories
    Omission.NeedsMember -> ImportOutcome.NeedsMember
    Omission.MissingRecord -> ImportOutcome.MissingRecord
    Omission.UnknownTime -> ImportOutcome.UnknownTime
    Omission.NeedsChoice -> ImportOutcome.NeedsChoice
    Omission.Unstorable -> ImportOutcome.Unstorable
    Omission.Repeated -> ImportOutcome.Repeated
}

internal fun BackupPreview.importCounts(): ImportCounts = buildMap {
    fun add(record: ImportRecord, omitted: Map<Omission, Int>, included: Int = 0) {
        val outcomes = buildMap {
            if (included > 0) put(ImportOutcome.Stored, included)
            for ((reason, count) in omitted) {
                check(count > 0)
                put(reason.outcome, count)
            }
        }
        if (outcomes.isNotEmpty()) put(record, outcomes)
    }
    fun record(kind: ImportRecord, count: RecordCount) {
        check(count.included >= 0 && count.included + count.omitted.values.sumOf { it.toLong() } == count.inFile.toLong())
        add(kind, count.omitted, count.included)
    }
    check(groups.map { it.group } == PreviewGroup.entries)
    for (group in groups) record(group.group.record, group.count)
    record(ImportRecord.Nonmember, nonmembers)
    record(ImportRecord.Assignment, assignments)
    record(ImportRecord.Chapter, chapters)
    add(ImportRecord.TitleField, titleFields)
    add(ImportRecord.ChapterField, chapterFields)
}

/**
 * Checks the selection against each position before exposing the single-use rows. The caller must
 * bind [preview] to [contents] and keep the decoded file reserved until the rows have been consumed.
 * Only preparation observes the caller's cancellation.
 */
internal suspend fun freshRestoreOf(contents: BackupContents, preview: BackupPreview, limits: BackupLimits): FreshRestore {
    val context = currentCoroutineContext()
    val active = { context.ensureActive() }
    active()
    require(limits == contents.limits) { "Preparation requires the limits used to analyse the file." }
    if (!preview.hasFreshContent) throw NothingToImportException()
    val expected = preview.importCounts()
    val supported = preview.groups.filter { it.isSupported }.mapTo(mutableSetOf()) { it.group }
    check(SupportedGroups.containsAll(supported) && supported.containsAll(preview.selection.groups))
    val snapshot = contents.snapshot
    snapshot.checkBounds(limits, active)
    val decisions = RestoreDecisions(contents, preview.selection.groups, supported)
    val tally = PositionalCounts()
    val categories = snapshot.categories.mapIndexedNotNull { i, category ->
        active()
        if (!tally.take(ImportRecord.Category, decisions.category(i))) return@mapIndexedNotNull null
        category.facts()
    }
    val orders = KeyIndex(categories, naturalOrder<Long>(), active) { it.order ?: 0L }
    val mapping = TitleMapping(decisions, categories, orders)
    val sources = mutableSetOf<String>()
    for (i in snapshot.series.indices) {
        val title = mapping.title(i, tally, active) ?: continue
        sources.add(title.facts.sourceKey)
    }
    for (i in snapshot.savedSearches.indices) {
        active()
        tally.take(ImportRecord.SavedSearch, decisions.savedSearch(i))
    }
    for (i in snapshot.feeds.indices) {
        active()
        tally.take(ImportRecord.Feed, decisions.feed(i))
    }
    check(tally.counts == expected) { "The backup selection no longer matches its preview." }
    val searches = decisions.selectedSearches(active)
    for (search in searches) {
        active()
        sources.add(search.sourceKey)
    }
    val labels = contents.sourceLabels(sources, active)
    active()
    val titles = snapshot.series.indices.asSequence().mapNotNull { mapping.title(it) }.constrainOnce()
    return FreshRestore(labels, categories, titles, expected, searches)
}

private fun ImportSnapshot.checkBounds(limits: BackupLimits, active: () -> Unit) {
    if (series.size > limits.maxSeries) reject(BackupProblem.TooManySeries(limits.maxSeries))
    val budget = RecordBudget(limits.maxRecords, active)
    budget.add(series.size)
    budget.add(categories.size)
    budget.add(sources.size)
    budget.add(savedSearches.size)
    budget.add(feeds.size)
    for (feed in feeds) if (feed.search != null) budget.add()
    for (title in series) {
        budget.add(title.chapters.size)
        budget.add(title.history.size)
        budget.add(title.categoryOrders.size)
        budget.add(title.genres.size)
        budget.add(title.excludedTranslators.size)
        budget.add(title.trackers.size)
        budget.add(title.mergedSeries.size)
        budget.add(title.customDetails.genres.size)
    }
}

private class PositionalCounts {
    val counts = mutableMapOf<ImportRecord, MutableMap<ImportOutcome, Int>>()

    fun take(kind: ImportRecord, reason: Omission?): Boolean {
        val outcome = reason?.outcome ?: ImportOutcome.Stored
        val row = counts.getOrPut(kind) { mutableMapOf() }
        row[outcome] = (row[outcome] ?: 0) + 1
        return reason == null
    }
}

private fun <T> Stated<T>.written(): T? = if (isWritten) value else null

private class TitleMapping(
    private val decisions: RestoreDecisions,
    private val categories: List<ImportedCategoryFacts>,
    private val orders: KeyIndex<ImportedCategoryFacts, Long>,
) {
    private val contents get() = decisions.contents

    fun title(i: Int, tally: PositionalCounts? = null, active: () -> Unit = {}): TitleRestore? {
        active()
        val series = contents.snapshot.series[i]
        val added = series.isInLibrary.value
        val reason = decisions.title(i)
        if (tally != null) {
            tally.take(if (added) ImportRecord.Title else ImportRecord.Nonmember, reason)
            for (j in series.trackers.indices) {
                active()
                tally.take(ImportRecord.Tracker, decisions.tracker(i, j))
            }
            for (j in series.mergedSeries.indices) {
                active()
                tally.take(ImportRecord.Merge, decisions.merge(i, j))
            }
            if (series.customDetails.hasAny) tally.take(ImportRecord.CustomDetails, decisions.customDetails(i))
        }
        if (reason != null && tally == null) return null
        val assignments = buildSet {
            series.categoryOrders.forEachIndexed { j, order ->
                active()
                val omission = decisions.assignment(i, j)
                tally?.take(ImportRecord.Assignment, omission)
                if (omission == null) check(add(orders.positionsOf(order).single()))
            }
        }
        val history = series.history.filterIndexed { j, _ ->
            active()
            val omission = decisions.history(i, j)
            tally?.take(ImportRecord.History, omission)
            omission == null
        }
        val times = if (history.isEmpty()) null else KeyIndex(history, naturalOrder<String>(), active) { it.chapterKey }
        var attached = 0
        val chapters = series.chapters.mapIndexedNotNull { j, chapter ->
            active()
            val omission = decisions.chapter(i, j)
            tally?.take(ImportRecord.Chapter, omission)
            val reading = decisions.reading(i, j)
            if (chapter.hasReadingFacts) tally?.take(ImportRecord.Reading, reading)
            if (omission != null) return@mapIndexedNotNull null
            val last = times?.positionsOf(chapter.key)?.singleOrNull()?.let { history[it] }
            if (last != null) attached++
            chapter.restore(reading, last, tally)
        }
        check(attached == history.size)
        if (reason != null) return null
        val hidden = i in contents.exclusions.withheldSeries
        check(!hidden || assignments.any { categories[it].isHidden == true })
        val facts = series.facts(tally, active)
        return TitleRestore(facts, facts.shownTitle, added, hidden, assignments, chapters)
    }
}

/** Records of the file as a library stores them, the same for a merge as for a fresh import. Positions are those in the file. */
internal class IncomingValues(private val contents: BackupContents) {
    private val snapshot = contents.snapshot

    fun category(position: Int): ImportedCategoryFacts = snapshot.categories[position].facts()

    fun title(position: Int): ImportedTitleFacts = snapshot.series[position].facts(null) {}

    /** Without [takesReading] nothing the file says about reading it is kept. [history] is the position of its last-read record. */
    fun chapter(title: Int, position: Int, takesReading: Boolean, history: Int?): ChapterRestore {
        val series = snapshot.series[title]
        return series.chapters[position].restore(Omission.NotSelected.takeUnless { takesReading }, history?.let(series.history::get), null)
    }

    fun search(position: Int): ValidatedSearch = (contents.searches[position] as SearchDecision.Accepted).facts
}

/** What the library calls a title with these facts. */
internal val ImportedTitleFacts.shownTitle: String get() = title?.trim()?.takeIf { it.isNotEmpty() } ?: "Untitled"

internal fun ImportedHistory.facts() = ImportedHistoryFacts(checkNotNull(lastReadAt.epochMilliseconds), durationMilliseconds.written())

private fun ImportedCategory.facts() = ImportedCategoryFacts(name, order.written(), id.written(), flags.written(), isHidden.written())

private fun String?.whole(kind: ImportRecord, tally: PositionalCounts?): String? {
    if (this == null || '\u0000' !in this) return this
    tally?.take(kind, Omission.Unstorable)
    return null
}

private fun ImportedSeries.facts(tally: PositionalCounts?, active: () -> Unit): ImportedTitleFacts {
    fun keep(text: String?): String? {
        active()
        return text.whole(ImportRecord.TitleField, tally)
    }
    if (coverAddress != null) tally?.take(ImportRecord.TitleField, Omission.Unsupported)
    if (version.isWritten) tally?.take(ImportRecord.TitleField, Omission.Unsupported)
    if (nextUpdateAt.isWritten) tally?.take(ImportRecord.TitleField, Omission.Unsupported)
    return ImportedTitleFacts(
        sourceKey = (key.source as ImportedSourceKey.Numbered).exactText,
        seriesKey = key.key,
        isInLibrary = isInLibrary.written(),
        title = keep(title.written()),
        artist = keep(artist),
        author = keep(author),
        description = keep(description),
        genres = genres.mapNotNull(::keep),
        status = status.written(),
        notes = keep(notes.written()),
        addedAtMilliseconds = addedAt.written()?.raw,
        membershipChangedAtSeconds = membershipChangedAt?.raw,
        changedAtSeconds = changedAt.written()?.raw,
        legacyViewer = legacyViewer.written(),
        viewerFlags = viewerFlags,
        chapterFlags = chapterFlags.written(),
        updateStrategy = updateStrategy.written(),
        excludedTranslators = excludedTranslators.mapNotNull(::keep),
        hasDetails = hasDetails.written(),
    )
}

private fun ImportedChapter.restore(omission: Omission?, last: ImportedHistory?, tally: PositionalCounts?): ChapterRestore {
    if (version.isWritten) tally?.take(ImportRecord.ChapterField, Omission.Unsupported)
    if (omission != null && !hasReadingFacts) {
        if (isRead.isWritten) tally?.take(ImportRecord.ChapterField, omission)
        if (isBookmarked.isWritten) tally?.take(ImportRecord.ChapterField, omission)
        if (lastPage.isWritten) tally?.take(ImportRecord.ChapterField, omission)
    }
    val facts = ImportedChapterFacts(
        key = key,
        name = name.whole(ImportRecord.ChapterField, tally),
        translation = translation.whole(ImportRecord.ChapterField, tally),
        number = number.written(),
        order = order.written(),
        fetchedAtMilliseconds = fetchedAt.written()?.raw,
        uploadedAtMilliseconds = uploadedAt.written()?.raw,
        changedAtSeconds = changedAt.written()?.raw,
        reading = if (omission == null && (isRead.isWritten || isBookmarked.isWritten || lastPage.isWritten)) {
            ImportedReadingFacts(isRead.written(), isBookmarked.written(), lastPage.written()?.index)
        } else null,
        history = last?.facts(),
    )
    return ChapterRestore(facts, facts.number?.let(::chapterNumberText), facts.translation?.takeIf { it.isNotBlank() })
}
