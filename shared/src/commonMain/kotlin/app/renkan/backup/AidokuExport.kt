package app.renkan.backup

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class AidokuExport(
    val name: String,
    val createdAtMillis: Long,
    val categories: List<String>,
    val books: List<AidokuExportBook>,
)

internal data class AidokuExportBook(
    val source: ImportedSourceKey.Scoped,
    val id: String,
    val title: String,
    val status: Short,
    val contentRating: Short,
    val viewer: Short,
    val addedAtMillis: Long?,
    val openedAtMillis: Long?,
    val updatedAtMillis: Long?,
    val categories: Set<String>,
    val chapters: List<AidokuExportChapter>,
    /** Without a library row the title is in the file only for its history. */
    val inLibrary: Boolean = true,
)

internal data class AidokuExportChapter(
    val id: String,
    val language: String,
    val order: Short,
    val title: String?,
    val number: Float?,
    val volume: Float?,
    val history: AidokuExportHistory?,
)

/** [progress] counts pages from 1, as Aidoku's reader does. */
internal data class AidokuExportHistory(
    val readAtMillis: Long?,
    val progress: Short?,
    val total: Short?,
    val completed: Boolean,
)

/** The selected records, and how many titles of the projection stayed out. */
internal class AidokuExportPlan(val export: AidokuExport, val titlesLeftOut: Int)

/** The records would pass [BackupLimits.maxSeries], [BackupLimits.maxRecords] or [BackupLimits.maxInflatedBytes]. */
internal class AidokuExportTooLargeException : Exception()

/**
 * Selects what an Aidoku backup may hold from this projection. It applies the same exclusions and consent as an
 * export for Mihon, which has no rules of its own for a source, and then Aidoku's own: keys that Aidoku would join
 * as canonically equal category names stay out together, pages count from 1, and notes and saved searches have no field.
 * Null without consent to paths or without a title to write.
 *
 * @throws AidokuExportTooLargeException before anything is written when the records pass [limits].
 */
internal suspend fun ExportProjection.prepareAidoku(
    choices: ExportChoices,
    canonical: CanonicalText,
    limits: BackupLimits,
    name: String,
    createdAtMillis: Long,
): AidokuExportPlan? {
    val android = prepare(AndroidBackupApp.Mihon, choices.copy(notes = false, searches = false)) ?: return null
    val context = currentCoroutineContext()
    return AidokuSelection(android, choices.categories, canonical, limits) { context.ensureActive() }.plan(name, createdAtMillis)
}

private class AidokuSelection(
    private val android: AndroidExport,
    private val withCategories: Boolean,
    private val canonical: CanonicalText,
    private val limits: BackupLimits,
    private val active: () -> Unit,
) {
    private var titlesLeftOut = android.titlesLeftOut

    fun plan(name: String, createdAtMillis: Long): AidokuExportPlan? {
        val snapshot = android.snapshot
        val categories = if (withCategories) categories(snapshot.categories) else emptyMap()
        val books = snapshot.series.mapNotNull { series ->
            active()
            book(series, categories)
        }
        if (books.isEmpty()) return null
        val written = books.flatMapTo(HashSet()) { it.categories }
        val ordered = categories.entries.sortedBy { it.key }.map { it.value }.filter { it in written }
        checkCounts(ordered, books)
        return AidokuExportPlan(AidokuExport(name, createdAtMillis, ordered, books), titlesLeftOut)
    }

    /** By order, the categories that can be written. Names Aidoku would take for one stay out together. */
    private fun categories(rows: List<ImportedCategory>): Map<Long, String> {
        val usable = rows.filter { active(); writable(it.name) }
        val repeated = repeated(usable) { canonical.nfc(it.name) }
        return usable.filterIndexed { index, _ -> !repeated[index] }.associate { it.order.value to it.name }
    }

    /** Path consent admits only ASCII keys, so no two keys of a title or its chapters are canonically equal. */
    private fun book(series: ImportedSeries, categories: Map<Long, String>): AidokuExportBook? {
        val source = (series.key.source as ImportedSourceKey.Numbered).id.value.toString()
        val title = series.title.value
        if (!fits(series.key.key) || !fits(title) || series.chapters.size > Short.MAX_VALUE + 1) return leaveOut(series)
        val readAt = series.history.associate { it.chapterKey to it.lastReadAt.epochMilliseconds?.takeIf { time -> time > 0 } }
        val kept = series.chapters.filter {
            active()
            fits(it.key) && fits(it.name)
        }.sortedBy { it.order.value }
        val chapters = kept.mapIndexed { index, chapter ->
            active()
            val number = chapter.number.takeIf { it.isWritten }?.value?.takeIf { it.isFinite() && it >= 0 }
            AidokuExportChapter(chapter.key, "", index.toShort(), chapter.name, number, null, history(chapter, readAt[chapter.key]))
        }
        val inLibrary = series.isInLibrary.value
        if (!inLibrary && chapters.none { it.history != null }) return leaveOut(series)
        val addedAt = series.addedAt.takeIf { inLibrary && it.isWritten }?.value?.epochMilliseconds?.takeIf { it > 0 }
        return AidokuExportBook(
            ImportedSourceKey.Scoped(source), series.key.key, title, status(series.status.value), 0, 0,
            addedAt?.takeIf { isAidokuTime(it) && it != AIDOKU_NEVER_SET }, null, null,
            if (inLibrary) series.categoryOrders.mapNotNull { categories[it] }.toSet() else emptySet(),
            chapters, inLibrary,
        )
    }

    private fun history(chapter: ImportedChapter, readAt: Long?): AidokuExportHistory? {
        val read = chapter.isRead.value
        val page = chapter.lastPage.takeIf { it.isWritten }?.value?.index?.takeIf { it in 0 until Short.MAX_VALUE }
        if (!read && readAt == null && (page == null || page == 0L)) return null
        return AidokuExportHistory(readAt?.takeIf { isAidokuTime(it) && it != AIDOKU_NEVER_READ }, page?.let { (it + 1).toShort() }, null, read)
    }

    private fun leaveOut(series: ImportedSeries): AidokuExportBook? {
        titlesLeftOut++
        return null
    }

    private fun checkCounts(categories: List<String>, books: List<AidokuExportBook>) {
        var records = categories.size.toLong()
        for (book in books) {
            active()
            records += 1 + (if (book.inLibrary) 1 + book.categories.size else 0) + book.chapters.size + book.chapters.count { it.history != null }
        }
        if (books.size > limits.maxSeries || records > limits.maxRecords || categories.size > Short.MAX_VALUE) throw AidokuExportTooLargeException()
    }

    /** A category name Aidoku can match as Renkan does: usable, short enough and of characters both know. */
    private fun writable(text: String) = isUsableIdentity(text) && fits(text) && !hasEndlessMarks(text) && text.none(::mayBeNewer)

    private fun fits(text: String) = utf8Bytes(text) <= limits.maxTextBytes

    /** Which rows share their key with another. */
    private fun <T> repeated(rows: List<T>, key: (T) -> Any): BooleanArray {
        val counts = HashMap<Any, Int>()
        val keys = rows.map { row ->
            active()
            key(row).also { counts[it] = (counts[it] ?: 0) + 1 }
        }
        return BooleanArray(rows.size) { counts.getValue(keys[it]) > 1 }
    }
}

/** What Aidoku writes for a library date it never set, in milliseconds since 1970. */
internal const val AIDOKU_NEVER_SET = 21_600_000L

/** What Aidoku writes for a chapter it never read: the start of year 1. */
internal const val AIDOKU_NEVER_READ = -62_135_769_600_000L

/** Whether Aidoku stores [millis] as seconds and gives the same milliseconds back. */
internal fun isAidokuTime(millis: Long): Boolean =
    AidokuTime(millis / 1000.0, TimeEpoch.Since1970, false).epochMilliseconds == millis

/** Mihon's publishing states, where Aidoku has no state for a finished publication with an unfinished translation. */
private fun status(mihon: Int): Short = when (mihon) {
    1 -> 1
    2 -> 2
    5 -> 3
    6 -> 4
    else -> 0
}

private fun utf8Bytes(text: String): Long {
    var bytes = 0L
    for (char in text) bytes += when {
        char.code < 0x80 -> 1
        char.code < 0x800 || char.isSurrogate() -> 2
        else -> 3
    }
    return bytes
}
