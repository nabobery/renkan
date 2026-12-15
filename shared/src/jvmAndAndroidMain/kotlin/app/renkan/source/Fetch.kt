package app.renkan.source

import app.renkan.source.SourceWire.each
import app.renkan.source.SourceWire.text
import java.io.Closeable
import java.io.InputStream

/** A request an extension wants made. It names no credential, because its process has none. */
internal class FetchRequest(val method: String, val url: String, val headers: List<Pair<String, String>>, val body: ByteArray?) {

    fun toBytes(): ByteArray = SourceWire.bytes {
        text(method)
        text(url)
        each(headers) { (name, value) ->
            text(name)
            text(value)
        }
        writeInt(body?.size ?: -1)
        body?.let(::write)
    }

    companion object {
        /** Well below what one Binder transaction can carry. */
        const val MAX_BYTES = 256 * 1024
        private const val MAX_HEADERS = 200

        fun read(bytes: ByteArray): FetchRequest? = if (bytes.size > MAX_BYTES) null else SourceWire.whole(bytes) { input ->
            input.run {
                FetchRequest(text(16), text(16_384), each(MAX_HEADERS) { text(256) to text(16_384) }, readInt().takeIf { it >= 0 }?.let { size ->
                    if (size > available()) throw java.io.IOException("The body was cut.")
                    ByteArray(size).also(::readFully)
                })
            }
        }
    }
}

/** How a server answered, ahead of the body. */
internal class FetchHead(val status: Int, val headers: List<Pair<String, String>>) {

    fun toBytes(): ByteArray = SourceWire.bytes {
        writeInt(status)
        each(headers) { (name, value) ->
            text(name)
            text(value)
        }
    }

    companion object {
        private const val MAX_HEADERS = 1_000

        fun read(bytes: ByteArray): FetchHead? = SourceWire.whole(bytes) { input ->
            input.run { FetchHead(readInt(), each(MAX_HEADERS) { text(1_024) to text(65_536) }) }
        }
    }
}

/**
 * A fetch under way. [answer] blocks for the first bytes of the answer, which are its [FetchHead]
 * and then its body. Closing from any thread ends the fetch and whatever still reads from it.
 */
internal interface PendingFetch : Closeable {
    val answer: InputStream
}

/** How the process of an extension asks Renkan for a request. */
internal fun interface FetchPort {
    fun start(request: FetchRequest): PendingFetch
}
