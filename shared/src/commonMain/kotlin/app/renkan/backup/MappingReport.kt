package app.renkan.backup

enum class BackupGroup {
    Backup, Series, Chapters, History, Trackers, Categories, Sources, SavedSearches, Feeds, MergedSeries, Settings, ExtensionStores,

    /** Aidoku's details of a title, apart from its [Library] membership. */
    Manga,
    Library, ReadingSessions, Updates, Vocabulary, SourceLists,
}

enum class LossReason {
    /** The layout does not define the field. */
    Unrecognised,

    /** Understood and left out on purpose, because it may hold secrets, grant trust or is not portable. */
    NotImported,

    MissingLabel,

    /** Refers to a record the backup does not hold. */
    DanglingReference,
    AmbiguousIdentity,

    /** Related apps give the field different meanings, and nothing in the file tells which one applies. */
    AmbiguousMeaning,
    OutOfRange,
    UnknownTime,

    /** A key or name the library can't store, as [isUsableIdentity] tells. */
    InvalidIdentity,
}

/** [count] records or fields affected. It never holds a key, name or value from the backup. */
data class BackupLoss(val group: BackupGroup, val field: String, val reason: LossReason, val count: Int)

/**
 * A field the snapshot keeps although the app the backup was read as does not use it. [count] records
 * hold it.
 */
data class UnusedField(val group: BackupGroup, val field: String, val count: Int)

/**
 * Records of one kind that share an identity. [positions] lists all of them, even when they agree.
 * Nothing here chooses one. The keys are private to the person, so don't log them.
 */
sealed interface Ambiguity {
    val positions: List<Int>

    data class Series(val key: ImportedSeriesKey, override val positions: List<Int>) : Ambiguity

    /** [positions] refer to the chapters of the series at [seriesPosition]. */
    data class Chapters(val seriesPosition: Int, val key: String, override val positions: List<Int>) : Ambiguity

    /** Several last-read records for one chapter of the series at [seriesPosition]. */
    data class History(val seriesPosition: Int, val chapterKey: String, override val positions: List<Int>) : Ambiguity
    data class CategoryOrder(val order: Long, override val positions: List<Int>) : Ambiguity
    data class CategoryName(val name: String, override val positions: List<Int>) : Ambiguity
    data class Source(val source: ImportedSourceKey, override val positions: List<Int>) : Ambiguity
}

enum class BlockReason {
    SameSeriesKey,
    MergesBlockedSeries,
    AmbiguousCategory,

    /** Filed under a category the backup does not hold, which may have been hidden. */
    MissingCategory,

    /** A key the record needs, or the name of a category it is filed under, is none the library can store, as [isUsableIdentity] tells. */
    InvalidIdentity,

    /** Not a category but a search the person saved, which is only counted. */
    SavedFilter,
    SameChapterKey,
    SameHistoryKey,

    /** Last-read record of a chapter the backup holds more than once. */
    AmbiguousChapter,

    /** Hidden in Aidoku, or not proved to be visible there. */
    LibraryLocked,

    /** Aidoku hides a category the backup does not tell apart, so any title may belong to it. */
    UnmatchedLock,

    /** The backup does not say whether the library was locked. Applies beside the other reasons. */
    LibraryLockUnknown,
    HistoryLocked,
    HistoryLockUnknown,
}

/**
 * Positions of the records that must not be applied, because what they are or who may see them is
 * unclear. Chapters and history are grouped by the position of their series. The positions refer only
 * to the snapshot decoded with this report. Don't store them or use them with a changed one.
 */
data class BlockedRecords(
    /** A blocked series blocks everything it holds. */
    val series: Map<Int, Set<BlockReason>>,
    val chapters: Map<Int, Set<Int>>,
    /** Includes the history of every chapter key in [chapters], and records whose own key is unusable. */
    val history: Map<Int, Set<Int>>,
    val categories: Set<Int>,
)

data class MappingReport(
    /**
     * What the snapshot leaves out, can't resolve or keeps although it is out of range or unknown.
     * Ordered by group, field and reason.
     */
    val losses: List<BackupLoss>,
    /** Ordered by group and field. Empty when the app is unknown. */
    val unusedFields: List<UnusedField>,
    val ambiguities: List<Ambiguity>,
    val blocked: BlockedRecords,
)
