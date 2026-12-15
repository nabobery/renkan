package app.renkan.source

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SourceWireTest {
    private val titles = ListedTitles(listOf(ListedTitle("/series/1", "Renkan · 連環"), ListedTitle("/series/2", "")), hasMore = true)

    @Test
    fun bodyEndsOnlyWhereItsWriterSaidSo() {
        val bytes = sent { out -> out.write(ByteArray(100_000) { it.toByte() }); out.finish() }
        assertContentEquals(ByteArray(100_000) { it.toByte() }, FramedInput(ByteArrayInputStream(bytes)).readBytes())
        for (cut in listOf(0, 1, 4, 5, bytes.size - 4, bytes.size - 1)) {
            assertFailsWith<IOException>("cut at $cut") { FramedInput(ByteArrayInputStream(bytes.copyOf(cut))).readBytes() }
        }
    }

    @Test
    fun failureAfterPartOfTheBodyReachesTheReader() {
        val bytes = sent { out -> out.write(byteArrayOf(1, 2)); out.fail(SourceFailure(SourceProblem.TimedOut)) }
        val input = FramedInput(ByteArrayInputStream(bytes))
        assertEquals(1, input.read())
        assertEquals(2, input.read())
        assertEquals(SourceProblem.TimedOut, assertFailsWith<SourceFailure> { input.read() }.problem)
    }

    @Test
    fun chunkWithAnImpossibleLengthIsRefused() {
        for (length in listOf(-2, Int.MIN_VALUE, FramedOutput.MAX_CHUNK + 1, Int.MAX_VALUE)) {
            val bytes = ByteArrayOutputStream().also { java.io.DataOutputStream(it).writeInt(length) }.toByteArray()
            assertFailsWith<IOException>("$length") { FramedInput(ByteArrayInputStream(bytes)).read() }
        }
    }

    @Test
    fun answersComeBackAsTheyWere() {
        assertEquals(titles, SourceWire.titles(SourceWire.write(titles)))
        val chapters = ListedChapters("Title", listOf(ListedChapter("/books/1", "Ch. 42 - A", 42f, "A"), ListedChapter("/books/2", "Ch. 42.5", null, null)))
        assertEquals(chapters, SourceWire.chapters(SourceWire.write(chapters)))
        val pages = listOf(SourcePage(0, "", "http://127.0.0.1/1"), SourcePage(1, "/p", null))
        assertEquals(pages, SourceWire.pages(SourceWire.write(pages)))
    }

    @Test
    fun damagedAnswersAreRefusedWhole() {
        val whole = SourceWire.write(titles)
        for (cut in whole.indices) assertNull(SourceWire.titles(whole.copyOf(cut)), "cut at $cut")
        assertNull(SourceWire.titles(whole + 0))
    }

    @Test
    fun answersBeyondTheLimitsAreRefused() {
        val long = "x".repeat(SourceWire.MAX_KEY + 1)
        assertNull(SourceWire.titles(SourceWire.write(ListedTitles(listOf(ListedTitle(long, "t")), false))))
        val page = SourcePage(0, "", "u")
        assertEquals(SourceWire.MAX_PAGES, SourceWire.pages(SourceWire.write(List(SourceWire.MAX_PAGES) { page }))?.size)
        assertNull(SourceWire.pages(SourceWire.write(List(SourceWire.MAX_PAGES + 1) { page })))
    }

    private fun sent(write: (FramedOutput) -> Unit) = ByteArrayOutputStream().also { write(FramedOutput(it)) }.toByteArray()
}
