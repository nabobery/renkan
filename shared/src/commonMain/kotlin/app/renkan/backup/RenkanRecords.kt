package app.renkan.backup

import app.renkan.library.storage.BackupRow
import app.renkan.library.storage.BackupTable
import app.renkan.library.storage.BackupTable.*
import app.renkan.library.storage.BackupType
import app.renkan.library.storage.ImportFormat
import app.renkan.library.storage.ImportGroup
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PublicationDate
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode

internal fun validateRows(rows: List<BackupRow>) {
    val records = RecordIndex()
    rows.forEach { records.add(it) }
    records.finish()
}

private class RecordIndex {
    private val byKind = BackupTable.entries.associateWith { mutableMapOf<Any, BackupRow>() }
    private val revisions = mutableSetOf<Pair<Any?, Any?>>()
    private val ordinals = mutableMapOf<Any?, Int>()
    private val sources = mutableSetOf<Pair<Any?, Any?>>()
    private val categoryNames = mutableSetOf<String>()
    private val listed = mutableSetOf<Pair<Any?, Any?>>()
    private val imported = mutableSetOf<Pair<Any?, Any?>>()
    private val searches = mutableSetOf<Pair<Any?, Any?>>()
    private var lastSequence = 0L

    private fun find(kind: BackupTable, key: Any?): BackupRow = byKind.getValue(kind)[key] ?: throw InvalidCopy()

    fun add(row: BackupRow) = with(row) {
        validateFields()
        val key = when (kind) {
            Completion, Membership, RemoteGroup, ImportedSource, ReceiptGroup, Filter -> values[0] to values[1]
            ImportedText, ReceiptCount, FilterStep -> Triple(values[0], values[1], values[2])
            ImportedMembership -> values[1] to values[2]
            Commit -> get("attempt_id")
            else -> values.first()
        } ?: throw InvalidCopy()
        valid(byKind.getValue(kind).put(key, row) == null)
        when (kind) {
            Series -> valid(text("title").isNotBlank())
            Edition -> find(Series, get("series_id"))
            Chapter -> find(Edition, get("edition_id"))
            Revision -> {
                find(Chapter, get("chapter_id"))
                valid(revisions.add(get("chapter_id") to get("revision")))
                if (get("publication_date") != null) {
                    try {
                        PublicationDate.parse(text("publication_date"))
                    } catch (_: IllegalArgumentException) {
                        throw InvalidCopy()
                    }
                }
            }
            Page -> {
                val revision = get("manifest_revision_id")
                find(Revision, revision)
                val ordinal = ordinals[revision] ?: 0
                valid(number("ordinal") == ordinal.toLong())
                ordinals[revision] = ordinal + 1
                if (get("source_ordinal") != null) valid(sources.add(revision to get("source_ordinal")))
                validatePage()
            }
            Progress, Completion -> {
                val chapter = get("chapter_id")
                find(Chapter, chapter)
                val revision = get("manifest_revision_id")
                if (revision != null) valid(find(Revision, revision)["chapter_id"] == chapter)
                if (kind == Progress) validateProgress() else {
                    val progress = byKind.getValue(Progress)[chapter]
                    valid(number("generation") <= (progress?.number("generation") ?: 0L))
                }
            }
            Bookmark, History -> find(Chapter, get("chapter_id"))
            Category -> {
                val name = text("name")
                valid(name.isNotBlank() && name.trim() == name)
                valid(categoryNames.add(name.map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")))
            }
            Membership -> {
                find(Category, get("category_id"))
                find(Edition, get("edition_id"))
            }
            RemoteEdition -> find(Edition, get("edition_id"))
            RemoteChapter, BackupTable.ImportedChapter -> {
                val edition = get("edition_id")
                valid(find(Chapter, get("chapter_id"))["edition_id"] == edition)
                if (kind == RemoteChapter) {
                    find(RemoteEdition, edition)
                    valid(get("name") != "")
                    if (get("listed") == 1L) valid(listed.add(edition to get("position")))
                } else {
                    find(ImportedEdition, edition)
                    valid(imported.add(edition to get("position")))
                    valid(get("read_duration_ms") == null || get("read_at") != null)
                }
            }
            RemoteGroup -> {
                find(RemoteChapter, get("chapter_id"))
                valid(text("name").isNotEmpty())
            }
            Collection -> valid(ImportFormat.entries.any { it.code == get("format") })
            ImportedSource -> {
                find(Collection, get("collection_id"))
                valid(get("label") != "" && (get("shown_label") == null || get("shown_label") == get("label")))
            }
            ImportedEdition, ImportedSearch -> {
                find(ImportedSource, get("collection_id") to get("origin"))
                if (kind == ImportedEdition) find(Edition, get("edition_id")) else valid(text("name").isNotEmpty())
            }
            ImportedText -> {
                find(ImportedEdition, get("edition_id"))
                valid(get("kind") == "genre" || get("kind") == "excluded_translator")
            }
            ImportedCategory -> {
                find(Collection, get("collection_id"))
                if (get("category_id") != null) find(Category, get("category_id"))
                valid(text("name").isNotEmpty())
            }
            ImportedMembership -> {
                valid(find(ImportedEdition, get("edition_id"))["collection_id"] == get("collection_id"))
                valid(find(ImportedCategory, get("imported_category_id"))["collection_id"] == get("collection_id"))
            }
            Receipt -> {
                find(Collection, get("collection_id"))
                val merge = get("mode") == "merge"
                valid(merge || get("mode") == "fresh")
                valid((get("merge_version") != null) == merge && (get("decision_sha256") != null) == merge)
                valid(get("app") != "")
            }
            ReceiptGroup -> {
                find(Receipt, get("attempt_id"))
                valid(ImportGroup.entries.any { it.code == get("name") })
            }
            ReceiptCount -> {
                find(Receipt, get("attempt_id"))
                valid(ImportRecord.entries.any { it.code == get("record") } && ImportOutcome.entries.any { it.code == get("outcome") })
            }
            Commit -> {
                find(Receipt, get("attempt_id"))
                valid(number("sequence") > lastSequence)
                lastSequence = number("sequence")
            }
            Search -> {
                valid(text("name").isNotEmpty() && text("name").trim(' ') == get("name"))
                valid(searches.add(get("origin") to get("name")))
            }
            Filter -> {
                find(Search, get("search_id"))
                validateFilter()
            }
            FilterStep -> {
                find(Filter, get("search_id") to get("position"))
                valid(number("among") > number("earlier"))
            }
        }
        Unit
    }

    private fun BackupRow.validateProgress() {
        val revision = get("manifest_revision_id")
        val place = get("page_id") != null
        valid(place == (get("page_offset") != null))
        valid(place == (get("mode") != null) && place == (get("direction") != null))
        valid((get("furthest_page_id") != null) == (get("furthest_offset") != null))
        if (place) {
            valid(ReadingMode.entries.any { it.code == get("mode") })
            valid(ReadingDirection.entries.any { it.code == get("direction") })
            valid(find(Page, get("page_id"))["manifest_revision_id"] == revision)
        }
        if (get("furthest_page_id") != null) valid(find(Page, get("furthest_page_id"))["manifest_revision_id"] == revision)
    }

    fun finish() {
        valid(ordinals.size == byKind.getValue(Revision).size)
        valid(byKind.getValue(Receipt).keys.toList() == byKind.getValue(Commit).keys.toList())
    }
}

private fun BackupRow.text(name: String) = get(name) as String
private fun BackupRow.number(name: String) = get(name) as Long

private fun BackupRow.validateFields() {
    valid(values.size == kind.columns.size)
    kind.columns.forEachIndexed { i, field ->
        val value = values[i]
        if (value == null) {
            valid(field.nullable)
            return@forEachIndexed
        }
        when (field.type) {
            BackupType.Text -> {
                val text = value as? String ?: throw InvalidCopy()
                if (field.name == "id" || field.name.endsWith("_id")) valid(text.isNotEmpty() && '\u0000' !in text)
                when (kind) {
                    ImportedSource, ImportedCategory, ImportedSearch, ImportedEdition, ImportedText, BackupTable.ImportedChapter, Receipt ->
                        valid('\u0000' !in text)
                    else -> Unit
                }
                if (field.name.endsWith("_sha256")) valid(text.length == 64 && text.all { it in '0'..'9' || it in 'a'..'f' })
            }
            BackupType.Real -> valid(value is Double && value >= 0 && value < 1)
            BackupType.Integer -> {
                val n = value as? Long ?: throw InvalidCopy()
                when (field.name) {
                    "favorite", "hidden", "added", "listed", "in_library", "has_details", "read", "bookmarked", "source_written", "ascending" ->
                        valid(n in 0L..1L)
                    "generation" -> valid(n >= 0)
                    "byte_count", "sequence" -> valid(n > 0)
                    "revision", "width", "height", "count", "adapter_version", "merge_version", "among" -> valid(n in 1L..Int.MAX_VALUE)
                    "position", "depth", "earlier", "number", "ordinal", "source_ordinal" -> valid(n in 0L..Int.MAX_VALUE)
                    "orientation" -> valid(n in 1L..8L)
                    "number_bits", "status", "legacy_viewer", "viewer_flags", "chapter_flags", "update_strategy" ->
                        valid(n in Int.MIN_VALUE.toLong()..Int.MAX_VALUE)
                }
            }
        }
    }
}

private fun BackupRow.validatePage() {
    valid(text("entry_name").isNotEmpty())
    val size = get("width") != null
    valid(size == (get("height") != null) && size == (get("byte_count") != null))
    if (size) valid(get("content_sha256") != null && get("failure") == null)
    if (get("orientation") != null) valid(size)
    if (get("failure") != null) valid(PageFailure.entries.any { it.code == get("failure") })
}

private fun BackupRow.validateFilter() {
    val type = get("kind")
    valid(type in setOf("option", "text", "toggle", "include", "sort"))
    val choice = type == "option" || type == "sort"
    valid((get("label") != null) == (choice || type == "text"))
    valid((get("number") == null) == (type == "text"))
    valid((get("among") != null) == choice && (get("ascending") != null) == (type == "sort"))
    if (choice) valid(number("among") > number("number"))
    if (type == "toggle") valid(number("number") <= 1)
    if (type == "include") valid(number("number") <= 2)
}
