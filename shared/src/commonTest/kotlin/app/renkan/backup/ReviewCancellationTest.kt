package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** One series can hold nearly every record of a file, so checking only between series would not stop. */
class ReviewCancellationTest {

    private class Stopped : Exception()

    private suspend fun snapshot(chapters: Int) = decoded {
        series(1, "a") { repeat(chapters) { chapter("${it * 7919 % chapters}") }; repeat(chapters) { number -> message(104) { text(1, "$number"); varint(2, 5) } } }
    }.snapshot

    private fun review(snapshot: ImportSnapshot, ensureActive: () -> Unit) = MappingReview(snapshot, LossCounter(), emptyList(), ensureActive).report()

    @Test
    fun theReviewOfOneLongSeriesStopsSoonWhereverItIsCancelled() = decoding {
        val snapshot = snapshot(2_000)
        var checks = 0
        review(snapshot) { checks++ }
        assertTrue(checks > 2_000, "Checked $checks times")
        for (stopAt in listOf(1, checks / 4, checks / 2, checks - 1)) {
            var calls = 0
            assertFailsWith<Stopped> { review(snapshot) { if (++calls >= stopAt) throw Stopped() } }
            assertEquals(stopAt, calls)
        }
    }
}
