package app.renkan.backup

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.StoredMatch
import app.renkan.library.storage.StoredSource

/** What a merge does with a record. A fresh import keeps its own, shorter list. */
internal enum class MergeOutcome {
    Stored,
    Changed,
    Unchanged,

    /** The library's own values stay although the file has others. */
    KeptLocal,

    /** Only a part of what the file says was accepted. */
    Partial,

    /** Files or a source lead to the title, so an import leaves all of it alone. */
    Linked,
    Removed,

    /** The person left its source out. */
    SourceExcluded,
    Unsupported,
    NotSelected,
    Unclear,
    NoReadingSelected,
    NeedsTitle,
    NeedsCategories,
    NeedsMember,
    MissingRecord,
    UnknownTime,
    NeedsChoice,
    Unstorable,
    Repeated,
}

private val Omission.merged: MergeOutcome get() = when (this) {
    Omission.Unsupported -> MergeOutcome.Unsupported
    Omission.NotSelected -> MergeOutcome.NotSelected
    Omission.Unclear -> MergeOutcome.Unclear
    Omission.NoReadingSelected -> MergeOutcome.NoReadingSelected
    Omission.NeedsTitle -> MergeOutcome.NeedsTitle
    Omission.NeedsCategories -> MergeOutcome.NeedsCategories
    Omission.NeedsMember -> MergeOutcome.NeedsMember
    Omission.MissingRecord -> MergeOutcome.MissingRecord
    Omission.UnknownTime -> MergeOutcome.UnknownTime
    Omission.NeedsChoice -> MergeOutcome.NeedsChoice
    Omission.Unstorable -> MergeOutcome.Unstorable
    Omission.Repeated -> MergeOutcome.Repeated
}

internal typealias MergeCounts = Map<ImportRecord, Map<MergeOutcome, Int>>

/** One change that a person can accept by itself. Positions are those in the file. */
internal sealed interface MergeItem {
    val title: Int

    data class Title(override val title: Int, val value: TitleValue) : MergeItem
    data class Claim(override val title: Int, val chapter: Int) : MergeItem
    data class Bookmark(override val title: Int, val chapter: Int) : MergeItem
    data class History(override val title: Int, val chapter: Int) : MergeItem
}

/** What to do with a category whose name the library already has, and may show. */
internal sealed interface CategoryChoice {
    data object Reuse : CategoryChoice
    data object Skip : CategoryChoice
    data class Rename(val name: String) : CategoryChoice {
        override fun toString() = "Rename"
    }
}

/**
 * What the person chose. Every consent starts as refused. [revision] rises with each change, also one that is taken
 * back, so that an earlier review never covers a later choice.
 */
@ConsistentCopyVisibility
internal data class MergeChoices private constructor(
    val groups: Set<PreviewGroup>,
    val fillsMissingReading: Boolean,
    /** Filing titles the library has under categories they were not in. */
    val filesExistingTitles: Boolean,
    /** Changes to what is hidden here already, by their number. */
    val changesHidden: Boolean,
    /** New categories that start hidden, by their number. */
    val createsHiddenCategories: Boolean,
    /** Hiding titles that show now, by their number. */
    val hidesShownTitles: Boolean,
    val categories: Map<Int, CategoryChoice>,
    val items: Set<MergeItem>,
    val revision: Long,
) {
    constructor(groups: Set<PreviewGroup>) : this(
        groups.toSet(), fillsMissingReading = false, filesExistingTitles = false, changesHidden = false,
        createsHiddenCategories = false, hidesShownTitles = false, emptyMap(), emptySet(), 0,
    )

    fun change(
        groups: Set<PreviewGroup> = this.groups,
        fillsMissingReading: Boolean = this.fillsMissingReading,
        filesExistingTitles: Boolean = this.filesExistingTitles,
        changesHidden: Boolean = this.changesHidden,
        createsHiddenCategories: Boolean = this.createsHiddenCategories,
        hidesShownTitles: Boolean = this.hidesShownTitles,
        categories: Map<Int, CategoryChoice> = this.categories,
        items: Set<MergeItem> = this.items,
    ) = MergeChoices(
        groups.toSet(), fillsMissingReading, filesExistingTitles, changesHidden, createsHiddenCategories, hidesShownTitles,
        categories.toMap(), items.toSet(), revision + 1,
    )

    /** For another comparison, whose records may be others even when their numbers are the same. */
    fun withoutAgreements() = change(
        fillsMissingReading = false, filesExistingTitles = false, changesHidden = false, createsHiddenCategories = false, hidesShownTitles = false,
        categories = emptyMap(), items = emptySet(),
    )
}

/** One proposed write, for a later writer to check again and apply. It may name what the library hides. */
internal sealed class MergeEffect {
    final override fun toString(): String = this::class.simpleName.orEmpty()

    /** [isShown] says whether a title that may be shown supplied [label]. */
    data class StoreSource(val source: String, val label: String?, val isShown: Boolean) : MergeEffect()

    /** Lets a source that the collection has be called [label], which it has no other name than. */
    data class LabelSource(val source: String, val label: String) : MergeEffect()
    data class StoreCategory(val category: Int, val name: String, val isHidden: Boolean) : MergeEffect()
    data class ReuseCategory(val category: Int, val live: CategoryId) : MergeEffect()
    data class StoreTitle(val title: Int) : MergeEffect()
    data class ChangeTitle(val edition: EditionId, val title: Int, val values: Set<TitleValue>) : MergeEffect()

    /** [edition] is null for a title that this import stores. With [isFiled] the person has it there already, so only the origin is new. */
    data class FileTitle(val edition: EditionId?, val title: Int, val category: Int, val isFiled: Boolean) : MergeEffect()
    data class StoreChapter(val edition: EditionId?, val title: Int, val chapter: Int, val position: Int) : MergeEffect()
    data class MoveChapter(val shift: Placement.Shift) : MergeEffect()

    /** What a stored chapter holds afterwards, in the reading [generation] it has now. */
    data class SetClaim(val chapter: ChapterId, val read: Boolean?, val lastPage: Long?, val generation: Long) : MergeEffect()
    data class SetBookmark(val chapter: ChapterId, val bookmarked: Boolean) : MergeEffect()

    /** For a chapter that this import stores. */
    data class StoreReading(val title: Int, val chapter: Int) : MergeEffect()

    /** [chapter] is null for a chapter that this import stores. */
    data class StoreHistory(val chapter: ChapterId?, val title: Int, val history: Int) : MergeEffect()
    data class StoreSearch(val search: Int) : MergeEffect()
}

internal enum class MergeResult {
    NothingSelected,

    /** The file has nothing of the chosen kinds. */
    NoRecords,
    AllLeftOut,
    Unchanged,

    /** A new collection needs a title or a category, and only searches remain. */
    NeedsTitleOrCategory,
    Changes,
}

/**
 * Records that a person agrees to by their number, since nothing else of them may be shown. They follow the chosen
 * groups but none of these agreements. [MergeChoices.changesHidden] covers [titles] and [filedInHidden], which have no title in common.
 */
internal data class HiddenCounts(
    val newCategories: Int,
    /** Titles hidden here that can change at all and for which the file has something of the chosen groups. */
    val titles: Int,
    /** Titles not hidden here, new or showing now, that the file would file under a hidden category the library has. */
    val filedInHidden: Int,
    /** Titles that show now and that the file would hide, in whichever category. */
    val newlyHidden: Int,
)

/** Everything the plan rests on, with exact values. A writer must find the same again, also for a plan without effects. */
internal data class MergeBasis(
    val titles: List<TitleMatch?>,
    val categories: List<CategoryMatch?>,
    val sources: Map<String, StoredSource?>,
    val searches: Set<Int>,
    val effects: List<MergeEffect>,
) {
    override fun toString() = "MergeBasis"
}

/** Decides every record of the file for one set of [choices]. Asking again needs no read. */
internal class MergePlan(val facts: MergeFacts, val choices: MergeChoices, private val ensureActive: () -> Unit = {}) {
    private val contents = facts.contents
    private val snapshot = contents.snapshot
    private val exclusions = contents.exclusions
    private val groups = choices.groups.intersect(SupportedGroups)
    private val takesTitles = PreviewGroup.Titles in groups
    private val takesCategories = PreviewGroup.Categories in groups
    private val takesReading = PreviewGroup.Reading in groups
    private val takesHistory = PreviewGroup.History in groups

    /** Live categories that the collection has under the exact name of another incoming one. */
    private val claimedCategories = HashSet<CategoryId>()
    private val targets: List<Target> = categoryTargets()

    /** Why nothing under a title may be stored, or null. */
    private val parents: List<MergeOutcome?> = snapshot.series.indices.map(::parent)

    private val tally = HashMap<ImportRecord, HashMap<MergeOutcome, Int>>()

    /** Titles whose membership in the other app is not what it was. No import changes it. */
    var membershipDifferences = 0
        private set

    /** Records that differ in nothing but times, flags and other details nobody sees. They stay as first imported. */
    var detailDifferences = 0
        private set

    val effects: List<MergeEffect> = ArrayList<MergeEffect>().also { list ->
        snapshot.categories.indices.forEach { category(it, list::add) }
        snapshot.series.indices.forEach { title(it, list::add) }
        snapshot.savedSearches.indices.forEach { search(it, list::add) }
        snapshot.feeds.forEach { _ -> count(ImportRecord.Feed, MergeOutcome.Unsupported) }
        sources(list)
    }

    val counts: MergeCounts = tally.mapValues { it.value.toMap() }

    val hidden: HiddenCounts = hiddenCounts()

    val result: MergeResult = run {
        val chosen = counts.values.flatMap { it.keys } - setOf(MergeOutcome.NotSelected, MergeOutcome.Unsupported)
        val stored = listOf(ImportRecord.Title, ImportRecord.Nonmember, ImportRecord.Category).any { MergeOutcome.Stored in counts[it].orEmpty() }
        // While the group is on, only an answer leaves a category out this way.
        val hasSkipped = takesCategories && MergeOutcome.NotSelected in counts[ImportRecord.Category].orEmpty()
        when {
            groups.isEmpty() -> MergeResult.NothingSelected
            facts.isSeparate && effects.isNotEmpty() && !stored -> MergeResult.NeedsTitleOrCategory
            effects.isNotEmpty() -> MergeResult.Changes
            chosen.isEmpty() && !hasSkipped -> MergeResult.NoRecords
            MergeOutcome.Unchanged in chosen || MergeOutcome.KeptLocal in chosen -> MergeResult.Unchanged
            else -> MergeResult.AllLeftOut
        }
    }

    /** What has to hold still. It leaves out what only a group that is off would use. */
    val basis: MergeBasis get() = MergeBasis(
        titles = facts.titles.map { match ->
            if (match !is TitleMatch.Open) return@map match
            match.copy(
                differences = if (takesTitles) match.differences else emptyList(),
                olderDetails = if (takesTitles) match.olderDetails else null,
                placement = if (takesTitles) match.placement else null,
                baselines = if (takesCategories) match.baselines else emptySet(),
                undone = if (takesCategories) match.undone else emptySet(),
                categories = if (takesCategories) match.categories else emptySet(),
                chapters = match.chapters.map {
                    it?.copy(
                        text = if (takesTitles) it.text else null,
                        olderDetails = if (takesTitles) it.olderDetails else null,
                        reading = if (takesReading) it.reading else null,
                        history = if (takesHistory) it.history else null,
                    )
                },
            )
        },
        categories = facts.categories,
        sources = facts.sources,
        searches = if (PreviewGroup.SavedSearches in groups) facts.storedSearches else emptySet(),
        effects = effects,
    )

    private fun count(record: ImportRecord, outcome: MergeOutcome, count: Int = 1) {
        if (count == 0) return
        val outcomes = tally.getOrPut(record) { HashMap() }
        outcomes[outcome] = (outcomes[outcome] ?: 0) + count
    }

    // Categories

    /** Where titles filed under an incoming category go, or why they can't. */
    private sealed interface Target {
        val isHidden: Boolean

        /** Null until this import creates it. */
        val live: CategoryId? get() = null

        class None(val reason: MergeOutcome) : Target {
            override val isHidden get() = false
        }

        /** The collection has it already. */
        class Known(val baseline: String, override val live: CategoryId, override val isHidden: Boolean) : Target
        class New(val name: String, override val isHidden: Boolean) : Target
        class Reused(override val live: CategoryId) : Target {
            override val isHidden get() = false
        }
    }

    /** A category the file hides, whose name nothing has. It depends on no choice, so no choice changes its number. */
    private fun isNewHidden(position: Int): Boolean {
        val match = facts.categories[position] ?: return false
        return snapshot.categories[position].isHidden.value && position !in exclusions.clashingCategories && match.isNew
    }

    private fun hiddenCounts(): HiddenCounts {
        var titles = 0
        var filed = 0
        var newlyHidden = 0
        for (position in snapshot.series.indices) {
            ensureActive()
            val match = facts.titles[position]
            if (position in facts.incoming.excluded || position in facts.incoming.unclear || match is TitleMatch.Closed) continue
            if (match == null && (!takesTitles || lacksReading(position))) continue
            val open = match as? TitleMatch.Open
            val hiding = if (takesCategories) hidingCategories(position, open) else emptyList()
            val isFiled = hiding.any { targets[it] is Target.Known }
            when {
                open == null -> if (isFiled) filed++
                open.isHidden -> if (open.isProtected && hasChosen(position) || hiding.any { lacksOrigin(open, targets[it]) }) titles++
                hiding.isNotEmpty() -> {
                    newlyHidden++
                    if (isFiled) filed++
                }
            }
        }
        return HiddenCounts(if (takesCategories) snapshot.categories.indices.count(::isNewHidden) else 0, titles, filed, newlyHidden)
    }

    private fun hasChosen(title: Int): Boolean {
        val counts = contents.titles[title]
        return takesTitles || takesCategories && snapshot.series[title].categoryOrders.isNotEmpty() ||
            takesReading && counts.usableReading > 0 || takesHistory && counts.usableHistory > 0
    }

    /** The hidden categories the file would add [title] to, whether or not that was agreed to. */
    private fun hidingCategories(title: Int, match: TitleMatch.Open?): List<Int> =
        snapshot.series[title].categoryOrders.indices.filter { contents.repeatedAssignments[title]?.contains(it) != true }
            .mapNotNull { facts.incoming.categoryOf(snapshot.series[title].categoryOrders[it]) }
            .filter { category ->
                val target = targets[category]
                if (target !is Target.Known) return@filter isNewHidden(category)
                target.isHidden && (match == null || target.live !in match.undone && target.baseline !in match.baselines)
            }

    /** Whether the title is in the hidden category already and only the record that an import filed it there is missing. */
    private fun lacksOrigin(match: TitleMatch.Open, target: Target) =
        target is Target.Known && target.isHidden && target.live in match.categories && target.baseline !in match.baselines

    private fun categoryTargets(): List<Target> {
        val categories = snapshot.categories
        val names = KeyIndex(categories, storedNameOrder, ensureActive) { it.name }
        val renamed = KeyIndex(choices.categories.values.filterIsInstance<CategoryChoice.Rename>(), storedNameOrder, ensureActive) { it.name }
        // The same answer whatever has the name, so it doesn't tell of one that is hidden.
        fun isFree(name: String) = name.safeName() && !facts.storedCategories.isTaken(name) && names.positionsOf(name).isEmpty() && renamed.positionsOf(name).size == 1
        // How many of the file's categories still claim a name that the library can keep only once.
        val claims = HashMap<Int, Int>()
        fun nameOf(position: Int) = names.positionsOf(categories[position].name).first()
        for (position in exclusions.clashingCategories) {
            val choice = choices.categories[position]
            if (choice != CategoryChoice.Skip && (choice !is CategoryChoice.Rename || !isFree(choice.name))) claims[nameOf(position)] = (claims[nameOf(position)] ?: 0) + 1
        }
        val targets = categories.indices.map { position ->
            ensureActive()
            val match = facts.categories[position] ?: return@map Target.None(MergeOutcome.Unclear)
            val isHidden = categories[position].isHidden.value
            val baseline = match.exact
            when {
                match.isAmbiguous -> Target.None(MergeOutcome.NeedsChoice)
                // Its order or name makes it one with a hidden category, though it isn't called hidden itself.
                position in exclusions.withheldCategories && !isHidden -> Target.None(MergeOutcome.NeedsChoice)
                baseline != null && baseline.hidden != isHidden -> Target.None(MergeOutcome.NeedsChoice)
                baseline != null && match.mapped == null -> Target.None(MergeOutcome.KeptLocal)
                baseline != null && (if (isHidden) match.isIntact else !match.mapped!!.hidden) -> Target.Known(baseline.id, match.mapped!!.id, isHidden)
                baseline != null -> Target.None(MergeOutcome.NeedsChoice)
                isHidden -> if (isNewHidden(position) && choices.createsHiddenCategories) Target.New(categories[position].name, true) else Target.None(MergeOutcome.NeedsChoice)
                match.hasHidden -> Target.None(MergeOutcome.NeedsChoice)
                match.isNew && (position !in exclusions.clashingCategories || choices.categories[position] == null && claims[nameOf(position)] == 1) ->
                    Target.New(categories[position].name, false)
                else -> when (val choice = choices.categories[position]) {
                    null -> Target.None(MergeOutcome.NeedsChoice)
                    CategoryChoice.Skip -> Target.None(MergeOutcome.NotSelected)
                    CategoryChoice.Reuse -> match.live?.let { Target.Reused(it.id) } ?: Target.None(MergeOutcome.NeedsChoice)
                    is CategoryChoice.Rename -> if (isFree(choice.name)) Target.New(choice.name.trim(), false) else Target.None(MergeOutcome.NeedsChoice)
                }
            }
        }
        targets.mapNotNullTo(claimedCategories) { (it as? Target.Known)?.live }
        val free = targets.map { if (it is Target.Reused && it.live in claimedCategories) Target.None(MergeOutcome.NeedsChoice) else it }
        val live = free.groupingBy { it.live }.eachCount()
        return free.map { target ->
            if (target.live != null && live.getValue(target.live) > 1) Target.None(MergeOutcome.NeedsChoice) else target
        }
    }

    private fun category(position: Int, effect: (MergeEffect) -> Unit) {
        ensureActive()
        val target = targets[position]
        val outcome = when {
            !takesCategories -> MergeOutcome.NotSelected
            target is Target.None -> target.reason
            target is Target.Known -> MergeOutcome.Unchanged
            else -> MergeOutcome.Stored
        }
        count(ImportRecord.Category, outcome)
        if (outcome != MergeOutcome.Stored) return
        if (target is Target.New) effect(MergeEffect.StoreCategory(position, target.name, target.isHidden))
        if (target is Target.Reused) effect(MergeEffect.ReuseCategory(position, target.live))
    }

    /** Incoming categories that a person can settle, because both they and what has their name may be shown. */
    fun categoryQuestions(): List<CategoryQuestion> = if (!takesCategories) emptyList() else snapshot.categories.indices.mapNotNull { position ->
        val match = facts.categories[position] ?: return@mapNotNull null
        val isOpen = position !in exclusions.withheldCategories && !match.hasHidden && match.exact == null && !match.isAmbiguous
        if (!isOpen || match.isNew && position !in exclusions.clashingCategories) return@mapNotNull null
        CategoryQuestion(position, snapshot.categories[position].name.trim().shortened(), match.live != null && match.live.id !in claimedCategories, (targets[position] as? Target.None)?.reason == MergeOutcome.NeedsChoice)
    }

    private fun targetsOf(title: Int): List<Target> =
        facts.incoming.categoriesOf(title).map(targets::get)

    // Titles

    private fun parent(position: Int): MergeOutcome? {
        ensureActive()
        val match = facts.titles[position]
        return when {
            position in facts.incoming.excluded -> MergeOutcome.SourceExcluded
            position in facts.incoming.unclear -> MergeOutcome.Unclear
            match is TitleMatch.Closed -> when (match.stored) {
                is StoredMatch.Removed -> MergeOutcome.Removed
                is StoredMatch.Linked -> MergeOutcome.Linked
                is StoredMatch.Unclear, is StoredMatch.Open -> MergeOutcome.Unclear
            }
            match is TitleMatch.Open -> when {
                position !in facts.privateTitles -> null
                !match.isProtected -> MergeOutcome.NeedsCategories
                !choices.changesHidden -> MergeOutcome.NeedsChoice
                else -> null
            }
            else -> newTitle(position)
        }
    }

    private fun newTitle(position: Int): MergeOutcome? {
        val hiding = if (takesCategories) targetsOf(position).filter { it.isHidden } else emptyList()
        return when {
            lacksReading(position) -> MergeOutcome.NoReadingSelected
            !takesTitles -> MergeOutcome.NeedsTitle
            position !in facts.privateTitles || hiding.any { it is Target.New || choices.changesHidden } -> null
            hiding.isEmpty() -> MergeOutcome.NeedsCategories
            else -> MergeOutcome.NeedsChoice
        }
    }

    /** Whether the other app kept it only for its reading, and none of that was chosen. */
    private fun lacksReading(position: Int): Boolean {
        val counts = contents.titles[position]
        val hasReading = takesReading && counts.usableReading > 0 || takesHistory && counts.usableHistory > 0
        return !snapshot.series[position].isInLibrary.value && !hasReading
    }

    private fun isAccepted(item: MergeItem) = item in choices.items && isOffered(item)

    /** Whether the item can be accepted by itself: it can be shown, told apart, and has a value the library can use. */
    fun isOffered(item: MergeItem): Boolean = when (item) {
        is MergeItem.Title -> takesTitles && item.title in facts.distinctTitles && open(item.title)?.differences?.any { it.value == item.value } == true && isUsable(item)
        is MergeItem.Claim -> takesReading && chapter(item.title, item.chapter)?.reading?.claim(snapshot.series[item.title].chapters[item.chapter]) in offeredClaims
        is MergeItem.Bookmark -> takesReading && chapter(item.title, item.chapter)?.reading?.isBookmarkEqual(snapshot.series[item.title].chapters[item.chapter]) == false
        is MergeItem.History -> takesHistory && chapter(item.title, item.chapter)?.history?.let { differs(snapshot.series[item.title].history[it.record], it.facts) } == true
    }

    /** For each title, the chapters that offer something to accept by itself. Each title is looked through once, when first asked about. */
    private val offeredChapters: List<Lazy<List<Int>>> = snapshot.series.indices.map { title -> lazy { offeredChaptersOf(title) } }

    /** Positions of the chapters of [title] that offer a claim, a bookmark or history, in order. */
    fun offeredChapters(title: Int): List<Int> = offeredChapters.getOrNull(title)?.value.orEmpty()

    private fun offeredChaptersOf(title: Int): List<Int> {
        val chapters = open(title)?.chapters ?: return emptyList()
        return chapters.indices.filter { position ->
            ensureActive()
            chapters[position] != null &&
                (isOffered(MergeItem.Claim(title, position)) || isOffered(MergeItem.Bookmark(title, position)) || isOffered(MergeItem.History(title, position)))
        }
    }

    private fun open(title: Int) = facts.titles.getOrNull(title) as? TitleMatch.Open

    private fun chapter(title: Int, chapter: Int): ChapterMatch? =
        if (title !in facts.distinctTitles || parents[title] != null) null else open(title)?.chapters?.getOrNull(chapter)?.takeIf { it.isDistinct }

    private fun isUsable(item: MergeItem.Title): Boolean {
        val series = snapshot.series[item.title]
        return when (item.value) {
            TitleValue.Title -> series.title.value.isNotBlank()
            TitleValue.Artist -> !series.artist.isNullOrBlank()
            TitleValue.Author -> !series.author.isNullOrBlank()
            TitleValue.Description -> !series.description.isNullOrBlank()
            TitleValue.Genres -> series.genres.none { '\u0000' in it }
            TitleValue.Status -> true
            TitleValue.Notes -> false
        }
    }

    private fun title(position: Int, effect: (MergeEffect) -> Unit) {
        ensureActive()
        val series = snapshot.series[position]
        val match = open(position)
        val parent = parents[position]
        val isRetained = takesTitles && parent == null
        val record = if (series.isInLibrary.value) ImportRecord.Title else ImportRecord.Nonmember
        when {
            !takesTitles -> count(record, MergeOutcome.NotSelected)
            parent != null -> count(record, parent)
            match == null -> {
                count(record, MergeOutcome.Stored)
                effect(MergeEffect.StoreTitle(position))
            }
            else -> known(position, match, record, effect)
        }
        if (isRetained) {
            val counts = contents.titles[position]
            count(ImportRecord.TitleField, MergeOutcome.Unsupported, counts.unsupportedTitleFields)
            count(ImportRecord.TitleField, MergeOutcome.Unstorable, counts.unstorableTitleFields)
        }
        count(ImportRecord.Tracker, MergeOutcome.Unsupported, series.trackers.size)
        count(ImportRecord.Merge, MergeOutcome.Unsupported, series.mergedSeries.size)
        if (series.customDetails.hasAny) count(ImportRecord.CustomDetails, MergeOutcome.Unsupported)
        series.categoryOrders.indices.forEach { assignment(position, it, effect) }
        val blocked = exclusions.blockedChapters[position].orEmpty()
        val slots = if (match == null && isRetained) series.readingOrder(blocked).withIndex().associate { it.value to it.index } else match?.placement?.added
        series.chapters.indices.forEach { chapter(position, it, slots, effect) }
        if (isRetained) match?.placement?.shifts?.forEach { effect(MergeEffect.MoveChapter(it)) }
        series.history.indices.forEach { history(position, it, slots, effect) }
    }

    private fun known(position: Int, match: TitleMatch.Open, record: ImportRecord, effect: (MergeEffect) -> Unit) {
        val accepted = match.differences.map { it.value }.filterTo(LinkedHashSet()) { isAccepted(MergeItem.Title(position, it)) }
        val kept = match.differences.size - accepted.size
        count(
            record,
            when {
                match.differences.isEmpty() -> MergeOutcome.Unchanged
                accepted.isEmpty() -> MergeOutcome.KeptLocal
                kept > 0 -> MergeOutcome.Partial
                else -> MergeOutcome.Changed
            },
        )
        if (accepted.isNotEmpty()) {
            count(ImportRecord.TitleField, MergeOutcome.KeptLocal, kept)
            effect(MergeEffect.ChangeTitle(match.editionId, position, accepted))
        }
        if (snapshot.series[position].isInLibrary.value != match.added) {
            count(ImportRecord.TitleField, MergeOutcome.KeptLocal)
            membershipDifferences++
        }
        if (match.differences.isEmpty() && match.olderDetails != null && position !in facts.privateTitles) detailDifferences++
    }

    private fun assignment(title: Int, at: Int, effect: (MergeEffect) -> Unit) {
        val outcome = run {
            if (!takesCategories) return@run MergeOutcome.NotSelected
            val match = open(title)
            val parent = parents[title]
            val mayNeedProtection = parent == MergeOutcome.NeedsCategories || parent == MergeOutcome.NeedsChoice
            if (parent != null && !mayNeedProtection) return@run parent
            if (contents.repeatedAssignments[title]?.contains(at) == true) return@run MergeOutcome.Repeated
            val category = checkNotNull(facts.incoming.categoryOf(snapshot.series[title].categoryOrders[at]))
            val target = targets[category]
            if (target is Target.None) return@run target.reason
            // The person took it out of there, which no consent undoes.
            if (match != null && target.live in match.undone) return@run MergeOutcome.KeptLocal
            if (match != null && target is Target.Known && target.baseline in match.baselines) return@run parent ?: MergeOutcome.Unchanged
            val stored = when {
                match == null -> parent ?: if (target is Target.Known && target.isHidden && !choices.changesHidden) MergeOutcome.NeedsChoice else MergeOutcome.Stored
                // Hiding the title is what would protect it, so that it isn't protected yet doesn't matter.
                target.isHidden && !match.isHidden ->
                    if (choices.hidesShownTitles && (target is Target.New || choices.changesHidden)) MergeOutcome.Stored else MergeOutcome.NeedsChoice
                // The missing record is what would protect it. Nothing else of the title changes in the same import.
                lacksOrigin(match, target) -> if (choices.changesHidden) MergeOutcome.Stored else MergeOutcome.NeedsChoice
                parent != null -> parent
                target.isHidden -> if (choices.changesHidden) MergeOutcome.Stored else MergeOutcome.NeedsChoice
                else -> if (choices.filesExistingTitles) MergeOutcome.Stored else MergeOutcome.NeedsChoice
            }
            if (stored == MergeOutcome.Stored) effect(MergeEffect.FileTitle(match?.editionId, title, category, isFiled = match != null && target.live in match.categories))
            stored
        }
        count(ImportRecord.Assignment, outcome)
    }

    // Chapters

    private fun isBlocked(title: Int, chapter: Int) = exclusions.blockedChapters[title]?.contains(chapter) == true

    /** Why what the file says about reading a chapter has nowhere to go, or null. */
    private fun home(title: Int, chapter: Int, slots: Map<Int, Int>?): MergeOutcome? {
        val match = open(title)
        val parent = parents[title]
        return when {
            parent == MergeOutcome.SourceExcluded -> parent
            isBlocked(title, chapter) -> MergeOutcome.Unclear
            match == null || match.chapters[chapter] != null -> parent
            !takesTitles -> MergeOutcome.NeedsTitle
            else -> parent ?: MergeOutcome.Unclear.takeIf { slots?.contains(chapter) != true }
        }
    }

    private fun chapter(title: Int, position: Int, slots: Map<Int, Int>?, effect: (MergeEffect) -> Unit) {
        ensureActive()
        val chapter = snapshot.series[title].chapters[position]
        val match = open(title)
        val known = match?.chapters?.get(position)
        val home = home(title, position, slots)
        val omission = if (match != null && !takesTitles && home != MergeOutcome.Unclear) MergeOutcome.NotSelected else home
        when {
            omission != null -> count(ImportRecord.Chapter, omission)
            known != null -> {
                count(ImportRecord.Chapter, if (known.text == null) MergeOutcome.Unchanged else MergeOutcome.KeptLocal)
                if (known.text == null && known.olderDetails != null && title !in facts.privateTitles) detailDifferences++
            }
            else -> {
                count(ImportRecord.Chapter, MergeOutcome.Stored)
                effect(MergeEffect.StoreChapter(match?.editionId, title, position, checkNotNull(slots).getValue(position)))
            }
        }
        if (omission == null) {
            if (chapter.version.isWritten) count(ImportRecord.ChapterField, MergeOutcome.Unsupported)
            count(ImportRecord.ChapterField, MergeOutcome.Unstorable, listOf(chapter.name, chapter.translation.orEmpty()).count { '\u0000' in it })
        }
        val written = listOf(chapter.isRead, chapter.isBookmarked, chapter.lastPage).count { it.isWritten }
        when {
            chapter.hasReadingFacts -> count(ImportRecord.Reading, if (!takesReading) MergeOutcome.NotSelected else home ?: reading(title, position, known, effect))
            !takesReading -> if (omission == null) count(ImportRecord.ChapterField, MergeOutcome.NotSelected, written)
            home == null && written > 0 -> if (known != null) defaults(title, position, known, effect) else effect(MergeEffect.StoreReading(title, position))
        }
    }

    private fun reading(title: Int, position: Int, known: ChapterMatch?, effect: (MergeEffect) -> Unit): MergeOutcome {
        if (known == null) {
            effect(MergeEffect.StoreReading(title, position))
            return MergeOutcome.Stored
        }
        val chapter = snapshot.series[title].chapters[position]
        val stored = checkNotNull(known.reading)
        val claim = stored.claim(chapter)
        val takesClaim = isAccepted(MergeItem.Claim(title, position)) || claim == ClaimState.Missing && choices.fillsMissingReading
        val isBookmarkEqual = stored.isBookmarkEqual(chapter)
        val takesBookmark = isAccepted(MergeItem.Bookmark(title, position))
        if (takesClaim) effect(claimOf(chapter, known, stored))
        if (takesBookmark) effect(MergeEffect.SetBookmark(known.id, chapter.isBookmarked.value))
        val kept = (if (!takesClaim && claim in differingClaims) 1 else 0) + (if (!takesBookmark && isBookmarkEqual == false) 1 else 0)
        return when {
            (takesClaim || takesBookmark) && kept > 0 -> {
                count(ImportRecord.ChapterField, MergeOutcome.KeptLocal, kept)
                MergeOutcome.Partial
            }
            takesClaim || takesBookmark -> if (stored.isRecord) MergeOutcome.Changed else MergeOutcome.Stored
            kept > 0 -> MergeOutcome.KeptLocal
            else -> MergeOutcome.Unchanged
        }
    }

    /** Counts what a chapter without any reading says with a written false or a page before the second. */
    private fun defaults(title: Int, position: Int, known: ChapterMatch, effect: (MergeEffect) -> Unit) {
        val chapter = snapshot.series[title].chapters[position]
        val stored = checkNotNull(known.reading)
        val claims = (if (chapter.isRead.isWritten && chapter.isRead.value != stored.read) 1 else 0) +
            (if (chapter.lastPage.isWritten && chapter.rawLastPage != stored.lastPage) 1 else 0)
        val takesClaim = claims > 0 && isAccepted(MergeItem.Claim(title, position))
        count(ImportRecord.ChapterField, if (takesClaim) MergeOutcome.Changed else MergeOutcome.KeptLocal, claims)
        if (takesClaim) effect(claimOf(chapter, known, stored))
        if (stored.isBookmarkEqual(chapter) == false) {
            val takesBookmark = isAccepted(MergeItem.Bookmark(title, position))
            count(ImportRecord.ChapterField, if (takesBookmark) MergeOutcome.Changed else MergeOutcome.KeptLocal)
            if (takesBookmark) effect(MergeEffect.SetBookmark(known.id, chapter.isBookmarked.value))
        }
    }

    private fun claimOf(chapter: ImportedChapter, known: ChapterMatch, stored: StoredReading) = MergeEffect.SetClaim(
        known.id,
        read = if (chapter.isRead.isWritten) chapter.isRead.value else stored.read,
        lastPage = if (chapter.lastPage.isWritten) chapter.rawLastPage else stored.lastPage,
        generation = stored.generation,
    )

    private fun history(title: Int, position: Int, slots: Map<Int, Int>?, effect: (MergeEffect) -> Unit) {
        val outcome = run {
            val parent = parents[title]
            if (!takesHistory) return@run MergeOutcome.NotSelected
            if (parent == MergeOutcome.SourceExcluded) return@run parent
            if (exclusions.blockedHistory[title]?.contains(position) == true) return@run MergeOutcome.Unclear
            if (parent != null && open(title) == null) return@run parent
            val match = open(title)
            val chapter = match?.historyChapters?.get(position)
            if (chapter != null) home(title, chapter, slots)?.let { return@run it } else if (parent != null) return@run parent
            contents.historyProblem(title, position)?.let { return@run it.merged }
            val known = chapter?.let { match.chapters[it] }
            val stored = known?.history?.facts
            when {
                stored == null -> MergeOutcome.Stored
                !differs(snapshot.series[title].history[position], stored) -> return@run MergeOutcome.Unchanged
                isAccepted(MergeItem.History(title, chapter)) -> MergeOutcome.Changed
                else -> return@run MergeOutcome.KeptLocal
            }.also { effect(MergeEffect.StoreHistory(known?.id, title, position)) }
        }
        count(ImportRecord.History, outcome)
    }

    // Searches and sources

    private fun search(position: Int, effect: (MergeEffect) -> Unit) {
        ensureActive()
        val omission = contents.searches[position].omission
        val outcome = when {
            PreviewGroup.SavedSearches !in groups -> MergeOutcome.NotSelected
            snapshot.savedSearches[position].source.value.exactText in facts.incoming.scope.excludedSources -> MergeOutcome.SourceExcluded
            omission != null -> omission.merged
            position in facts.storedSearches -> MergeOutcome.Unchanged
            else -> MergeOutcome.Stored
        }
        count(ImportRecord.SavedSearch, outcome)
        if (outcome == MergeOutcome.Stored) effect(MergeEffect.StoreSearch(position))
    }

    private fun sources(effects: MutableList<MergeEffect>) {
        val needed = LinkedHashSet<String>()
        for (effect in effects) {
            if (effect is MergeEffect.StoreTitle) needed.add(snapshot.series[effect.title].key.source.exactText)
            if (effect is MergeEffect.StoreSearch) needed.add((contents.searches[effect.search] as SearchDecision.Accepted).facts.sourceKey)
        }
        val shown = snapshot.series.indices.filter { takesTitles && parents[it] == null && it !in facts.privateTitles }.mapTo(LinkedHashSet()) { snapshot.series[it].key.source.exactText }
        val labels = contents.sourceLabels(needed + shown, ensureActive)
        for (source in needed) if (facts.sources[source] == null) effects.add(MergeEffect.StoreSource(source, labels[source], isShown = source in shown && source in labels))
        for (source in shown) {
            val stored = facts.sources[source] ?: continue
            val label = labels[source] ?: continue
            if (stored.label == null || stored.label == label && stored.shownAs == null) effects.add(MergeEffect.LabelSource(source, label))
        }
    }

    private companion object {
        val offeredClaims = setOf(ClaimState.Missing, ClaimState.Replaceable)
        val differingClaims = offeredClaims + ClaimState.Protected
    }
}

private val ImportedHistory.duration: Long? get() = durationMilliseconds.value.takeIf { durationMilliseconds.isWritten }

private fun differs(record: ImportedHistory, stored: ImportedHistoryFacts?) = stored != null &&
    (record.lastReadAt.epochMilliseconds != stored.readAtMilliseconds || record.duration != stored.durationMilliseconds)
