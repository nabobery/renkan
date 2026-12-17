package app.renkan.backup

import app.renkan.catalog.ProtoWriter
import app.renkan.catalog.SourceId
import app.renkan.catalog.proto
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/** Runs a test that decodes. */
fun decoding(body: suspend CoroutineScope.() -> Unit) = runBlocking { body() }

typealias Fields = ProtoWriter.() -> Unit

fun ProtoWriter.float(field: Int, value: Float) {
    key(field, 5)
    val bits = value.toRawBits()
    raw(bits and 0xFF, (bits ushr 8) and 0xFF, (bits ushr 16) and 0xFF, (bits ushr 24) and 0xFF)
}

/** Serves [bytes] at most [step] at a time, so values fall across reads. */
class ByteInput(private val bytes: ByteArray, private val step: Int = Int.MAX_VALUE, private val beforeRead: (Int) -> Unit = {}) : BackupInput {
    var position = 0
        private set
    var reads = 0
        private set

    override fun read(into: ByteArray, offset: Int, count: Int): Int {
        beforeRead(reads++)
        if (position == bytes.size) return -1
        val length = minOf(count, step, bytes.size - position)
        bytes.copyInto(into, offset, position, position + length)
        position += length
        return length
    }
}

fun numbered(id: Long): ImportedSourceKey = ImportedSourceKey.Numbered(SourceId(id))

fun seriesKey(source: Long, key: String) = ImportedSeriesKey(numbered(source), key)

fun ProtoWriter.series(source: Long, key: String, fields: Fields = {}) = message(1) {
    varint(1, source)
    text(2, key)
    fields()
}

fun ProtoWriter.chapter(key: String, name: String = key, fields: Fields = {}) = message(16) {
    text(1, key)
    text(2, name)
    fields()
}

fun ProtoWriter.category(name: String, order: Long? = null, fields: Fields = {}) = message(2) {
    text(1, name)
    order?.let { varint(2, it) }
    fields()
}

fun ProtoWriter.source(id: Long, name: String?) = message(101) {
    name?.let { text(1, it) }
    varint(2, id)
}

/** A source label as early backups write it. */
fun ProtoWriter.earlySource(id: Long, name: String?, fields: Fields = {}) = message(100) {
    name?.let { text(0, it) }
    varint(1, id)
    fields()
}

/** A last-read time as early backups write it, inside a series. */
fun ProtoWriter.earlyHistory(chapterKey: String, lastRead: Long, fields: Fields = {}) = message(102) {
    text(0, chapterKey)
    varint(1, lastRead)
    fields()
}

/** Backups of series "s" of source 7 with one early record each, before or after everything else. */
fun earlyFiles(atRoot: Fields = {}, inSeries: Fields = {}): Map<String, Fields> = mapOf<String, Fields>(
    "label first" to { earlySource(7, "Old"); atRoot(); series(7, "s") { inSeries() } },
    "label last" to { atRoot(); series(7, "s") { inSeries() }; earlySource(7, "Old") },
    "history first" to { series(7, "s") { earlyHistory("c", 5); inSeries() }; atRoot() },
    "history last" to { atRoot(); series(7, "s") { inSeries(); earlyHistory("c", 5) } },
)

suspend fun decode(
    bytes: ByteArray,
    app: AndroidBackupApp? = null,
    limits: BackupLimits = BackupLimits(),
    step: Int = Int.MAX_VALUE,
): BackupDecoding = AndroidBackupDecoder(limits).decode(ByteInput(bytes, step), app)

suspend fun decoded(app: AndroidBackupApp? = null, limits: BackupLimits = BackupLimits(), step: Int = Int.MAX_VALUE, fields: Fields): BackupDecoding.Decoded =
    when (val result = decode(proto(fields), app, limits, step)) {
        is BackupDecoding.Decoded -> result
        else -> fail("Not decoded: $result")
    }

suspend fun problem(bytes: ByteArray, app: AndroidBackupApp? = null, limits: BackupLimits = BackupLimits()): BackupProblem =
    when (val result = decode(bytes, app, limits)) {
        is BackupDecoding.Refused -> result.problem
        else -> fail("Not refused: $result")
    }
