package app.renkan.backup

import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.BackupType
import app.renkan.library.storage.SnapshotLimits
import kotlin.uuid.Uuid

internal data class ScheduledRun(val schedule: Uuid, val number: Long)
internal data class CopyHeader(val id: Uuid, val createdAtMillis: Long, val run: ScheduledRun? = null)
internal data class RenkanCopy(val header: CopyHeader, val rows: List<BackupRow>)
internal data class CopyLimits(val totalBytes: Long, val recordBytes: Int, val snapshot: SnapshotLimits) {
    init {
        require(totalBytes >= 0 && recordBytes >= 0)
    }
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

/** Reads and writes the uncompressed stream in docs/backups/format-v1.md. The caller owns the streams. */
internal class RenkanFormat(private val limits: CopyLimits, private val hash: () -> DecisionHash) {
    fun read(input: BackupInput): RenkanCopy {
        val digest = hash()
        val budget = CopyBudget(limits)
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
        val rows = mutableListOf<BackupRow>()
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
                validateRows(rows)
                return RenkanCopy(CopyHeader(id, created, run), rows)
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
            rows.add(BackupRow(kind, values))
        }
    }

    fun write(copy: RenkanCopy, output: (ByteArray) -> Unit) {
        if (copy.rows.size > limits.snapshot.rows) throw CopyTooLarge()
        validateRows(copy.rows)
        val digest = hash()
        val budget = CopyBudget(limits)
        fun send(size: Int, fill: Packet.() -> Unit) {
            budget.reserve(size)
            val packet = Packet(size).apply(fill)
            digest.add(packet.bytes)
            output(packet.bytes)
        }
        val run = copy.header.run
        valid(run == null || run.number > 0)
        send(HEADER_BYTES) {
            put(magic)
            int(VERSION)
            put(copy.header.id.toByteArray())
            long(copy.header.createdAtMillis)
            byte(if (run == null) 0 else 1)
        }
        if (run != null) send(RUN_BYTES) {
            put(run.schedule.toByteArray())
            long(run.number)
        }
        for (row in copy.rows) {
            val size = row.payloadSize(budget)
            budget.row(row.kind, size)
            send(FRAME_BYTES) {
                byte(row.kind.ordinal + 1)
                int(size)
            }
            send(size) {
                row.values.forEachIndexed { i, value ->
                    if (row.kind.columns[i].nullable) byte(if (value == null) 0 else 1)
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
            }
        }
        val preceding = budget.used
        budget.reserve(FRAME_BYTES + END_BYTES)
        val end = Packet(FRAME_BYTES + END_BYTES).apply {
            byte(0)
            int(END_BYTES)
            budget.counts.forEach(::int)
            long(preceding)
            put(digest.finish().hex.hexToByteArray())
        }
        output(end.bytes)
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

private fun BackupRow.payloadSize(budget: CopyBudget): Int {
    var size = 0L
    values.forEachIndexed { index, value ->
        if (kind.columns[index].nullable) size++
        if (value is String) {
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
            budget.text(length)
            size += 4 + length
        } else if (value != null) size += 8
    }
    if (size > Int.MAX_VALUE) throw CopyTooLarge()
    return size.toInt()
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
