package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.library.storage.ChapterImportOutcome.Created
import app.renkan.library.storage.ChapterImportOutcome.Revised
import app.renkan.library.storage.ChapterImportOutcome.Unchanged
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal open class SqlLibraryReader(private val connection: SQLiteConnection) : LibraryReader {

    private var active = true

    fun end() {
        active = false
    }

    /** Throws when the transaction must not commit, even though its block returned. */
    open fun checkCommittable() {
        check(active) { "The transaction has ended." }
        check(connection.inTransaction()) { "SQLite has rolled back the transaction." }
    }

    override fun series(): List<SeriesRecord> =
        list("SELECT id, title, source_id, source_series_key FROM series ORDER BY rowid") {
            val source = it.textOrNull(2)?.let { sourceId -> SourceReference(sourceId, it.getText(3)) }
            SeriesRecord(SeriesId(it.getText(0)), it.getText(1), source)
        }

    override fun editions(seriesId: SeriesId): List<EditionRecord> =
        list("SELECT id, name FROM edition WHERE series_id = ? ORDER BY rowid", seriesId.value) {
            EditionRecord(EditionId(it.getText(0)), seriesId, it.textOrNull(1))
        }

    override fun chapters(editionId: EditionId): List<ChapterRecord> =
        list("SELECT id, number, translation FROM chapter WHERE edition_id = ? ORDER BY rowid", editionId.value) {
            ChapterRecord(ChapterId(it.getText(0)), editionId, it.textOrNull(1), it.textOrNull(2))
        }

    override fun manifestRevisions(chapterId: ChapterId): List<ManifestRevision> =
        list(
            "SELECT id, revision, publication_date FROM manifest_revision WHERE chapter_id = ? ORDER BY revision",
            chapterId.value,
        ) {
            Triple(ManifestRevisionId(it.getText(0)), it.getLong(1).toInt(), it.textOrNull(2)?.let(PublicationDate::parse))
        }.map { (id, revision, date) -> ManifestRevision(id, chapterId, revision, pages(id), date) }

    override fun localFileBindings(): List<LocalFileBinding> =
        list("SELECT $BINDING_COLUMNS FROM local_file_binding ORDER BY rowid") { it.toLocalFileBinding() }

    override fun localFileBinding(accessReference: String): LocalFileBinding? =
        list("SELECT $BINDING_COLUMNS FROM local_file_binding WHERE access_reference = ?", accessReference) {
            it.toLocalFileBinding()
        }.singleOrNull()

    override fun chapterBinding(chapterId: ChapterId): LocalFileBinding? =
        list("SELECT $BINDING_COLUMNS FROM local_file_binding WHERE chapter_id = ?", chapterId.value) {
            it.toLocalFileBinding()
        }.singleOrNull()

    private fun pages(revisionId: ManifestRevisionId): List<PageReference> =
        list(
            """
            SELECT id, ordinal, entry_name, source_ordinal, content_sha256, failure
            FROM page WHERE manifest_revision_id = ? ORDER BY ordinal
            """,
            revisionId.value,
        ) {
            PageReference(
                id = PageId(it.getText(0)),
                ordinal = it.getLong(1).toInt(),
                entryName = it.getText(2),
                sourceOrdinal = if (it.isNull(3)) null else it.getLong(3).toInt(),
                contentSha256 = it.textOrNull(4),
                failure = it.textOrNull(5)?.let(PageFailure::fromCode),
            )
        }

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        check(active) { "The transaction has ended." }
        return connection.prepare(sql).use { statement ->
            arguments.forEachIndexed { index, argument ->
                when (argument) {
                    null -> statement.bindNull(index + 1)
                    is String -> statement.bindText(index + 1, argument)
                    is Int -> statement.bindLong(index + 1, argument.toLong())
                    is Long -> statement.bindLong(index + 1, argument)
                    else -> error("Unsupported argument type ${argument::class}")
                }
            }
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    protected fun execute(sql: String, vararg arguments: Any?) {
        list(sql, *arguments) {}
    }

    private fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)

    private fun SQLiteStatement.toLocalFileBinding() = LocalFileBinding(
        id = FileBindingId(getText(0)),
        accessReference = getText(1),
        editionId = textOrNull(2)?.let(::EditionId),
        chapterId = textOrNull(3)?.let(::ChapterId),
        fileModifiedAt = if (isNull(4)) null else Instant.fromEpochMilliseconds(getLong(4)),
        grantReference = textOrNull(5),
        displayName = textOrNull(6),
        kind = textOrNull(7)?.let(ChapterKind::fromCode),
    )

    private companion object {
        const val BINDING_COLUMNS =
            "id, access_reference, edition_id, chapter_id, file_modified_at, grant_reference, display_name, kind"
    }
}

internal class SqlLibraryWriter(connection: SQLiteConnection) : SqlLibraryReader(connection), LibraryWriter {

    private var importFailure: Throwable? = null

    override fun checkCommittable() {
        importFailure?.let { throw it }
        super.checkCommittable()
    }

    override fun importEdition(edition: LocalEditionImport): EditionImportResult = poisonOnFailure {
        importSnapshot(edition.snapshot())
    }

    override fun importEdition(edition: LocalEditionImport, expectedRevisions: Map<String, ManifestRevisionId?>): EditionImportResult =
        poisonOnFailure {
            val snapshot = edition.snapshot()
            for (chapter in snapshot.chapters) {
                require(chapter.fileReference in expectedRevisions) { "No expected revision for ${chapter.fileReference}." }
                val current = localFileBinding(chapter.fileReference)?.chapterId?.let(::currentRevisionId)
                if (current != expectedRevisions[chapter.fileReference]) {
                    stale("${chapter.fileReference} changed in the library since it was compared.")
                }
            }
            importSnapshot(snapshot)
        }

    override fun relinkChapter(relink: ChapterRelink): ChapterImportResult = poisonOnFailure {
        val chapter = relink.chapter.copy(pages = relink.chapter.pages.toList())
        val binding = chapterBinding(relink.chapterId)
        if (binding == null || binding.accessReference != relink.expectedReference) {
            stale("The chapter is no longer bound to ${relink.expectedReference}.")
        }
        val current = manifestRevisions(relink.chapterId).last()
        if (current.id != relink.expectedRevision) stale("The chapter has a revision the caller did not compare.")
        if (chapter.fileReference != binding.accessReference && localFileBinding(chapter.fileReference) != null) {
            conflict("${chapter.fileReference} is already bound.")
        }
        val unchanged = current.hasContentOf(chapter)
        if (!unchanged && !relink.allowNewRevision) conflict("The pages differ from the chapter's current revision.")
        execute(
            """
            UPDATE local_file_binding
            SET access_reference = ?, file_modified_at = ?, grant_reference = ?, display_name = ?, kind = ?
            WHERE id = ?
            """,
            chapter.fileReference, chapter.fileModifiedAt?.toEpochMilliseconds(), chapter.grantReference,
            chapter.displayName, chapter.kind?.code, binding.id.value,
        )
        if (unchanged) {
            ChapterImportResult(relink.chapterId, current.id, Unchanged)
        } else {
            ChapterImportResult(relink.chapterId, insertManifest(relink.chapterId, current.revision + 1, chapter), Revised)
        }
    }

    /** Runs [block] and keeps the transaction from committing when it fails. */
    private inline fun <T> poisonOnFailure(block: () -> T): T {
        checkCommittable()
        return try {
            block()
        } catch (failure: Throwable) {
            importFailure = failure
            throw failure
        }
    }

    private fun importSnapshot(edition: LocalEditionImport): EditionImportResult {
        val containerBinding = edition.containerReference?.let(::localFileBinding)
        val chapterBindings = edition.chapters.map { localFileBinding(it.fileReference) }
        if (containerBinding != null && containerBinding.editionId == null) {
            conflict("${containerBinding.accessReference} is bound to a chapter, not an edition.")
        }
        chapterBindings.filterNotNull().firstOrNull { it.chapterId == null }?.let {
            conflict("${it.accessReference} is bound to an edition, not a chapter.")
        }
        val boundEditions = buildSet {
            containerBinding?.editionId?.let(::add)
            chapterBindings.forEach { binding -> binding?.chapterId?.let { add(editionOf(it)) } }
        }
        if (boundEditions.size > 1) conflict("The references belong to ${boundEditions.size} different editions.")

        val sourceSeries = edition.source?.let(::seriesWithSource)
        val boundEdition = boundEditions.singleOrNull()
        val seriesId: SeriesId
        val editionId: EditionId
        if (boundEdition != null) {
            seriesId = seriesOf(boundEdition)
            if (edition.source != null && sourceSeries != seriesId) {
                conflict("The references belong to a series with a different source reference.")
            }
            editionId = boundEdition
        } else {
            seriesId = sourceSeries ?: insertSeries(edition.seriesTitle, edition.source)
            editionId = EditionId(newId())
            execute("INSERT INTO edition (id, series_id, name) VALUES (?, ?, ?)", editionId.value, seriesId.value, edition.editionName)
        }
        if (edition.containerReference != null && containerBinding == null) {
            bind(edition.containerReference, editionId = editionId)
        }
        val chapters = edition.chapters.zip(chapterBindings) { chapter, binding ->
            importChapter(editionId, chapter, binding?.chapterId)
        }
        return EditionImportResult(seriesId, editionId, chapters)
    }

    private fun importChapter(editionId: EditionId, chapter: LocalChapterImport, knownChapter: ChapterId?): ChapterImportResult {
        if (knownChapter == null) {
            val chapterId = ChapterId(newId())
            execute(
                "INSERT INTO chapter (id, edition_id, number, translation) VALUES (?, ?, ?, ?)",
                chapterId.value, editionId.value, chapter.number, chapter.translation,
            )
            bind(
                chapter.fileReference,
                chapterId = chapterId,
                fileModifiedAt = chapter.fileModifiedAt,
                grant = chapter.grantReference,
                displayName = chapter.displayName,
                kind = chapter.kind,
            )
            return ChapterImportResult(chapterId, insertManifest(chapterId, 1, chapter), Created)
        }
        execute(
            """
            UPDATE local_file_binding
            SET file_modified_at = coalesce(?, file_modified_at), grant_reference = ?, display_name = ?, kind = ?
            WHERE access_reference = ?
            """,
            chapter.fileModifiedAt?.toEpochMilliseconds(), chapter.grantReference, chapter.displayName, chapter.kind?.code,
            chapter.fileReference,
        )
        val current = manifestRevisions(knownChapter).last()
        if (current.hasContentOf(chapter)) {
            return ChapterImportResult(knownChapter, current.id, Unchanged)
        }
        return ChapterImportResult(knownChapter, insertManifest(knownChapter, current.revision + 1, chapter), Revised)
    }

    private fun insertSeries(title: String, source: SourceReference?): SeriesId {
        val seriesId = SeriesId(newId())
        execute(
            "INSERT INTO series (id, title, source_id, source_series_key) VALUES (?, ?, ?, ?)",
            seriesId.value, title, source?.sourceId, source?.seriesKey,
        )
        return seriesId
    }

    private fun insertManifest(chapterId: ChapterId, revision: Int, chapter: LocalChapterImport): ManifestRevisionId {
        val revisionId = ManifestRevisionId(newId())
        execute(
            "INSERT INTO manifest_revision (id, chapter_id, revision, publication_date) VALUES (?, ?, ?, ?)",
            revisionId.value, chapterId.value, revision, chapter.publicationDate?.toString(),
        )
        chapter.pages.forEachIndexed { ordinal, page ->
            execute(
                """
                INSERT INTO page (id, manifest_revision_id, ordinal, entry_name, source_ordinal, content_sha256, failure)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                newId(), revisionId.value, ordinal, page.entryName, page.sourceOrdinal, page.contentSha256, page.failure?.code,
            )
        }
        return revisionId
    }

    private fun bind(
        accessReference: String,
        editionId: EditionId? = null,
        chapterId: ChapterId? = null,
        fileModifiedAt: Instant? = null,
        grant: String? = null,
        displayName: String? = null,
        kind: ChapterKind? = null,
    ) {
        execute(
            """
            INSERT INTO local_file_binding
                (id, access_reference, edition_id, chapter_id, file_modified_at, grant_reference, display_name, kind)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            newId(), accessReference, editionId?.value, chapterId?.value, fileModifiedAt?.toEpochMilliseconds(),
            grant, displayName, kind?.code,
        )
    }

    private fun currentRevisionId(chapterId: ChapterId): ManifestRevisionId =
        list("SELECT id FROM manifest_revision WHERE chapter_id = ? ORDER BY revision DESC LIMIT 1", chapterId.value) {
            ManifestRevisionId(it.getText(0))
        }.single()

    private fun editionOf(chapterId: ChapterId): EditionId =
        list("SELECT edition_id FROM chapter WHERE id = ?", chapterId.value) { EditionId(it.getText(0)) }.single()

    private fun seriesOf(editionId: EditionId): SeriesId =
        list("SELECT series_id FROM edition WHERE id = ?", editionId.value) { SeriesId(it.getText(0)) }.single()

    private fun seriesWithSource(source: SourceReference): SeriesId? =
        list(
            "SELECT id FROM series WHERE source_id = ? AND source_series_key = ?",
            source.sourceId, source.seriesKey,
        ) { SeriesId(it.getText(0)) }.singleOrNull()

    private fun conflict(message: String): Nothing {
        throw LibraryImportConflictException(message)
    }

    private fun stale(message: String): Nothing {
        throw LibraryStaleStateException(message)
    }

    private fun newId(): String = Uuid.random().toString()
}
