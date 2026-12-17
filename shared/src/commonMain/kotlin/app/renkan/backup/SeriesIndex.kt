package app.renkan.backup

import app.renkan.backup.BackupProblem.TooManySeries

/**
 * The distinct titles read so far, at most [limit]. It is sorted and compares whole keys, so titles are
 * counted exactly and no choice of keys makes it slow, which a hash table can't promise.
 */
internal class SeriesIndex(private val limit: Int) {

    /** Sorted blocks in order. Only a new index has an empty one. */
    private val blocks = arrayListOf(ArrayList<ImportedSeriesKey>())
    private var size = 0

    /** The one key kept for this title. Refuses a new title over the limit before keeping it. */
    fun keyOf(source: String, manga: String): ImportedSeriesKey {
        var low = 0
        var high = blocks.lastIndex
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (compare(blocks[middle].first(), source, manga) <= 0) low = middle else high = middle - 1
        }
        val block = blocks[low]
        val found = block.binarySearch { compare(it, source, manga) }
        if (found >= 0) return block[found]
        if (size == limit) reject(TooManySeries(limit))
        size++
        val key = ImportedSeriesKey(ImportedSourceKey.Scoped(source), manga)
        block.add(-found - 1, key)
        if (block.size == BLOCK_SIZE) {
            val half = block.subList(BLOCK_SIZE / 2, BLOCK_SIZE)
            blocks.add(low + 1, ArrayList(half))
            half.clear()
        }
        return key
    }

    private fun compare(key: ImportedSeriesKey, source: String, manga: String): Int {
        val order = key.source.exactText.compareTo(source)
        return if (order != 0) order else key.key.compareTo(manga)
    }

    private companion object {
        const val BLOCK_SIZE = 512
    }
}
