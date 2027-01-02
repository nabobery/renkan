package app.renkan.backup

import app.renkan.library.LibraryState
import app.renkan.reader.ResourceBudget
import java.nio.file.Path
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class RestorePhase { Stage, BeforeDecode, Decode, Analyse, Preview, Prepare, Commit }

/** Logical dimensions. The policy supplies a measured joint bound for each phase. */
internal data class RestoreUsage(
    val phase: RestorePhase,
    val physicalBytes: Long,
    val pass: Int = 0,
    val inflatedBytes: Long = 0,
    val records: Int = 0,
    val titles: Int = 0,
    val chapters: Long = 0,
    val history: Long = 0,
    val assignments: Long = 0,
    val categories: Int = 0,
    val sources: Int = 0,
    val searches: Int = 0,
    val mergeReferences: Long = 0,
    val genres: Long = 0,
    val translators: Long = 0,
    val searchWork: Int = 0,
    val acceptedSearches: Int = 0,
    val residentTitles: Int = 0,
    val residentChapters: Long = 0,
    val residentCategories: Int = 0,
    val residentHistory: Int = 0,
    val selectedSearches: Int = 0,
    val maxChapters: Int = 0,
    val maxHistory: Int = 0,
    val maxAssignments: Int = 0,
    val maxGenres: Int = 0,
    val maxTranslators: Int = 0,
    val projectedCharacters: Long = 0,
    val largestTitleCharacters: Long = 0,
)

/** Adds what the library holds in memory. */
internal suspend fun RestoreUsage.beside(library: LibraryState): RestoreUsage {
    val context = currentCoroutineContext()
    var chapters = library.unlisted?.chapters?.size?.toLong() ?: 0L
    for (list in listOf(library.editions, library.removed)) {
        for (edition in list) {
            context.ensureActive()
            chapters = Math.addExact(chapters, edition.chapters.size.toLong())
        }
    }
    return copy(
        residentTitles = Math.addExact(Math.addExact(library.editions.size, library.removed.size), if (library.unlisted == null) 0 else 1),
        residentChapters = chapters,
        residentCategories = library.categories.size,
        residentHistory = library.history.size,
    )
}

internal data class RestoreSpace(val retained: Long, val scratch: Long) {
    init {
        require(retained > 0 && scratch > 0)
    }
}

internal class RestoreTarget(val database: Path, val staging: Path)

/**
 * What a restore holds within the preview's share, as the capacity measurements held it: three quarters of the
 * preview's lease for the decoded file and an eighth of the rest of the share for writing. Null when the share holds
 * nothing.
 */
internal fun BackupShares.restoreSpace(): RestoreSpace? {
    val share = previewBytes
    val retained = minOf(PreviewLimits.within(maxOf(share, 1)).reservedBytes, share) * 3 / 4
    val scratch = maxOf(1, (share - retained) / 8)
    return if (retained > 0) RestoreSpace(retained, scratch) else null
}

/** Admits a write while the disk that holds the database has [required] bytes free. Any failure to read it declines. */
internal class DatabaseSpace(private val freeSpace: (Path) -> Long, private val required: Long) {
    fun admits(target: RestoreTarget): Boolean = try {
        freeSpace(target.database.toAbsolutePath().parent) >= required
    } catch (_: Exception) {
        false
    }
}

/**
 * Null declines admission for lack of memory, and a [PreviewRefusal] declines it with its own reason. Include
 * resident and concurrent work in each measured bound.
 */
internal fun interface RestoreCapacity {
    suspend fun admit(target: RestoreTarget, usage: RestoreUsage): RestoreSpace?
}

internal suspend fun ImportSnapshot.usage(size: Long, pass: Int, wire: DecodeUsage): RestoreUsage {
    val context = currentCoroutineContext()
    var otherText = 0L
    for (category in categories) {
        context.ensureActive()
        otherText = Math.addExact(otherText, category.name.length.toLong())
    }
    for (source in sources) {
        context.ensureActive()
        otherText = Math.addExact(otherText, source.name?.length?.toLong() ?: 0L)
    }
    for (search in savedSearches) {
        context.ensureActive()
        otherText = Math.addExact(otherText, search.name.length.toLong() + search.query.value.length + search.filters.value.length)
    }
    var usage = RestoreUsage(
        RestorePhase.Analyse, size, pass, wire.bytes, wire.records, series.size,
        categories = categories.size, sources = sources.size, searches = savedSearches.size, projectedCharacters = otherText,
    )
    for (title in series) {
        context.ensureActive()
        val name = title.title.value.length.toLong()
        var text = name + title.key.key.length + title.notes.value.length
        text += (title.author?.length ?: 0).toLong() + (title.artist?.length ?: 0) +
            (title.description?.length ?: 0) + (title.coverAddress?.length ?: 0)
        for (values in listOf(title.genres, title.excludedTranslators)) {
            for (value in values) {
                context.ensureActive()
                text = Math.addExact(text, value.length.toLong())
            }
        }
        for (entry in title.history) {
            context.ensureActive()
            text = Math.addExact(text, entry.chapterKey.length.toLong())
        }
        for (chapter in title.chapters) {
            context.ensureActive()
            text = Math.addExact(text, chapter.name.length.toLong() + chapter.key.length + (chapter.translation?.length ?: 0))
        }
        text = Math.addExact(text, Math.multiplyExact(name + 256L, title.history.size.toLong()))
        usage = usage.copy(
            mergeReferences = Math.addExact(usage.mergeReferences, title.mergedSeries.size.toLong()),
            genres = Math.addExact(usage.genres, title.genres.size.toLong()),
            translators = Math.addExact(usage.translators, title.excludedTranslators.size.toLong()),
            chapters = Math.addExact(usage.chapters, title.chapters.size.toLong()),
            history = Math.addExact(usage.history, title.history.size.toLong()),
            assignments = Math.addExact(usage.assignments, title.categoryOrders.size.toLong()),
            maxChapters = maxOf(usage.maxChapters, title.chapters.size),
            maxHistory = maxOf(usage.maxHistory, title.history.size),
            maxAssignments = maxOf(usage.maxAssignments, title.categoryOrders.size),
            maxGenres = maxOf(usage.maxGenres, title.genres.size),
            maxTranslators = maxOf(usage.maxTranslators, title.excludedTranslators.size),
            projectedCharacters = Math.addExact(usage.projectedCharacters, text),
            largestTitleCharacters = maxOf(usage.largestTitleCharacters, text),
        )
    }
    return usage
}

internal class RestoreLeases(private val memory: ResourceBudget, preview: Long) {
    private var retained = memory.tryReserve(preview) ?: throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
    private var scratch: ResourceBudget.Reservation? = null

    fun checkPreview(space: RestoreSpace) {
        if (retained.isReleased || space.scratch > retained.amount - space.retained) {
            throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
        }
    }

    fun prepare(space: RestoreSpace) {
        if (space.retained > retained.amount || space.scratch > memory.capacity - space.retained) {
            throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
        }
        retained = retained.keep(space.retained)
        scratch = memory.tryReserve(space.scratch) ?: throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
    }

    fun covers(space: RestoreSpace): Boolean {
        val extra = scratch ?: return false
        return !retained.isReleased && !extra.isReleased && retained.amount >= space.retained && extra.amount >= space.scratch
    }

    fun release() {
        scratch?.release()
        retained.release()
    }
}
