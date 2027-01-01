package app.renkan.activation

import app.renkan.source.FetchRequest
import app.renkan.source.HelperFrameReader
import app.renkan.source.HelperFrameType
import app.renkan.source.HelperSide
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Base64

/**
 * Everything one helper sent Renkan, kept as it came and before Renkan judged any of it, so a test sees each
 * request the helper asked the broker for, admitted or refused, with its headers and body.
 */
internal class HelperIngress(private val limit: Int = 64 shl 20) {
    private val bytes = ByteArrayOutputStream()

    /** Whether more came than [limit], past which nothing more is kept and nothing kept counts as complete. */
    @Volatile
    var overflowed = false
        private set

    fun take(chunk: ByteArray, offset: Int, length: Int) = synchronized(bytes) {
        val room = minOf(length, limit - bytes.size())
        if (room < length) overflowed = true
        if (room > 0) bytes.write(chunk, offset, room)
    }

    /** [input] as it is, keeping a copy of every byte read from it. */
    fun tap(input: InputStream): InputStream = object : FilterInputStream(input) {
        override fun read(): Int = super.read().also { if (it != -1) take(byteArrayOf(it.toByte()), 0, 1) }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also { if (it > 0) take(buffer, offset, it) }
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
