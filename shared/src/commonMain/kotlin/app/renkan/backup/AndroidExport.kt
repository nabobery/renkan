package app.renkan.backup

import app.renkan.catalog.SourceId
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ExportLimits
import app.renkan.library.storage.ImportedChapterFacts
import app.renkan.library.storage.ImportedTitleFacts
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.StoredSearch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ExportChoices(
    val privatePaths: Boolean = false,
    val categories: Boolean = true,
    val notes: Boolean = false,
    val searches: Boolean = false,
)

internal class ExportTitle(
    val facts: ImportedTitleFacts,
    val name: String,
    val added: Boolean,
    val categories: Set<CategoryId>,
    val chapters: List<ImportedChapterFacts>,
    val profile: SourceInstanceId? = null,
)

internal class ExportCategory(val name: String, val order: Long = 0, val flags: Long? = null)

internal class ExportProjection(
    val titles: List<ExportTitle>,
    val categories: Map<CategoryId, ExportCategory>,
    val labels: Map<String, String>,
    val searches: List<StoredSearch>,
    val withheld: List<String>,
    val omittedTitles: Int,
    val limits: ExportLimits,
) {
    suspend fun prepare(target: AndroidBackupApp, choices: ExportChoices): AndroidExport? =
        AndroidExport.prepare(this, target, choices)
}

internal class AndroidExport private constructor(
    val snapshot: ImportSnapshot,
    val titlesLeftOut: Int,
    val searchesLeftOut: Int,
    val datesAtRisk: Int,
) {
    companion object {
        suspend fun prepare(projection: ExportProjection, target: AndroidBackupApp, choices: ExportChoices): AndroidExport? {
            if (!choices.privatePaths) return null
            val context = currentCoroutineContext()
            val active = { context.ensureActive() }
            val selection = Selection(projection, target, choices, active)
            val file = selection.snapshot() ?: return null
            return AndroidExport(
                file, projection.omittedTitles + projection.titles.size - file.series.size,
                projection.searches.size - file.savedSearches.size,
                if (target == AndroidBackupApp.Komikku) file.series.size else 0,
            )
        }
    }
}

private val komikkuMigrates = setOf(6901L, 6902L, 6907L, 6909L, 6912L)

private class Selection(
    private val input: ExportProjection,
    private val target: AndroidBackupApp,
    private val choices: ExportChoices,
    private val active: () -> Unit,
) {
    private val withheld = WithheldKeys(input.limits.maxPatternNodes, input.limits.maxScanSteps, active)

    fun snapshot(): ImportSnapshot? {
        active()
        input.withheld.forEach { active(); withheld.add(it) }
        val profiles = input.titles.groupBy { active(); it.facts.sourceKey }.mapValues { (_, titles) -> titles.map { it.profile }.distinct().size }
        val keys = input.titles.groupingBy { active(); it.facts.sourceKey to it.facts.seriesKey }.eachCount()
        val selected = mutableListOf<ExportTitle>()
        for (title in input.titles) {
            active()
            val facts = title.facts
            val source = SourceId.parse(facts.sourceKey)
            if (source == null || source.value == 0L || target == AndroidBackupApp.Komikku && source.value in komikkuMigrates ||
                profiles[facts.sourceKey] != 1 || keys[facts.sourceKey to facts.seriesKey] != 1 || !exportPath(facts.seriesKey, choices.privatePaths)
            ) {
                withheld.add(facts.seriesKey)
                title.chapters.forEach { withheld.add(it.key) }
                continue
            }
            val chapters = title.chapters.filter {
                active()
                val valid = !it.name.isNullOrBlank() && exportPath(it.key, choices.privatePaths)
                if (!valid) withheld.add(it.key)
                valid
            }
            selected.add(ExportTitle(facts, title.name, title.added, title.categories, chapters))
        }
        val safe = removeReferences(selected)
        if (safe.isEmpty()) return null
        val orders = if (choices.categories) orders(safe.flatMap { it.categories }.toSet()) else emptyMap()
        val categories = orders.map { (id, order) ->
            val row = input.categories.getValue(id)
            ImportedCategory(row.name, stated(order), absent(0L), row.flags.orDefault(0L), absent(false))
        }
        val series = safe.map { title -> series(title, orders) }
        val sources = series.map { it.key.source }.distinct()
        val labels = sources.mapNotNull { source ->
            input.labels[source.exactText]?.takeIf { it.isNotBlank() && clean(it) }?.let { ImportedSource(source, it) }
        }
        val searches = if (choices.searches && target == AndroidBackupApp.Komikku) searches(sources) else emptyList()
        return ImportSnapshot(target, false, series, categories, labels, searches, emptyList())
    }

    private fun searches(sources: List<ImportedSourceKey>): List<ImportedSearch> {
        val written = sources.associateBy { it.exactText }
        return input.searches.mapNotNull { search ->
            active()
            val source = written[search.sourceKey] ?: return@mapNotNull null
            if (!clean(search.name) || !clean(search.query) || !cleanFilters(search.filters)) return@mapNotNull null
            val query = search.query.orEmpty().ifBlank { "" }
            val filters = search.filters.orEmpty().ifBlank { "[]" }
            ImportedSearch(stated(source), search.name, stated(query), stated(filters))
        }.distinct().sortedWith(compareBy<ImportedSearch> { it.source.value.exactText }.thenBy { it.name }.thenBy { it.query.value }.thenBy { it.filters.value })
    }

    private fun cleanFilters(filters: String?): Boolean {
        if (!clean(filters)) return false
        if (filters == null || '\\' !in filters) return true
        var allowed = true
        validateFilterList(filters, RecordBudget(filters.length, active)) { value ->
            if (!clean(value)) allowed = false
        }
        return allowed
    }

    private fun orders(used: Set<CategoryId>): Map<CategoryId, Long> {
        val rows = input.categories.filter { (id, row) -> id in used && clean(row.name) }.entries.sortedBy { it.value.name }
        var maximum = rows.maxOfOrNull { it.value.order } ?: 0
        val taken = mutableSetOf<Long>()
        return rows.associate { (id, row) ->
            active()
            val order = if (taken.add(row.order)) row.order else {
                require(maximum < Long.MAX_VALUE)
                ++maximum
            }
            id to order
        }
    }

    private fun series(title: ExportTitle, orders: Map<CategoryId, Long>): ImportedSeries {
        val facts = title.facts
        val source = ImportedSourceKey.Numbered(checkNotNull(SourceId.parse(facts.sourceKey)))
        val sameMembership = title.added == (facts.isInLibrary ?: true)
        val history = mutableListOf<ImportedHistory>()
        val kept = title.chapters
        val chapters = kept.mapIndexed { index, chapter ->
            active()
            chapter.history?.let { time ->
                history.add(ImportedHistory(chapter.key, millis(time.readAtMilliseconds), time.durationMilliseconds.orDefault(0L)))
            }
            chapter.export((kept.lastIndex - index).toLong())
        }
        return ImportedSeries(
            key = ImportedSeriesKey(source, facts.seriesKey),
            title = stated(facts.title ?: title.name),
            artist = facts.artist, author = facts.author, description = facts.description, genres = facts.genres,
            status = facts.status.orDefault(0), coverAddress = null,
            isInLibrary = stated(title.added),
            addedAt = facts.addedAtMilliseconds?.takeIf { sameMembership }?.let(::millis).orDefault(millis(0)),
            membershipChangedAt = facts.membershipChangedAtSeconds?.takeIf { sameMembership }?.let { ImportedTime(it, TimeUnit.EpochSeconds) },
            changedAt = absent(ImportedTime(0, TimeUnit.EpochSeconds)), version = absent(0L), nextUpdateAt = absent(millis(0)),
            legacyViewer = facts.legacyViewer.orDefault(0), viewerFlags = facts.viewerFlags, chapterFlags = facts.chapterFlags.orDefault(0),
            updateStrategy = facts.updateStrategy?.takeIf { it in 0..1 }.orDefault(0), excludedTranslators = facts.excludedTranslators,
            notes = facts.notes.takeIf { choices.notes }.orDefault(""), hasDetails = facts.hasDetails.orDefault(false),
            categoryOrders = title.categories.mapNotNull { orders[it] }.sorted(), chapters = chapters, history = history,
            trackers = emptyList(), mergedSeries = emptyList(),
            customDetails = ImportedCustomDetails(null, null, null, null, emptyList(), absent(0), null),
        )
    }

    private fun clean(text: String?) = withheld.clean(text)

    private fun removeReferences(titles: List<ExportTitle>): List<ExportTitle> {
        var remaining = titles
        do {
            var changed = false
            remaining = remaining.mapNotNull { title ->
                active()
                val facts = title.facts
                if (!clean(facts.title ?: title.name) || !clean(facts.author) || !clean(facts.artist) || !clean(facts.description) ||
                    choices.notes && !clean(facts.notes) || !facts.genres.all(::clean) || !facts.excludedTranslators.all(::clean)
                ) {
                    withheld.add(facts.seriesKey)
                    title.chapters.forEach { withheld.add(it.key) }
                    changed = true
                    return@mapNotNull null
                }
                val kept = title.chapters.filter { chapter ->
                    active()
                    val allowed = clean(chapter.name) && clean(chapter.translation)
                    if (!allowed) {
                        withheld.add(chapter.key)
                        changed = true
                    }
                    allowed
                }
                if (kept.size == title.chapters.size) title else ExportTitle(facts, title.name, title.added, title.categories, kept)
            }
        } while (changed)
        return remaining
    }
}

private fun millis(value: Long) = ImportedTime(value, TimeUnit.EpochMilliseconds)
private fun <T> stated(value: T) = Stated(value, true)
private fun <T> absent(value: T) = Stated(value, false)
private fun <T : Any> T?.orDefault(default: T) = Stated(this ?: default, this != null)

private fun ImportedChapterFacts.export(position: Long): ImportedChapter {
    val last = reading?.lastPage?.takeIf { it >= 0 }
    val finite = number?.takeIf { it.isFinite() }
    var flags = 0
    if (reading?.isRead == true) flags = flags or ImportedChapter.READ
    if (reading?.isBookmarked == true) flags = flags or ImportedChapter.BOOKMARKED
    var written = ImportedChapter.READ or ImportedChapter.BOOKMARKED or ImportedChapter.ORDER
    if (last != null) written = written or ImportedChapter.LAST_PAGE
    if (finite != null) written = written or ImportedChapter.NUMBER
    if (fetchedAtMilliseconds != null) written = written or ImportedChapter.FETCHED_AT
    if (uploadedAtMilliseconds != null) written = written or ImportedChapter.UPLOADED_AT
    return ImportedChapter(
        key, checkNotNull(name), translation, last ?: 0L, fetchedAtMilliseconds ?: 0L, uploadedAtMilliseconds ?: 0L,
        finite ?: 0f, position, 0L, 0L, flags, written,
    )
}
