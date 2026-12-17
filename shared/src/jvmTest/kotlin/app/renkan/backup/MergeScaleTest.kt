package app.renkan.backup

import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.StoredBaseline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MergeScaleTest {
    /** Counts every look at a stored category. */
    private class Watched(private val rows: List<StoredBaseline>) : AbstractList<StoredBaseline>() {
        var looks = 0L
        override val size get() = rows.size
        override fun get(index: Int) = rows[index].also { looks++ }
    }

    private fun spelling(at: Int) = "abcdefghijklmn".mapIndexed { bit, c -> if (at and (1 shl bit) != 0) c.uppercaseChar() else c }.joinToString("")

    @Test
    fun matchingOneOfManySpellingsLooksAtAFewOfThem() {
        val looks = listOf(1_000, 4_000).map { count ->
            val baselines = Watched((0 until count).map { baseline("$it", null, spelling(it + 1)) })
            val stored = StoredCategories(emptyList(), baselines, ensureActive = {})
            baselines.looks = 0
            for (at in 0 until count) assertTrue(stored.match(spelling(at)).hasSimilar)
            baselines.looks.toDouble() / count
        }
        println("looks at a stored category for each of 1,000 and 4,000 names: $looks")
        // Four searches by halves and the match itself. A walk through the spellings would take as many looks as there are.
        assertTrue(looks.all { it <= 4 * 13 + 1 }, "$looks")
        assertTrue(looks[1] - looks[0] <= 4 * 2 + 1, "$looks")
    }

    @Test
    fun manySpellingsOfOneNameDoNotMultiply() = decoding {
        val count = 10_000
        val contents = komikku { for (at in 0 until count) category(spelling(at), at.toLong()) }
        val library = FakeLibrary(baselines = (0 until count).map { baseline("$it", null, spelling(it + 1)) })
        val plan = MergePlan(contents.compareWith(library), consenting(K))
        assertEquals(mapOf(MergeOutcome.KeptLocal to count - 1, MergeOutcome.NeedsChoice to 1), plan.of(ImportRecord.Category))
    }
}
