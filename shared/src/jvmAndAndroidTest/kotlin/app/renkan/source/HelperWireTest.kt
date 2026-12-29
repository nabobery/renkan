package app.renkan.source

import app.renkan.catalog.SourceId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HelperWireTest {
    /** Counts what a reader took, so a test sees that it stopped at the header. */
    private class Counted(bytes: ByteArray) : InputStream() {
        private val source = ByteArrayInputStream(bytes)
        var taken = 0
        override fun read(): Int = source.read().also { if (it != -1) taken++ }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length).also { if (it > 0) taken += it }
    }

    private fun header(version: Int = HelperWire.VERSION, type: Int, id: Int, length: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).run { writeByte(version); writeByte(type); writeInt(id); writeInt(length); write(payload) } }.toByteArray()

    private fun written(vararg frames: HelperFrame): ByteArray = ByteArrayOutputStream().also { out ->
        val writer = HelperFrameWriter(out)
        frames.forEach(writer::write)
    }.toByteArray()

    @Test
    fun eachFrameReadsBackOnTheSideItIsFor() {
        val toHelper = listOf(
            HelperFrame(HelperFrameType.Open, 0, HelperWire.open(SourceId(-7), mapOf("lang" to "ja"))!!),
            HelperFrame(HelperFrameType.Call, 3, HelperWire.call(SourceCall.Image, byteArrayOf(9, 8))),
            HelperFrame(HelperFrameType.Cancel, 3),
            HelperFrame(HelperFrameType.AnswerCredit, 3, HelperWire.credit(4096)),
            HelperFrame(HelperFrameType.FetchData, 1, byteArrayOf(1, 2, 3)),
            HelperFrame(HelperFrameType.FetchEnd, 1),
            HelperFrame(HelperFrameType.Close, 0),
        )
        val reader = HelperFrameReader(ByteArrayInputStream(written(*toHelper.toTypedArray())), HelperSide.Helper)
        for (expected in toHelper) {
            val frame = reader.next()!!
            assertEquals(expected.type, frame.type)
            assertEquals(expected.id, frame.id)
            assertContentEquals(expected.payload, frame.payload)
        }
        assertNull(reader.next())

        val toParent = listOf(
            HelperFrame(HelperFrameType.Hello, 0),
            HelperFrame(HelperFrameType.Answer, 0, byteArrayOf(1)),
            HelperFrame(HelperFrameType.AnswerEnd, 0),
            HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", "https://example.org/", emptyList(), null).toBytes()),
            HelperFrame(HelperFrameType.FetchCredit, 1, HelperWire.credit(1)),
            HelperFrame(HelperFrameType.Abort, 1),
        )
        val parent = HelperFrameReader(ByteArrayInputStream(written(*toParent.toTypedArray())), HelperSide.Parent)
        toParent.forEach { assertEquals(it.type, parent.next()!!.type) }
        assertNull(parent.next())
    }

    @Test
    fun payloadsDecodeOnlyWhatWasMeant() {
        val (kind, argument) = HelperWire.call(HelperWire.call(SourceCall.Cover, byteArrayOf(5)))!!
        assertEquals(SourceCall.Cover, kind)
        assertContentEquals(byteArrayOf(5), argument)
        assertNull(HelperWire.call(byteArrayOf(SourceCall.entries.size.toByte())))
        assertNull(HelperWire.call(byteArrayOf(-1)))

        val (source, settings) = HelperWire.open(HelperWire.open(SourceId(42), mapOf("a" to "1", "b" to ""))!!)!!
        assertEquals(SourceId(42), source)
        assertEquals(mapOf("a" to "1", "b" to ""), settings)
        assertNull(HelperWire.open(HelperWire.open(SourceId(42), emptyMap())!! + byteArrayOf(0)))

        assertEquals(HelperWire.WINDOW, HelperWire.credit(HelperWire.credit(HelperWire.WINDOW)))
        for (value in listOf(0, -1, HelperWire.WINDOW + 1)) {
            assertNull(HelperWire.credit(ByteArrayOutputStream().also { DataOutputStream(it).writeInt(value) }.toByteArray()))
        }
    }

    @Test
    fun anOpenIsWrittenOnlyWithinWhatItsReaderAccepts() {
        fun roundTrips(settings: Map<String, String>) = assertEquals(settings, HelperWire.open(assertNotNull(HelperWire.open(SourceId(1), settings)))!!.second)

        roundTrips(mapOf("k".repeat(SourceWire.MAX_KEY) to "v".repeat(SourceWire.MAX_DESCRIPTION)))
        roundTrips(mapOf("連".repeat(SourceWire.MAX_KEY) to ""))
        assertNull(HelperWire.open(SourceId(1), mapOf("k".repeat(SourceWire.MAX_KEY + 1) to "")))
        assertNull(HelperWire.open(SourceId(1), mapOf("k" to "v".repeat(SourceWire.MAX_DESCRIPTION + 1))))
        roundTrips((1..HelperWire.MAX_SETTINGS).associate { "$it" to "" })
        assertNull(HelperWire.open(SourceId(1), (0..HelperWire.MAX_SETTINGS).associate { "$it" to "" }))

        // Long values filling exactly the most an open carries: the ID, the count, then each length and its bytes.
        val full = (10..22).associate { "k$it" to "v".repeat(SourceWire.MAX_DESCRIPTION) }
        val used = Long.SIZE_BYTES + Int.SIZE_BYTES + full.entries.sumOf { 2 * Int.SIZE_BYTES + it.key.length + it.value.length }
        val last = "v".repeat(HelperWire.MAX_REQUEST - used - 2 * Int.SIZE_BYTES - 3)
        assertEquals(HelperWire.MAX_REQUEST, assertNotNull(HelperWire.open(SourceId(1), full + ("k99" to last))).size)
        roundTrips(full + ("k99" to last))
        assertNull(HelperWire.open(SourceId(1), full + ("k99" to last + "v")))
        roundTrips(mapOf("pair" to "\uD83D\uDE00"))
        assertNull(HelperWire.open(SourceId(1), mapOf("half" to "\uD83D")))
    }

    @Test
    fun aWrongVersionIsRefusedBeforeItsPayloadIsRead() {
        val input = Counted(header(version = 2, type = HelperFrameType.Hello.code, id = 0, length = 0) + ByteArray(64))
        assertFailsWith<HelperProtocolException> { HelperFrameReader(input, HelperSide.Parent).next() }
        assertEquals(HelperWire.HEADER_BYTES, input.taken)
    }

    @Test
    fun anUnknownTypeOrOneForTheOtherSideIsRefused() {
        assertFailsWith<HelperProtocolException> { HelperFrameReader(Counted(header(type = 99, id = 0, length = 0)), HelperSide.Parent).next() }
        assertFailsWith<HelperProtocolException> { HelperFrameReader(Counted(header(type = 0, id = 0, length = 0)), HelperSide.Parent).next() }
        // A helper may not send what only Renkan sends, nor Renkan what only a helper sends.
        val call = header(type = HelperFrameType.Call.code, id = 1, length = 1, payload = byteArrayOf(0))
        assertFailsWith<HelperProtocolException> { HelperFrameReader(Counted(call), HelperSide.Parent).next() }
        val fetch = header(type = HelperFrameType.Fetch.code, id = 1, length = 1, payload = byteArrayOf(0))
        assertFailsWith<HelperProtocolException> { HelperFrameReader(Counted(fetch), HelperSide.Helper).next() }
    }

    @Test
    fun anIdTheTypeDoesNotAllowIsRefused() {
        val cases = listOf(
            HelperFrameType.Hello to 1, HelperFrameType.Fetch to 0, HelperFrameType.Abort to 0, HelperFrameType.FetchCredit to -1,
            HelperFrameType.Answer to -1, HelperFrameType.AnswerEnd to Int.MIN_VALUE,
        )
        for ((type, id) in cases) {
            val input = Counted(header(type = type.code, id = id, length = type.minLength, payload = ByteArray(type.minLength)))
            assertFailsWith<HelperProtocolException>("$type $id") { HelperFrameReader(input, HelperSide.Parent).next() }
            assertEquals(HelperWire.HEADER_BYTES, input.taken)
        }
        val call = Counted(header(type = HelperFrameType.Call.code, id = 0, length = 1, payload = byteArrayOf(0)))
        assertFailsWith<HelperProtocolException> { HelperFrameReader(call, HelperSide.Helper).next() }
    }

    @Test
    fun aMalformedOrOversizeLengthIsRefusedBeforeAllocating() {
        val cases = listOf(
            HelperFrameType.Answer to -1, HelperFrameType.Answer to Int.MAX_VALUE, HelperFrameType.Answer to HelperWire.MAX_DATA + 1,
            HelperFrameType.Answer to 0, HelperFrameType.AnswerEnd to 1, HelperFrameType.FetchCredit to 3,
            HelperFrameType.Fetch to HelperWire.MAX_REQUEST + 1, HelperFrameType.Hello to 4,
        )
        for ((type, length) in cases) {
            val id = if (type == HelperFrameType.Hello) 0 else 1
            val input = Counted(header(type = type.code, id = id, length = length) + ByteArray(16))
            assertFailsWith<HelperProtocolException>("$type $length") { HelperFrameReader(input, HelperSide.Parent).next() }
            assertEquals(HelperWire.HEADER_BYTES, input.taken)
        }
    }

    @Test
    fun anEndBetweenFramesIsCleanAndOneWithinAFrameIsNot() {
        assertNull(HelperFrameReader(ByteArrayInputStream(ByteArray(0)), HelperSide.Parent).next())
        val hello = written(HelperFrame(HelperFrameType.Hello, 0))
        assertFailsWith<EOFException> { HelperFrameReader(ByteArrayInputStream(hello.copyOf(5)), HelperSide.Parent).next() }
        val answer = written(HelperFrame(HelperFrameType.Answer, 2, ByteArray(100)))
        assertFailsWith<EOFException> { HelperFrameReader(ByteArrayInputStream(answer.copyOf(answer.size - 1)), HelperSide.Parent).next() }
    }

    @Test
    fun aWriterRefusesAFrameItsReaderWould() {
        val writer = HelperFrameWriter(ByteArrayOutputStream())
        assertFailsWith<IllegalArgumentException> { writer.write(HelperFrame(HelperFrameType.Answer, 1, ByteArray(HelperWire.MAX_DATA + 1))) }
        assertFailsWith<IllegalArgumentException> { writer.write(HelperFrame(HelperFrameType.Call, 0, byteArrayOf(0))) }
        assertFailsWith<IllegalArgumentException> { writer.write(HelperFrame(HelperFrameType.Cancel, 1, byteArrayOf(0))) }
    }
}
