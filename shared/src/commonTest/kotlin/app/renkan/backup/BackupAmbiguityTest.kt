package app.renkan.backup

import app.renkan.backup.BlockReason.AmbiguousCategory
import app.renkan.backup.BlockReason.MergesBlockedSeries
import app.renkan.backup.BlockReason.MissingCategory
import app.renkan.backup.BlockReason.SameSeriesKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

class BackupAmbiguityTest {

    private val nothing = BlockedRecords(emptyMap(), emptyMap(), emptyMap(), emptySet())

    @Test
    fun identicalAndContradictoryChaptersAreKeptAndFlaggedAlike() = decoding {
        for (secondIsRead in listOf(0L, 1L)) {
            val result = decoded {
                series(1, "s") {
                    chapter("twice") { varint(4, 0) }
                    chapter("once") { varint(4, 1) }
                    chapter("twice") { varint(4, secondIsRead) }
                    message(104) { text(1, "twice"); varint(2, 5) }
                    message(104) { text(1, "once"); varint(2, 5) }
                }
                series(2, "s") { chapter("twice") }
            }
            val chapters = result.snapshot.series[0].chapters
            assertEquals(listOf("twice" to false, "once" to true, "twice" to (secondIsRead == 1L)), chapters.map { it.key to it.isRead.value })
            assertEquals(listOf<Ambiguity>(Ambiguity.Chapters(0, "twice", listOf(0, 2))), result.report.ambiguities)
            assertEquals(nothing.copy(chapters = mapOf(0 to setOf(0, 2)), history = mapOf(0 to setOf(0))), result.report.blocked)
            assertTrue(BackupLoss(BackupGroup.Chapters, "key", LossReason.AmbiguousIdentity, 2) in result.report.losses)
        }
    }

    @Test
    fun aRepeatedSeriesBlocksEveryCopyAndEntriesThatMergeIt() = decoding {
        val result = decoded {
            series(1, "twice") { chapter("a") }
            series(1, "free")
            series(1, "twice") { chapter("b") }
            series(6969, "merged") {
                message(600) { listOf(1, 2, 3, 4, 5).forEach { varint(it, 0) }; text(6, "merged"); text(7, "twice"); varint(8, 1) }
            }
            series(2, "twice")
        }
        assertEquals(listOf("a"), result.snapshot.series[0].chapters.map { it.key })
        assertEquals(listOf("b"), result.snapshot.series[2].chapters.map { it.key })
        assertEquals(listOf<Ambiguity>(Ambiguity.Series(seriesKey(1, "twice"), listOf(0, 2))), result.report.ambiguities)
        assertEquals(
            nothing.copy(series = mapOf(0 to setOf(SameSeriesKey), 2 to setOf(SameSeriesKey), 3 to setOf(MergesBlockedSeries))),
            result.report.blocked,
        )
    }

    @Test
    fun samePathsAcrossSourcesAndSameNumbersUnderOtherKeysAreDistinct() = decoding {
        val result = decoded {
            for (source in listOf(0L, 11L, 12L)) {
                series(source, "/same") {
                    chapter("a", "Ch. 42") { text(3, "A"); float(9, 42f) }
                    chapter("b", "Ch. 42") { text(3, "B"); float(9, 42f) }
                }
            }
        }
        assertEquals(emptyList(), result.report.ambiguities)
        assertEquals(nothing, result.report.blocked)
        assertEquals(listOf("A", "B"), result.snapshot.series[2].chapters.map { it.translation })
    }

    @Test
    fun aSeriesIsBlockedWhenItsCategoryMayOrMayNotBeHidden() = decoding {
        val result = decoded {
            category("Open", order = 1)
            category("Private", order = 1) { varint(900, 1) }
            category("Name", order = 2)
            category("Name", order = 3) { varint(900, 1) }
            category("Fine", order = 4)
            series(1, "order") { varint(17, 1) }
            series(1, "name") { varint(17, 3) }
            series(1, "fine") { varint(17, 4) }
            series(1, "both") { varint(17, 4); varint(17, 2) }
        }
        assertEquals(
            listOf(Ambiguity.CategoryOrder(1, listOf(0, 1)), Ambiguity.CategoryName("Name", listOf(2, 3))),
            result.report.ambiguities,
        )
        assertEquals(
            BlockedRecords(listOf(0, 1, 3).associateWith { setOf(AmbiguousCategory) }, emptyMap(), emptyMap(), setOf(0, 1, 2, 3)),
            result.report.blocked,
        )
    }

    @Test
    fun aSeriesIsBlockedWhenAnyCategoryItNamesIsMissing() = decoding {
        val result = decoded {
            category("First")
            category("Private", order = 1) { varint(900, 1) }
            series(1, "zero") { varint(17, 0) }
            series(1, "missing") { varint(17, 9) }
            series(1, "mixed") { varint(17, 0); varint(17, 9) }
            series(1, "none")
            series(1, "outside") { varint(100, 0) }
            series(1, "outside missing") { varint(100, 0); varint(17, 8) }
            series(6969, "merged") {
                message(600) { listOf(1, 2, 3, 4, 5).forEach { varint(it, 0) }; text(6, "merged"); text(7, "missing"); varint(8, 1) }
            }
        }
        assertEquals(listOf(listOf(0L), listOf(9L), listOf(0L, 9L), emptyList(), emptyList(), listOf(8L), emptyList()), result.snapshot.series.map { it.categoryOrders })
        assertEquals(
            nothing.copy(series = listOf(1, 2, 5).associateWith { setOf(MissingCategory) } + (6 to setOf(MergesBlockedSeries))),
            result.report.blocked,
        )
        assertTrue(BackupLoss(BackupGroup.Series, "categories", LossReason.DanglingReference, 3) in result.report.losses)
        assertEquals(emptyList(), result.report.ambiguities)
    }

    @Test
    fun withoutCategoriesInTheFileEveryReferenceIsMissing() = decoding {
        val result = decoded {
            series(1, "zero") { varint(17, 0) }
            series(1, "none")
        }
        assertEquals(nothing.copy(series = mapOf(0 to setOf(MissingCategory))), result.report.blocked)
    }

    @Test
    fun entriesThatMergeABlockedEntryAreBlockedToo() = decoding {
        val merge = { member: String, source: Long -> { w: app.renkan.catalog.ProtoWriter -> w.message(600) { listOf(1, 2, 3, 4, 5).forEach { varint(it, 0) }; text(6, "m"); text(7, member); varint(8, source) } } }
        val result = decoded {
            series(6969, "outer") { merge("inner", 6969)(this) }
            series(6969, "inner") { merge("missing", 1)(this) }
            series(1, "missing") { varint(17, 9) }
            series(6969, "free") { merge("absent", 1)(this) }
        }
        assertEquals(
            nothing.copy(series = mapOf(0 to setOf(MergesBlockedSeries), 1 to setOf(MergesBlockedSeries), 2 to setOf(MissingCategory))),
            result.report.blocked,
        )
        assertTrue(BackupLoss(BackupGroup.MergedSeries, "member", LossReason.DanglingReference, 1) in result.report.losses)
    }

    @Test
    fun severalHistoryRecordsOfOneChapterBlockOnlyItsHistory() = decoding {
        val result = decoded {
            series(1, "s") {
                chapter("a")
                chapter("b")
                message(104) { text(1, "a"); varint(2, 5) }
                message(104) { text(1, "b"); varint(2, 5) }
                message(104) { text(1, "a"); varint(2, 6) }
            }
        }
        assertEquals(listOf(5L, 5L, 6L), result.snapshot.series.single().history.map { it.lastReadAt.raw })
        assertEquals(listOf<Ambiguity>(Ambiguity.History(0, "a", listOf(0, 2))), result.report.ambiguities)
        assertEquals(nothing.copy(history = mapOf(0 to setOf(0, 2))), result.report.blocked)
    }

    @Test
    fun aSourceListedTwiceHasNoChosenLabel() = decoding {
        val result = decoded {
            source(5, "One")
            source(5, "Two")
            series(5, "s")
        }
        assertEquals(listOf<Ambiguity>(Ambiguity.Source(numbered(5), listOf(0, 1))), result.report.ambiguities)
        assertEquals(nothing, result.report.blocked)
        assertEquals(listOf(SourceLabel(numbered(5), "5", SourceLabel.Origin.ExactId)), result.snapshot.sourceLabels())
    }

    @Test
    fun oneLargeGroupOfDuplicatesIsOneAmbiguity() = decoding {
        val result = decoded { series(1, "s") { repeat(50_000) { chapter("same") } } }
        assertEquals((0 until 50_000).toList(), result.report.ambiguities.single().positions)
        assertEquals(mapOf(0 to (0 until 50_000).toSet()), result.report.blocked.chapters)
    }

    /** Hashing the second set would compare every key with every other, hundreds of times slower than the first. */
    @Test
    fun keysWithOneHashTakeAboutAsLongAsOthers() = decoding {
        val ordinary = keys("Aa", "Bb")
        val colliding = keys("Aa", "BB")
        assertTrue(ordinary.map { it.hashCode() }.toSet().size > ordinary.size / 2)
        assertEquals(1, colliding.map { it.hashCode() }.toSet().size)
        val usual = measureTime { reviewAndCompare(ordinary) }
        val elapsed = measureTime { reviewAndCompare(colliding) }
        println("Keys with one hash: $elapsed, others: $usual")
        assertTrue(elapsed < usual * 10, "$elapsed instead of $usual")
    }

    private fun keys(zero: String, one: String) = List(20_000) { number -> (0 until 16).joinToString("") { if (number shr it and 1 == 0) zero else one } }

    private suspend fun reviewAndCompare(keys: List<String>) {
        val result = decoded {
            keys.forEach { key ->
                series(1, key) { message(600) { listOf(1, 2, 3, 4, 5).forEach { varint(it, 0) }; text(6, "m"); text(7, key); varint(8, 1) } }
            }
            series(1, keys.last())
        }
        assertEquals(listOf(keys.lastIndex, keys.size), result.report.ambiguities.single().positions)
        val comparison = compareSnapshots(result.snapshot, result.snapshot)
        assertEquals(emptyList(), comparison.differences)
        assertEquals(listOf<RecordIdentity>(RecordIdentity.Series(seriesKey(1, keys.last()))), comparison.notCompared)
    }
}
