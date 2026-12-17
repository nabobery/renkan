package app.renkan.library.storage

/**
 * What one comparison may read and keep. The caller measures these for its device, so none has a default.
 * [maxRows] counts a stored row once for each table it leads to, also when it matches nothing. Reading the text of a row
 * after measuring it isn't counted again. Text is counted in UTF-8 bytes.
 */
internal data class MergeLimits(
    val maxQueries: Long,
    val maxRows: Long,
    val maxTextBytes: Long,
    /** Text of one stored title with its chapters, which is in memory at once. */
    val maxTitleBytes: Long,
    /** What stays in memory after the read, as estimated by [MergeBudget.keep]. */
    val maxKeptBytes: Long,
) {
    init {
        require(maxQueries >= 0 && maxRows >= 0 && maxTextBytes >= 0 && maxTitleBytes >= 0 && maxKeptBytes >= 0)
    }
}

/** The comparison needs more than its [MergeLimits] allow. It names no record. */
internal class MergeTooLargeException : Exception("The comparison needs more than it may use.")

/** Refuses before the work that would pass a limit. [ensureActive] runs at every step. */
internal class MergeBudget(val limits: MergeLimits, val ensureActive: () -> Unit) {
    var queries = 0L
        private set
    var rows = 0L
        private set
    var textBytes = 0L
        private set
    var keptBytes = 0L
        private set

    /** One more than may still be read of rows that each stand for [visits], so that the last one shows that there are too many. */
    fun rowProbe(visits: Long): Long = ((limits.maxRows - rows) / visits).let { if (it == Long.MAX_VALUE) it else it + 1 }

    fun query() {
        ensureActive()
        queries = added(queries, 1, limits.maxQueries)
    }

    fun visit(count: Long = 1) {
        ensureActive()
        rows = added(rows, count, limits.maxRows)
    }

    fun text(bytes: Long) {
        textBytes = added(textBytes, bytes, limits.maxTextBytes)
    }

    /** [bytes] of one title that has taken [before] already. */
    fun titleText(bytes: Long, before: Long = 0) {
        added(before, bytes, limits.maxTitleBytes)
        text(bytes)
    }

    /** How long the next text of a title may be, for a query that can't measure it first. */
    val titleAllowance: Long get() = minOf(limits.maxTitleBytes, limits.maxTextBytes - textBytes)

    /** Claims memory for one kept record with [texts], at two bytes for each UTF-16 unit. */
    fun keep(vararg texts: String?) {
        keptBytes = added(keptBytes, RECORD_BYTES + texts.sumOf { if (it == null) 0L else TEXT_BYTES + 2L * it.length }, limits.maxKeptBytes)
    }

    /** Claims memory for [count] places in a list, each of which can hold a number. */
    fun keepPlaces(count: Int) {
        keptBytes = added(keptBytes, PLACE_BYTES * count, limits.maxKeptBytes)
    }

    /** Claims memory for [count] entries of a map or records of a few numbers. */
    fun keepEntries(count: Int) {
        keptBytes = added(keptBytes, ENTRY_BYTES * count, limits.maxKeptBytes)
    }

    private fun added(used: Long, more: Long, limit: Long): Long {
        check(more >= 0)
        if (more > limit - used) throw MergeTooLargeException()
        return used + more
    }

    private companion object {
        const val RECORD_BYTES = 160L
        const val TEXT_BYTES = 56L
        const val PLACE_BYTES = 32L
        const val ENTRY_BYTES = 128L
    }
}

/** The stored side of a comparison. Everything it returns can be private. */
internal interface StoredLibrary {
    /** Null when there is no such collection. */
    fun hasFormat(collection: ImportCollectionId, format: ImportFormat): Boolean?

    /** Every category of the library, whichever collection it came from. */
    fun categories(): List<CategoryRecord>

    fun baselines(collection: ImportCollectionId): List<StoredBaseline>

    /** Null when the collection never had this title. */
    fun title(collection: ImportCollectionId, sourceKey: String, seriesKey: String): StoredMatch?

    /** Whether a hidden category has [edition]. */
    fun isHidden(edition: EditionId): Boolean

    /** Null when the collection has nothing of this source. */
    fun source(collection: ImportCollectionId, sourceKey: String): StoredSource?

    /** Whether the collection has a title of this source that is neither removed nor hidden. It costs the same whatever is hidden. */
    fun hasShownTitle(collection: ImportCollectionId, sourceKey: String): Boolean

    fun searches(collection: ImportCollectionId): List<StoredSearch>

    /**
     * Whether some collection shows this title already. A hidden or removed one doesn't count, and that there is one
     * doesn't change what the question costs, since a refusal would tell of it.
     */
    fun isShownAnywhere(sourceKey: String, seriesKey: String): Boolean
}

/** A category as one import had it. [live] is null once the person deleted what it became. */
internal data class StoredBaseline(val id: String, val live: CategoryId?, val name: String, val hidden: Boolean) {
    override fun toString() = "StoredBaseline"
}

/** [shownAs] is the exact text of [label] once it may show. */
internal data class StoredSource(val label: String?, val shownAs: String?) {
    override fun toString() = "StoredSource"
}

internal class StoredSearch(val sourceKey: String, val sourceWritten: Boolean, val name: String, val query: String?, val filters: String?) {
    override fun toString() = "StoredSearch"
}

/** What else leads to an edition, so that an import must leave it alone. */
internal enum class StoredLink { EditionFile, ChapterFile, RemoteEdition, RemoteChapter, Pages }

internal sealed interface StoredMatch {
    val editionId: EditionId

    data class Removed(override val editionId: EditionId) : StoredMatch

    data class Linked(override val editionId: EditionId, val links: Set<StoredLink>) : StoredMatch

    /** Its origins contradict one another, a chapter has none, or a number is more than the library can count. */
    data class Unclear(override val editionId: EditionId) : StoredMatch

    data class Open(override val editionId: EditionId, val title: StoredTitle) : StoredMatch
}

internal class StoredTitle(
    val added: Boolean,
    val shownTitle: String,
    val facts: ImportedTitleFacts,
    val categories: Set<CategoryId>,
    /** IDs of the [StoredBaseline]s it was filed under. */
    val baselines: Set<String>,
    /** In reading order. */
    val chapters: List<StoredChapter>,
) {
    override fun toString() = "StoredTitle"
}

internal class StoredChapter(
    val id: ChapterId,
    val position: Int,
    val facts: ImportedChapterFacts,
    /** The reading generation that what the file said belongs to. */
    val generation: Long,
    /** Null while nothing was stored about reading it here. */
    val currentGeneration: Long?,
    val isBookmarked: Boolean,
    val hasLocalHistory: Boolean,
    val hasCompletion: Boolean,
    val shownNumber: String?,
    val shownTranslation: String?,
) {
    override fun toString() = "StoredChapter"
}
