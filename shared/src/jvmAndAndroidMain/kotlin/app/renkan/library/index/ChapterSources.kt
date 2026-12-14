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
import java.nio.file.DirectoryStream
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile

/**
 * An entry of a chapter in source order. [declaredBytes] is its recorded size, or null when the
 * source reports none. [crc] is the checksum the archive recorded, if any.
 */
internal class SourceEntry(val name: String, val ordinal: Int, val role: EntryRole, val declaredBytes: Long?, val crc: Long?)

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

/** Lets blocking calls end early when the work they belong to is cancelled. */
interface BlockingCalls {
    /** Throws [CancellationException] once the work is cancelled. */
    fun checkpoint()

    /**
     * Runs the blocking [call]. When the work is cancelled while [call] runs, [cancel] is invoked from
     * another thread so that [call] can return early. A result that [call] returns after the work was
     * cancelled is closed when it is [Closeable], and the cancellation is thrown instead.
     */
    fun <T> run(cancel: () -> Unit, call: () -> T): T
}

/**
 * Runs [block] on [Dispatchers.IO] with [BlockingCalls] that end when the caller is cancelled. A
 * failure that ends [block] after cancellation is reported as the cancellation.
 */
suspend fun <T> withBlockingCalls(block: (BlockingCalls) -> T): T = withCancellableReads(block)

/**
 * Runs [block] on [Dispatchers.IO] beside a child that waits for cancellation and then closes
 * what [block] reads. The child resumes on its own view of [Dispatchers.IO], which is not limited
 * by the threads that blocked reads occupy, so it runs even when every IO thread is blocked. A
 * failure that ends [block] after cancellation, such as a read of a channel closed that way, is
 * reported as the cancellation.
 */
internal suspend fun <T> withCancellableReads(block: (CancellableReads) -> T): T = withContext(Dispatchers.IO) {
    val reads = CancellableReads(coroutineContext.job)
    val closer = launch(Dispatchers.IO.limitedParallelism(1), start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            reads.cancel()
        }
    }
    try {
        block(reads)
    } catch (failure: Throwable) {
        ensureActive()
        throw (failure as? IOException)?.sourceFailure() ?: failure
    } finally {
        closer.cancel()
    }
}

/**
 * Lets blocking reads end when [job] is cancelled. [checkpoint] stops before each read, and
 * [cancel] closes every channel and stream opened through [guard] and cancels every call made
 * through [run], so a read blocked on a slow device or provider ends.
 */
internal class CancellableReads(private val job: Job) : BlockingCalls {

    private val open = HashSet<Closeable>()
    private var cancelled = false

    override fun checkpoint() = job.ensureActive()

    override fun <T> run(cancel: () -> Unit, call: () -> T): T {
        val canceller = Closeable { cancel() }
        register(canceller)
        val result = try {
            call()
        } catch (failure: Throwable) {
            released(canceller)
            checkpoint()
            throw failure
        }
        released(canceller)
        if (!job.isActive) {
            (result as? Closeable)?.close()
            checkpoint()
        }
        return result
    }

    /** Registers [channel] for closing on cancellation and marks its own failures as [SourceReadException]s. */
    fun guard(channel: SeekableByteChannel): SeekableByteChannel {
        register(channel)
        return GuardedChannel(channel, this)
    }

    /** Like the channel version, for a stream that cannot seek. */
    fun guard(input: InputStream): InputStream {
        register(input)
        return GuardedStream(input, this)
    }

    private fun register(resource: Closeable) {
        val registered = synchronized(open) { !cancelled && open.add(resource) }
        if (!registered) {
            resource.close()
            checkpoint()
        }
    }

    /** Closes the open resources and any resource guarded later. Safe from any thread. */
    fun cancel() {
        val resources = synchronized(open) {
            cancelled = true
            open.toList().also { open.clear() }
        }
        for (resource in resources) {
            try {
                resource.close()
            } catch (_: IOException) {
                // The read blocked on it ends either way, and its owner closes it again.
            }
        }
    }

    fun released(resource: Closeable) {
        synchronized(open) { open.remove(resource) }
    }
}

private class GuardedStream(private val input: InputStream, private val reads: CancellableReads) : InputStream() {

    override fun read(): Int {
        reads.checkpoint()
        return guard { input.read() }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        reads.checkpoint()
        return guard { input.read(buffer, offset, length) }
    }

    override fun close() {
        reads.released(input)
        input.close()
    }

    private inline fun <T> guard(block: () -> T): T =
        try {
            block()
        } catch (failure: IOException) {
            throw SourceReadException(failure)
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
 * The attributes of the regular file or folder at [path], read without following links, or null
 * when there is none or [path] is not its own real path, because a part of it is a link.
 */
internal fun attributesWithoutLinks(path: Path): BasicFileAttributes? =
    try {
        if (path.toRealPath() != path) {
            null
        } else {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).takeIf { it.isRegularFile || it.isDirectory }
        }
    } catch (_: IOException) {
        null
    }

/**
 * A folder opened by a path that reaches it through no link. Its entries are looked up and opened
 * by name, without following links, and only regular files are opened.
 *
 * Where the platform opens files relative to an open folder, as Linux does, they are read in the
 * folder that was checked, even after something else takes its path. Elsewhere, as on macOS and
 * Windows, the path is checked again before each lookup and around each open, and a folder that was
 * replaced since, or a path that now leads through a link, is refused. That narrows the time in
 * which a replacement could be followed without closing it.
 */
internal class VerifiedDirectory private constructor(
    private val path: Path,
    private val stream: DirectoryStream<Path>,
    private val anchored: SecureDirectoryStream<Path>?,
    private val identity: Any?,
) : Closeable {

    /** The names directly inside, in the order the file system lists them. Can be iterated once. */
    fun names(): Sequence<String> = stream.asSequence().map { it.fileName.toString() }

    /** @throws NoSuchFileException when the folder has no entry [name]. */
    fun attributes(name: String): BasicFileAttributes {
        if (anchored != null) {
            return anchored.getFileAttributeView(entry(name), BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        }
        checkUnchanged()
        return Files.readAttributes(path.resolve(name), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    }

    /**
     * Opens the regular file [name] for reading. Right before opening, [name] is looked up again
     * without following links, and anything but a regular file, such as a named pipe that would
     * block the open, is refused. Something put at [name] between that lookup and the open is not.
     *
     * @throws FileSystemException when [name] is not a regular file.
     */
    fun open(name: String): SeekableByteChannel {
        if (!attributes(name).isRegularFile) throw FileSystemException(path.resolve(name).toString(), null, "Not a regular file.")
        if (anchored != null) return anchored.newByteChannel(entry(name), setOf(READ, NOFOLLOW_LINKS))
        val channel = Files.newByteChannel(path.resolve(name), READ, NOFOLLOW_LINKS)
        try {
            checkUnchanged()
        } catch (failure: Throwable) {
            channel.close()
            throw failure
        }
        return channel
    }

    override fun close() = stream.close()

    private fun entry(name: String): Path = path.fileSystem.getPath(name)

    private fun checkUnchanged() {
        val current = attributesWithoutLinks(path)
        if (current?.isDirectory != true || current.fileKey() != identity) {
            throw FileSystemException(path.toString(), null, "The folder was moved or replaced.")
        }
    }

    companion object {
        /** @throws NoSuchFileException when no folder is at [path] or a part of [path] is a link. */
        fun open(path: Path): VerifiedDirectory {
            val before = attributesWithoutLinks(path)?.takeIf { it.isDirectory } ?: throw NoSuchFileException(path.toString())
            val stream = Files.newDirectoryStream(path)
            try {
                val anchored = stream as? SecureDirectoryStream<Path>
                val opened = anchored?.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes() ?: before
                val after = attributesWithoutLinks(path)
                if (after?.isDirectory != true || after.fileKey() != before.fileKey() || opened.fileKey() != before.fileKey()) {
                    throw NoSuchFileException(path.toString(), null, "The folder was moved or replaced.")
                }
                return VerifiedDirectory(path, stream, anchored, before.fileKey())
            } catch (failure: Throwable) {
                stream.close()
                throw failure
            }
        }
    }
}

/**
 * The files directly inside a folder, read through a [VerifiedDirectory], so the folder must be
 * reached through no link. Source order is the listing sorted by exact name, so it does not
 * depend on the order the file system lists them in. Pages are opened without following links.
 */
internal class FolderChapterSource private constructor(
    private val folder: VerifiedDirectory,
    override val entries: List<SourceEntry>,
    private val reads: CancellableReads,
) : ChapterSource {

    override fun open(entry: SourceEntry): InputStream {
        val channel = try {
            folder.open(entry.name)
        } catch (failure: IOException) {
            throw SourceReadException(failure)
        }
        return Channels.newInputStream(reads.guard(channel))
    }

    override fun close() = folder.close()

    companion object {
        fun list(path: Path, limits: ChapterIndexLimits, reads: CancellableReads): FolderChapterSource {
            val folder = VerifiedDirectory.open(path)
            try {
                val names = ArrayList<String>()
                for (name in folder.names()) {
                    reads.checkpoint()
                    if (names.size == limits.maxEntries) throw ChapterContainerException(TooManyEntries)
                    names += name
                }
                names.sort()
                val entries = names.mapIndexed { ordinal, name ->
                    reads.checkpoint()
                    entry(name, ordinal, folder.attributes(name))
                }
                return FolderChapterSource(folder, entries, reads)
            } catch (failure: Throwable) {
                folder.close()
                throw failure
            }
        }

        /** The page file [name] alone, or null when the folder no longer has it. */
        fun page(path: Path, name: String, reads: CancellableReads): FolderChapterSource? {
            val folder = VerifiedDirectory.open(path)
            try {
                val attributes = try {
                    folder.attributes(name)
                } catch (_: NoSuchFileException) {
                    null
                }
                val entry = attributes?.let { entry(name, 0, it) }?.takeIf { it.role == EntryRole.Page }
                if (entry == null) {
                    folder.close()
                    return null
                }
                return FolderChapterSource(folder, listOf(entry), reads)
            } catch (failure: Throwable) {
                folder.close()
                throw failure
            }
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

/**
 * A chapter folder that a document provider lists, such as an Android document tree, instead of a
 * directory with a path. Files are opened by [FolderFile.handle], never by name. Both calls may
 * block, and make their blocking provider calls through [calls] so that cancelling ends them.
 */
interface ChapterFolder {
    /** Passes the files and folders directly inside to [visit], one at a time, until [visit] returns false. */
    fun list(calls: BlockingCalls, visit: (FolderFile) -> Boolean)

    /** Opens [file] for reading from its first byte. */
    fun open(file: FolderFile, calls: BlockingCalls): InputStream
}

/**
 * A child of a [ChapterFolder]. [handle] identifies it to its provider. [byteCount] is null when
 * the provider reports no size.
 */
data class FolderFile(val name: String, val handle: String, val isDirectory: Boolean, val byteCount: Long?)

/**
 * The children of a [ChapterFolder]. Source order is the listing sorted by exact name. Pages and
 * metadata need distinct names, because a page is identified by its name in its chapter.
 */
internal class DocumentFolderSource private constructor(
    private val folder: ChapterFolder,
    private val files: List<FolderFile>,
    override val entries: List<SourceEntry>,
    private val reads: CancellableReads,
) : ChapterSource {

    override fun open(entry: SourceEntry): InputStream {
        val input = try {
            folder.open(files[entry.ordinal], reads)
        } catch (failure: IOException) {
            throw SourceReadException(failure)
        }
        return reads.guard(input)
    }

    override fun close() = Unit

    /** The page files by name. Listing refuses two pages of one name, so each name finds one file. */
    fun pageFiles(): Map<String, FolderFile> =
        entries.filter { it.role == EntryRole.Page }.associate { it.name to files[it.ordinal] }

    companion object {
        fun list(folder: ChapterFolder, limits: ChapterIndexLimits, reads: CancellableReads): DocumentFolderSource {
            reads.checkpoint()
            val listed = ArrayList<FolderFile>()
            folder.list(reads) { file ->
                reads.checkpoint()
                listed += file
                listed.size <= limits.maxEntries
            }
            if (listed.size > limits.maxEntries) throw ChapterContainerException(TooManyEntries)
            val files = listed.sortedWith(compareBy<FolderFile> { it.name }.thenBy { it.handle })
            val entries = files.mapIndexed { ordinal, file ->
                val role = if (file.isDirectory) EntryRole.Ignored else EntryNames.role(file.name)
                if (role != EntryRole.Ignored && !EntryNames.isFileName(file.name)) {
                    throw ChapterContainerException(UnsafeEntryName, file.name)
                }
                SourceEntry(file.name, ordinal, role, file.byteCount?.takeIf { it >= 0 }, crc = null)
            }
            entries.filter { it.role != EntryRole.Ignored }.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let {
                throw ChapterContainerException(UnsafeEntryName, it.first().name)
            }
            return DocumentFolderSource(folder, files, entries, reads)
        }
    }
}
