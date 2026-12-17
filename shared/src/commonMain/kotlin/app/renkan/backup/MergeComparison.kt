package app.renkan.backup

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryRecord
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.MergeBudget
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.MergeTooLargeException
import app.renkan.library.storage.StoredBaseline
import app.renkan.library.storage.StoredChapter
import app.renkan.library.storage.StoredLibrary
import app.renkan.library.storage.StoredMatch
import app.renkan.library.storage.StoredSearch
import app.renkan.library.storage.StoredSource
import app.renkan.library.storage.StoredTitle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed interface MergeDestination {
    data class Existing(val collection: ImportCollectionId) : MergeDestination

    /** A collection of its own, which matches nothing. */
    data object Separate : MergeDestination
}

/**
 * What the person said about where the file belongs. No file tells, so nothing here has a guess for a default.
 * [excludedSources] are exact source IDs.
 */
internal data class MergeScope(
    val destination: MergeDestination?,
    val isSameProfile: Boolean,
    /** Source 0 stands for files on the other device, which only that device's own collection can match. */
    val isSameDevice: Boolean,
    val excludedSources: Set<String>,
)

internal sealed interface MergeComparison {
    enum class Pending : MergeComparison { Destination, SameProfile, SameDevice }

    enum class Refused : MergeComparison { NoSuchCollection, OtherFormat, TooLarge }

    class Ready(val facts: MergeFacts) : MergeComparison
}

/**
 * Compares the file with one destination in one transaction and writes nothing. The result covers every group, so
 * a changed choice needs no second read.
 */
internal suspend fun compareDestination(contents: BackupContents, scope: MergeScope, database: LibraryDatabase, limits: MergeLimits): MergeComparison {
    val context = currentCoroutineContext()
    val incoming = IncomingRecords(contents, scope.copy(excludedSources = scope.excludedSources.toSet())) { context.ensureActive() }
    incoming.pending()?.let { return it }
    val read = try {
        database.readMerge(limits) { library, budget -> incoming.read(library, budget) }
    } catch (_: MergeTooLargeException) {
        return MergeComparison.Refused.TooLarge
    }
    return when (read) {
        is IncomingRecords.Outcome.Refused -> read.reason
        is IncomingRecords.Read -> MergeComparison.Ready(MergeFacts(incoming, read) { context.ensureActive() })
    }
}

/** The source that Android apps give to files on the device. */
internal const val LOCAL_FILES = "0"

/** The file's side, indexed before the transaction starts. It keeps no callback, so any later read can use it. */
internal class IncomingRecords(val contents: BackupContents, val scope: MergeScope, ensureActive: () -> Unit) {
    private val series = contents.snapshot.series
    private val orders = KeyIndex(contents.snapshot.categories, naturalOrder<Long>(), ensureActive) { it.order.value }
    private val index = if (series.any { it.mergedSeries.isNotEmpty() }) KeyIndex(series, seriesKeyOrder, ensureActive) { it.key } else null

    val excluded: Set<Int> = series.indices.filterTo(HashSet()) { series[it].key.source.exactText in scope.excludedSources }

    /** Titles that can't be applied whatever the library has. */
    val unclear: Set<Int> = contents.exclusions.blockedSeries.keys + contents.exclusions.unprotectedSeries + merging(excluded, ensureActive)

    private val searches = contents.searches.mapIndexedNotNull { position, search ->
        if (search is SearchDecision.Accepted && search.facts.sourceKey !in scope.excludedSources) position to search.facts else null
    }

    /** [positions] excluded, whatever merges one of them, directly or through others. */
    fun merging(positions: Set<Int>, ensureActive: () -> Unit): Set<Int> = if (index == null || positions.isEmpty()) emptySet() else entriesMerging(positions, series, index, ensureActive)

    fun pending(): MergeComparison.Pending? = when {
        scope.destination == null -> MergeComparison.Pending.Destination
        scope.destination == MergeDestination.Separate -> null
        !scope.isSameProfile -> MergeComparison.Pending.SameProfile
        !scope.isSameDevice && hasDeviceFiles() -> MergeComparison.Pending.SameDevice
        else -> null
    }

    /** The category that titles mean by [order]. Those that share one are blocked alike, so the first stands for them. */
    fun categoryOf(order: Long): Int? = orders.positionsOf(order).firstOrNull()

    fun categoriesOf(title: Int): List<Int> = series[title].categoryOrders.mapNotNull(::categoryOf)

    /**
     * Titles of which nothing but their number may be shown, and which must not come in without something that hides
     * them. An incoming category that the file doesn't hide may stand for a hidden one here of the same name, as when
     * an app without hidden categories wrote the file, so it makes its titles private too.
     */
    fun privateTitles(categories: List<CategoryMatch?>, isHiddenHere: (Int) -> Boolean, ensureActive: () -> Unit): Set<Int> = buildSet {
        addAll(contents.exclusions.withheldSeries)
        series.indices.filterTo(this) { title -> isHiddenHere(title) || categoriesOf(title).any { categories[it]?.hasHidden == true } }
        addAll(merging(toSet(), ensureActive))
    }

    private fun hasDeviceFiles(): Boolean {
        if (LOCAL_FILES in scope.excludedSources) return false
        return series.any { it.key.source.exactText == LOCAL_FILES } || searches.any { it.second.sourceKey == LOCAL_FILES }
    }

    /** Runs inside the transaction, so it only reads [library] and compares. */
    fun read(library: StoredLibrary, budget: MergeBudget): Outcome {
        val collection = (scope.destination as? MergeDestination.Existing)?.collection
        if (collection != null) {
            val isAndroid = library.hasFormat(collection, ImportFormat.Android) ?: return Outcome.Refused(MergeComparison.Refused.NoSuchCollection)
            if (!isAndroid) return Outcome.Refused(MergeComparison.Refused.OtherFormat)
        }
        budget.keepPlaces(series.size)
        budget.keepEntries(contents.snapshot.categories.size)
        val live = library.categories().onEach { budget.keep(it.id.value, it.name) }
        val baselines = collection?.let(library::baselines).orEmpty().onEach { budget.keep(it.id, it.live?.value, it.name) }
        val categories = StoredCategories(live, baselines, budget.ensureActive)
        val matches = contents.snapshot.categories.indices.map { position ->
            budget.ensureActive()
            if (position in contents.exclusions.blockedCategories) null else categories.match(contents.snapshot.categories[position].name)
        }
        val private = if (collection == null) privateTitles(matches, { false }, budget.ensureActive) else emptySet()
        val sources = HashMap<String, StoredSource?>()
        var overlaps = false
        val titles = series.mapIndexed { position, one ->
            budget.ensureActive()
            if (position in excluded || position in unclear) return@mapIndexed null
            val source = one.key.source.exactText
            if (collection == null) {
                // It asks for every title, also withheld ones and after a match, since a refusal would tell of them.
                if (library.isShownAnywhere(source, one.key.key) && position !in private) overlaps = true
                return@mapIndexed null
            }
            if (source !in sources) sources[source] = library.source(collection, source)
            when (val found = library.title(collection, source, one.key.key)) {
                null -> null
                is StoredMatch.Open -> {
                    val filed = categoriesOf(position).flatMapTo(HashSet()) { at -> listOfNotNull(matches[at]?.live?.id, matches[at]?.mapped?.id) }
                    compareTitle(one, contents.exclusions.blockedChapters[position].orEmpty(), contents.exclusions.blockedHistory[position].orEmpty(), found, categories, filed, budget)
                }
                else -> TitleMatch.Closed(found, library.isHidden(found.editionId)).also { budget.keep(found.editionId.value) }
            }
        }
        val stored = HashSet<Int>()
        if (collection != null && searches.isNotEmpty()) {
            for ((_, search) in searches) if (search.sourceKey !in sources) sources[search.sourceKey] = library.source(collection, search.sourceKey)
            val known = KeyIndex(library.searches(collection), storedSearchOrder, budget.ensureActive) { it }
            for ((position, search) in searches) if (known.positionsOf(search.stored).isNotEmpty()) {
                budget.keepEntries(1)
                stored.add(position)
            }
        }
        for (source in sources.values) budget.keep(source?.label, source?.shownAs)
        // Only a name that may show at all can depend on a title that shows.
        val shown = HashSet<String>()
        if (collection != null) for ((key, source) in sources) if (source?.shownAs != null && library.hasShownTitle(collection, key)) {
            budget.keepEntries(1)
            shown.add(key)
        }
        return Read(titles, categories, matches, sources, shown, stored, overlaps)
    }

    sealed interface Outcome {
        class Refused(val reason: MergeComparison.Refused) : Outcome
    }

    class Read(
        val titles: List<TitleMatch?>,
        val stored: StoredCategories,
        val categories: List<CategoryMatch?>,
        val sources: Map<String, StoredSource?>,
        /** Sources with a title here that may be shown, when their stored name depends on it. */
        val shownSources: Set<String>,
        val searches: Set<Int>,
        val overlaps: Boolean,
    ) : Outcome
}

private val ValidatedSearch.stored get() = StoredSearch(sourceKey, sourceWritten, name, query, filters)

/** The order of [searchTupleOrder], which SQLite's own order of text doesn't match. */
private val storedSearchOrder = compareBy<StoredSearch> { it.sourceKey }.thenBy { it.sourceWritten }
    .thenBy { it.name }.thenBy { it.query }.thenBy { it.filters }

/**
 * What the library and the collection have under the name of one incoming category. It has no list, since a file and a
 * collection can each have thousands of spellings of one name.
 */
internal data class CategoryMatch(
    /** The only baseline with exactly the same name. A deleted one counts too. */
    val exact: StoredBaseline?,
    /** Whether several baselines have exactly that name. */
    val isAmbiguous: Boolean,
    /** Whether there is another name that can't be told from it, of a baseline or of a second live category. */
    val hasSimilar: Boolean,
    /** Whether anything here of that name is hidden, or what [exact] became. */
    val hasHidden: Boolean,
    val live: CategoryRecord?,
    /** What [exact] became. */
    val mapped: CategoryRecord?,
) {
    val isNew: Boolean get() = exact == null && !isAmbiguous && !hasSimilar && live == null

    /** Whether the baseline is hidden and so is what it became, under the same name. */
    val isIntact: Boolean get() = exact != null && exact.hidden && mapped?.hidden == true && mapped.name == exact.name.trim()

    override fun toString() = "CategoryMatch"
}

internal class StoredCategories(private val live: List<CategoryRecord>, private val baselines: List<StoredBaseline>, ensureActive: () -> Unit) {
    private val liveNames = KeyIndex(live, storedNameOrder, ensureActive) { it.name }
    private val names = KeyIndex(baselines, storedNameOrder, ensureActive) { it.name }
    private val exactNames = KeyIndex(baselines, naturalOrder<String>(), ensureActive) { it.name }
    private val hiddenNames = KeyIndex(baselines.filter { it.hidden }.map { it.name } + live.filter { it.hidden }.map { it.name }, storedNameOrder, ensureActive) { it }
    private val records = live.associateBy { it.id }
    private val targets = baselines.associate { it.id to it.live }

    /** What each hidden category became that still hides what was imported with it, by the baseline's ID. */
    private val intact = baselines.filter { it.hidden && match(it.name).isIntact }.associate { it.id to it.live }

    fun match(name: String): CategoryMatch {
        val exact = exactNames.positionsOf(name)
        val only = exact.singleOrNull()?.let { baselines[it] }
        // SQLite trims only spaces, so it can hold two names that are one here.
        val same = liveNames.positionsOf(name)
        val mapped = only?.live?.let(records::get)
        return CategoryMatch(
            only, exact.size > 1, hasSimilar = names.positionsOf(name).size > exact.size || same.size > 1,
            hasHidden = mapped?.hidden == true || hiddenNames.positionsOf(name).isNotEmpty(), same.singleOrNull()?.let { live[it] }, mapped,
        )
    }

    fun isTaken(name: String): Boolean = liveNames.positionsOf(name).isNotEmpty() || names.positionsOf(name).isNotEmpty()

    fun isHidden(title: StoredTitle): Boolean = title.categories.any { records[it]?.hidden == true }

    /** Whether the hidden category it was imported with still hides it. */
    fun protects(title: StoredTitle): Boolean = title.baselines.any { id -> intact[id]?.let(title.categories::contains) == true }

    /** Categories that an import filed [title] under and the person took it out of. */
    fun undone(title: StoredTitle): Set<CategoryId> = title.baselines.mapNotNullTo(HashSet(), targets::get) - title.categories

    fun hidden(ids: Set<CategoryId>): Set<CategoryId> = ids.filterTo(HashSet()) { records[it]?.hidden == true }
}

internal enum class TitleValue { Title, Artist, Author, Description, Genres, Status, Notes }

/** A value that the file states and the library has otherwise. [stored] is exact, so that a later change of it shows. */
internal data class DifferentValue(val value: TitleValue, val stored: Any?) {
    override fun toString() = "DifferentValue($value)"
}

internal sealed interface TitleMatch {
    val isHidden: Boolean

    /** Nothing under it may change. */
    data class Closed(val stored: StoredMatch, override val isHidden: Boolean) : TitleMatch

    data class Open(
        val editionId: EditionId,
        val added: Boolean,
        val shownTitle: String,
        override val isHidden: Boolean,
        val isProtected: Boolean,
        val baselines: Set<String>,
        /** Those that hide it, and those that its categories in the file became or are called like. */
        val categories: Set<CategoryId>,
        /** Those of its categories in the file that an earlier import filed it under and the person took it out of. */
        val undone: Set<CategoryId>,
        val differences: List<DifferentValue>,
        /** What is stored when a time, a flag or another detail that nobody sees differs, and otherwise null. */
        val olderDetails: StoredTitleDetails?,
        /** By position in the file, null for a chapter the library lacks. */
        val chapters: List<ChapterMatch?>,
        /** The chapter of each last-read record, or null when the file lacks it. */
        val historyChapters: List<Int?>,
        /** Null when nothing shows where the new chapters belong. */
        val placement: Placement?,
    ) : TitleMatch {
        override fun toString() = "Open"
    }
}

internal data class ChapterMatch(
    val id: ChapterId,
    val position: Int,
    val shownNumber: String?,
    val shownTranslation: String?,
    /** Whether number and translation tell it from every other chapter of the title. */
    val isDistinct: Boolean,
    /** What is stored when that differs, and otherwise null. */
    val text: StoredText?,
    /** Its stored times when one differs, and otherwise null. */
    val olderDetails: StoredChapterTimes?,
    /** Null when the file says nothing about reading it. */
    val reading: StoredReading?,
    /** Null when the file has no usable last-read record of it. */
    val history: StoredHistory?,
) {
    override fun toString() = "ChapterMatch"
}

/** Exact stored values. One that the file leaves out is always null here, since it has nothing to do with the comparison. */
internal data class StoredText(val name: String?, val translation: String?, val numberBits: Int?) {
    override fun toString() = "StoredText"
}

/** Exact stored values, as in [StoredText]. */
internal data class StoredChapterTimes(val fetchedAt: Long?, val uploadedAt: Long?, val changedAt: Long?) {
    override fun toString() = "StoredChapterTimes"
}

/** Exact stored values, as in [StoredText]. */
internal data class StoredTitleDetails(
    val addedAt: Long?,
    val membershipChangedAt: Long?,
    val changedAt: Long?,
    val legacyViewer: Int?,
    val viewerFlags: Int?,
    val chapterFlags: Int?,
    val updateStrategy: Int?,
    val hasDetails: Boolean?,
    val excludedTranslators: List<String>?,
) {
    override fun toString() = "StoredTitleDetails"
}

/** [record] is the position of the file's last-read record. */
internal data class StoredHistory(val record: Int, val facts: ImportedHistoryFacts?)

internal data class StoredReading(
    val read: Boolean?,
    val lastPage: Long?,
    val bookmarked: Boolean?,
    val isBookmarked: Boolean,
    val generation: Long,
    val currentGeneration: Long?,
    val hasImportedHistory: Boolean,
    val hasLocalHistory: Boolean,
    val hasCompletion: Boolean,
) {
    private val isCurrent get() = generation == (currentGeneration ?: 0L)
    private val hasClaim get() = read == true || lastPage != null && lastPage > 0

    /** Whether nothing here says that the chapter was read, opened or started over. */
    private val isUntouched get() = isCurrent && currentGeneration == null && !hasLocalHistory && !hasCompletion

    /** Whether the library already counts this as a reading record. */
    val isRecord: Boolean get() = hasClaim || bookmarked == true

    fun claim(chapter: ImportedChapter): ClaimState {
        if (!chapter.isRead.isWritten && !chapter.lastPage.isWritten) return ClaimState.Absent
        val claims = chapter.isRead.value || chapter.rawLastPage > 0
        if ((!chapter.isRead.isWritten || chapter.isRead.value == read) && (!chapter.lastPage.isWritten || chapter.rawLastPage == lastPage)) {
            // Saying it again must not bring back what was started over.
            return if (claims && !isCurrent) ClaimState.Protected else ClaimState.Equal
        }
        return when {
            !isCurrent -> ClaimState.Protected
            hasClaim -> ClaimState.Replaceable
            !isUntouched -> ClaimState.Protected
            read == null && lastPage == null && claims && !hasImportedHistory -> ClaimState.Missing
            else -> ClaimState.Replaceable
        }
    }

    /** Null when the file says nothing about the bookmark. */
    fun isBookmarkEqual(chapter: ImportedChapter): Boolean? =
        if (!chapter.isBookmarked.isWritten) null else chapter.isBookmarked.value == isBookmarked && chapter.isBookmarked.value == bookmarked
}

internal enum class ClaimState {
    /** The file says nothing. */
    Absent,
    Equal,

    /** Nothing was ever said about reading the chapter, so all such chapters can be filled together. */
    Missing,

    /** Only for this one chapter, and only when a person asks for it. */
    Replaceable,

    /** The library's own state stands. */
    Protected,
}

/** Where new chapters go. [added] has their final positions by position in the file, and [existing] the stored chapters in order. */
internal data class Placement(val added: Map<Int, Int>, val shifts: List<Shift>, val existing: List<ChapterId>) {
    data class Shift(val chapter: ChapterId, val from: Int, val to: Int)
}

/**
 * Puts each run of new chapters right before the next chapter both lists have, or after the last one. [incoming] has the
 * index in the stored list of each chapter in the file's order, or null for a new one. Returns the slot of each new
 * chapter by its index in [incoming] and the slots of the stored ones. Null when the lists disagree or share nothing.
 */
internal fun placeChapters(stored: Int, incoming: List<Int?>): Pair<Map<Int, Int>, List<Int>>? {
    val anchors = incoming.filterNotNull()
    if (anchors.zipWithNext().any { (one, next) -> one >= next }) return null
    if (incoming.all { it != null }) return emptyMap<Int, Int>() to (0 until stored).toList()
    if (stored > 0 && anchors.isEmpty()) return null
    val before = HashMap<Int, List<Int>>()
    var run = ArrayList<Int>()
    incoming.forEachIndexed { index, anchor ->
        if (anchor == null) {
            run.add(index)
        } else if (run.isNotEmpty()) {
            before[anchor] = run
            run = ArrayList()
        }
    }
    if (run.isNotEmpty()) before[(anchors.lastOrNull() ?: -1) + 1] = run
    val added = HashMap<Int, Int>()
    val kept = ArrayList<Int>(stored)
    var slot = 0
    for (index in 0..stored) {
        before[index]?.forEach { added[it] = slot++ }
        if (index < stored) kept.add(slot++)
    }
    return added to kept
}

/** The chapters of the file in reading order: the highest source order first, as a fresh import stores them. */
internal fun ImportedSeries.readingOrder(blocked: Set<Int>): List<Int> = chapters.indices.filter { it !in blocked }.sortedByDescending { chapters[it].rawOrder }

private fun compareTitle(
    series: ImportedSeries,
    blocked: Set<Int>,
    blockedHistory: Set<Int>,
    found: StoredMatch.Open,
    categories: StoredCategories,
    filed: Set<CategoryId>,
    budget: MergeBudget,
): TitleMatch.Open {
    val title = found.title
    val active = budget.ensureActive
    val differences = differences(series, title.facts)
    for (difference in differences) {
        val stored = difference.stored
        if (stored is List<*>) stored.forEach { budget.keep(it as String) } else budget.keep(stored as? String)
    }
    val olderDetails = olderDetails(series, title.facts)
    if (olderDetails != null) {
        budget.keepEntries(3)
        olderDetails.excludedTranslators?.forEach { budget.keep(it) }
    }
    val ids = title.baselines + title.categories.map { it.value }
    budget.keep(found.editionId.value, title.shownTitle, *ids.toTypedArray())

    val stored = KeyIndex(title.chapters, naturalOrder<String>(), active) { it.facts.key }
    val indices = series.chapters.map { stored.positionsOf(it.key).singleOrNull() }
    val order = series.readingOrder(blocked)
    val placed = placeChapters(title.chapters.size, order.map { indices[it] })?.let { (added, kept) ->
        val shifts = if (added.isEmpty()) emptyList() else title.chapters.mapIndexedNotNull { index, chapter ->
            if (chapter.position == kept[index]) null else Placement.Shift(chapter.id, chapter.position, kept[index]).also { budget.keep(it.chapter.value) }
        }
        budget.keepEntries(added.size)
        val existing = if (added.isEmpty()) emptyList() else title.chapters.map { chapter -> chapter.id.also { budget.keep(it.value) } }
        Placement(added.entries.associate { order[it.key] to it.value }, shifts, existing)
    }
    val labels = KeyIndex(title.chapters, chapterLabelOrder, active) { it }
    val historyChapters = if (series.history.isEmpty()) emptyList() else {
        val keys = KeyIndex(series.chapters, naturalOrder<String>(), active) { it.key }
        budget.keepPlaces(series.history.size)
        series.history.map { keys.positionsOf(it.chapterKey).firstOrNull() }
    }
    val read = HashMap<Int, Int>()
    historyChapters.forEachIndexed { at, chapter ->
        if (chapter != null && at !in blockedHistory && series.history[at].lastReadAt.epochMilliseconds != null) read[chapter] = at
    }
    budget.keepPlaces(series.chapters.size)
    val chapters = series.chapters.mapIndexed { position, chapter ->
        active()
        val known = indices[position]?.let { title.chapters[it] }
        if (known == null || position in blocked) return@mapIndexed null
        val isDistinct = (known.shownNumber != null || known.shownTranslation != null) && labels.positionsOf(known).size == 1
        compareChapter(chapter, known, isDistinct, read[position]).also {
            budget.keep(it.id.value, it.shownNumber, it.shownTranslation, it.text?.name, it.text?.translation)
            if (it.olderDetails != null) budget.keepEntries(1)
        }
    }
    return TitleMatch.Open(
        editionId = found.editionId,
        added = title.added,
        shownTitle = title.shownTitle,
        isHidden = categories.isHidden(title),
        isProtected = categories.protects(title),
        baselines = title.baselines,
        categories = categories.hidden(title.categories) + title.categories.filter { it in filed },
        undone = categories.undone(title).filterTo(HashSet()) { it in filed },
        differences = differences,
        olderDetails = olderDetails,
        chapters = chapters,
        historyChapters = historyChapters,
        placement = placed,
    )
}

private val chapterLabelOrder: Comparator<StoredChapter> = compareBy<StoredChapter> { it.shownNumber?.shortened() }.thenBy { it.shownTranslation?.shortened() }

private fun compareChapter(chapter: ImportedChapter, stored: StoredChapter, isDistinct: Boolean, history: Int?): ChapterMatch {
    val facts = stored.facts
    val number = facts.number?.toRawBits()
    val isEqual = isSame(chapter.name, facts.name) && isSame(chapter.translation, facts.translation) &&
        (!chapter.number.isWritten || chapter.rawNumber.toRawBits() == number)
    val saysReading = chapter.isRead.isWritten || chapter.isBookmarked.isWritten || chapter.lastPage.isWritten
    return ChapterMatch(
        id = stored.id,
        position = stored.position,
        shownNumber = stored.shownNumber,
        shownTranslation = stored.shownTranslation,
        isDistinct = isDistinct,
        text = if (isEqual) null else StoredText(
            facts.name.takeIf { isWhole(chapter.name) }, facts.translation.takeIf { chapter.translation?.let(::isWhole) == true }, number.takeIf { chapter.number.isWritten },
        ),
        olderDetails = if (
            chapter.fetchedAt.isWritten && chapter.rawFetchedAt != facts.fetchedAtMilliseconds ||
            chapter.uploadedAt.isWritten && chapter.rawUploadedAt != facts.uploadedAtMilliseconds ||
            chapter.changedAt.isWritten && chapter.rawChangedAt != facts.changedAtSeconds
        ) {
            StoredChapterTimes(
                facts.fetchedAtMilliseconds.takeIf { chapter.fetchedAt.isWritten }, facts.uploadedAtMilliseconds.takeIf { chapter.uploadedAt.isWritten },
                facts.changedAtSeconds.takeIf { chapter.changedAt.isWritten },
            )
        } else null,
        reading = if (!saysReading) null else StoredReading(
            read = facts.reading?.isRead, lastPage = facts.reading?.lastPage, bookmarked = facts.reading?.isBookmarked, isBookmarked = stored.isBookmarked,
            generation = stored.generation, currentGeneration = stored.currentGeneration, hasImportedHistory = facts.history != null,
            hasLocalHistory = stored.hasLocalHistory, hasCompletion = stored.hasCompletion,
        ),
        history = history?.let { StoredHistory(it, facts.history) },
    )
}

private fun isWhole(text: String) = '\u0000' !in text

/** A value the file left out, or that can't be kept whole, never differs. No text is the same as empty text. */
private fun isSame(incoming: String?, stored: String?) = incoming == null || !isWhole(incoming) || incoming == stored.orEmpty()

private fun differences(series: ImportedSeries, stored: ImportedTitleFacts): List<DifferentValue> = buildList {
    fun text(value: TitleValue, incoming: String?, known: String?) {
        if (!isSame(incoming, known)) add(DifferentValue(value, known))
    }
    text(TitleValue.Title, series.title.value.takeIf { series.title.isWritten }, stored.title)
    text(TitleValue.Artist, series.artist, stored.artist)
    text(TitleValue.Author, series.author, stored.author)
    text(TitleValue.Description, series.description, stored.description)
    if (series.genres.isNotEmpty() && series.genres.filter(::isWhole) != stored.genres) add(DifferentValue(TitleValue.Genres, stored.genres))
    if (series.status.isWritten && series.status.value != (stored.status ?: 0)) add(DifferentValue(TitleValue.Status, stored.status))
    text(TitleValue.Notes, series.notes.value.takeIf { series.notes.isWritten }, stored.notes)
}

private fun olderDetails(series: ImportedSeries, stored: ImportedTitleFacts): StoredTitleDetails? {
    val translators = series.excludedTranslators.filter(::isWhole).takeIf { series.excludedTranslators.isNotEmpty() }
    val incoming = StoredTitleDetails(
        series.addedAt.value.raw.takeIf { series.addedAt.isWritten }, series.membershipChangedAt?.raw, series.changedAt.value.raw.takeIf { series.changedAt.isWritten },
        series.legacyViewer.stated, series.viewerFlags, series.chapterFlags.stated, series.updateStrategy.stated, series.hasDetails.stated, translators,
    )
    val known = StoredTitleDetails(
        stored.addedAtMilliseconds.takeIf { incoming.addedAt != null }, stored.membershipChangedAtSeconds.takeIf { incoming.membershipChangedAt != null },
        stored.changedAtSeconds.takeIf { incoming.changedAt != null }, stored.legacyViewer.takeIf { incoming.legacyViewer != null },
        stored.viewerFlags.takeIf { incoming.viewerFlags != null }, stored.chapterFlags.takeIf { incoming.chapterFlags != null },
        stored.updateStrategy.takeIf { incoming.updateStrategy != null }, stored.hasDetails.takeIf { incoming.hasDetails != null },
        stored.excludedTranslators.takeIf { translators != null },
    )
    return known.takeIf { it != incoming }
}

private val <T> Stated<T>.stated: T? get() = value.takeIf { isWritten }

/**
 * The file and the destination compared, whatever is chosen later. It holds private text, so only [MergePreview]
 * may leave this package for a screen, a log or a message.
 */
internal class MergeFacts(val incoming: IncomingRecords, private val read: IncomingRecords.Read, ensureActive: () -> Unit) {
    val contents get() = incoming.contents
    val isSeparate: Boolean = incoming.scope.destination == MergeDestination.Separate
    val titles: List<TitleMatch?> get() = read.titles
    val categories: List<CategoryMatch?> get() = read.categories
    val storedCategories: StoredCategories get() = read.stored
    val sources: Map<String, StoredSource?> get() = read.sources

    /** Positions of searches the collection has. */
    val storedSearches: Set<Int> get() = read.searches

    /** Whether another collection shows a title that this separate one would repeat. */
    val overlaps: Boolean get() = read.overlaps

    val privateTitles: Set<Int> = incoming.privateTitles(categories, { titles[it]?.isHidden == true }, ensureActive)

    /** Matched titles that one line on screen tells from every other matched one. */
    val distinctTitles: Set<Int> = run {
        val shown = titles.indices.filter { it !in privateTitles && titles[it] is TitleMatch.Open }
        val order = compareBy<Pair<String, String>> { it.first }.thenBy { it.second }
        fun line(title: Int) = (titles[title] as TitleMatch.Open).shownTitle.shortened() to (sourceName(title) ?: DEVICE_FILES)
        val index = KeyIndex(shown, order, ensureActive, ::line)
        shown.filterTo(HashSet()) { index.positionsOf(line(it)).size == 1 }
    }

    /**
     * The source of a title that may be shown as a row names it, or null for the other device's own files. Only for a title
     * the library lacks can it depend on another title, since a matched one that shows is what its own stored name needs.
     */
    fun sourceName(title: Int): String? {
        val source = contents.snapshot.series[title].key.source
        val stored = sources[source.exactText]?.let { LabelEvidence(it.label, it.shownAs) }
        return when (val shown = sourceLabel(source.exactText, contents.nameOf(source), stored, source.exactText in read.shownSources, title !in privateTitles).shown) {
            is ShownSource.Stored -> shown.label.shortened()
            is ShownSource.FromFile -> shown.label.shortened()
            is ShownSource.Id -> shown.id.shortened()
            ShownSource.DeviceFiles, null -> null
        }
    }

    override fun toString() = "MergeFacts"
}
