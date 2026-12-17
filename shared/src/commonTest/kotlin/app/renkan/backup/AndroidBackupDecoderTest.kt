package app.renkan.backup

import app.renkan.catalog.hex
import app.renkan.catalog.proto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidBackupDecoderTest {

    private fun milliseconds(value: Long, isWritten: Boolean = true) = Stated(ImportedTime(value, TimeUnit.EpochMilliseconds), isWritten)

    private fun seconds(value: Long, isWritten: Boolean = true) = Stated(ImportedTime(value, TimeUnit.EpochSeconds), isWritten)

    /** Written byte by byte: one series of source 5 with key "a", holding chapter "c" named "Ch. 43", number 5, read, page index 2. */
    @Test
    fun knownBytesKeepTheNameNumberReadFlagAndPageApart() = decoding {
        val bytes = hex("0a1c" + "0805" + "120161" + "820114" + "0a0163" + "1206" + "43682e203433" + "2001" + "3002" + "4d0000a040")
        val chapter = (decode(bytes) as BackupDecoding.Decoded).snapshot.series.single().chapters.single()
        assertEquals("Ch. 43", chapter.name)
        assertEquals(Stated(5.0f, true), chapter.number)
        assertEquals(Stated(true, true), chapter.isRead)
        assertEquals(Stated(ImportedPage(2, PageBase.Zero), true), chapter.lastPage)
    }

    @Test
    fun anAbsentDefaultDiffersFromOneTheFileHolds() = decoding {
        val series = decoded {
            series(1, "absent") { chapter("a") }
            series(1, "written") {
                varint(100, 1)
                chapter("b") {
                    varint(4, 0)
                    varint(5, 0)
                    varint(6, 0)
                    float(9, 0f)
                }
            }
            series(1, "outside") { varint(100, 0) }
        }.snapshot.series
        assertEquals(listOf(Stated(true, false), Stated(true, true), Stated(false, true)), series.map { it.isInLibrary })
        val absent = series[0].chapters.single()
        val written = series[1].chapters.single()
        assertEquals(Stated(false, false), absent.isRead)
        assertEquals(Stated(false, true), written.isRead)
        assertEquals(Stated(false, false), absent.isBookmarked)
        assertEquals(Stated(false, true), written.isBookmarked)
        assertEquals(Stated(ImportedPage(0, PageBase.Zero), false), absent.lastPage)
        assertEquals(Stated(ImportedPage(0, PageBase.Zero), true), written.lastPage)
        assertEquals(Stated(0f, false), absent.number)
        assertEquals(Stated(0f, true), written.number)
        assertTrue(absent.copy(key = "b", name = "b") != written)
    }

    @Test
    fun everySeriesFieldIsMapped() = decoding {
        val series = decoded(AndroidBackupApp.Komikku) {
            series(-9, "/s") {
                text(3, "Title")
                text(4, "Artist")
                text(5, "Author")
                text(6, "Description")
                text(7, "One")
                text(7, "Two")
                varint(8, 2)
                text(9, "https://example.org/c")
                varint(13, 1_700_000_000_123)
                varint(14, 3)
                varint(17, 4)
                varint(101, 513)
                varint(103, 6)
                varint(105, 1)
                varint(106, 1_700_000_001)
                varint(107, 1_700_000_002)
                text(108, "Group")
                varint(109, 8)
                text(110, "Note")
                varint(111, 1)
            }
        }.snapshot.series.single()
        val expected = ImportedSeries(
            key = seriesKey(-9, "/s"),
            title = Stated("Title", true),
            artist = "Artist",
            author = "Author",
            description = "Description",
            genres = listOf("One", "Two"),
            status = Stated(2, true),
            coverAddress = "https://example.org/c",
            isInLibrary = Stated(true, false),
            addedAt = milliseconds(1_700_000_000_123),
            membershipChangedAt = ImportedTime(1_700_000_002, TimeUnit.EpochSeconds),
            changedAt = seconds(1_700_000_001),
            version = Stated(8, true),
            nextUpdateAt = milliseconds(0, isWritten = false),
            legacyViewer = Stated(3, true),
            viewerFlags = 6,
            chapterFlags = Stated(513, true),
            updateStrategy = Stated(1, true),
            excludedTranslators = listOf("Group"),
            notes = Stated("Note", true),
            hasDetails = Stated(true, true),
            categoryOrders = listOf(4),
            chapters = emptyList(),
            history = emptyList(),
            trackers = emptyList(),
            mergedSeries = emptyList(),
            customDetails = ImportedCustomDetails(null, null, null, null, emptyList(), Stated(0, false), null),
        )
        assertEquals(expected, series)
    }

    @Test
    fun timesKeepTheirUnitsAndZeroMeansUnknown() = decoding {
        val series = decoded(AndroidBackupApp.Komikku) {
            series(1, "s") {
                chapter("c") {
                    varint(7, 1_700_000_000_001)
                    varint(8, 1_700_000_000_002)
                    varint(10, 12)
                    varint(11, 1_700_000_003)
                    varint(12, 9)
                }
                message(104) {
                    text(1, "c")
                    varint(2, 0)
                }
                message(104) {
                    text(1, "gone")
                    varint(2, 1_700_000_000_004)
                    varint(3, 60_000)
                }
            }
        }
        val only = series.snapshot.series.single()
        val chapter = only.chapters.single()
        assertEquals(milliseconds(1_700_000_000_001), chapter.fetchedAt)
        assertEquals(milliseconds(1_700_000_000_002), chapter.uploadedAt)
        assertEquals(seconds(1_700_000_003), chapter.changedAt)
        assertEquals(1_700_000_003_000, chapter.changedAt.value.epochMilliseconds)
        assertEquals(Stated(12L, true), chapter.order)
        assertEquals(Stated(9L, true), chapter.version)
        assertEquals(ImportedTime(0, TimeUnit.EpochMilliseconds), only.history[0].lastReadAt)
        assertNull(only.history[0].lastReadAt.epochMilliseconds)
        assertEquals(Stated(0L, false), only.history[0].durationMilliseconds)
        assertEquals(1_700_000_000_004, only.history[1].lastReadAt.epochMilliseconds)
        assertEquals(Stated(60_000L, true), only.history[1].durationMilliseconds)
        assertTrue(BackupLoss(BackupGroup.History, "lastRead", LossReason.UnknownTime, 1) in series.report.losses)
        assertTrue(BackupLoss(BackupGroup.History, "chapterKey", LossReason.DanglingReference, 1) in series.report.losses)
    }

    @Test
    fun secondsTooLargeForMillisecondsAreUnknown() {
        assertNull(ImportedTime(Long.MAX_VALUE, TimeUnit.EpochSeconds).epochMilliseconds)
        assertNull(ImportedTime(Long.MIN_VALUE, TimeUnit.EpochSeconds).epochMilliseconds)
        assertEquals(Long.MAX_VALUE, ImportedTime(Long.MAX_VALUE, TimeUnit.EpochMilliseconds).epochMilliseconds)
        assertEquals(-1000, ImportedTime(-1, TimeUnit.EpochSeconds).epochMilliseconds)
    }

    @Test
    fun sourceIdsAreExactSigned64BitValues() = decoding {
        val ids = listOf(0L, 1L, -1L, 9_007_199_254_740_993L, Long.MAX_VALUE, Long.MIN_VALUE, 4_508_733_312_114_627_536L)
        val snapshot = decoded {
            ids.forEach { series(it, "same") }
            ids.forEach { source(it, null) }
        }.snapshot
        assertEquals(ids.map { seriesKey(it, "same") }, snapshot.series.map { it.key })
        assertEquals(ids.map { it.toString() }, snapshot.sourceLabels().map { it.text })
        assertEquals(listOf(true) + List(ids.size - 1) { false }, snapshot.sources.map { (it.source as ImportedSourceKey.Numbered).isLocalFiles })
    }

    @Test
    fun textIsKeptVerbatimWhereverReadsSplitIt() = decoding {
        val texts = listOf("", " ", "\n a\t", "é", "e\u0301", "日本語", "😀👩‍👩‍👧", "\u0000", "\uFEFFx", "/a?b=%2F#c", "a".repeat(70_000) + "😀")
        for (step in listOf(1, 2, 3, 7, 4096)) {
            val series = decoded(step = step) { texts.forEach { text -> series(1, text) { chapter("$text.", text) } } }.snapshot.series
            assertEquals(texts, series.map { it.key.key }, "Reads of $step bytes")
            assertEquals(texts, series.map { it.chapters.single().name }, "Reads of $step bytes")
        }
    }

    @Test
    fun chapterNumbersKeepTheirBits() = decoding {
        val numbers = listOf(42.1f, 42.5f, 0.1f, 5f, -1f, 1.0E7f, Float.MIN_VALUE, Float.MAX_VALUE)
        val chapters = decoded { series(1, "s") { numbers.forEachIndexed { index, number -> chapter("$index") { float(9, number) } } } }.snapshot.series.single().chapters
        assertEquals(numbers.map { it.toRawBits() }, chapters.map { it.number.value.toRawBits() })
    }

    @Test
    fun numberTextIsTheShortestDecimalThatGivesTheNumberBack() {
        val texts = mapOf(
            42.1f to "42.1", 42.5f to "42.5", 5f to "5", 0f to "0", -0f to "0", -1f to "-1", -0.5f to "-0.5", 0.1f to "0.1", 1.05f to "1.05",
            100.01f to "100.01", 1234.567f to "1234.567", 16_777_216f to "16777216", 999_999_936f to "999999936", 0.000001f to "0.000001",
        )
        texts.forEach { (number, text) ->
            assertEquals(text, chapterNumberText(number))
            assertTrue(number == text.toFloat(), text)
        }
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.MAX_VALUE, Float.MIN_VALUE, 1.0E9f).forEach { assertNull(chapterNumberText(it)) }
    }

    @Test
    fun numbersThatAreNotFiniteAndNegativePagesAreReported() = decoding {
        val result = decoded {
            series(1, "s") {
                chapter("a") { float(9, Float.NaN) }
                chapter("b") { float(9, Float.POSITIVE_INFINITY) }
                chapter("c") { varint(6, -1) }
                chapter("d") { varint(6, Long.MAX_VALUE) }
            }
        }
        assertEquals(listOf(0L, 0L, -1L, Long.MAX_VALUE), result.snapshot.series.single().chapters.map { it.lastPage.value.index })
        assertEquals(
            listOf(
                BackupLoss(BackupGroup.Chapters, "lastPage", LossReason.OutOfRange, 1),
                BackupLoss(BackupGroup.Chapters, "number", LossReason.OutOfRange, 2),
            ),
            result.report.losses.filter { it.reason == LossReason.OutOfRange },
        )
    }

    @Test
    fun int32FieldsAcceptBothEncodingsOfANegativeNumber() = decoding {
        val series = decoded {
            series(1, "a") { varint(103, 0xFFFF_FFFEL) }
            series(1, "b") { varint(103, -2) }
        }.snapshot.series
        assertEquals(listOf<Int?>(-2, -2), series.map { it.viewerFlags })
    }

    @Test
    fun categoryReferencesAreOrdersPackedOrNot() = decoding {
        val result = decoded {
            category("First")
            category("Second", order = 1) {
                varint(3, 77)
                varint(100, 64)
                varint(900, 1)
            }
            series(1, "single") { varint(17, 1) }
            series(1, "packed") { bytes(17, byteArrayOf(0, 1)) }
            series(1, "dangling") { varint(17, 9) }
        }
        assertEquals(
            listOf(
                ImportedCategory("First", Stated(0, false), Stated(0, false), Stated(0, false), Stated(false, false)),
                ImportedCategory("Second", Stated(1, true), Stated(77, true), Stated(64, true), Stated(true, true)),
            ),
            result.snapshot.categories,
        )
        assertEquals(listOf(listOf(1L), listOf(0L, 1L), listOf(9L)), result.snapshot.series.map { it.categoryOrders })
        assertTrue(BackupLoss(BackupGroup.Series, "categories", LossReason.DanglingReference, 1) in result.report.losses)
    }

    @Test
    fun inactiveRecordsAreTyped() = decoding {
        val snapshot = decoded {
            series(6969, "merged") {
                message(18) {
                    varint(1, 2)
                    varint(2, 30)
                    varint(3, 4)
                    text(4, "https://example.org/t")
                    text(5, "Tracked")
                    float(6, 1.5f)
                    varint(7, 12)
                    float(8, 8f)
                    varint(9, 1)
                    varint(10, 1_700_000_000_000)
                    varint(11, 0)
                    varint(12, 1)
                    varint(100, 5)
                }
                message(600) {
                    varint(1, 1)
                    varint(2, 0)
                    varint(3, 2)
                    varint(4, 3)
                    varint(5, 1)
                    text(6, "merged")
                    text(7, "/member")
                    varint(8, 12)
                }
                varint(602, 1)
                text(603, "https://example.org/own")
                text(800, "Own title")
                text(801, "Own artist")
                text(802, "Own author")
                text(804, "Own description")
                text(805, "Own genre")
            }
            message(600) {
                text(1, "Saved")
                text(2, "query")
                text(3, "[{\"x\":1}]")
                varint(4, 12)
            }
            message(610) {
                varint(1, 12)
                varint(2, 0)
                message(9) { text(1, "Feed") }
            }
            message(610) {}
        }.snapshot
        assertEquals(AndroidBackupApp.Komikku, snapshot.app)
        val series = snapshot.series.single()
        assertEquals(
            ImportedTracker(
                2, 30, Stated(4, true), Stated(5, true), Stated("https://example.org/t", true), Stated("Tracked", true), Stated(1.5f, true),
                Stated(12, true), Stated(8f, true), Stated(1, true), milliseconds(1_700_000_000_000), milliseconds(0), Stated(true, true),
            ),
            series.trackers.single(),
        )
        assertEquals(ImportedMergeReference(seriesKey(12, "/member"), "merged", true, false, 2, 3, true), series.mergedSeries.single())
        assertEquals(
            ImportedCustomDetails("Own title", "Own artist", "Own author", "Own description", listOf("Own genre"), Stated(1, true), "https://example.org/own"),
            series.customDetails,
        )
        assertEquals(Stated("", false), series.title)
        assertEquals(listOf(ImportedSearch(Stated(numbered(12), true), "Saved", Stated("query", true), Stated("[{\"x\":1}]", true))), snapshot.savedSearches)
        assertEquals(
            listOf(
                ImportedFeed(Stated(numbered(12), true), Stated(false, true), ImportedSearch(Stated(numbered(0), false), "Feed", Stated("", false), Stated("", false))),
                ImportedFeed(Stated(numbered(0), false), Stated(true, false), null),
            ),
            snapshot.feeds,
        )
    }

    @Test
    fun lossesAreCountedByGroupWithoutAnyValue() = decoding {
        val secret = "hunter2"
        val result = decoded(AndroidBackupApp.Mihon) {
            source(7, " ")
            message(106) { text(1, secret) }
            repeat(2) { message(104) { text(1, secret) } }
            message(105) { text(1, secret) }
            text(700, secret)
            series(7, "s") {
                text(112, "{\"k\":\"$secret\"}")
                text(114, secret)
                varint(106, 5)
                varint(109, 5)
                chapter("a") {
                    text(13, "{}")
                    varint(11, 5)
                    varint(99, 1)
                }
                chapter("b") {
                    text(13, "{\"k\":\"$secret\"}")
                    varint(12, 5)
                    varint(99, 1)
                }
            }
        }
        assertEquals(
            listOf(
                BackupLoss(BackupGroup.Backup, "700", LossReason.Unrecognised, 1),
                BackupLoss(BackupGroup.Series, "114", LossReason.Unrecognised, 1),
                BackupLoss(BackupGroup.Series, "memo", LossReason.NotImported, 1),
                BackupLoss(BackupGroup.Chapters, "99", LossReason.Unrecognised, 2),
                BackupLoss(BackupGroup.Chapters, "memo", LossReason.NotImported, 1),
                BackupLoss(BackupGroup.Sources, "name", LossReason.MissingLabel, 1),
                BackupLoss(BackupGroup.Settings, "app", LossReason.NotImported, 2),
                BackupLoss(BackupGroup.Settings, "sources", LossReason.NotImported, 1),
                BackupLoss(BackupGroup.ExtensionStores, "stores", LossReason.NotImported, 1),
            ),
            result.report.losses,
        )
        assertFalse(secret in result.toString())
    }

    @Test
    fun labelsFallBackToTheLastKnownNameAndThenTheExactId() = decoding {
        val snapshot = decoded {
            source(0, "Local source")
            source(11, null)
            source(12, "  ")
            series(13, "s")
            series(0, "s")
        }.snapshot
        val local = SourceLabel(numbered(0), "Local source", SourceLabel.Origin.Backup)
        fun exact(id: Long) = SourceLabel(numbered(id), "$id", SourceLabel.Origin.ExactId)
        assertEquals(listOf(local, exact(11), exact(12), exact(13)), snapshot.sourceLabels())
        val known = mapOf(numbered(0) to "Old", numbered(11) to "Komga", numbered(12) to " ")
        assertEquals(listOf(local, SourceLabel(numbered(11), "Komga", SourceLabel.Origin.LastKnown), exact(12), exact(13)), snapshot.sourceLabels(known))
    }

    @Test
    fun decodingTheSameBytesTwiceGivesTheSameResult() = decoding {
        val bytes = proto { repeat(20) { series(it % 3L, "s$it") { chapter("c") { varint(90 + it, 1) } } } }
        assertEquals(decode(bytes), decode(bytes, step = 5))
    }

    /** Their fields start at 0, which is refused in every other record. */
    @Test
    fun earlyRecordsAreReadWhateverElseIsUnknown() = decoding {
        val older: Fields = { key(0, 2); rawVarint(1); raw('x'.code); varint(1, 5) }
        val snapshot = decoded {
            repeat(100) { varint(1_000 + it, 1) }
            repeat(2) { message(100, older) }
            series(1, "s") {
                repeat(100) { varint(1_000 + it, 1) }
                repeat(3) { message(102, older) }
            }
        }.snapshot
        assertTrue(snapshot.hasEarlyRecords)
        assertEquals(List(2) { ImportedSource(numbered(5), "x") }, snapshot.sources)
        assertEquals(List(3) { ImportedHistory("x", ImportedTime(5, TimeUnit.EpochMilliseconds), Stated(0, false)) }, snapshot.series.single().history)
        assertEquals(BackupProblem.InvalidFieldNumber("series"), problem(proto { message(1, older) }))
        assertEquals(BackupProblem.InvalidFieldNumber("source"), problem(proto { message(101, older) }))
    }

    /** One related app writes a description and a genre under series field 803, so neither can be told. */
    @Test
    fun numbersWithoutAnEarlyRecordOrOneMeaningAreOnlyCounted() = decoding {
        val result = decoded {
            varint(100, 1)
            series(1, "s") { varint(102, 1); text(803, "one"); text(803, "two") }
        }
        assertEquals(
            listOf(
                BackupLoss(BackupGroup.Backup, "100", LossReason.Unrecognised, 1),
                BackupLoss(BackupGroup.Series, "102", LossReason.Unrecognised, 1),
                BackupLoss(BackupGroup.Series, "803", LossReason.AmbiguousMeaning, 2),
            ),
            result.report.losses,
        )
        assertNull(result.snapshot.app)
        assertNull(result.snapshot.series.single().customDetails.description)
        assertEquals(emptyList(), result.snapshot.series.single().customDetails.genres)
    }

    @Test
    fun sourcesNamedByTheSearchOfAFeedAreLabelled() = decoding {
        fun search(source: Long?): Fields = { message(9) { text(1, "Search"); source?.let { varint(4, it) } } }
        val snapshot = decoded {
            message(610, search(12))
            message(610) { varint(1, 11); search(12)() }
            message(610) { varint(1, 13); search(14)() }
            message(610, search(null))
        }.snapshot
        assertEquals(listOf("12", "11", "13", "14"), snapshot.sourceLabels().map { it.text })
    }
}
