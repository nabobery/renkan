package app.renkan.library.index

import app.renkan.library.index.ContainerProblem.CorruptDirectory
import app.renkan.library.index.ContainerProblem.DirectoryTooLarge
import app.renkan.library.index.ContainerProblem.NotAnArchive
import app.renkan.library.index.ContainerProblem.TooManyEntries
import app.renkan.library.index.ContainerProblem.Truncated
import app.renkan.library.index.ContainerProblem.UnsupportedVariant
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel

/**
 * Checks where an archive's central directory lies and how large it is before the ZIP library
 * reads it. The library walks directory records from the start it computes until the record
 * signature stops matching, whatever count the end record declares. So this finds the end record
 * the same way, requires it and its comment to end the file, requires the directory to end exactly
 * where the end records begin, and walks the fixed parts of each record within
 * [ChapterIndexLimits.maxDirectoryBytes].
 *
 * Once the library has read the directory, [checkLocalHeaders] checks every entry, including
 * entries that are never read, so that a reader following local headers would find the same
 * entries as the directory.
 */
internal object ZipPreflight {

    private const val END_RECORD = 0x06054b50
    private const val END_RECORD_SIZE = 22
    private const val MAX_COMMENT = 0xFFFF
    private const val ZIP64_LOCATOR = 0x07064b50
    private const val ZIP64_LOCATOR_SIZE = 20
    private const val ZIP64_END_RECORD = 0x06064b50
    private const val ZIP64_END_RECORD_SIZE = 56
    private const val DIRECTORY_RECORD = 0x02014b50
    private const val DIRECTORY_RECORD_SIZE = 46
    private const val LOCAL_HEADER = 0x04034b50
    private const val LOCAL_HEADER_SIZE = 30
    private const val DESCRIPTOR = 0x08074b50
    private const val MAX_DESCRIPTOR_SIZE = 24
    private const val ZIP64_EXTRA = 0x0001
    private const val ZIP64_SIZE = 0xFFFF_FFFFL

    /** Encryption, data descriptor, strong encryption, UTF-8 names and masked local headers. */
    private const val SHARED_FLAGS = 0x0001 or 0x0008 or 0x0040 or 0x0800 or 0x2000
    private const val DATA_DESCRIPTOR_FLAG = 0x0008

    private class Directory(val entries: Long, val size: Long, val offset: Long, val end: Long)

    /** The [count] records of a central directory that starts at [offset]. */
    class CheckedDirectory(val count: Int, val offset: Long)

    /** An entry as its directory record describes it. [rawName] holds the name's bytes. */
    class EntryRecord(
        val headerOffset: Long,
        val flags: Int,
        val method: Int,
        val crc: Long,
        val storedBytes: Long,
        val expandedBytes: Long,
        val rawName: ByteArray,
    )

    /** Checks the end records and the directory records, all within the limits. */
    fun check(channel: SeekableByteChannel, limits: ChapterIndexLimits): CheckedDirectory {
        val directory = locate(channel)
        if (directory.entries !in 0..limits.maxEntries.toLong()) throw ChapterContainerException(TooManyEntries)
        if (directory.size !in 0..limits.maxDirectoryBytes.toLong()) throw ChapterContainerException(DirectoryTooLarge)
        if (directory.offset < 0 || directory.offset + directory.size > directory.end) throw ChapterContainerException(CorruptDirectory)
        if (directory.offset + directory.size < directory.end) {
            // The library would look for the directory just before its end record, past prepended data.
            val shiftedStart = directory.end - directory.size
            val prepended = directory.size > 0 && channel.readInt(shiftedStart) == DIRECTORY_RECORD
            throw ChapterContainerException(if (prepended) UnsupportedVariant else CorruptDirectory)
        }
        val records = channel.read(directory.offset, directory.size.toInt())
        var position = 0
        var count = 0L
        while (position < records.limit()) {
            if (records.limit() - position < DIRECTORY_RECORD_SIZE || records.getInt(position) != DIRECTORY_RECORD) {
                throw ChapterContainerException(CorruptDirectory)
            }
            position += DIRECTORY_RECORD_SIZE + records.uint16(position + 28) + records.uint16(position + 30) + records.uint16(position + 32)
            count++
        }
        if (position != records.limit() || count != directory.entries) throw ChapterContainerException(CorruptDirectory)
        return CheckedDirectory(count.toInt(), directory.offset)
    }

    /**
     * Requires each entry's local header to agree with its directory record and its stored bytes,
     * followed by a data descriptor when general purpose bit 3 announces one, to end before the
     * next entry's local header or the directory.
     *
     * The header must have the same name bytes, compression method and [SHARED_FLAGS]. Without a
     * descriptor, its checksum and sizes must equal the record's, with ZIP64 sizes taken from its
     * extra field. With one, they may be left empty, and the descriptor must hold the record's
     * checksum and sizes in one of its layouts. A layout is accepted for its contents, never for
     * its signature alone, so a checksum that equals the signature does not confuse them. Reads
     * stay within each entry's header, name and descriptor, and its extra field when checking
     * for ZIP64 sizes.
     */
    fun checkLocalHeaders(channel: SeekableByteChannel, records: List<EntryRecord>, directoryOffset: Long) {
        val sorted = records.sortedBy { it.headerOffset }
        sorted.forEachIndexed { index, record ->
            val nextStart = sorted.getOrNull(index + 1)?.headerOffset ?: directoryOffset
            checkLocalEntry(channel, record, nextStart)
        }
    }

    private fun checkLocalEntry(channel: SeekableByteChannel, record: EntryRecord, nextStart: Long) {
        val nameLength = record.rawName.size
        val fits = record.headerOffset >= 0 && record.headerOffset <= nextStart - LOCAL_HEADER_SIZE - nameLength
        if (!fits || record.storedBytes < 0 || record.expandedBytes < 0) throw corrupt()
        val header = channel.read(record.headerOffset, LOCAL_HEADER_SIZE)
        val flags = header.uint16(6)
        val agrees = header.getInt(0) == LOCAL_HEADER &&
            (flags xor record.flags) and SHARED_FLAGS == 0 &&
            header.uint16(8) == record.method &&
            header.uint16(26) == nameLength
        if (!agrees || !channel.read(record.headerOffset + LOCAL_HEADER_SIZE, nameLength).array().contentEquals(record.rawName)) throw corrupt()
        val extraStart = record.headerOffset + LOCAL_HEADER_SIZE + nameLength
        val extraLength = header.uint16(28)
        val dataStart = extraStart + extraLength
        if (dataStart > nextStart || record.storedBytes > nextStart - dataStart) throw corrupt()
        val dataEnd = dataStart + record.storedBytes
        val crc = header.uint32(14)
        val storedBytes = header.uint32(18)
        val expandedBytes = header.uint32(22)
        val streamed = flags and DATA_DESCRIPTOR_FLAG != 0
        val usesPlaceholder = storedBytes == ZIP64_SIZE || expandedBytes == ZIP64_SIZE
        val zip64 = if (extraLength > 0 && (streamed || usesPlaceholder)) {
            zip64Sizes(channel.read(extraStart, extraLength))
        } else {
            null
        }
        if (usesPlaceholder && zip64 == null) throw corrupt()
        if (streamed) {
            fun matches(value: Long, expected: Long) = value == 0L || value == expected
            val sizesMatch = (storedBytes == ZIP64_SIZE || matches(storedBytes, record.storedBytes)) &&
                (expandedBytes == ZIP64_SIZE || matches(expandedBytes, record.expandedBytes))
            if (!matches(crc, record.crc) || !sizesMatch) throw corrupt()
            if (zip64 != null && (!matches(zip64.first, record.storedBytes) || !matches(zip64.second, record.expandedBytes))) {
                throw corrupt()
            }
            checkDescriptor(channel, record, dataEnd, nextStart, sizeBytes = if (zip64 == null) 4 else 8)
        } else {
            val sizes = zip64 ?: (storedBytes to expandedBytes)
            if (crc != record.crc || sizes != record.storedBytes to record.expandedBytes) throw corrupt()
        }
    }

    private fun checkDescriptor(channel: SeekableByteChannel, record: EntryRecord, dataEnd: Long, nextStart: Long, sizeBytes: Int) {
        val descriptor = channel.read(dataEnd, minOf(MAX_DESCRIPTOR_SIZE.toLong(), nextStart - dataEnd).toInt())
        fun matchesAt(crcAt: Int): Boolean {
            val sizesAt = crcAt + 4
            return sizesAt + 2 * sizeBytes <= descriptor.limit() &&
                descriptor.uint32(crcAt) == record.crc &&
                descriptor.size(sizesAt, sizeBytes) == record.storedBytes &&
                descriptor.size(sizesAt + sizeBytes, sizeBytes) == record.expandedBytes
        }
        val signed = descriptor.limit() >= 4 && descriptor.getInt(0) == DESCRIPTOR
        if (!matchesAt(0) && !(signed && matchesAt(4))) throw corrupt()
    }

    /** A local ZIP64 size field declares eight-byte descriptor sizes, even for an empty entry. */
    private fun zip64Sizes(extra: ByteBuffer): Pair<Long, Long>? {
        var position = 0
        while (position + 4 <= extra.limit()) {
            val length = extra.uint16(position + 2)
            if (position + 4 + length > extra.limit()) throw corrupt()
            if (extra.uint16(position) == ZIP64_EXTRA) {
                if (length < 16) throw corrupt()
                return extra.getLong(position + 12) to extra.getLong(position + 4)
            }
            position += 4 + length
        }
        return null
    }

    private fun corrupt() = ChapterContainerException(CorruptDirectory)

    private fun ByteBuffer.size(index: Int, bytes: Int): Long = if (bytes == 4) uint32(index) else getLong(index)

    private fun locate(channel: SeekableByteChannel): Directory {
        val size = channel.size()
        val tailStart = maxOf(0L, size - (END_RECORD_SIZE + MAX_COMMENT))
        val tail = channel.read(tailStart, (size - tailStart).toInt())
        val endInTail = (tail.limit() - END_RECORD_SIZE downTo 0).firstOrNull { tail.getInt(it) == END_RECORD }
        if (endInTail == null) {
            val startsLikeZip = size >= 4 && channel.readInt(0) == LOCAL_HEADER
            throw ChapterContainerException(if (startsLikeZip) Truncated else NotAnArchive)
        }
        val end = tailStart + endInTail
        val commentEnd = end + END_RECORD_SIZE + tail.uint16(endInTail + 20)
        if (commentEnd > size) throw ChapterContainerException(Truncated)
        if (commentEnd < size) throw ChapterContainerException(UnsupportedVariant)
        if (end > ZIP64_LOCATOR_SIZE && channel.readInt(end - ZIP64_LOCATOR_SIZE) == ZIP64_LOCATOR) {
            return locateZip64(channel, end - ZIP64_LOCATOR_SIZE)
        }
        val disk = tail.uint16(endInTail + 4)
        val directoryDisk = tail.uint16(endInTail + 6)
        val entriesOnDisk = tail.uint16(endInTail + 8)
        val entries = tail.uint16(endInTail + 10)
        if (disk != 0 || directoryDisk != 0 || entriesOnDisk != entries) throw ChapterContainerException(UnsupportedVariant)
        return Directory(entries.toLong(), tail.uint32(endInTail + 12), tail.uint32(endInTail + 16), end)
    }

    private fun locateZip64(channel: SeekableByteChannel, locatorStart: Long): Directory {
        val locator = channel.read(locatorStart, ZIP64_LOCATOR_SIZE)
        if (locator.getInt(4) != 0 || locator.getInt(16) !in 0..1) throw ChapterContainerException(UnsupportedVariant)
        val recordStart = locator.getLong(8)
        if (recordStart < 0 || recordStart > locatorStart - ZIP64_END_RECORD_SIZE) throw ChapterContainerException(CorruptDirectory)
        val record = channel.read(recordStart, ZIP64_END_RECORD_SIZE)
        // The record's own size excludes its signature and size fields, and the locator follows it.
        val recordEnd = recordStart + 12 + record.getLong(4)
        if (record.getInt(0) != ZIP64_END_RECORD || record.getLong(4) < ZIP64_END_RECORD_SIZE - 12 || recordEnd != locatorStart) {
            throw ChapterContainerException(CorruptDirectory)
        }
        if (record.getInt(16) != 0 || record.getInt(20) != 0 || record.getLong(24) != record.getLong(32)) {
            throw ChapterContainerException(UnsupportedVariant)
        }
        return Directory(record.getLong(32), record.getLong(40), record.getLong(48), recordStart)
    }

    private fun SeekableByteChannel.readInt(position: Long): Int = read(position, 4).getInt(0)

    /** Reads [length] bytes at [position] into a buffer for absolute little-endian reads. */
    private fun SeekableByteChannel.read(position: Long, length: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        position(position)
        while (buffer.hasRemaining()) {
            if (read(buffer) < 0) throw ChapterContainerException(Truncated)
        }
        return buffer
    }

    private fun ByteBuffer.uint16(index: Int): Int = getShort(index).toInt() and 0xFFFF

    private fun ByteBuffer.uint32(index: Int): Long = getInt(index).toLong() and 0xFFFF_FFFFL
}
