package app.renkan.source

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import app.renkan.activation.OpenedCode
import app.renkan.activation.TrialProtocol
import app.renkan.activation.TrialService
import app.renkan.library.index.RemotePageImage
import app.renkan.source.SourceProtocol.Kind
import app.renkan.source.SourceWire.text
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs sources in the isolated process Android has for extension code, one at a time. Trials must
 * run through [SourceSessions.apart] of what this returns, since they use the same process.
 * [allowLoopbackHttp] accepts plain HTTP to this device, only for builds that replay fixtures.
 */
fun isolatedSessions(context: Context, scope: CoroutineScope, allowLoopbackHttp: Boolean = false): SourceSessions =
    SourceSessions(IsolatedSources(context, allowLoopbackHttp), scope)

/**
 * Runs sources in [TrialService], whose process has no access to the library, files, network or
 * settings of Renkan. It can only ask for requests, which a [SourceBroker] checks and makes here.
 *
 * Android has one such process at a time for all extensions. So only one source or trial may run,
 * and whoever starts them keeps them apart.
 */
internal class IsolatedSources(
    private val context: Context,
    private val allowLoopbackHttp: Boolean,
    private val timeout: Duration = 30.seconds,
    /** Longer than one request may take, so a server that stalls is reported as such. */
    private val callTimeout: Duration = 90.seconds,
    private val requestTimeout: Duration = 60.seconds,
    /** Returns once the time an image has left is over. */
    private val imageDeadline: suspend (Duration) -> Unit = { delay(it) },
    private val brokerOf: (SourceAccess) -> SourceBroker = { SourceBroker(it, allowLoopbackHttp, deadline = requestTimeout) },
) : SourceRunner {

    override suspend fun start(start: SourceStart): RunningSource {
        var started: RunningSource? = null
        try {
            return withContext(Dispatchers.Main.immediate) { connect(start).also { started = it } }
        } catch (failure: CancellationException) {
            // Cancelling can arrive after it started, when nobody would be left to end it.
            started?.end()
            throw failure
        }
    }

    private suspend fun connect(start: SourceStart): RunningSource {
        val broker = try {
            brokerOf(start.access)
        } catch (failure: IllegalArgumentException) {
            throw SourceFailure(SourceProblem.AddressRefused, cause = failure)
        }
        val connected = CompletableDeferred<IBinder?>()
        val connection = SourceConnection(connected)
        val bound = try {
            context.bindService(Intent(context, TrialService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (_: SecurityException) {
            false
        }
        val service = try {
            (if (bound) withTimeoutOrNull(timeout) { connected.await() } else null) ?: throw SourceFailure(SourceProblem.Unavailable)
        } catch (failure: Throwable) {
            context.unbindService(connection)
            throw failure
        }
        val source = IsolatedSource(context, connection, service, broker, callTimeout, imageDeadline)
        try {
            source.open(start, timeout)
        } catch (failure: Throwable) {
            // Its code may have made requests while it started.
            source.end()
            throw failure
        }
        return source
    }
}

/**
 * Android starts the service again when its process dies. Only the first connection is used, so code
 * that ended its process never runs a second time.
 */
private class SourceConnection(private val connected: CompletableDeferred<IBinder?>) : ServiceConnection {
    @Volatile
    var died = false
        private set

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connected.complete(service)
    }

    override fun onServiceDisconnected(name: ComponentName) {
        died = true
        connected.complete(null)
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
}

private class IsolatedSource(
    private val context: Context,
    private val connection: SourceConnection,
    private val service: IBinder,
    private val broker: SourceBroker,
    private val callTimeout: Duration,
    private val imageDeadline: suspend (Duration) -> Unit,
) : RunningSource {
    private val fetching = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guarded by itself, as is [admitting]. */
    private val fetches = HashMap<Int, Fetch>()
    private var admitting = true
    private val numbers = AtomicInteger()

    @Volatile
    private var lost = false

    override val ended: Boolean get() = lost || connection.died

    /** A request under way and the line for its answer, which the source may never read. */
    private class Fetch(val exchange: SourceBroker.Exchange, val line: Line) {
        fun end() {
            exchange.cancel()
            line.close()
        }
    }

    /** Called by untrusted code, so it only starts what the broker checks, and at most a few at a time. */
    private val port = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                SourceProtocol.FETCH -> {
                    val number = data.readInt()
                    val request = data.createByteArray()?.let(FetchRequest::read)
                    val line = data.readDescriptor()?.let(Line::receive) ?: return false
                    val fetch = request?.let { Fetch(broker.Exchange(it), line) }
                    if (fetch == null || !admit(number, fetch)) {
                        line.close()
                        return true
                    }
                    fetching.launch {
                        // The broker ends a server that stalls, and this a source that does not read.
                        val limit = launch {
                            delay(broker.deadline + UNREAD_GRACE)
                            fetch.end()
                        }
                        fetch.exchange.run(line.output)
                        limit.cancel()
                    }.invokeOnCompletion {
                        synchronized(fetches) { fetches -= number }
                        line.close()
                    }
                }
                SourceProtocol.ABORT -> data.readInt().let { number -> synchronized(fetches) { fetches[number] } }?.end()
                else -> return false
            }
            return true
        }
    }

    private fun admit(number: Int, fetch: Fetch): Boolean = synchronized(fetches) {
        (admitting && number !in fetches && fetches.size < MAX_FETCHES).also { if (it) fetches[number] = fetch }
    }

    suspend fun open(start: SourceStart, timeout: Duration) {
        val line = OpenedCode(ParcelFileDescriptor.open(start.code.file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY), start.code.entryClasses).use { code ->
            transact(SourceProtocol.OPEN) { data ->
                code.writeTo(data)
                data.writeLong(start.sourceId.value)
                data.writeStringList(start.settings.flatMap { listOf(it.key, it.value) })
                data.writeStrongBinder(port)
            }
        }
        line.use {
            withTimeoutOrNull(timeout) { line.read { FramedInput(line.input).readAtMost(1) } } ?: throw SourceFailure(SourceProblem.TimedOut)
        }
    }

    override suspend fun abilities(): SourceAbilities = call(Kind.Abilities, ByteArray(0), SourceWire::abilities)

    override suspend fun titles(query: SourceQuery, page: Int): ListedTitles = when (query) {
        SourceQuery.Popular -> call(Kind.Popular, SourceWire.bytes { writeInt(page) }, SourceWire::titles)
        SourceQuery.Latest -> call(Kind.Latest, SourceWire.bytes { writeInt(page) }, SourceWire::titles)
        is SourceQuery.Search -> call(Kind.Search, SourceWire.write(query, page), SourceWire::titles)
    }

    override suspend fun chapters(title: ListedTitle): ListedChapters = call(Kind.Chapters, SourceWire.bytes { text(title.key); text(title.title) }, SourceWire::chapters)

    override suspend fun pages(chapter: ListedChapter): List<SourcePage> = call(Kind.Pages, SourceWire.write(chapter), SourceWire::pages)

    override suspend fun image(page: SourcePage): RemotePageImage = image(Kind.Image, SourceWire.write(listOf(page)))

    override suspend fun cover(address: String): RemotePageImage = image(Kind.Cover, SourceWire.bytes { text(address) })

    private suspend fun image(kind: Kind, argument: ByteArray): RemotePageImage {
        val started = TimeSource.Monotonic.markNow()
        var body: ImageBody? = null
        try {
            return exchange(kind, argument) { number, line ->
                val length = DataInputStream(FramedInput(line.input).readAtMost(Long.SIZE_BYTES).inputStream()).readLong()
                RemotePageImage(ImageBody(number, line, callTimeout - started.elapsedNow()).also { body = it }, length.takeIf { it >= 0 })
            }
        } catch (failure: Throwable) {
            // It was there, but nobody is left to close it.
            body?.close()
            throw failure
        }
    }

    /** The rest of the answer to call [number], which must arrive within the time [left]. Closing it early ends the call. */
    private inner class ImageBody(private val number: Int, private val line: Line, left: Duration) : InputStream() {
        private val body = FramedInput(line.input)

        /** How it ended, which the first to say so decides. */
        private val end = AtomicReference<ImageEnd?>(null)

        private val limit = fetching.launch {
            imageDeadline(left)
            if (!end.compareAndSet(null, ImageEnd.Late)) return@launch
            lost = true
            abandon(number, line)
        }

        override fun read(): Int = timed { body.read() }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = timed { body.read(bytes, offset, length) }

        private inline fun timed(read: () -> Int): Int = try {
            read().also { if (it == -1 && end.compareAndSet(null, ImageEnd.Whole)) limit.cancel() }
        } catch (failure: IOException) {
            throw if (end.get() == ImageEnd.Late) SourceFailure(SourceProblem.TimedOut, cause = failure) else failure
        }

        override fun close() {
            limit.cancel()
            if (end.compareAndSet(null, ImageEnd.Closed)) abandon(number, line) else line.close()
        }
    }

    private suspend fun <T : Any> call(kind: Kind, argument: ByteArray, read: (ByteArray) -> T?): T = exchange(kind, argument) { _, line ->
        line.use { read(FramedInput(it.input).readAtMost(SourceWire.MAX_ANSWER_BYTES)) ?: throw SourceFailure(SourceProblem.Failed, "Its answer is not one Renkan can read.") }
    }

    /**
     * Asks for [kind] and [reads][read] the answer. However the caller stops waiting, the call ends and
     * the line closes. One without its whole answer in time may go on regardless, so its process is not used again.
     */
    private suspend fun <T> exchange(kind: Kind, argument: ByteArray, read: (Int, Line) -> T): T {
        if (ended) throw SourceFailure(SourceProblem.Failed, "The extension has ended.")
        val number = numbers.incrementAndGet()
        val line = transact(SourceProtocol.CALL) { data ->
            data.writeInt(number)
            data.writeInt(kind.ordinal)
            data.writeByteArray(argument)
        }
        var answered = false
        try {
            return withTimeoutOrNull(callTimeout) { line.read { read(number, line) } }?.also { answered = true } ?: run {
                lost = true
                throw SourceFailure(SourceProblem.TimedOut)
            }
        } finally {
            if (!answered) abandon(number, line)
        }
    }

    private fun abandon(number: Int, line: Line) {
        line.close()
        runCatching { TrialProtocol.send(service, SourceProtocol.CANCEL) { it.writeInt(number) } }
    }

    /** Runs [block], which blocks on this line, and closes the line to release it when the caller is cancelled. */
    private suspend fun <T> Line.read(block: () -> T): T = coroutineScope {
        val reading = async(Dispatchers.IO) { runCatching(block) }
        try {
            reading.await()
        } catch (failure: CancellationException) {
            close()
            throw failure
        }
    }.getOrElse { failure ->
        if (failure is SourceFailure) throw failure
        if (failure !is IOException) throw failure
        // Answers say how they ended, so a line that just stops means the process did.
        lost = true
        throw SourceFailure(SourceProblem.Failed, "The extension ended unexpectedly.", failure)
    }

    /** Sends [code] with what [write] adds and a line, whose other end it keeps. */
    private fun transact(code: Int, write: (Parcel) -> Unit): Line {
        val (line, theirs) = Line.open()
        try {
            theirs.use {
                TrialProtocol.send(service, code) { data ->
                    write(data)
                    theirs.writeToParcel(data, 0)
                }
            }
        } catch (failure: RemoteException) {
            line.close()
            lost = true
            throw SourceFailure(SourceProblem.Failed, "The extension ended unexpectedly.", failure)
        }
        return line
    }

    override suspend fun end() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        lost = true
        synchronized(fetches) {
            admitting = false
            fetches.values.toList()
        }.forEach { it.end() }
        context.unbindService(connection)
        TrialProtocol.end(service)
        fetching.cancel()
    }

    private fun Parcel.readDescriptor(): ParcelFileDescriptor? = runCatching { ParcelFileDescriptor.CREATOR.createFromParcel(this) }.getOrNull()

    /** [Whole] once all of it was read, [Late] when its time was over before, and [Closed] when it was given up before either. */
    private enum class ImageEnd { Whole, Late, Closed }

    private companion object {
        const val MAX_FETCHES = 16
        val UNREAD_GRACE = 1.seconds
    }
}
