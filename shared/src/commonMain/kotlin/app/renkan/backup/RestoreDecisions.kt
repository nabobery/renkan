package app.renkan.backup

internal val DefaultGroups: Set<PreviewGroup> = setOf(PreviewGroup.Titles, PreviewGroup.Categories, PreviewGroup.Reading, PreviewGroup.History)

internal val SupportedGroups = DefaultGroups + PreviewGroup.SavedSearches

/**
 * Decides for each record of [contents] whether an import of [groups] takes it, or why it does not. The
 * preview counts with it, and a writer must ask it too, so that what is written is what was shown.
 * Records are named by their positions in [BackupContents.snapshot]. Null means the record is taken.
 *
 * It does not know the library. Names the library already has are the caller's to settle.
 */
internal class RestoreDecisions(
    val contents: BackupContents,
    groups: Set<PreviewGroup>,
    supported: Set<PreviewGroup> = SupportedGroups,
) {
    val groups = buildSet { addAll(groups) }
    val supported = buildSet { addAll(supported) }
    private val series get() = contents.snapshot.series
    private val exclusions get() = contents.exclusions

    /** Why what belongs to each title is left out with it. */
    private val titles: Array<Omission?> = Array(series.size) { position ->
        val counts = contents.titles[position]
        val hasReading = isTaken(PreviewGroup.Reading) && counts.usableReading > 0 || isTaken(PreviewGroup.History) && counts.usableHistory > 0
        when {
            position in exclusions.blockedSeries || position in exclusions.unprotectedSeries -> Omission.Unclear
            !series[position].isInLibrary.value && !hasReading -> Omission.NoReadingSelected
            !isTaken(PreviewGroup.Titles) -> Omission.NeedsTitle
            position in exclusions.withheldSeries && !isTaken(PreviewGroup.Categories) -> Omission.NeedsCategories
            else -> null
        }
    }

    private fun isTaken(group: PreviewGroup) = group in supported && group in groups

    /** Why no record of [group] is taken. */
    fun group(group: PreviewGroup): Omission? = when (group) {
        !in supported -> Omission.Unsupported
        !in groups -> Omission.NotSelected
        else -> null
    }

    fun title(position: Int): Omission? = group(PreviewGroup.Titles) ?: titles[position]

    internal fun chapterParent(title: Int): Omission? = titles[title]

    /** Whether the chapter itself is taken. What was read of it is decided by [reading]. */
    fun chapter(title: Int, position: Int): Omission? = unclearIf(isIn(exclusions.blockedChapters, title, position)) ?: chapterParent(title)

    /** For a chapter that [hasReadingFacts]. */
    fun reading(title: Int, position: Int): Omission? = group(PreviewGroup.Reading) ?: chapter(title, position)

    fun history(title: Int, position: Int): Omission? = group(PreviewGroup.History)
        ?: unclearIf(isIn(exclusions.blockedHistory, title, position))
        ?: titles[title]
        ?: contents.historyProblem(title, position)

    fun category(position: Int): Omission? = group(PreviewGroup.Categories) ?: when (position) {
        in exclusions.blockedCategories -> Omission.Unclear
        in exclusions.clashingCategories -> Omission.NeedsChoice
        else -> null
    }

    /** Whether [title] is filed under the category that its reference at [position] names. */
    fun assignment(title: Int, position: Int): Omission? = group(PreviewGroup.Categories)
        ?: titles[title]
        ?: Omission.Repeated.takeIf { isIn(contents.repeatedAssignments, title, position) }
        ?: Omission.NeedsChoice.takeIf { series[title].categoryOrders[position] in contents.clashingOrders }

    fun tracker(title: Int, position: Int): Omission? = ofTitle(PreviewGroup.Trackers, title).also { series[title].trackers[position] }

    /** A title's merge references are taken together or not at all. */
    fun merge(title: Int, position: Int): Omission? = merges(title).also { series[title].mergedSeries[position] }

    internal fun merges(title: Int): Omission? = ofTitle(PreviewGroup.MergedSeries, title) ?: Omission.NeedsMember.takeIf { contents.members.getValue(title).any { titles[it] != null } }

    /** For a title whose custom details [hasAny]. */
    fun customDetails(title: Int): Omission? = ofTitle(PreviewGroup.CustomDetails, title)

    fun savedSearch(position: Int): Omission? = group(PreviewGroup.SavedSearches) ?: contents.searches[position].omission

    fun selectedSearches(ensureActive: () -> Unit = {}): List<ValidatedSearch> = contents.searches.mapIndexedNotNull { position, result ->
        ensureActive()
        if (savedSearch(position) == null) (result as SearchDecision.Accepted).facts else null
    }

    fun feed(position: Int): Omission? = group(PreviewGroup.Feeds).also { contents.snapshot.feeds[position] }

    /** Why a record of [group] is left out with its [title]. */
    internal fun ofTitle(group: PreviewGroup, title: Int): Omission? = group(group) ?: titles[title]

    private fun isIn(positions: Map<Int, Set<Int>>, title: Int, position: Int) = positions[title]?.contains(position) == true

    private fun unclearIf(isUnclear: Boolean): Omission? = Omission.Unclear.takeIf { isUnclear }
}

/** Whether the file says anything about reading this chapter, apart from its history. */
internal val ImportedChapter.hasReadingFacts: Boolean get() = isRead.value || isBookmarked.value || rawLastPage > 0L

internal val ImportedCustomDetails.hasAny: Boolean
    get() = title != null || artist != null || author != null || description != null || genres.isNotEmpty() || status.isWritten || coverWritten
