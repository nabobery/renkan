package app.renkan.library.storage

import app.renkan.activation.PackageApproval
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.SourceId
import kotlin.test.assertIs
import kotlin.time.Instant

/**
 * Two profiles of one configured source, another source, and imported titles whose source keys are
 * the decimal text of their IDs, so a source link can be found, refused and checked.
 */
internal object SourceLinkFixture {
    val at = Instant.fromEpochSeconds(10_000)
    val later = Instant.fromEpochSeconds(20_000)
    val last = Instant.fromEpochSeconds(30_000)

    private val signer = Sha256("ab".repeat(32))
    private const val PACKAGE = "app.example.linker"

    /** The source ID that imported titles name, which is stored as this text and no other. */
    val id = SourceId(6400)

    /** Another source of the same extension, which no imported title names. */
    val otherId = SourceId(6401)

    val server = SourceServer.parse("https://library.example")

    val series = "https://library.example/api/v1/series/S1"

    fun book(name: String) = "https://library.example/api/v1/books/$name"

    /** What the source lists now: [chapterKeys] in this order. */
    fun listing(
        chapterKeys: List<String>,
        seriesKey: String = series,
        title: String = "Listed title",
        editionKey: String? = null,
        editionName: String? = null,
    ) = RemoteEditionListing(
        seriesKey,
        title,
        chapterKeys.mapIndexed { position, key -> RemoteChapterListing(key, "Chapter ${position + 1}", (position + 1).toString()) },
        editionKey,
        editionName,
    )

    /** A title as a backup stated it, optionally outside the library, hidden, or without chapters. */
    fun title(
        seriesKey: String = series,
        sourceKey: String = id.value.toString(),
        added: Boolean = true,
        shown: String = "Imported title",
        chapters: List<ChapterRestore> = emptyList(),
        categories: Set<Int> = emptySet(),
        mustStayHidden: Boolean = false,
    ) = TitleRestore(ImportedTitleFacts(sourceKey, seriesKey, title = shown), shown, added, mustStayHidden, categories, chapters)

    /**
     * A chapter as a backup stated it, with [chapterKey]. The chapters of a title are listed in the
     * order they are given, which is the order the import stores them in.
     */
    fun chapter(
        chapterKey: String,
        translation: String? = null,
        reading: ImportedReadingFacts? = null,
        history: ImportedHistoryFacts? = null,
    ) = ImportFixture.chapter(chapterKey, translation = translation, reading = reading, history = history)

    /** What an import of [titles] stores, counted as the writer counts it. */
    fun counts(titles: List<TitleRestore>, categories: List<ImportedCategoryFacts> = emptyList()): ImportCounts {
        fun of(count: Int) = mapOf(ImportOutcome.Stored to count).filterValues { it != 0 }
        val chapters = titles.flatMap { it.chapters }
        return mapOf(
            ImportRecord.Title to titles.count { it.added },
            ImportRecord.Nonmember to titles.count { !it.added },
            ImportRecord.Chapter to chapters.size,
            ImportRecord.Reading to chapters.count { it.facts.reading?.let { reading -> reading.isBookmarked == true || reading.isClaim } == true },
            ImportRecord.History to chapters.count { it.facts.history != null },
            ImportRecord.Category to categories.size,
            ImportRecord.Assignment to titles.sumOf { it.categories.size },
        ).mapValues { (_, count) -> of(count) }.filterValues { it.isNotEmpty() }
    }

    /** Stores [titles] as a first import, so their collection is the first the library knows. */
    suspend fun restore(
        path: String,
        titles: List<TitleRestore>,
        categories: List<ImportedCategoryFacts> = emptyList(),
        attempt: String = "link",
    ): Map<String, EditionId> {
        withLibrary(path) { db ->
            db.write {
                it.imports.restoreFresh(
                    ImportFixture.attempt(attempt),
                    FreshRestore(emptyMap(), categories, titles.asSequence(), counts(titles, categories)),
                    at,
                )
            }
        }
        return editionsBySeries(path)
    }

    /** The edition of each imported title, by the series key the backup gave it. */
    suspend fun editionsBySeries(path: String, collection: ImportCollectionId = ImportFixture.collection): Map<String, EditionId> {
        val titles = withLibrary(path) { db ->
            db.read { reader -> reader.series().flatMap { series -> reader.editions(series.id) }.mapNotNull { reader.imports.title(it.id) } }
        }
        return titles.filter { it.collection == collection }.associate { it.facts.seriesKey to it.editionId }
    }

    /** Adds [count] sources of one approved extension: as many profiles of [id], then [otherId]. */
    suspend fun addSources(path: String, profiles: Int = 2): List<SourceInstanceId> = withLibrary(path) { db ->
        db.write { writer ->
            val origin = writer.linkerOrigin()
            (1..profiles).map { index ->
                writer.remote.addSource(
                    SourceConfiguration(PACKAGE, id, server, if (index == 1) SourceProfileId.Default else SourceProfileId.random()),
                    origin,
                    SourceLabels("Linker"),
                )
            } + writer.remote.addSource(SourceConfiguration(PACKAGE, otherId, server, SourceProfileId.Default), origin, SourceLabels("Linker"))
        }
    }

    /** A repository that lists the extension, approved from it, so its sources can be set up. */
    private fun LibraryWriter.linkerOrigin(): SourceOrigin {
        val repository = catalog.addRepository("https://one.example/index.pb")
        val index = CatalogFixtures.store(
            listOf(extension(PACKAGE, listOf(source(SourceLinkFixture.id.value), source(otherId.value)), versionCode = 1)),
            signingKey = signer.hex,
        )
        catalog.activateCatalog(catalog.beginRefresh(repository), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog, at)
        val version = PackageApproval(repository, PACKAGE, signer, 1, Sha256("1".padStart(64, '0')))
        activation.startProbe(version, checkNotNull(catalog.repository(repository)).snapshot)
        activation.activate(version)
        return SourceOrigin(repository, signer)
    }

    /** The write of a person who confirmed the counts the library gives for [listing] now. */
    fun LibraryReader.linkWrite(
        ticket: SourceTicket,
        editionId: EditionId,
        collection: ImportCollectionId,
        listing: RemoteEditionListing,
        hiddenCategory: CategoryId? = null,
        at: Instant = later,
    ) = SourceLinkWrite(
        ticket, editionId, collection, listing, sourceLinkCounts(imports.chapters(editionId).map { it.facts.key }, listing), hiddenCategory, at,
    )

    suspend fun ticket(path: String, source: SourceInstanceId): SourceTicket =
        withLibrary(path) { db -> db.read { it.remote.sourceTicket(source) } }

    /**
     * A second collection with one title, stored as a merge would leave it, outside the library and
     * with [chapters] keys. Its first receipt makes it the collection numbered after the first.
     */
    fun addSecondCollection(
        path: String,
        seriesKey: String = series,
        chapterKeys: List<String> = listOf(book("B1")),
        sourceKey: String = id.value.toString(),
        hidden: Boolean = false,
        attempt: String = "second",
        collection: String = "second",
    ) {
        val id = "second-edition"
        val statements = mutableListOf(
            "INSERT INTO import_collection (id, format) VALUES ('$collection', 'android')",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('$collection', '$sourceKey')",
            "INSERT INTO series (id, title) VALUES ('second-series', 'Second title')",
            "INSERT INTO edition (id, series_id) VALUES ('$id', 'second-series')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) " +
                "VALUES ('$id', '$collection', '$sourceKey', '$seriesKey', 0)",
            "INSERT INTO import_receipt (attempt_id, collection_id, content_sha256, adapter_version, app, applied_at) " +
                "VALUES ('$attempt', '$collection', '${"b".repeat(64)}', 1, NULL, ${later.toEpochMilliseconds()})",
            "INSERT INTO import_commit (sequence, attempt_id) SELECT ifnull(max(sequence), 0) + 1, '$attempt' FROM import_commit",
        )
        chapterKeys.forEachIndexed { position, key ->
            statements += "INSERT INTO chapter (id, edition_id) VALUES ('$id-ch$position', '$id')"
            statements += "INSERT INTO imported_chapter (chapter_id, edition_id, chapter_key, position, generation) " +
                "VALUES ('$id-ch$position', '$id', '$key', $position, 0)"
        }
        if (hidden) {
            statements += "INSERT INTO category (id, name, hidden) VALUES ('second-hidden', 'Second private', 1)"
            statements += "INSERT INTO edition_category (edition_id, category_id) VALUES ('$id', 'second-hidden')"
        }
        rawExecute(path, *statements.toTypedArray())
    }

    /**
     * An edition of [source] called `owner` that holds the series key, in the state named: a member,
     * only read, removed or hidden, or under another edition key.
     */
    fun seedOwner(path: String, source: SourceInstanceId, state: String) {
        rawExecute(
            path,
            "INSERT INTO series (id, title) VALUES ('owner-series', 'Other title') ON CONFLICT DO NOTHING",
            "INSERT INTO edition (id, series_id) VALUES ('owner', 'owner-series') ON CONFLICT DO NOTHING",
            "INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added) " +
                "VALUES ('owner', '${source.value}', '$series', ${if (state == "another edition key") "'color'" else "NULL"}, 0, 1) " +
                "ON CONFLICT (edition_id) DO UPDATE SET added = 1, edition_key = excluded.edition_key",
            "UPDATE edition SET removed_at = NULL WHERE id = 'owner'",
            "DELETE FROM edition_category WHERE edition_id = 'owner'",
        )
        when (state) {
            "only read" -> rawExecute(path, "UPDATE remote_edition SET added = 0 WHERE edition_id = 'owner'")
            "removed" -> rawExecute(path, "UPDATE edition SET removed_at = 1 WHERE id = 'owner'")
            "hidden" -> rawExecute(
                path,
                "INSERT INTO category (id, name, hidden) VALUES ('owner-private', 'Owner private', 1) ON CONFLICT DO NOTHING",
                "INSERT INTO edition_category (edition_id, category_id) VALUES ('owner', 'owner-private')",
            )
        }
    }

    /** Every row a link could write, to show that a refused one stored nothing. */
    fun snapshot(path: String): List<String> = withRawConnection(path) { connection ->
        listOf(
            "import_collection", "imported_source", "imported_edition", "imported_edition_text", "imported_chapter", "imported_category",
            "imported_edition_category", "edition", "edition_category", "category", "series", "chapter", "reading_progress",
            "chapter_completion", "chapter_bookmark", "reading_history", "manifest_revision", "page", "local_file_binding",
            "source_instance", "remote_edition", "remote_chapter", "remote_chapter_group", "import_receipt", "import_commit",
        ).flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table|$it" } }
    }

    /** What a source and an import say about the library for [editionId], as `remote|imported`. */
    fun membership(path: String, editionId: EditionId): String = withRawConnection(path) { connection ->
        connection.rows(
            """
            SELECT ifnull(m.added, 'none'), ifnull(i.added, 'none') FROM edition e
            LEFT JOIN remote_edition m ON m.edition_id = e.id LEFT JOIN imported_edition i ON i.edition_id = e.id
            WHERE e.id = '${editionId.value}'
            """,
        ).single()
    }

    fun removedAt(path: String, editionId: EditionId): String? = withRawConnection(path) { connection ->
        connection.rows("SELECT ifnull(removed_at, 'NULL') FROM edition WHERE id = '${editionId.value}'").single()
    }
}
