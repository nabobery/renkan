package app.renkan.backup

import app.renkan.reader.ResourceBudget
import java.io.OutputStream
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class AidokuExport(
    val name: String,
    val createdAtMillis: Long,
    val categories: List<String>,
    val books: List<AidokuExportBook>,
)

internal data class AidokuExportBook(
    val source: ImportedSourceKey.Scoped,
    val id: String,
    val title: String,
    val status: Short,
    val contentRating: Short,
    val viewer: Short,
    val addedAtMillis: Long?,
    val openedAtMillis: Long?,
    val updatedAtMillis: Long?,
    val categories: Set<String>,
    val chapters: List<AidokuExportChapter>,
)

internal data class AidokuExportChapter(
    val id: String,
    val language: String,
    val order: Short,
    val title: String?,
    val number: Float?,
    val volume: Float?,
    val history: AidokuExportHistory?,
)

internal data class AidokuExportHistory(
    val readAtMillis: Long?,
    val progress: Short?,
    val total: Short?,
    val completed: Boolean,
)

/**
 * Stages a named JSON backup under a generated filename in a private directory. The caller supplies
 * a stable, already approved projection and a dedicated memory budget sized for verification at [limits].
 * [stage] lends the file to its callback only and holds the whole budget until it returns. The callback
 * must not reserve from that budget. The name in the backup never determines its path.
 */
internal class AidokuBackupEncoder(private val directory: Path, private val memory: ResourceBudget, private val limits: BackupLimits) {
    suspend fun <T> stage(export: AidokuExport, use: suspend (Path, Long) -> T): T = withContext(Dispatchers.IO) {
        val reservation = memory.reserve(memory.capacity)
        try {
            val path = Files.createTempFile(directory, "renkan-", ".aib")
            try {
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
            } finally {
                Files.deleteIfExists(path)
            }
        } finally {
            reservation.release()
        }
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
        require(export.books.size in 1..limits.maxSeries && limits.maxDepth >= 4)
        require(export.categories.size <= Short.MAX_VALUE)
        out.write("{\"name\":")
        key(export.name)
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
        table("library", export.books.asSequence()) { book ->
            series(book)
            out.write(",\"dateAdded\":")
            date(book.addedAtMillis, NEVER_SET)
            out.write(",\"lastOpened\":")
            date(book.openedAtMillis, NEVER_SET)
            out.write(",\"lastUpdated\":")
            date(book.updatedAtMillis, NEVER_SET)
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
            date(history.readAtMillis, NEVER_READ)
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
        val seconds = millis / 1000.0
        require(millis != reserved && AidokuTime(seconds, TimeEpoch.Since1970, false).epochMilliseconds == millis)
        out.write(seconds.toString())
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
        require(remaining > 0)
        remaining--
    }

    private fun key(value: String) {
        require(isUsableIdentity(value))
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

    private companion object {
        const val NEVER_SET = 21_600_000L
        const val NEVER_READ = -62_135_769_600_000L
    }
}
