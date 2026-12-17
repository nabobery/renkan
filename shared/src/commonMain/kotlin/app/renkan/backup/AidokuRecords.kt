package app.renkan.backup

/** Grows without boxing. */
internal class IntColumn {
    private var values = IntArray(64)
    var size = 0
        private set

    operator fun get(index: Int): Int = values[index]

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }
}

/** Gives identity text a number, so that rows are compared by number. Equal text can have several. */
internal class TextPool(private val budget: RecordBudget) {
    private val slots = IntArray(SLOTS) { NONE }
    private val values = ArrayList<String>()

    /** One text for each number. */
    val texts: List<String> get() = values

    fun numberOf(text: String): Int {
        budget.addUse(text)
        val slot = text.hashCode().let { it xor (it ushr 16) } and (SLOTS - 1)
        val known = slots[slot]
        if (known != NONE && values[known] == text) return known
        values.add(text)
        slots[slot] = values.lastIndex
        return values.lastIndex
    }

    companion object {
        const val NONE = -1
        private const val SLOTS = 1 shl 16
    }
}

/** The identity of each row of a table as numbers from the [TextPool]. [item] is empty for titles. */
internal class RowKeys {
    val source = IntColumn()
    val manga = IntColumn()
    val item = IntColumn()
    val size: Int get() = source.size
}

/** Identities of the rows in a snapshot, by position. */
internal class AidokuKeys(val pool: TextPool) {
    val manga = RowKeys()
    val library = RowKeys()
    val chapters = RowKeys()
    val history = RowKeys()
    val trackers = RowKeys()
    val sources = IntColumn()

    /** [TextPool.NONE] for a category without a title. */
    val categories = IntColumn()

    /** The categories of all library rows in one list, and where each row's end. */
    val memberships = IntColumn()
    val membershipEnds = IntColumn()
    val lockedCategories = IntColumn()
}

/** Maps a document to rows. Its depth and field names are fixed, whatever the document holds. */
internal class AidokuRecords(private val cursor: DocumentCursor, private val budget: RecordBudget, private val losses: LossCounter, maxSeries: Int) {

    val keys = AidokuKeys(TextPool(budget))
    private val epoch = if (cursor.container == AidokuContainer.Json) TimeEpoch.Since1970 else TimeEpoch.Since2001
    private val series = SeriesIndex(maxSeries)

    /** Titles used lately, so that most rows need no search. */
    private val recentSeries = arrayOfNulls<SharedKey>(SERIES_SLOTS)

    /** What is being read, in Aidoku's words or "other". */
    private var record = "backup"
    private var field = "other"

    private class SharedKey(val source: Int, val manga: Int, val key: ImportedSeriesKey)

    private var manga: List<AidokuManga>? = null
    private var library: List<AidokuMembership>? = null
    private var chapters: List<AidokuChapter>? = null
    private var history: List<AidokuHistory>? = null
    private var trackers: List<AidokuTracker>? = null
    private var categories: List<AidokuCategory>? = null
    private var sources: List<ImportedSourceKey.Scoped>? = null
    private var locks = AidokuLocks(AidokuLock.Unknown, null, AidokuLock.Unknown)

    /** Null for a document that is no Aidoku backup. */
    fun read(): AidokuSnapshot? = try {
        backup()
    } catch (limit: TextLimitExceeded) {
        invalidField(record, if (limit.isKey) "key" else field, FieldFault.TextTooLong)
    }

    private fun backup(): AidokuSnapshot? {
        if (cursor.type() != ValueType.Object) return null
        var hasDate = false
        var isTachiyomi = false
        // A wrong type of these can also mean that another app wrote the file, so it is told last.
        var fault: BackupProblem? = null
        var createdAt: AidokuTime? = null
        var version: String? = null
        var name: String? = null
        fun <T> later(read: () -> T?): T? = try {
            read()
        } catch (rejection: BackupRejection) {
            if (rejection.problem !is BackupProblem.InvalidField) throw rejection
            fault = fault ?: rejection.problem
            if (rejection.problem.fault == FieldFault.WrongType) cursor.skip()
            null
        }
        cursor.beginObject()
        while (true) {
            when (nextKey() ?: break) {
                "date" -> {
                    hasDate = true
                    createdAt = later { date("date") }
                }
                "version" -> version = later { text("version") }
                "name" -> name = later { text("name") }
                "automatic" -> skip("automatic")
                "manga" -> manga = table("manga") { manga() }
                "library" -> library = table("library") { membership() }
                "chapters" -> chapters = table("chapters") { chapter() }
                "history" -> history = table("history") { history() }
                "trackItems" -> trackers = table("trackItems") { tracker() }
                "categories" -> categories = table("categories") { category() }
                "sources" -> sources = table("sources") { source() }
                "readingSessions" -> leaveOut("readingSessions", BackupGroup.ReadingSessions)
                "updates" -> leaveOut("updates", BackupGroup.Updates)
                "vocabulary" -> leaveOut("vocabulary", BackupGroup.Vocabulary)
                "sourceLists" -> leaveOut("sourceLists", BackupGroup.SourceLists)
                "settings" -> settings()
                else -> {
                    if (isTachiyomiKey) isTachiyomi = true
                    unknown(BackupGroup.Backup)
                }
            }
        }
        cursor.finish()
        val hasTable = listOf(manga, library, chapters, history, trackers, categories, sources).any { it != null }
        if (!hasDate || !hasTable || isTachiyomi) return null
        fault?.let(::reject)
        return AidokuSnapshot(
            cursor.container, version, name, createdAt ?: invalidField("backup", "date", FieldFault.Missing),
            manga, library, chapters, history, trackers, categories, sources, locks,
        )
    }

    /** Whether the key last read is the table of titles in old Tachiyomi JSON. */
    private var isTachiyomiKey = false

    private fun nextKey(): String? {
        field = "other"
        return cursor.nextKey().also { isTachiyomiKey = it == "mangas" }
    }

    /** Reads the records of a table, each counted before it is read. Null when the file says it has none. */
    private inline fun <T> table(name: String, read: () -> T): List<T>? {
        field = name
        if (skippedNull()) return null
        expect(cursor.type() == ValueType.Array)
        val rows = ArrayList<T>()
        cursor.beginArray()
        while (cursor.hasNext()) {
            budget.add()
            rows.add(read())
            record = "backup"
            field = name
        }
        return rows
    }

    /** Enters a row of the table whose name is the current field. */
    private fun begin(name: String) {
        expect(cursor.type() == ValueType.Object)
        record = name
        cursor.beginObject()
    }

    private fun expect(isExpected: Boolean) {
        if (!isExpected) invalidField(record, field, FieldFault.WrongType)
    }

    private fun skippedNull(): Boolean {
        if (cursor.type() != ValueType.Null) return false
        cursor.skip()
        return true
    }

    private inline fun <T> value(name: String, vararg types: ValueType, read: () -> T): T? {
        field = name
        if (skippedNull()) return null
        expect(cursor.type() in types)
        return read()
    }

    private fun text(name: String): String? = value(name, ValueType.Text) { cursor.text() }
    private fun integer(name: String): Long? = value(name, ValueType.Integer) { cursor.integer() }
    private fun float(name: String): Float? = value(name, ValueType.Integer, ValueType.Real) { cursor.float() }
    private fun boolean(name: String): Boolean? = value(name, ValueType.Boolean) { cursor.boolean() }

    /** [unknown] is what Aidoku writes in this field without a time, in seconds from 1970. */
    private fun date(name: String, unknown: Long? = null): AidokuTime? {
        field = name
        if (skippedNull()) return null
        val type = cursor.type()
        expect(if (epoch == TimeEpoch.Since1970) type == ValueType.Integer || type == ValueType.Real else type == ValueType.Date)
        val seconds = cursor.double()
        if (!seconds.isFinite()) invalidField(record, name, FieldFault.InvalidValue)
        return AidokuTime(seconds, epoch, unknown != null && seconds == (unknown - epoch.offsetSeconds).toDouble())
    }

    private fun texts(name: String, use: (String) -> Unit = {}): List<String>? {
        field = name
        if (skippedNull()) return null
        expect(cursor.type() == ValueType.Array)
        val values = ArrayList<String>()
        cursor.beginArray()
        while (cursor.hasNext()) {
            budget.add()
            expect(cursor.type() == ValueType.Text)
            values.add(cursor.text().also(use))
        }
        return values
    }

    private fun address(name: String, group: BackupGroup): String? {
        val address = text(name) ?: return null
        budget.addUse(address)
        if (isWebAddress(address)) return address
        if (address.isNotBlank()) losses.add(group, name, LossReason.NotImported)
        return null
    }

    private fun skip(name: String) {
        field = name
        cursor.skip()
    }

    private fun unknown(group: BackupGroup) {
        losses.add(group, "other", LossReason.Unrecognised)
        cursor.skip()
    }

    private fun leaveOut(name: String, group: BackupGroup) {
        field = name
        if (!skippedNull()) losses.add(group, "rows", LossReason.NotImported, cursor.skipCounting())
    }

    private fun <T : Any> required(value: T?, name: String): T = value ?: invalidField(record, name, FieldFault.Missing)

    /** Adds the row's identity to [rows], unless its title is one too many, and returns the title's shared key. */
    private fun identity(rows: RowKeys, source: String, manga: String, item: String? = null): ImportedSeriesKey {
        val sourceNumber = keys.pool.numberOf(source)
        val mangaNumber = keys.pool.numberOf(manga)
        val slot = (sourceNumber * 31 + mangaNumber) and (SERIES_SLOTS - 1)
        val shared = recentSeries[slot]?.takeIf { it.source == sourceNumber && it.manga == mangaNumber }
            ?: SharedKey(sourceNumber, mangaNumber, series.keyOf(keys.pool.texts[sourceNumber], keys.pool.texts[mangaNumber])).also { recentSeries[slot] = it }
        rows.source.add(sourceNumber)
        rows.manga.add(mangaNumber)
        if (item != null) rows.item.add(keys.pool.numberOf(item))
        return shared.key
    }

    private fun manga(): AidokuManga {
        begin("manga")
        var id: String? = null
        var source: String? = null
        var title: String? = null
        var author: String? = null
        var artist: String? = null
        var description: String? = null
        var tags: List<String>? = null
        var cover: String? = null
        var url: String? = null
        var status: Long? = null
        var contentRating: Long? = null
        var viewer: Long? = null
        var neverUpdate: Boolean? = null
        var nextUpdateAt: AidokuTime? = null
        var chapterFlags: Long? = null
        var languageFilter: String? = null
        var groupFilter: List<String>? = null
        var editedKeys: Long? = null
        while (true) {
            when (nextKey() ?: break) {
                "id" -> id = text("id")
                "sourceId" -> source = text("sourceId")
                "title" -> title = text("title")
                "author" -> author = text("author")
                "artist" -> artist = text("artist")
                "desc" -> description = text("desc")
                "tags" -> tags = texts("tags")
                "cover" -> cover = address("cover", BackupGroup.Manga)
                "url" -> url = address("url", BackupGroup.Manga)
                "status" -> status = integer("status")
                "nsfw" -> contentRating = integer("nsfw")
                "viewer" -> viewer = integer("viewer")
                "neverUpdate" -> neverUpdate = boolean("neverUpdate")
                "nextUpdateTime" -> nextUpdateAt = date("nextUpdateTime")
                "chapterFlags" -> chapterFlags = integer("chapterFlags")
                "langFilter" -> languageFilter = text("langFilter")
                "scanlatorFilter" -> groupFilter = texts("scanlatorFilter")
                "editedKeys" -> editedKeys = integer("editedKeys")
                else -> unknown(BackupGroup.Manga)
            }
        }
        val key = required(id, "id")
        return AidokuManga(
            identity(keys.manga, required(source, "sourceId"), key), required(title, "title"), author, artist, description, tags, cover, url,
            required(status, "status"), required(contentRating, "nsfw"), required(viewer, "viewer"),
            neverUpdate, nextUpdateAt, chapterFlags, languageFilter, groupFilter, editedKeys,
        )
    }

    private fun membership(): AidokuMembership {
        begin("library")
        var manga: String? = null
        var source: String? = null
        var categories: List<String>? = null
        var addedAt: AidokuTime? = null
        var openedAt: AidokuTime? = null
        var updatedAt: AidokuTime? = null
        var readAt: AidokuTime? = null
        var chaptersUpdatedAt: AidokuTime? = null
        var latestChapterAt: AidokuTime? = null
        while (true) {
            when (nextKey() ?: break) {
                "mangaId" -> manga = text("mangaId")
                "sourceId" -> source = text("sourceId")
                "categories" -> categories = texts("categories") { keys.memberships.add(keys.pool.numberOf(it)) }
                "dateAdded" -> addedAt = date("dateAdded", NEVER_SET)
                "lastOpened" -> openedAt = date("lastOpened", NEVER_SET)
                "lastUpdated" -> updatedAt = date("lastUpdated", NEVER_SET)
                "lastRead" -> readAt = date("lastRead")
                "lastUpdatedChapters" -> chaptersUpdatedAt = date("lastUpdatedChapters", NEVER_SET)
                "lastChapter" -> latestChapterAt = date("lastChapter")
                else -> unknown(BackupGroup.Library)
            }
        }
        keys.membershipEnds.add(keys.memberships.size)
        val key = required(manga, "mangaId")
        return AidokuMembership(
            identity(keys.library, required(source, "sourceId"), key), categories,
            required(addedAt, "dateAdded"), required(openedAt, "lastOpened"), required(updatedAt, "lastUpdated"), readAt, chaptersUpdatedAt, latestChapterAt,
        )
    }

    private fun chapter(): AidokuChapter {
        begin("chapters")
        var id: String? = null
        var manga: String? = null
        var source: String? = null
        var title: String? = null
        var group: String? = null
        var language: String? = null
        var number: Float? = null
        var volume: Float? = null
        var uploadedAt: AidokuTime? = null
        var order: Long? = null
        var url: String? = null
        var thumbnail: String? = null
        var isLocked: Boolean? = null
        while (true) {
            when (nextKey() ?: break) {
                "id" -> id = text("id")
                "mangaId" -> manga = text("mangaId")
                "sourceId" -> source = text("sourceId")
                "title" -> title = text("title")
                "scanlator" -> group = text("scanlator")
                "lang" -> language = text("lang")
                "chapter" -> number = float("chapter")
                "volume" -> volume = float("volume")
                "dateUploaded" -> uploadedAt = date("dateUploaded")
                "sourceOrder" -> order = integer("sourceOrder")
                "url" -> url = address("url", BackupGroup.Chapters)
                "thumbnail" -> thumbnail = address("thumbnail", BackupGroup.Chapters)
                "locked" -> isLocked = boolean("locked")
                else -> unknown(BackupGroup.Chapters)
            }
        }
        val series = identity(keys.chapters, required(source, "sourceId"), required(manga, "mangaId"), required(id, "id"))
        return AidokuChapter(
            series, shared(keys.chapters), title, group, required(language, "lang"), number, volume, uploadedAt, required(order, "sourceOrder"), url, thumbnail, isLocked,
        )
    }

    private fun history(): AidokuHistory {
        begin("history")
        var chapter: String? = null
        var manga: String? = null
        var source: String? = null
        var lastReadAt: AidokuTime? = null
        var progress: Long? = null
        var total: Long? = null
        var isCompleted: Boolean? = null
        while (true) {
            when (nextKey() ?: break) {
                "chapterId" -> chapter = text("chapterId")
                "mangaId" -> manga = text("mangaId")
                "sourceId" -> source = text("sourceId")
                "dateRead" -> lastReadAt = date("dateRead", NEVER_READ)
                "progress" -> progress = integer("progress")
                "total" -> total = integer("total")
                "completed" -> isCompleted = boolean("completed")
                else -> unknown(BackupGroup.History)
            }
        }
        val readAt = required(lastReadAt, "dateRead")
        if (readAt.isUnknown) losses.add(BackupGroup.History, "dateRead", LossReason.UnknownTime)
        val series = identity(keys.history, required(source, "sourceId"), required(manga, "mangaId"), required(chapter, "chapterId"))
        return AidokuHistory(series, shared(keys.history), readAt, progress?.let { ImportedPage(it, PageBase.Unknown) }, total, required(isCompleted, "completed"))
    }

    private fun tracker(): AidokuTracker {
        begin("trackItems")
        var id: String? = null
        var trackerId: String? = null
        var manga: String? = null
        var source: String? = null
        var title: String? = null
        var chapterOffset: Long? = null
        while (true) {
            when (nextKey() ?: break) {
                "id" -> id = text("id")
                "trackerId" -> trackerId = text("trackerId")
                "mangaId" -> manga = text("mangaId")
                "sourceId" -> source = text("sourceId")
                "title" -> title = text("title")
                "chapterOffset" -> chapterOffset = integer("chapterOffset")
                else -> unknown(BackupGroup.Trackers)
            }
        }
        val series = identity(keys.trackers, required(source, "sourceId"), required(manga, "mangaId"))
        return AidokuTracker(series, required(id, "id").also(budget::addUse), required(trackerId, "trackerId").also(budget::addUse), title, chapterOffset)
    }

    /** The item key last added to [rows], as the text its equals share. */
    private fun shared(rows: RowKeys): String = keys.pool.texts[rows.item[rows.item.size - 1]]

    /** Older versions wrote only the title. */
    private fun category(): AidokuCategory {
        var title: String? = null
        var order: Long? = null
        var isFilter = false
        if (cursor.type() == ValueType.Text) {
            title = cursor.text()
        } else {
            begin("categories")
            while (true) {
                when (nextKey() ?: break) {
                    "title" -> title = text("title")
                    "sort" -> order = integer("sort")
                    "group" -> isFilter = boolean("group") == true || isFilter
                    "data" -> {
                        field = "data"
                        if (!skippedNull()) {
                            cursor.skip()
                            isFilter = true
                        }
                    }
                    else -> unknown(BackupGroup.Categories)
                }
            }
        }
        if (isFilter) losses.add(BackupGroup.Categories, "filter", LossReason.NotImported)
        keys.categories.add(title?.let(keys.pool::numberOf) ?: TextPool.NONE)
        return AidokuCategory(title, order, isFilter)
    }

    /** Older versions wrote only the key. */
    private fun source(): ImportedSourceKey.Scoped {
        var id: String? = null
        if (cursor.type() == ValueType.Text) {
            id = cursor.text()
        } else {
            begin("sources")
            while (true) {
                when (nextKey() ?: break) {
                    "id" -> id = text("id")
                    "apiVersion" -> skip("apiVersion")
                    "config" -> {
                        field = "config"
                        if (!skippedNull()) {
                            losses.add(BackupGroup.Sources, "config", LossReason.NotImported)
                            cursor.skip()
                        }
                    }
                    else -> unknown(BackupGroup.Sources)
                }
            }
        }
        val number = keys.pool.numberOf(required(id, "id"))
        keys.sources.add(number)
        return ImportedSourceKey.Scoped(keys.pool.texts[number])
    }

    /** Reads only what tells whether something was hidden. The rest can hold logins and server addresses. */
    private fun settings() {
        field = "settings"
        if (skippedNull()) return
        expect(cursor.type() == ValueType.Object)
        var library = AidokuLock.Unknown
        var lockedCategories: List<String>? = null
        var history = AidokuLock.Unknown
        var others = 0
        record = "settings"
        cursor.beginObject()
        while (true) {
            when (nextKey() ?: break) {
                "Library.lockLibrary" -> library = lock("Library.lockLibrary")
                "Library.lockedCategories" -> lockedCategories = lockedCategories("Library.lockedCategories")
                "History.lockHistoryTab" -> history = lock("History.lockHistoryTab")
                else -> {
                    others++
                    cursor.skip()
                }
            }
        }
        record = "backup"
        losses.add(BackupGroup.Settings, "values", LossReason.NotImported, others)
        locks = AidokuLocks(library, lockedCategories, history)
    }

    /** Aidoku 0.7.2 to 0.8.4 wrote 0 and 1, later versions Booleans. Anything else proves nothing. */
    private fun lock(name: String): AidokuLock {
        field = name
        val value = when (cursor.type()) {
            ValueType.Boolean -> if (cursor.boolean()) 1L else 0L
            ValueType.Integer -> cursor.integerOrNull()
            else -> {
                cursor.skip()
                null
            }
        }
        return when (value) {
            0L -> AidokuLock.Off
            1L -> AidokuLock.On
            else -> AidokuLock.Unknown
        }
    }

    /** Null for anything but a list of text, since a list read in part would hide too little. */
    private fun lockedCategories(name: String): List<String>? {
        field = name
        if (cursor.type() != ValueType.Array) {
            cursor.skip()
            return null
        }
        val titles = ArrayList<String>()
        var isReadable = true
        cursor.beginArray()
        while (cursor.hasNext()) {
            budget.add()
            if (cursor.type() == ValueType.Text) {
                titles.add(cursor.text())
            } else {
                isReadable = false
                cursor.skip()
            }
        }
        if (!isReadable) return null
        titles.forEach { keys.lockedCategories.add(keys.pool.numberOf(it)) }
        return titles
    }

    private companion object {
        /** `Date.distantPast`, for a chapter that was never read. */
        const val NEVER_READ = -62_135_769_600L

        /** The default of Aidoku's data model. */
        const val NEVER_SET = 21_600L
        const val SERIES_SLOTS = 1 shl 14
    }
}
