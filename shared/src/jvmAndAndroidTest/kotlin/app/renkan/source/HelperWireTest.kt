package app.renkan.source

import app.renkan.activation.Sha256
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelperWireTest {
    private val digest = Sha256("ab".repeat(32))
    private val manifest = HelperCodeManifest(digest, listOf("a.B"), 1, 100)

    private fun entry(name: String, content: ByteArray) = HelperCodeEntry(name, content.size) { content.copyOf() }

    private fun stream(vararg entries: Pair<String, ByteArray>, entryClasses: List<String> = listOf("a.B")) =
        HelperCodeStream.of(digest, entryClasses, entries.map { (name, content) -> entry(name, content) })

    /** What a helper makes of [stream]'s frames, as its manifest reads back from an open. */
    private fun received(stream: HelperCodeStream): HelperCode {
        val manifest = HelperWire.open(HelperWire.open(SourceId(1), emptyMap(), stream.manifest)!!)!!.code
        val reader = HelperCodeReader(manifest)
        for (frame in stream.frames()) {
            assertFalse(reader.complete)
            reader.take(frame)
        }
        assertTrue(reader.complete)
        return reader.code()
    }

    /** The bytes of one entry in a code stream, written as a parent would or would not. */
    private fun encoded(name: ByteArray, content: ByteArray, contentLength: Int = content.size): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).run { writeInt(name.size); write(name); writeInt(contentLength); write(content) } }.toByteArray()

    private fun reader(entries: Int, bytes: Int, entryClasses: List<String> = listOf("a.B")) = HelperCodeReader(HelperCodeManifest(digest, entryClasses, entries, bytes))

    private val classEntry = encoded("a/B.class".encodeToByteArray(), byteArrayOf(0xCA.toByte(), 0xFE.toByte()))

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
            HelperFrame(HelperFrameType.Open, 0, HelperWire.open(SourceId(-7), mapOf("lang" to "ja"), manifest)!!),
            HelperFrame(HelperFrameType.Code, 0, byteArrayOf(4, 5)),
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

        val open = HelperWire.open(HelperWire.open(SourceId(42), mapOf("a" to "1", "b" to ""), manifest)!!)!!
        assertEquals(SourceId(42), open.sourceId)
        assertEquals(mapOf("a" to "1", "b" to ""), open.settings)
        assertEquals(digest, open.code.digest)
        assertEquals(listOf("a.B"), open.code.entryClasses)
        assertEquals(1, open.code.entries)
        assertEquals(100, open.code.bytes)
        assertNull(HelperWire.open(HelperWire.open(SourceId(42), emptyMap(), manifest)!! + byteArrayOf(0)))

        assertEquals(HelperWire.WINDOW, HelperWire.credit(HelperWire.credit(HelperWire.WINDOW)))
        for (value in listOf(0, -1, HelperWire.WINDOW + 1)) {
            assertNull(HelperWire.credit(ByteArrayOutputStream().also { DataOutputStream(it).writeInt(value) }.toByteArray()))
        }
    }

    @Test
    fun anOpenIsWrittenOnlyWithinWhatItsReaderAccepts() {
        fun roundTrips(settings: Map<String, String>) = assertEquals(settings, HelperWire.open(assertNotNull(HelperWire.open(SourceId(1), settings, manifest)))!!.settings)

        roundTrips(mapOf("k".repeat(SourceWire.MAX_KEY) to "v".repeat(SourceWire.MAX_DESCRIPTION)))
        roundTrips(mapOf("連".repeat(SourceWire.MAX_KEY) to ""))
        assertNull(HelperWire.open(SourceId(1), code = manifest, settings = mapOf("k".repeat(SourceWire.MAX_KEY + 1) to "")))
        assertNull(HelperWire.open(SourceId(1), code = manifest, settings = mapOf("k" to "v".repeat(SourceWire.MAX_DESCRIPTION + 1))))
        roundTrips((1..HelperWire.MAX_SETTINGS).associate { "$it" to "" })
        assertNull(HelperWire.open(SourceId(1), (0..HelperWire.MAX_SETTINGS).associate { "$it" to "" }, manifest))

        // Long values filling exactly the most an open carries: the ID, the count, each length and its bytes, then the
        // manifest's digest, its count of entry classes, each with its length, and the counts of entries and bytes.
        val full = (10..22).associate { "k$it" to "v".repeat(SourceWire.MAX_DESCRIPTION) }
        val code = 32 + Int.SIZE_BYTES + (Int.SIZE_BYTES + "a.B".length) + 2 * Int.SIZE_BYTES
        val used = Long.SIZE_BYTES + Int.SIZE_BYTES + full.entries.sumOf { 2 * Int.SIZE_BYTES + it.key.length + it.value.length } + code
        val last = "v".repeat(HelperWire.MAX_REQUEST - used - 2 * Int.SIZE_BYTES - 3)
        assertEquals(HelperWire.MAX_REQUEST, assertNotNull(HelperWire.open(SourceId(1), full + ("k99" to last), manifest)).size)
        roundTrips(full + ("k99" to last))
        assertNull(HelperWire.open(SourceId(1), full + ("k99" to last + "v"), manifest))
        roundTrips(mapOf("pair" to "\uD83D\uDE00"))
        assertNull(HelperWire.open(SourceId(1), code = manifest, settings = mapOf("half" to "\uD83D")))
    }

    @Test
    fun aTrialCarriesOnlyItsCodesManifestAndGoesOnlyToTheHelperOnTheOpensId() {
        val payload = HelperWire.trial(manifest)
        val read = assertNotNull(HelperWire.trial(payload))
        assertEquals(digest, read.digest)
        assertEquals(listOf("a.B"), read.entryClasses)
        assertEquals(1, read.entries)
        assertEquals(100, read.bytes)
        assertNull(HelperWire.trial(payload + byteArrayOf(0)))
        assertNull(HelperWire.trial(HelperWire.trial(HelperCodeManifest(digest, listOf("a.B"), 0, 100))))

        val frame = HelperFrame(HelperFrameType.Trial, 0, payload)
        val helper = HelperFrameReader(ByteArrayInputStream(written(frame)), HelperSide.Helper).next()!!
        assertEquals(HelperFrameType.Trial, helper.type)
        assertContentEquals(payload, helper.payload)
        assertFailsWith<HelperProtocolException> { HelperFrameReader(ByteArrayInputStream(written(frame)), HelperSide.Parent).next() }
        assertFailsWith<HelperProtocolException> { HelperFrameReader(ByteArrayInputStream(header(type = HelperFrameType.Trial.code, id = 1, length = payload.size, payload = payload)), HelperSide.Helper).next() }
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
        for ((type, id) in listOf(HelperFrameType.Call to 0, HelperFrameType.Code to 1, HelperFrameType.Code to -1)) {
            val input = Counted(header(type = type.code, id = id, length = 1, payload = byteArrayOf(0)))
            assertFailsWith<HelperProtocolException>("$type $id") { HelperFrameReader(input, HelperSide.Helper).next() }
            assertEquals(HelperWire.HEADER_BYTES, input.taken)
        }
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
    fun aCodeFrameIsOnlyForTheHelperAndWithinOneDataFrame() {
        for (length in listOf(0, -1, HelperWire.MAX_DATA + 1, Int.MAX_VALUE)) {
            val input = Counted(header(type = HelperFrameType.Code.code, id = 0, length = length) + ByteArray(16))
            assertFailsWith<HelperProtocolException>("$length") { HelperFrameReader(input, HelperSide.Helper).next() }
            assertEquals(HelperWire.HEADER_BYTES, input.taken)
        }
        val code = Counted(header(type = HelperFrameType.Code.code, id = 0, length = 1, payload = byteArrayOf(0)))
        assertFailsWith<HelperProtocolException> { HelperFrameReader(code, HelperSide.Parent).next() }
        val empty = Counted(header(type = HelperFrameType.Open.code, id = 0, length = 0))
        assertFailsWith<HelperProtocolException> { HelperFrameReader(empty, HelperSide.Helper).next() }
    }

    @Test
    fun anOpenWithoutAManifestAHelperCouldAcceptIsNoOpen() {
        fun open(manifest: HelperCodeManifest) = HelperWire.open(HelperWire.open(SourceId(1), emptyMap(), manifest)!!)
        assertNotNull(open(HelperCodeManifest(digest, listOf("a.B"), HelperCode.MAX_ENTRIES, HelperCode.MAX_STREAM_BYTES)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B"), 0, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B"), HelperCode.MAX_ENTRIES + 1, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B"), 1, 0)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B"), 1, HelperCode.MAX_STREAM_BYTES + 1)))
        assertNull(open(HelperCodeManifest(digest, emptyList(), 1, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B", "a.B"), 2, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B", "a.C"), 1, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a/B"), 1, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a..B"), 1, 100)))
        assertNull(open(HelperCodeManifest(digest, listOf("a.B"), -1, 100)))
    }

    @Test
    fun codeArrivesWholeInFramesOfOneDataFrameAtMostInItsOrder() {
        val big = ByteArray(3 * HelperWire.MAX_DATA + 17) { (it * 7).toByte() }
        val stream = assertNotNull(stream("a/B.class" to byteArrayOf(1, 2), "AndroidManifest.xml" to ByteArray(0), "r/連.png" to big, "a/C.class" to byteArrayOf(3)))
        val frames = stream.frames().asSequence().toList()
        assertTrue(frames.all { it.size in 1..HelperWire.MAX_DATA })
        assertEquals(stream.manifest.bytes, frames.sumOf { it.size })
        assertEquals(4, stream.manifest.entries)

        val code = received(stream)
        assertEquals(digest, code.digest)
        assertEquals(listOf("a.B"), code.entryClasses)
        assertEquals(listOf("a/B.class", "AndroidManifest.xml", "r/連.png", "a/C.class"), code.entries.keys.toList())
        assertContentEquals(big, code.entries["r/連.png"])
        assertContentEquals(ByteArray(0), code.entries["AndroidManifest.xml"])

        // However the bytes are cut into frames, the helper gets the same code.
        val all = frames.reduce(ByteArray::plus)
        val reader = HelperCodeReader(stream.manifest)
        for (byte in all) reader.take(byteArrayOf(byte))
        assertEquals(code.entries.keys, reader.code().entries.keys)
        assertContentEquals(big, reader.code().entries["r/連.png"])
    }

    @Test
    fun codeIsWrittenOnlyWithinWhatItsReaderAccepts() {
        assertNotNull(stream("a/B.class" to ByteArray(1), "n".repeat(HelperCode.MAX_NAME) to ByteArray(0)))
        assertNull(stream("a/B.class" to ByteArray(1), "n".repeat(HelperCode.MAX_NAME + 1) to ByteArray(0)))
        assertNull(stream("a/B.class" to ByteArray(1), "連".repeat(HelperCode.MAX_NAME / 3 + 1) to ByteArray(0)))
        assertNull(stream("a/B.class" to ByteArray(1), "" to ByteArray(0)))
        assertNull(stream("a/B.class" to ByteArray(1), "half\uD83D" to ByteArray(0)))
        assertNull(stream("a/B.class" to ByteArray(1), "a/B.class" to ByteArray(2)))
        assertNull(stream("a/C.class" to ByteArray(1)))
        assertNull(stream("a/B.class" to ByteArray(1), entryClasses = emptyList()))
        assertNull(stream("a/B.class" to ByteArray(1), entryClasses = listOf("a.B", "a.B")))
        assertNull(HelperCodeStream.of(digest, listOf("a.B"), emptyList()))

        val many = (1 until HelperCode.MAX_ENTRIES).map { entry("r/$it", ByteArray(0)) }
        assertNotNull(HelperCodeStream.of(digest, listOf("a.B"), many + entry("a/B.class", ByteArray(1))))
        assertNull(HelperCodeStream.of(digest, listOf("a.B"), many + entry("a/B.class", ByteArray(1)) + entry("r/0", ByteArray(0))))

        // Sizes alone decide, so no content is made to check them.
        fun sized(size: Int) = HelperCodeEntry("r/big", size) { error("Not read to check bounds.") }
        assertNotNull(HelperCodeStream.of(digest, listOf("a.B"), listOf(entry("a/B.class", ByteArray(1)), sized(HelperCode.MAX_CONTENT - 1))))
        assertNull(HelperCodeStream.of(digest, listOf("a.B"), listOf(entry("a/B.class", ByteArray(1)), sized(HelperCode.MAX_CONTENT))))
        assertNull(HelperCodeStream.of(digest, listOf("a.B"), listOf(entry("a/B.class", ByteArray(1)), sized(-1))))
    }

    @Test
    fun anEntryThatChangedSinceItWasCheckedIsNeverSent() {
        val stream = assertNotNull(HelperCodeStream.of(digest, listOf("a.B"), listOf(HelperCodeEntry("a/B.class", 4) { ByteArray(5) })))
        assertFailsWith<IllegalStateException> { stream.frames().next() }
    }

    @Test
    fun aHelperRefusesCodeBeyondWhatItsOpenDeclared() {
        // More bytes than declared, in one frame or over two.
        assertFailsWith<HelperProtocolException> { reader(1, classEntry.size - 1).take(classEntry) }
        reader(1, classEntry.size + 1).run {
            take(classEntry)
            assertFailsWith<HelperProtocolException> { take(byteArrayOf(0, 0)) }
        }
        // A frame after the code came whole.
        reader(1, classEntry.size).run {
            take(classEntry)
            assertTrue(complete)
            assertFailsWith<HelperProtocolException> { take(byteArrayOf(0)) }
        }
        // More entries than declared, refused at the extra entry's first length while bytes are still to come.
        val other = encoded("r".encodeToByteArray(), ByteArray(0))
        reader(1, classEntry.size + other.size + 1).run {
            val refused = assertFailsWith<HelperProtocolException> { take(classEntry + other) }
            assertEquals("The code has more entries than its open said.", refused.message)
        }
        assertFailsWith<HelperProtocolException> { reader(1, 1).take(ByteArray(0)) }
    }

    @Test
    fun aHelperRefusesCodeThatEndsShortOrLacksWhatItsOpenNamed() {
        // Fewer entries than declared.
        assertFailsWith<HelperProtocolException> { reader(2, classEntry.size).take(classEntry) }
        // Ending within an entry's length, its name or its content.
        assertFailsWith<HelperProtocolException> { reader(1, 2).take(classEntry.copyOf(2)) }
        assertFailsWith<HelperProtocolException> { reader(1, 6).take(classEntry.copyOf(6)) }
        assertFailsWith<HelperProtocolException> { reader(1, classEntry.size - 1).take(classEntry.copyOf(classEntry.size - 1)) }
        // No class file for the entry class.
        val resource = encoded("r/x.png".encodeToByteArray(), byteArrayOf(1))
        assertFailsWith<HelperProtocolException> { reader(1, resource.size).take(resource) }
    }

    @Test
    fun aHelperRefusesNamesAndContentsBeyondTheirBoundsBeforeAllocating() {
        fun refused(bytes: ByteArray, declared: Int = bytes.size) = assertFailsWith<HelperProtocolException> { reader(2, declared).take(bytes) }
        val lengthOnly = { name: Int -> ByteArrayOutputStream().also { DataOutputStream(it).writeInt(name) }.toByteArray() }
        refused(classEntry + lengthOnly(0), declared = classEntry.size + 100)
        refused(classEntry + lengthOnly(-1), declared = classEntry.size + 100)
        refused(classEntry + lengthOnly(HelperCode.MAX_NAME + 1), declared = classEntry.size + 2_000)
        // A name longer than the bytes still to come.
        refused(classEntry + lengthOnly(50), declared = classEntry.size + 40)
        // A content longer than the bytes still to come, or than every entry may have together.
        refused(classEntry + encoded("r".encodeToByteArray(), ByteArray(0), contentLength = 1_000), declared = classEntry.size + 100)
        refused(classEntry + encoded("r".encodeToByteArray(), ByteArray(0), contentLength = -1), declared = classEntry.size + 100)
        refused(classEntry + encoded("r".encodeToByteArray(), ByteArray(0), contentLength = HelperCode.MAX_CONTENT), declared = HelperCode.MAX_STREAM_BYTES)
        // A name given twice, or one that is not whole UTF-8.
        refused(classEntry + classEntry)
        refused(classEntry + encoded(byteArrayOf(0xC3.toByte()), ByteArray(0)))
        // A surrogate encoded as UTF-8, which lenient decoding turns into one replacement character of the same length.
        refused(classEntry + encoded(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()), ByteArray(0)))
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
