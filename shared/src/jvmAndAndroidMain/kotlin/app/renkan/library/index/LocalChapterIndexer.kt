package app.renkan.library.index

import app.renkan.library.NaturalPageOrder
import app.renkan.library.index.ContainerProblem.NoPages
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageFailure.ChecksumMismatch
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.UnreadableData
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlinx.coroutines.Dispatchers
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
class LocalChapterIndexer(val limits: ChapterIndexLimits = ChapterIndexLimits()) {

    /** Indexes a ZIP or CBZ archive. [openArchive] returns a new channel on each call. */
    suspend fun indexArchive(fileModifiedAt: Instant?, openArchive: () -> SeekableByteChannel): ChapterIndex =
        withArchive(openArchive) { source, checkpoint -> ChapterScan(limits, checkpoint).index(source, fileModifiedAt) }

    suspend fun indexArchive(file: Path): ChapterIndex =
        indexArchive(withContext(Dispatchers.IO) { modifiedAt(file) }) { FileChannel.open(file, READ) }

    /**
     * Indexes the PNG, JPEG and WebP files directly inside [folder], which must be its own real path, so
     * that no part of it is a link. Where the platform opens files relative to an open folder, pages
     * are read from the folder found there when indexing starts. Elsewhere each page is opened only
     * while [folder] still leads to that folder, and otherwise the chapter fails with an [IOException].
     */
    suspend fun indexFolder(folder: Path): ChapterIndex = onIo { reads ->
        FolderChapterSource.list(folder, limits, reads).use { source ->
            ChapterScan(limits, reads::checkpoint).index(source, modifiedAt(folder))
        }
    }

    /** Indexes the PNG, JPEG and WebP files directly inside a folder that a document provider lists. */
    suspend fun indexFolder(folder: ChapterFolder, fileModifiedAt: Instant?): ChapterIndex = onIo { reads ->
        ChapterScan(limits, reads::checkpoint).index(DocumentFolderSource.list(folder, limits, reads), fileModifiedAt)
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

    /** Reads the page file [entryName] of [folder] like [readArchivePage]. [folder] is reached as in [indexFolder]. */
    suspend fun readFolderPage(folder: Path, entryName: String, expectedSha256: String?): ByteArray {
        require(EntryNames.isFileName(entryName)) { "$entryName is not a file name." }
        return onIo { reads ->
            val source = FolderChapterSource.page(folder, entryName, reads)
                ?: throw ChapterChangedException("The folder no longer has the page $entryName.")
            source.use { ChapterScan(limits, reads::checkpoint).readPage(source.entries.single(), source, expectedSha256) }
        }
    }

    /**
     * The pages of an archive, read again one at a time while a reader shows them. The archive is
     * opened with [openArchive], on an IO thread, on the first read and stays open until the result
     * is closed, or until a read is cancelled while it reads the archive, when the next read opens
     * it again.
     */
    fun archivePages(openArchive: suspend () -> SeekableByteChannel): ChapterPages = ArchivePages(limits, openArchive)

    /** The page files of [folder], reached as in [indexFolder], read again one at a time. */
    fun folderPages(folder: Path): ChapterPages = FolderPages(limits, folder)

    /** The page files of a folder a document provider lists, which is listed once on the first read. */
    fun folderPages(folder: ChapterFolder): ChapterPages = DocumentFolderPages(limits, folder)

    private suspend fun <T> withArchive(openArchive: () -> SeekableByteChannel, block: (ChapterSource, () -> Unit) -> T): T =
        onIo { reads ->
            reads.guard(openArchive()).use { channel ->
                ZipChapterSource.open(channel, limits).use { source -> block(source, reads::checkpoint) }
            }
        }

    private suspend fun <T> onIo(block: (CancellableReads) -> T): T = withCancellableReads(block)

    private fun modifiedAt(path: Path): Instant = Instant.fromEpochMilliseconds(Files.getLastModifiedTime(path).toMillis())
}

/**
 * What one pass over a page's bytes found. [sha256] is null when they could not be read to their
 * end. A page that passed every check has an image, and any other one a [failure].
 */
internal class ScannedPage(val sha256: String?, private val failure: PageFailure?, private val image: CheckedImage?) {
    /** @throws PageReadException when the page failed a check. */
    fun checked(): CheckedImage = image ?: throw PageReadException(failure!!)
}

/** Reads entries of one chapter in a single streaming pass each, within one [ReadBudget]. */
internal class ChapterScan(private val limits: ChapterIndexLimits, private val checkpoint: () -> Unit) {

    private class Content(
        val byteCount: Long,
        val sha256: String?,
        val checksumMatches: Boolean,
        val image: PageImageResult?,
        val bytes: ByteArray?,
    ) {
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
     * each page once. An entry without a recorded size is admitted as it is read. Pages that fail
     * keep their place. Ties in natural order keep source order.
     */
    fun index(source: ChapterSource, fileModifiedAt: Instant?): ChapterIndex {
        val pageEntries = source.entries.filter { it.role == EntryRole.Page }
        if (pageEntries.isEmpty()) throw ChapterContainerException(NoPages)
        val budget = ReadBudget(limits)
        pageEntries.forEach { entry -> entry.declaredBytes?.let { budget.admit(entry.name, it) } }
        val metadata = source.entries.filter { it.role == EntryRole.Metadata }.singleOrNull()
            ?.takeIf { (it.declaredBytes ?: 0) <= limits.maxMetadataBytes }
            ?.also { entry -> entry.declaredBytes?.let { budget.admit(entry.name, it) } }
        val publicationDate = metadata?.let { entry ->
            val content = read(source, entry, budget, keepBytes = true, image = null, unknownSizeLimit = null)
            content.bytes?.takeIf { content.failure == null }?.let(ComicInfoXml::publicationDate)
        }
        val pages = pageEntries.map { entry ->
            val content = read(source, entry, budget, keepBytes = false, image = PageImageCheck(limits), unknownSizeLimit = limits.maxEntryBytes.toLong())
            val image = (content.image as? PageImageResult.Valid)?.takeIf { content.failure == null }
            IndexedPage(entry.name, entry.ordinal, content.byteCount, content.sha256, image?.format, image?.width, image?.height, content.failure, image?.orientation)
        }
        return ChapterIndex(pages.sortedWith(compareBy(NaturalPageOrder) { it.entryName }), publicationDate, fileModifiedAt)
    }

    fun readPage(entry: SourceEntry, source: ChapterSource, expectedSha256: String?): ByteArray {
        val sink = ByteArraySink()
        readPage(entry, source, expectedSha256, sink)
        return sink.bytes()
    }

    /**
     * Streams the page [entry] into [sink] as [scanPage] does, and returns what the image check found.
     *
     * @throws ChapterChangedException when the bytes no longer match [expectedSha256].
     * @throws PageReadException when the page fails a check.
     */
    fun readPage(entry: SourceEntry, source: ChapterSource, expectedSha256: String?, sink: PageSink): CheckedImage {
        val page = scanPage(entry, source, sink)
        if (expectedSha256 != null && page.sha256 != null && page.sha256 != expectedSha256) {
            throw ChapterChangedException("The bytes of ${entry.name} changed since it was indexed.")
        }
        return page.checked()
    }

    /**
     * Streams the page [entry] into [sink] through the checks indexing made. A PNG must also pass
     * [PngStreamCheck] in the same pass, which indexing does not apply, and which stops once the
     * image check rejects the page, so that check's failure is reported. [sink] receives no byte
     * past the entry's recorded size, or past [ChapterIndexLimits.maxEntryBytes] when it has none.
     */
    fun scanPage(entry: SourceEntry, source: ChapterSource, sink: PageSink): ScannedPage {
        val budget = ReadBudget(limits).apply { entry.declaredBytes?.let { admit(entry.name, it) } }
        val check = PageImageCheck(limits)
        PngStreamCheck(limits, checkpoint).use { stream ->
            val content = read(source, entry, budget, keepBytes = false, image = check, unknownSizeLimit = limits.maxEntryBytes.toLong(), sink = sink, stream = stream)
            content.failure?.let { return ScannedPage(content.sha256, it, null) }
            val image = content.image as PageImageResult.Valid
            if (image.format == ImageFormat.Png && stream.problem() != null) return ScannedPage(content.sha256, DamagedImage, null)
            return ScannedPage(
                content.sha256, null,
                CheckedImage(image.format, image.width, image.height, content.byteCount, check.wholeImageBytes, image.orientation),
            )
        }
    }

    /**
     * Streams one entry through its checksum, digest and image check, keeping its bytes when
     * [keepBytes] is set. Reads at most one byte beyond the recorded size, so an entry that
     * expands further fails without being expanded. An entry without a recorded size is read to
     * its end. When it has more than [unknownSizeLimit] bytes, reading stops one byte past that
     * limit, and the chapter fails with [ContainerProblem.EntryTooLarge]. Without such a limit, as
     * for metadata, which is ignored when too large, it stops past [ChapterIndexLimits.maxMetadataBytes]
     * and the entry is reported unreadable. [sink], when given, receives the bytes kept.
     */
    private fun read(
        source: ChapterSource,
        entry: SourceEntry,
        budget: ReadBudget,
        keepBytes: Boolean,
        image: PageImageCheck?,
        unknownSizeLimit: Long?,
        sink: PageSink? = null,
        stream: PngStreamCheck? = null,
    ): Content {
        val declared = entry.declaredBytes
        val maxBytes = declared ?: unknownSizeLimit ?: limits.maxMetadataBytes.toLong()
        val crc = CRC32()
        val digest = MessageDigest.getInstance("SHA-256")
        val exact = if (keepBytes && declared != null) ByteArray(declared.toInt()) else null
        val growing = if (keepBytes && declared == null) ByteArrayOutputStream() else null
        val buffer = ByteArray(BUFFER_SIZE)
        var count = 0L
        sink?.begin(declared)
        try {
            source.open(entry).use { input ->
                while (count <= maxBytes) {
                    checkpoint()
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes + 1 - count).toInt())
                    if (read < 0) break
                    budget.consume(read)
                    if (count + read <= maxBytes) {
                        crc.update(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        image?.update(buffer, 0, read)
                        if (image?.failed != true) stream?.update(buffer, 0, read)
                        exact?.let { buffer.copyInto(it, count.toInt(), 0, read) }
                        growing?.write(buffer, 0, read)
                        sink?.write(buffer, 0, read)
                    }
                    count += read
                }
            }
        } catch (failure: IOException) {
            failure.sourceFailure()?.let { throw it }
            return Content(count, null, false, null, null)
        }
        if (declared == null && count > maxBytes && unknownSizeLimit != null) {
            throw ChapterContainerException(ContainerProblem.EntryTooLarge, entry.name)
        }
        if (if (declared != null) count != declared else count > maxBytes) return Content(count, null, false, null, null)
        val sha256 = digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return Content(count, sha256, entry.crc == null || entry.crc == crc.value, image?.result(), exact ?: growing?.toByteArray())
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}
