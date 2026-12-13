package app.renkan.library.index

import app.renkan.library.NaturalPageOrder
import app.renkan.library.index.ContainerProblem.NoPages
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageFailure.ChecksumMismatch
import app.renkan.library.storage.PageFailure.UnreadableData
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Instant

/**
 * Indexes chapter archives and folders on Android and the desktop JVM, and reads their pages again.
 *
 * Work runs on [Dispatchers.IO] and checks for cancellation before every read. Cancelling also
 * closes the channels being read, so a read blocked on a slow device ends and the call throws
 * [kotlinx.coroutines.CancellationException]. Everything opened is closed when the call returns,
 * fails or is cancelled. Nothing here touches the library database, so callers index first and
 * then import the result in a short write. Entry names are compared and reported, never used to
 * build paths, and archive entries are opened by their position.
 *
 * Calls throw [ChapterContainerException] when the archive or folder cannot be used, and the
 * underlying [IOException] when the device fails to read it. Damaged pages in a usable chapter are
 * reported per page instead.
 */
class LocalChapterIndexer(private val limits: ChapterIndexLimits = ChapterIndexLimits()) {

    /** Indexes a ZIP or CBZ archive. [openArchive] returns a new channel on each call. */
    suspend fun indexArchive(fileModifiedAt: Instant?, openArchive: () -> SeekableByteChannel): ChapterIndex =
        withArchive(openArchive) { source, checkpoint -> ChapterScan(limits, checkpoint).index(source, fileModifiedAt) }

    suspend fun indexArchive(file: Path): ChapterIndex =
        indexArchive(withContext(Dispatchers.IO) { modifiedAt(file) }) { FileChannel.open(file, READ) }

    /** Indexes the PNG and JPEG files directly inside [folder]. */
    suspend fun indexFolder(folder: Path): ChapterIndex = onIo { reads ->
        ChapterScan(limits, reads::checkpoint).index(FolderChapterSource.list(folder, limits, reads), modifiedAt(folder))
    }

    /**
     * Reads the page at [sourceOrdinal] of an archive and checks it as indexing did.
     *
     * @throws ChapterChangedException when that entry no longer has [entryName], or its bytes no
     *   longer match [expectedSha256].
     * @throws PageReadException when the page fails a check.
     */
    suspend fun readArchivePage(
        entryName: String,
        sourceOrdinal: Int,
        expectedSha256: String?,
        openArchive: () -> SeekableByteChannel,
    ): ByteArray = withArchive(openArchive) { source, checkpoint ->
        val entry = source.entries.getOrNull(sourceOrdinal)?.takeIf { it.name == entryName && it.role == EntryRole.Page }
            ?: throw ChapterChangedException("The archive no longer has $entryName at position $sourceOrdinal.")
        ChapterScan(limits, checkpoint).readPage(entry, source, expectedSha256)
    }

    /** Reads the page file [entryName] of [folder] like [readArchivePage]. */
    suspend fun readFolderPage(folder: Path, entryName: String, expectedSha256: String?): ByteArray {
        require(EntryNames.isFileName(entryName)) { "$entryName is not a file name." }
        return onIo { reads ->
            val source = FolderChapterSource.page(folder, entryName, reads)
                ?: throw ChapterChangedException("The folder no longer has the page $entryName.")
            ChapterScan(limits, reads::checkpoint).readPage(source.entries.single(), source, expectedSha256)
        }
    }

    private suspend fun <T> withArchive(openArchive: () -> SeekableByteChannel, block: (ChapterSource, () -> Unit) -> T): T =
        onIo { reads ->
            reads.guard(openArchive()).use { channel ->
                ZipChapterSource.open(channel, limits).use { source -> block(source, reads::checkpoint) }
            }
        }

    /**
     * Runs [block] on [Dispatchers.IO] beside a child that waits for cancellation and then closes
     * the channels [block] reads. The child resumes on its own view of [Dispatchers.IO], which is
     * not limited by the threads that blocked reads occupy, so it runs even when every IO thread is
     * blocked. A failure that ends [block] after cancellation, such as a read of a channel closed
     * that way, is reported as the cancellation.
     */
    private suspend fun <T> onIo(block: (CancellableReads) -> T): T = withContext(Dispatchers.IO) {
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

    private fun modifiedAt(path: Path): Instant = Instant.fromEpochMilliseconds(Files.getLastModifiedTime(path).toMillis())
}

/** Reads entries of one chapter in a single streaming pass each, within one [ReadBudget]. */
internal class ChapterScan(private val limits: ChapterIndexLimits, private val checkpoint: () -> Unit) {

    private class Content(val byteCount: Long, val sha256: String?, val checksumMatches: Boolean, val image: PageImageResult?) {
        val failure: PageFailure?
            get() = when {
                sha256 == null -> UnreadableData
                !checksumMatches -> ChecksumMismatch
                image is PageImageResult.Failed -> image.failure
                else -> null
            }
    }

    /**
     * Admits every page and the metadata by recorded size before reading any of them, then reads
     * each page once. Pages that fail keep their place. Ties in natural order keep source order.
     */
    fun index(source: ChapterSource, fileModifiedAt: Instant?): ChapterIndex {
        val pageEntries = source.entries.filter { it.role == EntryRole.Page }
        if (pageEntries.isEmpty()) throw ChapterContainerException(NoPages)
        val budget = ReadBudget(limits)
        pageEntries.forEach { budget.admit(it.name, it.declaredBytes) }
        val metadata = source.entries.filter { it.role == EntryRole.Metadata }.singleOrNull()
            ?.takeIf { it.declaredBytes <= limits.maxMetadataBytes }
            ?.also { budget.admit(it.name, it.declaredBytes) }
        val publicationDate = metadata?.let { entry ->
            val document = ByteArray(entry.declaredBytes.toInt())
            val content = read(source, entry, budget, document, checkImage = false)
            if (content.failure == null) ComicInfoXml.publicationDate(document) else null
        }
        val pages = pageEntries.map { entry ->
            val content = read(source, entry, budget, sink = null, checkImage = true)
            val image = (content.image as? PageImageResult.Valid)?.takeIf { content.failure == null }
            IndexedPage(entry.name, entry.ordinal, content.byteCount, content.sha256, image?.format, image?.width, image?.height, content.failure)
        }
        return ChapterIndex(pages.sortedWith(compareBy(NaturalPageOrder) { it.entryName }), publicationDate, fileModifiedAt)
    }

    fun readPage(entry: SourceEntry, source: ChapterSource, expectedSha256: String?): ByteArray {
        val budget = ReadBudget(limits).apply { admit(entry.name, entry.declaredBytes) }
        val bytes = ByteArray(entry.declaredBytes.toInt())
        val content = read(source, entry, budget, bytes, checkImage = true)
        if (expectedSha256 != null && content.sha256 != null && content.sha256 != expectedSha256) {
            throw ChapterChangedException("The bytes of ${entry.name} changed since it was indexed.")
        }
        content.failure?.let { throw PageReadException(it) }
        return bytes
    }

    /**
     * Streams one entry through its checksum, digest and image check, copying it into [sink] when
     * given. Reads at most one byte beyond the recorded size, so an entry that expands further
     * fails without being expanded.
     */
    private fun read(source: ChapterSource, entry: SourceEntry, budget: ReadBudget, sink: ByteArray?, checkImage: Boolean): Content {
        val crc = CRC32()
        val digest = MessageDigest.getInstance("SHA-256")
        val image = if (checkImage) PageImageCheck(limits) else null
        val buffer = ByteArray(BUFFER_SIZE)
        var count = 0L
        try {
            source.open(entry).use { input ->
                while (count <= entry.declaredBytes) {
                    checkpoint()
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), entry.declaredBytes + 1 - count).toInt())
                    if (read < 0) break
                    budget.consume(read)
                    if (count + read <= entry.declaredBytes) {
                        crc.update(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        image?.update(buffer, 0, read)
                        sink?.let { buffer.copyInto(it, count.toInt(), 0, read) }
                    }
                    count += read
                }
            }
        } catch (failure: IOException) {
            failure.sourceFailure()?.let { throw it }
            return Content(count, null, false, null)
        }
        if (count != entry.declaredBytes) return Content(count, null, false, null)
        val sha256 = digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return Content(count, sha256, entry.crc == null || entry.crc == crc.value, image?.result())
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}
