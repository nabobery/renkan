package app.renkan.capacity

import app.renkan.backup.BackupDecoding
import app.renkan.backup.BackupLimits
import app.renkan.backup.CompressedBackup
import app.renkan.backup.ImportSnapshot
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Checks that a generated library holds what it says, is reproducible, and stays inside the backup limits. */
class CapacityShapesTest {

    private fun bytes(spec: CapacitySpec): ByteArray = ByteArrayOutputStream().also { writeCapacityBackup(spec, it) }.toByteArray()

    private fun decoded(spec: CapacitySpec): ImportSnapshot = runBlocking {
        val backup = bytes(spec)
        val result = CompressedBackup(BackupLimits()).decode { backup.inputStream() }
        assertIs<BackupDecoding.Decoded>(result, "Not decoded: $result")
        result.snapshot
    }

    private fun counts(snapshot: ImportSnapshot) = ExpectedCounts(
        titles = snapshot.series.size,
        chapters = snapshot.series.sumOf { it.chapters.size },
        history = snapshot.series.sumOf { it.history.size },
        categories = snapshot.categories.size,
        assignments = snapshot.series.sumOf { it.categoryOrders.size },
        searches = snapshot.savedSearches.size,
    )

    @Test
    fun chapterCountCannotOverflow() {
        assertFailsWith<IllegalArgumentException> { CapacitySpec(Shape.Uniform, Int.MAX_VALUE, 1, overBy = 1) }
    }

    @Test
    fun skewTailStaysNonIncreasingWithExactTotal() {
        val sizes = decoded(CapacitySpec(Shape.Skew, 1_000, 1)).series.map { it.chapters.size }
        assertEquals(500, sizes.first())
        assertEquals(1_000, sizes.sum())
        assertTrue(sizes.zipWithNext().all { (a, b) -> a >= b }, "$sizes")
    }

    @Test
    fun everyShapeHoldsTheCountsItWasGiven() {
        for (spec in Shape.entries.map { shape -> CapacitySpec(shape, 1_000, seed = 1) }) {
            val found = counts(decoded(spec))
            assertEquals(expectedCounts(spec), found, "$spec")
            assertEquals(spec.written, found.chapters, "$spec")
        }
    }

    @Test
    fun anExtraChapterIsCounted() {
        val spec = CapacitySpec(Shape.Uniform, 1_000, seed = 1, overBy = 1)
        val found = counts(decoded(spec))
        assertEquals(expectedCounts(spec), found)
        assertEquals(1_001, found.chapters)
    }

    @Test
    fun theSameSeedWritesTheSameBytes() {
        for (shape in Shape.entries) {
            val spec = CapacitySpec(shape, 1_000, seed = 7)
            assertTrue(bytes(spec).contentEquals(bytes(spec)), "$shape")
        }
        assertNotEquals(
            CapacitySpec(Shape.Uniform, 1_000, seed = 7).let(::bytes).toList(),
            CapacitySpec(Shape.Uniform, 1_000, seed = 8).let(::bytes).toList(),
        )
    }

    @Test
    fun theLargestTitleStaysInsideWhatOneSeriesMayHold() {
        val spec = CapacitySpec(Shape.LargestTitle, 20_000, seed = 3)
        val snapshot = decoded(spec)
        assertEquals(1, snapshot.series.size)
        assertEquals(ExpectedCounts(1, 20_000, 0, 0, 0, 0), counts(snapshot))
    }

    @Test
    fun wideTextStaysInsideWhatOneTextMayHold() {
        val spec = CapacitySpec(Shape.WideText, 1_000, seed = 3)
        val snapshot = decoded(spec)
        assertTrue(snapshot.series.any { series -> (series.description?.length ?: 0) > 0 && 'あ' in series.title.value })
        val descriptions = snapshot.series.map { assertNotNull(it.description) }
        assertTrue(descriptions.all { 'あ' in it && it.encodeToByteArray().size > it.length }, "descriptions are not multibyte")
        assertTrue(descriptions.all { it.encodeToByteArray().size <= BackupLimits().maxTextBytes })
    }
}
