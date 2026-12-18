package app.renkan.backup

import app.renkan.backup.BackupProblem.TooManyRecords

/** A whole file in fixed pieces, so that it grows without copying and needs no single large array. */
internal class SegmentedBytes private constructor(private val segments: List<ByteArray>, val size: Int) {

    fun byte(position: Int): Int = segments[position ushr SHIFT][position and (SEGMENT_BYTES - 1)].toInt() and 0xFF

    fun copy(position: Int, into: ByteArray) {
        var copied = 0
        while (copied < into.size) {
            val segment = segments[(position + copied) ushr SHIFT]
            val start = (position + copied) and (SEGMENT_BYTES - 1)
            val part = minOf(into.size - copied, SEGMENT_BYTES - start)
            segment.copyInto(into, copied, start, start + part)
            copied += part
        }
    }

    companion object {
        private const val SHIFT = 20
        private const val SEGMENT_BYTES = 1 shl SHIFT

        fun read(input: DocumentInput): SegmentedBytes {
            val segments = ArrayList<ByteArray>()
            var size = 0
            while (input.hasByte()) {
                val start = size and (SEGMENT_BYTES - 1)
                if (start == 0) segments.add(ByteArray(SEGMENT_BYTES))
                val part = minOf(input.end - input.position, SEGMENT_BYTES - start)
                input.buffer.copyInto(segments.last(), start, input.position, input.position + part)
                input.position += part
                size += part
            }
            return SegmentedBytes(segments, size)
        }
    }
}

/**
 * Walks a `bplist00` document from its root. First it looks at each object once, whether or not the root
 * leads to it, and checks that the object and its references are in bounds and that all objects together
 * are no larger than the space they have. Overlapping ones could otherwise stand for far more data.
 * After that only what the caller reads is entered, so an object that holds itself ends, and the text and
 * keys of a skipped value are not checked.
 *
 * Many objects may refer to one, and each use counts as a record.
 */
internal class PlistCursor(private val bytes: SegmentedBytes, private val budget: RecordBudget, private val maxDepth: Int, private val maxTextBytes: Int) : DocumentCursor {

    override val container get() = AidokuContainer.BinaryPlist

    /** [keys] and [values] are where its references start. */
    private class Frame(val keys: Int, val values: Int, val count: Int) {
        var index = 0
    }

    private val table: Int
    private val offsetBytes: Int
    private val referenceBytes: Int
    private val texts: Array<String?>

    /** Whether the keys of an object have been checked. */
    private val isChecked: BooleanArray
    private val frames = ArrayList<Frame>()
    private var next: Int

    init {
        val trailer = bytes.size - TRAILER_BYTES
        if (trailer <= HEADER_BYTES) damaged()
        offsetBytes = bytes.byte(trailer + 6)
        referenceBytes = bytes.byte(trailer + 7)
        if (offsetBytes !in 1..8 || referenceBytes !in 1..8) damaged()
        val count = number(trailer + 8, 8)
        val root = number(trailer + 16, 8)
        val start = number(trailer + 24, 8)
        if (start !in HEADER_BYTES + 1L..trailer || count !in 1..trailer.toLong() || count * offsetBytes != trailer - start) damaged()
        if (root !in 0 until count) damaged()
        if (count > MAX_OBJECTS) reject(TooManyRecords(MAX_OBJECTS))
        table = start.toInt()
        texts = arrayOfNulls(count.toInt())
        isChecked = BooleanArray(count.toInt())
        next = root.toInt()
        checkObjects()
    }

    private fun checkObjects() {
        var free = (table - HEADER_BYTES).toLong()
        for (item in texts.indices) {
            if (item % CHECK_INTERVAL == 0) budget.ensureActive()
            val end = when (typeOf(item)) {
                ValueType.Null, ValueType.Boolean -> offset(item) + 1
                ValueType.Integer, ValueType.Real, ValueType.Date -> end(offset(item) + 1, 1 shl (marker(item) and 15))
                ValueType.Text -> contents(item, if (isAscii(item)) 1 else 2) { start, count -> start + if (isAscii(item)) count else 2 * count }
                ValueType.Array -> contents(item, referenceBytes, ::checkReferences)
                ValueType.Object -> contents(item, 2 * referenceBytes) { start, count -> checkReferences(start, 2 * count) }
                ValueType.Other -> when (marker(item) ushr 4) {
                    4 -> contents(item, 1) { start, count -> start + count }
                    8 -> end(offset(item) + 1, (marker(item) and 15) + 1)
                    else -> contents(item, referenceBytes, ::checkReferences)
                }
            }
            free -= end - offset(item)
            if (free < 0) damaged()
        }
    }

    private fun end(start: Int, width: Int): Int = if (width > table - start) damaged() else start + width

    /** Returns where the references end. */
    private fun checkReferences(start: Int, count: Int): Int {
        for (index in 0 until count) {
            if (index % CHECK_INTERVAL == 0) budget.ensureActive()
            reference(start, index)
        }
        return start + count * referenceBytes
    }

    private fun damaged(): Nothing = malformed(DocumentFault.Structure)

    /** An unsigned big-endian number. One above the range of Long comes out negative. */
    private fun number(position: Int, width: Int): Long {
        var value = 0L
        for (index in 0 until width) value = value shl 8 or bytes.byte(position + index).toLong()
        return value
    }

    private fun offset(item: Int): Int {
        val offset = number(table + item * offsetBytes, offsetBytes)
        if (offset !in HEADER_BYTES.toLong() until table) damaged()
        return offset.toInt()
    }

    private fun reference(position: Int, index: Int): Int {
        val item = number(position + index * referenceBytes, referenceBytes)
        if (item !in texts.indices) damaged()
        return item.toInt()
    }

    private fun marker(item: Int) = bytes.byte(offset(item))

    private fun typeOf(item: Int): ValueType {
        val marker = marker(item)
        return when (marker ushr 4) {
            0 -> when (marker) {
                0 -> ValueType.Null
                8, 9 -> ValueType.Boolean
                else -> damaged()
            }
            1 -> if (marker and 15 <= 4) ValueType.Integer else damaged()
            2 -> if (marker and 15 in 2..3) ValueType.Real else damaged()
            3 -> if (marker and 15 == 3) ValueType.Date else damaged()
            5, 6 -> ValueType.Text
            0xA -> ValueType.Array
            0xD -> ValueType.Object
            4, 8, 0xC -> ValueType.Other
            else -> damaged()
        }
    }

    /** Where an object's contents start and how many units of [unitBytes] bytes they have, all before the table. */
    private inline fun <T> contents(item: Int, unitBytes: Int, use: (start: Int, count: Int) -> T): T {
        val at = offset(item)
        var start = at + 1
        var count = (bytes.byte(at) and 15).toLong()
        if (count == 15L) {
            if (start == table) damaged()
            val marker = bytes.byte(start)
            val width = 1 shl (marker and 15)
            if (marker ushr 4 != 1 || width > 8 || width > table - start - 1) damaged()
            count = number(start + 1, width)
            start += 1 + width
        }
        if (count !in 0..(table - start).toLong() / unitBytes) damaged()
        return use(start, count.toInt())
    }

    private fun scalar(width: Int): Long {
        val start = offset(next) + 1
        if (width > table - start) damaged()
        return number(start, width)
    }

    override fun type(): ValueType = typeOf(next)

    private fun enter(keys: Int, values: Int, count: Int) {
        if (frames.size == maxDepth) malformed(DocumentFault.TooDeep)
        frames.add(Frame(keys, values, count))
    }

    override fun beginObject() = contents(next, 2 * referenceBytes) { start, count ->
        budget.add(maxOf(0, count - RecordBudget.FREE_KEYS))
        if (!isChecked[next]) {
            checkKeys(start, count)
            isChecked[next] = true
        }
        enter(start, start + count * referenceBytes, count)
    }

    private fun checkKeys(start: Int, count: Int) {
        val keys = List(count) { keyAt(start, it) }
        keys.forEach(budget::addUse)
        if (hasRepeated(keys)) malformed(DocumentFault.RepeatedKey)
    }

    private fun keyAt(start: Int, index: Int): String {
        val item = reference(start, index)
        if (typeOf(item) != ValueType.Text) malformed(DocumentFault.BadKey)
        val key = textOf(item, isKey = true)
        if (utf8Size(key) > minOf(maxTextBytes, MAX_KEY_BYTES)) throw TextLimitExceeded(isKey = true)
        return key
    }

    /** [checkKeys] already read and measured the keys. */
    override fun nextKey(): String? {
        val frame = frames.last()
        return if (advance(frame)) checkNotNull(texts[reference(frame.keys, frame.index - 1)]) else null
    }

    override fun beginArray() = contents(next, referenceBytes) { start, count -> enter(start, start, count) }

    override fun hasNext(): Boolean = advance(frames.last())

    private fun advance(frame: Frame): Boolean {
        if (frame.index == frame.count) {
            frames.removeAt(frames.lastIndex)
            return false
        }
        next = reference(frame.values, frame.index++)
        return true
    }

    override fun text(): String = textOf(next, isKey = false)

    private fun textOf(item: Int, isKey: Boolean): String = texts[item] ?: contents(item, if (isAscii(item)) 1 else 2) { start, count ->
        // Each unit takes at least one byte as UTF-8, so this holds before anything is allocated.
        if (count > if (isKey) minOf(maxTextBytes, MAX_KEY_BYTES) else maxTextBytes) throw TextLimitExceeded(isKey)
        val text = decode(start, count, isAscii(item))
        if (utf8Size(text) > maxTextBytes) throw TextLimitExceeded(isKey)
        texts[item] = text
        text
    }

    private fun isAscii(item: Int) = marker(item) ushr 4 == 5

    private fun decode(start: Int, count: Int, isAscii: Boolean): String {
        val encoded = ByteArray(if (isAscii) count else 2 * count)
        bytes.copy(start, encoded)
        if (isAscii) {
            if (encoded.any { it < 0 }) malformed(DocumentFault.BadText)
            return encoded.decodeToString()
        }
        val characters = CharArray(count) { index -> ((encoded[2 * index].toInt() and 0xFF shl 8) or (encoded[2 * index + 1].toInt() and 0xFF)).toChar() }
        var index = 0
        while (index < count) {
            if (characters[index].isSurrogate()) {
                if (!characters[index].isHighSurrogate() || index + 1 == count || !characters[index + 1].isLowSurrogate()) malformed(DocumentFault.BadText)
                index++
            }
            index++
        }
        return characters.concatToString()
    }

    private fun utf8Size(text: String): Int {
        var size = 0
        for (character in text) size += if (character.code < 0x80) 1 else if (character.code < 0x800 || character.isSurrogate()) 2 else 3
        return size
    }

    override fun integerOrNull(): Long? {
        val width = 1 shl (marker(next) and 15)
        if (width < 16) return scalar(width)
        // Apple writes 16 bytes for an unsigned 64-bit value above the range of Long.
        val high = scalar(8)
        val low = number(offset(next) + 9, 8)
        return low.takeIf { high == low shr 63 }
    }

    override fun double(): Double = when (type()) {
        ValueType.Integer -> integer().toDouble()
        ValueType.Real -> if (marker(next) and 15 == 2) Float.fromBits(scalar(4).toInt()).toDouble() else Double.fromBits(scalar(8))
        else -> Double.fromBits(scalar(8))
    }

    override fun float(): Float = double().toFloat().also { if (!it.isFinite()) malformed(DocumentFault.BadNumber) }

    override fun boolean(): Boolean = marker(next) == 9

    override fun skip() = Unit

    override fun skipCounting(): Int = if (type() == ValueType.Array) contents(next, referenceBytes) { _, count -> count } else 1

    override fun finish() = Unit

    private companion object {
        const val HEADER_BYTES = 8
        const val TRAILER_BYTES = 32

        /** Half a million records of some ten distinct values each, with room. */
        const val MAX_OBJECTS = 8_000_000

        /** Objects or references between two checks for cancellation. */
        const val CHECK_INTERVAL = 4096
    }
}
