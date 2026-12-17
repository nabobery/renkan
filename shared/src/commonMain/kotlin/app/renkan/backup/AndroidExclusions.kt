package app.renkan.backup

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Records of one [ImportSnapshot] that must not be applied, and those that must not be shown. The two are
 * separate: a title in a hidden category can be applied together with it, but only counted on screen.
 * Positions refer only to the snapshot these were made from.
 *
 * It adds to [MappingReport.blocked] what follows from how the library stores category names, so use
 * this and not the report to show or apply anything.
 */
internal class AndroidExclusions(
    /** A blocked series blocks everything it holds. */
    val blockedSeries: Map<Int, Set<BlockReason>>,
    val blockedChapters: Map<Int, Set<Int>>,
    val blockedHistory: Map<Int, Set<Int>>,
    val blockedCategories: Set<Int>,
    /** Hidden in the other app, or not proved to be visible there. Nothing of them may be shown but their number. */
    val withheldSeries: Set<Int>,
    /**
     * Withheld and not blocked, but no category would be sure to keep hidden here what is hidden there, so
     * they must not be applied. An entry that merges a hidden title is one unless it has a hidden category
     * itself. An entry that merges a title the file does not hold always is, with whatever merges it.
     */
    val unprotectedSeries: Set<Int>,
    val withheldCategories: Set<Int>,
    /** Neither blocked nor withheld, but the library can't tell their names apart. Someone has to choose before they are applied. */
    val clashingCategories: Set<Int>,
)

/**
 * Orders category names as the library compares them: trimmed, and with only ASCII letters ignoring case, as
 * SQLite's NOCASE does. It copies no name, since the names of one file can fill the memory reserved for it.
 */
internal val storedNameOrder: Comparator<String> = Comparator { one, other ->
    val ones = one.trimmedRange()
    val others = other.trimmedRange()
    val length = minOf(ones.count(), others.count())
    for (at in 0..<length) {
        val difference = one[ones.first + at].withoutAsciiCase().compareTo(other[others.first + at].withoutAsciiCase())
        if (difference != 0) return@Comparator difference
    }
    ones.count().compareTo(others.count())
}

private fun String.trimmedRange(): IntRange {
    val first = indexOfFirst { !it.isWhitespace() }
    return if (first < 0) IntRange.EMPTY else first..indexOfLast { !it.isWhitespace() }
}

private fun Char.withoutAsciiCase(): Char = if (this in 'A'..'Z') this + ('a' - 'A') else this

internal suspend fun androidExclusions(decoded: BackupDecoding.Decoded): AndroidExclusions {
    val context = currentCoroutineContext()
    val ensureActive = { context.ensureActive() }
    val snapshot = decoded.snapshot
    val blocked = decoded.report.blocked
    val categories = snapshot.categories
    val orders = KeyIndex(categories, naturalOrder<Long>(), ensureActive) { it.order.value }
    val sameName = KeyIndex(categories, storedNameOrder, ensureActive) { it.name }.repeated()

    val alike = Groups(categories.size)
    orders.repeated().forEach(alike::join)
    sameName.forEach(alike::join)
    val hiddenGroups = categories.indices.filter { categories[it].isHidden.value }.mapTo(HashSet()) { alike.groupOf(it) }
    val withheldCategories = categories.indices.filterTo(LinkedHashSet()) { alike.groupOf(it) in hiddenGroups }
    val joinedWithHidden = sameName.flatten().filter { it in withheldCategories }
    val blockedCategories = blocked.categories + joinedWithHidden
    val clashing = sameName.flatten().filterTo(LinkedHashSet()) { it !in blockedCategories }

    val series = snapshot.series
    val index = KeyIndex(series, seriesKeyOrder, ensureActive) { it.key }
    val blockedSeries = LinkedHashMap<Int, Set<BlockReason>>(blocked.series)
    fun block(position: Int, reason: BlockReason) {
        blockedSeries[position] = blockedSeries[position].orEmpty() + reason
    }
    val withheld = LinkedHashSet<Int>()
    val hiddenByCategory = HashSet<Int>()
    val lackingMember = LinkedHashSet<Int>()
    val newlyBlocked = ArrayList<Int>()
    val joined = joinedWithHidden.toSet()
    series.forEachIndexed { position, one ->
        ensureActive()
        // Categories that share an order are withheld or blocked alike, so the first stands for them.
        val filedUnder = one.categoryOrders.map { orders.positionsOf(it).firstOrNull() }
        if (filedUnder.any { it != null && it in withheldCategories }) hiddenByCategory.add(position)
        if (one.mergedSeries.any { index.positionsOf(it.member).isEmpty() }) lackingMember.add(position)
        if (null in filedUnder || position in hiddenByCategory) withheld.add(position)
        if (filedUnder.any { it != null && it in joined }) {
            if (position !in blockedSeries) newlyBlocked.add(position)
            block(position, BlockReason.AmbiguousCategory)
        }
    }
    entriesMerging(newlyBlocked, series, index, ensureActive).forEach { block(it, BlockReason.MergesBlockedSeries) }
    lackingMember.addAll(entriesMerging(lackingMember.toList(), series, index, ensureActive))
    withheld.addAll(lackingMember)
    // Copies of one title are withheld together, and so is whatever merges it.
    withheld.addAll(entriesMerging(withheld.toList(), series, index, ensureActive))
    index.repeated().forEach { copies -> if (copies.any(withheld::contains)) withheld.addAll(copies) }
    return AndroidExclusions(
        blockedSeries, blocked.chapters, blocked.history, blockedCategories,
        withheldSeries = withheld,
        unprotectedSeries = withheld.filterTo(HashSet()) { it !in blockedSeries && (it in lackingMember || it !in hiddenByCategory) },
        withheldCategories = withheldCategories,
        clashingCategories = clashing,
    )
}

/** Groups of positions that were joined, directly or through others. */
private class Groups(size: Int) {
    private val parents = IntArray(size) { it }

    fun groupOf(position: Int): Int {
        var root = position
        while (parents[root] != root) {
            parents[root] = parents[parents[root]]
            root = parents[root]
        }
        return root
    }

    fun join(positions: List<Int>) {
        val first = groupOf(positions.first())
        positions.forEach { parents[groupOf(it)] = first }
    }
}
