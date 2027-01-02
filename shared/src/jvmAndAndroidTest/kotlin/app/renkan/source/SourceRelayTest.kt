package app.renkan.source

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class SourceRelayTest : SourceNetworkFixture() {
    /** Each line carries one answer, from the guest for a call or to it for a fetch. */
    private class Pipe(private val closeInput: Boolean = true) : SourceLine {
        val reading = CompletableDeferred<Unit>()
        val writingBody = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val closes = AtomicInteger()
        override val input = object : PipedInputStream() {
            override fun read(): Int {
                reading.complete(Unit)
                return super.read()
            }
        }
        override val output = object : PipedOutputStream(input) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (input.available() + length > 1024) writingBody.complete(Unit)
                super.write(bytes, offset, length)
            }
        }

        fun answer(bytes: ByteArray) = FramedOutput(output).run {
            write(bytes)
            finish()
        }

        override fun close() {
            closes.incrementAndGet()
            if (closeInput) input.close()
            output.close()
            closed.complete(Unit)
        }
    }

    private class FakeGuest : SourceGuest {
        var next = Pipe()
        val calls = mutableListOf<Pair<Int, SourceCall>>()
        val cancelled = CopyOnWriteArrayList<Int>()
        var callFailure: SourceFailure? = null
        override var died = false
        var onEnd: () -> Unit = {}
        var ended = false

        override fun call(number: Int, kind: SourceCall, argument: ByteArray): SourceLine {
            calls += number to kind
            callFailure?.let {
                died = true
                throw it
            }
            return next
        }

        override fun cancel(number: Int) {
            cancelled += number
        }

        override suspend fun end() {
            onEnd()
            ended = true
        }
    }

    private class Deadline(private val ignoreCancellation: Boolean = false) {
        val duration = CompletableDeferred<Duration>()
        private val waiting = CompletableDeferred<Job>()
        private val over = CompletableDeferred<Unit>()

        suspend fun await(left: Duration) {
            waiting.complete(currentCoroutineContext().job)
            duration.complete(left)
            if (ignoreCancellation) withContext(NonCancellable) { over.await() } else over.await()
        }

        fun release() {
            over.complete(Unit)
        }

        suspend fun pass() {
            release()
            waiting.await().join()
        }
    }

    private val guest = FakeGuest()
    private val image = Deadline(ignoreCancellation = true)
    private val unread = Deadline()
    private val request = FetchRequest("GET", "$address/body", emptyList(), null).toBytes()

    private fun running(timeout: Duration = 30.seconds, test: suspend CoroutineScope.(SourceRelay) -> Unit) = runBlocking {
        val relay = SourceRelay(guest, broker(), timeout, imageDeadline = image::await, unreadDeadline = unread::await)
        try {
            withTimeout(10.seconds) { test(relay) }
        } finally {
            image.release()
            unread.release()
            if (!guest.ended) relay.end()
        }
    }

    private fun SourceRelay.fetch(number: Int) = Pipe().also { fetch(number, request, it) }

    private fun largeBody() {
        respond = { it.answer(200, ByteArray(32 * 1024)) }
    }

    @Test
    fun openingAcceptsOneFramedByteAndClosesTheLine() = running { relay ->
        val line = Pipe()
        line.answer(byteArrayOf(1))
        relay.awaitOpen(line, 5.seconds)
        assertTrue(line.closed.isCompleted)
    }

    @Test
    fun openingCannotClaimASignInWithoutARequest() = running { relay ->
        val line = Pipe()
        FramedOutput(line.output).fail(SourceFailure(SourceProblem.SignInNeeded))
        assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { relay.awaitOpen(line, 5.seconds) }.problem)
    }

    @Test
    fun imageBodyCannotClaimAnUnapprovedSite() = running { relay ->
        guest.next.answer(SourceWire.bytes { writeLong(-1) })
        FramedOutput(guest.next.output).fail(SourceFailure(SourceProblem.OriginNotApproved))
        relay.cover(address).use {
            assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { it.bytes.read() }.problem)
        }
    }

    @Test
    fun serverDenialsCountOnlyDuringTheCallThatSawThem() = running { relay ->
        for ((status, problem) in listOf(401 to SourceProblem.SignInNeeded, 403 to SourceProblem.NotPermitted, null to SourceProblem.AddressRefused)) {
            val line = Pipe()
            guest.next = line
            val call = async { assertFailsWith<SourceFailure> { relay.abilities() } }
            line.reading.await()
            val fetch = if (status == null) {
                Pipe().also { relay.fetch(1, FetchRequest("GET", "https://elsewhere.example/", emptyList(), null).toBytes(), it) }
            } else {
                respond = { it.answer(status, byteArrayOf()) }
                relay.fetch(1)
            }
            fetch.closed.await()
            FramedOutput(line.output).fail(SourceFailure(problem))
            assertEquals(problem, call.await().problem)

            guest.next = Pipe().apply { FramedOutput(output).fail(SourceFailure(problem)) }
            assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        }
    }

    @Test
    fun oneSignInRequestSupportsBothOverlappingCalls() = running { relay ->
        val first = guest.next
        val abilities = async { assertFailsWith<SourceFailure> { relay.abilities() } }
        first.reading.await()
        val second = Pipe()
        guest.next = second
        val titles = async { assertFailsWith<SourceFailure> { relay.titles(SourceQuery.Popular, 1) } }
        second.reading.await()

        respond = { it.answer(401, byteArrayOf()) }
        relay.fetch(1).closed.await()
        FramedOutput(second.output).fail(SourceFailure(SourceProblem.SignInNeeded))
        assertEquals(SourceProblem.SignInNeeded, titles.await().problem)

        FramedOutput(first.output).fail(SourceFailure(SourceProblem.SignInNeeded))
        assertEquals(SourceProblem.SignInNeeded, abilities.await().problem)
        assertEquals(1, seen.size)
    }

    @Test
    fun openingWithoutAnAnswerTimesOutAndClosesTheLine() = running { relay ->
        val line = Pipe()
        val failure = assertFailsWith<SourceFailure> { relay.awaitOpen(line, 100.milliseconds) }
        assertEquals(SourceProblem.TimedOut, failure.problem)
        assertTrue(line.closed.isCompleted)
    }

    @Test
    fun seventeenthFetchIsRefusedAndEndClosesAllSixteenBeforeEndingTheGuest() = running { relay ->
        largeBody()
        val open = (1..16).map { relay.fetch(it) }
        open.forEach { it.writingBody.await() }
        assertTrue(relay.fetch(17).closed.isCompleted)
        assertEquals(16, seen.size)
        assertTrue(open.none { it.closed.isCompleted })
        guest.onEnd = { assertTrue(open.all { it.closed.isCompleted }) }
        relay.end()
        assertTrue(guest.ended)
        assertTrue(relay.ended)
    }

    @Test
    fun duplicateIsRefusedAndAbortStillEndsTheOriginal() = running { relay ->
        largeBody()
        val first = relay.fetch(7)
        first.writingBody.await()
        assertTrue(relay.fetch(7).closed.isCompleted)
        assertFalse(first.closed.isCompleted)
        relay.abort(7)
        first.closed.await()
        assertEquals(1, seen.size)
    }

    @Test
    fun malformedRequestClosesItsLineWithoutAskingTheServer() = running { relay ->
        val line = Pipe()
        relay.fetch(1, byteArrayOf(0), line)
        assertTrue(line.closed.isCompleted)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun noFetchIsAdmittedDuringOrAfterGuestShutdown() = running { relay ->
        guest.onEnd = {
            assertTrue(relay.ended)
            assertTrue(relay.fetch(2).closed.isCompleted)
        }
        relay.end()
        assertTrue(relay.fetch(1).closed.isCompleted)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun unreadBodyIsClosedAfterTheBrokerDeadlineAndGrace() = running { relay ->
        largeBody()
        val line = relay.fetch(1)
        line.writingBody.await()
        assertEquals(21.seconds, unread.duration.await())
        assertFalse(line.closed.isCompleted)
        unread.pass()
        assertTrue(line.closed.isCompleted)
        assertFalse(relay.ended)
    }

    @Test
    fun readingTheWholeFetchCancelsItsWatchdog() = running { relay ->
        largeBody()
        val line = Pipe(closeInput = false)
        line.input.use { answer ->
            relay.fetch(1, request, line)
            line.writingBody.await()
            unread.duration.await()
            assertEquals(200, FetchHead.read(FramedInput(answer).readBytes())?.status)
            assertContentEquals(ByteArray(32 * 1024), FramedInput(answer).readBytes())
        }
        line.closed.await()
        assertEquals(1, line.closes.get())
        unread.pass()
        assertEquals(1, line.closes.get())
        assertFalse(relay.ended)
    }

    @Test
    fun timedOutCallIsAbandonedAndTheNextNeverReachesTheGuest() = running(Duration.ZERO) { relay ->
        assertEquals(SourceProblem.TimedOut, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        assertTrue(guest.next.closed.isCompleted)
        assertEquals(listOf(1), guest.cancelled)
        assertTrue(relay.ended)
        assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        assertEquals(listOf(1 to SourceCall.Abilities), guest.calls)
    }

    @Test
    fun oversizedAnswerIsRefusedWithoutLosingTheSource() = running { relay ->
        val line = guest.next
        val writer = workers.submit {
            line.output.use { FramedOutput(it).write(ByteArray(SourceWire.MAX_ANSWER_BYTES + 1)) }
        }
        assertEquals(SourceProblem.TooLarge, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        writer.get()
        assertTrue(line.closed.isCompleted)
        assertEquals(listOf(1), guest.cancelled)
        assertFalse(relay.ended)
    }

    @Test
    fun cancellingWhileReadingClosesTheLineAndCancelsOnlyThatCall() = running { relay ->
        val line = guest.next
        val call = launch { relay.abilities() }
        line.reading.await()
        call.cancelAndJoin()
        assertTrue(line.closed.isCompleted)
        assertEquals(listOf(1), guest.cancelled)
        val answer = SourceAbilities(true, emptyList())
        guest.next = Pipe().apply { answer(SourceWire.write(answer)) }
        assertEquals(answer, relay.abilities())
        assertEquals(listOf(1, 2), guest.calls.map { it.first })
        assertEquals(listOf(1), guest.cancelled)
    }

    @Test
    fun guestDeathPreventsAnotherCall() = running { relay ->
        guest.died = true
        assertTrue(relay.ended)
        assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        assertTrue(guest.calls.isEmpty())
    }

    @Test
    fun failedSendPropagatesWithoutCancellingAnUnsentCall() = running { relay ->
        val failure = SourceFailure(SourceProblem.Failed)
        guest.callFailure = failure
        assertSame(failure, assertFailsWith<SourceFailure> { relay.abilities() })
        assertTrue(guest.cancelled.isEmpty())
        assertTrue(relay.ended)
    }

    @Test
    fun cutAnswerLosesTheSource() = running { relay ->
        guest.next.output.close()
        assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        assertTrue(relay.ended)
        assertEquals(listOf(1), guest.cancelled)
    }

    @Test
    fun wholeImageWinsAgainstTheDeadlineAndClose() = running { relay ->
        val bytes = byteArrayOf(1, 2, 3)
        guest.next.answer(SourceWire.bytes { writeLong(bytes.size.toLong()) })
        guest.next.answer(bytes)
        relay.image(SourcePage(0, "", address)).use {
            image.duration.await()
            assertEquals(3L, it.byteCount)
            assertContentEquals(bytes, it.bytes.readBytes())
            image.pass()
            assertEquals(-1, it.bytes.read())
        }
        assertTrue(guest.next.closed.isCompleted)
        assertTrue(guest.cancelled.isEmpty())
        assertFalse(relay.ended)
    }

    @Test
    fun lateImageLosesTheSourceAndReportsTimeout() = running { relay ->
        guest.next.answer(SourceWire.bytes { writeLong(-1) })
        relay.cover(address).use {
            image.pass()
            assertTrue(guest.next.closed.isCompleted)
            assertEquals(SourceProblem.TimedOut, assertFailsWith<SourceFailure> { it.bytes.read() }.problem)
        }
        assertEquals(listOf(1), guest.cancelled)
        assertTrue(relay.ended)
    }

    @Test
    fun closingAnIncompleteImageWinsAgainstTheDeadline() = running { relay ->
        guest.next.answer(SourceWire.bytes { writeLong(-1) })
        val cover = relay.cover(address)
        image.duration.await()
        cover.close()
        image.pass()
        cover.close()
        assertEquals(listOf(1 to SourceCall.Cover), guest.calls)
        assertTrue(guest.next.closed.isCompleted)
        assertEquals(listOf(1), guest.cancelled)
        assertFalse(relay.ended)
    }
}
