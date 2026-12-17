package app.renkan.backup

import app.renkan.library.LibraryCategory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Records of one title that can be counted without reading its chapters again. */
internal class TitleCounts(
    /** Chapters that are not blocked and have [hasReadingFacts]. */
    val usableReading: Int,
    val blockedReading: Int,
    val unsupportedTitleFields: Int,
    val unstorableTitleFields: Int,
    val unsupportedChapterFields: Int,
    val unstorableChapterFields: Int,
    val readingDefaults: Int,
    val usableHistory: Int,
    val blockedHistory: Int,
    /** Positions of history that is not blocked, but of a chapter the file does not hold. */
    val missingHistory: Set<Int>,
    /** Neither blocked nor missing. */
    val untimedHistory: Int,
)

/**
 * A decoded Android backup with what may not be shown or applied, and what every selection needs to know of
 * it. It does not change. [RestoreDecisions] says what an import takes.
 */
internal class BackupContents(
    val snapshot: ImportSnapshot,
    val limits: BackupLimits,
    val report: MappingReport,
    val evidence: BackupEvidence,
    val exclusions: AndroidExclusions,
    val titles: List<TitleCounts>,
    /** Titles that may be listed: neither blocked nor withheld. */
    val listed: List<Int>,
    /** Positions of the titles each entry merges. Entries that name one the file does not hold are left out, and can't be applied. */
    val members: Map<Int, List<Int>>,
    /** Positions at which each title names a category that it named before. */
    val repeatedAssignments: Map<Int, Set<Int>>,
    val sources: KeyIndex<ImportedSource, ImportedSourceKey>,
    val unlistedSources: Int,
    val searches: List<SearchDecision>,
    val unnamedReferences: Int,
    val searchWork: Int,
) {
    fun sourceLabels(needed: Set<String>, ensureActive: () -> Unit): Map<String, String> = buildMap {
        snapshot.sources.forEach { item ->
            ensureActive()
            val key = item.source.exactText
            if (key in needed && item.name != null && item.name.safeName() && sources.positionsOf(item.source).size == 1) put(key, item.name)
        }
    }

    /** What titles use to refer to [AndroidExclusions.clashingCategories]. */
    val clashingOrders: Set<Long> = exclusions.clashingCategories.mapTo(HashSet()) { snapshot.categories[it].order.value }

    /** Why a last-read record that is not blocked can't be used. */
    fun historyProblem(title: Int, position: Int): Omission? = when {
        position in titles[title].missingHistory -> Omission.MissingRecord
        snapshot.series[title].history[position].lastReadAt.epochMilliseconds == null -> Omission.UnknownTime
        else -> null
    }
}

/**
 * Reads every chapter once, so that a changed selection only adds up counts. [isSizeKnown] says whether
 * the file had the size its provider gave.
 */
internal suspend fun androidContents(decoded: BackupDecoding.Decoded, isSizeKnown: Boolean = false, limits: BackupLimits = BackupLimits()): BackupContents {
    val context = currentCoroutineContext()
    val ensureActive = { context.ensureActive() }
    val snapshot = decoded.snapshot
    val exclusions = androidExclusions(decoded)
    val titles = snapshot.series.mapIndexed { position, series -> counts(series, exclusions.blockedChapters[position].orEmpty(), exclusions.blockedHistory[position].orEmpty(), ensureActive) }
    val listed = snapshot.series.indices.filter { it !in exclusions.blockedSeries && it !in exclusions.withheldSeries }
    val index = KeyIndex(snapshot.series, seriesKeyOrder, ensureActive) { it.key }
    val members = HashMap<Int, List<Int>>()
    val repeatedAssignments = HashMap<Int, Set<Int>>()
    snapshot.series.forEachIndexed { position, series ->
        ensureActive()
        if (series.categoryOrders.size > 1) {
            val repeated = KeyIndex(series.categoryOrders, naturalOrder<Long>(), ensureActive) { it }.repeated().flatMapTo(HashSet()) { it.drop(1) }
            if (repeated.isNotEmpty()) repeatedAssignments[position] = repeated
        }
        if (series.mergedSeries.isEmpty()) return@forEachIndexed
        // Copies of a member are blocked, and with them the entry, so the first stands for them.
        val found = series.mergedSeries.map { index.positionsOf(it.member).firstOrNull() }
        if (null !in found) members[position] = found.filterNotNull()
    }
    val sources = KeyIndex(snapshot.sources, sourceKeyOrder, ensureActive) { it.source }
    val used = HashSet<Int>()
    listed.forEach { used.addAll(sources.positionsOf(snapshot.series[it].key.source).take(1)) }
    val named = snapshot.sources.indices.count { sources.positionsOf(snapshot.sources[it].source).first() == it }
    fun unnamed(key: ImportedSourceKey): Boolean {
        ensureActive()
        return key is ImportedSourceKey.Numbered && !key.isLocalFiles && sources.nameOf(snapshot, key) == null
    }
    val unnamedReferences = snapshot.series.count { unnamed(it.key.source) } + snapshot.savedSearches.count { unnamed(it.source.value) }
    val budget = RecordBudget(limits.maxRecords, ensureActive)
    return BackupContents(
        snapshot, limits, decoded.report, BackupEvidence(decoded.encoding, isSizeKnown), exclusions, titles, listed, members,
        repeatedAssignments, sources, named - used.size, validateSavedSearches(snapshot, budget), unnamedReferences, budget.records,
    )
}

private fun counts(series: ImportedSeries, blockedChapters: Set<Int>, blockedHistory: Set<Int>, ensureActive: () -> Unit): TitleCounts {
    val unsupported = listOf(series.version.isWritten, series.nextUpdateAt.isWritten, series.coverAddress != null).count { it }
    fun invalid(text: String?): Boolean {
        ensureActive()
        return text != null && '\u0000' in text
    }
    val unstorable = listOf(series.title.value, series.artist, series.author, series.description, series.notes.value).count(::invalid) +
        series.genres.count(::invalid) + series.excludedTranslators.count(::invalid)
    var versions = 0
    var invalidTexts = 0
    var defaults = 0
    var usableReading = 0
    var blockedReading = 0
    series.chapters.forEachIndexed { position, chapter ->
        ensureActive()
        if (position in blockedChapters) {
            if (chapter.hasReadingFacts) blockedReading++
            return@forEachIndexed
        }
        if (chapter.version.isWritten) versions++
        if (invalid(chapter.name)) invalidTexts++
        if (invalid(chapter.translation)) invalidTexts++
        if (chapter.hasReadingFacts) {
            usableReading++
        } else {
            if (chapter.isRead.isWritten) defaults++
            if (chapter.isBookmarked.isWritten) defaults++
            if (chapter.lastPage.isWritten) defaults++
        }
    }
    fun result(usable: Int, missing: Set<Int>, untimed: Int) = TitleCounts(
        usableReading = usableReading, blockedReading = blockedReading,
        unsupportedTitleFields = unsupported, unstorableTitleFields = unstorable,
        unsupportedChapterFields = versions, unstorableChapterFields = invalidTexts, readingDefaults = defaults,
        usableHistory = usable, blockedHistory = blockedHistory.size, missingHistory = missing, untimedHistory = untimed,
    )
    if (series.history.isEmpty()) return result(0, emptySet(), 0)
    val missing = HashSet<Int>()
    var untimed = 0
    var usable = 0
    val chapters = KeyIndex(series.chapters, naturalOrder<String>(), ensureActive) { it.key }
    series.history.forEachIndexed { position, record ->
        ensureActive()
        when {
            position in blockedHistory -> Unit
            chapters.positionsOf(record.chapterKey).isEmpty() -> missing.add(position)
            record.lastReadAt.epochMilliseconds == null -> untimed++
            else -> usable++
        }
    }
    return result(usable, missing, untimed)
}

/**
 * What importing [selection] would take and leave out. [library] holds the library's categories, or null
 * while they are not known to be current.
 */
internal suspend fun previewOf(
    contents: BackupContents,
    selection: PreviewSelection,
    library: List<LibraryCategory>?,
    supported: Set<PreviewGroup> = SupportedGroups,
): BackupPreview {
    val context = currentCoroutineContext()
    val snapshot = contents.snapshot
    val exclusions = contents.exclusions
    val decisions = RestoreDecisions(contents, selection.groups, supported)
    val tallies = PreviewGroup.entries.associateWith { Tally() }
    fun tally(group: PreviewGroup) = tallies.getValue(group)
    val nonmembers = Tally()
    val assignments = Tally()
    val chapters = Tally()
    val titleFields = Tally()
    val chapterFields = Tally()

    snapshot.series.forEachIndexed { position, series ->
        context.ensureActive()
        val counts = contents.titles[position]
        (if (series.isInLibrary.value) tally(PreviewGroup.Titles) else nonmembers).add(1, decisions.title(position))
        val blocked = exclusions.blockedChapters[position].orEmpty().size
        chapters.add(blocked, Omission.Unclear)
        chapters.add(series.chapters.size - blocked, decisions.chapterParent(position))
        if (decisions.title(position) == null) {
            titleFields.add(counts.unsupportedTitleFields, Omission.Unsupported)
            titleFields.add(counts.unstorableTitleFields, Omission.Unstorable)
            chapterFields.add(counts.unsupportedChapterFields, Omission.Unsupported)
            chapterFields.add(counts.unstorableChapterFields, Omission.Unstorable)
            decisions.group(PreviewGroup.Reading)?.let { chapterFields.add(counts.readingDefaults, it) }
        }
        with(tally(PreviewGroup.Reading)) {
            val blocked = decisions.group(PreviewGroup.Reading) ?: Omission.Unclear
            add(counts.usableReading, decisions.ofTitle(PreviewGroup.Reading, position))
            add(counts.blockedReading, blocked)
        }
        with(tally(PreviewGroup.History)) {
            val omission = decisions.ofTitle(PreviewGroup.History, position)
            add(counts.usableHistory, omission)
            add(counts.blockedHistory, decisions.group(PreviewGroup.History) ?: Omission.Unclear)
            add(counts.missingHistory.size, omission ?: Omission.MissingRecord)
            add(counts.untimedHistory, omission ?: Omission.UnknownTime)
        }
        tally(PreviewGroup.Trackers).add(series.trackers.size, decisions.ofTitle(PreviewGroup.Trackers, position))
        if (series.customDetails.hasAny) tally(PreviewGroup.CustomDetails).add(1, decisions.customDetails(position))
        if (series.mergedSeries.isNotEmpty()) tally(PreviewGroup.MergedSeries).add(series.mergedSeries.size, decisions.merges(position))
        series.categoryOrders.indices.forEach { assignments.add(1, decisions.assignment(position, it)) }
    }
    snapshot.categories.indices.forEach { tally(PreviewGroup.Categories).add(1, decisions.category(it)) }
    snapshot.savedSearches.indices.forEach {
        context.ensureActive()
        tally(PreviewGroup.SavedSearches).add(1, decisions.savedSearch(it))
    }
    tally(PreviewGroup.Feeds).add(snapshot.feeds.size, decisions.group(PreviewGroup.Feeds))

    return BackupPreview(
        evidence = contents.evidence,
        app = snapshot.app,
        hasEarlyRecords = snapshot.hasEarlyRecords,
        selection = selection.copy(groups = decisions.groups),
        groups = tallies.map { (group, tally) -> GroupCount(group, tally.count(), isSupported = group in decisions.supported) },
        nonmembers = nonmembers.count(),
        blocked = BlockReason.entries.associateWith { reason -> exclusions.blockedSeries.values.count { reason in it } }.filterValues { it > 0 },
        clashesInFile = conflictsOf(exclusions.clashingCategories.map { snapshot.categories[it].name }, hidden = 0),
        assignments = assignments.count(),
        chapters = chapters.count(),
        titleFields = titleFields.count().omitted,
        chapterFields = chapterFields.count().omitted,
        unnamedReferences = contents.unnamedReferences,
        conflicts = if (PreviewGroup.Categories in decisions.groups) library?.let { decisions.conflictsWith(it) } else conflictsOf(emptyList(), hidden = 0),
        losses = contents.report.losses,
        unusedFields = contents.report.unusedFields,
        titles = contents.page(selection.page),
        unlistedSources = contents.unlistedSources,
    )
}

private class Tally {
    private var inFile = 0
    private var included = 0
    private val omitted = HashMap<Omission, Int>()

    fun add(count: Int, omission: Omission?) {
        if (count == 0) return
        inFile += count
        if (omission == null) included += count else omitted[omission] = (omitted[omission] ?: 0) + count
    }

    fun count() = RecordCount(inFile, included, Omission.entries.mapNotNull { reason -> omitted[reason]?.let { reason to it } }.toMap())
}

private const val MAX_NAMES = 20
private const val MAX_SHOWN_CHARACTERS = 200

private fun conflictsOf(names: List<String>, hidden: Int) = CategoryConflicts(names.take(MAX_NAMES).map { it.trim().shortened() }, names.size, hidden)

/** The categories an import would take and whose names [library] has. */
private fun RestoreDecisions.conflictsWith(library: List<LibraryCategory>): CategoryConflicts {
    val existing = KeyIndex(library, storedNameOrder) { it.name }
    val visible = ArrayList<String>()
    var hidden = 0
    contents.snapshot.categories.forEachIndexed { position, category ->
        if (category(position) != null) return@forEachIndexed
        val same = existing.positionsOf(category.name)
        if (same.isEmpty()) return@forEachIndexed
        if (position in contents.exclusions.withheldCategories || same.any { library[it].hidden }) hidden++ else visible.add(category.name)
    }
    return conflictsOf(visible, hidden)
}

private fun BackupContents.page(index: Int): TitlePage {
    val last = maxOf(0, (listed.size - 1) / TitlePage.ROWS)
    val shown = index.coerceIn(0, last)
    val rows = listed.drop(shown * TitlePage.ROWS).take(TitlePage.ROWS).map { position ->
        val series = snapshot.series[position]
        TitleRow(position, series.title.value.takeUnless { '\u0000' in it }?.trim()?.ifEmpty { null }?.shortened(), label(series.key.source), series.chapters.size, series.isInLibrary.value)
    }
    val blocked = exclusions.blockedSeries.size
    return TitlePage(shown, rows, listed.size, snapshot.series.size - listed.size - blocked, blocked)
}

/** The only label the file has for [source], or its exact ID. Null for the other device's own files. */
internal fun BackupContents.label(source: ImportedSourceKey): String? {
    if (source is ImportedSourceKey.Numbered && source.isLocalFiles) return null
    return (nameOf(source) ?: source.exactText).shortened()
}

/** The only safe name that the file has for [source]. */
internal fun BackupContents.nameOf(source: ImportedSourceKey): String? = sources.nameOf(snapshot, source)

private fun KeyIndex<ImportedSource, ImportedSourceKey>.nameOf(snapshot: ImportSnapshot, source: ImportedSourceKey): String? =
    positionsOf(source).singleOrNull()?.let { snapshot.sources[it].name?.takeIf(String::safeName) }

/** Cut between code points, since one text in a file can fill pages. */
internal fun String.shortened(): String {
    if (length <= MAX_SHOWN_CHARACTERS) return this
    val end = if (this[MAX_SHOWN_CHARACTERS - 1].isHighSurrogate()) MAX_SHOWN_CHARACTERS - 1 else MAX_SHOWN_CHARACTERS
    return substring(0, end) + "…"
}
