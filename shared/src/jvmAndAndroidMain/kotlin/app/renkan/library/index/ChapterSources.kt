package app.renkan.library.index

import app.renkan.library.index.ContainerProblem.CorruptDirectory
import app.renkan.library.index.ContainerProblem.Encrypted
import app.renkan.library.index.ContainerProblem.TooManyEntries
import app.renkan.library.index.ContainerProblem.UnsafeEntryName
import app.renkan.library.index.ContainerProblem.UnsafeLink
import app.renkan.library.index.ContainerProblem.UnsupportedCompression
import app.renkan.library.index.ContainerProblem.UnsupportedNameEncoding
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile

/** An entry of a chapter in source order. [crc] is the checksum the archive recorded, if any. */
internal class SourceEntry(val name: String, val ordinal: Int, val role: EntryRole, val declaredBytes: Long, val crc: Long?)

internal interface ChapterSource : Closeable {
    val entries: List<SourceEntry>

    /** Streams an entry's expanded bytes. Failures to read the file itself are [SourceReadException]s. */
    fun open(entry: SourceEntry): InputStream
}

/** The chapter's file or folder could not be read, as opposed to holding bad content. */
internal class SourceReadException(cause: IOException) : IOException(cause)

/** The device failure behind this exception, when a [SourceReadException] caused it. */
internal fun Throwable.sourceFailure(): IOException? =
    generateSequence(this) { it.cause }.filterIsInstance<SourceReadException>().firstOrNull()?.cause as IOException?

/**
 * Lets blocking reads end when [job] is cancelled. [checkpoint] stops before each read, and
 * [cancel] closes every channel opened through [guard], so a read blocked on a slow device ends.
 */
internal class CancellableReads(private val job: Job) {

    private val open = HashSet<SeekableByteChannel>()
    private var cancelled = false

    fun checkpoint() = job.ensureActive()

    /** Registers [channel] for closing on cancellation and marks its own failures as [SourceReadException]s. */
    fun guard(channel: SeekableByteChannel): SeekableByteChannel {
        val registered = synchronized(open) { !cancelled && open.add(channel) }
        if (!registered) {
            channel.close()
            checkpoint()
        }
        return GuardedChannel(channel, this)
    }

    /** Closes the open channels and any channel guarded later. Safe from any thread. */
    fun cancel() {
        val channels = synchronized(open) {
            cancelled = true
            open.toList().also { open.clear() }
        }
        for (channel in channels) {
            try {
                channel.close()
            } catch (_: IOException) {
                // The read blocked on it ends either way, and its owner closes it again.
            }
        }
    }

    fun released(channel: SeekableByteChannel) {
        synchronized(open) { open.remove(channel) }
    }
}

private class GuardedChannel(private val channel: SeekableByteChannel, private val reads: CancellableReads) : SeekableByteChannel {

    override fun read(destination: ByteBuffer): Int {
        reads.checkpoint()
        return guard { channel.read(destination) }
    }

    override fun position(): Long = guard { channel.position() }

    override fun position(newPosition: Long): SeekableByteChannel = apply { guard { channel.position(newPosition) } }

    override fun size(): Long = guard { channel.size() }

    override fun write(source: ByteBuffer): Int = throw NonWritableChannelException()

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    override fun isOpen(): Boolean = channel.isOpen

    override fun close() {
        reads.released(channel)
        channel.close()
    }

    private inline fun <T> guard(block: () -> T): T =
        try {
            block()
        } catch (failure: IOException) {
            throw SourceReadException(failure)
        }
}

/** A ZIP or CBZ archive. Entries are opened through the entry objects of the directory, never by name. */
internal class ZipChapterSource private constructor(
    private val zip: ZipFile,
    private val zipEntries: List<ZipArchiveEntry>,
    override val entries: List<SourceEntry>,
) : ChapterSource {

    override fun open(entry: SourceEntry): InputStream = zip.getInputStream(zipEntries[entry.ordinal])

    override fun close() = zip.close()

    companion object {
        /** Checks the directory's bounds, opens it with the ZIP library, then checks every entry and its local header. */
        fun open(channel: SeekableByteChannel, limits: ChapterIndexLimits): ZipChapterSource {
            val directory = ZipPreflight.check(channel, limits)
            val zip = try {
                ZipFile.builder().setSeekableByteChannel(channel).setIgnoreLocalFileHeader(true).get()
            } catch (failure: IOException) {
                throw failure.sourceFailure() ?: ChapterContainerException(CorruptDirectory, cause = failure)
            } catch (failure: RuntimeException) {
                if (failure is CancellationException) throw failure
                throw ChapterContainerException(CorruptDirectory, cause = failure)
            }
            try {
                val zipEntries = zip.entries.toList()
                if (zipEntries.size != directory.count) throw ChapterContainerException(CorruptDirectory)
                val entries = zipEntries.mapIndexed { ordinal, entry -> entry.checked(ordinal) }
                val records = zipEntries.map {
                    ZipPreflight.EntryRecord(it.localHeaderOffset, it.rawFlag, it.method, it.crc, it.compressedSize, it.size, it.rawName)
                }
                ZipPreflight.checkLocalHeaders(channel, records, directory.offset)
                return ZipChapterSource(zip, zipEntries, entries)
            } catch (failure: Throwable) {
                zip.close()
                throw failure
            }
        }

        /**
         * The name exactly as the directory spells it, decoded as UTF-8 whether or not the entry
         * says so. The library's own name may replace malformed bytes or, for names written on
         * Windows, turn `\` into `/`.
         */
        private fun ZipArchiveEntry.originalName(): String =
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(rawName))
                    .toString()
            } catch (_: CharacterCodingException) {
                throw ChapterContainerException(UnsupportedNameEncoding, name)
            }

        private fun ZipArchiveEntry.checked(ordinal: Int): SourceEntry {
            val entryName = originalName()
            val problem = when {
                !EntryNames.isSafe(entryName) -> UnsafeEntryName
                isUnixSymlink -> UnsafeLink
                generalPurposeBit.usesEncryption() || generalPurposeBit.usesStrongEncryption() -> Encrypted
                method != ZipEntry.STORED && method != ZipEntry.DEFLATED -> UnsupportedCompression
                size < 0 -> CorruptDirectory
                else -> null
            }
            if (problem != null) throw ChapterContainerException(problem, entryName)
            return SourceEntry(entryName, ordinal, if (isDirectory) EntryRole.Ignored else EntryNames.role(entryName), size, crc)
        }
    }
}

/**
 * The files directly inside a folder. Source order is the listing sorted by exact name, so it does
 * not depend on the order the file system lists them in. Pages are opened without following links.
 */
internal class FolderChapterSource private constructor(
    private val folder: Path,
    override val entries: List<SourceEntry>,
    private val reads: CancellableReads,
) : ChapterSource {

    override fun open(entry: SourceEntry): InputStream {
        val channel = try {
            Files.newByteChannel(folder.resolve(entry.name), READ, NOFOLLOW_LINKS)
        } catch (failure: IOException) {
            throw SourceReadException(failure)
        }
        return Channels.newInputStream(reads.guard(channel))
    }

    override fun close() = Unit

    companion object {
        fun list(folder: Path, limits: ChapterIndexLimits, reads: CancellableReads): FolderChapterSource {
            val names = ArrayList<String>()
            Files.newDirectoryStream(folder).use { children ->
                for (child in children) {
                    reads.checkpoint()
                    if (names.size == limits.maxEntries) throw ChapterContainerException(TooManyEntries)
                    names += child.fileName.toString()
                }
            }
            names.sort()
            val entries = names.mapIndexed { ordinal, name ->
                reads.checkpoint()
                entry(name, ordinal, Files.readAttributes(folder.resolve(name), BasicFileAttributes::class.java, NOFOLLOW_LINKS))
            }
            return FolderChapterSource(folder, entries, reads)
        }

        /** The page file [name] alone, or null when the folder no longer has it. */
        fun page(folder: Path, name: String, reads: CancellableReads): FolderChapterSource? {
            val attributes = try {
                Files.readAttributes(folder.resolve(name), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
            val entry = entry(name, 0, attributes).takeIf { it.role == EntryRole.Page } ?: return null
            return FolderChapterSource(folder, listOf(entry), reads)
        }

        /** Pages and metadata must be [EntryNames.isFileName] names, so they can be opened again by name. */
        private fun entry(name: String, ordinal: Int, attributes: BasicFileAttributes): SourceEntry {
            val role = if (attributes.isDirectory || attributes.isOther) EntryRole.Ignored else EntryNames.role(name)
            if (role != EntryRole.Ignored && !EntryNames.isFileName(name)) throw ChapterContainerException(UnsafeEntryName, name)
            if (attributes.isSymbolicLink && role != EntryRole.Ignored) throw ChapterContainerException(UnsafeLink, name)
            return SourceEntry(name, ordinal, role, attributes.size(), crc = null)
        }
    }
}
