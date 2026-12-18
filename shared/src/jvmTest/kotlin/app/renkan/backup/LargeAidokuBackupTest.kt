package app.renkan.backup

import java.io.File
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Decodes generated Aidoku files close to the default limits and prints what they cost. Times are never asserted. */
class LargeAidokuBackupTest {

    private val limits = BackupLimits()

    /** Writes one table at a time, so a file can be larger than the test's memory. */
    private interface Writer {
        fun table(name: String, rows: Sequence<Any>)
        fun value(name: String, value: Any)
    }

    private fun jsonFile(out: OutputStream, write: Writer.() -> Unit) {
        val text = out.bufferedWriter()
        text.write("{\"date\":1758307200")
        object : Writer {
            override fun table(name: String, rows: Sequence<Any>) {
                text.write(",\"$name\":[")
                rows.forEachIndexed { index, row ->
                    if (index > 0) text.write(",")
                    text.write(json(row))
                }
                text.write("]")
            }
            override fun value(name: String, value: Any) = text.write(",\"$name\":${json(value)}")
        }.write()
        text.write("}")
        text.flush()
    }

    /** Like Apple's encoder, stores equal values once, except the long texts. */
    private fun plistFile(out: OutputStream, write: Writer.() -> Unit) {
        var size = 8
        val offsets = ArrayList<Int>()
        val shared = HashMap<Any, Int>()
        val longTexts = HashMap<String, ByteArray>()
        fun bytes(value: Long, count: Int) = ByteArray(count) { (value ushr (8 * (count - 1 - it))).toByte() }
        fun put(encoded: ByteArray): Int {
            out.write(encoded)
            offsets.add(size)
            size += encoded.size
            return offsets.lastIndex
        }
        fun container(marker: Int, count: Int, references: List<Int>): ByteArray {
            val encoded = ByteArray(6 + 4 * references.size)
            encoded[0] = (marker or 15).toByte()
            encoded[1] = 0x12
            bytes(count.toLong(), 4).copyInto(encoded, 2)
            references.forEachIndexed { index, reference -> bytes(reference.toLong(), 4).copyInto(encoded, 6 + 4 * index) }
            return encoded
        }
        fun add(value: Any): Int = when (value) {
            is Map<*, *> -> (value.keys.map { add(it!!) } + value.values.map { add(it!!) }).let { put(container(0xD0, value.size, it)) }
            is List<*> -> value.map { add(it!!) }.let { put(container(0xA0, it.size, it)) }
            is String -> if (value.length > 100) put(longTexts.getOrPut(value) { scalar(value) }) else shared.getOrPut(value) { put(scalar(value)) }
            else -> shared.getOrPut(value) { put(scalar(value)) }
        }
        out.write("bplist00".encodeToByteArray())
        val root = linkedMapOf(add("date") to add(someDate))
        object : Writer {
            override fun table(name: String, rows: Sequence<Any>) {
                val references = rows.map(::add).toList()
                root[add(name)] = put(container(0xA0, references.size, references))
            }
            override fun value(name: String, value: Any) { root[add(name)] = add(value) }
        }.write()
        val top = put(container(0xD0, root.size, root.keys.toList() + root.values))
        val table = size
        offsets.forEach { out.write(bytes(it.toLong(), 4)) }
        out.write(ByteArray(6) + byteArrayOf(4, 4) + bytes(offsets.size.toLong(), 8) + bytes(top.toLong(), 8) + bytes(table.toLong(), 8))
    }

    private val formats = listOf<Pair<String, (OutputStream, Writer.() -> Unit) -> Unit>>("JSON" to ::jsonFile, "property list" to ::plistFile)

    private val titles = 10_000
    private val chaptersPerTitle = 22

    /** Counted: a title with a tag, its library row with a category, its tracker, and each chapter with its history. */
    private val library: Writer.() -> Unit = {
        val sources = List(40) { "source.$it" }
        table("manga", (0 until titles).asSequence().map { mangaRow("title-$it", sources[it % 40], "tags" to listOf("Drama"), "desc" to "Description $it", "url" to "https://fixture.invalid/$it") })
        table("library", (0 until titles).asSequence().map { libraryRow("title-$it", listOf("Category ${it % 30}"), sources[it % 40]) })
        table("trackItems", (0 until titles).asSequence().map { trackerRow("$it", "title-$it", sources[it % 40]) })
        table("chapters", (0 until titles * chaptersPerTitle).asSequence().map { chapterRow("chapter-$it", "title-${it % titles}", sources[it % titles % 40], "title" to "Chapter title $it", "chapter" to 1.5f) })
        table("history", (0 until titles * chaptersPerTitle).asSequence().map { historyRow("chapter-$it", "title-${it % titles}", sources[it % titles % 40], more = arrayOf("progress" to it % 20, "total" to 20)) })
        table("categories", (0 until 30).asSequence().map { "Category $it" })
        value("settings", unlocked)
    }

    private suspend fun decodedFile(name: String, maxHeld: Long, write: (OutputStream) -> Unit): BackupDecoding.AidokuDecoded =
        assertIs<BackupDecoding.AidokuDecoded>(decodeMeasured("Aidoku $name", maxHeld, write) { file -> BackupFile().decode { file.inputStream() } })

    /** Each case is a test of its own, because the result before it would still be in memory. */
    private suspend fun mostRecords(name: String, encode: (OutputStream, Writer.() -> Unit) -> Unit) {
        val decoded = decodedFile("$name, most records", maxHeld = 400L * limits.maxRecords) { encode(it, library) }
        assertEquals(titles, decoded.eligible(BackupGroup.Library).size)
        assertEquals(titles * chaptersPerTitle, decoded.eligible(BackupGroup.History).size)
        assertTrue(decoded.report.unresolved(BackupGroup.History).isEmpty())
        assertEquals(emptyList(), decoded.report.losses.filter { it.reason != LossReason.NotImported })
    }

    private suspend fun mostText(name: String, encode: (OutputStream, Writer.() -> Unit) -> Unit, letter: Char, bytesEach: Int) {
        val text = letter.toString().repeat(limits.maxTextBytes / letter.toString().encodeToByteArray().size)
        val count = (limits.maxInflatedBytes / (text.length * bytesEach + 400)).toInt() - 1
        val decoded = decodedFile("$name, most text with $bytesEach bytes a letter", maxHeld = limits.maxInflatedBytes * 5 / 4) { out ->
            encode(out) { table("manga", (0 until count).asSequence().map { row -> mangaRow("$row", more = arrayOf("desc" to text)) }) }
        }
        val manga = decoded.snapshot.manga!!
        assertEquals(count, manga.size)
        assertEquals(-1, manga.indexOfFirst { it.description != text }, "The first title without its whole description")
    }

    /** Every key is non-ASCII, so each has to be converted and compared in both orders. */
    private suspend fun otherSpellings(name: String, encode: (OutputStream, Writer.() -> Unit) -> Unit) {
        val titles = limits.maxSeries
        val decoded = decodedFile("$name, other spellings", maxHeld = 400L * limits.maxRecords) { out ->
            encode(out) {
                table("manga", (0 until titles).asSequence().map { row -> mangaRow((if (row % 2 == 0) "caf\u00E9" else "cafe\u0301") + " ${row / 2}") })
                value("settings", unlocked)
            }
        }
        assertEquals(titles, decoded.eligible(BackupGroup.Manga).size)
        assertTrue(List(titles / 2) { listOf(2 * it, 2 * it + 1) } == decoded.report.ambiguities.map { it.positions }, "Each title is joined with its other spelling")
    }

    @Test
    fun jsonCloseToTheRecordLimitDecodes() = decoding { mostRecords("JSON", ::jsonFile) }

    @Test
    fun aPropertyListCloseToTheRecordLimitDecodes() = decoding { mostRecords("property list", ::plistFile) }

    @Test
    fun latinJsonCloseToTheSizeLimitDecodes() = decoding { mostText("JSON", ::jsonFile, 'a', bytesEach = 1) }

    @Test
    fun japaneseJsonCloseToTheSizeLimitDecodes() = decoding { mostText("JSON", ::jsonFile, '\u3042', bytesEach = 3) }

    @Test
    fun aLatinPropertyListCloseToTheSizeLimitDecodes() = decoding { mostText("property list", ::plistFile, 'a', bytesEach = 1) }

    @Test
    fun aJapanesePropertyListCloseToTheSizeLimitDecodes() = decoding { mostText("property list", ::plistFile, '\u3042', bytesEach = 2) }

    @Test
    fun jsonWithManyOtherSpellingsDecodes() = decoding { otherSpellings("JSON", ::jsonFile) }

    @Test
    fun aPropertyListWithManyOtherSpellingsDecodes() = decoding { otherSpellings("property list", ::plistFile) }

    /** Cancels at many points of the work that follows the last read, the whole review included. */
    @Test
    fun aLargeBackupStopsWhereverItIsCancelled() = decoding {
        for ((name, encode) in formats) {
            val file = File.createTempFile("large", ".backup")
            try {
                file.outputStream().buffered().use { out ->
                    encode(out) {
                        library()
                        // Only the review converts text, so this tells when it runs.
                        table("sources", sequenceOf("caf\u00E9"))
                    }
                }
                var checks = 0L
                var checksBeforeReview = 0L
                val canonical = CanonicalText { text ->
                    checksBeforeReview = checks
                    JavaCanonicalText.nfc(text)
                }
                fun decode(check: () -> Unit) = file.inputStream().use { AidokuBackupDecoder(canonical).decode(it::read, check) }
                var last = System.nanoTime()
                var longest = 0L
                fun timed() {
                    val now = System.nanoTime()
                    longest = maxOf(longest, now - last)
                    last = now
                }
                val whole = assertIs<BackupDecoding.AidokuDecoded>(decode { checks++; timed() })
                assertEquals(titles, whole.eligible(BackupGroup.Library).size)
                println("Aidoku $name: $checks cancellation checks, at most ${longest / 1_000_000} ms apart")
                val reading = checksBeforeReview
                val reviewing = checks - reading
                assertTrue(reading > 100_000, "$reading checks while reading")
                assertTrue(reviewing > 1_000, "$reviewing checks while reviewing")
                for (stop in (1L..4L).map { reading * it / 4 } + (1L..4L).map { reading + reviewing * it / 4 }) {
                    var seen = 0L
                    assertFailsWith<CancellationException> { decode { if (++seen == stop) throw CancellationException("stop") } }
                }
            } finally {
                file.delete()
            }
        }
    }
}
