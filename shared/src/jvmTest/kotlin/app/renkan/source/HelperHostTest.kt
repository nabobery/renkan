package app.renkan.source

import app.renkan.activation.TrialAnswer
import app.renkan.activation.TrialOutcome
import app.renkan.catalog.SourceId
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/**
 * The helper's host in this process, over streams of the test's own. No extension package reaches it: the only
 * code it gets is [TestCode]'s, whose one class is four bytes that no JVM can define, so nothing it is sent runs.
 */
internal class HelperHostTest {
    /** One direction of a pipe: what is written comes out of [input] in order, and [close] ends it. */
    private class Pipe : OutputStream() {
        private val chunks = LinkedBlockingQueue<ByteArray>()

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > 0) chunks.put(bytes.copyOfRange(offset, offset + length))
        }

        override fun close() = chunks.put(END)

        val input: InputStream = object : InputStream() {
            private var current = ByteArray(0)
            private var at = 0

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (at == current.size) {
                    current = chunks.take()
                    at = 0
                    if (current === END) {
                        chunks.put(END)
                        return -1
                    }
                }
                val count = minOf(length, current.size - at)
                current.copyInto(bytes, offset, at, at + count)
                at += count
                return count
            }
        }

        private companion object {
            val END = ByteArray(0)
        }
    }

    private val toHost = Pipe()
    private val fromHost = Pipe()
    private val writer = HelperFrameWriter(toHost)
    private val reader = HelperFrameReader(fromHost.input, HelperSide.Parent)

    private fun send(vararg frames: HelperFrame) {
        frames.forEach(writer::write)
        writer.flush()
    }

    private fun sendCode(code: HelperCodeStream) = code.frames().forEach { send(HelperFrame(HelperFrameType.Code, 0, it)) }

    /** Runs the host until it returns or throws, and returns what it threw. */
    private fun host(block: suspend () -> Unit): Throwable? = runBlocking {
        withTimeout(30.seconds) {
            val host = async(Dispatchers.IO) { runCatching { runInterruptible { HelperHost(toHost.input, fromHost).run() } }.exceptionOrNull() }
            try {
                block()
            } finally {
                toHost.close()
            }
            host.await()
        }
    }

    private suspend fun next(): HelperFrame? = runInterruptible(Dispatchers.IO) { reader.next() }

    /** The answer on [id], joined across its frames, once it ended. */
    private suspend fun answer(id: Int): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val frame = checkNotNull(next()) { "The host ended before its answer did." }
            assertEquals(id, frame.id)
            if (frame.type == HelperFrameType.AnswerEnd) return bytes.toByteArray()
            assertEquals(HelperFrameType.Answer, frame.type)
            bytes.write(frame.payload)
        }
    }

    @Test
    fun aTrialIsAnsweredWithWhyItsCodeDidNotStartAndCloseEndsTheHost() {
        val failure = host {
            assertEquals(HelperFrameType.Hello, next()?.type)
            val code = TestCode.stream()
            send(HelperFrame(HelperFrameType.Trial, 0, HelperWire.trial(code.manifest)))
            sendCode(code)
            val report = assertIs<TrialOutcome.Failed>(TrialAnswer.decode(FramedInput(answer(0).inputStream()).readAtMost(TrialAnswer.MAX_BYTES))?.outcome)
            assertTrue("ClassFormatError" in report.reason, report.reason)
            send(HelperFrame(HelperFrameType.Close, 0))
        }
        assertNull(failure)
    }

    @Test
    fun codeBeforeAnyTrialOrOpenBreaksTheProtocol() {
        val failure = host {
            assertEquals(HelperFrameType.Hello, next()?.type)
            sendCode(TestCode.stream())
        }
        assertIs<HelperProtocolException>(failure)
    }

    @Test
    fun aSecondTrialBreaksTheProtocol() {
        val failure = host {
            assertEquals(HelperFrameType.Hello, next()?.type)
            val payload = HelperWire.trial(TestCode.stream().manifest)
            send(HelperFrame(HelperFrameType.Trial, 0, payload), HelperFrame(HelperFrameType.Trial, 0, payload))
        }
        assertIs<HelperProtocolException>(failure)
    }

    @Test
    fun aCallDuringATrialBreaksTheProtocol() {
        val failure = host {
            assertEquals(HelperFrameType.Hello, next()?.type)
            send(HelperFrame(HelperFrameType.Trial, 0, HelperWire.trial(TestCode.stream().manifest)), HelperFrame(HelperFrameType.Call, 1, HelperWire.call(SourceCall.Popular, byteArrayOf(1))))
        }
        assertIs<HelperProtocolException>(failure)
    }

    @Test
    fun anOpenWhoseCodeCannotStartAnswersWithTheFailureAndThenAnyCallFailsToo() {
        val failure = host {
            assertEquals(HelperFrameType.Hello, next()?.type)
            val code = TestCode.stream()
            send(HelperFrame(HelperFrameType.Open, 0, checkNotNull(HelperWire.open(SourceId(1), emptyMap(), code.manifest))))
            sendCode(code)
            // Code that no JVM can define fails to link, which the open answers as unsupported.
            val opened = assertFailsWith<SourceFailure> { FramedInput(answer(0).inputStream()).readAtMost(1 shl 20) }
            assertEquals(SourceProblem.Unsupported, opened.problem)
            send(HelperFrame(HelperFrameType.Call, 1, HelperWire.call(SourceCall.Popular, byteArrayOf(1))))
            assertFailsWith<SourceFailure> { FramedInput(answer(1).inputStream()).readAtMost(1 shl 20) }
        }
        assertNull(failure)
    }

    @Test
    fun theHostEndsWhenItsInputDoes() {
        assertNull(host { assertEquals(HelperFrameType.Hello, next()?.type) })
    }

    @Test
    fun aVersionsResourcesAreServedFromItsCodeAndItsClassesOnlyFromThere() {
        val code = HelperCode(TestCode.digest, listOf("test.Source"), mapOf("data/one.txt" to byteArrayOf(1, 2, 3), "test/Source.class" to byteArrayOf(0xCA.toByte())))
        val loader = HelperClassLoader(code, ClassLoader.getPlatformClassLoader())
        val resource = checkNotNull(loader.getResource("data/one.txt"))
        assertEquals("package", resource.protocol)
        assertContentEquals(byteArrayOf(1, 2, 3), resource.openStream().use { it.readBytes() })
        assertContentEquals(byteArrayOf(1, 2, 3), loader.getResourceAsStream("data/one.txt")!!.use { it.readBytes() })
        assertEquals(1, loader.getResources("data/one.txt").toList().size)
        assertNull(loader.getResource("data/missing.txt"))
        assertFailsWith<ClassNotFoundException> { loader.loadClass("test.Missing") }
        // A class of Renkan's own is not there, though this test's loader has it.
        assertFailsWith<ClassNotFoundException> { loader.loadClass(HelperHost::class.java.name) }
        assertEquals(String::class.java, loader.loadClass("java.lang.String"))
    }
}
