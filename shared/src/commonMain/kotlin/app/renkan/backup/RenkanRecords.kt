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
import kotlin.random.Random

internal fun validateRows(rows: List<BackupRow>) {
    val checker = RowChecker()
    rows.forEach(checker::add)
    checker.finish()
}

/**
 * Checks rows one at a time against the rows before them, so that a copy can be checked while it streams. It keeps
 * only what later rows can refer to: each identity, as two numbers when it is a lowercase UUID, and the position of
 * the row it refers to, and other identities as text. Category and saved-search names are kept only as 128-bit
 * fingerprints. Its memory grows with the number of rows, by up to about a hundred bytes for each page. It calls
 * [active] from time to time while a table grows, so that the caller can stop it there.
 */
internal class RowChecker(active: () -> Unit = {}) {
    private val series = Ids(active)
    private val editions = Ids(active)
    private val chapters = Ids(active)
    private val revisions = Ids(active)
    private val pages = Ids(active)
    private val categories = Ids(active)
    private val collections = Ids(active)
    private val importedCategories = Ids(active)
    private val receipts = Ids(active)
    private val importedSearches = Ids(active)
    private val searches = Ids(active)

    private val chapterEdition = IntList()
    private val revisionChapter = IntList()
    private val revisionPages = IntList()
    private val pageRevision = IntList()
    private val importedCategoryCollection = IntList()
    private val progressGeneration = LongList()
    private var revisionsWithPages = 0
    private var commits = 0
    private var filterCount = 0
    private var lastSequence = 0L

    private val revisionNumbers = Pairs(active = active)
    private val sourceOrdinals = Pairs(active = active)
    private val progress = Pairs(active = active)
    private val completions = Pairs(active = active)
    private val bookmarks = Pairs(active = active)
    private val histories = Pairs(active = active)
    private val memberships = Pairs(active = active)
    private val remoteEditions = Pairs(active = active)
    private val remoteChapters = Pairs(active = active)
    private val listed = Pairs(active = active)
    private val remoteGroups = Pairs(active = active)
    private val importedSources = Pairs(active = active)
    private val importedEditions = Pairs(active = active)
    private val importedChapters = Pairs(active = active)
    private val importedPositions = Pairs(active = active)
    private val importedTexts = Pairs(active = active)
    private val importedMemberships = Pairs(active = active)
    private val receiptGroups = Pairs(active = active)
    private val receiptCounts = Pairs(active = active)
    private val filters = Pairs(active = active)
    private val filterSteps = Pairs(active = active)
    private val categoryNames = Pairs(active = active)
    private val searchNames = Pairs(active = active)
    private val nameBits = LongArray(2)

    fun add(row: BackupRow) = with(row) {
        validateFields()
        when (kind) {
            Series -> {
                series.add(text("id"))
                valid(text("title").isNotBlank())
            }
            Edition -> {
                editions.add(text("id"))
                series.find(get("series_id"))
            }
            Chapter -> {
                chapters.add(text("id"))
                chapterEdition.add(editions.find(get("edition_id")))
            }
            Revision -> {
                revisions.add(text("id"))
                val chapter = chapters.find(get("chapter_id"))
                revisionChapter.add(chapter)
                revisionPages.add(0)
                valid(revisionNumbers.add(chapter.toLong(), number("revision")))
                if (get("publication_date") != null) {
                    try {
                        PublicationDate.parse(text("publication_date"))
                    } catch (_: IllegalArgumentException) {
                        throw InvalidCopy()
                    }
                }
            }
            Page -> {
                pages.add(text("id"))
                val revision = revisions.find(get("manifest_revision_id"))
                val ordinal = revisionPages[revision]
                valid(number("ordinal") == ordinal.toLong())
                if (ordinal == 0) revisionsWithPages++
                revisionPages[revision] = ordinal + 1
                if (get("source_ordinal") != null) valid(sourceOrdinals.add(revision.toLong(), number("source_ordinal")))
                pageRevision.add(revision)
                validatePage()
            }
            Progress -> {
                val chapter = chapters.find(get("chapter_id"))
                valid(progress.put(chapter.toLong(), 0, progressGeneration.size))
                progressGeneration.add(number("generation"))
                validateProgress(revisionOf(chapter))
            }
            Completion -> {
                val chapter = chapters.find(get("chapter_id"))
                val generation = number("generation")
                valid(completions.add(chapter.toLong(), generation))
                revisionOf(chapter)
                val current = progress[chapter.toLong(), 0]
                valid(generation <= if (current < 0) 0L else progressGeneration[current])
            }
            Bookmark -> valid(bookmarks.add(chapters.find(get("chapter_id")).toLong(), 0))
            History -> valid(histories.add(chapters.find(get("chapter_id")).toLong(), 0))
            Category -> {
                categories.add(text("id"))
                val name = text("name")
                valid(name.isNotBlank() && name.trim() == name)
                fingerprint(name, nameBits, asciiCaseFolded = true)
                valid(categoryNames.add(nameBits[0], nameBits[1]))
            }
            Membership -> {
                val edition = editions.find(get("edition_id"))
                valid(memberships.add(edition.toLong(), categories.find(get("category_id")).toLong()))
            }
            RemoteEdition -> valid(remoteEditions.add(editions.find(get("edition_id")).toLong(), 0))
            RemoteChapter, BackupTable.ImportedChapter -> {
                val chapter = chapters.find(get("chapter_id"))
                val edition = editions.find(get("edition_id"))
                valid(chapterEdition[chapter] == edition)
                if (kind == RemoteChapter) {
                    valid(remoteChapters.add(chapter.toLong(), 0))
                    valid(remoteEditions.contains(edition.toLong(), 0))
                    valid(get("name") != "")
                    if (get("listed") == 1L) valid(listed.add(edition.toLong(), number("position")))
                } else {
                    valid(importedChapters.add(chapter.toLong(), 0))
                    valid(importedEditions.contains(edition.toLong(), 0))
                    valid(importedPositions.add(edition.toLong(), number("position")))
                    valid(get("read_duration_ms") == null || get("read_at") != null)
                }
            }
            RemoteGroup -> {
                val chapter = chapters.find(get("chapter_id"))
                valid(remoteChapters.contains(chapter.toLong(), 0))
                valid(remoteGroups.add(chapter.toLong(), number("position")))
                valid(text("name").isNotEmpty())
            }
            Collection -> {
                collections.add(text("id"))
                valid(ImportFormat.entries.any { it.code == get("format") })
            }
            ImportedSource -> {
                val collection = collections.find(get("collection_id"))
                valid(importedSources.add(collection.toLong(), number("origin")))
                valid(get("label") != "" && (get("shown_label") == null || get("shown_label") == get("label")))
            }
            ImportedEdition, ImportedSearch -> {
                val collection = collections.find(get("collection_id"))
                valid(importedSources.contains(collection.toLong(), number("origin")))
                if (kind == ImportedEdition) {
                    valid(importedEditions.put(editions.find(get("edition_id")).toLong(), 0, collection))
                } else {
                    importedSearches.add(text("id"))
                    valid(text("name").isNotEmpty())
                }
            }
            ImportedText -> {
                val edition = editions.find(get("edition_id"))
                valid(importedEditions.contains(edition.toLong(), 0))
                val textKind = when (get("kind")) {
                    "genre" -> 0L
                    "excluded_translator" -> 1L
                    else -> throw InvalidCopy()
                }
                valid(importedTexts.add(edition.toLong(), number("position") * 2 + textKind))
            }
            ImportedCategory -> {
                importedCategories.add(text("id"))
                importedCategoryCollection.add(collections.find(get("collection_id")))
                if (get("category_id") != null) categories.find(get("category_id"))
                valid(text("name").isNotEmpty())
            }
            ImportedMembership -> {
                val collection = collections.find(get("collection_id"))
                val edition = editions.find(get("edition_id"))
                val category = importedCategories.find(get("imported_category_id"))
                valid(importedEditions[edition.toLong(), 0] == collection && importedCategoryCollection[category] == collection)
                valid(importedMemberships.add(edition.toLong(), category.toLong()))
            }
            Receipt -> {
                receipts.add(text("attempt_id"))
                collections.find(get("collection_id"))
                val merge = get("mode") == "merge"
                valid(merge || get("mode") == "fresh")
                valid((get("merge_version") != null) == merge && (get("decision_sha256") != null) == merge)
                valid(get("app") != "")
            }
            ReceiptGroup -> {
                val receipt = receipts.find(get("attempt_id"))
                val group = ImportGroup.entries.indexOfFirst { it.code == get("name") }
                valid(group >= 0 && receiptGroups.add(receipt.toLong(), group.toLong()))
            }
            ReceiptCount -> {
                val receipt = receipts.find(get("attempt_id"))
                val record = ImportRecord.entries.indexOfFirst { it.code == get("record") }
                val outcome = ImportOutcome.entries.indexOfFirst { it.code == get("outcome") }
                valid(record >= 0 && outcome >= 0)
                valid(receiptCounts.add(receipt.toLong(), (record.toLong() shl 32) or outcome.toLong()))
            }
            Commit -> {
                valid(receipts.find(get("attempt_id")) == commits)
                commits++
                valid(number("sequence") > lastSequence)
                lastSequence = number("sequence")
            }
            Search -> {
                searches.add(text("id"))
                valid(text("name").isNotEmpty() && text("name").trim(' ') == get("name"))
                fingerprint("${number("origin")}:" + text("name"), nameBits)
                valid(searchNames.add(nameBits[0], nameBits[1]))
            }
            Filter -> {
                val search = searches.find(get("search_id"))
                valid(filters.put(search.toLong(), number("position"), filterCount++))
                validateFilter()
            }
            FilterStep -> {
                val filter = filters[searches.find(get("search_id")).toLong(), number("position")]
                valid(filter >= 0 && filterSteps.add(filter.toLong(), number("depth")))
                valid(number("among") > number("earlier"))
            }
        }
        Unit
    }

    /** The revision a reading row names, which must belong to its [chapter], or -1 when it names none. */
    private fun BackupRow.revisionOf(chapter: Int): Int {
        val id = get("manifest_revision_id") ?: return -1
        return revisions.find(id).also { valid(revisionChapter[it] == chapter) }
    }

    private fun BackupRow.validateProgress(revision: Int) {
        val place = get("page_id") != null
        valid(place == (get("page_offset") != null))
        valid(place == (get("mode") != null) && place == (get("direction") != null))
        valid((get("furthest_page_id") != null) == (get("furthest_offset") != null))
        if (place) {
            valid(ReadingMode.entries.any { it.code == get("mode") })
            valid(ReadingDirection.entries.any { it.code == get("direction") })
            valid(pageRevision[pages.find(get("page_id"))] == revision)
        }
        if (get("furthest_page_id") != null) valid(pageRevision[pages.find(get("furthest_page_id"))] == revision)
    }

    fun finish() {
        valid(revisionsWithPages == revisions.size)
        valid(commits == receipts.size)
    }
}

/** Identities of one kind, each with the position of its row among the rows of that kind. */
private class Ids(active: () -> Unit) {
    private val uuids = Pairs(active = active)
    private val others = HashMap<String, Int>()
    private val bits = LongArray(2)
    var size = 0
        private set

    fun add(id: String) {
        val added = if (uuid(id, bits)) uuids.put(bits[0], bits[1], size) else others.put(id, size) == null
        valid(added)
        size++
    }

    fun find(id: Any?): Int {
        val text = id as? String ?: throw InvalidCopy()
        val found = if (uuid(text, bits)) uuids[bits[0], bits[1]] else others[text] ?: -1
        valid(found >= 0)
        return found
    }
}

/** Reads a lowercase UUID into two numbers. Any other text, including the same UUID in capitals, stays text. */
private fun uuid(text: String, into: LongArray): Boolean {
    if (text.length != 36) return false
    var high = 0L
    var low = 0L
    var digits = 0
    for (i in 0 until 36) {
        val c = text[i]
        if (i == 8 || i == 13 || i == 18 || i == 23) {
            if (c != '-') return false
            continue
        }
        val value = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            else -> return false
        }
        if (digits++ < 16) high = (high shl 4) or value.toLong() else low = (low shl 4) or value.toLong()
    }
    into[0] = high
    into[1] = low
    return true
}

/**
 * Reads [text] into two numbers, so that a check for repeated names keeps neither the names nor their length. With
 * [asciiCaseFolded], A to Z count as a to z, as SQLite's NOCASE compares them. Two different names give the same
 * numbers about once in 2^128 pairs, and then the copy is refused rather than changed.
 */
private fun fingerprint(text: String, into: LongArray, asciiCaseFolded: Boolean = false) {
    var a = -0x61c8864680b583ebL xor text.length.toLong()
    var b = 0x5851f42d4c957f2dL - text.length
    for (char in text) {
        val c = (if (asciiCaseFolded && char in 'A'..'Z') char + ('a' - 'A') else char).code.toLong()
        val nextA = mixed((a xor c) * -0xae502812aa7333L + b)
        b = mixed((b + c) * -0x3b314601e57a13adL xor a)
        a = nextA
    }
    into[0] = mixed(a)
    into[1] = mixed(b xor a)
}

internal fun mixed(value: Long): Long {
    var h = (value xor (value ushr 33)) * -0xae502812aa7333L
    h = (h xor (h ushr 29)) * -0x3b314601e57a13adL
    return h xor (h ushr 32)
}

/** The most slots one lookup or insertion of [Pairs] visits before the copy is refused as invalid. */
private const val MAX_PROBES = 1 shl 12

/** How many slots [Pairs] moves while it grows between calls to its caller's cancellation check. */
private const val ACTIVE_EVERY = 1 shl 10

/**
 * An open-addressing map from two numbers to a nonnegative position. A set stores position 0. Each map mixes its keys
 * with its own random [seed], so that a copy can't choose identities that all land in one slot, and refuses a copy as
 * [InvalidCopy] when one operation would visit more than [MAX_PROBES] slots. Growing calls [active] every
 * [ACTIVE_EVERY] slots, so that a caller's cancellation stops it.
 */
internal class Pairs(private val seed: Long = Random.nextLong(), private val active: () -> Unit = {}) {
    private var first = LongArray(16)
    private var second = LongArray(16)
    private var values = IntArray(16) { -1 }
    private var size = 0

    operator fun get(a: Long, b: Long): Int {
        var i = slot(a, b, values.size)
        repeat(MAX_PROBES) {
            val value = values[i]
            if (value < 0 || first[i] == a && second[i] == b) return value
            i = (i + 1) and (values.size - 1)
        }
        throw InvalidCopy()
    }

    fun contains(a: Long, b: Long) = get(a, b) >= 0

    fun add(a: Long, b: Long) = put(a, b, 0)

    /** False, leaving the map unchanged, when it already holds [a] and [b]. */
    fun put(a: Long, b: Long, value: Int): Boolean {
        require(value >= 0)
        if ((size + 1) * 10L > values.size * 7L) grow()
        var i = slot(a, b, values.size)
        var probes = 0
        while (values[i] >= 0) {
            if (first[i] == a && second[i] == b) return false
            if (++probes == MAX_PROBES) throw InvalidCopy()
            i = (i + 1) and (values.size - 1)
        }
        first[i] = a
        second[i] = b
        values[i] = value
        size++
        return true
    }

    private fun grow() {
        val oldFirst = first
        val oldSecond = second
        val oldValues = values
        check(oldValues.size <= Int.MAX_VALUE / 2)
        val capacity = oldValues.size * 2
        first = LongArray(capacity)
        second = LongArray(capacity)
        values = IntArray(capacity) { -1 }
        for (j in oldValues.indices) {
            if ((j and (ACTIVE_EVERY - 1)) == 0) active()
            if (oldValues[j] < 0) continue
            var i = slot(oldFirst[j], oldSecond[j], capacity)
            var probes = 0
            while (values[i] >= 0) {
                if (++probes == MAX_PROBES) throw InvalidCopy()
                i = (i + 1) and (capacity - 1)
            }
            first[i] = oldFirst[j]
            second[i] = oldSecond[j]
            values[i] = oldValues[j]
        }
    }

    private fun slot(a: Long, b: Long, capacity: Int): Int {
        var h = mixed(a xor seed) + b
        h = (h xor (h ushr 33)) * -0xae502812aa7333L
        h = (h xor (h ushr 33)) * -0x3b314601e57a13adL
        return (h xor (h ushr 33)).toInt() and (capacity - 1)
    }
}

private fun grown(size: Int): Int {
    check(size <= Int.MAX_VALUE / 2)
    return size * 2
}

private class IntList {
    private var items = IntArray(16)
    var size = 0
        private set

    fun add(value: Int) {
        if (size == items.size) items = items.copyOf(grown(size))
        items[size++] = value
    }

    operator fun get(index: Int): Int {
        valid(index in 0 until size)
        return items[index]
    }

    operator fun set(index: Int, value: Int) {
        items[index] = value
    }
}

private class LongList {
    private var items = LongArray(16)
    var size = 0
        private set

    fun add(value: Long) {
        if (size == items.size) items = items.copyOf(grown(size))
        items[size++] = value
    }

    operator fun get(index: Int): Long = items[index]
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
