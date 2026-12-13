package app.renkan.library.storage

import kotlin.jvm.JvmInline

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
 * identify anything. A known chapter keeps its identity and metadata. When its page list changes,
 * it gains a new manifest revision.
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
    copy(chapters = chapters.map { it.copy(pageNames = it.pageNames.toList()) })

/** A chapter file or folder with its page entries in manifest order. Names are kept verbatim. */
data class LocalChapterImport(
    val fileReference: String,
    val number: String?,
    val translation: String?,
    val pageNames: List<String>,
) {
    init {
        require(fileReference.isNotBlank()) { "A file reference cannot be blank." }
        require(pageNames.isNotEmpty()) { "A chapter needs at least one page." }
        require(pageNames.none { it.isEmpty() }) { "A page entry name cannot be empty." }
    }
}

data class EditionImportResult(
    val seriesId: SeriesId,
    val editionId: EditionId,
    val chapters: List<ChapterImportResult>,
)

data class ChapterImportResult(
    val chapterId: ChapterId,
    val manifestRevisionId: ManifestRevisionId,
    val outcome: ChapterImportOutcome,
)

enum class ChapterImportOutcome { Created, Unchanged, Revised }

data class SeriesRecord(val id: SeriesId, val title: String, val source: SourceReference?)

data class EditionRecord(val id: EditionId, val seriesId: SeriesId, val name: String?)

data class ChapterRecord(
    val id: ChapterId,
    val editionId: EditionId,
    val number: String?,
    val translation: String?,
)

data class ManifestRevision(
    val id: ManifestRevisionId,
    val chapterId: ChapterId,
    val revision: Int,
    val pages: List<PageReference>,
)

/** A page entry of one manifest revision. [ordinal] is its zero-based position in that manifest. */
data class PageReference(val id: PageId, val ordinal: Int, val entryName: String)

/** Device-local access to an edition's container or a chapter's file. Exactly one target is set. */
data class LocalFileBinding(
    val id: FileBindingId,
    val accessReference: String,
    val editionId: EditionId?,
    val chapterId: ChapterId?,
)

/** The file is not a library this build can open. It was left unchanged. */
class UnsupportedLibraryDatabaseException(message: String) : Exception(message)

/**
 * An import contradicts existing bindings or source references. Its transaction rolls back, even when
 * the transaction's block catches this exception.
 */
class LibraryImportConflictException(message: String) : Exception(message)
