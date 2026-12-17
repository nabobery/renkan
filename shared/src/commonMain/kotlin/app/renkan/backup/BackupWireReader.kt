package app.renkan.backup

import app.renkan.backup.BackupProblem.*
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

internal class DecodeUsage : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DecodeUsage>
    var bytes = 0L
    var records = 0
}

internal class BackupRejection(val problem: BackupProblem) : Exception(problem.toString())

internal fun reject(problem: BackupProblem): Nothing = throw BackupRejection(problem)

/**
 * Reads Protobuf records from a stream through one fixed buffer. A length is checked against the rest
 * of its record and its limit before it sizes an allocation. Nested records are read in place.
 *
 * The input is asked for at most one byte more than the inflated limit allows, and cancellation is
 * checked before each request.
 */
internal class BackupWireReader(private val input: BackupInput, private val limits: BackupLimits, private val context: CoroutineContext) {

    private val buffer = ByteArray(BUFFER_BYTES)
    private var bufferPosition = 0
    private var bufferEnd = 0
    private var bytesReceived = 0L
    private var isAtEnd = false
    private var records = 0

    /** The record being read and those around it, the backup itself first. */
    private class Frame(val name: String, val end: Long, val allowsFieldZero: Boolean = false) {
        var seen = 0L
        var seenAbove: HashSet<Int>? = null
    }

    private val frames = ArrayList<Frame>().apply { add(Frame("backup", Long.MAX_VALUE)) }
    private val frame: Frame get() = frames.last()
    private val position: Long get() = bytesReceived - (bufferEnd - bufferPosition)

    /** The field last read, which is one of a nested record's after that was read. */
    var field = 0
        private set
    private var wireType = 0

    fun firstByte(): Int? = if (hasByte()) buffer[bufferPosition].toInt() and 0xFF else null

    /** Reads the next field's key. False at the end of the record. */
    fun next(): Boolean {
        if (position == frame.end || frames.size == 1 && !hasByte()) return false
        val key = varint()
        val number = key ushr 3
        if (number == 0L && !frame.allowsFieldZero || number > MAX_FIELD_NUMBER) reject(InvalidFieldNumber(frame.name))
        field = number.toInt()
        wireType = (key and 7).toInt()
        if (wireType != VARINT && wireType != FIXED64 && wireType != LENGTH_DELIMITED && wireType != FIXED32) {
            reject(UnsupportedWireType(frame.name, field, wireType))
        }
        return true
    }

    /** Whether the field last read has the wire type of a nested record. */
    val isRecord: Boolean get() = wireType == LENGTH_DELIMITED

    /** Whether a field that holds one value was read in this record. */
    fun has(number: Int): Boolean =
        if (number < Long.SIZE_BITS) frame.seen and (1L shl number) != 0L else frame.seenAbove?.contains(number) == true

    fun require(vararg fields: Int) {
        fields.forEach { if (!has(it)) reject(MissingField(frame.name, it)) }
    }

    /** Skips a field without entering it, and counts it as a record. */
    fun skip() {
        count()
        when (wireType) {
            VARINT -> varint()
            FIXED64 -> advance(8)
            LENGTH_DELIMITED -> advance(length())
            FIXED32 -> advance(4)
        }
    }

    /** Skips a nested record without entering it. */
    fun skipRecord() {
        expect(LENGTH_DELIMITED)
        skip()
    }

    fun int64(): Long {
        single(VARINT)
        return varint()
    }

    /** Encoders write a negative number either sign-extended or as its low 32 bits. */
    fun int32(): Int {
        val value = int64()
        if (value !in Int.MIN_VALUE.toLong()..0xFFFF_FFFFL) reject(InvalidValue(frame.name, field))
        return value.toInt()
    }

    fun bool(): Boolean = when (int64()) {
        0L -> false
        1L -> true
        else -> reject(InvalidValue(frame.name, field))
    }

    fun float(): Float {
        single(FIXED32)
        var bits = 0
        repeat(4) { bits = bits or (byte() shl (8 * it)) }
        return Float.fromBits(bits)
    }

    fun text(): String {
        single(LENGTH_DELIMITED)
        return textValue()
    }

    fun addTextTo(values: MutableList<String>) {
        expect(LENGTH_DELIMITED)
        count()
        values.add(textValue())
    }

    /** A repeated number, one to a field or packed. */
    fun addInt64To(values: MutableList<Long>) {
        if (wireType != LENGTH_DELIMITED) {
            expect(VARINT)
            count()
            values.add(varint())
            return
        }
        val length = length()
        val end = position + length
        while (position < end) {
            count()
            values.add(varint(end))
        }
    }

    /** Whether a single bytes field holds exactly `{}`. */
    fun isEmptyJsonObject(): Boolean {
        single(LENGTH_DELIMITED)
        val length = length()
        if (length != 2L) {
            advance(length)
            return false
        }
        val first = byte()
        return (byte() == '}'.code) and (first == '{'.code)
    }

    /** Claims a field that holds one nested record, before [message]. */
    fun single() = single(LENGTH_DELIMITED)

    /**
     * Protobuf has no field 0, but some apps wrote records with one. [allowsFieldZero] accepts it in this
     * record only, not in those inside it.
     */
    inline fun <T> message(name: String, maxBytes: Int = Int.MAX_VALUE, allowsFieldZero: Boolean = false, body: () -> T): T {
        enter(name, maxBytes, allowsFieldZero)
        val value = body()
        leave()
        return value
    }

    fun enter(name: String, maxBytes: Int, allowsFieldZero: Boolean) {
        expect(LENGTH_DELIMITED)
        count()
        if (frames.size == limits.maxDepth) reject(TooDeep(name, limits.maxDepth))
        val length = length()
        if (length > maxBytes) reject(TooLarge(name, maxBytes))
        frames.add(Frame(name, position + length, allowsFieldZero))
    }

    fun leave() {
        check(position == frame.end)
        frames.removeAt(frames.lastIndex)
    }

    private fun count() {
        if (records == limits.maxRecords) reject(TooManyRecords(limits.maxRecords))
        records++
    }

    private fun expect(expected: Int) {
        if (wireType != expected) reject(WrongWireType(frame.name, field, wireType))
    }

    private fun single(expected: Int) {
        expect(expected)
        if (has(field)) reject(RepeatedField(frame.name, field))
        if (field < Long.SIZE_BITS) {
            frame.seen = frame.seen or (1L shl field)
        } else {
            (frame.seenAbove ?: HashSet<Int>().also { frame.seenAbove = it }).add(field)
        }
    }

    private fun textValue(): String {
        val length = length()
        if (length > limits.maxTextBytes) reject(TextTooLong(frame.name, field, limits.maxTextBytes))
        if (length > limits.maxInflatedBytes - position) reject(InflatedTooLarge(limits.maxInflatedBytes))
        val count = length.toInt()
        val bytes: ByteArray
        val start: Int
        if (count <= bufferEnd - bufferPosition) {
            bytes = buffer
            start = bufferPosition
            bufferPosition += count
        } else {
            bytes = ByteArray(count)
            start = 0
            var filled = 0
            while (filled < count) {
                if (!hasByte()) reject(Truncated(frame.name))
                val part = minOf(count - filled, bufferEnd - bufferPosition)
                buffer.copyInto(bytes, filled, bufferPosition, bufferPosition + part)
                bufferPosition += part
                filled += part
            }
        }
        return try {
            bytes.decodeToString(start, start + count, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            reject(InvalidText(frame.name, field))
        }
    }

    /** A length that fits within the rest of this record. */
    private fun length(): Long {
        val length = varint()
        if (length < 0 || length > frame.end - position) reject(Truncated(frame.name))
        return length
    }

    private fun advance(count: Long) {
        if (count > frame.end - position) reject(Truncated(frame.name))
        var left = count
        while (left > 0) {
            if (!hasByte()) reject(Truncated(frame.name))
            val part = minOf(left, (bufferEnd - bufferPosition).toLong())
            bufferPosition += part.toInt()
            left -= part
        }
    }

    private fun varint(end: Long = frame.end): Long {
        var value = 0L
        for (index in 0 until MAX_VARINT_BYTES) {
            if (position == end) reject(Truncated(frame.name))
            val byte = byte()
            if (index == MAX_VARINT_BYTES - 1 && byte > 1) reject(VarintTooLong(frame.name))
            value = value or ((byte and 0x7F).toLong() shl (7 * index))
            if (byte and 0x80 == 0) return value
        }
        reject(VarintTooLong(frame.name))
    }

    private fun byte(): Int {
        if (position == frame.end || !hasByte()) reject(Truncated(frame.name))
        return buffer[bufferPosition++].toInt() and 0xFF
    }

    private fun hasByte(): Boolean {
        if (bufferPosition < bufferEnd) return true
        if (isAtEnd) return false
        context.ensureActive()
        val wanted = minOf(buffer.size - 1L, limits.maxInflatedBytes - bytesReceived).toInt() + 1
        val count = input.read(buffer, 0, wanted)
        bufferPosition = 0
        bufferEnd = 0
        if (count == -1) {
            context[DecodeUsage]?.let {
                it.bytes = bytesReceived
                it.records = records
            }
            isAtEnd = true
            return false
        }
        check(count in 1..wanted) { "The input returned $count of $wanted bytes." }
        bufferEnd = count
        bytesReceived += count
        if (bytesReceived > limits.maxInflatedBytes) reject(InflatedTooLarge(limits.maxInflatedBytes))
        return true
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val VARINT = 0
        const val FIXED64 = 1
        const val LENGTH_DELIMITED = 2
        const val FIXED32 = 5
        const val MAX_VARINT_BYTES = 10
        const val MAX_FIELD_NUMBER = (1L shl 29) - 1
    }
}
