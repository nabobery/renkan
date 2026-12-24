package app.renkan.backup

import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.BackupType
import app.renkan.library.storage.SnapshotLimits
import kotlin.uuid.Uuid

internal data class ScheduledRun(val schedule: Uuid, val number: Long)
internal data class CopyHeader(val id: Uuid, val createdAtMillis: Long, val run: ScheduledRun? = null)
internal data class RenkanCopy(val header: CopyHeader, val rows: List<BackupRow>)
/**
 * [encryptedBytes], when set, limits the plain bytes of an encrypted copy below [totalBytes], because an encrypted copy
 * is held in memory while its tag is checked.
 */
internal data class CopyLimits(val totalBytes: Long, val recordBytes: Int, val snapshot: SnapshotLimits, val encryptedBytes: Long? = null) {
    init {
        require(totalBytes >= 0 && recordBytes >= 0 && (encryptedBytes == null || encryptedBytes >= 0))
    }

    /** The most plain bytes an encrypted copy may hold. */
    val encryptedTotal get() = minOf(totalBytes, encryptedBytes ?: totalBytes)
}

internal class InvalidCopy : Exception()
internal class UnsupportedCopyVersion : Exception()
internal class CopyTooLarge : Exception()

private val magic = "RENKAN\r\n".encodeToByteArray()
private const val VERSION = 1
private const val HEADER_BYTES = 37
private const val RUN_BYTES = 24
private const val FRAME_BYTES = 5
private const val END_BYTES = 29 * 4 + 8 + 32

/** The bytes before a copy's first record: its header, and the run when the copy is scheduled. */
internal fun copyHeaderBytes(scheduled: Boolean) = HEADER_BYTES + if (scheduled) RUN_BYTES else 0

/** The length of a copy of [records], from its header through its end, with a run in the header when [scheduled]. */
internal fun copyBytes(records: CopyRecords, scheduled: Boolean = true) = copyHeaderBytes(scheduled) + records.bytes + FRAME_BYTES + END_BYTES

/** The records of a snapshot, encoded and checked, in the order a copy holds them between its header and its end. */
internal interface CopyRecords {
    /** Rows of each kind, in the order of [BackupTable]. */
    val counts: IntArray

    /** The length of all the frames together. */
    val bytes: Long

    /** Sends every frame to [output], in order. */
    fun send(output: (ByteArray, Int, Int) -> Unit)
}

/**
 * Encodes rows as the records of a copy whose header takes [headerBytes], one at a time, and sends each frame to
 * [output] as soon as it is checked. Each row is checked against the rows before it and against every limit,
 * including room for the header and the end, so [finish] succeeds only when the whole copy fits.
 */
internal class RecordEncoder(
    limits: CopyLimits,
    private val headerBytes: Int,
    active: () -> Unit = {},
    private val output: (ByteArray) -> Unit,
) {
    private val budget = CopyBudget(limits).apply { reserve(headerBytes) }
    private val checker = RowChecker(active)

    fun add(row: BackupRow) {
        checker.add(row)
        val size = row.payloadSize(budget)
        budget.row(row.kind, size)
        budget.reserve(FRAME_BYTES)
        budget.reserve(size)
        output(frameOf(row.kind, size))
        output(row.payload(size))
    }

    /** Checks what only all the rows together can show, and that the end still fits. */
    fun finish(): Pair<IntArray, Long> {
        checker.finish()
        val bytes = budget.used - headerBytes
        budget.reserve(FRAME_BYTES + END_BYTES)
        return budget.counts.copyOf() to bytes
    }
}

private class EncodedRecords(private val frames: List<ByteArray>, override val counts: IntArray, override val bytes: Long) : CopyRecords {
    override fun send(output: (ByteArray, Int, Int) -> Unit) = frames.forEach { output(it, 0, it.size) }
}

/** Reads and writes the uncompressed stream in docs/backups/format-v1.md. The caller owns the streams. */
internal class RenkanFormat(private val limits: CopyLimits, private val hash: () -> DecisionHash) {
    fun read(input: BackupInput): RenkanCopy {
        val rows = mutableListOf<BackupRow>()
        val header = read(input, visit = rows::add)
        return RenkanCopy(header, rows)
    }

    /**
     * Reads a copy and gives each row to [visit] once it has been checked against the rows before it. Only the end of
     * the copy proves that it is whole, so whatever [visit] did must be undone when this throws.
     */
    fun read(input: BackupInput, active: () -> Unit = {}, visit: (BackupRow) -> Unit): CopyHeader {
        val digest = hash()
        val budget = CopyBudget(limits)
        val checker = RowChecker(active)
        fun take(size: Int): ByteArray {
            budget.reserve(size)
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val n = input.read(bytes, offset, size - offset)
                valid(n in 1..size - offset)
                offset += n
            }
            return bytes
        }

        val start = Cursor(take(12).also(digest::add))
        valid(start.bytes(8).contentEquals(magic))
        if (start.int() != VERSION) throw UnsupportedCopyVersion()
        val header = Cursor(take(HEADER_BYTES - 12).also(digest::add))
        val id = header.uuid()
        val created = header.long()
        val run = if (header.present()) {
            val extra = Cursor(take(RUN_BYTES).also(digest::add))
            ScheduledRun(extra.uuid(), extra.long()).also { valid(it.number > 0) }
        } else null
        while (true) {
            val preceding = budget.used
            val frame = take(FRAME_BYTES)
            val prefix = Cursor(frame)
            val tag = prefix.byte()
            val size = prefix.int()
            if (tag == 0) {
                valid(size == END_BYTES)
                val end = Cursor(take(END_BYTES))
                budget.counts.forEach { valid(end.int() == it) }
                valid(end.long() == preceding && end.bytes(32).toHexString() == digest.finish().hex)
                valid(input.read(ByteArray(1), 0, 1) == -1)
                checker.finish()
                return CopyHeader(id, created, run)
            }
            val kind = BackupTable.entries.getOrNull(tag - 1) ?: throw InvalidCopy()
            budget.row(kind, size)
            digest.add(frame)
            val fields = Cursor(take(size).also(digest::add))
            val values = kind.columns.map { field ->
                if (field.nullable && !fields.present()) null else when (field.type) {
                    BackupType.Integer -> fields.long()
                    BackupType.Real -> Double.fromBits(fields.long())
                    BackupType.Text -> fields.text(budget)
                }
            }
            valid(fields.done)
            val row = BackupRow(kind, values)
            checker.add(row)
            visit(row)
        }
    }

    /** Encodes the whole copy before writing any of it. */
    fun write(copy: RenkanCopy, output: (ByteArray) -> Unit) = write(copy.header, encode(copy)) { bytes, offset, length ->
        output(if (offset == 0 && length == bytes.size) bytes else bytes.copyOfRange(offset, offset + length))
    }

    /** Checks every row before encoding any. The records stay in memory. */
    fun encode(copy: RenkanCopy): CopyRecords {
        if (copy.rows.size > limits.snapshot.rows) throw CopyTooLarge()
        validateRows(copy.rows)
        val frames = mutableListOf<ByteArray>()
        val encoder = RecordEncoder(limits, copyHeaderBytes(copy.header.run != null), output = frames::add)
        copy.rows.forEach(encoder::add)
        val (counts, bytes) = encoder.finish()
        return EncodedRecords(frames, counts, bytes)
    }

    /** Writes [records] between [header] and the end. Nothing is written when the whole copy would not fit. */
    fun write(header: CopyHeader, records: CopyRecords, output: (ByteArray, Int, Int) -> Unit) {
        val run = header.run
        valid(run == null || run.number > 0)
        valid(records.counts.size == BackupTable.entries.size && records.counts.all { it >= 0 } && records.bytes >= 0)
        if (records.counts.sumOf { it.toLong() } > limits.snapshot.rows) throw CopyTooLarge()
        val headerBytes = copyHeaderBytes(run != null)
        if (records.bytes > limits.totalBytes - headerBytes - FRAME_BYTES - END_BYTES) throw CopyTooLarge()
        val digest = hash()
        var used = 0L
        fun send(bytes: ByteArray, offset: Int, length: Int) {
            digest.add(bytes, offset, length)
            output(bytes, offset, length)
            used += length
        }
        val start = Packet(headerBytes).apply {
            put(magic)
            int(VERSION)
            put(header.id.toByteArray())
            long(header.createdAtMillis)
            byte(if (run == null) 0 else 1)
            if (run != null) {
                put(run.schedule.toByteArray())
                long(run.number)
            }
        }
        send(start.bytes, 0, headerBytes)
        records.send(::send)
        valid(used == headerBytes + records.bytes)
        val end = Packet(FRAME_BYTES + END_BYTES).apply {
            byte(0)
            int(END_BYTES)
            records.counts.forEach(::int)
            long(used)
            put(digest.finish().hex.hexToByteArray())
        }
        output(end.bytes, 0, end.bytes.size)
    }
}

private class CopyBudget(private val limits: CopyLimits) {
    val counts = IntArray(BackupTable.entries.size)
    var used = 0L
        private set
    private var textLeft = limits.snapshot.textBytes
    private var rowsLeft = limits.snapshot.rows
    private var last = 0

    fun reserve(size: Int) {
        if (size > limits.totalBytes - used) throw CopyTooLarge()
        used += size
    }

    fun row(kind: BackupTable, size: Int) {
        valid(size >= 0 && kind.ordinal >= last)
        if (size > limits.recordBytes || rowsLeft == 0) throw CopyTooLarge()
        rowsLeft--
        last = kind.ordinal
        counts[last]++
    }

    fun text(length: Long) {
        if (length > textLeft) throw CopyTooLarge()
        textLeft -= length
    }
}

internal fun copyTextBytes(value: String): Long {
    var length = 0L
    var i = 0
    while (i < value.length) {
        val ch = value[i++]
        length += when {
            ch.code < 128 -> 1
            ch.code < 2048 -> 2
            ch.isHighSurrogate() -> {
                valid(i < value.length && value[i++].isLowSurrogate())
                4
            }
            ch.isLowSurrogate() -> throw InvalidCopy()
            else -> 3
        }
    }
    return length
}

private fun BackupRow.payloadSize(budget: CopyBudget?): Int {
    var size = 0L
    values.forEachIndexed { index, value ->
        if (kind.columns[index].nullable) size++
        if (value is String) {
            val length = copyTextBytes(value)
            budget?.text(length)
            size += 4 + length
        } else if (value != null) size += 8
    }
    if (size > Int.MAX_VALUE) throw CopyTooLarge()
    return size.toInt()
}

private fun frameOf(kind: BackupTable, size: Int) = Packet(FRAME_BYTES).apply {
    byte(kind.ordinal + 1)
    int(size)
}.bytes

private fun BackupRow.payload(size: Int) = Packet(size).apply {
    values.forEachIndexed { i, value ->
        if (kind.columns[i].nullable) byte(if (value == null) 0 else 1)
        when (value) {
            is String -> {
                val encoded = value.encodeToByteArray()
                int(encoded.size)
                put(encoded)
            }
            is Long -> long(value)
            is Double -> long(value.toBits())
        }
    }
}.bytes

/** A digest of rows as a copy encodes them, so that two sequences of rows match when their digests do. */
internal class RowDigest(private val hash: DecisionHash) {
    fun add(row: BackupRow) {
        val size = row.payloadSize(null)
        hash.add(frameOf(row.kind, size))
        hash.add(row.payload(size))
    }

    fun finish() = hash.finish()
}

private class Packet(size: Int) {
    val bytes = ByteArray(size)
    private var position = 0

    fun byte(value: Int) {
        bytes[position++] = value.toByte()
    }

    fun int(value: Int) {
        for (shift in 24 downTo 0 step 8) byte(value ushr shift)
    }

    fun long(value: Long) {
        int((value ushr 32).toInt())
        int(value.toInt())
    }

    fun put(value: ByteArray) {
        value.copyInto(bytes, position)
        position += value.size
    }
}

private class Cursor(private val data: ByteArray) {
    private var position = 0
    val done get() = position == data.size

    fun byte(): Int {
        valid(!done)
        return data[position++].toInt() and 255
    }

    fun present(): Boolean = when (byte()) {
        0 -> false
        1 -> true
        else -> throw InvalidCopy()
    }

    fun int(): Int = (byte() shl 24) or (byte() shl 16) or (byte() shl 8) or byte()
    fun long(): Long = (int().toLong() shl 32) or (int().toLong() and 0xffffffffL)
    fun uuid() = Uuid.fromByteArray(bytes(16))

    fun bytes(size: Int): ByteArray {
        valid(size in 0..data.size - position)
        return data.copyOfRange(position, position + size).also { position += size }
    }

    fun text(budget: CopyBudget): String {
        val length = int()
        valid(length in 0..data.size - position)
        budget.text(length.toLong())
        val start = position
        position += length
        return try {
            data.decodeToString(start, position, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw InvalidCopy()
        }
    }
}

internal fun valid(condition: Boolean) {
    if (!condition) throw InvalidCopy()
}
