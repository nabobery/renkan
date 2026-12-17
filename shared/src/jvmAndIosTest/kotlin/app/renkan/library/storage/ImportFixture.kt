package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.library.storage.ImportOutcome.Stored
import kotlin.time.Instant

/** A small import with every kind of record a backup can add, and text and numbers that are easily damaged. */
object ImportFixture {
    val at = Instant.fromEpochMilliseconds(1_700_000_000_123)
    val collection = ImportCollectionId("library-1")

    fun attempt(
        id: String = "attempt-1",
        collection: ImportCollectionId = this.collection,
        sha256: String = "a".repeat(64),
        adapterVersion: Int = 1,
        app: String? = null,
        groups: Set<ImportGroup> = ImportGroup.entries.toSet(),
    ) = ImportAttempt(ImportAttemptId(id), collection, ImportFormat.Android, Sha256(sha256), adapterVersion, app, groups)

    fun chapter(
        key: String,
        order: Long? = null,
        translation: String? = null,
        shownNumber: String? = null,
        number: Float? = null,
        reading: ImportedReadingFacts? = null,
        history: ImportedHistoryFacts? = null,
    ) = ChapterRestore(
        ImportedChapterFacts(key, name = "Name of $key", translation = translation, number = number, order = order, reading = reading, history = history),
        shownNumber, shownTranslation = translation?.ifBlank { null },
    )

    fun title(
        key: String,
        source: String = "7",
        added: Boolean = true,
        mustStayHidden: Boolean = false,
        categories: Set<Int> = emptySet(),
        chapters: List<ChapterRestore> = emptyList(),
    ) = TitleRestore(ImportedTitleFacts(source, key, title = "Same title"), "Same title", added, mustStayHidden, categories, chapters)

    /** A NaN with more bits set than the usual one, which a conversion would lose. */
    val damagedNumber = Float.fromBits(0x7FC0_1234)

    val open = ImportedCategoryFacts(" Reading ", order = 2, id = 5, flags = 64, isHidden = null)
    val hidden = ImportedCategoryFacts("Private", order = 1, id = null, flags = 0, isHidden = true)
    val unused = ImportedCategoryFacts("Unused", order = null, id = null, flags = null, isHidden = false)

    val detailed = TitleRestore(
        facts = ImportedTitleFacts(
            sourceKey = "-9223372036854775808",
            seriesKey = " /漫画?a=1&b=📖 ",
            isInLibrary = true,
            title = "",
            artist = "Artist",
            author = null,
            description = "First line\nSecond line",
            genres = listOf("Drama", "", "Drama"),
            status = -1,
            notes = "A note",
            addedAtMilliseconds = -5,
            membershipChangedAtSeconds = 0,
            changedAtSeconds = Long.MAX_VALUE,
            legacyViewer = 0,
            viewerFlags = Int.MIN_VALUE,
            chapterFlags = 3,
            updateStrategy = 1,
            excludedTranslators = listOf("B", "A"),
            hasDetails = false,
        ),
        shownTitle = "Untitled",
        added = true,
        mustStayHidden = false,
        categories = setOf(0),
        chapters = listOf(
            chapter("/4", order = -1),
            chapter("/2a", order = 0, translation = "A", shownNumber = "42.5", number = 42.5f, reading = ImportedReadingFacts(isRead = true, isBookmarked = true, lastPage = 0)),
            chapter("/1", order = 1, number = damagedNumber, reading = ImportedReadingFacts(isRead = false, lastPage = -3), history = ImportedHistoryFacts(1_600_000_000_000, 0)),
            chapter("/2b", order = null, translation = "B", shownNumber = "42.5", number = -0f, reading = ImportedReadingFacts(lastPage = 4_000_000_000), history = ImportedHistoryFacts(-1, null)),
            chapter("/3", order = 0, translation = ""),
        ),
    )

    /** Hidden there, and kept only for its reading. */
    val hiddenNonmember = title(
        "/same", "0", added = false, mustStayHidden = true, categories = setOf(1, 0),
        chapters = listOf(chapter("/1", reading = ImportedReadingFacts(isBookmarked = true))),
    )

    val titles = listOf(detailed, hiddenNonmember, title("/same", "7"), title("/same", "8"))

    val counts: ImportCounts = mapOf(
        ImportRecord.Title to mapOf(Stored to 3),
        ImportRecord.Nonmember to mapOf(Stored to 1, ImportOutcome.NoReadingSelected to 2),
        ImportRecord.TitleField to mapOf(ImportOutcome.Unstorable to 1),
        ImportRecord.Chapter to mapOf(Stored to 6),
        ImportRecord.Category to mapOf(Stored to 3),
        ImportRecord.Assignment to mapOf(Stored to 3, ImportOutcome.Repeated to 1),
        ImportRecord.Reading to mapOf(Stored to 3),
        ImportRecord.History to mapOf(Stored to 2, ImportOutcome.UnknownTime to 4),
        ImportRecord.Tracker to mapOf(ImportOutcome.Unsupported to 7),
    )

    fun restore(
        titles: List<TitleRestore> = this.titles,
        counts: ImportCounts = this.counts,
        categories: List<ImportedCategoryFacts> = listOf(open, hidden, unused),
        sourceLabels: Map<String, String> = mapOf("-9223372036854775808" to "Site ä", "99" to "Not used"),
    ) = FreshRestore(sourceLabels, categories, titles.asSequence(), counts)
}

private val importTables = listOf(
    "import_collection", "imported_source", "imported_edition", "imported_edition_text", "imported_chapter", "imported_category",
    "imported_edition_category", "imported_saved_search", "import_receipt", "import_receipt_group", "import_receipt_count", "import_commit",
)

/** Every row that an import can write or must leave alone, with its ID. */
fun libraryRows(path: String): List<String> = withRawConnection(path) { connection ->
    val tables = importTables + listOf(
        "series", "edition", "chapter", "category", "edition_category", "chapter_bookmark", "reading_progress", "reading_history", "chapter_completion",
        "manifest_revision", "page", "local_file_binding", "source_instance", "remote_edition", "remote_chapter", "saved_search", "saved_search_filter", "saved_search_filter_step", "source_repository",
    )
    tables.flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table|$it" } }
}
