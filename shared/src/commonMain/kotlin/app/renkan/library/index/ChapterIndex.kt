package app.renkan.library.index

import app.renkan.library.index.ContainerProblem.EntryTooLarge
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.PublicationDate
import kotlin.time.Instant

/**
 * Bounds on what indexing or opening one chapter may read and allocate. The defaults admit a
 * 1,200 × 30,000 strip and chapters of several thousand pages.
 */
data class ChapterIndexLimits(
    /** Entries in an archive's directory or a folder's listing, including files that are not pages. */
    val maxEntries: Int = 10_000,
    /** Bytes of an archive's central directory. */
    val maxDirectoryBytes: Int = 4 * 1024 * 1024,
    /** Expanded bytes of one page. */
    val maxEntryBytes: Int = 64 * 1024 * 1024,
    /** Expanded bytes read from one chapter. */
    val maxTotalBytes: Long = 2L * 1024 * 1024 * 1024,
    /** Bytes of `ComicInfo.xml`. A larger document is ignored. */
    val maxMetadataBytes: Int = 1024 * 1024,
    val maxImageSide: Int = 65_535,
    val maxImagePixels: Long = 100_000_000,
) {
    init {
        require(maxEntries > 0 && maxDirectoryBytes > 0 && maxEntryBytes >= 0 && maxTotalBytes >= 0 && maxMetadataBytes >= 0)
        require(maxImageSide > 0 && maxImagePixels > 0)
    }
}

/** What indexing found in one chapter file or folder. [pages] are in reading order. */
data class ChapterIndex(
    val pages: List<IndexedPage>,
    val publicationDate: PublicationDate?,
    val fileModifiedAt: Instant?,
) {
    fun toImport(fileReference: String, number: String?, translation: String?): LocalChapterImport =
        LocalChapterImport(
            fileReference = fileReference,
            number = number,
            translation = translation,
            pages = pages.map { page -> page.size().let { size -> LocalPageImport(page.entryName, page.sourceOrdinal, page.contentSha256, page.failure, size, page.orientation?.takeIf { size != null }) } },
            publicationDate = publicationDate,
            fileModifiedAt = fileModifiedAt,
        )
}

/**
 * A page entry exactly as named in its chapter. [sourceOrdinal] and [contentSha256] are as in
 * [LocalPageImport]. [byteCount] counts the expanded bytes read. [format], [width], [height] and
 * [orientation] are set when the image structure is intact and within limits, and [failure]
 * otherwise.
 */
data class IndexedPage(
    val entryName: String,
    val sourceOrdinal: Int,
    val byteCount: Long,
    val contentSha256: String?,
    val format: ImageFormat?,
    val width: Int?,
    val height: Int?,
    val failure: PageFailure?,
    val orientation: PageOrientation? = null,
)

/** The size of a page that was read completely and passed its checks. */
private fun IndexedPage.size(): PageSize? {
    if (failure != null || contentSha256 == null || width == null || height == null || byteCount <= 0) return null
    return PageSize(width, height, byteCount)
}

/** Why a chapter file or folder cannot be indexed or opened. None of its pages may enter the library. */
enum class ContainerProblem {
    /** The file has no ZIP end-of-directory record and does not start like a ZIP archive. */
    NotAnArchive,

    /** The file starts like a ZIP archive but ends before its directory or the end of its comment. */
    Truncated,

    /**
     * The central directory is inconsistent with itself or with the file, an entry's local header
     * disagrees with its directory record, a data descriptor the entry announces is missing or
     * disagrees, or an entry's header or stored bytes are damaged, outside the entries or overlap
     * another entry.
     */
    CorruptDirectory,

    /** A split archive, or data before the first entry or after the archive's comment. */
    UnsupportedVariant,

    /** An entry uses a compression method other than stored or deflated. */
    UnsupportedCompression,
    Encrypted,

    /**
     * An entry name is absolute, has a drive prefix, control characters or a `..` component, or a
     * page file name in a folder could not be opened again by that name.
     */
    UnsafeEntryName,

    /** An archive entry name is not valid UTF-8. */
    UnsupportedNameEncoding,

    /** An archive entry, or a page or metadata file in a folder, is a symbolic link. */
    UnsafeLink,
    TooManyEntries,
    DirectoryTooLarge,

    /** A page or the metadata declares more bytes than one entry may expand to. */
    EntryTooLarge,

    /** The chapter declares or expands to more bytes than one chapter may. */
    TotalTooLarge,

    /** No entry is a PNG, JPEG or WebP page. */
    NoPages,
}

class ChapterContainerException(
    val problem: ContainerProblem,
    val entryName: String? = null,
    cause: Throwable? = null,
) : Exception(if (entryName == null) problem.name else "${problem.name}: $entryName", cause)

/** A page of a readable chapter could not be read. */
class PageReadException(val failure: PageFailure) : Exception(failure.name)

/** The chapter no longer holds the indexed page at its position, or the page's bytes changed. */
class ChapterChangedException(message: String) : Exception(message)

/**
 * Admits entries by their recorded sizes before anything is read, then counts the bytes actually
 * expanded. Either total beyond [ChapterIndexLimits.maxTotalBytes] stops the chapter.
 */
internal class ReadBudget(private val limits: ChapterIndexLimits) {

    private var declared = 0L
    private var expanded = 0L

    fun admit(entryName: String, declaredBytes: Long) {
        if (declaredBytes > limits.maxEntryBytes) throw ChapterContainerException(EntryTooLarge, entryName)
        declared += declaredBytes
        if (declared > limits.maxTotalBytes) throw ChapterContainerException(TotalTooLarge)
    }

    fun consume(bytes: Int) {
        expanded += bytes
        if (expanded > limits.maxTotalBytes) throw ChapterContainerException(TotalTooLarge)
    }
}
