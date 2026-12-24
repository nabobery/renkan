package app.renkan.backup

import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.SnapshotLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

internal val manual = CopyHeader(Uuid.fromByteArray(ByteArray(16) { it.toByte() }), -1)
internal val seriesRow = BackupRow(BackupTable.Series, listOf("s", "本", null))

internal fun RenkanFormat.bytesOf(copy: RenkanCopy): ByteArray {
    var bytes = byteArrayOf()
    write(copy) { bytes += it }
    return bytes
}

class RenkanFormatTest {
    private fun format(total: Long = 10_000, record: Int = 500, rows: Int = 50, text: Long = 5_000) =
        RenkanFormat(CopyLimits(total, record, SnapshotLimits(rows, text)), ::TestDecisionHash)

    private val format = format()
    private val small = RenkanCopy(manual, listOf(seriesRow))

    @Test
    fun scheduledAndManualHeadersAndReadingFactsSurviveSingleByteReads() {
        val schedule = ScheduledRun(Uuid.fromByteArray(ByteArray(16) { 43 }), Long.MAX_VALUE)
        val rows = listOf(
            seriesRow,
            BackupRow(BackupTable.Edition, listOf("e", "s", "", 1L, Long.MIN_VALUE)),
            BackupRow(BackupTable.Chapter, listOf("c", "e", null, "🌲")),
            BackupRow(BackupTable.Revision, listOf("r", "c", 1L, "2024-02-29")),
            BackupRow(BackupTable.Page, listOf("p", "r", 0L, "1", null, null, null, null, null, null, null)),
            BackupRow(BackupTable.Progress, listOf("c", 1L, "r", "p", 0.25, "two_pages", "left_to_right", "p", 0.875)),
            BackupRow(BackupTable.Completion, listOf("c", 0L, "r")),
        )
        for (header in listOf(manual, manual.copy(run = schedule))) {
            val copy = RenkanCopy(header, rows)
            assertEquals(copy, format.read(ByteInput(format.bytesOf(copy), step = 1)))
        }
    }

    /** The sizes docs/capacity/scheduled-copies.md uses to estimate how many chapters with pages fit in a copy. */
    @Test
    fun aChapterRevisionAndPageTakeTheBytesTheCapacityEstimateCounts() {
        val (series, edition, chapter, revision) = List(4) { Uuid.random().toString() }
        fun page(ordinal: Long, name: String) =
            BackupRow(BackupTable.Page, listOf(Uuid.random().toString(), revision, ordinal, name, ordinal, "0".repeat(64), null, 800L, 1200L, 100_000L, 1L))
        val titled = listOf(BackupRow(BackupTable.Series, listOf(series, "Title", null)), BackupRow(BackupTable.Edition, listOf(edition, series, null, 0L, null)))
        val withChapter = titled + BackupRow(BackupTable.Chapter, listOf(chapter, edition, "1", null))
        val withPage = withChapter + BackupRow(BackupTable.Revision, listOf(revision, chapter, 1L, null)) + page(0, "001.jpg")
        fun size(rows: List<BackupRow>) = format.bytesOf(RenkanCopy(manual, rows)).size
        val pageBytes = size(withPage + page(1, "002.jpg")) - size(withPage)
        assertEquals(219, pageBytes)
        assertEquals(92, size(withChapter) - size(titled))
        assertEquals(94, size(withPage) - size(withChapter) - pageBytes)
    }

    @Test
    fun rejectsEveryCutTrailingBytesUnknownRecordsAndDamageInEachSection() {
        val bytes = format.bytesOf(small)
        for (length in 0 until bytes.size) {
            assertFailsWith<InvalidCopy>("length $length") { format.read(ByteInput(bytes.copyOf(length))) }
        }
        assertFailsWith<InvalidCopy> { format.read(ByteInput(bytes + 0.toByte())) }
        for (index in listOf(0, 17, 37, 41, 45, 51, 55, 59, 63, bytes.lastIndex - 32, bytes.lastIndex)) {
            val changed = bytes.copyOf()
            changed[index] = (changed[index].toInt() xor 0x40).toByte()
            assertFailsWith<InvalidCopy>("byte $index") { format.read(ByteInput(changed)) }
        }
        bytes[11] = 2
        assertFailsWith<UnsupportedCopyVersion> { format.read(ByteInput(bytes)) }
    }

    @Test
    fun oversizedFrameStopsAtItsHeaderAndLimitsAreInclusive() {
        val bytes = format.bytesOf(small)
        val exact = format(bytes.size.toLong(), 13, 1, 4)
        assertEquals(small, exact.read(ByteInput(exact.bytesOf(small))))
        val input = ByteInput(bytes.copyOf().apply { this[38] = 0x7f })
        assertFailsWith<CopyTooLarge> { exact.read(input) }
        assertEquals(42, input.position)
        for (limited in listOf(format(total = bytes.size - 1L), format(record = 12), format(rows = 0), format(text = 3))) {
            assertFailsWith<CopyTooLarge> { limited.read(ByteInput(bytes)) }
            assertFailsWith<CopyTooLarge> { limited.bytesOf(small) }
        }
    }

    @Test
    fun duplicateIdsDanglingReferencesAndCrossRevisionAnchorsAreInvalid() {
        val edition = BackupRow(BackupTable.Edition, listOf("e", "s", null, 0L, null))
        val base = listOf(
            seriesRow, edition,
            BackupRow(BackupTable.Chapter, listOf("c", "e", null, null)),
            BackupRow(BackupTable.Chapter, listOf("d", "e", null, null)),
            BackupRow(BackupTable.Revision, listOf("r", "c", 1L, null)),
            BackupRow(BackupTable.Revision, listOf("t", "d", 1L, null)),
            BackupRow(BackupTable.Page, listOf("p", "r", 0L, "a", null, null, null, null, null, null, null)),
            BackupRow(BackupTable.Page, listOf("q", "t", 0L, "b", null, null, null, null, null, null, null)),
        )
        fun progress(page: String, furthest: String, offset: Double = 0.1) =
            BackupRow(BackupTable.Progress, listOf("c", 0L, "r", page, offset, "continuous", "top_to_bottom", furthest, 0.9))
        val valid = RenkanCopy(manual, base + progress("p", "p"))
        assertEquals(valid, format.read(ByteInput(format.bytesOf(valid))))
        for (rows in listOf(
            listOf(seriesRow, seriesRow), listOf(edition), base + progress("p", "q"), base + progress("q", "p"),
            base + progress("p", "p", Double.NaN), base + BackupRow(BackupTable.Completion, listOf("c", 0L, "t")),
        )) {
            assertFailsWith<InvalidCopy> { format.bytesOf(RenkanCopy(manual, rows)) }
        }
    }

    @Test
    fun categoryNamesDifferBeyondAsciiCaseAndSearchNamesWithinTheirOrigin() {
        fun category(id: String, name: String) = BackupRow(BackupTable.Category, listOf(id, name, 0L))
        fun search(id: String, origin: Long, name: String) = BackupRow(BackupTable.Search, listOf(id, origin, name, "query"))
        for (rows in listOf(
            listOf(category("a", "Action"), category("b", "Actions"), category("c", "Äction"), category("d", "äction")),
            listOf(search("a", 1, "Saved"), search("b", 2, "Saved"), search("c", 1, "saved"), search("d", 11, "Saved")),
        )) {
            validateRows(rows)
        }
        for (rows in listOf(
            listOf(category("a", "Action"), category("b", "aCTION")),
            listOf(search("a", 1, "Saved"), search("b", 1, "Saved")),
        )) {
            assertFailsWith<InvalidCopy> { validateRows(rows) }
        }
    }

    @Test
    fun importedTextMustSurviveTheStorageContract() {
        val collection = BackupRow(BackupTable.Collection, listOf("origin", "android"))
        val source = BackupRow(BackupTable.ImportedSource, listOf("origin", 1L, null, null))
        val search = BackupRow(BackupTable.ImportedSearch, listOf("id", "origin", 1L, 1L, "Saved", "word", "filters"))
        val valid = RenkanCopy(manual, listOf(collection, source, search))
        assertEquals(valid, format.read(ByteInput(format.bytesOf(valid))))
        for (field in 4..6) {
            val bad = search.copy(values = search.values.toMutableList().apply { this[field] = "before\u0000after" })
            assertFailsWith<InvalidCopy> { format.bytesOf(RenkanCopy(manual, listOf(collection, source, bad))) }
        }
    }
}
