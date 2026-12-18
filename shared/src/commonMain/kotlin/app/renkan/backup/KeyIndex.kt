package app.renkan.backup

/**
 * Finds records by their exact key. It sorts instead of hashing, because a file can hold any number of
 * different keys with one hash. [ensureActive] runs before each comparison of the sort, which one long
 * list can keep busy for a while.
 */
internal class KeyIndex<T, K>(
    private val records: List<T>,
    private val order: Comparator<in K>,
    ensureActive: () -> Unit = {},
    private val keyOf: (T) -> K,
) {

    private val sorted: List<Int> = records.indices.sortedWith { a, b ->
        ensureActive()
        order.compare(keyOf(records[a]), keyOf(records[b]))
    }

    /** Every position of [key], ascending. */
    fun positionsOf(key: K): List<Int> = sorted.subList(count(key) { it < 0 }, count(key) { it <= 0 })

    /** The positions of each key that occurs more than once, in order of first occurrence. */
    fun repeated(): List<List<Int>> {
        val groups = ArrayList<List<Int>>()
        var start = 0
        while (start < sorted.size) {
            var end = start + 1
            while (end < sorted.size && order.compare(key(start), key(end)) == 0) end++
            if (end - start > 1) groups.add(sorted.subList(start, end).toList())
            start = end
        }
        return groups.sortedBy { it.first() }
    }

    private fun key(index: Int): K = keyOf(records[sorted[index]])

    /** How many of the sorted keys come before the first whose comparison to [wanted] fails [isBefore]. */
    private inline fun count(wanted: K, isBefore: (Int) -> Boolean): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (isBefore(order.compare(key(middle), wanted))) low = middle + 1 else high = middle
        }
        return low
    }
}

/** Numbered sources by their ID, then scoped ones by their text. */
internal val sourceKeyOrder: Comparator<ImportedSourceKey> = compareBy<ImportedSourceKey, Long?>(nullsLast()) {
    (it as? ImportedSourceKey.Numbered)?.id?.value
}.thenBy { (it as? ImportedSourceKey.Scoped)?.text }

internal val seriesKeyOrder: Comparator<ImportedSeriesKey> = compareBy<ImportedSeriesKey, ImportedSourceKey>(sourceKeyOrder) { it.source }.thenBy { it.key }
