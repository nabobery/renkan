package app.renkan.library.storage

import kotlin.jvm.JvmInline
import kotlin.time.Instant

@JvmInline
value class SeriesId(val value: String)

@JvmInline
value class EditionId(val value: String)

@JvmInline
value class ChapterId(val value: String)

@JvmInline
value class ManifestRevisionId(val value: String)

@JvmInline
value class PageId(val value: String)

@JvmInline
value class FileBindingId(val value: String)

@JvmInline
value class CategoryId(val value: String)

/**
 * Identifies a series at its source exactly as the source reports it.
 *
 * Both parts are opaque text. A numeric source ID keeps its sign, leading zeros and every digit, so
 * `7` and `007` are different references.
 */
data class SourceReference(val sourceId: String, val seriesKey: String) {
    init {
        require(sourceId.isNotBlank()) { "A source ID cannot be blank." }
        require(seriesKey.isNotBlank()) { "A source series key cannot be blank." }
    }
}

/**
 * One edition of a series that an import inspected on this device.
 *
 * [containerReference] and each [LocalChapterImport.fileReference] are device-local access
 * references, such as a document URI or a bookmark. The store uses them only to find what it
 * imported before. Titles, edition names, chapter numbers, page names and file contents never
 * identify anything. A known chapter keeps its identity and metadata. When its pages, their
 * positions, contents or failures, or its publication date change, it gains a new manifest revision.
 *
 * An import copies [chapters] and their page lists and checks the copies again before it uses them,
 * so changes to those lists after construction cannot bypass these checks.
 */
data class LocalEditionImport(
    val seriesTitle: String,
    val editionName: String?,
    val containerReference: String?,
    val chapters: List<LocalChapterImport>,
    val source: SourceReference? = null,
) {
    init {
        require(seriesTitle.isNotBlank()) { "A series title cannot be blank." }
        require(containerReference == null || containerReference.isNotBlank()) {
            "A container reference cannot be blank."
        }
        require(chapters.isNotEmpty()) { "An edition import needs at least one chapter." }
        val references = listOfNotNull(containerReference) + chapters.map { it.fileReference }
        require(references.toSet().size == references.size) {
            "Each access reference can appear only once in an import."
        }
    }
}

/** Copies of the request and its lists, checked again as when they were constructed. */
internal fun LocalEditionImport.snapshot(): LocalEditionImport =
    copy(chapters = chapters.map { it.copy(pages = it.pages.toList()) })

/**
 * A chapter file or folder with its page entries in reading order.
 *
 * [publicationDate] comes from the chapter's own metadata and is null when that has no complete
 * date. [fileModifiedAt] is the modification time of the file or folder on this device, kept
 * separately as a fallback for display. Neither identifies anything.
 *
 * [grantReference], [displayName] and [kind] describe how this device reaches the file now: the
 * persisted permission that opens it, if the platform needs one, the name to show and whether it is
 * an archive or a folder. An import replaces the ones stored for a known file.
 */
data class LocalChapterImport(
    val fileReference: String,
    val number: String?,
    val translation: String?,
    val pages: List<LocalPageImport>,
    val publicationDate: PublicationDate? = null,
    val fileModifiedAt: Instant? = null,
    val grantReference: String? = null,
    val displayName: String? = null,
    val kind: ChapterKind? = null,
) {
    init {
        require(fileReference.isNotBlank()) { "A file reference cannot be blank." }
        require(grantReference == null || grantReference.isNotBlank()) { "A grant reference cannot be blank." }
        require(displayName == null || displayName.isNotBlank()) { "A display name cannot be blank." }
        require(pages.isNotEmpty()) { "A chapter needs at least one page." }
        require(pages.distinctBy { it.sourceOrdinal }.size == pages.size) {
            "Each source ordinal can appear only once in a chapter."
        }
    }
}

/**
 * A page entry of a chapter, with its name kept verbatim.
 *
 * [sourceOrdinal] is the entry's zero-based position in the archive's central directory or in the
 * folder's listing sorted by name, independent of reading order. [contentSha256] is the SHA-256 of
 * the entry's expanded bytes in lowercase hexadecimal, or null when they could not be read
 * completely. A page with a [failure] keeps its place so it can be retried. [size] describes the
 * image when it was read completely and passed its checks, and [orientation] how it is turned for
 * display. Only a page with a size has an orientation, and one without leaves a recorded
 * orientation as it is.
 */
data class LocalPageImport(
    val entryName: String,
    val sourceOrdinal: Int,
    val contentSha256: String? = null,
    val failure: PageFailure? = null,
    val size: PageSize? = null,
    val orientation: PageOrientation? = null,
) {
    init {
        require(entryName.isNotEmpty()) { "A page entry name cannot be empty." }
        require(sourceOrdinal >= 0) { "A source ordinal cannot be negative." }
        require(contentSha256 == null || contentSha256.isSha256Hex()) { "A content digest must be 64 lowercase hex digits." }
        require(size == null || (contentSha256 != null && failure == null)) { "Only a page that was read and checked has a size." }
        require(orientation == null || size != null) { "Only a page with a size has an orientation." }
    }
}

/**
 * The pixel dimensions of a page image as its file stores them, before any orientation is applied,
 * and the number of bytes the file has. Pages indexed before the library kept them have none.
 */
data class PageSize(val width: Int, val height: Int, val byteCount: Long) {
    init {
        require(width > 0 && height > 0) { "A page needs a positive width and height." }
        require(byteCount > 0) { "A page image has at least one byte." }
    }
}

/**
 * How a page image is turned or mirrored for display, as the EXIF orientation values 1 to 8 describe
 * it. [code] is that value and the stored form. When [transposes] is true, the displayed width is the
 * stored height.
 */
enum class PageOrientation(internal val code: Int) {
    Normal(1),
    MirrorHorizontal(2),
    Rotate180(3),
    MirrorVertical(4),
    Transpose(5),
    Rotate90(6),
    Transverse(7),
    Rotate270(8),
    ;

    val transposes: Boolean get() = code >= Transpose.code

    internal companion object {
        fun fromCode(code: Int): PageOrientation =
            entries.firstOrNull { it.code == code } ?: throw IllegalStateException("Unknown page orientation $code")

        /** The orientation an EXIF value names, or [Normal] for any value outside 1 to 8. */
        fun ofExif(value: Int): PageOrientation = entries.firstOrNull { it.code == value } ?: Normal
    }
}

enum class ChapterKind(internal val code: String) {
    Archive("archive"),
    Folder("folder"),
    ;

    internal companion object {
        fun fromCode(code: String): ChapterKind =
            entries.firstOrNull { it.code == code } ?: throw IllegalStateException("Unknown chapter kind $code")
    }
}

/**
 * Points the binding of [chapterId] at [chapter]'s file, keeping the chapter's identity and the
 * binding's own ID. The caller compared [chapter] with revision [expectedRevision] of the file at
 * [expectedReference]. When the pages differ, the chapter gains a revision only if
 * [allowNewRevision] is set.
 */
data class ChapterRelink(
    val chapterId: ChapterId,
    val expectedReference: String,
    val expectedRevision: ManifestRevisionId,
    val chapter: LocalChapterImport,
    val allowNewRevision: Boolean,
)

/**
 * Gives [chapterId], a chapter of a title that came from a backup, the pages of [chapter]'s file as
 * its first revision. The caller read [expectedGeneration] when the chapter was shown, in the listing
 * that reveals [hiddenCategory] or, when that is null, the one that shows visible titles.
 */
data class ChapterLink(
    val chapterId: ChapterId,
    val expectedGeneration: Long,
    val chapter: LocalChapterImport,
    val hiddenCategory: CategoryId? = null,
)

private fun String.isSha256Hex(): Boolean = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }

/** Why a page of a readable chapter cannot be shown. [code] is the stored form. */
enum class PageFailure(internal val code: String) {
    /** The expanded bytes do not match the checksum recorded in the archive. */
    ChecksumMismatch("checksum_mismatch"),

    /** The bytes could not be read completely, or their length differs from the recorded size. */
    UnreadableData("unreadable_data"),

    /** The content is not a PNG, JPEG or still WebP image. */
    UnsupportedFormat("unsupported_format"),

    /** The image structure is incomplete or damaged. */
    DamagedImage("damaged_image"),

    /** The image dimensions exceed the configured limits. */
    ImageTooLarge("image_too_large"),
    ;

    internal companion object {
        fun fromCode(code: String): PageFailure =
            entries.firstOrNull { it.code == code } ?: throw IllegalStateException("Unknown page failure $code")
    }
}

/** A complete calendar date between the years 1 and 9999, stored as `YYYY-MM-DD`. */
data class PublicationDate(val year: Int, val month: Int, val day: Int) {
    init {
        require(isValid(year, month, day)) { "$year-$month-$day is not a calendar date." }
    }

    override fun toString(): String =
        "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    companion object {
        fun ofOrNull(year: Int, month: Int, day: Int): PublicationDate? =
            if (isValid(year, month, day)) PublicationDate(year, month, day) else null

        /** Reads the form [toString] writes. */
        fun parse(text: String): PublicationDate {
            val digits = listOf(0..3, 5..6, 8..9)
            require(text.length == 10 && text[4] == '-' && text[7] == '-' && digits.all { range -> range.all { text[it] in '0'..'9' } }) {
                "$text is not a YYYY-MM-DD date."
            }
            val (year, month, day) = digits.map { text.substring(it).toInt() }
            return PublicationDate(year, month, day)
        }

        private fun isValid(year: Int, month: Int, day: Int): Boolean =
            year in 1..9999 && month in 1..12 && day in 1..daysIn(year, month)

        private fun daysIn(year: Int, month: Int): Int = when (month) {
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
    }
}

/** [restored] says the import brought back an edition that was removed from the library. */
data class EditionImportResult(
    val seriesId: SeriesId,
    val editionId: EditionId,
    val chapters: List<ChapterImportResult>,
    val restored: Boolean = false,
)

data class ChapterImportResult(
    val chapterId: ChapterId,
    val manifestRevisionId: ManifestRevisionId,
    val outcome: ChapterImportOutcome,
)

enum class ChapterImportOutcome { Created, Unchanged, Revised }

data class SeriesRecord(val id: SeriesId, val title: String, val source: SourceReference?)

/**
 * [favorite] marks an edition the person chose to keep at hand. [removedAt] is when the person
 * removed it from the library, and null while it is in the library. A removed edition keeps its
 * chapters, bindings, grants and reading state so it can be restored. [added] is false for an
 * edition from a source that was read and never added, and for one a backup kept outside the other
 * app's library. It is neither in the library nor removed.
 */
data class EditionRecord(
    val id: EditionId,
    val seriesId: SeriesId,
    val name: String?,
    val favorite: Boolean = false,
    val removedAt: Instant? = null,
    val added: Boolean = true,
)

/**
 * A named group of editions. The library leaves editions of a [hidden] category out of all editions,
 * favorites and the default recent history, and shows hidden imported editions only through the hidden controls.
 */
data class CategoryRecord(val id: CategoryId, val name: String, val hidden: Boolean)

/**
 * Which group of a title linked to a source a chapter belongs to, in the order the library lists them:
 * the source lists it now and it opens; the source listed it before and no longer does, so it stays
 * closed until it is listed again; or only the backup has it, so nothing can ask a source about it.
 */
enum class ChapterGroup { Listed, NoLongerListed, FromImportOnly }

/** The last time the person read [chapterId] in a reading session. */
data class ReadingHistoryEntry(val chapterId: ChapterId, val readAt: Instant)

data class ChapterRecord(
    val id: ChapterId,
    val editionId: EditionId,
    val number: String?,
    val translation: String?,
)

/** One observed state of a chapter's content. [publicationDate] is null when the content had none. */
data class ManifestRevision(
    val id: ManifestRevisionId,
    val chapterId: ChapterId,
    val revision: Int,
    val pages: List<PageReference>,
    val publicationDate: PublicationDate?,
)

/**
 * Equal pages in reading order, at the same source positions with equal digests and failures, and an
 * equal date. Pages that could not be read compare equal when both sides lack a digest.
 */
internal fun ManifestRevision.hasContentOf(chapter: LocalChapterImport): Boolean =
    publicationDate == chapter.publicationDate &&
        pages.size == chapter.pages.size &&
        pages.zip(chapter.pages).all { (stored, found) ->
            stored.entryName == found.entryName &&
                stored.sourceOrdinal == found.sourceOrdinal &&
                stored.contentSha256 == found.contentSha256 &&
                stored.failure == found.failure
        }

/**
 * Whether [chapter] found a size or an orientation for a page with the same digest that this
 * revision records none for.
 */
internal fun ManifestRevision.lacksDetailsOf(chapter: LocalChapterImport): Boolean =
    pages.size == chapter.pages.size &&
        pages.zip(chapter.pages).any { (stored, found) ->
            stored.contentSha256 != null && stored.contentSha256 == found.contentSha256 &&
                ((stored.size == null && found.size != null) || (stored.orientation == null && found.orientation != null))
        }

/**
 * A page entry of one manifest revision. [ordinal] is its zero-based position in reading order.
 * [sourceOrdinal], [contentSha256], [failure], [size] and [orientation] are as in
 * [LocalPageImport]. Pages recorded before the library kept them have no source ordinal, digest,
 * size or orientation.
 */
data class PageReference(
    val id: PageId,
    val ordinal: Int,
    val entryName: String,
    val sourceOrdinal: Int?,
    val contentSha256: String?,
    val failure: PageFailure?,
    val size: PageSize? = null,
    val orientation: PageOrientation? = null,
)

/**
 * Device-local access to an edition's container or a chapter's file. Exactly one target is set.
 * [fileModifiedAt] is the chapter file's last known modification time, when an import reported one.
 * [grantReference], [displayName] and [kind] are as in [LocalChapterImport]. They are null for a
 * container, which is only matched by its reference, and for bindings stored before the library
 * kept them.
 */
data class LocalFileBinding(
    val id: FileBindingId,
    val accessReference: String,
    val editionId: EditionId?,
    val chapterId: ChapterId?,
    val fileModifiedAt: Instant?,
    val grantReference: String? = null,
    val displayName: String? = null,
    val kind: ChapterKind? = null,
)

/** The file is not a library this build can open. It was left unchanged. */
class UnsupportedLibraryDatabaseException(message: String) : Exception(message)

/**
 * An import contradicts existing bindings or source references. Its transaction rolls back, even when
 * the transaction's block catches this exception.
 */
open class LibraryImportConflictException(message: String) : Exception(message)

/**
 * Files that adding them would bind belong to a title that came from a backup, whose files are linked
 * one chapter at a time. Nothing is written, and no title or chapter is named.
 */
class ImportedFilesConflictException : LibraryImportConflictException("The files are kept separately in this library.")

/**
 * The library no longer matches what the caller read before deciding on a write. The write rolls
 * back, even when its block catches this exception.
 */
open class LibraryStaleStateException(message: String) : Exception(message)

/** Another category already has [name], ignoring the case of ASCII letters. The write rolls back. */
class CategoryNameTakenException(val name: String) : Exception("A category named $name already exists.")

/** The chapter's reading state was started over since the caller read its generation. */
class ReadingStateResetException(message: String) : LibraryStaleStateException(message)
