package app.renkan.source

import app.renkan.library.index.RemotePageImage
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred

/** Responses a scripted source streams the way a server does: whole, cut short, as an error page, or stalled. */
internal object StreamingFakeSources {
    /** What a server sends for an address that expired, with a successful status. */
    val expiredPage: ByteArray = "<!DOCTYPE html><html><body>This link has expired.</body></html>".encodeToByteArray()

    fun whole(bytes: ByteArray): RemotePageImage = ScriptedBody(bytes).image(bytes.size.toLong())

    /** Half of [bytes], under the length of all of them. */
    fun short(bytes: ByteArray): RemotePageImage = ScriptedBody(bytes.copyOf(bytes.size / 2)).image(bytes.size.toLong())

    fun expired(): RemotePageImage = ScriptedBody(expiredPage).image(null)
}

/**
 * A body that gives [head], then, when [tail] is given, blocks like a stalled server until it is
 * released or closed, and gives [tail] only once released. Closing it from another thread ends a
 * blocked read.
 */
internal class ScriptedBody(private val head: ByteArray, private val tail: ByteArray? = null) : InputStream() {
    /** Completed once a read waits past [head]. */
    val stalled = CompletableDeferred<Unit>()
    val closed = CompletableDeferred<Unit>()
    private val released = CountDownLatch(1)
    private var position = 0

    fun image(byteCount: Long?): RemotePageImage = RemotePageImage(this, byteCount)

    fun release() = released.countDown()

    override fun read(): Int = throw UnsupportedOperationException()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed.isCompleted) throw IOException("The response was closed.")
        if (position == head.size && tail != null) {
            stalled.complete(Unit)
            check(released.await(10, TimeUnit.SECONDS)) { "The stalled body was never released or closed." }
            if (closed.isCompleted) throw IOException("The response was closed.")
        }
        val all = if (tail != null && released.count == 0L) head + tail else head
        if (position >= all.size) return -1
        val count = minOf(length, (if (position < head.size) head.size else all.size) - position)
        all.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun close() {
        closed.complete(Unit)
        released.countDown()
    }
}
