package app.renkan.backup

internal sealed interface RecordIdentity {
    data class Source(val source: ImportedSourceKey) : RecordIdentity
    data class Category(val name: String) : RecordIdentity
    data class Series(val key: ImportedSeriesKey) : RecordIdentity
    data class Chapter(val series: ImportedSeriesKey, val key: String) : RecordIdentity
    data class History(val series: ImportedSeriesKey, val chapterKey: String) : RecordIdentity
}

/** One field that differs, presence included. [field] is null when only one side has the record. */
internal data class FieldDifference(val record: RecordIdentity, val field: String?)

/**
 * [notCompared] lists once each identity that is repeated on either side, and each category that shares
 * its order there. Their records are paired with nothing.
 */
internal data class SnapshotComparison(val differences: List<FieldDifference>, val notCompared: List<RecordIdentity>, val savedSearchesDiffer: Boolean, val feedsDiffer: Boolean)

/**
 * Compares records by identity and reports each field separately, so a lost label, a moved time and a
 * reading change don't hide one another. The order of sources, categories, series, chapters, history,
 * category references and excluded translators is not compared. Genres, trackers, merged entries, saved
 * searches and feeds are compared as whole lists, order included. Fields the decoder only counts, such
 * as settings and extension data, are not part of a snapshot and can't be compared.
 *
 * This is a diagnostic for small, known inputs. It keeps every difference in memory, which can be
 * millions for two large libraries, so a preview needs counts and bounded details instead.
 */
internal fun compareSnapshots(before: ImportSnapshot, after: ImportSnapshot): SnapshotComparison {
    val comparison = Comparison()
    comparison.records(before.sources, after.sources, sourceKeyOrder, { it.source }, RecordIdentity::Source, sourceFields)
    comparison.records(
        before.categories, after.categories, naturalOrder<String>(), { it.name }, RecordIdentity::Category, categoryFields,
        unclearBefore = before.categories.sharingOrder(), unclearAfter = after.categories.sharingOrder(),
    )
    comparison.records(before.series, after.series, seriesKeyOrder, { it.key }, RecordIdentity::Series, seriesFields) { old, new ->
        comparison.records(old.chapters, new.chapters, naturalOrder<String>(), { it.key }, { RecordIdentity.Chapter(old.key, it) }, chapterFields)
        comparison.records(old.history, new.history, naturalOrder<String>(), { it.chapterKey }, { RecordIdentity.History(old.key, it) }, historyFields)
    }
    return SnapshotComparison(
        comparison.differences,
        comparison.notCompared,
        savedSearchesDiffer = before.savedSearches != after.savedSearches,
        feedsDiffer = before.feeds != after.feeds,
    )
}

private fun List<ImportedCategory>.sharingOrder(): Set<Int> = KeyIndex(this, naturalOrder<Long>()) { it.order.value }.repeated().flatten().toSet()

private class Comparison {
    val differences = ArrayList<FieldDifference>()
    val notCompared = ArrayList<RecordIdentity>()

    fun <T, K> records(
        before: List<T>,
        after: List<T>,
        order: Comparator<in K>,
        keyOf: (T) -> K,
        identity: (K) -> RecordIdentity,
        fields: List<Pair<String, (T) -> Any?>>,
        unclearBefore: Set<Int> = emptySet(),
        unclearAfter: Set<Int> = emptySet(),
        compareParts: (T, T) -> Unit = { _, _ -> },
    ) {
        val beforeIndex = KeyIndex(before, order, keyOf = keyOf)
        val afterIndex = KeyIndex(after, order, keyOf = keyOf)

        fun visit(position: Int, key: K, isBefore: Boolean) {
            val old = beforeIndex.positionsOf(key)
            val new = afterIndex.positionsOf(key)
            val isFirst = if (isBefore) old.first() == position else old.isEmpty() && new.first() == position
            if (!isFirst) return
            val isUnclear = old.size > 1 || new.size > 1 || old.any { it in unclearBefore } || new.any { it in unclearAfter }
            when {
                isUnclear -> notCompared.add(identity(key))
                old.isEmpty() || new.isEmpty() -> differences.add(FieldDifference(identity(key), null))
                else -> {
                    val one = before[old.single()]
                    val other = after[new.single()]
                    fields.forEach { (name, value) -> if (value(one) != value(other)) differences.add(FieldDifference(identity(key), name)) }
                    compareParts(one, other)
                }
            }
        }
        before.forEachIndexed { position, record -> visit(position, keyOf(record), isBefore = true) }
        after.forEachIndexed { position, record -> visit(position, keyOf(record), isBefore = false) }
    }
}

private val sourceFields = listOf<Pair<String, (ImportedSource) -> Any?>>("name" to { it.name })

private val categoryFields = listOf<Pair<String, (ImportedCategory) -> Any?>>(
    "order" to { it.order },
    "id" to { it.id },
    "flags" to { it.flags },
    "isHidden" to { it.isHidden },
)

private val seriesFields = listOf<Pair<String, (ImportedSeries) -> Any?>>(
    "title" to { it.title },
    "artist" to { it.artist },
    "author" to { it.author },
    "description" to { it.description },
    "genres" to { it.genres },
    "status" to { it.status },
    "coverAddress" to { it.coverAddress },
    "isInLibrary" to { it.isInLibrary },
    "addedAt" to { it.addedAt },
    "membershipChangedAt" to { it.membershipChangedAt },
    "changedAt" to { it.changedAt },
    "version" to { it.version },
    "nextUpdateAt" to { it.nextUpdateAt },
    "legacyViewer" to { it.legacyViewer },
    "viewerFlags" to { it.viewerFlags },
    "chapterFlags" to { it.chapterFlags },
    "updateStrategy" to { it.updateStrategy },
    "excludedTranslators" to { it.excludedTranslators.sorted() },
    "notes" to { it.notes },
    "hasDetails" to { it.hasDetails },
    "categoryOrders" to { it.categoryOrders.sorted() },
    "trackers" to { it.trackers },
    "mergedSeries" to { it.mergedSeries },
    "customDetails" to { it.customDetails },
)

private val chapterFields = listOf<Pair<String, (ImportedChapter) -> Any?>>(
    "name" to { it.name },
    "translation" to { it.translation },
    "isRead" to { it.isRead },
    "isBookmarked" to { it.isBookmarked },
    "lastPage" to { it.lastPage },
    "fetchedAt" to { it.fetchedAt },
    "uploadedAt" to { it.uploadedAt },
    "number" to { it.number },
    "order" to { it.order },
    "changedAt" to { it.changedAt },
    "version" to { it.version },
)

private val historyFields = listOf<Pair<String, (ImportedHistory) -> Any?>>(
    "lastReadAt" to { it.lastReadAt },
    "durationMilliseconds" to { it.durationMilliseconds },
)
