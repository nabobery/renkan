package app.renkan.library.index

import app.renkan.library.index.TestImages.jpeg
import app.renkan.library.index.TestImages.png
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import kotlin.test.assertTrue

/** An in-memory archive that records how it was read and whether it was closed. */
class TrackingChannel(private val bytes: ByteArray, private val beforeRead: (TrackingChannel) -> Unit = {}) : SeekableByteChannel {

    private var position = 0L
    var reads = 0
        private set
    var bytesRead = 0L
        private set
    var lowestReadPosition = Long.MAX_VALUE
        private set
    var closed = false
        private set

    override fun read(destination: ByteBuffer): Int {
        if (closed) throw ClosedChannelException()
        reads++
        beforeRead(this)
        if (position >= bytes.size) return -1
        val count = minOf(destination.remaining().toLong(), bytes.size - position).toInt()
        destination.put(bytes, position.toInt(), count)
        lowestReadPosition = minOf(lowestReadPosition, position)
        position += count
        bytesRead += count
        return count
    }

    override fun position(): Long = position

    override fun position(newPosition: Long): SeekableByteChannel = apply { position = newPosition }

    override fun size(): Long = bytes.size.toLong()

    override fun write(source: ByteBuffer): Int = throw NonWritableChannelException()

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    override fun isOpen(): Boolean = !closed

    override fun close() {
        closed = true
    }
}

/** Opens [bytes] through [TrackingChannel]s and checks that each one was closed. */
class TrackedArchive(private val bytes: ByteArray) {

    val channels = mutableListOf<TrackingChannel>()

    fun open(): SeekableByteChannel = TrackingChannel(bytes).also { channels += it }

    fun assertClosed() {
        assertTrue(channels.isNotEmpty() && channels.all { it.closed }, "Every opened channel should be closed")
    }
}

/**
 * Pages like the generated mixed chapter: numbered pages in scrambled archive order, a JPEG, a
 * spread, a PNG cut off halfway, text under a PNG name, and both Unicode spellings of page 13.
 */
object MixedChapter {

    const val NFC = "page-13-café.png"
    const val NFD = "page-13-café.png"

    private fun page(number: Int) = png(800, 1200, label = "page $number")

    val files: List<Pair<String, ByteArray>> = listOf(
        "page-10.png" to page(10),
        "page-3.png" to page(3),
        NFC to png(800, 1200, label = "NFC NAME"),
        "page-1.png" to page(1),
        "page-7.png" to png(800, 1200, label = "x".repeat(400)).let { it.copyOf(it.size / 2) },
        "page-12.png" to page(12),
        "page-5.jpg" to jpeg(1200, 800),
        "page-2.png" to page(2),
        NFD to png(800, 1200, label = "NFD NAME"),
        "page-9.png" to page(9),
        "page-4.png" to png(1600, 1200, label = "LEFT RIGHT"),
        "page-11.png" to page(11),
        "page-6.png" to page(6),
        "page-8.png" to "This is not an image. It only has a .png name.\n".encodeToByteArray(),
    )

    val readingOrder = (1..12).map { if (it == 5) "page-5.jpg" else "page-$it.png" } + listOf(NFD, NFC)

    fun entries(method: Int = TestZip.STORED) = files.map { (name, data) -> TestZip.Entry(name, data, method) }

    fun bytesOf(name: String): ByteArray = files.single { it.first == name }.second
}

fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
