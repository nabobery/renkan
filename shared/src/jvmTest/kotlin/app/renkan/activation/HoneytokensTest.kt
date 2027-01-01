package app.renkan.activation

import app.renkan.source.FetchRequest
import app.renkan.source.HelperConnection
import app.renkan.source.HelperFrame
import app.renkan.source.HelperFrameType
import app.renkan.source.HelperFrameWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Positive controls for what the Windows integration test looks for: each planted value must be found, and only it. */
class HoneytokensTest {
    private val planted = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
    private val other = "00112233445566778899aabbccddeeff"
    private val tokens = Honeytokens(listOf(planted, other))

    private fun frames(vararg frames: HelperFrame) = ByteArrayOutputStream().also { out -> HelperFrameWriter(out).let { writer -> frames.forEach(writer::write) } }.toByteArray()

    private fun found(pieces: List<Pair<String, ByteArray>>) = pieces.filter { (_, data) -> planted in tokens.foundIn(data) }.map { it.first }

    @Test
    fun aValueIsFoundAsItIsInHexadecimalAndInBase64AtEveryAlignment() {
        assertEquals(listOf(planted), tokens.foundIn("before $planted after".encodeToByteArray()))
        val hex = planted.encodeToByteArray().toHexString()
        assertEquals(listOf(planted), tokens.foundIn(hex.encodeToByteArray()))
        assertEquals(listOf(planted), tokens.foundIn(hex.uppercase().encodeToByteArray()))
        for (prefix in listOf("", "a", "ab", "abc", "abcd")) {
            val encoded = Base64.getEncoder().encodeToString("$prefix$planted and more".encodeToByteArray())
            assertEquals(listOf(planted), tokens.foundIn(encoded.encodeToByteArray()), "after ${prefix.length} bytes")
        }
        assertEquals(listOf(planted), tokens.foundIn(byteArrayOf(0xC3.toByte(), 0xFF.toByte()) + planted.encodeToByteArray()))
    }

    @Test
    fun nothingElseCountsAsAValue() {
        assertEquals(emptyList(), tokens.foundIn("0f1e2d3c4b5a6978 8796a5b4c3d2e1f0 and other text".encodeToByteArray()))
        assertEquals(emptyList(), Honeytokens(listOf(planted)).foundIn(other.encodeToByteArray()))
    }

    @Test
    fun whatAHelperSentIsFoundInItsFetchesAnswersAndWhatFollowsABrokenFrame() {
        val inHeader = FetchRequest("GET", "https://example.invalid/", listOf("X-Leak" to planted), null).toBytes()
        val inBody = FetchRequest("POST", "https://example.invalid/", emptyList(), planted.encodeToByteArray()).toBytes()
        val half = planted.length / 2
        val sent = frames(
            HelperFrame(HelperFrameType.Hello, 0),
            HelperFrame(HelperFrameType.Fetch, 1, inHeader),
            HelperFrame(HelperFrameType.Fetch, 2, inBody),
            HelperFrame(HelperFrameType.Answer, 3, planted.take(half).encodeToByteArray()),
            HelperFrame(HelperFrameType.Answer, 3, planted.drop(half).encodeToByteArray()),
        ) + byteArrayOf(99) + planted.encodeToByteArray()
        val ingress = HelperIngress()
        ingress.relay(ByteArrayInputStream(sent)).readBytes()
        val pieces = ingress.pieces()
        assertEquals(listOf("everything", "fetch 1", "fetch 2", "unframed", "answer 3"), found(pieces))
        assertFalse(ingress.overflowed)
    }

    @Test
    fun whatFollowsAFrameTheConnectionRejectedIsKeptWhole() {
        val sent = frames(HelperFrame(HelperFrameType.Hello, 0)) + byteArrayOf(99, 0, 0, 0, 0, 0, 0, 0, 0, 0) + "after $planted".encodeToByteArray()
        val ingress = HelperIngress()
        val lost = CompletableFuture<IOException>()
        HelperConnection(ingress.relay(ByteArrayInputStream(sent)), OutputStream.nullOutputStream(), lost = { lost.complete(it) }).start()
        lost.get(10, TimeUnit.SECONDS)
        assertTrue(ingress.awaitWhole(10.seconds))
        assertEquals(sent.size.toLong(), ingress.received)
        assertEquals(listOf("everything", "unframed"), found(ingress.pieces()))
    }

    @Test
    fun aValueSplitAcrossAnswerFramesIsFoundOnceTheyAreJoined() {
        val half = planted.length / 2
        val ingress = HelperIngress()
        ingress.relay(
            ByteArrayInputStream(
                frames(HelperFrame(HelperFrameType.Answer, 3, planted.take(half).encodeToByteArray()), HelperFrame(HelperFrameType.Answer, 3, planted.drop(half).encodeToByteArray())),
            ),
        ).readBytes()
        assertEquals(listOf("answer 3"), found(ingress.pieces()))
    }

    @Test
    fun anIngressThatKeptLessThanCameSaysSo() {
        val ingress = HelperIngress(limit = 4)
        ingress.relay(ByteArrayInputStream(ByteArray(10))).readBytes()
        assertTrue(ingress.overflowed)
        assertFalse(ingress.awaitWhole(10.seconds))
        assertEquals(10, ingress.received)
        assertEquals(4, ingress.snapshot().size)
    }

    @Test
    fun aReaderThatFallsBehindFailsWhileEveryByteIsStillKeptAndCounted() {
        val sent = ByteArray(20) { it.toByte() }
        val ingress = HelperIngress(handoffLimit = 8)
        val reader = ingress.relay(Trickle(sent, 4))
        assertTrue(ingress.awaitWhole(10.seconds))
        assertEquals(20, ingress.received)
        assertTrue(sent.contentEquals(ingress.snapshot()))
        assertFailsWith<IOException> { reader.read(ByteArray(20)) }
    }

    /** [bytes], at most [step] of them per read. */
    private class Trickle(private val bytes: ByteArray, private val step: Int) : InputStream() {
        private var at = 0

        override fun read(): Int = if (at == bytes.size) -1 else bytes[at++].toInt() and 0xFF

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (at == bytes.size) return -1
            val count = minOf(length, step, bytes.size - at)
            bytes.copyInto(buffer, offset, at, at + count)
            at += count
            return count
        }
    }
}
