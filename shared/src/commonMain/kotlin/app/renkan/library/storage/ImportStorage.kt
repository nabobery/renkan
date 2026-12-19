package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.backup.ValidatedSearch
import kotlin.jvm.JvmInline
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** One library or profile of another app, as the person told it apart. No file says which one it came from. */
@JvmInline
value class ImportCollectionId(val value: String) {
    init {
        requireIdentity(value, "A collection ID")
    }

    companion object {
        fun random() = ImportCollectionId(Uuid.random().toString())
    }
}

/** One confirmed import. Asking for it again never imports twice. */
@JvmInline
value class ImportAttemptId(val value: String) {
    init {
        requireIdentity(value, "An attempt ID")
    }

    companion object {
        fun random() = ImportAttemptId(Uuid.random().toString())
    }
}

/** How the source IDs, times and pages of a collection are to be read. */
enum class ImportFormat(internal val code: String) {
    /** Decimal source IDs, with 0 for files on the other device, and pages counted from 0. */
    Android("android"),
}

/** Kinds of records a person can choose to import. */
enum class ImportGroup(internal val code: String) {
    Titles("titles"),
    Categories("categories"),
    Reading("reading"),
    History("history"),
    SavedSearches("saved_searches"),
}

/**
 * What an import counts. [TitleField] and [ChapterField] count only single values left out of a stored
 * record, so they are never [ImportOutcome.Stored]. The others count records.
 */
enum class ImportRecord(internal val code: String) {
    /** In the other app's library. */
    Title("title"),

    /** Kept by the other app outside its library. */
    Nonmember("nonmember"),
    TitleField("title_field"),
    Chapter("chapter"),
    ChapterField("chapter_field"),
    Category("category"),
    Assignment("assignment"),

    /** A chapter that was read, bookmarked or left after its first page. */
    Reading("reading"),
    History("history"),
    Tracker("tracker"),
    SavedSearch("saved_search"),
    Feed("feed"),
    Merge("merge"),
    CustomDetails("custom_details"),
}

/** What happened to a record. A fresh import only has [Stored] and the reasons to leave one out. */
enum class ImportOutcome(internal val code: String) {
    Stored("stored"),
    Changed("changed"),
    Unchanged("unchanged"),

    /** The library's own values stayed although the file had others. */
    KeptLocal("kept_local"),

    /** Only a part of what the file said was accepted. */
    Partial("partial"),

    /** Files or a source lead to the title, so the import left all of it alone. */
    Linked("linked"),
    Removed("removed"),

    /** The person left its source out. */
    SourceExcluded("source_excluded"),

    /** The library has no place for it. */
    Unsupported("unsupported"),
    NotSelected("not_selected"),
    Unclear("unclear"),
    NoReadingSelected("no_reading_selected"),
    NeedsTitle("needs_title"),
    NeedsCategories("needs_categories"),
    NeedsMember("needs_member"),
    MissingRecord("missing_record"),
    UnknownTime("unknown_time"),
    NeedsChoice("needs_choice"),
    Repeated("repeated"),

    /** Text the library can't keep whole. */
    Unstorable("unstorable"),
}

typealias ImportCounts = Map<ImportRecord, Map<ImportOutcome, Int>>

/**
 * What a person confirmed: [sha256] of the exact staged file bytes through EOF, including any gzip
 * framing, read by [adapterVersion] of the decoder as a backup of [app], or null when no app had to
 * be named, and [groups] as chosen. [decisions] is null for a fresh import.
 */
data class ImportAttempt(
    val id: ImportAttemptId,
    val collection: ImportCollectionId,
    val format: ImportFormat,
    val sha256: Sha256,
    val adapterVersion: Int,
    val app: String?,
    val groups: Set<ImportGroup>,
    val decisions: MergeDecisionDigest? = null,
) {
    init {
        require(adapterVersion >= 1) { "An adapter version starts at 1." }
        if (app != null) requireIdentity(app, "An app")
    }
}

/** What a merge was agreed to: [sha256] of every choice and proposed write, under [version] of the rules. */
data class MergeDecisionDigest(val version: Int, val sha256: Sha256) {
    init {
        require(version >= 1) { "A merge version starts at 1." }
    }
}

data class ImportReceipt(val attempt: ImportAttempt, val appliedAt: Instant, val counts: ImportCounts)

/** A category as the file had it. The library's own gets the same name without surrounding spaces. */
data class ImportedCategoryFacts(val name: String, val order: Long?, val id: Long?, val flags: Long?, val isHidden: Boolean?) {
    init {
        requireIdentity(name, "A category name")
    }
}

/**
 * A title as the file had it, in the file's own units. Null is a value the file left out. Times in
 * [addedAtMilliseconds] and the two `Seconds` count from 1970.
 */
data class ImportedTitleFacts(
    val sourceKey: String,
    val seriesKey: String,
    val isInLibrary: Boolean? = null,
    val title: String? = null,
    val artist: String? = null,
    val author: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val status: Int? = null,
    val notes: String? = null,
    val addedAtMilliseconds: Long? = null,
    val membershipChangedAtSeconds: Long? = null,
    val changedAtSeconds: Long? = null,
    val legacyViewer: Int? = null,
    val viewerFlags: Int? = null,
    val chapterFlags: Int? = null,
    val updateStrategy: Int? = null,
    val excludedTranslators: List<String> = emptyList(),
    val hasDetails: Boolean? = null,
) {
    init {
        requireIdentity(sourceKey, "A source ID")
        requireIdentity(seriesKey, "A series key")
        for (text in listOfNotNull(title, artist, author, description, notes) + genres + excludedTranslators) requireWholeText(text, "Text of a title")
    }
}

/** What the other app said about reading a chapter. [lastPage] is as stored, also when it is 0 or negative. */
data class ImportedReadingFacts(val isRead: Boolean? = null, val isBookmarked: Boolean? = null, val lastPage: Long? = null) {
    /** Whether it says that the chapter was read at all. A 0 or a false is kept, but says nothing. */
    val isClaim: Boolean get() = isRead == true || lastPage != null && lastPage > 0
}

data class ImportedHistoryFacts(val readAtMilliseconds: Long, val durationMilliseconds: Long?)

/** A chapter as the file had it, like [ImportedTitleFacts]. [number] may be any 32-bit float. */
data class ImportedChapterFacts(
    val key: String,
    val name: String? = null,
    val translation: String? = null,
    val number: Float? = null,
    /** The place in the source's own list, where the newest chapter usually has the lowest. */
    val order: Long? = null,
    val fetchedAtMilliseconds: Long? = null,
    val uploadedAtMilliseconds: Long? = null,
    val changedAtSeconds: Long? = null,
    /** Null also when reading was not chosen. */
    val reading: ImportedReadingFacts? = null,
    val history: ImportedHistoryFacts? = null,
) {
    init {
        requireIdentity(key, "A chapter key")
        for (text in listOfNotNull(name, translation)) requireWholeText(text, "Text of a chapter")
    }
}

/** [shownNumber] and [shownTranslation] are what the library shows for the chapter. */
data class ChapterRestore(val facts: ImportedChapterFacts, val shownNumber: String?, val shownTranslation: String?) {
    init {
        for (text in listOfNotNull(shownNumber, shownTranslation)) requireWholeText(text, "Text of a chapter")
    }
}

/**
 * [shownTitle] is what the library shows. [categories] are places in [FreshRestore.categories]. With
 * [mustStayHidden], one of them has to be hidden. [chapters] are in file order.
 */
data class TitleRestore(
    val facts: ImportedTitleFacts,
    val shownTitle: String,
    val added: Boolean,
    val mustStayHidden: Boolean,
    val categories: Set<Int>,
    val chapters: List<ChapterRestore>,
) {
    init {
        requireIdentity(shownTitle, "A title")
        require(facts.isInLibrary == null || facts.isInLibrary == added) { "The file says otherwise about being in the library." }
    }
}

/**
 * Everything one import stores. [titles] is read once, inside the transaction, so it must only map what
 * is already in memory. [sourceLabels] has the reliable names of sources by their ID. [counts] is what
 * the person confirmed, for every kind of record and without zeros, and what is stored has to match it.
 */
class FreshRestore(
    val sourceLabels: Map<String, String>,
    val categories: List<ImportedCategoryFacts>,
    val titles: Sequence<TitleRestore>,
    val counts: ImportCounts,
    val searches: List<ValidatedSearch> = emptyList(),
)

data class ImportedTitle(val editionId: EditionId, val collection: ImportCollectionId, val sourceLabel: String?, val added: Boolean, val facts: ImportedTitleFacts)

/** [hasActiveClaim] is false once the chapter's reading state was started over, and then for good. */
data class ImportedChapter(val chapterId: ChapterId, val position: Int, val facts: ImportedChapterFacts, val hasActiveClaim: Boolean)

data class ImportedCollection(val id: ImportCollectionId, val format: ImportFormat)

data class ImportCommit(val sequence: Long, val collection: ImportCollectionId, val appliedAt: Instant)

interface ImportReader {
    /** Whether nothing was ever added, imported, read from a source or put in a category here. Removed titles count as content. */
    fun isFresh(): Boolean

    fun receipt(id: ImportAttemptId): ImportReceipt?

    /** The latest import first, by the order in which they were committed. */
    fun receipts(): List<ImportReceipt>

    /** The last import that was committed, whatever its time says. */
    fun latestReceipt(): ImportReceipt?

    /** Up to [limit] collections. */
    fun collections(limit: Int): List<ImportedCollection>

    /** Up to [limit] imports after the one numbered [after], in the order in which they were committed. */
    fun commits(after: Long, limit: Int): List<ImportCommit>

    /**
     * How many titles of [collection] are neither removed nor hidden, also those outside the library. Null when
     * the titles and their categories are more than [maxRows] rows.
     */
    fun shownTitles(collection: ImportCollectionId, maxRows: Int): Int?

    /** Null for an edition that did not come from an import. */
    fun title(editionId: EditionId): ImportedTitle?

    /**
     * The source the collection of [editionId] follows, from the titles of it that are linked, or null
     * when it follows none yet. Every later link of a collection uses the same source.
     */
    fun followedSource(editionId: EditionId): SourceInstanceId?

    /** The imported chapters of [editionId] in reading order. */
    fun chapters(editionId: EditionId): List<ImportedChapter>

    /**
     * The link [editionId] has to a configured source, or null when it has none. A link is a title
     * from a backup and a remote edition of one ID, so nothing else can stand for one.
     */
    fun importedLink(editionId: EditionId): SourceLink?

    /**
     * The source that the titles of [collection] are linked to, or null while none of them is. The
     * first link of a collection picks it, and every later one uses the same.
     *
     * @throws LibraryStaleStateException when two titles of the collection are linked to different
     *   sources, which only rows stored outside the library can do.
     */
    fun collectionSource(collection: ImportCollectionId): SourceInstanceId?

    /**
     * The collection [editionId] came from, or null for an edition that didn't come from a backup. Its
     * name is the one the backup gave the title, which ADR 0019 lets the library show.
     */
    fun collectionOf(editionId: EditionId): ImportedCollectionFacts?

    /**
     * The imported titles that Read or Add would find before storing a new edition of [seriesKey]
     * from [source]: in the Android format, whose source key is the exact decimal text of the source's
     * ID, whose series key is exactly [seriesKey], that show now and were not removed, and whose
     * collection follows no source yet or follows [source]. While an edition of [source] already
     * holds the series key, a link would be refused, so nothing is returned then. A title that is
     * hidden, removed or in a collection that follows another source is left out and named nowhere.
     */
    fun seriesMatches(source: SourceInstanceId, seriesKey: String): List<ImportedSeriesMatch>
}

/**
 * An imported title Read or Add may offer to link, at most one for each collection.
 * [collectionNumber] and [firstImported] are how collections are told apart: the number follows the
 * order of the collections' first imports.
 */
/** Where an imported title came from: its collection, that collection's number, and its first import. */
data class ImportedCollectionFacts(
    val editionId: EditionId,
    val title: String,
    val collection: ImportCollectionId,
    val collectionNumber: Int,
    val firstImported: Instant,
    /** The source this collection's earlier links follow, or null when it follows none yet. */
    val follows: SourceInstanceId?,
)

data class ImportedSeriesMatch(
    val editionId: EditionId,
    val collection: ImportCollectionId,
    val collectionNumber: Int,
    val firstImported: Instant,
)

interface ImportWriter : ImportReader {
    /**
     * Stores [restore] and a receipt for [attempt] in an empty library. When [attempt] was applied
     * before, returns its receipt and changes nothing. Every exception rolls the write back.
     *
     * @throws ImportAttemptMismatchException when another import used the ID of [attempt].
     * @throws LibraryNotEmptyException when the library is not [isFresh].
     * @throws NothingToImportException when [restore] has no title and no category.
     */
    fun restoreFresh(attempt: ImportAttempt, restore: FreshRestore, at: Instant): ImportReceipt

    /**
     * Makes [editionId] a member of the library, as Add to library does, and with it a source that
     * has the edition. What the file said about the membership, its removal and its categories stay
     * as they are. [hiddenCategory] is the hidden category a listing reveals, or null for the titles
     * it shows without one; the edition has to be outside the library and shown by that same choice.
     *
     * @throws LibraryStaleStateException when the title is not outside the library as the listing
     *   showed it: in the library already, removed, never imported, or in another hidden category.
     */
    fun addToLibrary(editionId: EditionId, hiddenCategory: CategoryId?)

    /**
     * Starts reading [chapterId] over, so that what the other app said about reading it no longer
     * counts. Keeps its bookmark and when it was last read. Returns the progress afterwards.
     *
     * @throws ReadingStateResetException when the chapter's generation is not [expectedGeneration].
     * @throws LibraryStaleStateException when the chapter has no active claim, or has pages.
     *   [LibraryWriter.resetReading] is for those.
     */
    fun discardReading(chapterId: ChapterId, expectedGeneration: Long): ReadingProgress
}

/** An attempt that was applied before had another collection, file, adapter, app or choice of groups. */
class ImportAttemptMismatchException : Exception("The attempt was made for another import.")

class LibraryNotEmptyException : Exception("The library is not empty.")

class NothingToImportException : Exception("A first import needs a title or category.")
