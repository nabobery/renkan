package app.renkan.activation

import app.renkan.source.FetchRequest
import app.renkan.source.HelperFrameReader
import app.renkan.source.HelperFrameType
import app.renkan.source.HelperSide
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * Everything one helper sent Renkan, kept as it came and before Renkan judged any of it, so a test sees each
 * request the helper asked the broker for, admitted or refused, with its headers and body. A reader that falls more
 * than [handoffLimit] bytes behind fails, while every byte is still kept up to [limit] and counted.
 */
internal class HelperIngress(private val limit: Int = 64 shl 20, private val handoffLimit: Int = 64 shl 20) {
    private val bytes = ByteArrayOutputStream()
    private var count = 0L
    private val ended = CompletableFuture<Boolean>()

    /** Whether more came than [limit], past which nothing more is kept and nothing kept counts as complete. */
    @Volatile
    var overflowed = false
        private set

    /** How many bytes came, kept or not, which a test compares with what the launcher says it relayed. */
    val received: Long get() = synchronized(bytes) { count }

    private fun take(chunk: ByteArray, length: Int) = synchronized(bytes) {
        count += length
        val room = minOf(length, limit - bytes.size())
        if (room < length) overflowed = true
        if (room > 0) bytes.write(chunk, 0, room)
    }

    /**
     * [input] as a reader of it would see it, fed by a thread of its own that keeps every byte as it comes until the
     * stream ends, however much of it anyone reads on. So what is kept never depends on what Renkan's reader takes
     * apart: bytes after a frame it rejected, or after it stopped, are kept as the launcher counted them.
     */
    fun relay(input: InputStream): InputStream {
        val handoff = Handoff(handoffLimit)
        thread(isDaemon = true, name = "Renkan test ingress") {
            val buffer = ByteArray(64 * 1024)
            try {
                input.use {
                    while (true) {
                        val read = it.read(buffer)
                        if (read == -1) break
                        take(buffer, read)
                        handoff.put(buffer.copyOf(read))
                    }
                }
                handoff.end(null)
                ended.complete(true)
            } catch (failure: IOException) {
                handoff.end(failure)
                ended.complete(false)
            }
        }
        return handoff
    }

    /** Whether, within [timeout], the helper's stream was read to its end without failing and all of it was kept. */
    fun awaitWhole(timeout: Duration): Boolean = try {
        ended.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS) && !overflowed
    } catch (_: TimeoutException) {
        false
    }

    /**
     * What the relay's thread has read and no reader took yet, at most [limit] bytes. A reader that closes it, or
     * that fell behind by more, takes nothing more, and the thread reads on.
     */
    private class Handoff(private val limit: Int) : InputStream() {
        private val lock = Object()
        private val chunks = ArrayDeque<ByteArray>()
        private var queued = 0L
        private var offset = 0
        private var ended = false
        private var failure: IOException? = null
        private var closed = false
        private var behind = false

        fun put(chunk: ByteArray) = synchronized(lock) {
            if (closed || behind) return@synchronized
            if (queued + chunk.size > limit) {
                behind = true
                chunks.clear()
                queued = 0
                offset = 0
            } else {
                chunks.addLast(chunk)
                queued += chunk.size
            }
            lock.notifyAll()
        }

        fun end(failure: IOException?) = synchronized(lock) {
            ended = true
            this.failure = failure
            lock.notifyAll()
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
            if (length == 0) return 0
            while (chunks.isEmpty()) {
                if (closed) throw IOException("The stream is closed.")
                if (behind) throw IOException("The reader fell more than $limit bytes behind the helper.")
                failure?.let { throw IOException("The helper's stream broke.", it) }
                if (ended) return -1
                try {
                    lock.wait()
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Interrupted while waiting for the helper.").apply { initCause(interrupted) }
                }
            }
            if (closed) throw IOException("The stream is closed.")
            val chunk = chunks.first()
            val count = minOf(length, chunk.size - this.offset)
            chunk.copyInto(buffer, offset, this.offset, this.offset + count)
            this.offset += count
            queued -= count
            if (this.offset == chunk.size) {
                chunks.removeFirst()
                this.offset = 0
            }
            count
        }

        override fun close() = synchronized(lock) {
            closed = true
            chunks.clear()
            queued = 0
            lock.notifyAll()
        }
    }

    fun snapshot(): ByteArray = synchronized(bytes) { bytes.toByteArray() }

    /**
     * What the bytes hold, labelled: all of them as they came; each fetch request as its method, address, headers
     * and body; each answer joined across its frames; every other frame's payload; and whatever follows a frame
     * that breaks the protocol, which no reader took apart.
     */
    fun pieces(): List<Pair<String, ByteArray>> {
        val all = snapshot()
        val pieces = mutableListOf("everything" to all)
        val answers = LinkedHashMap<Int, ByteArrayOutputStream>()
        val counted = CountingInput(ByteArrayInputStream(all))
        val reader = HelperFrameReader(counted, HelperSide.Parent)
        var framedUpTo = 0L
        try {
            while (true) {
                val frame = reader.next() ?: break
                framedUpTo = counted.count
                when (frame.type) {
                    HelperFrameType.Answer -> answers.getOrPut(frame.id) { ByteArrayOutputStream() }.write(frame.payload)
                    HelperFrameType.Fetch -> pieces += "fetch ${frame.id}" to (FetchRequest.read(frame.payload)?.let(::describe) ?: frame.payload)
                    else -> pieces += "${frame.type} ${frame.id}" to frame.payload
                }
            }
        } catch (_: Exception) {
            pieces += "unframed" to all.copyOfRange(framedUpTo.toInt(), all.size)
        }
        answers.forEach { (id, answer) -> pieces += "answer $id" to answer.toByteArray() }
        return pieces
    }

    private fun describe(request: FetchRequest): ByteArray = ByteArrayOutputStream().also { out ->
        out.write("${request.method} ${request.url}\n".encodeToByteArray())
        request.headers.forEach { (name, value) -> out.write("$name: $value\n".encodeToByteArray()) }
        request.body?.let(out::write)
    }.toByteArray()

    private class CountingInput(input: InputStream) : FilterInputStream(input) {
        var count = 0L
            private set

        override fun read(): Int = super.read().also { if (it != -1) count++ }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also { if (it > 0) count += it }
    }
}

/**
 * Secret values a helper must never pass on, and how a test finds them in what reached it: as they are, as
 * hexadecimal of their text in either case, and in Base64 at any of the three alignments a longer text can give.
 */
internal class Honeytokens(val values: List<String>) {
    private val forms: Map<String, List<String>> = values.associateWith { value ->
        val bytes = value.encodeToByteArray()
        val hex = bytes.toHexString()
        // Base64 of a text that holds the value shows, whatever comes before it, the characters of the value's whole groups of three.
        val base64 = (0..2).mapNotNull { skip ->
            val whole = (bytes.size - skip) / 3 * 3
            if (whole <= 0) null else Base64.getEncoder().withoutPadding().encodeToString(bytes.copyOfRange(skip, skip + whole))
        }
        listOf(value, hex, hex.uppercase()) + base64
    }

    /** The values found in [data], in any of their forms. */
    fun foundIn(data: ByteArray): List<String> {
        // One character per byte, so no decoding can hide a value among bytes that are not text.
        val text = String(data, Charsets.ISO_8859_1)
        return values.filter { value -> forms.getValue(value).any { it in text } }
    }
}
