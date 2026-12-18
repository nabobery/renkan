package app.renkan.backup

import app.renkan.backup.BackupProblem.InflatedTooLarge
import app.renkan.backup.BackupProblem.InvalidField
import app.renkan.backup.BackupProblem.MalformedDocument
import app.renkan.backup.BackupProblem.TooManyRecords

internal fun malformed(fault: DocumentFault): Nothing = reject(MalformedDocument(fault))

/**
 * Reads a backup's bytes through one fixed buffer. It asks for at most one byte more than the limit
 * allows and checks for cancellation before each request.
 */
internal class DocumentInput(private val input: BackupInput, private val maxBytes: Long, private val ensureActive: () -> Unit, val buffer: ByteArray = ByteArray(64 * 1024)) {
    constructor(bytes: ByteArray, ensureActive: () -> Unit) : this(BackupInput { _, _, _ -> -1 }, bytes.size.toLong(), ensureActive, bytes) {
        end = bytes.size
    }

    var position = 0
    var end = 0
        private set
    private var bytesReceived = 0L

    /** Adds bytes after those not taken yet. False at the end of the input. */
    fun fill(): Boolean {
        if (position == end) {
            position = 0
            end = 0
        }
        check(end < buffer.size)
        ensureActive()
        val wanted = minOf(buffer.size - end - 1L, maxBytes - bytesReceived).toInt() + 1
        val count = input.read(buffer, end, wanted)
        if (count == -1) return false
        check(count in 1..wanted) { "The input returned $count of $wanted bytes." }
        end += count
        bytesReceived += count
        if (bytesReceived > maxBytes) reject(InflatedTooLarge(maxBytes))
        return true
    }

    fun hasByte(): Boolean = position < end || fill()
}

/** Counts what a document holds against the record limit, each use of a shared object included. */
internal class RecordBudget(private val limit: Int, val ensureActive: () -> Unit) {
    var records = 0
        private set

    fun add(count: Int = 1) {
        ensureActive()
        if (count > limit - records) reject(TooManyRecords(limit))
        records += count
    }

    /**
     * Claims more for long text that is compared or searched at each use. A property list can store it once
     * and use it in every record.
     */
    fun addUse(text: String) = add(text.length / CHARACTERS_PER_RECORD)

    companion object {
        /** No record has more keys. Each further one in an object counts. */
        const val FREE_KEYS = 64
        private const val CHARACTERS_PER_RECORD = 1024
    }
}

internal enum class ValueType { Object, Array, Text, Integer, Real, Date, Boolean, Null, Other }

/**
 * Walks the one document [AidokuRecords] reads, whichever format holds it. Each value must be read or
 * skipped exactly once, in order. The caller says which field it reads, because only Aidoku's own names
 * may appear in a problem.
 */
internal interface DocumentCursor {
    val container: AidokuContainer

    /** The kind of the next value, without taking it. */
    fun type(): ValueType
    fun beginObject()

    /** The next key, or null after the last one, which ends the object. */
    fun nextKey(): String?
    fun beginArray()

    /** False after the last element, which ends the array. */
    fun hasNext(): Boolean
    fun text(): String

    /** The next integer, or null for one outside the range of Long. */
    fun integerOrNull(): Long?
    fun float(): Float
    fun double(): Double
    fun boolean(): Boolean
    fun skip()

    /** Skips the next value, and tells how many elements it has if it is an array. */
    fun skipCounting(): Int

    /** Checks that nothing follows the document. */
    fun finish()
}

internal fun DocumentCursor.integer(): Long = integerOrNull() ?: malformed(DocumentFault.BadNumber)

/** Thrown by a cursor for text over the limit. The caller knows which field that is. */
internal class TextLimitExceeded(val isKey: Boolean) : Exception()

/** Keys longer than this belong to no known record. */
internal const val MAX_KEY_BYTES = 1024

private const val MAX_PAIRWISE_KEYS = 24

/**
 * Whether two of [keys] are equal. Sorting compares hashes first, so neither many keys nor many with one
 * hash make it slow.
 */
internal fun hasRepeated(keys: List<String>): Boolean {
    if (keys.size <= MAX_PAIRWISE_KEYS) {
        for (index in keys.indices) for (earlier in 0 until index) if (keys[index] == keys[earlier]) return true
        return false
    }
    val sorted = keys.sortedWith(compareBy<String> { it.hashCode() }.thenBy { it })
    return (1 until sorted.size).any { sorted[it] == sorted[it - 1] }
}

internal fun invalidField(record: String, field: String, fault: FieldFault): Nothing = reject(InvalidField(record, field, fault))
