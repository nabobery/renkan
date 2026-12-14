package app.renkan.library

/**
 * Orders page names the way a reader counts pages: `1.png`, `2.png`, `10.png`.
 *
 * Runs of ASCII digits compare by numeric value, so leading zeros are ignored and runs of any
 * length compare without overflow. Other characters compare one at a time, ignoring letter case.
 * Names that are equal under these rules compare as `0`, so a stable sort such as
 * [sortedWith] keeps them in their original order. Unicode normalization of composed and
 * decomposed spellings is not applied.
 */
object NaturalPageOrder : Comparator<String> {

    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isAsciiDigit() && b[j].isAsciiDigit()) {
                val endA = a.digitRunEnd(i)
                val endB = b.digitRunEnd(j)
                val byValue = compareDigitRuns(a, i, endA, b, j, endB)
                if (byValue != 0) return byValue
                i = endA
                j = endB
            } else {
                val byCharacter = a[i].foldCase().compareTo(b[j].foldCase())
                if (byCharacter != 0) return byCharacter
                i++
                j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }

    private fun compareDigitRuns(a: String, startA: Int, endA: Int, b: String, startB: Int, endB: Int): Int {
        val firstA = a.firstSignificantDigit(startA, endA)
        val firstB = b.firstSignificantDigit(startB, endB)
        val byLength = (endA - firstA).compareTo(endB - firstB)
        if (byLength != 0) return byLength
        for (offset in 0 until endA - firstA) {
            val byDigit = a[firstA + offset].compareTo(b[firstB + offset])
            if (byDigit != 0) return byDigit
        }
        return 0
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

    private fun Char.foldCase(): Char = uppercaseChar().lowercaseChar()

    private fun String.digitRunEnd(start: Int): Int {
        var end = start
        while (end < length && this[end].isAsciiDigit()) end++
        return end
    }

    private fun String.firstSignificantDigit(start: Int, end: Int): Int {
        var first = start
        while (first < end && this[first] == '0') first++
        return first
    }
}
