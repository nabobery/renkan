package app.renkan.backup

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryRecord
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedChapterFacts
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.ImportedReadingFacts
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.MergeBudget
import app.renkan.library.storage.MergeLimits
import app.renkan.library.storage.StoredBaseline
import app.renkan.library.storage.StoredChapter
import app.renkan.library.storage.StoredLibrary
import app.renkan.library.storage.StoredMatch
import app.renkan.library.storage.StoredSearch
import app.renkan.library.storage.StoredSource
import app.renkan.library.storage.StoredTitle

internal val amplyLimited = MergeLimits(1_000_000, 10_000_000, 100_000_000, 10_000_000, 100_000_000)

/** Stored values written out by hand, so that the rules are checked without a database. */
internal class FakeLibrary(
    val titles: Map<Pair<String, String>, StoredMatch> = emptyMap(),
    val live: List<CategoryRecord> = emptyList(),
    val baselines: List<StoredBaseline> = emptyList(),
    val labels: Map<String, String?> = titles.keys.associate { it.first to null },
    val permitted: Set<String> = labels.keys,
    val searches: List<StoredSearch> = emptyList(),
    val format: String? = "android",
    val shown: Set<Pair<String, String>> = emptySet(),
    val hiddenEditions: Set<EditionId> = emptySet(),
) : StoredLibrary {
    override fun hasFormat(collection: ImportCollectionId, format: ImportFormat) = this.format?.let { it == format.code }
    override fun categories() = live
    override fun baselines(collection: ImportCollectionId) = baselines
    override fun title(collection: ImportCollectionId, sourceKey: String, seriesKey: String) = titles[sourceKey to seriesKey]
    override fun isHidden(edition: EditionId) = edition in hiddenEditions
    override fun source(collection: ImportCollectionId, sourceKey: String) = if (sourceKey in labels) StoredSource(labels[sourceKey], labels[sourceKey].takeIf { sourceKey in permitted }) else null
    override fun hasShownTitle(collection: ImportCollectionId, sourceKey: String) =
        titles.any { (key, match) -> key.first == sourceKey && match is StoredMatch.Open && match.title.categories.none { id -> live.any { it.id == id && it.hidden } } }
    override fun searches(collection: ImportCollectionId) = searches
    override fun isShownAnywhere(sourceKey: String, seriesKey: String) = sourceKey to seriesKey in shown
}

internal fun live(id: String, name: String, hidden: Boolean = false) = CategoryRecord(CategoryId(id), name, hidden)

internal fun baseline(id: String, live: String?, name: String, hidden: Boolean = false) = StoredBaseline(id, live?.let(::CategoryId), name, hidden)

internal fun storedChapter(
    key: String,
    position: Int,
    read: Boolean? = null,
    page: Long? = null,
    bookmarked: Boolean? = null,
    isBookmarked: Boolean = bookmarked == true,
    history: ImportedHistoryFacts? = null,
    generation: Long = 0,
    current: Long? = null,
    localHistory: Boolean = false,
    completed: Boolean = false,
    name: String? = key,
    number: Float? = null,
    shownNumber: String? = "${position + 1}",
    changedAt: Long? = null,
    translation: String? = null,
    fetchedAt: Long? = null,
    uploadedAt: Long? = null,
) = StoredChapter(
    ChapterId("id-$key"), position,
    ImportedChapterFacts(
        key, name = name, translation = translation, number = number, fetchedAtMilliseconds = fetchedAt, uploadedAtMilliseconds = uploadedAt,
        changedAtSeconds = changedAt, reading = ImportedReadingFacts(read, bookmarked, page), history = history,
    ),
    generation, current, isBookmarked, localHistory, completed, shownNumber, null,
)

internal fun storedTitle(
    key: String,
    vararg chapters: StoredChapter,
    added: Boolean = true,
    shown: String = key,
    facts: ImportedTitleFacts = ImportedTitleFacts("7", key),
    categories: Set<String> = emptySet(),
    baselines: Set<String> = emptySet(),
): Pair<Pair<String, String>, StoredMatch> = (facts.sourceKey to key) to
    StoredMatch.Open(EditionId("id-$key"), StoredTitle(added, shown, facts, categories.mapTo(HashSet(), ::CategoryId), baselines, chapters.toList()))

internal val someCollection = ImportCollectionId("a")

internal fun into(excluded: Set<String> = emptySet()) = MergeScope(MergeDestination.Existing(someCollection), isSameProfile = true, isSameDevice = true, excluded)

internal val separately = MergeScope(MergeDestination.Separate, isSameProfile = false, isSameDevice = false, emptySet())

internal suspend fun BackupContents.compareWith(library: StoredLibrary, scope: MergeScope = into(), limits: MergeLimits = amplyLimited): MergeFacts {
    val incoming = IncomingRecords(this, scope) {}
    check(incoming.pending() == null)
    return MergeFacts(incoming, incoming.read(library, MergeBudget(limits) {}) as IncomingRecords.Read) {}
}

internal suspend fun komikku(fields: Fields) = androidContents(decoded(AndroidBackupApp.Komikku, fields = fields))

internal fun groupsOf(mask: Int, order: List<PreviewGroup>): Set<PreviewGroup> = order.filterIndexedTo(HashSet()) { i, _ -> mask and (1 shl i) != 0 }

internal val T = PreviewGroup.Titles
internal val K = PreviewGroup.Categories
internal val R = PreviewGroup.Reading
internal val H = PreviewGroup.History
internal val Q = PreviewGroup.SavedSearches

/** Every consent that is given by a number. Single items stay refused. */
internal fun consenting(vararg groups: PreviewGroup) = MergeChoices(groups.toSet()).change(
    fillsMissingReading = true, filesExistingTitles = true, changesHidden = true, createsHiddenCategories = true, hidesShownTitles = true,
)

internal fun MergePlan.of(record: ImportRecord): Map<MergeOutcome, Int> = counts[record].orEmpty()

internal inline fun <reified T : MergeEffect> MergePlan.effectsOf(): List<T> = effects.filterIsInstance<T>()

internal fun MergePlan.totals(): Map<MergeOutcome, Int> = counts.filterKeys { it != ImportRecord.TitleField && it != ImportRecord.ChapterField }.values
    .flatMap { it.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }

/** A known S with C and a missing N with D, each with one claim and one last-read time, under a new category, and one search. */
internal suspend fun everyGroup(isMember: Boolean): BackupContents = komikku {
    category("K", 1)
    for ((title, chapter) in listOf("S" to "C", "N" to "D")) series(7, title) {
        varint(17, 1)
        if (title == "S" && !isMember) varint(100, 0)
        chapter(chapter) { varint(6, 3) }
        message(104) { text(1, chapter); varint(2, 9) }
    }
    generatedSearch(7)
}

/** The order in which the bits of a mask stand for groups. */
internal val maskOrder = listOf(H, R, K, T, Q)

/** Stored, changed, unchanged, needs title and not selected of [everyGroup] without its search, by mask. */
private val withoutReading = listOf(
    listOf(0, 0, 0, 1, 10), listOf(1, 0, 0, 2, 8), listOf(1, 0, 0, 2, 8), listOf(2, 0, 0, 3, 6),
    listOf(2, 0, 0, 2, 7), listOf(3, 0, 0, 3, 5), listOf(3, 0, 0, 3, 5), listOf(4, 0, 0, 4, 3),
    listOf(2, 0, 2, 0, 7), listOf(4, 0, 2, 0, 5), listOf(4, 0, 2, 0, 5), listOf(6, 0, 2, 0, 3),
    listOf(5, 0, 2, 0, 4), listOf(7, 0, 2, 0, 2), listOf(7, 0, 2, 0, 2), listOf(9, 0, 2, 0, 0),
)

/** The same when C has a bookmark, which is a reading record already. */
private val withBookmark = listOf(
    listOf(0, 0, 0, 1, 10), listOf(1, 0, 0, 2, 8), listOf(0, 1, 0, 2, 8), listOf(1, 1, 0, 3, 6),
    listOf(2, 0, 0, 2, 7), listOf(3, 0, 0, 3, 5), listOf(2, 1, 0, 3, 5), listOf(3, 1, 0, 4, 3),
    listOf(2, 0, 2, 0, 7), listOf(4, 0, 2, 0, 5), listOf(3, 1, 2, 0, 5), listOf(5, 1, 2, 0, 3),
    listOf(5, 0, 2, 0, 4), listOf(7, 0, 2, 0, 2), listOf(6, 1, 2, 0, 2), listOf(8, 1, 2, 0, 0),
)

/** What [everyGroup] comes to with every consent given. */
internal fun totalsOf(mask: Int, hasBookmark: Boolean): Map<MergeOutcome, Int> {
    val (stored, changed, unchanged, needsTitle, off) = (if (hasBookmark) withBookmark else withoutReading)[mask and 15]
    val takesSearches = mask and 16 != 0
    return mapOf(
        MergeOutcome.Stored to stored + (if (takesSearches) 1 else 0), MergeOutcome.Changed to changed, MergeOutcome.Unchanged to unchanged,
        MergeOutcome.NeedsTitle to needsTitle, MergeOutcome.NotSelected to off + (if (takesSearches) 0 else 1),
    ).filterValues { it > 0 }
}
