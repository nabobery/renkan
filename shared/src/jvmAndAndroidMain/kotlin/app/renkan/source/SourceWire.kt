package app.renkan.source

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One page of a chapter as its source describes it. Both addresses may expire, so neither is ever stored. */
internal data class SourcePage(val index: Int, val url: String, val imageUrl: String?)

/**
 * What a source answers, as the bytes that leave the process it runs in. Untrusted code runs where
 * they are written, so reading accepts only a whole answer within its limits and nothing after it.
 */
internal object SourceWire {
    const val MAX_ANSWER_BYTES = 8 * 1024 * 1024
    const val MAX_PAGES = 5_000
    const val MAX_KEY = 4_096
    private const val MAX_TITLES = 1_000
    private const val MAX_CHAPTERS = 20_000
    private const val MAX_TEXT = 2_000
    private const val MAX_ADDRESS = 16_384

    fun write(answer: ListedTitles): ByteArray = bytes {
        each(answer.titles) {
            text(it.key)
            text(it.title)
        }
        writeBoolean(answer.hasMore)
    }

    fun titles(bytes: ByteArray): ListedTitles? = whole(bytes) { it.run { ListedTitles(each(MAX_TITLES) { ListedTitle(text(MAX_KEY), text(MAX_TEXT)) }, flag()) } }

    fun write(answer: ListedChapters): ByteArray = bytes {
        text(answer.title)
        each(answer.chapters) {
            text(it.key)
            text(it.name)
            optional(it.number) { number -> writeFloat(number) }
            optional(it.translation) { translation -> text(translation) }
        }
    }

    fun chapters(bytes: ByteArray): ListedChapters? = whole(bytes) { input ->
        input.run {
            ListedChapters(text(MAX_TEXT), each(MAX_CHAPTERS) { ListedChapter(text(MAX_KEY), text(MAX_TEXT), optional { readFloat() }, optional { text(MAX_TEXT) }) })
        }
    }

    fun write(answer: List<SourcePage>): ByteArray = bytes {
        each(answer) {
            writeInt(it.index)
            text(it.url)
            optional(it.imageUrl) { address -> text(address) }
        }
    }

    fun pages(bytes: ByteArray): List<SourcePage>? = whole(bytes) { it.run { each(MAX_PAGES) { SourcePage(readInt(), text(MAX_ADDRESS), optional { text(MAX_ADDRESS) }) } } }

    fun bytes(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()

    /** What [read] makes of [bytes], or null unless it accepts and uses all of them. */
    fun <T : Any> whole(bytes: ByteArray, read: (DataInputStream) -> T): T? = try {
        val input = DataInputStream(bytes.inputStream())
        read(input).takeIf { input.available() == 0 }
    } catch (_: IOException) {
        null
    }

    fun DataOutputStream.text(value: String) {
        val bytes = value.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    fun DataInputStream.text(limit: Int): String {
        val size = readInt()
        // The bytes are in memory already, so a length beyond them allocates nothing.
        if (size < 0 || size > limit * MAX_BYTES_PER_CHAR || size > available()) throw IOException("Text is too long.")
        return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true).also { if (it.length > limit) throw IOException("Text is too long.") }
    }

    fun <T> DataOutputStream.each(items: List<T>, write: DataOutputStream.(T) -> Unit) {
        writeInt(items.size)
        items.forEach { write(it) }
    }

    fun <T> DataInputStream.each(limit: Int, item: DataInputStream.() -> T): List<T> {
        val count = readInt()
        if (count !in 0..limit) throw IOException("The answer has $count entries.")
        return buildList { repeat(count) { add(item()) } }
    }

    private fun <T : Any> DataOutputStream.optional(value: T?, write: DataOutputStream.(T) -> Unit) {
        writeBoolean(value != null)
        if (value != null) write(value)
    }

    private fun <T : Any> DataInputStream.optional(item: DataInputStream.() -> T): T? = if (flag()) item() else null

    private fun DataInputStream.flag(): Boolean = when (readByte().toInt()) {
        0 -> false
        1 -> true
        else -> throw IOException("Neither yes nor no.")
    }

    private const val MAX_BYTES_PER_CHAR = 3
}

/**
 * Writes a body whose reader can tell its end from the end of the process that wrote it. Closing
 * without [finish] or [fail] leaves the body unfinished.
 */
internal class FramedOutput(out: OutputStream) : FilterOutputStream(out) {
    private val data = DataOutputStream(out)

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var from = offset
        while (from < offset + length) {
            val size = minOf(MAX_CHUNK, offset + length - from)
            data.writeInt(size)
            data.write(bytes, from, size)
            from += size
        }
    }

    fun finish() {
        data.writeInt(END)
        data.flush()
    }

    fun fail(failure: SourceFailure) {
        data.writeInt(FAILED)
        data.writeByte(failure.problem.ordinal)
        data.writeUTF(failure.detail.orEmpty().take(MAX_DETAIL))
        data.flush()
    }

    companion object {
        const val MAX_CHUNK = 64 * 1024
        const val END = 0
        const val FAILED = -1
        const val MAX_DETAIL = 300
    }
}

/** Reads what [FramedOutput] wrote. Anything but its end throws, so a cut body is never taken for a whole one. */
internal class FramedInput(private val source: InputStream) : InputStream() {
    private val data = DataInputStream(source)
    private var left = 0
    private var ended = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0 && !advance()) return -1
        val count = source.read(bytes, offset, minOf(length, left))
        if (count == -1) throw EOFException("The body was cut.")
        left -= count
        return count
    }

    private fun advance(): Boolean {
        if (ended) return false
        when (val size = data.readInt()) {
            FramedOutput.END -> ended = true
            FramedOutput.FAILED -> {
                val problem = SourceProblem.entries.getOrNull(data.readByte().toInt()) ?: SourceProblem.Failed
                throw SourceFailure(problem, data.readUTF().take(FramedOutput.MAX_DETAIL).ifEmpty { null })
            }
            in 1..FramedOutput.MAX_CHUNK -> left = size
            else -> throw IOException("A chunk cannot have $size bytes.")
        }
        return !ended
    }

    override fun close() = source.close()
}

/** Everything left in this stream, which must be at most [limit] bytes. */
internal fun InputStream.readAtMost(limit: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val chunk = ByteArray(16 * 1024)
    while (true) {
        val count = read(chunk)
        if (count == -1) return bytes.toByteArray()
        if (bytes.size() + count > limit) throw SourceFailure(SourceProblem.TooLarge)
        bytes.write(chunk, 0, count)
    }
}
