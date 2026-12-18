package app.renkan.capacity

import app.renkan.backup.BackupDecoding
import app.renkan.backup.BackupLimits
import app.renkan.backup.CompressedBackup
import app.renkan.backup.ImportSnapshot
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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
    fun everyShapeHoldsTheCountsItWasGiven() {
        for (spec in Shape.entries.map { shape -> CapacitySpec(shape, 1_000, seed = 1) }) {
            assertEquals(expectedCounts(spec), counts(decoded(spec)), "$spec")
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
        assertTrue(snapshot.series.all { series -> (series.description?.length ?: 0) * 2 <= BackupLimits().maxTextBytes })
    }
}
