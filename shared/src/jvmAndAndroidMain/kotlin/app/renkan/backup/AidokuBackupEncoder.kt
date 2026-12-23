package app.renkan.backup

import app.renkan.library.access.StagedFile
import app.renkan.reader.ResourceBudget
import java.io.OutputStream
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Stages a named JSON backup under a generated `.part` filename in [directory], which nothing else reads. The caller supplies
 * a stable, already approved projection and a dedicated memory budget sized for verification at [limits].
 * [stage] lends the file to its callback only and holds the whole budget until it returns. The callback
 * must not reserve from that budget. The name in the backup never determines its path.
 *
 * [stage] counts the backup first and throws [AidokuExportTooLargeException] before it creates a file when the backup
 * would hold more titles, records or bytes than [limits] allow. Records are counted as the decoder counts them.
 */
internal class AidokuBackupEncoder(private val directory: Path, private val memory: ResourceBudget, private val limits: BackupLimits) {
    suspend fun <T> stage(export: AidokuExport, use: suspend (Path, Long) -> T): T = withContext(Dispatchers.IO) {
        val reservation = memory.reserve(memory.capacity)
        try {
            counted(export, limits, coroutineContext) { _, _, _ -> }
            val path = Files.createTempFile(directory, "renkan-", ".aib.part")
            StagedFile(path).use {
                Files.newOutputStream(path).use { stream ->
                    val bounded = BoundedOutput(stream, minOf(limits.maxCompressedBytes, limits.maxInflatedBytes, Int.MAX_VALUE.toLong()))
                    bounded.bufferedWriter().use { AidokuJson(it, limits, coroutineContext).write(export) }
                }
                val decoded = BackupFile(limits).decode { Files.newInputStream(path) }
                require(decoded is BackupDecoding.AidokuDecoded)
                require(decoded.report.ambiguities.isEmpty())
                require(decoded.report.losses.all { it.reason == LossReason.UnknownTime })
                val sources = HashMap<String, String>()
                for (row in decoded.snapshot.manga.orEmpty()) {
                    ensureActive()
                    val source = row.key.source.exactText
                    require(sources.getOrPut(JavaCanonicalText.nfc(source)) { source } == source)
                }
                use(path, Files.size(path))
            }
        } finally {
            reservation.release()
        }
    }
}

/**
 * A digest of the JSON [AidokuBackupEncoder.stage] writes for [export], which is the same for the same records. Throws
 * [AidokuExportTooLargeException] as staging would, without writing a file.
 */
internal suspend fun aidokuDigest(export: AidokuExport, limits: BackupLimits): ByteArray = withContext(Dispatchers.Default) {
    val digest = MessageDigest.getInstance("SHA-256")
    counted(export, limits, coroutineContext) { bytes, offset, length -> digest.update(bytes, offset, length) }
    digest.digest()
}

/** Writes [export] to [sink] and refuses it once the bytes are counted, if they pass [limits]. */
private fun counted(export: AidokuExport, limits: BackupLimits, context: CoroutineContext, sink: (ByteArray, Int, Int) -> Unit) {
    val counted = CountingOutput(sink)
    counted.bufferedWriter().use { AidokuJson(it, limits, context).write(export) }
    if (counted.size > minOf(limits.maxCompressedBytes, limits.maxInflatedBytes, Int.MAX_VALUE.toLong())) throw AidokuExportTooLargeException()
}

private class CountingOutput(private val sink: (ByteArray, Int, Int) -> Unit) : OutputStream() {
    var size = 0L
        private set

    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        sink(bytes, offset, length)
        size += length
    }
}

private class BoundedOutput(private val stream: OutputStream, private var remaining: Long) : OutputStream() {
    override fun write(value: Int) {
        require(remaining > 0)
        remaining--
        stream.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(length <= remaining)
        remaining -= length
        stream.write(bytes, offset, length)
    }
}

private class AidokuJson(private val out: Writer, private val limits: BackupLimits, private val context: CoroutineContext) {
    private var remaining = limits.maxRecords

    fun write(export: AidokuExport) {
        require(export.books.isNotEmpty() && limits.maxDepth >= 4)
        require(export.categories.size <= Short.MAX_VALUE)
        if (export.books.size > limits.maxSeries) throw AidokuExportTooLargeException()
        out.write("{\"name\":")
        require(isUsableIdentity(export.name))
        text(export.name)
        out.write(",\"date\":")
        date(export.createdAtMillis)
        table("categories", export.categories.asSequence()) { key(it) }
        table("manga", export.books.asSequence()) { book ->
            out.write("{\"sourceId\":")
            key(book.source.text)
            out.write(",\"id\":")
            key(book.id)
            out.write(",\"title\":")
            text(book.title)
            out.write(",\"status\":${book.status},\"nsfw\":${book.contentRating},\"viewer\":${book.viewer}}")
        }
        table("library", export.books.asSequence().filter { it.inLibrary }) { book ->
            series(book)
            out.write(",\"dateAdded\":")
            date(book.addedAtMillis, AIDOKU_NEVER_SET)
            out.write(",\"lastOpened\":")
            date(book.openedAtMillis, AIDOKU_NEVER_SET)
            out.write(",\"lastUpdated\":")
            date(book.updatedAtMillis, AIDOKU_NEVER_SET)
            out.write(",\"categories\":[")
            book.categories.forEachIndexed { index, category ->
                record()
                if (index > 0) out.write(",")
                key(category)
            }
            out.write("]}")
        }
        val chapters = export.books.asSequence().flatMap { book -> book.chapters.asSequence().map { book to it } }
        table("chapters", chapters) { (book, chapter) ->
            series(book)
            out.write(",\"id\":")
            key(chapter.id)
            out.write(",\"lang\":")
            text(chapter.language)
            chapter.title?.let {
                out.write(",\"title\":")
                text(it)
            }
            chapter.number?.let {
                require(it.isFinite())
                out.write(",\"chapter\":$it")
            }
            chapter.volume?.let {
                require(it.isFinite())
                out.write(",\"volume\":$it")
            }
            out.write(",\"sourceOrder\":${chapter.order}}")
        }
        table("history", chapters.filter { it.second.history != null }) { (book, chapter) ->
            val history = requireNotNull(chapter.history)
            series(book)
            out.write(",\"chapterId\":")
            key(chapter.id)
            out.write(",\"dateRead\":")
            date(history.readAtMillis, AIDOKU_NEVER_READ)
            history.progress?.let { out.write(",\"progress\":$it") }
            history.total?.let { out.write(",\"total\":$it") }
            out.write(",\"completed\":${history.completed}}")
        }
        out.write("}")
    }

    private fun series(book: AidokuExportBook) {
        out.write("{\"sourceId\":")
        key(book.source.text)
        out.write(",\"mangaId\":")
        key(book.id)
    }

    private fun date(millis: Long?, reserved: Long? = null) {
        if (millis == null) {
            out.write((requireNotNull(reserved) / 1000).toString())
            return
        }
        require(millis != reserved && isAidokuTime(millis))
        out.write((millis / 1000.0).toString())
    }

    private inline fun <T> table(name: String, rows: Sequence<T>, writeRow: (T) -> Unit) {
        var started = false
        for (row in rows) {
            record()
            out.write(if (started) "," else ",\"$name\":[")
            started = true
            writeRow(row)
        }
        if (started) out.write("]")
    }

    private fun record() {
        context.ensureActive()
        charge(1)
    }

    private fun charge(records: Int) {
        if (records > remaining) throw AidokuExportTooLargeException()
        remaining -= records
    }

    /** A key the decoder pools, which counts one more record for each 1,024 characters, as `RecordBudget.addUse` does. */
    private fun key(value: String) {
        require(isUsableIdentity(value))
        charge(value.length / 1024)
        text(value)
    }

    private fun text(value: String) {
        require(value.length <= limits.maxTextBytes)
        out.write("\"")
        var bytesLeft = limits.maxTextBytes
        for ((index, char) in value.withIndex()) {
            bytesLeft -= when {
                char.code < 0x80 -> 1
                char.code < 0x800 || char.isSurrogate() -> 2
                else -> 3
            }
            require(bytesLeft >= 0)
            when {
                char == '"' || char == '\\' -> out.write("\\$char")
                char.code < 32 -> out.write("\\u" + char.code.toString(16).padStart(4, '0'))
                else -> {
                    if (char.isHighSurrogate()) require(value.getOrNull(index + 1)?.isLowSurrogate() == true)
                    if (char.isLowSurrogate()) require(value.getOrNull(index - 1)?.isHighSurrogate() == true)
                    out.write(char.code)
                }
            }
        }
        out.write("\"")
    }
}
