package app.renkan.backup

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Writes inflated Protobuf. The receiver must consume the first size bytes before the buffer is reused. */
internal class AndroidBackupEncoder(private val limits: BackupLimits) {
    suspend fun encode(export: AndroidExport, write: (ByteArray, Int) -> Unit) {
        val snapshot = export.snapshot
        require(snapshot.series.size in 1..limits.maxSeries)
        val context = currentCoroutineContext()
        val measure = Wire(limits, context)
        measure.backup(snapshot)
        val output = Wire(limits, context, write)
        output.backup(snapshot)
        output.flush()
        check(output.size == measure.size)
        context.ensureActive()
    }
}

/** Measures a message before writing its length. Only the emitting pass needs a buffer. */
private class Wire(
    private val limits: BackupLimits,
    private val context: CoroutineContext,
    private val write: ((ByteArray, Int) -> Unit)? = null,
    private val depth: Int = 1,
) {
    private val buffer = if (write != null) ByteArray(8192) else null
    private var buffered = 0
    private var records = 0
    var size = 0L
        private set

    fun backup(snapshot: ImportSnapshot) {
        snapshot.series.forEach { book -> message(1, limits.maxSeriesBytes) { series(book) } }
        snapshot.categories.forEach { category ->
            message(2) {
                text(1, category.name)
                number(2, category.order.value)
                if (category.id.isWritten) number(3, category.id.value)
                if (category.flags.isWritten) number(100, category.flags.value)
            }
        }
        snapshot.sources.forEach { source ->
            message(101) {
                text(1, source.name)
                number(2, source.source.number)
            }
        }
        snapshot.savedSearches.forEach { search ->
            message(600) {
                text(1, search.name)
                text(2, search.query.value)
                text(3, search.filters.value)
                number(4, search.source.value.number)
            }
        }
    }

    private val ImportedSourceKey.number: Long get() = (this as ImportedSourceKey.Numbered).id.value

    private fun series(book: ImportedSeries) {
        number(1, book.key.source.number)
        text(2, book.key.key)
        text(3, book.title.value)
        text(4, book.artist)
        text(5, book.author)
        text(6, book.description)
        book.genres.forEach { record(); text(7, it) }
        if (book.status.isWritten) number(8, book.status.value.toLong())
        if (book.addedAt.isWritten) number(13, book.addedAt.value.raw)
        if (book.legacyViewer.isWritten) number(14, book.legacyViewer.value.toLong())
        book.chapters.forEach { chapter ->
            message(16) {
                text(1, chapter.key)
                text(2, chapter.name)
                text(3, chapter.translation)
                flag(4, chapter.isRead.value)
                flag(5, chapter.isBookmarked.value)
                if (chapter.lastPage.isWritten) number(6, chapter.rawLastPage)
                if (chapter.fetchedAt.isWritten) number(7, chapter.rawFetchedAt)
                if (chapter.uploadedAt.isWritten) number(8, chapter.rawUploadedAt)
                if (chapter.number.isWritten) {
                    require(chapter.rawNumber.isFinite())
                    varint((9L shl 3) or 5)
                    val bits = chapter.rawNumber.toRawBits()
                    repeat(4) { byte(bits ushr (8 * it)) }
                }
                number(10, chapter.rawOrder)
            }
        }
        book.categoryOrders.forEach { record(); number(17, it) }
        flag(100, book.isInLibrary.value)
        if (book.chapterFlags.isWritten) number(101, book.chapterFlags.value.toLong())
        book.viewerFlags?.let { number(103, it.toLong()) }
        book.history.forEach { history ->
            message(104) {
                text(1, history.chapterKey)
                number(2, history.lastReadAt.raw)
                if (history.durationMilliseconds.isWritten) number(3, history.durationMilliseconds.value)
            }
        }
        if (book.updateStrategy.isWritten) number(105, book.updateStrategy.value.toLong())
        book.membershipChangedAt?.let { number(107, it.raw) }
        book.excludedTranslators.forEach { record(); text(108, it) }
        if (book.notes.isWritten) text(110, book.notes.value)
        if (book.hasDetails.isWritten) flag(111, book.hasDetails.value)
    }

    private fun record() {
        context.ensureActive()
        require(records < limits.maxRecords)
        records++
    }

    private fun message(field: Int, limit: Int = Int.MAX_VALUE, body: Wire.() -> Unit) {
        record()
        require(depth < limits.maxDepth)
        val measured = Wire(limits, context, depth = depth + 1)
        measured.body()
        require(measured.size <= limit)
        length(field, measured.size)
        if (write == null) {
            require(measured.records <= limits.maxRecords - records)
            records += measured.records
            advance(measured.size)
        } else {
            body()
        }
    }

    private fun text(field: Int, value: String?) {
        if (value == null) return
        require(value.length <= limits.maxTextBytes && '\u0000' !in value)
        var bytes = 0L
        for (c in value) {
            bytes += when {
                c.code < 128 -> 1
                c.code < 2048 || c.isSurrogate() -> 2
                else -> 3
            }
        }
        require(bytes <= limits.maxTextBytes)
        length(field, bytes)
        advance(bytes)
        if (write != null) {
            flush()
            val encoded = value.encodeToByteArray(throwOnInvalidSequence = true)
            write(encoded, encoded.size)
        }
    }

    private fun length(field: Int, bytes: Long) {
        varint((field.toLong() shl 3) or 2)
        varint(bytes)
    }

    private fun flag(field: Int, value: Boolean) = number(field, if (value) 1 else 0)

    private fun number(field: Int, value: Long) {
        varint(field.toLong() shl 3)
        varint(value)
    }

    private fun varint(value: Long) {
        var rest = value
        while (rest ushr 7 != 0L) {
            byte(rest.toInt() or 128)
            rest = rest ushr 7
        }
        byte(rest.toInt())
    }

    private fun advance(bytes: Long) {
        require(bytes <= limits.maxInflatedBytes - size)
        size += bytes
    }

    private fun byte(value: Int) {
        advance(1)
        if (buffer != null) {
            buffer[buffered++] = value.toByte()
            if (buffered == buffer.size) flush()
        }
    }

    fun flush() {
        if (buffered > 0) {
            context.ensureActive()
            checkNotNull(write)(checkNotNull(buffer), buffered)
            buffered = 0
        }
    }
}
