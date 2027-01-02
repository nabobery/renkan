package app.renkan.source

import app.renkan.catalog.SourceId
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred

/** Where a helper's fetches go, which is a [SourceRelay] outside tests. */
internal interface HelperFetches {
    fun fetch(number: Int, request: ByteArray, line: SourceLine)
    fun abort(number: Int)
}

/** How the reader of what a helper sent stopped. */
internal enum class HelperDrain {
    /** The helper's stream ended between frames, and nothing had ended the connection before. */
    Whole,

    /** The reader stopped otherwise: within a frame, at a break of the protocol, or once something else ended the connection. */
    Cut,

    /** The reader had not stopped when the wait for it ended. */
    Late,
}

/** What a connection holds at a moment, so tests can see every allowance return. */
internal data class HelperUsage(
    val calls: Int,
    val fetches: Int,
    val bufferedBytes: Int,
    /** How many arrays hold [bufferedBytes], which bounds what they take beyond those bytes. */
    val bufferedChunks: Int,
    val queuedRequestBytes: Int,
    val queuedFetchBytes: Int,
    val fetchCredit: Int,
)

/**
 * One use of a helper's two streams, which carry every call and fetch of one start of a source.
 *
 * A reader thread drains what the helper sends into each call's buffer, which never holds more than
 * the credit Renkan gave, and a writer thread sends what is queued, so a stalled pipe or an answer
 * nobody reads holds up neither the other calls nor a caller that gives up. Every call ends with one
 * [HelperFrameType.AnswerEnd], which [answered] hears. Any frame that breaks the protocol, and either
 * stream ending, loses the connection: every line then fails, nothing more is sent, and [lost] hears
 * why, once.
 */
internal class HelperConnection(
    private val fromHelper: InputStream,
    private val toHelper: OutputStream,
    private val lost: (IOException) -> Unit,
    /** Hears each call whose answer ended, outside every lock here. */
    private val answered: (Int) -> Unit = {},
    private val maxQueuedRequestBytes: Int = MAX_QUEUED_REQUEST_BYTES,
    private val maxQueuedFetchBytes: Int = MAX_QUEUED_FETCH_BYTES,
) {
    private val lock = Object()

    /** Calls whose answer has not ended, including those Renkan closed early. Guarded by [lock], as is everything below. */
    private val calls = HashMap<Int, CallStream>()
    private val fetchStreams = HashMap<Int, FetchStream>()
    private var opened = false

    /** The helper tries a version rather than running a source, so it may fetch nothing and take no call. */
    private var trying = false

    /** The code's frames, which the writer sends right after the open and before anything queued behind it. */
    private var code: Iterator<ByteArray>? = null

    /** The code's last frame is still to be written, so the open counts as unanswered even once its answer ended. */
    private var sendingCode = false

    /**
     * Every call ID up to this one counts as used. Those above it that were are in [usedAbove], which
     * stays small as IDs are used in about the order they are taken. An ID taken but never used would
     * keep it growing, so past [MAX_REMEMBERED_CALLS] the floor moves up and such IDs are refused.
     */
    private var usedUpTo = 0
    private val usedAbove = HashSet<Int>()

    /** How many call IDs above the floor are kept, for tests. */
    val rememberedCalls: Int get() = synchronized(lock) { usedAbove.size }
    private var lastFetch = 0
    private var greeted = false
    private var fetches: HelperFetches? = null
    private var failure: IOException? = null

    /** A [HelperFrameType.Close] is queued, after which nothing else is. */
    private var closing = false
    private val outgoing = ArrayDeque<HelperFrame>()
    private var queuedRequestBytes = 0
    private var queuedFetchBytes = 0

    private val hello = CompletableDeferred<Unit>()

    /** Completes once the reader stopped, with whether it found the helper's stream ended whole. */
    private val readerStopped = CompletableFuture<Boolean>()

    private var started = false

    /** Starts reading and writing. Until then nothing is read, so [lost] and [answered] are never heard before whoever owns this is ready. */
    fun start() {
        synchronized(lock) {
            check(!started) { "The connection was started already." }
            started = true
        }
        thread(isDaemon = true, name = "Renkan helper reader") { readAll() }
        thread(isDaemon = true, name = "Renkan helper writer") { writeAll() }
    }

    /** Returns once the helper said it is ready, or throws why it never will. */
    suspend fun awaitHello() = hello.await()

    val usage: HelperUsage
        get() = synchronized(lock) {
            HelperUsage(calls.size, fetchStreams.size, calls.values.sumOf { it.buffered }, calls.values.sumOf { it.chunkCount }, queuedRequestBytes, queuedFetchBytes, fetchStreams.values.sumOf { it.credit })
        }

    /**
     * Starts the source with [code], which is sent once, right after the open and in [HelperFrameType.Code]
     * frames of its own: it counts against no queue's allowance, since nothing queued behind the open can
     * be of use before the code. Its answer comes on the line returned, and its fetches go to [fetches] from
     * now on.
     */
    fun open(sourceId: SourceId, settings: Map<String, String>, code: HelperCodeStream, fetches: HelperFetches): SourceLine = synchronized(lock) {
        check(!opened) { "The source was opened already." }
        val payload = HelperWire.open(sourceId, settings, code.manifest) ?: throw SourceFailure(SourceProblem.TooLarge, "Its settings or entry classes are too large.")
        start(HelperFrameType.Open, payload, code).also { this.fetches = fetches }
    }

    /**
     * Tries the version whose [code] follows, as [open] sends a source's: its entry classes start without
     * any network, so a fetch from the helper breaks the protocol, and it takes no call. What they created
     * comes on the line returned as a [app.renkan.activation.TrialAnswer].
     */
    fun trial(code: HelperCodeStream): SourceLine = synchronized(lock) {
        check(!opened) { "The source was opened already." }
        start(HelperFrameType.Trial, HelperWire.trial(code.manifest), code).also { trying = true }
    }

    /** Called holding [lock]. Queues [type] with [payload] on stream 0, which the [code] follows. */
    private fun start(type: HelperFrameType, payload: ByteArray, code: HelperCodeStream): SourceLine {
        usable()
        roomFor(payload)
        opened = true
        this.code = code.frames()
        sendingCode = true
        return CallStream(0).also {
            calls[0] = it
            queue(HelperFrame(type, 0, payload))
        }
    }

    fun call(number: Int, kind: SourceCall, argument: ByteArray): SourceLine = synchronized(lock) {
        if (!opened) throw SourceFailure(SourceProblem.Failed, "The source must be opened before any call.")
        if (trying) throw SourceFailure(SourceProblem.Failed, "A trial takes no calls.")
        if (number <= 0 || used(number)) throw SourceFailure(SourceProblem.Failed, "Call $number was made already, or came too late.")
        // Used even when refused, so no ID is left behind that [usedAbove] would have to keep.
        use(number)
        if (argument.size >= HelperWire.MAX_REQUEST) throw SourceFailure(SourceProblem.TooLarge)
        usable()
        if (calls.size >= MAX_CALLS) throw SourceFailure(SourceProblem.Failed, "The extension has too many calls open.")
        val payload = HelperWire.call(kind, argument)
        roomFor(payload)
        CallStream(number).also {
            calls[number] = it
            queue(HelperFrame(HelperFrameType.Call, number, payload))
        }
    }

    fun cancel(number: Int) {
        synchronized(lock) { calls[number] }?.close()
    }

    /** Whether the answer to call [number] has yet to end. */
    fun answering(number: Int): Boolean = synchronized(lock) { number in calls }

    /** Asks the helper to end once what is queued was sent, then closes its input. */
    fun closeGracefully() = synchronized(lock) {
        if (failure != null || closing) return
        closing = true
        outgoing.addLast(HelperFrame(HelperFrameType.Close, 0))
        lock.notifyAll()
    }

    /** Ends the connection for [cause]. It does not close the streams, which a blocked thread may hold. */
    fun shutdown(cause: IOException) = fail(cause)

    /**
     * Waits at most [timeout] for the reader to stop, and says how it did. Only [HelperDrain.Whole] shows that
     * Renkan judged every frame the helper sent: call it before [shutdown], which stops the reader judging any more.
     */
    fun awaitDrained(timeout: Duration): HelperDrain = try {
        if (readerStopped.get(timeout.inWholeMilliseconds.coerceAtLeast(0), TimeUnit.MILLISECONDS)) HelperDrain.Whole else HelperDrain.Cut
    } catch (_: TimeoutException) {
        HelperDrain.Late
    }

    /** Called holding [lock]. Whether call [id] was made, the open being call 0. */
    private fun used(id: Int): Boolean = if (id == 0) opened else id <= usedUpTo || id in usedAbove

    private fun use(id: Int) {
        usedAbove += id
        while (true) {
            while (usedUpTo + 1 in usedAbove) usedAbove -= ++usedUpTo
            if (usedAbove.size <= MAX_REMEMBERED_CALLS) return
            usedUpTo = usedAbove.min() - 1
        }
    }

    /** Called holding [lock]. A helper that lets this much wait has stopped reading, so a call does not wait for it. */
    private fun roomFor(request: ByteArray) {
        if (queuedRequestBytes + request.size > maxQueuedRequestBytes) throw SourceFailure(SourceProblem.Failed, "The extension does not read what Renkan sends.")
    }

    private fun usable() {
        failure?.let { throw SourceFailure(SourceProblem.Failed, "The extension ended unexpectedly.", it) }
        if (closing) throw SourceFailure(SourceProblem.Failed, "The extension has ended.")
    }

    /** Called holding [lock]. Control frames are few, being bounded by the calls and fetches open. */
    private fun queue(frame: HelperFrame) {
        if (failure != null || closing) return
        outgoing.addLast(frame)
        account(frame, 1)
        lock.notifyAll()
        if (outgoing.size > MAX_QUEUED_FRAMES) fail(HelperProtocolException("The helper does not read what Renkan sends."))
    }

    /** Called holding [lock]. */
    private fun account(frame: HelperFrame, sign: Int) {
        when (frame.type) {
            HelperFrameType.Open, HelperFrameType.Trial, HelperFrameType.Call -> queuedRequestBytes += sign * frame.payload.size
            HelperFrameType.FetchData -> queuedFetchBytes += sign * frame.payload.size
            else -> Unit
        }
    }

    private fun fail(cause: IOException) {
        synchronized(lock) {
            if (failure != null) return
            failure = cause
            outgoing.clear()
            queuedRequestBytes = 0
            queuedFetchBytes = 0
            lock.notifyAll()
        }
        hello.completeExceptionally(cause)
        lost(cause)
    }

    private fun readAll() {
        val reader = HelperFrameReader(fromHelper, HelperSide.Parent)
        var whole = false
        try {
            while (synchronized(lock) { failure == null }) {
                val frame = reader.next()
                if (frame == null) {
                    whole = synchronized(lock) { failure == null }
                    throw EOFException("The helper ended.")
                }
                receive(frame)
            }
        } catch (failure: IOException) {
            fail(failure)
        } catch (failure: VirtualMachineError) {
            throw failure
        } catch (failure: Throwable) {
            // What a frame calls, such as a fetch, failing in a way nobody expected. Nobody would read the helper otherwise.
            fail(IOException("The helper's frame could not be handled.", failure))
        } finally {
            readerStopped.complete(whole)
        }
    }

    private fun receive(frame: HelperFrame) {
        val id = frame.id
        val action: (() -> Unit)? = synchronized(lock) {
            if (failure != null) return
            if (!greeted) {
                if (frame.type != HelperFrameType.Hello) throw HelperProtocolException("${frame.type} came before the helper said hello.")
                greeted = true
                hello.complete(Unit)
                return
            }
            when (frame.type) {
                HelperFrameType.Answer -> answer(id).take(frame.payload)
                HelperFrameType.AnswerEnd -> {
                    answer(id).end()
                    if (id == 0 && sendingCode) return
                    calls -= id
                    return@synchronized { answered(id) }
                }
                HelperFrameType.Fetch -> return@synchronized startFetch(id, frame.payload)
                HelperFrameType.FetchCredit -> {
                    val credit = HelperWire.credit(frame.payload) ?: throw HelperProtocolException("Fetch $id has a credit Renkan cannot accept.")
                    fetch(id)?.grant(credit)
                }
                HelperFrameType.Abort -> fetch(id)?.let { val to = fetches!!; return@synchronized { to.abort(id) } }
                else -> throw HelperProtocolException("${frame.type} came again.")
            }
            null
        }
        action?.invoke()
    }

    /** Called holding [lock]. Every frame for a call the helper ended already breaks the protocol. */
    private fun answer(id: Int): CallStream = calls[id]?.takeUnless { it.ended } ?: throw HelperProtocolException(if (used(id)) "Call $id had its answer ended already." else "There is no call $id.")

    /** Called holding [lock]. A fetch that ended is still mentioned, since its end and the helper's frames cross. */
    private fun fetch(id: Int): FetchStream? = fetchStreams[id] ?: if (id <= lastFetch) null else throw HelperProtocolException("There is no fetch $id.")

    private fun startFetch(id: Int, request: ByteArray): (() -> Unit)? {
        // A trial runs without any network, so its fetches never reach the relay.
        if (trying) throw HelperProtocolException("A fetch came during a trial.")
        if (id <= lastFetch) throw HelperProtocolException("Fetch $id came again or out of order.")
        val to = fetches ?: throw HelperProtocolException("A fetch came before the source was opened.")
        lastFetch = id
        if (fetchStreams.size >= MAX_FETCH_STREAMS) {
            queue(HelperFrame(HelperFrameType.FetchEnd, id))
            return null
        }
        val stream = FetchStream(id)
        fetchStreams[id] = stream
        return { to.fetch(id, request, stream) }
    }

    private fun writeAll() {
        val writer = HelperFrameWriter(toHelper)
        try {
            while (true) {
                val frame: HelperFrame
                val last: Boolean
                synchronized(lock) {
                    while (outgoing.isEmpty() && failure == null) lock.wait()
                    if (failure != null) return
                    frame = outgoing.removeFirst()
                    account(frame, -1)
                    last = outgoing.isEmpty()
                    lock.notifyAll()
                }
                writer.write(frame)
                if (frame.type == HelperFrameType.Open || frame.type == HelperFrameType.Trial) sendCode(writer)
                if (last) writer.flush()
                if (frame.type == HelperFrameType.Close) {
                    writer.flush()
                    toHelper.close()
                    return
                }
            }
        } catch (failure: IOException) {
            fail(failure)
        } catch (_: InterruptedException) {
            fail(InterruptedIOException("The writer was interrupted."))
        }
    }

    /** Called on the writer thread, outside [lock]. Makes each Code frame only as the one before it is written. */
    private fun sendCode(writer: HelperFrameWriter) {
        val frames = synchronized(lock) { code.also { code = null } } ?: return
        while (synchronized(lock) { failure == null }) {
            val next = try {
                if (!frames.hasNext()) break
                frames.next()
            } catch (failure: RuntimeException) {
                throw IOException("The extension's code could not be sent.", failure)
            }
            writer.write(HelperFrame(HelperFrameType.Code, 0, next))
        }
        writer.flush()
        // The helper may have ended the open's answer before its code was all written.
        val openEnded = synchronized(lock) {
            sendingCode = false
            (failure == null && calls[0]?.ended == true).also { if (it) calls -= 0 }
        }
        if (openEnded) answered(0)
    }

    /** Waits on [lock], which the caller holds. */
    private fun await() {
        try {
            lock.wait()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted while waiting for the helper.").apply { initCause(failure) }
        }
    }

    /**
     * The answer to one call, which only the helper writes. Closing it before its end cancels the call.
     * What arrives is copied into blocks of [HelperWire.MAX_DATA] bytes, so however small its frames,
     * it holds little more than its credit. Once the connection is lost, an answer that had not ended
     * gives nothing more, not even what it holds: it is cut, and a reader must not take part of it for all.
     */
    private inner class CallStream(private val id: Int) : SourceLine {
        /** All full but the last, which holds [filled] bytes. Reading starts at [offset] in the first. */
        private val chunks = ArrayDeque<ByteArray>()
        private var offset = 0
        private var filled = 0

        /** Guarded by [lock], as is everything here. */
        var buffered = 0
            private set

        val chunkCount: Int get() = chunks.size

        /** How much more the helper may send before Renkan reads some. */
        private var window = HelperWire.WINDOW
        private var unacknowledged = 0
        var ended = false
            private set
        private var closed = false

        fun take(payload: ByteArray) {
            if (payload.size > window) throw HelperProtocolException("Call $id sent more than its credit.")
            window -= payload.size
            if (closed) return
            var from = 0
            while (from < payload.size) {
                if (chunks.isEmpty() || filled == HelperWire.MAX_DATA) {
                    chunks.addLast(ByteArray(HelperWire.MAX_DATA))
                    filled = 0
                }
                val count = minOf(payload.size - from, HelperWire.MAX_DATA - filled)
                payload.copyInto(chunks.last(), filled, from, from + count)
                filled += count
                from += count
            }
            buffered += payload.size
            lock.notifyAll()
        }

        fun end() {
            ended = true
            lock.notifyAll()
        }

        override val input: InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
                if (length == 0) return 0
                while (true) {
                    if (closed) throw IOException("The line is closed.")
                    if (!ended) failure?.let { throw IOException("The helper ended.", it) }
                    if (buffered > 0) break
                    if (ended) return -1
                    await()
                }
                val chunk = chunks.first()
                val end = if (chunks.size == 1) filled else chunk.size
                val count = minOf(length, end - this@CallStream.offset)
                chunk.copyInto(bytes, offset, this@CallStream.offset, this@CallStream.offset + count)
                this@CallStream.offset += count
                if (this@CallStream.offset == end) {
                    chunks.removeFirst()
                    this@CallStream.offset = 0
                    if (chunks.isEmpty()) filled = 0
                }
                buffered -= count
                unacknowledged += count
                if (!ended && unacknowledged >= CREDIT_STEP) {
                    window += unacknowledged
                    queue(HelperFrame(HelperFrameType.AnswerCredit, id, HelperWire.credit(unacknowledged)))
                    unacknowledged = 0
                }
                count
            }

            override fun close() = this@CallStream.close()
        }

        override val output: OutputStream = object : OutputStream() {
            override fun write(byte: Int) = throw IOException("A call's line only carries its answer.")
        }

        override fun close() = synchronized(lock) {
            if (closed) return
            closed = true
            chunks.clear()
            offset = 0
            filled = 0
            buffered = 0
            if (!ended && id > 0) queue(HelperFrame(HelperFrameType.Cancel, id))
            lock.notifyAll()
        }
    }

    /** The answer to one fetch, which only Renkan writes, as the helper's credit allows. */
    private inner class FetchStream(private val id: Int) : SourceLine {
        /** Guarded by [lock], as is everything here. */
        var credit = HelperWire.WINDOW
            private set
        private val pending = ByteArray(HelperWire.MAX_DATA)
        private var pendingSize = 0
        private var closed = false

        fun grant(bytes: Int) {
            if (credit + bytes > HelperWire.WINDOW) throw HelperProtocolException("Fetch $id was given more credit than it was sent.")
            credit += bytes
            lock.notifyAll()
        }

        override val input: InputStream = InputStream.nullInputStream()

        override val output: OutputStream = object : OutputStream() {
            override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) = synchronized(lock) {
                var from = offset
                while (from < offset + length) {
                    open()
                    val count = minOf(offset + length - from, pending.size - pendingSize)
                    bytes.copyInto(pending, pendingSize, from, from + count)
                    pendingSize += count
                    from += count
                    if (pendingSize == pending.size) send()
                }
            }

            override fun flush() = synchronized(lock) {
                open()
                send()
            }

            override fun close() = this@FetchStream.close()
        }

        private fun open() {
            if (closed) throw IOException("The line is closed.")
            failure?.let { throw IOException("The helper ended.", it) }
        }

        /** Called holding [lock]. Queues what is pending, waiting for credit and room as needed. */
        private fun send() {
            while (pendingSize > 0) {
                while (credit == 0 || queuedFetchBytes >= maxQueuedFetchBytes) {
                    await()
                    open()
                }
                val count = minOf(pendingSize, credit, maxQueuedFetchBytes - queuedFetchBytes)
                val payload = pending.copyOf(count)
                pending.copyInto(pending, 0, count, pendingSize)
                pendingSize -= count
                credit -= count
                queue(HelperFrame(HelperFrameType.FetchData, id, payload))
            }
        }

        override fun close() = synchronized(lock) {
            if (closed) return
            closed = true
            fetchStreams -= id
            queue(HelperFrame(HelperFrameType.FetchEnd, id))
            lock.notifyAll()
        }
    }

    companion object {
        /** Calls whose answer has not ended, those given up included. */
        const val MAX_CALLS = 32

        /** Call IDs kept above the lowest unused one. Past them, IDs not yet used count as used. */
        const val MAX_REMEMBERED_CALLS = 4 * MAX_CALLS

        /** Twice what [SourceRelay] admits, since it can admit another fetch before the line of one that ended closes. */
        const val MAX_FETCH_STREAMS = 32
        const val MAX_QUEUED_REQUEST_BYTES = 2 * 1024 * 1024
        const val MAX_QUEUED_FETCH_BYTES = 1024 * 1024
        const val MAX_QUEUED_FRAMES = 4_096
        private const val CREDIT_STEP = HelperWire.WINDOW / 4
    }
}
