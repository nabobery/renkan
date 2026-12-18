package app.renkan.backup

import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.LibraryDatabase
import kotlin.time.Instant

/** An imported collection as a person can tell it from others. [number] follows the order of first imports and never changes. */
internal data class NumberedCollection(val number: Int, val id: ImportCollectionId, val since: Instant) {
    override fun toString() = "NumberedCollection($number)"
}

/** [unseen] collections exist whose first import wasn't reached yet. With [isTooMany] none is listed. */
internal class FoundCollections(val listed: List<NumberedCollection>, val unseen: Int, val canLookFurther: Boolean, val isTooMany: Boolean)

/**
 * Finds the imported collections of one open [library] for one caller at a time. Every save waits for a transaction, so
 * each of its reads is a short one of its own. First imports never change, so it reads each import at most once.
 */
internal class CollectionDirectory(private val library: LibraryDatabase, private val countedRows: Int = 50_000) {
    private val seen = LinkedHashMap<ImportCollectionId, NumberedCollection>()
    private var lastRead = 0L

    /** Reads the collections again and looks for the first imports of those it hasn't seen, from where it stopped. */
    suspend fun find(): FoundCollections {
        val collections = library.read { it.imports.collections(MOST_COLLECTIONS + 1) }
        if (collections.size > MOST_COLLECTIONS) return FoundCollections(emptyList(), 0, canLookFurther = false, isTooMany = true)
        var pages = 0
        var isAtEnd = false
        while (!isAtEnd && pages < PAGES && collections.any { it.id !in seen }) {
            val page = library.read { it.imports.commits(lastRead, COMMITS) }
            for (commit in page) {
                if (commit.collection !in seen) seen[commit.collection] = NumberedCollection(seen.size + 1, commit.collection, commit.appliedAt)
                lastRead = commit.sequence
            }
            isAtEnd = page.size < COMMITS
            pages++
        }
        val known = collections.filter { it.format == ImportFormat.Android }
        val listed = known.mapNotNull { seen[it.id] }.sortedBy { it.number }
        return FoundCollections(listed, known.size - listed.size, canLookFurther = !isAtEnd && listed.size < known.size, isTooMany = false)
    }

    /** How many titles of [collection] show now, or null when counting them would take too long. */
    suspend fun shownTitles(collection: ImportCollectionId): Int? = library.read { it.imports.shownTitles(collection, countedRows) }

    companion object {
        const val MOST_COLLECTIONS = 1_000
        const val COMMITS = 256
        const val PAGES = 40
    }
}
