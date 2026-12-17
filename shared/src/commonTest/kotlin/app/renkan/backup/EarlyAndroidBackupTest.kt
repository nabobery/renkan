package app.renkan.backup

import app.renkan.backup.AndroidBackupApp.Komikku
import app.renkan.backup.AndroidBackupApp.Mihon
import app.renkan.backup.BackupProblem.*
import app.renkan.backup.BlockReason.AmbiguousCategory
import app.renkan.backup.BlockReason.MergesBlockedSeries
import app.renkan.backup.BlockReason.MissingCategory
import app.renkan.backup.BlockReason.SameSeriesKey
import app.renkan.catalog.ProtoWriter
import app.renkan.catalog.proto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Source labels under field 100 and history under series field 102, whose own fields start at 0. */
class EarlyAndroidBackupTest {

    private class Extra(val name: String, val atRoot: Fields = {}, val inSeries: Fields = {}, val unused: UnusedField? = null)

    /** Fields that select Komikku's layout, except beside an early record. Early apps used most of these numbers too. */
    private val sharedFields = listOf(
        Extra("hidden category", atRoot = { category("a") { varint(900, 1) } }),
        Extra("visible category", atRoot = { category("a") { varint(900, 0) } }),
        Extra("saved search", atRoot = { message(600) { text(1, "a") } }),
        Extra("feed", atRoot = { message(610) {} }),
        Extra("merged", inSeries = { merge(8, "member") }),
        Extra("gallery metadata", inSeries = { message(601) {} }),
        Extra("own status", inSeries = { varint(602, 1) }),
        Extra("own cover", inSeries = { text(603, "https://example.org/own") }),
        Extra("own title", inSeries = { text(800, "b") }),
        Extra("own artist", inSeries = { text(801, "b") }),
        Extra("own author", inSeries = { text(802, "b") }),
        Extra("own description", inSeries = { text(804, "b") }),
        Extra("own genre", inSeries = { text(805, "b") }),
    )

    private val syncFields = listOf(
        Extra("series change time", inSeries = { varint(106, 1) }, unused = UnusedField(BackupGroup.Series, "106", 1)),
        Extra("series version", inSeries = { varint(109, 1) }, unused = UnusedField(BackupGroup.Series, "109", 1)),
        Extra("chapter change time", inSeries = { chapter("c") { varint(11, 1) } }, unused = UnusedField(BackupGroup.Chapters, "11", 1)),
        Extra("chapter version", inSeries = { chapter("c") { varint(12, 1) } }, unused = UnusedField(BackupGroup.Chapters, "12", 1)),
    )

    private val nextUpdate = Extra("next update", inSeries = { varint(113, 1) }, unused = UnusedField(BackupGroup.Series, "113", 1))

    private val nothingBlocked = BlockedRecords(emptyMap(), emptyMap(), emptyMap(), emptySet())

    private fun ProtoWriter.merge(source: Long, key: String) = message(600) {
        listOf(1, 2, 3, 4, 5).forEach { varint(it, 0) }
        text(6, "merged")
        text(7, key)
        varint(8, source)
    }

    private fun milliseconds(value: Long) = ImportedTime(value, TimeUnit.EpochMilliseconds)

    private fun early(vararg extras: Extra) = earlyFiles(atRoot = { extras.forEach { it.atRoot(this) } }, inSeries = { extras.forEach { it.inSeries(this) } })

    private fun modern(vararg extras: Extra): Fields = {
        extras.forEach { it.atRoot(this) }
        series(7, "s") { extras.forEach { it.inSeries(this) } }
    }

    /** Decodes each file and checks that the place of the early record changes nothing. */
    private suspend fun Map<String, Fields>.decodedAlike(app: AndroidBackupApp? = null): List<BackupDecoding.Decoded> {
        val results = mapValues { (_, fields) -> decoded(app, fields = fields) }
        assertEquals(results["label first"], results["label last"])
        assertEquals(results["history first"], results["history last"])
        return results.values.toList()
    }

    @Test
    fun labelsAndHistoryAreReadWhereverTheyStand() = decoding {
        val label = listOf(ImportedSource(numbered(7), "Old"))
        val history = listOf(ImportedHistory("c", milliseconds(5), Stated(0, false)))
        earlyFiles(inSeries = { chapter("c") }).forEach { (place, fields) ->
            val result = decoded(fields = fields)
            assertTrue(result.snapshot.hasEarlyRecords, place)
            assertNull(result.snapshot.app, place)
            assertEquals(if ("label" in place) label else emptyList(), result.snapshot.sources, place)
            assertEquals(if ("history" in place) history else emptyList(), result.snapshot.series.single().history, place)
            assertEquals(emptyList(), result.report.losses, place)
            assertEquals(nothingBlocked, result.report.blocked, place)
        }
        val modern = decoded { source(7, "Old"); series(7, "s") { chapter("c"); message(104) { text(1, "c"); varint(2, 5) } } }.snapshot
        assertFalse(modern.hasEarlyRecords)
        assertEquals(label, modern.sources)
        assertEquals(history, modern.series.single().history)
    }

    @Test
    fun aNamedAppIsTheLayoutAndLeavesTheEarlyRecordsNoted() = decoding {
        AndroidBackupApp.entries.forEach { app ->
            early().decodedAlike(app).forEach {
                assertEquals(app, it.snapshot.app)
                assertTrue(it.snapshot.hasEarlyRecords)
            }
        }
    }

    @Test
    fun sharedFieldsNameNoAppBesideAnEarlyRecord() = decoding {
        sharedFields.forEach { shared ->
            assertEquals(Komikku, decoded(fields = modern(shared)).snapshot.app, shared.name)
            assertFalse(decoded(fields = modern(shared)).snapshot.hasEarlyRecords, shared.name)
            early(shared).decodedAlike().forEach { assertNull(it.snapshot.app, shared.name) }
            early(shared).decodedAlike(Komikku).forEach { assertEquals(Komikku, it.snapshot.app, shared.name) }
            early(shared).values.forEach { assertEquals(AppContradicted, problem(proto(it), Mihon), shared.name) }
        }
    }

    @Test
    fun valuesOfSharedFieldsAreKeptWithoutAnApp() = decoding {
        early(*sharedFields.filter { it.name != "visible category" }.toTypedArray()).decodedAlike().forEach { result ->
            val snapshot = result.snapshot
            assertNull(snapshot.app)
            assertEquals(Stated(true, true), snapshot.categories.single().isHidden)
            assertEquals("a", snapshot.savedSearches.single().name)
            assertEquals(1, snapshot.feeds.size)
            val series = snapshot.series.single()
            assertEquals(listOf(seriesKey(8, "member")), series.mergedSeries.map { it.member })
            assertEquals(ImportedCustomDetails("b", "b", "b", "b", listOf("b"), Stated(1, true), "https://example.org/own"), series.customDetails)
            assertTrue(BackupLoss(BackupGroup.Series, "galleryMetadata", LossReason.NotImported, 1) in result.report.losses)
        }
    }

    @Test
    fun nextUpdateNamesNoAppBesideAnEarlyRecord() = decoding {
        assertEquals(Mihon, decoded(fields = modern(nextUpdate)).snapshot.app)
        early(nextUpdate).decodedAlike().forEach {
            assertNull(it.snapshot.app)
            assertEquals(Stated(milliseconds(1), true), it.snapshot.series.single().nextUpdateAt)
            assertEquals(emptyList(), it.report.unusedFields)
        }
        for ((app, unused) in listOf(Mihon to emptyList<UnusedField>(), Komikku to listOfNotNull(nextUpdate.unused))) {
            early(nextUpdate).decodedAlike(app).forEach {
                assertEquals(app, it.snapshot.app)
                assertEquals(Stated(milliseconds(1), true), it.snapshot.series.single().nextUpdateAt)
                assertEquals(unused, it.report.unusedFields)
                assertTrue(it.report.losses.none { loss -> loss.field == "113" })
            }
        }
        early(nextUpdate, sharedFields.first()).decodedAlike().forEach { assertNull(it.snapshot.app) }
    }

    @Test
    fun syncFieldsStillAskBesideAnEarlyRecord() = decoding {
        syncFields.forEach { sync ->
            early(sync).forEach { (place, fields) ->
                assertEquals(setOf(Mihon, Komikku), assertIs<BackupDecoding.SourceAppNeeded>(decode(proto(fields)), "${sync.name}, $place").choices)
            }
            early(sync).decodedAlike(Mihon).zip(early(sync).decodedAlike(Komikku)).forEach { (mihon, komikku) ->
                assertEquals(listOfNotNull(sync.unused), mihon.report.unusedFields, sync.name)
                assertEquals(emptyList(), komikku.report.unusedFields, sync.name)
                assertEquals(komikku.report.losses, mihon.report.losses, sync.name)
                assertEquals(komikku.snapshot.series, mihon.snapshot.series, sync.name)
            }
        }
    }

    /** Whoever asks the person can offer exactly the choices, and each of them decodes. */
    @Test
    fun onlyAppsThatCanDecodeTheFileAreOffered() = decoding {
        var asked = 0
        for (sync in syncFields) {
            for (shared in sharedFields + null) {
                for (update in listOf(null, nextUpdate)) {
                    val extras = listOfNotNull(sync, shared, update).toTypedArray()
                    for ((place, fields) in early(*extras) + ("modern" to modern(*extras))) {
                        val name = "${extras.joinToString { it.name }}, $place"
                        val bytes = proto(fields)
                        val result = decode(bytes)
                        if (place == "modern" && shared != null) {
                            assertEquals(Komikku, assertIs<BackupDecoding.Decoded>(result, name).snapshot.app, name)
                            continue
                        }
                        val choices = assertIs<BackupDecoding.SourceAppNeeded>(result, name).choices
                        assertEquals(if (shared == null) setOf(Mihon, Komikku) else setOf(Komikku), choices, name)
                        AndroidBackupApp.entries.forEach { app ->
                            val answer = decode(bytes, app)
                            if (app in choices) assertIs<BackupDecoding.Decoded>(answer, name) else assertEquals(BackupDecoding.Refused(AppContradicted), answer, name)
                        }
                        asked++
                    }
                }
            }
        }
        assertTrue(asked > 0)
    }

    @Test
    fun numbersOfEarlyRecordsWithAnotherWireTypeAreNone() = decoding {
        val others = listOf<Fields>(
            { varint(100, 1) },
            { key(100, 1); raw(ByteArray(8)) },
            { key(100, 5); raw(ByteArray(4)) },
        )
        others.forEach { other ->
            val result = decoded { other(); category("a") { varint(900, 1) } }
            assertEquals(Komikku, result.snapshot.app)
            assertFalse(result.snapshot.hasEarlyRecords)
            assertEquals(listOf(BackupLoss(BackupGroup.Backup, "100", LossReason.Unrecognised, 1)), result.report.losses)
        }
        val result = decoded { series(7, "s") { varint(102, 1); text(800, "b") } }
        assertEquals(Komikku, result.snapshot.app)
        assertFalse(result.snapshot.hasEarlyRecords)
        assertEquals(listOf(BackupLoss(BackupGroup.Series, "102", LossReason.Unrecognised, 1)), result.report.losses)
    }

    @Test
    fun hiddenCategoriesStayHiddenWhateverTheLayout() = decoding {
        val files = earlyFiles(atRoot = { category("Open"); category("Private", order = 1) { varint(900, 1) } }, inSeries = { varint(17, 1) })
        listOf(null, Komikku).forEach { app ->
            files.decodedAlike(app).forEach { result ->
                assertEquals(listOf(Stated(false, false), Stated(true, true)), result.snapshot.categories.map { it.isHidden })
                assertEquals(listOf(1L), result.snapshot.series.single().categoryOrders)
                assertEquals(nothingBlocked, result.report.blocked)
            }
        }
        files.values.forEach { assertEquals(AppContradicted, problem(proto(it), Mihon)) }
    }

    @Test
    fun unclearCategoriesBlockSeriesWithEarlyHistory() = decoding {
        val sameOrder = listOf<Fields>({ category("Open", order = 1) }, { category("Private", order = 1) { varint(900, 1) } })
        val sameName = listOf<Fields>({ category("Name", order = 1) }, { category("Name", order = 2) { varint(900, 1) } })
        for (categories in listOf(sameOrder, sameName).flatMap { listOf(it, it.reversed()) }) {
            earlyFiles(atRoot = { categories.forEach { it(this) } }, inSeries = { varint(17, 1) }).decodedAlike().forEach { result ->
                assertEquals(1, result.report.ambiguities.size)
                assertEquals(nothingBlocked.copy(series = mapOf(0 to setOf(AmbiguousCategory)), categories = setOf(0, 1)), result.report.blocked)
            }
        }
        earlyFiles(atRoot = { category("Open") }, inSeries = { varint(17, 9) }).decodedAlike().forEach {
            assertEquals(nothingBlocked.copy(series = mapOf(0 to setOf(MissingCategory))), it.report.blocked)
        }
    }

    @Test
    fun repeatedSeriesAndTheirMergesAreBlockedWithEarlyRecords() = decoding {
        val records: Fields = {
            category("Open")
            category("Private", order = 1) { varint(900, 1) }
            series(7, "twice") { varint(17, 0); earlyHistory("c", 5) }
            series(7, "twice") { varint(17, 1); earlyHistory("c", 6) }
            series(6969, "merged") { merge(7, "twice") }
            series(7, "free") { earlyHistory("c", 5) }
        }
        val before = decoded { earlySource(7, "Old"); records() }
        assertEquals(before, decoded { records(); earlySource(7, "Old") })
        assertEquals(
            nothingBlocked.copy(series = mapOf(0 to setOf(SameSeriesKey), 1 to setOf(SameSeriesKey), 2 to setOf(MergesBlockedSeries))),
            before.report.blocked,
        )
        assertEquals(listOf(5L, 6L), before.snapshot.series.take(2).map { it.history.single().lastReadAt.raw })
    }

    @Test
    fun labelsOfBothLayoutsForOneSourceAreKeptAndFlagged() = decoding {
        val old: Fields = { earlySource(7, "Old") }
        val others = listOf<Pair<String, Fields>>("New" to { source(7, "New") }, "Old" to { source(7, "Old") }, "Older" to { earlySource(7, "Older") })
        for ((name, other) in others) {
            for (isOldFirst in listOf(true, false)) {
                val result = decoded { if (isOldFirst) old(); other(); if (!isOldFirst) old(); series(7, "s") }
                assertEquals(if (isOldFirst) listOf("Old", name) else listOf(name, "Old"), result.snapshot.sources.map { it.name })
                assertEquals(listOf<Ambiguity>(Ambiguity.Source(numbered(7), listOf(0, 1))), result.report.ambiguities)
                assertTrue(BackupLoss(BackupGroup.Sources, "id", LossReason.AmbiguousIdentity, 2) in result.report.losses)
                assertEquals(listOf(SourceLabel(numbered(7), "7", SourceLabel.Origin.ExactId)), result.snapshot.sourceLabels())
                assertEquals(listOf(SourceLabel(numbered(7), "Known", SourceLabel.Origin.LastKnown)), result.snapshot.sourceLabels(mapOf(numbered(7) to "Known")))
            }
        }
        val apart = decoded { earlySource(7, "Old"); source(8, "New"); series(7, "s") }
        assertEquals(emptyList(), apart.report.ambiguities)
        assertEquals(listOf("Old", "New"), apart.snapshot.sourceLabels().map { it.text })
    }

    @Test
    fun historyOfBothLayoutsForOneChapterIsKeptAndFlagged() = decoding {
        val old: Fields = { earlyHistory("c", 5) }
        for (time in listOf(4L, 5L, 6L)) {
            val others = listOf<Fields>({ message(104) { text(1, "c"); varint(2, time) } }, { earlyHistory("c", time) })
            for (other in others) {
                for (isOldFirst in listOf(true, false)) {
                    val result = decoded { series(7, "s") { chapter("c"); if (isOldFirst) old(); other(); if (!isOldFirst) old() } }
                    assertEquals(if (isOldFirst) listOf(5L, time) else listOf(time, 5L), result.snapshot.series.single().history.map { it.lastReadAt.raw })
                    assertEquals(listOf<Ambiguity>(Ambiguity.History(0, "c", listOf(0, 1))), result.report.ambiguities)
                    assertEquals(nothingBlocked.copy(history = mapOf(0 to setOf(0, 1))), result.report.blocked)
                }
            }
        }
        val apart = decoded { series(7, "s") { chapter("c"); chapter("d"); earlyHistory("c", 5); message(104) { text(1, "d"); varint(2, 5) } } }
        assertEquals(listOf("c", "d"), apart.snapshot.series.single().history.map { it.chapterKey })
        assertEquals(emptyList(), apart.report.ambiguities)
        assertEquals(nothingBlocked, apart.report.blocked)
    }

    @Test
    fun earlyLabelsAloneAreNotABackup() = decoding {
        val labels = listOf<Fields>(
            { earlySource(7, "Old") },
            { earlySource(7, "Old"); earlySource(8, null) },
            { earlySource(7, "Old"); varint(700, 1) },
        )
        labels.forEach { fields ->
            AndroidBackupApp.entries.plus(null).forEach { assertEquals(NotABackup, problem(proto(fields), it)) }
        }
        assertTrue(decoded { earlySource(7, "Old"); category("Only") }.snapshot.hasEarlyRecords)
    }

    @Test
    fun missingLabelsAndUnknownTimesAreReported() = decoding {
        listOf(null, "", " ").forEach { name ->
            val result = decoded { earlySource(7, name); series(7, "s") }
            assertEquals(listOf(ImportedSource(numbered(7), null)), result.snapshot.sources)
            assertEquals(listOf(BackupLoss(BackupGroup.Sources, "name", LossReason.MissingLabel, 1)), result.report.losses)
        }
        val result = decoded { series(7, "s") { chapter("c"); earlyHistory("c", 0) } }
        assertNull(result.snapshot.series.single().history.single().lastReadAt.epochMilliseconds)
        assertEquals(listOf(BackupLoss(BackupGroup.History, "lastRead", LossReason.UnknownTime, 1)), result.report.losses)
    }

    @Test
    fun unknownFieldsInEarlyRecordsAreNeverReadAsModernOnes() = decoding {
        val result = decoded {
            earlySource(7, "Old") { varint(2, 8) }
            series(7, "s") { chapter("c"); earlyHistory("c", 5) { varint(2, 6); varint(3, 60_000) } }
        }
        assertEquals(listOf(ImportedSource(numbered(7), "Old")), result.snapshot.sources)
        assertEquals(listOf(ImportedHistory("c", milliseconds(5), Stated(0, false))), result.snapshot.series.single().history)
        assertEquals(
            listOf(
                BackupLoss(BackupGroup.History, "2", LossReason.Unrecognised, 1),
                BackupLoss(BackupGroup.History, "3", LossReason.Unrecognised, 1),
                BackupLoss(BackupGroup.Sources, "2", LossReason.Unrecognised, 1),
            ),
            result.report.losses,
        )
    }

    @Test
    fun earlyRecordsOfAnotherShapeAreRefused() = decoding {
        suspend fun label(body: Fields) = problem(proto { series(7, "s"); message(100, body) })
        suspend fun history(body: Fields) = problem(proto { series(7, "s") { message(102, body) } })
        assertEquals(MissingField("source", 1), label { text(0, "Old") })
        assertEquals(WrongWireType("source", 0, 0), label { varint(0, 7) })
        assertEquals(WrongWireType("source", 1, 2), label { text(0, "Old"); text(1, "7") })
        assertEquals(WrongWireType("source", 1, 2), label { text(1, "New"); varint(2, 7) })
        assertEquals(RepeatedField("source", 0), label { text(0, "Old"); text(0, "Old") })
        assertEquals(InvalidText("source", 0), label { bytes(0, byteArrayOf(0xFF.toByte())) })
        assertEquals(MissingField("history", 0), history { varint(1, 5) })
        assertEquals(MissingField("history", 1), history { text(0, "c") })
        assertEquals(WrongWireType("history", 0, 0), history { varint(0, 5) })
        assertEquals(WrongWireType("history", 1, 2), history { text(0, "c"); text(1, "5") })
        assertEquals(WrongWireType("history", 1, 2), history { text(1, "c"); varint(2, 5) })
        assertEquals(RepeatedField("history", 0), history { text(0, "c"); text(0, "c") })
        assertEquals(InvalidText("history", 0), history { bytes(0, byteArrayOf(0xFF.toByte())) })
    }

    /** Each file holds an early record first, so allowing field 0 there must not outlast it. */
    @Test
    fun fieldZeroIsRefusedInEveryOtherRecord() = decoding {
        val zero: Fields = { varint(0, 1) }
        suspend fun atRoot(body: Fields) = problem(proto { earlySource(7, "Old"); body() })
        suspend fun inSeries(body: Fields) = problem(proto { earlySource(7, "Old"); series(7, "s") { earlyHistory("c", 5); body() } })
        assertEquals(InvalidFieldNumber("backup"), atRoot(zero))
        assertEquals(InvalidFieldNumber("category"), atRoot { category("a", fields = zero) })
        assertEquals(InvalidFieldNumber("source"), atRoot { message(101) { text(0, "Old"); varint(1, 7) } })
        assertEquals(InvalidFieldNumber("search"), atRoot { message(600) { text(1, "a"); zero() } })
        assertEquals(InvalidFieldNumber("feed"), atRoot { message(610, zero) })
        assertEquals(InvalidFieldNumber("series"), inSeries(zero))
        assertEquals(InvalidFieldNumber("chapter"), inSeries { chapter("c", fields = zero) })
        assertEquals(InvalidFieldNumber("history"), inSeries { message(104) { text(0, "c"); varint(1, 5) } })
        assertEquals(InvalidFieldNumber("tracker"), inSeries { message(18, zero) })
        assertEquals(InvalidFieldNumber("merge"), inSeries { message(600, zero) })
    }

    /** One early app writes a description and genres under 803, so neither can be told. */
    @Test
    fun anAmbiguousDescriptionOrGenreIsCountedAndNeverChosen() = decoding {
        for (others in listOf(0, 64, 100)) {
            for (count in listOf(1, 3)) {
                val extra = Extra("803", inSeries = {
                    repeat(others) { varint(1_000 + it, 1) }
                    repeat(count) { text(803, "unclear") }
                })
                for (result in early(extra).decodedAlike() + decoded(fields = modern(extra))) {
                    assertTrue(BackupLoss(BackupGroup.Series, "803", LossReason.AmbiguousMeaning, count) in result.report.losses, "${result.report.losses}")
                    assertEquals(maxOf(others - 64, 0), result.report.losses.filter { it.field == "other" }.sumOf { it.count })
                    assertNull(result.snapshot.app)
                    assertNull(result.snapshot.series.single().customDetails.description)
                    assertEquals(emptyList(), result.snapshot.series.single().customDetails.genres)
                    assertFalse("unclear" in result.toString())
                }
            }
        }
        val beside = decoded { series(7, "s") { text(804, "description"); varint(803, 1); text(805, "genre"); text(803, "unclear") } }
        assertEquals("description", beside.snapshot.series.single().customDetails.description)
        assertEquals(listOf("genre"), beside.snapshot.series.single().customDetails.genres)
        assertEquals(listOf(BackupLoss(BackupGroup.Series, "803", LossReason.AmbiguousMeaning, 2)), beside.report.losses)
    }

    @Test
    fun otherNumbersOfEarlyAppsStayUnrecognised() = decoding {
        val files = earlyFiles(
            atRoot = { category("a") { varint(600, 7); varint(800, 65) } },
            inSeries = { chapter("c") { varint(800, 3) }; text(901, "Group") },
        )
        files.decodedAlike().forEach { result ->
            assertNull(result.snapshot.app)
            assertEquals(
                listOf(
                    BackupLoss(BackupGroup.Series, "901", LossReason.Unrecognised, 1),
                    BackupLoss(BackupGroup.Chapters, "800", LossReason.Unrecognised, 1),
                    BackupLoss(BackupGroup.Categories, "600", LossReason.Unrecognised, 1),
                    BackupLoss(BackupGroup.Categories, "800", LossReason.Unrecognised, 1),
                ),
                result.report.losses,
            )
        }
    }

    @Test
    fun blankTextsAreKeptAsWritten() = decoding {
        val files = earlyFiles(inSeries = { listOf(4, 5, 6, 7).forEach { text(it, "") }; chapter("c") { text(3, "") } })
        files.decodedAlike().forEach { result ->
            val series = result.snapshot.series.single()
            assertEquals(listOf<String?>("", "", ""), listOf(series.artist, series.author, series.description))
            assertEquals(listOf(""), series.genres)
            assertEquals("", series.chapters.single().translation)
        }
    }

    @Test
    fun earlyRecordsKeepEveryLimit() = decoding {
        val series = proto { series(7, "s") { chapter("c"); earlyHistory("c", 5) } }
        val sample = series + proto { earlySource(7, "Old") }
        for (length in sample.indices) {
            val result = decode(sample.copyOf(length))
            if (length == series.size) assertIs<BackupDecoding.Decoded>(result) else assertIs<BackupDecoding.Refused>(result, "Prefix of $length bytes")
        }
        assertEquals(decode(sample), decode(sample, step = 1))
        assertIs<BackupDecoding.Decoded>(decode(sample, limits = BackupLimits(maxRecords = 4)))
        assertEquals(TooManyRecords(3), problem(sample, limits = BackupLimits(maxRecords = 3)))
        val texts = BackupLimits(maxTextBytes = 5)
        assertIs<BackupDecoding.Decoded>(decode(proto { series(7, "s") { earlyHistory("12345", 5) }; earlySource(7, "12345") }, limits = texts))
        assertEquals(TextTooLong("history", 0, 5), problem(proto { series(7, "s") { earlyHistory("123456", 5) } }, limits = texts))
        assertEquals(TextTooLong("source", 0, 5), problem(proto { series(7, "s"); earlySource(7, "123456") }, limits = texts))
    }
}
