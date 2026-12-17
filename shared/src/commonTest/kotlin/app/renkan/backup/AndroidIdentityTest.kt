package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Keys the library could not store, by the rule of [isUsableIdentity]. */
class AndroidIdentityTest {

    private val unusable = listOf("", " \n", "\u0000", "a\u0000b")

    private fun history(key: String): Fields = { message(104) { text(1, key); varint(2, 5) } }

    private fun merge(member: String, merged: String = "merged"): Fields = {
        message(600) { (1..5).forEach { varint(it, 0) }; text(6, merged); text(7, member); varint(8, 1) }
    }

    @Test
    fun aSeriesWithoutAUsableKeyIsBlockedWithWhatMergesIt() = decoding {
        unusable.forEach { key ->
            val (snapshot, report) = decoded {
                series(1, key) { chapter("x") }
                series(0, "merged") { merge(key)() }
                series(1, "fine") { chapter("x") }
            }
            assertEquals(setOf(0, 1), report.blocked.series.keys)
            assertTrue(BlockReason.InvalidIdentity in report.blocked.series.getValue(0))
            assertTrue(BlockReason.MergesBlockedSeries in report.blocked.series.getValue(1))
            assertEquals(key, snapshot.series[0].key.key, "the stored key is kept")
            assertNotEquals(0, report.losses.filter { it.group == BackupGroup.Series && it.field == "key" }.sumOf { it.count })
        }
    }

    @Test
    fun aChapterWithoutAUsableKeyTakesOnlyItsHistory() = decoding {
        unusable.forEach { key ->
            val (snapshot, report) = decoded {
                series(1, "a") { chapter(key); chapter("fine"); history(key)(); history("fine")() }
            }
            assertEquals(emptyMap(), report.blocked.series)
            assertEquals(mapOf(0 to setOf(0)), report.blocked.chapters)
            assertEquals(mapOf(0 to setOf(0)), report.blocked.history)
            assertEquals(key, snapshot.series.single().chapters.first().key)
        }
    }

    @Test
    fun historyWithoutAUsableKeyIsBlockedWithoutAChapter() = decoding {
        unusable.forEach { key ->
            val report = decoded { series(1, "a") { history(key)() } }.report
            assertEquals(mapOf(0 to setOf(0)), report.blocked.history)
        }
    }

    @Test
    fun aMergeWithoutAUsableKeyBlocksTheEntryThatHoldsIt() = decoding {
        unusable.forEach { key ->
            for (fields in listOf(merge(key), merge("fine", merged = key))) {
                val report = decoded { series(0, "holder") { fields() }; series(1, "fine") }.report
                assertEquals(setOf(0), report.blocked.series.keys)
            }
        }
    }

    @Test
    fun aMergeSpreadsTheBlockToEntriesAboveIt() = decoding {
        val report = decoded { series(1, " ") ; series(1, "one") { merge(" ")() }; series(0, "two") { merge("one")() }; series(1, "other") }.report
        assertEquals(setOf(0, 1, 2), report.blocked.series.keys)
        assertEquals(setOf(BlockReason.MergesBlockedSeries), report.blocked.series.getValue(2))
    }

    /** The library can't hold such a category, so leaving it out could show what it hid. */
    @Test
    fun aCategoryWithoutAUsableNameBlocksWhatIsFiledUnderIt() = decoding {
        unusable.forEach { name ->
            val report = decoded { category(name, 1); category("Open", 2); series(1, "a") { varint(17, 1); varint(17, 2) }; series(1, "b") { varint(17, 2) } }.report
            assertEquals(setOf(0), report.blocked.categories)
            assertEquals(mapOf(0 to setOf(BlockReason.InvalidIdentity)), report.blocked.series)
            assertTrue(report.losses.any { it.group == BackupGroup.Categories && it.field == "name" && it.count == 1 })
        }
    }

    @Test
    fun keysAreNeitherTrimmedNorFolded() = decoding {
        val report = decoded { listOf("a", " a", "a ", "A", "e\u0301", "\u00E9").forEach { series(1, it) { chapter("x"); chapter("X"); chapter(" x") } } }.report
        assertEquals(BlockedRecords(emptyMap(), emptyMap(), emptyMap(), emptySet()), report.blocked)
        assertEquals(emptyList(), report.ambiguities)
    }
}
