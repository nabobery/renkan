package app.renkan.backup

/**
 * The field layout a backup was read with. It names the pinned app whose definition fits, not the
 * writer: related apps share fields, and a backup states neither its app nor its version.
 */
enum class AndroidBackupApp {
    /** Mihon 0.21.3. */
    Mihon,

    /** Komikku 1.14.2. */
    Komikku,
}

/**
 * Everything understood in one backup, in file order and with duplicates kept. Positions elsewhere
 * refer to these lists. They describe this file only and are no identity.
 */
data class ImportSnapshot(
    /**
     * Null when the file doesn't tell. It may still hold fields only one app uses, so follow
     * [ImportedCategory.isHidden] and [ImportedSeries.mergedSeries] whatever this is.
     */
    val app: AndroidBackupApp?,
    /**
     * Whether the file has source labels or history in the form that early versions of Tachiyomi and its
     * forks wrote. It tells the form and not the writer.
     */
    val hasEarlyRecords: Boolean,
    val series: List<ImportedSeries>,
    val categories: List<ImportedCategory>,
    val sources: List<ImportedSource>,
    /** Kept as inactive data, like [feeds]. */
    val savedSearches: List<ImportedSearch>,
    val feeds: List<ImportedFeed>,
)

/** [name] is null when the file has none or only whitespace. */
data class ImportedSource(val source: ImportedSourceKey, val name: String?)

data class ImportedCategory(
    val name: String,
    /** What [ImportedSeries.categoryOrders] refers to. */
    val order: Stated<Long>,
    val id: Stated<Long>,
    val flags: Stated<Long>,
    val isHidden: Stated<Boolean>,
)

data class ImportedSeries(
    val key: ImportedSeriesKey,
    val title: Stated<String>,
    val artist: String?,
    val author: String?,
    val description: String?,
    val genres: List<String>,
    val status: Stated<Int>,
    /**
     * An HTTP or HTTPS address exactly as stored, or null. It can hold a token, so treat it as private:
     * don't log, show, store or export it. It permits no request.
     */
    val coverAddress: String?,
    /** Library membership in the other app. It says nothing about Renkan's star. */
    val isInLibrary: Stated<Boolean>,
    val addedAt: Stated<ImportedTime>,
    val membershipChangedAt: ImportedTime?,
    val changedAt: Stated<ImportedTime>,
    val version: Stated<Long>,
    val nextUpdateAt: Stated<ImportedTime>,
    val legacyViewer: Stated<Int>,
    val viewerFlags: Int?,
    val chapterFlags: Stated<Int>,
    val updateStrategy: Stated<Int>,
    val excludedTranslators: List<String>,
    val notes: Stated<String>,
    val hasDetails: Stated<Boolean>,
    val categoryOrders: List<Long>,
    val chapters: List<ImportedChapter>,
    val history: List<ImportedHistory>,
    val trackers: List<ImportedTracker>,
    val mergedSeries: List<ImportedMergeReference>,
    val customDetails: ImportedCustomDetails,
)

/**
 * One chapter. A library can hold hundreds of thousands, so the values are stored unboxed and
 * [written] has one bit for each field with a default.
 */
@ConsistentCopyVisibility
data class ImportedChapter internal constructor(
    val key: String,
    val name: String,
    val translation: String?,
    internal val rawLastPage: Long,
    internal val rawFetchedAt: Long,
    internal val rawUploadedAt: Long,
    internal val rawNumber: Float,
    internal val rawOrder: Long,
    internal val rawChangedAt: Long,
    internal val rawVersion: Long,
    internal val flags: Int,
    internal val written: Int,
) {
    val isRead: Stated<Boolean> get() = Stated(flags and READ != 0, isWritten(READ))
    val isBookmarked: Stated<Boolean> get() = Stated(flags and BOOKMARKED != 0, isWritten(BOOKMARKED))
    val lastPage: Stated<ImportedPage> get() = Stated(ImportedPage(rawLastPage, PageBase.Zero), isWritten(LAST_PAGE))
    val fetchedAt: Stated<ImportedTime> get() = Stated(ImportedTime(rawFetchedAt, TimeUnit.EpochMilliseconds), isWritten(FETCHED_AT))
    val uploadedAt: Stated<ImportedTime> get() = Stated(ImportedTime(rawUploadedAt, TimeUnit.EpochMilliseconds), isWritten(UPLOADED_AT))

    /** The number as stored, which may disagree with [name]. It is no identity. [chapterNumberText] formats it. */
    val number: Stated<Float> get() = Stated(rawNumber, isWritten(NUMBER))
    val order: Stated<Long> get() = Stated(rawOrder, isWritten(ORDER))
    val changedAt: Stated<ImportedTime> get() = Stated(ImportedTime(rawChangedAt, TimeUnit.EpochSeconds), isWritten(CHANGED_AT))
    val version: Stated<Long> get() = Stated(rawVersion, isWritten(VERSION))

    private fun isWritten(field: Int): Boolean = written and field != 0

    internal companion object {
        const val READ = 1
        const val BOOKMARKED = 1 shl 1
        const val LAST_PAGE = 1 shl 2
        const val FETCHED_AT = 1 shl 3
        const val UPLOADED_AT = 1 shl 4
        const val NUMBER = 1 shl 5
        const val ORDER = 1 shl 6
        const val CHANGED_AT = 1 shl 7
        const val VERSION = 1 shl 8
    }
}

/** When a chapter was last read. A stored 0 means the app cleared the time or never had one. */
data class ImportedHistory(val chapterKey: String, val lastReadAt: ImportedTime, val durationMilliseconds: Stated<Long>)

/** A tracking service link, kept as inactive data. */
data class ImportedTracker(
    val service: Int,
    val libraryId: Long,
    val legacyMediaId: Stated<Int>,
    val mediaId: Stated<Long>,
    val address: Stated<String>,
    val title: Stated<String>,
    val lastChapterRead: Stated<Float>,
    val totalChapters: Stated<Int>,
    val score: Stated<Float>,
    val status: Stated<Int>,
    val startedAt: Stated<ImportedTime>,
    val finishedAt: Stated<ImportedTime>,
    val isPrivate: Stated<Boolean>,
)

/** One member of a merged entry. */
data class ImportedMergeReference(
    val member: ImportedSeriesKey,
    val mergedKey: String,
    val suppliesDetails: Boolean,
    val updatesChapters: Boolean,
    val chapterSortMode: Int,
    val chapterPriority: Int,
    val downloadsChapters: Boolean,
)

/** Details the person typed over the source's own, which stay in [ImportedSeries]. */
data class ImportedCustomDetails(
    val title: String?,
    val artist: String?,
    val author: String?,
    val description: String?,
    val genres: List<String>,
    val status: Stated<Int>,
    /** Like [ImportedSeries.coverAddress]. */
    val coverAddress: String?,
    /** A blank or rejected address still marks a custom override. */
    val coverWritten: Boolean = coverAddress != null,
)

/** A saved search. [filters] is the other app's own text and is never run. */
data class ImportedSearch(val source: Stated<ImportedSourceKey>, val name: String, val query: Stated<String>, val filters: Stated<String>, val hasUnknownFields: Boolean = false) {
    override fun toString() = "ImportedSearch"
}

data class ImportedFeed(val source: Stated<ImportedSourceKey>, val isGlobal: Stated<Boolean>, val search: ImportedSearch?)

data class SourceLabel(val source: ImportedSourceKey, val text: String, val origin: Origin) {
    enum class Origin { Backup, LastKnown, ExactId }
}
