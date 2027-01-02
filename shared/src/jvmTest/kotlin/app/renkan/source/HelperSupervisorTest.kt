package app.renkan.source

import app.renkan.activation.TrialAnswer
import app.renkan.activation.TrialOutcome
import app.renkan.activation.TrialReport
import app.renkan.catalog.SourceId
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class HelperSupervisorTest : SourceNetworkFixture() {
    private val java = Path(System.getProperty("java.home"), "bin", "java").toString()
    private val limits = HelperLimits(connect = 20.seconds, call = 20.seconds, gracefulEnd = 2.seconds, exitConfirm = 5.seconds)

    /** Starts the helpers in [modes] in turn, and remembers their process IDs. */
    private inner class Scripted(vararg modes: String) : HelperLauncher {
        private val left = ArrayDeque(modes.toList())
        val pids = CopyOnWriteArrayList<Long>()

        override fun start(): HelperProcess = ChildProcessLauncher(
            listOf(java, "-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"), ScriptedHelper::class.java.name) +
                left.removeFirst().split(' '),
        ).start().also { pids += it.pid }
    }

    /**
     * A helper that is no process. It says hello unless told not to, then waits to be ended, or [ends]
     * its output at once. The system confirms its end only if [confirms].
     */
    private class FakeProcess(private val confirms: Boolean, hello: Boolean = true, private val ends: Boolean = false) : HelperProcess {
        val killed = CountDownLatch(1)
        val reading = CompletableDeferred<Unit>()
        override val pid = 4242L
        override val input: InputStream = object : InputStream() {
            private val greeting = ByteArrayInputStream(if (hello) java.io.ByteArrayOutputStream().also { HelperFrameWriter(it).write(HelperFrame(HelperFrameType.Hello, 0)) }.toByteArray() else ByteArray(0))
            override fun read(): Int {
                reading.complete(Unit)
                return greeting.read().takeIf { it != -1 } ?: run {
                    if (!ends) killed.await()
                    -1
                }
            }
        }
        override val output: OutputStream = OutputStream.nullOutputStream()
        override fun killTree() = killed.countDown()
        override fun awaitExit(timeout: Duration): Boolean = confirms && killed.count == 0L
    }

    /**
     * A helper that is no process and stops reading within its code, whatever the pipe could hold: it
     * says hello, takes the open and one Code frame whole, then holds the writer in the next until it is
     * ended. If it [answersEarly], it ends the open's answer as it stops reading.
     */
    private class StopsReadingCode(private val answersEarly: Boolean) : HelperProcess {
        private val killed = CountDownLatch(1)
        private val toParent = LinkedBlockingQueue<ByteArray>()
        private var codeFrames = 0

        /** Completes once one Code frame went through whole and the writer is held in the next. */
        val codeBegan = CompletableDeferred<Unit>()

        init {
            toParent.put(frames(HelperFrame(HelperFrameType.Hello, 0)))
        }

        private fun frames(vararg frames: HelperFrame) = java.io.ByteArrayOutputStream().also { out -> HelperFrameWriter(out).let { writer -> frames.forEach(writer::write) } }.toByteArray()

        override val pid = 4343L
        override val input: InputStream = object : InputStream() {
            private var current = ByteArray(0)
            private var at = 0

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (at == current.size) {
                    current = toParent.take()
                    at = 0
                    if (current.isEmpty()) return (-1).also { toParent.put(current) }
                }
                val count = minOf(length, current.size - at)
                current.copyInto(bytes, offset, at, at + count)
                at += count
                return count
            }
        }
        override val output: OutputStream = object : OutputStream() {
            override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (killed.count == 0L) throw IOException("The helper is gone.")
                val codeHeader = length == HelperWire.HEADER_BYTES && bytes[offset + 1] == HelperFrameType.Code.code.toByte()
                if (!codeHeader || ++codeFrames < 2) return
                if (answersEarly) {
                    val answer = java.io.ByteArrayOutputStream().also { FramedOutput(it).run { write(byteArrayOf(1)); finish() } }.toByteArray()
                    toParent.put(frames(HelperFrame(HelperFrameType.Answer, 0, answer), HelperFrame(HelperFrameType.AnswerEnd, 0)))
                }
                codeBegan.complete(Unit)
                killed.await()
                throw IOException("The helper is gone.")
            }
        }

        override fun killTree() {
            killed.countDown()
            toParent.put(ByteArray(0))
        }

        override fun awaitExit(timeout: Duration): Boolean = killed.count == 0L
    }

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private val guests = CopyOnWriteArrayList<DesktopGuest>()

    /**
     * Starts a helper that the test ends however it ends, so no helper outlives it. Unless told not to,
     * it opens the source too, without waiting for the helper's answer, since calls come after the open.
     */
    private suspend fun HelperSupervisor.started(open: Boolean = true): DesktopGuest = start().also { guest ->
        guests += guest
        if (open) guest.open(SourceId(1), emptyMap(), TestCode.jar(), SourceRelay(guest, broker(), 20.seconds, imageDeadline = { delay(it) }))
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        try {
            withTimeout(60.seconds) { block() }
        } finally {
            withContext(NonCancellable) { guests.forEach { runCatching { it.end() } } }
        }
    }

    /** Polls [condition] until it holds, since a connection has no signal for each allowance it returns. */
    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(10)
    }

    private suspend fun DesktopGuest.relay(callTimeout: Duration = 20.seconds): SourceRelay = SourceRelay(this, broker(maxBody = 8_000_000), callTimeout, imageDeadline = { delay(it) }).also { relay ->
        relay.awaitOpen(open(SourceId(1), mapOf("lang" to "en"), TestCode.jar(), relay), 20.seconds)
    }

    private fun body(size: Int) = ByteArray(size) { (it * 31 + size).toByte() }

    private fun page(size: Int) = SourcePage(0, "$address/$size", "$address/$size")

    private fun answerWithSizedBodies() {
        respond = { exchange -> exchange.answer(200, body(exchange.requestURI.path.trimStart('/').toInt())) }
    }

    private fun DesktopGuest.echo(number: Int, argument: ByteArray): ByteArray = call(number, SourceCall.Popular, argument).use { FramedInput(it.input).readAtMost(1 shl 20) }

    private suspend fun assertEndedAndGone(guest: DesktopGuest) {
        assertTrue(guest.awaitExit())
        assertTrue(guest.died)
        assertFalse(alive(guest.pid))
    }

    private suspend fun assertBrokeTheProtocol(guest: DesktopGuest, saying: String) {
        withTimeout(15.seconds) { assertEndedAndGone(guest) }
        val cause = assertIs<HelperProtocolException>(guest.endedBecause)
        assertTrue(saying in cause.message.orEmpty(), cause.message)
    }

    /** Holds every answer of the server until the test ends, so nothing of a fetch reaches the helper. */
    private fun holdAnswers(): CountDownLatch = CountDownLatch(1).also { held ->
        respond = { exchange ->
            held.await()
            exchange.answer(200, "ok".encodeToByteArray())
        }
    }

    @Test
    fun anAnswerForACallNeverMadeBreaksTheProtocol() = test {
        val guest = HelperSupervisor(Scripted("unknown-call"), limits).started()
        guest.call(1, SourceCall.Popular, byteArrayOf(1))
        assertBrokeTheProtocol(guest, "There is no call 101")
    }

    @Test
    fun anythingBeforeTheHelloBreaksTheProtocol() = test {
        val failure = assertFailsWith<SourceFailure> { withTimeout(15.seconds) { HelperSupervisor(Scripted("hello-late"), limits).started() } }
        val cause = assertIs<HelperProtocolException>(failure.cause)
        assertTrue("before the helper said hello" in cause.message.orEmpty(), cause.message)
    }

    @Test
    fun aFetchIdThatGoesDownBreaksTheProtocol() = test {
        val held = holdAnswers()
        try {
            val guest = HelperSupervisor(Scripted("fetch-backwards $address/held"), limits).started(open = false)
            val relay = guest.relay()
            assertBrokeTheProtocol(guest, "Fetch 3 came again or out of order")
            relay.end()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun creditBeyondTheWindowBreaksTheProtocol() = test {
        val held = holdAnswers()
        try {
            val guest = HelperSupervisor(Scripted("credit-overflow $address/held"), limits).started(open = false)
            val relay = guest.relay()
            assertBrokeTheProtocol(guest, "Fetch 1 was given more credit than it was sent")
            relay.end()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aCallsWatchdogEndsWithItsAnswer() = test {
        val guest = HelperSupervisor(Scripted("held"), limits).started()
        val line = guest.call(1, SourceCall.Popular, byteArrayOf(1))
        // The helper holds the answer until the next call, so the watchdog is there to see.
        val watcher = assertNotNull(guest.watcher(1))
        assertTrue(watcher.isActive)
        guest.call(2, SourceCall.Popular, byteArrayOf(2)).close()
        assertContentEquals(byteArrayOf(1), line.use { FramedInput(it.input).readAtMost(16) })
        // Without its answer ending it, it would wait for the whole call limit.
        withTimeout(5.seconds) { watcher.join() }
        assertTrue(watcher.isCancelled)
        until { guest.watcher(1) == null }
        assertFalse(guest.died)
        guest.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun aCallIsAnsweredAndAnEndAskedForIsConfirmed() = test {
        val supervisor = HelperSupervisor(Scripted("echo"), limits)
        val guest = supervisor.started()
        assertContentEquals(byteArrayOf(1, 2, 3), guest.echo(1, byteArrayOf(1, 2, 3)))
        assertContentEquals(body(250_000), guest.echo(2, body(250_000)))
        guest.end()
        assertEndedAndGone(guest)
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun aHelperThatCrashesAtStartupFailsItsStartAndTheNextOneRuns() = test {
        val launcher = Scripted("crash", "echo")
        val supervisor = HelperSupervisor(launcher, limits)
        assertEquals(SourceProblem.Unavailable, assertFailsWith<SourceFailure> { supervisor.started() }.problem)
        assertFalse(alive(launcher.pids[0]))
        val guest = supervisor.started()
        assertContentEquals(byteArrayOf(4), guest.echo(1, byteArrayOf(4)))
        guest.end()
    }

    @Test
    fun aHelloInAnotherVersionIsRefusedAndItsHelperEnded() = test {
        val launcher = Scripted("wrong-version")
        val failure = assertFailsWith<SourceFailure> { HelperSupervisor(launcher, limits).started() }
        assertEquals(SourceProblem.Unavailable, failure.problem)
        assertIs<HelperProtocolException>(failure.cause)
        assertFalse(alive(launcher.pids[0]))
    }

    @Test
    fun aHelperThatNeverSaysHelloIsEndedAtTheConnectionCeiling() = test {
        val process = FakeProcess(confirms = true, hello = false)
        val supervisor = HelperSupervisor({ process }, limits.copy(connect = 200.milliseconds))
        assertEquals(SourceProblem.Unavailable, assertFailsWith<SourceFailure> { supervisor.started() }.problem)
        assertEquals(0, process.killed.count)
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun aFrameThatBreaksTheProtocolEndsTheEpochAndItsHelper() = test {
        val broken = mapOf(
            "wrong-type" to "Type 99 is unknown.", "malformed-length" to "Answer cannot carry -1 bytes.",
            "oversize-length" to "Answer cannot carry ${HelperWire.MAX_DATA + 1} bytes.", "duplicate" to "Call 1 had its answer ended already.",
            "flood" to "Call 1 sent more than its credit.",
        )
        for ((mode, saying) in broken) {
            val guest = HelperSupervisor(Scripted(mode), limits).started()
            val line = guest.call(1, SourceCall.Popular, byteArrayOf(7))
            // The first end completes the answer. The second breaks the protocol.
            if (mode == "duplicate") assertContentEquals(byteArrayOf(7), FramedInput(line.input).readAtMost(16))
            // Nothing else is read, so only the helper's frames can end the epoch, and no credit lets a flood go on.
            assertBrokeTheProtocol(guest, saying)
            assertTrue(guest.usage.bufferedBytes <= HelperWire.WINDOW, mode)
        }
    }

    @Test
    fun callsReachTheHelperInAnyOrderOfTheirNumbers() = test {
        val guest = HelperSupervisor(Scripted("echo"), limits).started()
        val second = guest.call(2, SourceCall.Popular, byteArrayOf(2))
        val first = guest.call(1, SourceCall.Popular, byteArrayOf(1))
        assertContentEquals(byteArrayOf(1), first.use { FramedInput(it.input).readAtMost(16) })
        assertContentEquals(byteArrayOf(2), second.use { FramedInput(it.input).readAtMost(16) })
        assertFalse(guest.died)
        guest.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun aHelperThatEndsBeforeItsHelloEndsItsEpochCleanly() = test {
        val process = FakeProcess(confirms = true, hello = false, ends = true)
        val supervisor = HelperSupervisor({ process }, limits)
        val failure = assertFailsWith<SourceFailure> { supervisor.started() }
        assertEquals(SourceProblem.Unavailable, failure.problem)
        assertIs<EOFException>(failure.cause)
        assertEquals(0, process.killed.count)
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun aHelperThatEndsJustAfterItsHelloEndsItsEpochCleanly() = test {
        val process = FakeProcess(confirms = true, ends = true)
        val guest = HelperSupervisor({ process }, limits).started(open = false)
        assertTrue(withTimeout(15.seconds) { guest.awaitExit() })
        assertTrue(guest.died)
        assertIs<EOFException>(guest.endedBecause)
        assertEquals(0, process.killed.count)
    }

    @Test
    fun aHelperThatClosesItsOutputButRunsOnIsEnded() = test {
        val guest = HelperSupervisor(Scripted("close-output"), limits).started(open = false)
        withTimeout(15.seconds) { assertEndedAndGone(guest) }
        assertIs<EOFException>(guest.endedBecause)
    }

    @Test
    fun aHelperThatDiesWithinAFrameIsEnded() = test {
        val guest = HelperSupervisor(Scripted("cut-frame"), limits).started()
        val line = guest.call(1, SourceCall.Popular, byteArrayOf(1))
        withTimeout(15.seconds) { assertEndedAndGone(guest) }
        assertIs<EOFException>(guest.endedBecause)
        assertFailsWith<IOException> { line.input.read() }
    }

    @Test
    fun framesThatArriveAByteAtATimeAreReadWhole() = test {
        val guest = HelperSupervisor(Scripted("dribble"), limits).started()
        assertContentEquals(byteArrayOf(1, 2, 3), guest.echo(1, byteArrayOf(1, 2, 3)))
        assertFalse(guest.died)
        guest.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun cancellingAStartEndsItsHelperAndLetsTheNextOneStart() = test {
        val stuck = FakeProcess(confirms = true, hello = false)
        val next = FakeProcess(confirms = true)
        val processes = ArrayDeque(listOf(stuck, next))
        val supervisor = HelperSupervisor({ processes.removeFirst() }, limits)
        val starting = async { supervisor.started() }
        stuck.reading.await()
        starting.cancelAndJoin()
        val guest = supervisor.started()
        assertEquals(0, stuck.killed.count)
        assertFalse(guest.died)
        guest.end()
        assertTrue(guest.awaitExit())
    }

    @Test
    fun aCallAfterAnEpochEndedNeverReachesTheNextHelper() = test {
        val supervisor = HelperSupervisor(Scripted("flood", "echo"), limits)
        val stale = supervisor.started()
        stale.call(1, SourceCall.Popular, byteArrayOf(1))
        assertBrokeTheProtocol(stale, "Call 1 sent more than its credit.")

        val guest = supervisor.started()
        assertEquals(stale.epochNumber + 1, guest.epochNumber)
        assertFailsWith<SourceFailure> { stale.call(2, SourceCall.Popular, byteArrayOf(2)) }
        stale.cancel(1)
        stale.end()
        assertFalse(guest.died)
        assertContentEquals(byteArrayOf(3), guest.echo(1, byteArrayOf(3)))
        guest.end()
    }

    @Test
    fun aHelperWritingALotOfErrorsStillStarts() = test {
        val guest = HelperSupervisor(Scripted("noisy"), limits).started()
        assertContentEquals(byteArrayOf(5), guest.echo(1, byteArrayOf(5)))
        guest.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun theWatchdogAndTeardownRunWhileEveryIoThreadIsBlocked() = test {
        val held = CountDownLatch(1)
        val threads = System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull()
            ?: maxOf(64, Runtime.getRuntime().availableProcessors())
        val blocked = CountDownLatch(threads)
        // Callers blocked in reads and writes hold the shared IO threads like these.
        val blockers = List(threads) {
            launch(Dispatchers.IO) {
                blocked.countDown()
                held.await()
            }
        }
        try {
            until { blocked.count == 0L }
            val guest = HelperSupervisor(Scripted("silent"), limits.copy(call = 300.milliseconds)).started()
            guest.call(1, SourceCall.Popular, byteArrayOf(1))
            withTimeout(15.seconds) { assertEndedAndGone(guest) }
        } finally {
            held.countDown()
            blockers.joinAll()
        }
    }

    @Test
    fun theVerifiedCodeReachesTheHelperWholeInFramesAlone() = test {
        val guest = HelperSupervisor(Scripted("code"), limits).started(open = false)
        val resource = body(3 * HelperWire.MAX_DATA + 11)
        val jar = TestCode.jar("AndroidManifest.xml" to byteArrayOf(1), "r/連.bin" to resource)
        val relay = SourceRelay(guest, broker(), 20.seconds, imageDeadline = { delay(it) })
        relay.awaitOpen(guest.open(SourceId(1), emptyMap(), jar, relay), 20.seconds)
        // The helper answers with what it received, which only the Code frames carried.
        assertContentEquals(TestCode.summary(jar), guest.echo(1, byteArrayOf()))
        assertFalse(guest.died)
    }

    @Test
    fun codeAHelperWouldRefuseIsNeverSentAndTheEpochRunsOn() = test {
        val guest = HelperSupervisor(Scripted("code"), limits).started(open = false)
        val relay = SourceRelay(guest, broker(), 20.seconds, imageDeadline = { delay(it) })
        val tooMany = TestCode.jar(*Array(HelperCode.MAX_ENTRIES) { "r/$it" to ByteArray(0) })
        assertEquals(SourceProblem.TooLarge, assertFailsWith<SourceFailure> { guest.open(SourceId(1), emptyMap(), tooMany, relay) }.problem)
        val half = ByteArray(HelperCode.MAX_CONTENT / 2)
        val tooLarge = TestCode.jar("r/a" to half, "r/b" to half)
        assertEquals(SourceProblem.TooLarge, assertFailsWith<SourceFailure> { guest.open(SourceId(1), emptyMap(), tooLarge, relay) }.problem)
        assertEquals(0, guest.usage.queuedRequestBytes)

        relay.awaitOpen(guest.open(SourceId(1), emptyMap(), TestCode.jar(), relay), 20.seconds)
        assertContentEquals(TestCode.summary(TestCode.jar()), guest.echo(1, byteArrayOf()))
    }

    @Test
    fun aHelperThatStopsReadingItsCodeIsEndedByTheOpensWatchdog() = test {
        val helper = StopsReadingCode(answersEarly = false)
        val supervisor = HelperSupervisor({ helper }, limits.copy(call = 300.milliseconds))
        val guest = supervisor.started(open = false)
        val jar = TestCode.jar("r/big" to ByteArray(3 * HelperWire.MAX_DATA))
        guest.open(SourceId(1), emptyMap(), jar, SourceRelay(guest, broker(), 20.seconds, imageDeadline = { delay(it) }))
        // The code began to arrive before the helper stopped reading, and only the open's watchdog ends it.
        withTimeout(5.seconds) { helper.codeBegan.await() }
        assertTrue(withTimeout(5.seconds) { guest.awaitExit() })
        val cause = assertIs<HelperProtocolException>(guest.endedBecause)
        assertTrue("Call 0" in cause.message.orEmpty(), cause.message)
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun anOpenAnsweredBeforeItsCodeWasSentKeepsItsWatchdog() = test {
        val helper = StopsReadingCode(answersEarly = true)
        val supervisor = HelperSupervisor({ helper }, limits.copy(call = 300.milliseconds))
        val guest = supervisor.started(open = false)
        val jar = TestCode.jar("r/big" to ByteArray(3 * HelperWire.MAX_DATA))
        val line = guest.open(SourceId(1), emptyMap(), jar, SourceRelay(guest, broker(), 20.seconds, imageDeadline = { delay(it) }))
        withTimeout(5.seconds) { helper.codeBegan.await() }
        // The open's answer came whole and ended while its code still waits to be written.
        withContext(Dispatchers.IO) {
            assertContentEquals(byteArrayOf(1), FramedInput(line.input).readAtMost(16))
            assertEquals(-1, line.input.read())
        }
        assertTrue(withTimeout(5.seconds) { guest.awaitExit() })
        val cause = assertIs<HelperProtocolException>(guest.endedBecause)
        assertTrue("Call 0" in cause.message.orEmpty(), cause.message)
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun aTrialIsAnsweredWithWhatItsCodeCreatedAndItsWatchdogEndsWithTheAnswer() = test {
        val guest = HelperSupervisor(Scripted("echo"), limits).started(open = false)
        val line = guest.trial(TestCode.jar())
        val answer = withContext(Dispatchers.IO) { line.use { FramedInput(it.input).readAtMost(TrialAnswer.MAX_BYTES) } }
        assertEquals(TrialReport(TrialOutcome.Started(listOf(ScriptedHelper.TRIAL_SOURCE))), TrialAnswer.decode(answer))
        until { guest.watcher(0) == null }
        assertFalse(guest.died)
        guest.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun aTrialWithoutAnAnswerIsEndedAtTheTrialLimitWellBeforeACalls() = test {
        val supervisor = HelperSupervisor(Scripted("silent"), limits.copy(trial = 300.milliseconds))
        val guest = supervisor.started(open = false)
        val started = TimeSource.Monotonic.markNow()
        guest.trial(TestCode.jar())
        assertEndedAndGone(guest)
        assertTrue(started.elapsedNow() < limits.call)
        val cause = assertIs<HelperProtocolException>(guest.endedBecause)
        assertEquals("The trial had no whole answer within 300ms.", cause.message)
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun aTrialWokenByItsEpochEndingAlreadySeesWhyItEnded() = test {
        val guest = HelperSupervisor(Scripted("trial-early"), limits.copy(trial = 300.milliseconds)).started(open = false)
        // Unconfined resumes the waiter inside the epoch's own completion, before the rest of the ending runs.
        val seen = async(Dispatchers.Unconfined) {
            assertFailsWith<IOException> { guest.awaitAnsweredWhole() }
            guest.endedBecause
        }
        // More code than any pipe holds, which this helper never reads, so only the trial limit ends the epoch.
        guest.trial(TestCode.jar("large" to ByteArray(4 shl 20))).close()
        assertIs<HelperDeadlineException>(seen.await())
        assertEndedAndGone(guest)
    }

    @Test
    fun aTrialCodeAHelperWouldRefuseIsNeverSent() = test {
        val guest = HelperSupervisor(Scripted("echo"), limits).started(open = false)
        val tooMany = TestCode.jar(*Array(HelperCode.MAX_ENTRIES) { "r/$it" to ByteArray(0) })
        assertEquals(SourceProblem.TooLarge, assertFailsWith<SourceFailure> { guest.trial(tooMany) }.problem)
        assertEquals(0, guest.usage.queuedRequestBytes)
        assertFalse(guest.died)
    }

    @Test
    fun theWatchdogEndsAHelperThatIgnoresEverything() = test {
        val supervisor = HelperSupervisor(Scripted("silent"), limits.copy(call = 300.milliseconds))
        val guest = supervisor.started()
        val line = guest.call(1, SourceCall.Popular, byteArrayOf(1))
        // Nobody ends it: only the watchdog can.
        assertEndedAndGone(guest)
        assertFailsWith<IOException> { line.input.read() }
        assertNull(supervisor.unconfirmedHelper)
    }

    @Test
    fun aHelperThatNeverAnswersTimesOutAndIsKilledWhenItIgnoresTheEnd() = test {
        val guest = HelperSupervisor(Scripted("hang"), limits).started(open = false)
        val relay = guest.relay(callTimeout = 300.milliseconds)
        assertEquals(SourceProblem.TimedOut, assertFailsWith<SourceFailure> { relay.abilities() }.problem)
        assertTrue(relay.ended)
        val started = TimeSource.Monotonic.markNow()
        relay.end()
        assertTrue(started.elapsedNow() < limits.gracefulEnd + limits.exitConfirm)
        assertEndedAndGone(guest)
    }

    @Test
    fun cancellingWhileThePipeToTheHelperIsFullReturnsAndEndsIt() = test {
        answerWithSizedBodies()
        val guest = HelperSupervisor(Scripted("fetch-hang"), limits).started(open = false)
        val relay = guest.relay()
        val image = async { relay.image(page(4_000_000)) }
        // The helper reads nothing, so its credit runs out and the pipe fills.
        until { guest.usage.fetches == 1 && guest.usage.fetchCredit == 0 }
        image.cancelAndJoin()
        val started = TimeSource.Monotonic.markNow()
        relay.end()
        assertTrue(started.elapsedNow() < limits.gracefulEnd + limits.exitConfirm)
        assertEndedAndGone(guest)
    }

    @Test
    fun concurrentImagesArriveWholeAndEveryAllowanceReturns() = test {
        answerWithSizedBodies()
        val guest = HelperSupervisor(Scripted("echo"), limits).started(open = false)
        val relay = guest.relay()
        repeat(2) { round ->
            // As many as the relay lets a source fetch at once, some larger than a window.
            val sizes = (1..16).map { 1_000 + it * 40_000 + round }
            val images = sizes.map { size -> async { relay.image(page(size)).use { it.bytes.readBytes() } } }.awaitAll()
            sizes.zip(images).forEach { (size, bytes) -> assertContentEquals(body(size), bytes, "$size") }
            until { guest.usage == HelperUsage(calls = 0, fetches = 0, bufferedBytes = 0, bufferedChunks = 0, queuedRequestBytes = 0, queuedFetchBytes = 0, fetchCredit = 0) }
        }
        assertFalse(relay.ended)
        relay.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun anImageBodyNobodyReadsHoldsOnlyItsWindowAndClosingItCancelsTheCall() = test {
        answerWithSizedBodies()
        val guest = HelperSupervisor(Scripted("echo"), limits).started(open = false)
        val relay = guest.relay()
        val image = relay.image(page(2_000_000))
        // The helper sent all its credit allows, less the length the relay read.
        until { guest.usage.bufferedBytes >= HelperWire.WINDOW - 64 }
        delay(200)
        assertTrue(guest.usage.bufferedBytes <= HelperWire.WINDOW)
        image.close()
        until { guest.usage.calls == 0 }
        assertFalse(relay.ended)
        assertContentEquals(body(10), relay.image(page(10)).use { it.bytes.readBytes() })
        relay.end()
        assertEndedAndGone(guest)
    }

    @Test
    fun noHelperStartsAfterOneWhoseExitWasNotConfirmed() = test {
        val launched = AtomicInteger()
        val process = FakeProcess(confirms = false)
        val supervisor = HelperSupervisor({ launched.incrementAndGet(); process }, limits.copy(gracefulEnd = 100.milliseconds, exitConfirm = 100.milliseconds))
        val guest = supervisor.started()
        guest.end()
        assertFalse(guest.awaitExit())
        assertEquals(0, process.killed.count)
        assertEquals(process.pid, supervisor.unconfirmedHelper)
        assertEquals(SourceProblem.Unavailable, assertFailsWith<SourceFailure> { supervisor.started() }.problem)
        assertEquals(1, launched.get())
    }

    /** A helper that is no process, whose trusted side gives its verdict only once [release]d or its time ran out. */
    private class Judged(private val process: FakeProcess = FakeProcess(confirms = true)) : HelperProcess by process {
        private val released = CountDownLatch(1)

        /** Completes with the limit the supervisor gave its wait for the verdict, and when it began waiting. */
        val asked = CompletableDeferred<Pair<Duration, TimeSource.Monotonic.ValueTimeMark>>()

        fun release() = released.countDown()

        override fun awaitVerdict(timeout: Duration): HelperVerdict {
            asked.complete(timeout to TimeSource.Monotonic.markNow())
            return if (released.await(timeout.inWholeMilliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)) HelperVerdict(HelperVerdict.PASS, 0) else HelperVerdict.NONE
        }
    }

    @Test
    fun theNextHelperStartsOnlyOnceThePreviousOnesVerdictCame() = test {
        val first = Judged()
        val launched = AtomicInteger()
        val supervisor = HelperSupervisor({ if (launched.incrementAndGet() == 1) first else FakeProcess(confirms = true) }, limits)
        val guest = supervisor.started()
        guest.end()
        assertTrue(guest.awaitExit())
        first.asked.await()
        val next = async { supervisor.started() }
        // Its launcher may still hold what the next one needs, so nothing starts meanwhile.
        delay(200)
        assertEquals(1, launched.get())
        first.release()
        next.await()
        assertEquals(2, launched.get())
        assertEquals(HelperVerdict(HelperVerdict.PASS, 0), guest.awaitVerdict())
    }

    @Test
    fun aVerdictThatNeverComesHoldsUpTheNextHelperOnlyForItsLimit() = test {
        val first = Judged()
        val launched = AtomicInteger()
        val supervisor = HelperSupervisor({ if (launched.incrementAndGet() == 1) first else FakeProcess(confirms = true) }, limits.copy(verdict = 300.milliseconds))
        val guest = supervisor.started()
        guest.end()
        // Its helper keeps its output open until killed, so ending it took the graceful end's limit first.
        val (limit, waiting) = first.asked.await()
        assertEquals(300.milliseconds, limit)
        supervisor.started()
        assertTrue(waiting.elapsedNow() >= 300.milliseconds)
        assertEquals(2, launched.get())
        assertEquals(HelperVerdict.NONE, guest.awaitVerdict())
    }

    @Test
    fun aHelperWhoseEndWasNotConfirmedHasNoVerdict() = test {
        val supervisor = HelperSupervisor({ Judged(FakeProcess(confirms = false)).apply { release() } }, limits.copy(gracefulEnd = 100.milliseconds, exitConfirm = 100.milliseconds))
        val guest = supervisor.started()
        guest.end()
        assertEquals(HelperVerdict.NONE, guest.awaitVerdict())
    }

    @Test
    fun aSecondStartWhileOneRunsIsRefused() = test {
        val process = FakeProcess(confirms = true)
        val supervisor = HelperSupervisor({ process }, limits)
        val guest = supervisor.started()
        assertFailsWith<IllegalStateException> { supervisor.started() }
        guest.end()
        assertTrue(guest.awaitExit())
    }
}
