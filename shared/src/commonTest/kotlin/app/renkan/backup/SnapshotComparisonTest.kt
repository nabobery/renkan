package app.renkan.backup

import app.renkan.backup.RecordIdentity.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SnapshotComparisonTest {

    private suspend fun snapshot(fields: Fields) = decoded(AndroidBackupApp.Komikku, fields = fields).snapshot

    @Test
    fun equalRecordsInAnotherOrderDoNotDiffer() = decoding {
        val before = snapshot { series(1, "a") { chapter("x"); chapter("y") }; series(2, "a") }
        val after = snapshot { series(2, "a"); series(1, "a") { chapter("y"); chapter("x") } }
        assertEquals(SnapshotComparison(emptyList(), emptyList(), savedSearchesDiffer = false, feedsDiffer = false), compareSnapshots(before, after))
    }

    @Test
    fun labelsHistoryAndChangeTimesAreComparedSeparately() = decoding {
        val before = snapshot {
            source(1, "Komga")
            series(1, "a") { varint(107, 5); varint(109, 1); chapter("x") { varint(11, 5); varint(4, 0) }; message(104) { text(1, "x"); varint(2, 9) } }
        }
        val after = snapshot {
            source(1, null)
            series(1, "a") { varint(109, 2); chapter("x") { varint(11, 6) }; message(104) { text(1, "x"); varint(2, 8) } }
        }
        val key = seriesKey(1, "a")
        assertEquals(
            listOf(
                FieldDifference(Source(numbered(1)), "name"),
                FieldDifference(Series(key), "membershipChangedAt"),
                FieldDifference(Series(key), "version"),
                FieldDifference(Chapter(key, "x"), "isRead"),
                FieldDifference(Chapter(key, "x"), "changedAt"),
                FieldDifference(History(key, "x"), "lastReadAt"),
            ),
            compareSnapshots(before, after).differences,
        )
    }

    @Test
    fun recordsOnOneSideOnlyAreListed() = decoding {
        val before = snapshot { category("Gone"); series(1, "a") { chapter("x") }; series(1, "gone") { chapter("z") } }
        val after = snapshot { series(1, "a") { chapter("y") } }
        val key = seriesKey(1, "a")
        assertEquals(
            listOf(
                FieldDifference(Category("Gone"), null),
                FieldDifference(Chapter(key, "x"), null),
                FieldDifference(Chapter(key, "y"), null),
                FieldDifference(Series(seriesKey(1, "gone")), null),
            ),
            compareSnapshots(before, after).differences,
        )
    }

    @Test
    fun collisionsAreListedAndNeverPaired() = decoding {
        val before = snapshot {
            series(1, "twice") { text(3, "One") }
            series(1, "twice") { text(3, "Two") }
            series(1, "a") { chapter("x") { varint(4, 1) }; chapter("x"); chapter("y") }
        }
        val after = snapshot { series(1, "twice"); series(1, "a") { chapter("x"); chapter("y") { varint(5, 1) } } }
        val comparison = compareSnapshots(before, after)
        assertEquals(listOf(Series(seriesKey(1, "twice")), Chapter(seriesKey(1, "a"), "x")), comparison.notCompared)
        assertEquals(listOf(FieldDifference(Chapter(seriesKey(1, "a"), "y"), "isBookmarked")), comparison.differences)
        assertTrue(compareSnapshots(before, before).notCompared.isNotEmpty())
    }

    @Test
    fun categoriesThatShareAnOrderAreNotCompared() = decoding {
        val clear = snapshot { category("Reading", order = 1); category("Private", order = 7); category("Fine", order = 8) }
        val shared = snapshot { category("Reading", order = 7); category("Private", order = 7) { varint(900, 1) }; category("Fine", order = 8) }
        for ((before, after) in listOf(clear to shared, shared to clear)) {
            val comparison = compareSnapshots(before, after)
            assertEquals(listOf<RecordIdentity>(Category("Reading"), Category("Private")), comparison.notCompared)
            assertEquals(emptyList(), comparison.differences)
        }
    }

    @Test
    fun theOrderOfHistoryAndReferencesDoesNotDiffer() = decoding {
        fun history(key: String): Fields = { message(104) { text(1, key); varint(2, 5) } }
        val before = snapshot { series(1, "a") { history("x")(); history("y")(); varint(17, 1); varint(17, 2); text(108, "A"); text(108, "B") } }
        val after = snapshot { series(1, "a") { history("y")(); history("x")(); varint(17, 2); varint(17, 1); text(108, "B"); text(108, "A") } }
        assertEquals(listOf("y", "x"), after.series.single().history.map { it.chapterKey })
        assertEquals(listOf("B", "A"), after.series.single().excludedTranslators)
        assertEquals(emptyList(), compareSnapshots(before, after).differences)
    }

    @Test
    fun changedReferencesDiffer() = decoding {
        suspend fun library(order: Long, translator: String) = snapshot { series(1, "a") { varint(17, 1); varint(17, order); text(108, "A"); text(108, translator) } }
        val before = library(2, "B")
        val key = seriesKey(1, "a")
        assertEquals(listOf(FieldDifference(Series(key), "categoryOrders")), compareSnapshots(before, library(3, "B")).differences)
        assertEquals(listOf(FieldDifference(Series(key), "excludedTranslators")), compareSnapshots(before, library(2, "C")).differences)
    }
}
