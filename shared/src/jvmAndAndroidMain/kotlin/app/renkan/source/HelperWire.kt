package app.renkan.source

import app.renkan.catalog.SourceId
import app.renkan.source.SourceWire.each
import app.renkan.source.SourceWire.text
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Which end of a helper's streams a frame is for. */
internal enum class HelperSide { Parent, Helper }

/**
 * What one frame between Renkan and a desktop helper means, who may send it, which IDs it may carry
 * and how long its payload may be. Calls and the open answer are on IDs Renkan chooses, with 0 for
 * the open answer, and fetches on IDs the helper chooses, so each direction of data has one kind of ID.
 */
internal enum class HelperFrameType(val code: Int, val to: HelperSide, val ids: IntRange, val minLength: Int, val maxLength: Int) {
    /** The helper is ready. Its first frame. */
    Hello(1, HelperSide.Parent, 0..0, 0, 0),

    /**
     * Starts the source: its ID, its settings, which are no secret, and the manifest of its code, which
     * [Code] frames carry next. Answered on stream 0.
     */
    Open(2, HelperSide.Helper, 0..0, 1, HelperWire.MAX_REQUEST),

    /** A [SourceCall] and its argument. */
    Call(3, HelperSide.Helper, 1..Int.MAX_VALUE, 1, HelperWire.MAX_REQUEST),

    /** Nobody waits for this call any more. The helper still ends its answer. */
    Cancel(4, HelperSide.Helper, 1..Int.MAX_VALUE, 0, 0),

    /** Part of the answer to a call, within the credit Renkan gave. */
    Answer(5, HelperSide.Parent, 0..Int.MAX_VALUE, 1, HelperWire.MAX_DATA),

    /** A call's answer is over. Each call has exactly one. */
    AnswerEnd(6, HelperSide.Parent, 0..Int.MAX_VALUE, 0, 0),

    /** Renkan read this much more of a call's answer. */
    AnswerCredit(7, HelperSide.Helper, 0..Int.MAX_VALUE, Int.SIZE_BYTES, Int.SIZE_BYTES),

    /** A [FetchRequest]. IDs only grow. */
    Fetch(8, HelperSide.Parent, 1..Int.MAX_VALUE, 1, HelperWire.MAX_REQUEST),

    /** Nobody waits for this fetch any more. */
    Abort(9, HelperSide.Parent, 1..Int.MAX_VALUE, 0, 0),

    /** Part of the answer to a fetch, within the credit the helper gave. */
    FetchData(10, HelperSide.Helper, 1..Int.MAX_VALUE, 1, HelperWire.MAX_DATA),

    /** A fetch's answer is over. */
    FetchEnd(11, HelperSide.Helper, 1..Int.MAX_VALUE, 0, 0),

    /** The helper read this much more of a fetch's answer. */
    FetchCredit(12, HelperSide.Parent, 1..Int.MAX_VALUE, Int.SIZE_BYTES, Int.SIZE_BYTES),

    /** The helper should end now. */
    Close(13, HelperSide.Helper, 0..0, 0, 0),

    /** Part of the verified code the open or trial declared, which follows it before anything else. */
    Code(14, HelperSide.Helper, 0..0, 1, HelperWire.MAX_DATA),

    /**
     * Tries a version instead of opening a source: the manifest of its code, which [Code] frames carry
     * next. The helper starts the entry classes without any network and answers on stream 0 with the
     * [app.renkan.activation.TrialAnswer] of what they created. A helper that fetches while it tries breaks the protocol.
     */
    Trial(15, HelperSide.Helper, 0..0, 1, HelperWire.MAX_REQUEST),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): HelperFrameType? = byCode[code]
    }
}

/** What an open asks a helper to start. */
internal class HelperOpen(val sourceId: SourceId, val settings: Map<String, String>, val code: HelperCodeManifest)

internal class HelperFrame(val type: HelperFrameType, val id: Int, val payload: ByteArray = EMPTY) {
    private companion object {
        val EMPTY = ByteArray(0)
    }
}

/** A frame that breaks the protocol, after which nothing more on its stream can be trusted. */
internal open class HelperProtocolException(message: String) : IOException(message)

/**
 * The frames between Renkan and a desktop helper over two byte streams. Each frame starts with a
 * version, a type, an ID and a payload length, all checked before anything is allocated for the
 * payload. Payloads are plain bytes in [SourceWire]'s forms: nothing is serialized as a Java object.
 */
internal object HelperWire {
    const val VERSION = 1
    const val HEADER_BYTES = 1 + 1 + Int.SIZE_BYTES + Int.SIZE_BYTES

    /** The most one data frame carries, the same as one chunk of a framed body. */
    const val MAX_DATA = FramedOutput.MAX_CHUNK

    /** The most a call, an open or a fetch request carries. */
    const val MAX_REQUEST = FetchRequest.MAX_BYTES

    /** How much of an answer either side may send before the other has read it. */
    const val WINDOW = 256 * 1024

    const val MAX_SETTINGS = 1_000

    fun call(kind: SourceCall, argument: ByteArray): ByteArray = byteArrayOf(kind.ordinal.toByte()) + argument

    fun call(payload: ByteArray): Pair<SourceCall, ByteArray>? {
        val kind = SourceCall.entries.getOrNull(payload.firstOrNull()?.toInt() ?: -1) ?: return null
        return kind to payload.copyOfRange(1, payload.size)
    }

    /**
     * The open for [settings] and [code], or null when its reader would refuse them or they make more than
     * [MAX_REQUEST] bytes, which is known before any are written.
     */
    fun open(sourceId: SourceId, settings: Map<String, String>, code: HelperCodeManifest): ByteArray? {
        if (settings.size > MAX_SETTINGS) return null
        var size = Long.SIZE_BYTES + Int.SIZE_BYTES + (HelperCodeManifest.size(code.entryClasses) ?: return null)
        if (size > MAX_REQUEST) return null
        for ((key, value) in settings) {
            if (key.length > SourceWire.MAX_KEY || value.length > SourceWire.MAX_DESCRIPTION) return null
            size += 2 * Int.SIZE_BYTES + (utf8Size(key) ?: return null) + (utf8Size(value) ?: return null)
            if (size > MAX_REQUEST) return null
        }
        return SourceWire.bytes {
            writeLong(sourceId.value)
            each(settings.entries.toList()) { (key, value) ->
                text(key)
                text(value)
            }
            code.write(this)
        }
    }

    /** How many bytes [text] takes in UTF-8, or null when it has half of a pair, which its reader would not get back. */
    private fun utf8Size(text: String): Int? {
        var size = 0
        var at = 0
        while (at < text.length) {
            val char = text[at]
            size += when {
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                char.isHighSurrogate() && at + 1 < text.length && text[at + 1].isLowSurrogate() -> 4.also { at++ }
                char.isSurrogate() -> return null
                else -> 3
            }
            at++
        }
        return size
    }

    fun open(payload: ByteArray): HelperOpen? = SourceWire.whole(payload) { input ->
        input.run {
            val sourceId = SourceId(readLong())
            val settings = each(MAX_SETTINGS) { text(SourceWire.MAX_KEY) to text(SourceWire.MAX_DESCRIPTION) }
            val code = HelperCodeManifest.read(this) ?: throw IOException("The code's manifest is not one a helper accepts.")
            HelperOpen(sourceId, settings.toMap(), code)
        }
    }

    /** The trial of the code [code] declares, which carries nothing but its manifest. */
    fun trial(code: HelperCodeManifest): ByteArray = SourceWire.bytes { code.write(this) }

    fun trial(payload: ByteArray): HelperCodeManifest? = SourceWire.whole(payload) { input ->
        HelperCodeManifest.read(input) ?: throw IOException("The code's manifest is not one a helper accepts.")
    }

    fun credit(bytes: Int): ByteArray = SourceWire.bytes { writeInt(bytes) }

    fun credit(payload: ByteArray): Int? = SourceWire.whole(payload) { it.readInt() }?.takeIf { it in 1..WINDOW }
}

/** Reads the frames meant for [side]. Anything else, or a stream cut within a frame, throws. */
internal class HelperFrameReader(input: InputStream, private val side: HelperSide) {
    private val data = DataInputStream(input)
    private val header = ByteArray(HelperWire.HEADER_BYTES)

    /** The next frame, or null when the stream ended between frames. */
    fun next(): HelperFrame? {
        val first = data.read()
        if (first == -1) return null
        header[0] = first.toByte()
        data.readFully(header, 1, header.size - 1)
        val version = header[0].toInt() and 0xFF
        val type = HelperFrameType.of(header[1].toInt() and 0xFF)
        val id = int(2)
        val length = int(6)
        val checked = check(version, type, id, length)
        return HelperFrame(checked, id, ByteArray(length).also(data::readFully))
    }

    private fun check(version: Int, type: HelperFrameType?, id: Int, length: Int): HelperFrameType {
        if (version != HelperWire.VERSION) throw HelperProtocolException("Version $version is not ${HelperWire.VERSION}.")
        if (type == null) throw HelperProtocolException("Type ${header[1].toInt() and 0xFF} is unknown.")
        if (type.to != side) throw HelperProtocolException("$type is not for the ${side.name.lowercase()}.")
        if (id !in type.ids) throw HelperProtocolException("$type cannot have ID $id.")
        if (length !in type.minLength..type.maxLength) throw HelperProtocolException("$type cannot carry $length bytes.")
        return type
    }

    private fun int(at: Int): Int =
        (header[at].toInt() and 0xFF shl 24) or (header[at + 1].toInt() and 0xFF shl 16) or (header[at + 2].toInt() and 0xFF shl 8) or (header[at + 3].toInt() and 0xFF)
}

/** Writes frames. Not safe for more than one thread at a time, and it never flushes by itself. */
internal class HelperFrameWriter(private val output: OutputStream) {
    private val header = ByteArray(HelperWire.HEADER_BYTES)

    fun write(frame: HelperFrame) {
        val type = frame.type
        require(frame.id in type.ids) { "$type cannot have ID ${frame.id}." }
        require(frame.payload.size in type.minLength..type.maxLength) { "$type cannot carry ${frame.payload.size} bytes." }
        header[0] = HelperWire.VERSION.toByte()
        header[1] = type.code.toByte()
        put(2, frame.id)
        put(6, frame.payload.size)
        output.write(header)
        if (frame.payload.isNotEmpty()) output.write(frame.payload)
    }

    fun flush() = output.flush()

    private fun put(at: Int, value: Int) {
        header[at] = (value ushr 24).toByte()
        header[at + 1] = (value ushr 16).toByte()
        header[at + 2] = (value ushr 8).toByte()
        header[at + 3] = value.toByte()
    }
}
