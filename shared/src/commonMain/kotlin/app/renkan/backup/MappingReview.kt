package app.renkan.backup

/** Counts losses by group, field and reason. A file can't grow it without bound. */
internal class LossCounter {
    private data class Key(val group: BackupGroup, val field: String, val reason: LossReason)

    private val counts = HashMap<Key, Int>()
    private val unrecognised = HashMap<BackupGroup, HashSet<Int>>()

    fun add(group: BackupGroup, field: String, reason: LossReason, count: Int = 1) {
        if (count == 0) return
        val key = Key(group, field, reason)
        counts[key] = (counts[key] ?: 0) + count
    }

    fun addUnrecognised(group: BackupGroup, number: Int) {
        val numbers = unrecognised.getOrPut(group) { HashSet() }
        val isListed = number in numbers || numbers.size < MAX_UNRECOGNISED && numbers.add(number)
        add(group, if (isListed) number.toString() else "other", LossReason.Unrecognised)
    }

    fun ordered(): List<BackupLoss> = counts.map { (key, count) -> BackupLoss(key.group, key.field, key.reason, count) }
        .sortedWith(compareBy({ it.group }, { it.field }, { it.reason }))

    private companion object {
        const val MAX_UNRECOGNISED = 64
    }
}

/** Finds repeated identities and unresolved references, and what they keep from being applied. */
internal class MappingReview(
    private val snapshot: ImportSnapshot,
    private val losses: LossCounter,
    private val unusedFields: List<UnusedField>,
    private val ensureActive: () -> Unit,
) {

    private val seriesIndex = KeyIndex(snapshot.series, seriesKeyOrder) { it.key }
    private val ambiguities = ArrayList<Ambiguity>()
    private val blockedSeries = LinkedHashMap<Int, MutableSet<BlockReason>>()
    private val blockedChapters = LinkedHashMap<Int, Set<Int>>()
    private val blockedHistory = LinkedHashMap<Int, Set<Int>>()
    private val blockedCategories = LinkedHashSet<Int>()

    fun report(): MappingReport {
        series()
        snapshot.series.forEachIndexed { position, series ->
            ensureActive()
            chapters(position, series)
        }
        categories()
        KeyIndex(snapshot.sources, sourceKeyOrder) { it.source }.repeated().forEach { positions ->
            ambiguous(Ambiguity.Source(snapshot.sources[positions.first()].source, positions), BackupGroup.Sources, "id")
        }
        mergedSeries()
        return MappingReport(losses.ordered(), unusedFields, ambiguities, BlockedRecords(blockedSeries, blockedChapters, blockedHistory, blockedCategories))
    }

    private fun ambiguous(ambiguity: Ambiguity, group: BackupGroup, field: String) {
        ambiguities.add(ambiguity)
        losses.add(group, field, LossReason.AmbiguousIdentity, ambiguity.positions.size)
    }

    private fun block(series: Int, reason: BlockReason) {
        blockedSeries.getOrPut(series) { LinkedHashSet() }.add(reason)
    }

    private fun series() {
        seriesIndex.repeated().forEach { positions ->
            ambiguous(Ambiguity.Series(snapshot.series[positions.first()].key, positions), BackupGroup.Series, "key")
            positions.forEach { block(it, BlockReason.SameSeriesKey) }
        }
    }

    private fun chapters(position: Int, series: ImportedSeries) {
        val chapters = KeyIndex(series.chapters, naturalOrder<String>()) { it.key }
        val repeated = chapters.repeated()
        repeated.forEach { ambiguous(Ambiguity.Chapters(position, series.chapters[it.first()].key, it), BackupGroup.Chapters, "key") }
        if (repeated.isNotEmpty()) blockedChapters[position] = repeated.flatten().toSet()
        if (series.history.isEmpty()) return

        val repeatedHistory = KeyIndex(series.history, naturalOrder<String>()) { it.chapterKey }.repeated()
        repeatedHistory.forEach { ambiguous(Ambiguity.History(position, series.history[it.first()].chapterKey, it), BackupGroup.History, "chapterKey") }
        val blocked = repeatedHistory.flatMapTo(LinkedHashSet()) { it }
        var dangling = 0
        series.history.forEachIndexed { index, record ->
            val matches = chapters.positionsOf(record.chapterKey).size
            if (matches == 0) dangling++
            if (matches > 1) blocked.add(index)
        }
        losses.add(BackupGroup.History, "chapterKey", LossReason.DanglingReference, dangling)
        if (blocked.isNotEmpty()) blockedHistory[position] = blocked
    }

    private fun categories() {
        val orders = KeyIndex(snapshot.categories, naturalOrder<Long>()) { it.order.value }
        orders.repeated().forEach { positions ->
            ambiguous(Ambiguity.CategoryOrder(snapshot.categories[positions.first()].order.value, positions), BackupGroup.Categories, "order")
            blockedCategories.addAll(positions)
        }
        KeyIndex(snapshot.categories, naturalOrder<String>()) { it.name }.repeated().forEach { positions ->
            ambiguous(Ambiguity.CategoryName(snapshot.categories[positions.first()].name, positions), BackupGroup.Categories, "name")
            blockedCategories.addAll(positions)
        }
        snapshot.series.forEachIndexed { position, series ->
            ensureActive()
            // Categories that share an order are all blocked, so the first stands for them.
            val filedUnder = series.categoryOrders.map { orders.positionsOf(it).firstOrNull() }
            if (filedUnder.any { it != null && it in blockedCategories }) block(position, BlockReason.AmbiguousCategory)
            if (null in filedUnder) {
                block(position, BlockReason.MissingCategory)
                losses.add(BackupGroup.Series, "categories", LossReason.DanglingReference)
            }
        }
    }

    /** Blocks entries that merge a blocked one, and the entries that merge those. */
    private fun mergedSeries() {
        val merges = snapshot.series.flatMapIndexed { position, series -> series.mergedSeries.map { position to it.member } }
        if (merges.isEmpty()) return
        losses.add(BackupGroup.MergedSeries, "member", LossReason.DanglingReference, merges.count { (_, member) -> seriesIndex.positionsOf(member).isEmpty() })

        val mergedBy = KeyIndex(merges, seriesKeyOrder) { it.second }
        val pending = ArrayDeque(blockedSeries.keys)
        val visited = HashSet<Int>()
        while (pending.isNotEmpty()) {
            ensureActive()
            val key = snapshot.series[pending.removeFirst()].key
            if (!visited.add(seriesIndex.positionsOf(key).first())) continue
            mergedBy.positionsOf(key).forEach { merge ->
                val position = merges[merge].first
                // A merged entry may list itself for its own details.
                if (snapshot.series[position].key == key) return@forEach
                if (position !in blockedSeries) pending.addLast(position)
                block(position, BlockReason.MergesBlockedSeries)
            }
        }
    }
}

/**
 * One label for each source the records name: the backup's, then the one in [lastKnown], then the
 * exact ID. A source the backup lists more than once has no label of its own there.
 */
fun ImportSnapshot.sourceLabels(lastKnown: Map<ImportedSourceKey, String> = emptyMap()): List<SourceLabel> {
    val listed = KeyIndex(sources, sourceKeyOrder) { it.source }
    val mentions = ArrayList<ImportedSourceKey>()
    sources.mapTo(mentions) { it.source }
    series.forEach { one ->
        mentions.add(one.key.source)
        one.mergedSeries.mapTo(mentions) { it.member.source }
    }
    savedSearches.filter { it.source.isWritten }.mapTo(mentions) { it.source.value }
    feeds.forEach { feed -> listOfNotNull(feed.source, feed.search?.source).filter { it.isWritten }.mapTo(mentions) { it.value } }
    val index = KeyIndex(mentions, sourceKeyOrder) { it }
    return mentions.filterIndexed { position, source -> index.positionsOf(source).first() == position }.map { source ->
        val own = listed.positionsOf(source).singleOrNull()?.let { sources[it].name }
        val known = lastKnown[source]
        when {
            own != null -> SourceLabel(source, own, SourceLabel.Origin.Backup)
            !known.isNullOrBlank() -> SourceLabel(source, known, SourceLabel.Origin.LastKnown)
            else -> SourceLabel(source, source.exactText, SourceLabel.Origin.ExactId)
        }
    }
}
