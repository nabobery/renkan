package app.renkan.source

import app.renkan.activation.ProvidedSource
import app.renkan.activation.TrialAnswer
import app.renkan.activation.TrialOutcome
import app.renkan.activation.TrialReport
import app.renkan.catalog.SourceId
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

internal class HelperConnectionTest {
    /** What a helper sends, frame by frame as the test decides. */
    private class Feed : InputStream() {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        private var current = ByteArray(0)
        private var at = 0

        fun send(vararg frames: HelperFrame) {
            chunks.put(ByteArrayOutputStream().also { out -> HelperFrameWriter(out).let { writer -> frames.forEach(writer::write) } }.toByteArray())
        }

        fun end() = chunks.put(END)

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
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

        private companion object {
            val END = ByteArray(0)
        }
    }

    /** A pipe the helper stopped reading: the first write blocks the writer thread until [release]. */
    private class Stalled : OutputStream() {
        val stalled = CompletableDeferred<Unit>()
        private val released = CountDownLatch(1)

        fun release() = released.countDown()

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            stalled.complete(Unit)
            released.await()
        }
    }

    private val lost = CompletableDeferred<IOException>()
    private val feed = Feed()

    private val made = mutableListOf<HelperConnection>()

    /** Runs [block], then ends every connection it made and the helper's output, so no reader or writer thread outlives the test. */
    private fun test(block: suspend CoroutineScope.() -> Unit) = try {
        runBlocking { withTimeout(30.seconds) { block() } }
    } finally {
        made.forEach { it.shutdown(IOException("The test ended.")) }
        feed.end()
    }

    private fun framed(bytes: ByteArray) = ByteArrayOutputStream().also { FramedOutput(it).run { write(bytes); finish() } }.toByteArray()

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(10)
    }

    private fun connection(output: OutputStream = OutputStream.nullOutputStream(), maxQueuedRequestBytes: Int = 1_000_000, maxQueuedFetchBytes: Int = 1_000_000, answered: (Int) -> Unit = {}) =
        HelperConnection(feed, output, lost = { lost.complete(it) }, answered = answered, maxQueuedRequestBytes = maxQueuedRequestBytes, maxQueuedFetchBytes = maxQueuedFetchBytes).also(made::add)

    private val noFetches = object : HelperFetches {
        override fun fetch(number: Int, request: ByteArray, line: SourceLine) = line.close()
        override fun abort(number: Int) = Unit
    }

    /** Opens the source and ends the open's answer, as a helper that opened it would. */
    private suspend fun HelperConnection.opened() = apply {
        open(SourceId(1), emptyMap(), TestCode.stream(), noFetches)
        feed.send(HelperFrame(HelperFrameType.AnswerEnd, 0))
        until { !answering(0) }
    }

    @Test
    fun anAnswerThatHadNotEndedGivesNothingOnceTheConnectionIsLostAndOneThatEndedGivesItAll() = test {
        val connection = connection().apply { start() }
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        connection.awaitHello()
        connection.opened()
        val whole = connection.call(1, SourceCall.Popular, byteArrayOf(1))
        val cut = connection.call(2, SourceCall.Popular, byteArrayOf(2))
        feed.send(HelperFrame(HelperFrameType.Answer, 1, framed(byteArrayOf(5))), HelperFrame(HelperFrameType.AnswerEnd, 1))
        feed.send(HelperFrame(HelperFrameType.Answer, 2, framed(byteArrayOf(6))))
        // Usage counts only answers that have not ended, so this is what call 2 holds.
        until { !connection.answering(1) && connection.usage.bufferedBytes == framed(byteArrayOf(0)).size }
        feed.end()
        assertIs<EOFException>(lost.await())
        assertFailsWith<IOException> { cut.input.read() }
        assertContentEquals(byteArrayOf(5), FramedInput(whole.input).readAtMost(10))
        assertEquals(-1, whole.input.read())
    }

    @Test
    fun nothingIsReadBeforeTheConnectionStarts() = test {
        feed.end()
        val connection = connection()
        // Whoever owns it may not be ready to hear that it was lost.
        delay(200)
        assertFalse(lost.isCompleted)
        connection.start()
        assertIs<EOFException>(lost.await())
    }

    @Test
    fun callsMayArriveInAnyOrderOfTheirNumbers() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }.opened()
        val second = connection.call(2, SourceCall.Popular, byteArrayOf(2))
        val first = connection.call(1, SourceCall.Popular, byteArrayOf(1))
        assertFailsWith<SourceFailure> { connection.call(1, SourceCall.Popular, byteArrayOf(1)) }
        feed.send(
            HelperFrame(HelperFrameType.Answer, 1, framed(byteArrayOf(1))), HelperFrame(HelperFrameType.AnswerEnd, 1),
            HelperFrame(HelperFrameType.Answer, 2, framed(byteArrayOf(2))), HelperFrame(HelperFrameType.AnswerEnd, 2),
        )
        assertContentEquals(byteArrayOf(1), FramedInput(first.input).readAtMost(16))
        assertContentEquals(byteArrayOf(2), FramedInput(second.input).readAtMost(16))
        assertFailsWith<SourceFailure> { connection.call(2, SourceCall.Popular, byteArrayOf(2)) }
        assertFalse(lost.isCompleted)

        feed.send(HelperFrame(HelperFrameType.AnswerEnd, 1))
        assertEquals("Call 1 had its answer ended already.", assertIs<HelperProtocolException>(lost.await()).message)
    }

    @Test
    fun aCallNumberHeldBackForeverLeavesABoundedHistory() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }.opened()
        // Number 1 is taken but never called, as by a caller cancelled in between.
        val last = HelperConnection.MAX_REMEMBERED_CALLS + 10
        for (number in 2..last) {
            connection.call(number, SourceCall.Popular, byteArrayOf(1))
            feed.send(HelperFrame(HelperFrameType.AnswerEnd, number))
            until { connection.usage.calls == 0 }
            assertTrue(connection.rememberedCalls <= HelperConnection.MAX_REMEMBERED_CALLS, "$number")
        }
        // The history moved past it, so it is refused now, as is every number used again.
        assertFailsWith<SourceFailure> { connection.call(1, SourceCall.Popular, byteArrayOf(1)) }
        assertFailsWith<SourceFailure> { connection.call(2, SourceCall.Popular, byteArrayOf(1)) }
        assertFailsWith<SourceFailure> { connection.call(last, SourceCall.Popular, byteArrayOf(1)) }
        connection.call(last + 1, SourceCall.Popular, byteArrayOf(1))
        assertFalse(lost.isCompleted)
    }

    /** What the writer sent, which a test reads back as the helper would. */
    private class Captured : OutputStream() {
        private val bytes = ByteArrayOutputStream()
        val size: Int get() = synchronized(bytes) { bytes.size() }
        fun frames(): List<HelperFrame> {
            val reader = HelperFrameReader(java.io.ByteArrayInputStream(synchronized(bytes) { bytes.toByteArray() }), HelperSide.Helper)
            return generateSequence { reader.next() }.toList()
        }
        override fun write(byte: Int) = synchronized(bytes) { bytes.write(byte) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) = synchronized(this.bytes) { this.bytes.write(bytes, offset, length) }
    }

    @Test
    fun theCodeFollowsItsOpenWholeBeforeAnyCallAndCountsAgainstNoAllowance() = test {
        val output = Captured()
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        // Far less room for requests than the code takes.
        val connection = connection(output, maxQueuedRequestBytes = 4_000).apply { start() }
        val resource = ByteArray(5 * HelperWire.MAX_DATA + 3) { (it % 253).toByte() }
        val stream = TestCode.stream("r/large.bin" to resource)
        connection.open(SourceId(1), mapOf("lang" to "en"), stream, noFetches)
        // Accepted within the allowance, which counts only the open and the call.
        connection.call(1, SourceCall.Popular, byteArrayOf(7))
        val open = HelperWire.open(SourceId(1), mapOf("lang" to "en"), stream.manifest)!!
        assertTrue(connection.usage.queuedRequestBytes <= open.size + 2)

        val codeFrames = TestCode.stream("r/large.bin" to resource).frames().asSequence().toList()
        val expected = HelperWire.HEADER_BYTES * (codeFrames.size + 2) + open.size + codeFrames.sumOf { it.size } + 2
        until { output.size == expected }
        val frames = output.frames()
        assertEquals(HelperFrameType.Open, frames.first().type)
        assertEquals(HelperFrameType.Call, frames.last().type)
        val code = frames.subList(1, frames.size - 1)
        assertTrue(code.all { it.type == HelperFrameType.Code && it.id == 0 && it.payload.size <= HelperWire.MAX_DATA })
        val reader = HelperCodeReader(HelperWire.open(frames.first().payload)!!.code)
        code.forEach { reader.take(it.payload) }
        assertContentEquals(TestCode.summary(TestCode.jar("r/large.bin" to resource)), TestCode.summary(reader.code()))
        assertEquals(0, connection.usage.queuedRequestBytes)
        assertFalse(lost.isCompleted)
    }

    @Test
    fun codeThatCannotBeSentEndsTheConnection() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }
        val changed = HelperCodeStream.of(TestCode.digest, listOf("test.Source"), listOf(HelperCodeEntry("test/Source.class", 4) { ByteArray(5) }))!!
        connection.open(SourceId(1), emptyMap(), changed, noFetches)
        val cause = withTimeout(5.seconds) { lost.await() }
        assertEquals("The extension's code could not be sent.", cause.message)
        assertIs<IllegalStateException>(cause.cause)
    }

    @Test
    fun anOpenAnsweredBeforeItsCodeWasSentIsAnsweredOnlyOnceTheCodeIs() = test {
        val output = Stalled()
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val answered = CompletableDeferred<Int>()
        val connection = connection(output, answered = { answered.complete(it) }).apply { start() }
        try {
            val line = connection.open(SourceId(1), emptyMap(), TestCode.stream(), noFetches)
            output.stalled.await()
            feed.send(HelperFrame(HelperFrameType.Answer, 0, framed(byteArrayOf(1))), HelperFrame(HelperFrameType.AnswerEnd, 0))
            // Its answer came whole and ended, and the open stays unanswered while its code waits.
            val (answer, end) = withTimeout(5.seconds) {
                runInterruptible(Dispatchers.IO) { FramedInput(line.input).readAtMost(16) to line.input.read() }
            }
            assertContentEquals(byteArrayOf(1), answer)
            assertEquals(-1, end)
            assertTrue(connection.answering(0))
            assertFalse(answered.isCompleted)

            output.release()
            assertEquals(0, withTimeout(5.seconds) { answered.await() })
            assertFalse(connection.answering(0))
            assertFalse(lost.isCompleted)
        } finally {
            output.release()
        }
    }

    @Test
    fun anAnswerAfterAnOpensEarlyEndBreaksTheProtocolWhileItsCodeWaits() = test {
        val output = Stalled()
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection(output).apply { start() }
        try {
            connection.open(SourceId(1), emptyMap(), TestCode.stream(), noFetches)
            output.stalled.await()
            feed.send(HelperFrame(HelperFrameType.AnswerEnd, 0), HelperFrame(HelperFrameType.Answer, 0, framed(byteArrayOf(1))))
            val cause = withTimeout(5.seconds) { lost.await() }
            assertEquals("Call 0 had its answer ended already.", cause.message)
        } finally {
            output.release()
        }
    }

    @Test
    fun aTrialSendsItsCodeAndTakesNoCallAndNoSecondStart() = test {
        val output = Captured()
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection(output).apply { start() }
        val stream = TestCode.stream()
        connection.trial(stream)
        assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { connection.call(1, SourceCall.Popular, byteArrayOf()) }.problem)
        assertFailsWith<IllegalStateException> { connection.open(SourceId(1), emptyMap(), TestCode.stream(), noFetches) }
        assertFailsWith<IllegalStateException> { connection.trial(TestCode.stream()) }

        val trial = HelperWire.trial(stream.manifest)
        val code = TestCode.stream().frames().asSequence().toList()
        until { output.size == HelperWire.HEADER_BYTES * (code.size + 1) + trial.size + code.sumOf { it.size } }
        val frames = output.frames()
        assertEquals(HelperFrameType.Trial, frames.first().type)
        assertContentEquals(trial, frames.first().payload)
        assertTrue(frames.drop(1).all { it.type == HelperFrameType.Code })
        assertFalse(lost.isCompleted)
    }

    @Test
    fun aTrialsAnswerReachesItsLineAndEndsIt() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }
        val line = connection.trial(TestCode.stream())
        val report = TrialReport(TrialOutcome.Started(listOf(ProvidedSource(SourceId(5), "Five", "en"))))
        feed.send(HelperFrame(HelperFrameType.Answer, 0, framed(TrialAnswer.encode(report))), HelperFrame(HelperFrameType.AnswerEnd, 0))
        val answer = withTimeout(5.seconds) { runInterruptible(Dispatchers.IO) { FramedInput(line.input).readAtMost(TrialAnswer.MAX_BYTES) } }
        assertEquals(report, TrialAnswer.decode(answer))
        until { !connection.answering(0) }
        assertFalse(lost.isCompleted)
    }

    @Test
    fun aFetchDuringATrialBreaksTheProtocolAndReachesNobody() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }
        connection.trial(TestCode.stream())
        feed.send(HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", "https://example.org/", emptyList(), null).toBytes()))
        val cause = withTimeout(5.seconds) { lost.await() }
        assertIs<HelperProtocolException>(cause)
        assertEquals("A fetch came during a trial.", cause.message)
        assertEquals(0, connection.usage.fetches)
    }

    @Test
    fun aCallBeforeTheOpenIsRefusedAndTheOpenStillWorks() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }
        assertFailsWith<SourceFailure> { connection.call(1, SourceCall.Popular, byteArrayOf(1)) }
        assertEquals(0, connection.usage.calls)

        connection.opened()
        val line = connection.call(1, SourceCall.Popular, byteArrayOf(1))
        feed.send(HelperFrame(HelperFrameType.Answer, 1, framed(byteArrayOf(1))), HelperFrame(HelperFrameType.AnswerEnd, 1))
        assertContentEquals(byteArrayOf(1), FramedInput(line.input).readAtMost(16))
        assertFailsWith<IllegalStateException> { connection.open(SourceId(1), emptyMap(), TestCode.stream(), noFetches) }
        assertFalse(lost.isCompleted)
    }

    @Test
    fun answersInOneByteFramesAreKeptInFewChunks() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }.opened()
        val line = connection.call(1, SourceCall.Popular, byteArrayOf(1))
        feed.send(*Array(HelperWire.WINDOW) { HelperFrame(HelperFrameType.Answer, 1, byteArrayOf((it % 251).toByte())) })
        until { connection.usage.bufferedBytes == HelperWire.WINDOW }
        assertTrue(connection.usage.bufferedChunks <= HelperWire.WINDOW / HelperWire.MAX_DATA + 1, "${connection.usage.bufferedChunks}")
        val read = ByteArray(HelperWire.WINDOW)
        var at = 0
        while (at < read.size) at += line.input.read(read, at, read.size - at)
        assertContentEquals(ByteArray(HelperWire.WINDOW) { (it % 251).toByte() }, read)
        // Reading it gave the helper its credit back, so it may send as much again.
        feed.send(*Array(HelperWire.WINDOW) { HelperFrame(HelperFrameType.Answer, 1, byteArrayOf(1)) })
        until { connection.usage.bufferedBytes == HelperWire.WINDOW }
        assertFalse(lost.isCompleted)
    }

    @Test
    fun aFetchThatCannotBeHandledEndsTheConnection() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }
        val fetches = object : HelperFetches {
            override fun fetch(number: Int, request: ByteArray, line: SourceLine) = throw IllegalStateException("Not now.")
            override fun abort(number: Int) = Unit
        }
        connection.open(SourceId(1), emptyMap(), TestCode.stream(), fetches)
        feed.send(HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", "https://example.org/", emptyList(), null).toBytes()))
        val cause = withTimeout(5.seconds) { lost.await() }
        assertEquals("The helper's frame could not be handled.", cause.message)
        assertIs<IllegalStateException>(cause.cause)
        assertFailsWith<SourceFailure> { connection.call(1, SourceCall.Popular, byteArrayOf(1)) }
    }

    @Test
    fun anAnswerForANumberNeverCalledIsNoCallEvenAboveOneThatWas() = test {
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection().apply { start() }.opened()
        connection.call(5, SourceCall.Popular, byteArrayOf(5))
        feed.send(HelperFrame(HelperFrameType.AnswerEnd, 3))
        assertEquals("There is no call 3.", assertIs<HelperProtocolException>(lost.await()).message)
    }

    @Test
    fun queuedRequestsStayWithinTheirAllowanceWhateverWasAnswered() = test {
        val output = Stalled()
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection(output, maxQueuedRequestBytes = 1_000_000).apply { start() }
        try {
            val argument = ByteArray(200_000)
            connection.open(SourceId(1), emptyMap(), TestCode.stream(), noFetches)
            // The writer took the open, and stays in the pipe with it.
            output.stalled.await()
            (1..4).forEach { connection.call(it, SourceCall.Search, argument) }
            assertFailsWith<SourceFailure> { connection.call(5, SourceCall.Search, argument) }
            assertEquals(4 * (argument.size + 1), connection.usage.queuedRequestBytes)

            // A helper may end answers whose calls it never read. Their frames still wait.
            feed.send(*(1..4).map { HelperFrame(HelperFrameType.AnswerEnd, it) }.toTypedArray())
            until { connection.usage.calls == 1 }
            assertFailsWith<SourceFailure> { connection.call(6, SourceCall.Search, argument) }
            assertTrue(connection.usage.queuedRequestBytes <= 1_000_000)
            assertFalse(lost.isCompleted)
        } finally {
            connection.shutdown(IOException("The test ended."))
            feed.end()
            output.release()
        }
    }

    @Test
    fun queuedFetchDataStopsAtItsAllowanceBetweenChunks() = test {
        val output = Stalled()
        feed.send(HelperFrame(HelperFrameType.Hello, 0))
        val connection = connection(output, maxQueuedFetchBytes = 100_000).apply { start() }
        val line = CompletableDeferred<SourceLine>()
        val fetches = object : HelperFetches {
            override fun fetch(number: Int, request: ByteArray, line: SourceLine) = taken(line)
            override fun abort(number: Int) = Unit
            private fun taken(fetch: SourceLine) {
                line.complete(fetch)
            }
        }
        try {
            connection.open(SourceId(1), emptyMap(), TestCode.stream(), fetches)
            output.stalled.await()
            feed.send(HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", "https://example.org/", emptyList(), null).toBytes()))
            val fetch = line.await()
            val ended = CompletableDeferred<Result<Unit>>()
            thread(isDaemon = true) {
                ended.complete(
                    runCatching {
                        fetch.output.write(ByteArray(200_000))
                        fetch.output.flush()
                    },
                )
            }
            until { connection.usage.queuedFetchBytes == 100_000 }
            // It waits for room rather than going past it.
            delay(200)
            assertEquals(100_000, connection.usage.queuedFetchBytes)
            assertFalse(ended.isCompleted)

            connection.shutdown(IOException("The test ended."))
            assertIs<IOException>(ended.await().exceptionOrNull())
        } finally {
            connection.shutdown(IOException("The test ended."))
            feed.end()
            output.release()
        }
    }
}
