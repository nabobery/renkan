package app.renkan.source

import app.renkan.activation.ExtensionEntries
import app.renkan.activation.ExtensionLibrary
import app.renkan.activation.TrialAnswer
import app.renkan.activation.TrialOutcome
import app.renkan.activation.TrialReport
import app.renkan.catalog.SourceId
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The entry point of a desktop helper's JVM, which a platform's confinement adapter starts and nothing
 * else does. Its frames go on standard output, which nothing else of the helper may write to, so what
 * Java code prints goes nowhere. It ends the JVM once Renkan closes its input or the wire breaks, since
 * extension code may leave threads behind that would otherwise keep it running.
 */
internal object DesktopHelperHost {
    @JvmStatic
    fun main(args: Array<String>) {
        val frames = FileOutputStream(FileDescriptor.out)
        val nowhere = PrintStream(OutputStream.nullOutputStream())
        System.setOut(nowhere)
        System.setErr(nowhere)
        val status = try {
            HelperHost(FileInputStream(FileDescriptor.`in`), frames).run()
            0
        } catch (_: Throwable) {
            1
        }
        Runtime.getRuntime().halt(status)
    }
}

/**
 * The helper's side of one epoch: it says hello, takes one open or one trial and the code that follows,
 * and answers calls within the credit Renkan gives, asking Renkan for every request the code makes.
 * Nothing but frames reaches it, so it holds no path, secret or grant. A trial runs with no network.
 */
internal class HelperHost(input: InputStream, output: OutputStream, private val library: () -> ClassLoader = ::extensionLibrary) {
    private val reader = HelperFrameReader(input, HelperSide.Helper)
    private val writer = HelperFrameWriter(BufferedOutputStream(output, HelperWire.HEADER_BYTES + HelperWire.MAX_DATA))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards what follows. Never held while a frame is written, except to keep fetch IDs in the order they grow. */
    private val lock = Object()
    private val answers = HashMap<Int, AnswerStream>()
    private val fetches = HashMap<Int, FetchAnswer>()
    private var lastFetch = 0
    private var closed = false

    /** Read only on the reader's thread. */
    private var started: Start? = null
    private var code: HelperCodeReader? = null

    private val calls = ConcurrentHashMap<Int, Job>()
    private val responder = CompletableDeferred<SourceResponder>()

    private sealed interface Start {
        data object Trial : Start
        class Open(val sourceId: SourceId) : Start
    }

    /** Serves until Renkan closes the helper's input or asks it to end. Throws when the wire breaks. */
    fun run() {
        try {
            send(HelperFrame(HelperFrameType.Hello, 0))
            while (true) {
                val frame = reader.next() ?: return
                if (!receive(frame)) return
            }
        } finally {
            end()
        }
    }

    /** Returns false once Renkan asked the helper to end. */
    private fun receive(frame: HelperFrame): Boolean {
        val id = frame.id
        when (frame.type) {
            HelperFrameType.Open -> {
                val open = HelperWire.open(frame.payload) ?: throw HelperProtocolException("The open is not one a helper accepts.")
                // Settings reach a source through its app's preferences, which the desktop does not offer yet.
                begin(Start.Open(open.sourceId), open.code)
            }
            HelperFrameType.Trial -> begin(Start.Trial, HelperWire.trial(frame.payload) ?: throw HelperProtocolException("The trial is not one a helper accepts."))
            HelperFrameType.Code -> {
                val receiving = code ?: throw HelperProtocolException("Code came before an open or a trial.")
                receiving.take(frame.payload)
                if (receiving.complete) startCode(receiving.code())
            }
            HelperFrameType.Call -> {
                if (started !is Start.Open) throw HelperProtocolException("A call came without an open.")
                val (kind, argument) = HelperWire.call(frame.payload) ?: throw HelperProtocolException("Call $id asks for nothing known.")
                serve(id) { out -> responder.await().answer(kind, argument, out) }
            }
            HelperFrameType.Cancel -> {
                synchronized(lock) { answers[id]?.cancel() }
                calls[id]?.cancel()
            }
            HelperFrameType.AnswerCredit -> {
                val credit = HelperWire.credit(frame.payload) ?: throw HelperProtocolException("Call $id has a credit the helper cannot accept.")
                synchronized(lock) { answers[id]?.grant(credit) }
            }
            HelperFrameType.FetchData -> synchronized(lock) { fetches[id] }?.take(frame.payload)
            HelperFrameType.FetchEnd -> synchronized(lock) { fetches.remove(id) }?.end()
            HelperFrameType.Close -> return false
            else -> throw HelperProtocolException("${frame.type} is not for a helper.")
        }
        return true
    }

    private fun begin(start: Start, manifest: HelperCodeManifest) {
        if (started != null) throw HelperProtocolException("A second open or trial came.")
        started = start
        code = HelperCodeReader(manifest)
    }

    private fun startCode(received: HelperCode) = when (val start = started) {
        Start.Trial -> serve(0) { out ->
            FramedOutput(out).run {
                write(TrialAnswer.encode(trial(received)))
                finish()
            }
        }
        is Start.Open -> serve(0) { out ->
            val source = try {
                open(start.sourceId, received)
            } catch (failure: Throwable) {
                responder.completeExceptionally(failure)
                throw failure
            }
            responder.complete(source)
            FramedOutput(out).finish()
        }
        null -> error("Code came whole without a start.")
    }

    /** Starts the entry classes without any network and says what they created. */
    private fun trial(code: HelperCode): TrialReport {
        ExtensionEntries.provide { throw IOException("Renkan makes no requests while it tries an extension.") }
        val outcome = try {
            TrialOutcome.Started(ExtensionEntries.provided(ExtensionEntries.start(code.entryClasses, HelperClassLoader(code, library()))))
        } catch (failure: Throwable) {
            ExtensionEntries.outcomeOf(failure)
        }
        return TrialReport(outcome)
    }

    private fun open(sourceId: SourceId, code: HelperCode): SourceResponder {
        ExtensionEntries.provide(::fetch)
        val source = ExtensionEntries.start(code.entryClasses, HelperClassLoader(code, library())).singleOrNull { it.id == sourceId.value }
            ?: throw SourceFailure(SourceProblem.Unavailable, "The extension no longer has this source.")
        return SourceResponder(source)
    }

    /** Answers call [id], or the open or trial on 0, with what [write] writes. What it throws is the answer instead. */
    private fun serve(id: Int, write: suspend (OutputStream) -> Unit) {
        val stream = AnswerStream(id)
        synchronized(lock) {
            if (closed) return
            if (id in answers) throw HelperProtocolException("Call $id came twice.")
            answers[id] = stream
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                write(stream)
            } catch (failure: Throwable) {
                // Nobody may wait for it any more.
                runCatching { FramedOutput(stream).fail(SourceResponder.failureOf(failure)) }
            }
        }
        calls[id] = job
        job.invokeOnCompletion {
            calls.remove(id, job)
            stream.end()
        }
        job.start()
    }

    /** Asks Renkan for [request]. IDs reach Renkan in the order they grow. */
    private fun fetch(request: FetchRequest): PendingFetch {
        val bytes = request.toBytes()
        if (bytes.size > FetchRequest.MAX_BYTES) throw SourceFailure(SourceProblem.TooLarge)
        val answer = synchronized(lock) {
            if (closed) throw SourceFailure(SourceProblem.Unavailable, "The helper is ending.")
            val id = ++lastFetch
            FetchAnswer(id).also {
                fetches[id] = it
                send(HelperFrame(HelperFrameType.Fetch, id, bytes))
            }
        }
        return object : PendingFetch {
            override val answer: InputStream = answer
            override fun close() = answer.abandon()
        }
    }

    private fun send(frame: HelperFrame) = synchronized(writer) {
        writer.write(frame)
        writer.flush()
    }

    private fun end() {
        val open = synchronized(lock) {
            closed = true
            lock.notifyAll()
            fetches.values.toList().also { fetches.clear() }
        }
        open.forEach { it.end() }
        scope.cancel()
    }

    /** One answer, sent as far as the credit Renkan gave goes. Guarded by [lock], as is everything here. */
    private inner class AnswerStream(private val id: Int) : OutputStream() {
        private var credit = HelperWire.WINDOW

        /** Renkan gave the call up, or its answer ended. */
        private var over = false

        fun grant(bytes: Int) {
            if (credit + bytes > HelperWire.WINDOW) throw HelperProtocolException("Call $id was given more credit than it sent.")
            credit += bytes
            lock.notifyAll()
        }

        fun cancel() {
            over = true
            lock.notifyAll()
        }

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var from = offset
            while (from < offset + length) {
                val count = synchronized(lock) {
                    while (!over && !closed && credit == 0) lock.wait()
                    if (over || closed) throw IOException("Nobody waits for call $id any more.")
                    minOf(offset + length - from, credit, HelperWire.MAX_DATA).also { credit -= it }
                }
                send(HelperFrame(HelperFrameType.Answer, id, bytes.copyOfRange(from, from + count)))
                from += count
            }
        }

        /** Ends the answer, once. Its writes all came before, on the call's own coroutine. */
        fun end() {
            val first = synchronized(lock) {
                over = true
                lock.notifyAll()
                answers.remove(id) != null
            }
            if (first) runCatching { send(HelperFrame(HelperFrameType.AnswerEnd, id)) }
        }
    }

    /** What Renkan sends for one fetch, which gives it credit as the code reads it. */
    private inner class FetchAnswer(private val id: Int) : InputStream() {
        private val chunks = ArrayDeque<ByteArray>()
        private var offset = 0
        private var ended = false
        private var abandoned = false
        private var unacknowledged = 0

        fun take(bytes: ByteArray) = synchronized(this) {
            if (!abandoned) chunks.addLast(bytes)
            (this as Object).notifyAll()
        }

        fun end() = synchronized(this) {
            ended = true
            (this as Object).notifyAll()
        }

        /** The code closed it before its end, so Renkan can stop sending. */
        fun abandon() {
            val abort = synchronized(this) {
                val wasOpen = !ended && !abandoned
                abandoned = true
                chunks.clear()
                (this as Object).notifyAll()
                wasOpen
            }
            if (!abort) return
            val known = synchronized(lock) { fetches.remove(id) != null }
            if (known) runCatching { send(HelperFrame(HelperFrameType.Abort, id)) }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val (count, grant) = synchronized(this) {
                while (chunks.isEmpty() && !ended && !abandoned) (this as Object).wait()
                if (abandoned) throw IOException("The fetch was closed.")
                val chunk = chunks.firstOrNull() ?: return -1
                val count = minOf(length, chunk.size - this.offset)
                chunk.copyInto(bytes, offset, this.offset, this.offset + count)
                this.offset += count
                if (this.offset == chunk.size) {
                    chunks.removeFirst()
                    this.offset = 0
                }
                unacknowledged += count
                val grant = if (unacknowledged >= CREDIT_STEP && !ended) unacknowledged.also { unacknowledged = 0 } else 0
                count to grant
            }
            if (grant > 0) runCatching { send(HelperFrame(HelperFrameType.FetchCredit, id, HelperWire.credit(grant))) }
            return count
        }

        override fun close() = abandon()
    }

    private companion object {
        const val CREDIT_STEP = HelperWire.WINDOW / 4

        /** The classes extensions are built for, and the platform's own, and no other class of Renkan's. */
        fun extensionLibrary(): ClassLoader = ExtensionLibrary(HelperHost::class.java.classLoader, ClassLoader.getPlatformClassLoader())
    }
}

/**
 * Defines a version's classes from the bytes its Code frames carried and serves its other entries as
 * resources. Everything else comes from [library]. Nothing here has a path.
 */
internal class HelperClassLoader(private val code: HelperCode, library: ClassLoader) : ClassLoader(library) {
    override fun findClass(name: String): Class<*> {
        val bytes = code.entries[HelperCode.classEntry(name)] ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }

    @Suppress("DEPRECATION")
    override fun findResource(name: String): URL? {
        val bytes = code.entries[name] ?: return null
        // The address is only shown. What it leads to is here, since a name may hold what separates parts of one.
        return URL("package", "", -1, "/$name", object : URLStreamHandler() {
            override fun openConnection(url: URL) = object : URLConnection(url) {
                override fun connect() = Unit
                override fun getInputStream() = ByteArrayInputStream(bytes)
            }
        })
    }

    override fun findResources(name: String): Enumeration<URL> = Collections.enumeration(listOfNotNull(findResource(name)))
}
