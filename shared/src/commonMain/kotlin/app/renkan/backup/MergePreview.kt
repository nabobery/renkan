package app.renkan.backup

/**
 * The part of a comparison that may be shown, read aloud or logged. Hidden records are only numbers in it, and it has
 * no way back to the rest.
 */
internal data class MergePreview(
    val revision: Long,
    val result: MergeResult,
    val counts: MergeCounts,
    val hidden: HiddenCounts,
    /** Titles whose membership in the other app changed, which a merge leaves alone. */
    val membershipDifferences: Int,
    val detailDifferences: Int,
    /** Sources that get a name. No record counts for them. */
    val sourceNames: Int,
    /** Whether another collection shows some of these titles already. */
    val overlaps: Boolean,
    /** One page of the visible categories whose names the library has already. */
    val categories: List<CategoryQuestion>,
    /** How many there are on every page, answered or not. */
    val categoryQuestions: Int,
    val categoryPage: Int,
    val page: MergePage,
    /** False once the groups change, since what is offered and asked here was for the earlier ones. */
    val isAnswerable: Boolean = true,
)

/**
 * [isUnanswered] also when the name that was typed can't be used, whatever the reason. Without [isChecked] it is still that
 * of an earlier answer. [place] counts from 1 the questions
 * on all pages that show the same [name], in the order of the file, and is null for a name that shows once.
 */
internal data class CategoryQuestion(val category: Int, val name: String, val canReuse: Boolean, val isUnanswered: Boolean, val place: Int? = null, val isChecked: Boolean = true)

internal data class MergePage(val index: Int, val rows: List<MergeRow>, val visible: Int)

/**
 * [name] is the one shown here for a title the library has, and [fileTitle] the file's own while that is [offered]. [source]
 * is null for the other device's own files.
 */
internal data class MergeRow(
    val title: Int,
    val name: String?,
    val source: String?,
    val isKnown: Boolean,
    val offered: Set<TitleValue>,
    val fileTitle: String?,
    val hasChapterOffers: Boolean,
)

/**
 * A chapter for which something can be accepted by itself, named only by its number and translation. [bookmark] is what
 * the file says, so false takes a bookmark away. [claim] and [bookmark] are null when they aren't offered.
 */
internal data class ChapterOffer(
    val chapter: Int,
    val number: String?,
    val translation: String?,
    val claim: OfferedClaim?,
    val bookmark: Boolean?,
    val history: Boolean,
)

/** What the file says about reading a chapter. Null means that it says nothing, so that part stays. [page] counts from 0. */
internal data class OfferedClaim(val isRead: Boolean?, val page: Long?)

/** Category questions on one page. */
internal const val QUESTION_ROWS = 20

/** Titles and category questions turn their pages apart. A page beyond the last is the last one. */
internal fun mergePreviewOf(plan: MergePlan, page: Int, categoryPage: Int = 0): MergePreview {
    val facts = plan.facts
    val contents = facts.contents
    val listed = contents.listed.filter { it !in facts.privateTitles && it !in facts.incoming.excluded && it !in facts.incoming.unclear && facts.titles[it] !is TitleMatch.Closed }
    val shown = page.coerceIn(0, maxOf(0, (listed.size - 1) / TitlePage.ROWS))
    val rows = listed.drop(shown * TitlePage.ROWS).take(TitlePage.ROWS).map { position ->
        val series = contents.snapshot.series[position]
        val match = facts.titles[position] as? TitleMatch.Open
        val fileTitle = series.title.value.takeUnless { '\u0000' in it }?.trim()?.ifEmpty { null }?.shortened()
        val offered = TitleValue.entries.filterTo(LinkedHashSet()) { plan.isOffered(MergeItem.Title(position, it)) }
        MergeRow(
            position, if (match == null) fileTitle else match.shownTitle.shortened(), facts.sourceName(position), isKnown = match != null, offered,
            fileTitle = fileTitle.takeIf { TitleValue.Title in offered }, hasChapterOffers = match != null && offersOf(plan, position, match).any(),
        )
    }
    val questions = plan.categoryQuestions().withPlaces()
    val asked = categoryPage.coerceIn(0, maxOf(0, (questions.size - 1) / QUESTION_ROWS))
    return MergePreview(
        plan.choices.revision, plan.result, plan.counts, plan.hidden, plan.membershipDifferences, plan.detailDifferences, plan.effects.count { it is MergeEffect.LabelSource }, facts.overlaps,
        questions.drop(asked * QUESTION_ROWS).take(QUESTION_ROWS), questions.size, asked, MergePage(shown, rows, listed.size),
    )
}

/** One page of the chapters of a listed title for which [plan] offers something, and whether more follow. */
internal fun chapterOffers(plan: MergePlan, title: Int, page: Int): Pair<List<ChapterOffer>, Boolean> {
    require(page >= 0)
    val match = plan.facts.titles.getOrNull(title) as? TitleMatch.Open ?: return emptyList<ChapterOffer>() to false
    val first = page.toLong() * TitlePage.ROWS
    if (first >= match.chapters.size) return emptyList<ChapterOffer>() to false
    val found = offersOf(plan, title, match).drop(first.toInt()).take(TitlePage.ROWS + 1).toList()
    return found.take(TitlePage.ROWS) to (found.size > TitlePage.ROWS)
}

private fun offersOf(plan: MergePlan, title: Int, match: TitleMatch.Open): Sequence<ChapterOffer> =
    match.chapters.asSequence().withIndex().mapNotNull { (position, chapter) ->
        chapter ?: return@mapNotNull null
        val incoming = plan.facts.contents.snapshot.series[title].chapters[position]
        ChapterOffer(
            position, chapter.shownNumber?.shortened(), chapter.shownTranslation?.shortened(),
            claim = if (!plan.isOffered(MergeItem.Claim(title, position))) null else OfferedClaim(
                incoming.isRead.value.takeIf { incoming.isRead.isWritten }, incoming.rawLastPage.takeIf { incoming.lastPage.isWritten },
            ),
            bookmark = incoming.isBookmarked.value.takeIf { plan.isOffered(MergeItem.Bookmark(title, position)) },
            history = plan.isOffered(MergeItem.History(title, position)),
        ).takeIf { it.claim != null || it.bookmark != null || it.history }
    }

private fun List<CategoryQuestion>.withPlaces(): List<CategoryQuestion> {
    val alike = groupingBy { it.name }.eachCount()
    val seen = HashMap<String, Int>()
    return map { question ->
        if (alike.getValue(question.name) == 1) return@map question
        val place = (seen[question.name] ?: 0) + 1
        seen[question.name] = place
        question.copy(place = place)
    }
}

/** What the other device's own files are called in place of a source. */
internal const val DEVICE_FILES = "Files on the other device"

/** What a screen may call a source. */
internal sealed interface ShownSource {
    data object DeviceFiles : ShownSource
    data class FromFile(val label: String) : ShownSource
    data class Stored(val label: String) : ShownSource
    data class Id(val id: String) : ShownSource
}

/** A stored label, with the exact text that a title that may be shown once vouched for. */
internal data class LabelEvidence(val label: String?, val shownAs: String?) {
    override fun toString() = "LabelEvidence"
}

/** [vouches] when the row in the file would let the stored label show from now on. */
internal data class SourceLabelDecision(val shown: ShownSource?, val vouches: Boolean)

/**
 * Names the source of one row. A stored label shows only with its own evidence and while [hasVisibleTitle] of the
 * collection uses the source, because a label can come from a search or a hidden title. [fileLabel] is the only safe name
 * the file has. A row that may not be shown has no source either.
 */
internal fun sourceLabel(source: String, fileLabel: String?, stored: LabelEvidence?, hasVisibleTitle: Boolean, isRowShown: Boolean): SourceLabelDecision {
    val known = stored?.label?.takeIf { it == stored.shownAs }
    return when {
        !isRowShown -> SourceLabelDecision(null, false)
        source == "0" -> SourceLabelDecision(ShownSource.DeviceFiles, false)
        known != null && hasVisibleTitle -> SourceLabelDecision(ShownSource.Stored(known), false)
        fileLabel != null -> SourceLabelDecision(ShownSource.FromFile(fileLabel), known == null && (stored?.label == null || stored.label == fileLabel))
        else -> SourceLabelDecision(ShownSource.Id(source), false)
    }
}
