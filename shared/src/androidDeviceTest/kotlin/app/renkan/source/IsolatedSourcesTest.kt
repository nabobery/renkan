package app.renkan.source

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.index.RemotePageImage
import app.renkan.library.storage.SourceServer
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The real isolated process, with a source from this test's own package and a server in this one. */
class IsolatedSourcesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val reached = CopyOnWriteArrayList<String>()
    private val stalled = CompletableDeferred<Unit>()

    /** Completed when code that never returns asks for its last address. */
    private val spinning = CompletableDeferred<Unit>()

    /** Completed when the connection of a stalled answer is closed. */
    private val dropped = CompletableDeferred<Unit>()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val large = ByteArray(3_000_000) { (it * 31).toByte() }

    init {
        thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.onSuccess { thread(isDaemon = true) { runCatching { serve(it) } } } }
    }

    private fun serve(connection: Socket) = connection.use {
        val lines = it.getInputStream().bufferedReader().lineSequence().takeWhile(String::isNotEmpty).toList()
        reached += lines.joinToString("\n")
        val out = it.getOutputStream()
        when (lines.first().split(' ')[1]) {
            "/silent" -> { stalled.complete(Unit); Thread.sleep(60_000) }
            "/stall" -> {
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${large.size}\r\n\r\n".encodeToByteArray())
                out.write(large, 0, STALLED_AFTER)
                out.flush()
                stalled.complete(Unit)
                runCatching { it.getInputStream().read() }
                dropped.complete(Unit)
            }
            "/large" -> { out.write("HTTP/1.1 200 OK\r\nContent-Length: ${large.size}\r\nConnection: close\r\n\r\n".encodeToByteArray()); out.write(large) }
            "/denied" -> out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
            "/spinning" -> { spinning.complete(Unit); out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".encodeToByteArray()) }
            else -> out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".encodeToByteArray())
        }
    }

    @AfterTest
    fun stop() = server.close()

    private val sources = IsolatedSources(context, allowLoopbackHttp = true)

    private fun start(key: String = "secret") = "http://127.0.0.1:${server.localPort}".let { address ->
        SourceStart(
            PackageCode(File(context.packageCodePath).toPath(), listOf(FixtureSource::class.java.name)), SourceId(FixtureSource.ID),
            mapOf("server" to address), SourceAccess.Server(SourceServer.parse(address)!!, "X-API-Key", key),
        )
    }

    private fun <T> running(sources: IsolatedSources = this.sources, block: suspend CoroutineScope.(RunningSource) -> T): T = runBlocking {
        withTimeout(60.seconds) {
            val source = sources.start(start())
            try { block(source) } finally { source.end() }
        }
    }

    private suspend fun RunningSource.say(text: String) = titles(SourceQuery.Search(text), 1).titles.single().title

    @Test
    fun answersCrossTheProcessAndRequestsCarryRenkansKey() = running { source ->
        assertEquals("popular 3", source.titles(SourceQuery.Popular, 3).titles.single().title)
        assertEquals(listOf("1", "2"), source.chapters(ListedTitle("/t", "T")).chapters.map { it.name })
        assertEquals("ok", source.say("/plain"))
        assertTrue("X-API-Key: secret" in reached.single().lines())
        assertEquals(SourceProblem.Unsupported, assertFailsWith<SourceFailure> { source.titles(SourceQuery.Latest, 1) }.problem)
        assertEquals("as asked", assertFailsWith<SourceFailure> { source.say("throw") }.detail)
    }

    @Test
    fun filtersAndChapterDetailsReachTheSourceAsTheyWereGiven() = running { source ->
        val status = SourceFilter.Group("Status", listOf(SourceFilter.Include("Ended", IncludeRule.Ignore)))
        assertEquals(SourceAbilities(latest = false, listOf(SourceFilter.Select("In", listOf("All", "Seen"), 0), status)), source.abilities())
        val seen = FilterChoice(listOf(FilterStep("In")), FilterValue.Option(FilterStep("Seen")))
        val ended = FilterChoice(listOf(FilterStep("Status"), FilterStep("Ended")), FilterValue.Include(IncludeRule.Exclude))
        suspend fun narrowed(vararg choices: FilterChoice) = source.titles(SourceQuery.Search("filters", choices.toList()), 1).titles.single().title
        assertEquals("In=1, Ended=2", narrowed(seen, ended))
        assertEquals("In=0, Ended=0", narrowed())
        val gone = FilterChoice(listOf(FilterStep("Gone")), FilterValue.Toggle(true))
        assertEquals(SourceProblem.FiltersChanged, assertFailsWith<SourceFailure> { narrowed(gone) }.problem)
        assertEquals("1.5/A, B", source.pages(ListedChapter("/1", "One", 1.5f, listOf("A", "B"))).single().url)
    }

    @Test
    fun codeRunsInAnIsolatedProcessWithoutANetwork() = running { source ->
        assertTrue(source.say("uid").toInt() % 100_000 in 90_000..99_999)
        assertNotEquals("connected", source.say("connect"))
        assertTrue(reached.isEmpty())
    }

    @Test
    fun everySourceGetsAProcessNothingRanInBefore() {
        val (first, kept) = running { it.say("kept"); it.say("pid") to it.say("kept") }
        assertEquals("1", kept)
        val (second, fresh) = running { it.say("pid") to it.say("kept") }
        assertNotEquals(first, second)
        assertEquals("0", fresh)
    }

    @Test
    fun largeImageArrivesWholeAndARefusedOneSaysWhy() = running { source ->
        val page = SourcePage(0, "", "http://127.0.0.1:${server.localPort}/large")
        val image = source.image(page)
        assertEquals(large.size.toLong(), image.byteCount)
        assertContentEquals(large, withContext(Dispatchers.IO) { image.bytes.use { it.readBytes() } })
        val cover = source.cover(page.imageUrl!!)
        assertContentEquals(large, withContext(Dispatchers.IO) { cover.bytes.use { it.readBytes() } })
        val refused = assertFailsWith<SourceFailure> { source.image(page.copy(imageUrl = "http://127.0.0.1:${server.localPort}/denied")) }
        assertEquals(SourceProblem.NotPermitted, refused.problem)
    }

    @Test
    fun cancellingReleasesACallWhoseServerIsSilent() = running { source ->
        val call = async(Dispatchers.Default) { source.say("/silent") }
        stalled.await()
        assertPrompt { call.cancelAndJoin() }
        assertEquals("ok", source.say("/plain"))
    }

    @Test
    fun closingReleasesAReadOfAnImageThatStalls() = running { source ->
        val image = source.image(SourcePage(0, "", "http://127.0.0.1:${server.localPort}/stall"))
        // With all of it read, the extension waits for the server and would not notice a closed line.
        withContext(Dispatchers.IO) { DataInputStream(image.bytes).readFully(ByteArray(STALLED_AFTER)) }
        val reading = async(Dispatchers.IO) { runCatching { image.bytes.read() } }
        assertPrompt {
            image.bytes.close()
            assertTrue(reading.await().isFailure)
            dropped.await()
        }
        assertEquals("ok", source.say("/plain"))
    }

    @Test
    fun imageThatStallsEndsWithItsCall() = running(IsolatedSources(context, allowLoopbackHttp = true, callTimeout = 2.seconds)) { source ->
        val image = source.image(SourcePage(0, "", "http://127.0.0.1:${server.localPort}/stall"))
        withTimeout(5.seconds) {
            val failure = withContext(Dispatchers.IO) { assertFailsWith<SourceFailure> { image.bytes.readBytes() } }
            assertEquals(SourceProblem.TimedOut, failure.problem)
            dropped.await()
        }
        image.bytes.close()
        assertTrue(source.ended)
    }

    /** The end of the time each image has, which comes only when told to, also for one that no longer waits for it. */
    private class Deadlines {
        val set = Channel<Unit>(Channel.UNLIMITED)
        private val over = CompletableDeferred<Unit>()
        private val passed = Channel<Unit>(Channel.UNLIMITED)

        suspend fun await() {
            set.trySend(Unit)
            withContext(NonCancellable) { over.await() }
            passed.trySend(Unit)
        }

        /** Lets [count] of them pass, with time for what they do then. */
        suspend fun pass(count: Int) {
            over.complete(Unit)
            repeat(count) { passed.receive() }
            delay(300)
        }
    }

    @Test
    fun deadlineThatPassesOnceAnImageIsWholeLeavesTheSourceInUse() {
        for (ask in listOf<suspend RunningSource.(String) -> RemotePageImage>({ image(SourcePage(0, "", it)) }, { cover(it) })) {
            val deadlines = Deadlines()
            running(IsolatedSources(context, allowLoopbackHttp = true, imageDeadline = { deadlines.await() })) { source ->
                val image = source.ask("http://127.0.0.1:${server.localPort}/large")
                deadlines.set.receive()
                assertContentEquals(large, withContext(Dispatchers.IO) { image.bytes.readBytes() })
                deadlines.pass(1)
                assertFalse(source.ended)
                assertEquals(-1, withContext(Dispatchers.IO) { image.bytes.read() })
                assertEquals("ok", source.say("/plain"))
                image.bytes.close()
                image.bytes.close()
                assertEquals("ok", source.say("/plain"))
            }
        }
    }

    @Test
    fun deadlineThatPassesOnceAnImageIsClosedLeavesTheSourceInUse() {
        val deadlines = Deadlines()
        running(IsolatedSources(context, allowLoopbackHttp = true, imageDeadline = { deadlines.await() })) { source ->
            // Closing before the deadline is set would cancel it, and there would be none to pass.
            source.cover("http://127.0.0.1:${server.localPort}/large").bytes.use { deadlines.set.receive() }
            deadlines.pass(1)
            assertEquals("ok", source.say("/plain"))
        }
    }

    @Test
    fun deadlineThatPassesOnceWhoeverAskedForAnImageIsGoneLeavesTheSourceInUse() {
        val deadlines = Deadlines()
        running(IsolatedSources(context, allowLoopbackHttp = true, imageDeadline = { deadlines.await() })) { source ->
            repeat(GIVEN_UP) {
                val asking = launch(Dispatchers.Default) {
                    source.image(SourcePage(0, "", "http://127.0.0.1:${server.localPort}/large")).bytes.use { awaitCancellation() }
                }
                deadlines.set.receive()
                asking.cancelAndJoin()
            }
            deadlines.pass(GIVEN_UP)
            assertEquals("ok", source.say("/plain"))
        }
    }

    @Test
    fun imageWhoseCallerIsCancelledBeforeItIsHandedOverEndsWithIt() {
        val deadlines = Deadlines()
        val caller = Executors.newSingleThreadExecutor()
        try {
            running(IsolatedSources(context, allowLoopbackHttp = true, imageDeadline = { deadlines.await() })) { source ->
                val handedOver = AtomicBoolean()
                val arrived = CountDownLatch(1)
                val waiting = CompletableDeferred<Unit>()
                val asking = launch(caller.asCoroutineDispatcher()) {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        source.image(SourcePage(0, "", "http://127.0.0.1:${server.localPort}/large"))
                        handedOver.set(true)
                    }
                    // Holds the thread that the image would be handed over on.
                    waiting.complete(Unit)
                    arrived.await()
                }
                try {
                    waiting.await()
                    deadlines.set.receive()
                    asking.cancel()
                } finally {
                    arrived.countDown()
                }
                asking.join()
                assertFalse(handedOver.get())
                deadlines.pass(1)
                assertEquals("ok", source.say("/plain"))
            }
        } finally {
            caller.shutdown()
        }
    }

    @Test
    fun deadlineThatPassesBeforeAnImageIsWholeEndsTheSource() {
        val deadlines = Deadlines()
        running(IsolatedSources(context, allowLoopbackHttp = true, imageDeadline = { deadlines.await() })) { source ->
            val cover = source.cover("http://127.0.0.1:${server.localPort}/stall")
            val reading = async(Dispatchers.IO) { runCatching { cover.bytes.readBytes() } }
            stalled.await()
            assertFalse(source.ended)
            deadlines.pass(1)
            assertEquals(SourceProblem.TimedOut, (withTimeout(5.seconds) { reading.await() }.exceptionOrNull() as SourceFailure).problem)
            cover.bytes.close()
            assertTrue(source.ended)
            assertFailsWith<SourceFailure> { source.say("/plain") }
        }
    }

    @Test
    fun answersTheSourceNeverReadsDoNotHoldUpItsLaterRequests() = running(IsolatedSources(context, allowLoopbackHttp = true, requestTimeout = 3.seconds)) { source ->
        assertEquals("${FixtureSource.HOARDED}", source.say("hoard"))
        // Nothing here can see the first of them end.
        var answer: String? = null
        while (answer == null) answer = try { source.say("/plain") } catch (_: SourceFailure) { null.also { delay(100) } }
        assertEquals("ok", answer)
    }

    @Test
    fun requestBeyondThoseASourceMayHaveOpenIsRefused() = running { source ->
        assertEquals("${FixtureSource.HOARDED}", source.say("hoard"))
        assertFailsWith<SourceFailure> { source.say("/plain") }
        assertEquals(FixtureSource.HOARDED, reached.size)
    }

    @Test
    fun codeThatNeverReturnsHoldsUpNeitherTheCallerNorTheNextSource() {
        running { source ->
            val call = async(Dispatchers.Default) { source.say("reach, then spin") }
            spinning.await()
            assertEquals("popular 1", source.titles(SourceQuery.Popular, 1).titles.single().title)
            assertPrompt { call.cancelAndJoin() }
        }
        assertEquals("0", running { it.say("kept") })
    }

    @Test
    fun startGivenUpAtAnyPointLeavesNothingBehind() {
        for (given in StartStep.entries) {
            val steps = StartSteps(context)
            runBlocking {
                val starting = launch(Dispatchers.Default) {
                    val source = IsolatedSources(steps, allowLoopbackHttp = true).start(start())
                    try {
                        steps.take(StartStep.Started)
                        source.say("kept")
                        steps.take(StartStep.Answered)
                        awaitCancellation()
                    } finally {
                        source.end()
                    }
                }
                withTimeout(30.seconds) { steps.taken(given) }
                assertPrompt { starting.cancelAndJoin() }
            }
            running { source ->
                assertEquals("0", source.say("kept"), "given up at $given")
                assertEquals("ok", source.say("/plain"))
            }
        }
    }

    @Test
    fun sourceThatDoesNotAnswerInTimeIsNotUsedAgain() = running(IsolatedSources(context, allowLoopbackHttp = true, callTimeout = 1.seconds)) { source ->
        assertEquals(SourceProblem.TimedOut, assertFailsWith<SourceFailure> { source.say("spin") }.problem)
        assertTrue(source.ended)
        assertFailsWith<SourceFailure> { source.say("/plain") }
        assertTrue(reached.isEmpty())
    }

    @Test
    fun startsThatFailKeepNothingOpen(): Unit = runBlocking {
        val unknown = start().let { SourceStart(it.code, SourceId(1), it.settings, it.access) }
        fun sockets() = File("/proc/self/fd").listFiles()!!.count { file -> runCatching { Os.readlink(file.path) }.getOrNull()?.startsWith("socket:") == true }
        assertFailsWith<SourceFailure> { sources.start(unknown) }
        val before = sockets()
        repeat(STARTS) { assertFailsWith<SourceFailure> { sources.start(unknown) } }
        assertTrue(sockets() < before + STARTS, "$before sockets were open, now ${sockets()}.")
    }

    @Test
    fun codeThatEndsItsProcessFailsTheCallAndEndsTheSource() = running { source ->
        assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure> { source.say("die") }.problem)
        assertTrue(source.ended)
    }

    @Test
    fun bindTheSystemRefusesIsPermissionDeniedAndLeavesNothingBound(): Unit = runBlocking {
        for (registeredFirst in listOf(false, true)) {
            val refusing = Binds(context) { service, connection, flags ->
                if (registeredFirst) bindService(service, connection, flags)
                throw SecurityException("refused by the test")
            }
            val failure = assertFailsWith<SourceFailure> { IsolatedSources(refusing, allowLoopbackHttp = true).start(start()) }
            assertEquals(SourceProblem.PermissionDenied, failure.problem, "registered first: $registeredFirst")
            assertTrue(refusing.held.isEmpty(), "registered first: $registeredFirst")
        }
        running { source -> assertEquals("ok", source.say("/plain")) }
    }

    @Test
    fun bindTheSystemDeclinesIsUnavailableAndLeavesNothingBound(): Unit = runBlocking {
        val declining = Binds(context) { service, connection, flags ->
            bindService(Intent(service).setComponent(ComponentName(context, "$packageName.NoSuchService")), connection, flags)
        }
        val failure = assertFailsWith<SourceFailure> { IsolatedSources(declining, allowLoopbackHttp = true).start(start()) }
        assertEquals(SourceProblem.Unavailable, failure.problem)
        assertEquals(1, declining.released)
        assertTrue(declining.held.isEmpty())
        running { source -> assertEquals("ok", source.say("/plain")) }
    }

    private suspend fun assertPrompt(block: suspend () -> Unit) {
        val started = TimeSource.Monotonic.markNow()
        block()
        assertTrue(started.elapsedNow() < 3.seconds, "It took ${started.elapsedNow()}.")
    }

    private enum class StartStep { Bound, Connected, Started, Answered }

    /** Says when a source's start took each [StartStep]. */
    private class StartSteps(base: Context) : ContextWrapper(base) {
        private val steps = StartStep.entries.associateWith { CompletableDeferred<Unit>() }
        private val connections = ConcurrentHashMap<ServiceConnection, ServiceConnection>()

        fun take(step: StartStep) = steps.getValue(step).complete(Unit)
        suspend fun taken(step: StartStep) = steps.getValue(step).await()

        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            val watched = object : ServiceConnection by connection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    connection.onServiceConnected(name, service)
                    take(StartStep.Connected)
                }
            }
            connections[connection] = watched
            return super.bindService(service, watched, flags).also { take(StartStep.Bound) }
        }

        override fun unbindService(connection: ServiceConnection) = super.unbindService(connections.remove(connection) ?: connection)
    }

    /** Binds through [bind] on the real context, and keeps the connections the system registered and has not released. */
    private class Binds(
        base: Context,
        private val bind: Context.(Intent, ServiceConnection, Int) -> Boolean,
    ) : ContextWrapper(base) {
        val held: MutableSet<ServiceConnection> = ConcurrentHashMap.newKeySet()

        @Volatile
        var released = 0
            private set

        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            val registering = object : ContextWrapper(baseContext) {
                override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                    held += conn
                    return super.bindService(service, conn, flags)
                }
            }
            return registering.bind(service, connection, flags)
        }

        override fun unbindService(connection: ServiceConnection) {
            super.unbindService(connection)
            held -= connection
            released++
        }
    }

    private companion object {
        const val STALLED_AFTER = 500_000
        const val STARTS = 4
        const val GIVEN_UP = 40
    }
}
