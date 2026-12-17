package app.renkan.backup

import app.renkan.backup.AndroidBackupApp.Komikku
import app.renkan.backup.AndroidBackupApp.Mihon
import app.renkan.backup.BackupDecoding.Decoded
import app.renkan.backup.BackupDecoding.Refused
import app.renkan.backup.BackupDecoding.SourceAppNeeded
import app.renkan.catalog.SourceId
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Decodes an inflated Mihon or Komikku backup by the definitions of Mihon 0.21.3 and Komikku 1.14.2.
 * Returns [Decoded] or [SourceAppNeeded] only after [BackupInput] reported its end. [Refused] can come
 * earlier and says nothing about the rest of the input.
 *
 * The file states neither its app nor its version. Fields only Komikku defines select its layout, and
 * naming Mihon for such a file is refused. The sync fields older Mihon versions also wrote need the
 * person to name the app.
 *
 * Also reads the source labels and history of early Tachiyomi backups. Early apps used many of Komikku's
 * field numbers, so beside such a record those fields name no app. A file with such a record and sync
 * fields needs the person to name the app. When it also has Komikku's fields, Komikku is the only choice.
 *
 * Cancellation and the input's own read failures are thrown, never reported as a refused backup. The
 * caller reserves memory, closes the input and runs this away from the UI thread.
 */
class AndroidBackupDecoder(private val limits: BackupLimits = BackupLimits()) {
    suspend fun decode(input: BackupInput, sourceApp: AndroidBackupApp? = null): BackupDecoding {
        val context = currentCoroutineContext()
        val result = decode(input, sourceApp, context)
        context.ensureActive()
        return result
    }

    private fun decode(input: BackupInput, sourceApp: AndroidBackupApp?, context: CoroutineContext): BackupDecoding {
        return try {
            val records = AndroidRecords(BackupWireReader(input, limits, context), limits)
            records.read()
            val evidence = records.evidence
            val hasKomikkuFields = AppEvidence.KomikkuFields in evidence
            val choices = if (hasKomikkuFields) setOf(Komikku) else AndroidBackupApp.entries.toSet()
            if (sourceApp != null && sourceApp !in choices) reject(BackupProblem.AppContradicted)
            val app = when {
                sourceApp != null -> sourceApp
                hasKomikkuFields && !records.hasEarlyRecords -> Komikku
                AppEvidence.SyncFields in evidence -> return SourceAppNeeded(evidence, choices)
                AppEvidence.MihonNextUpdate in evidence && !records.hasEarlyRecords -> Mihon
                else -> null
            }
            val snapshot = records.snapshot(app)
            Decoded(snapshot, MappingReview(snapshot, records.losses, records.unusedFields(app)) { context.ensureActive() }.report())
        } catch (rejection: BackupRejection) {
            Refused(rejection.problem)
        }
    }
}

/** Reads the union of both definitions, which give no number two meanings. */
private class AndroidRecords(private val reader: BackupWireReader, private val limits: BackupLimits) {

    private val series = ArrayList<ImportedSeries>()
    private val categories = ArrayList<ImportedCategory>()
    private val sources = ArrayList<ImportedSource>()
    private val savedSearches = ArrayList<ImportedSearch>()
    private val feeds = ArrayList<ImportedFeed>()
    val losses = LossCounter()
    private var hasKnownField = false
    private var hasKomikkuFields = false
    var hasEarlyRecords = false
        private set

    /** Uses of the fields the two apps treat differently. */
    private var seriesChangedAt = 0
    private var seriesVersion = 0
    private var chapterChangedAt = 0
    private var chapterVersion = 0
    private var nextUpdate = 0

    val evidence: Set<AppEvidence>
        get() = buildSet {
            if (hasKomikkuFields) add(AppEvidence.KomikkuFields)
            if (nextUpdate > 0) add(AppEvidence.MihonNextUpdate)
            if (seriesChangedAt + seriesVersion + chapterChangedAt + chapterVersion > 0) add(AppEvidence.SyncFields)
        }

    fun snapshot(app: AndroidBackupApp?) = ImportSnapshot(app, hasEarlyRecords, series, categories, sources, savedSearches, feeds)

    /** Kept in the snapshot, but not used by [app]. */
    fun unusedFields(app: AndroidBackupApp?): List<UnusedField> = when (app) {
        Mihon -> listOf(
            UnusedField(BackupGroup.Series, "106", seriesChangedAt),
            UnusedField(BackupGroup.Series, "109", seriesVersion),
            UnusedField(BackupGroup.Chapters, "11", chapterChangedAt),
            UnusedField(BackupGroup.Chapters, "12", chapterVersion),
        )
        Komikku -> listOf(UnusedField(BackupGroup.Series, "113", nextUpdate))
        null -> emptyList()
    }.filter { it.count > 0 }

    fun read() {
        // Field 15 with a group wire type, which no backup holds, so this cannot hide one.
        if (reader.firstByte() == '{'.code) reject(BackupProblem.Json)
        while (reader.next()) {
            var isKnown = true
            when (reader.field) {
                1 -> {
                    if (series.size == limits.maxSeries) reject(BackupProblem.TooManySeries(limits.maxSeries))
                    series.add(series())
                }
                2 -> categories.add(category())
                101 -> sources.add(source(isEarly = false))
                104 -> leaveOut(BackupGroup.Settings, "app")
                105 -> leaveOut(BackupGroup.Settings, "sources")
                106 -> leaveOut(BackupGroup.ExtensionStores, "stores")
                600 -> {
                    hasKomikkuFields = true
                    savedSearches.add(search())
                }
                610 -> {
                    hasKomikkuFields = true
                    feeds.add(feed())
                }
                else -> {
                    isKnown = false
                    if (isEarlyRecord(EARLY_SOURCES)) sources.add(source(isEarly = true)) else skipUnknown(BackupGroup.Backup)
                }
            }
            hasKnownField = hasKnownField || isKnown
        }
        if (!hasKnownField) reject(BackupProblem.NotABackup)
    }

    /** Checks that the field is a record, without reading what may be private in it. */
    private fun leaveOut(group: BackupGroup, field: String) {
        reader.skipRecord()
        losses.add(group, field, LossReason.NotImported)
    }

    private fun skipUnknown(group: BackupGroup) {
        losses.addUnrecognised(group, reader.field)
        reader.skip()
    }

    private fun isEarlyRecord(number: Int): Boolean {
        val isEarly = reader.field == number && reader.isRecord
        if (isEarly) hasEarlyRecords = true
        return isEarly
    }

    private fun cover(field: String): String? {
        val address = reader.text()
        if (isWebAddress(address)) return address
        if (address.isNotBlank()) losses.add(BackupGroup.Series, field, LossReason.NotImported)
        return null
    }

    private fun <T> stated(value: T, field: Int) = Stated(value, reader.has(field))

    private fun milliseconds(value: Long) = ImportedTime(value, TimeUnit.EpochMilliseconds)

    private fun seconds(value: Long) = ImportedTime(value, TimeUnit.EpochSeconds)

    private fun sourceKey(id: Long): ImportedSourceKey = ImportedSourceKey.Numbered(SourceId(id))

    /** Early apps numbered the fields of sources and history from 0. */
    private fun source(isEarly: Boolean): ImportedSource = reader.message("source", allowsFieldZero = isEarly) {
        val first = if (isEarly) 0 else 1
        var name = ""
        var id = 0L
        while (reader.next()) {
            when (reader.field) {
                first -> name = reader.text()
                first + 1 -> id = reader.int64()
                else -> skipUnknown(BackupGroup.Sources)
            }
        }
        reader.require(first + 1)
        if (!name.safeName()) losses.add(BackupGroup.Sources, "name", LossReason.MissingLabel)
        ImportedSource(sourceKey(id), name.takeUnless { it.isBlank() })
    }

    private fun category(): ImportedCategory = reader.message("category") {
        var name = ""
        var order = 0L
        var id = 0L
        var flags = 0L
        var isHidden = false
        while (reader.next()) {
            when (reader.field) {
                1 -> name = reader.text()
                2 -> order = reader.int64()
                3 -> id = reader.int64()
                100 -> flags = reader.int64()
                900 -> {
                    isHidden = reader.bool()
                    hasKomikkuFields = true
                }
                else -> skipUnknown(BackupGroup.Categories)
            }
        }
        reader.require(1)
        ImportedCategory(name, stated(order, 2), stated(id, 3), stated(flags, 100), stated(isHidden, 900))
    }

    private fun search(): ImportedSearch = reader.message("search") {
        var name = ""
        var query = ""
        var filters = ""
        var hasUnknownFields = false
        var source = 0L
        while (reader.next()) {
            when (reader.field) {
                1 -> name = reader.text()
                2 -> query = reader.text()
                3 -> filters = reader.text()
                4 -> source = reader.int64()
                else -> {
                    hasUnknownFields = true
                    skipUnknown(BackupGroup.SavedSearches)
                }
            }
        }
        reader.require(1)
        ImportedSearch(stated(sourceKey(source), 4), name, stated(query, 2), stated(filters, 3), hasUnknownFields)
    }

    private fun feed(): ImportedFeed = reader.message("feed") {
        var source = 0L
        var isGlobal = true
        var search: ImportedSearch? = null
        while (reader.next()) {
            when (reader.field) {
                1 -> source = reader.int64()
                2 -> isGlobal = reader.bool()
                9 -> {
                    reader.single()
                    search = search()
                }
                else -> skipUnknown(BackupGroup.Feeds)
            }
        }
        ImportedFeed(stated(sourceKey(source), 1), stated(isGlobal, 2), search)
    }

    private fun series(): ImportedSeries = reader.message("series", limits.maxSeriesBytes) {
        var source = 0L
        var key = ""
        var title = ""
        var artist: String? = null
        var author: String? = null
        var description: String? = null
        val genres = ArrayList<String>(0)
        var status = 0
        var coverAddress: String? = null
        var addedAt = 0L
        var legacyViewer = 0
        val chapters = ArrayList<ImportedChapter>()
        val categoryOrders = ArrayList<Long>(0)
        val trackers = ArrayList<ImportedTracker>(0)
        var isInLibrary = true
        var chapterFlags = 0
        var viewerFlags: Int? = null
        val history = ArrayList<ImportedHistory>(0)
        var updateStrategy = 0
        var changedAt = 0L
        var membershipChangedAt: ImportedTime? = null
        val excludedTranslators = ArrayList<String>(0)
        var version = 0L
        var notes = ""
        var hasDetails = false
        var nextUpdateAt = 0L
        val mergedSeries = ArrayList<ImportedMergeReference>(0)
        var customStatus = 0
        var customCoverAddress: String? = null
        var customTitle: String? = null
        var customArtist: String? = null
        var customAuthor: String? = null
        var customDescription: String? = null
        val customGenres = ArrayList<String>(0)
        while (reader.next()) {
            val field = reader.field
            when (field) {
                1 -> source = reader.int64()
                2 -> key = reader.text()
                3 -> title = reader.text()
                4 -> artist = reader.text()
                5 -> author = reader.text()
                6 -> description = reader.text()
                7 -> reader.addTextTo(genres)
                8 -> status = reader.int32()
                9 -> coverAddress = cover("cover")
                13 -> addedAt = reader.int64()
                14 -> legacyViewer = reader.int32()
                16 -> chapters.add(chapter())
                17 -> reader.addInt64To(categoryOrders)
                18 -> trackers.add(tracker())
                100 -> isInLibrary = reader.bool()
                101 -> chapterFlags = reader.int32()
                103 -> viewerFlags = reader.int32()
                104 -> history.add(history(isEarly = false))
                105 -> updateStrategy = reader.int32()
                106 -> {
                    changedAt = reader.int64()
                    seriesChangedAt++
                }
                107 -> membershipChangedAt = seconds(reader.int64())
                108 -> reader.addTextTo(excludedTranslators)
                109 -> {
                    version = reader.int64()
                    seriesVersion++
                }
                110 -> notes = reader.text()
                111 -> hasDetails = reader.bool()
                112 -> if (!reader.isEmptyJsonObject()) losses.add(BackupGroup.Series, "memo", LossReason.NotImported)
                113 -> {
                    nextUpdateAt = reader.int64()
                    nextUpdate++
                }
                600 -> mergedSeries.add(mergeReference())
                601 -> {
                    reader.single()
                    leaveOut(BackupGroup.Series, "galleryMetadata")
                }
                602 -> customStatus = reader.int32()
                603 -> customCoverAddress = cover("customCover")
                800 -> customTitle = reader.text()
                801 -> customArtist = reader.text()
                802 -> customAuthor = reader.text()
                803 -> {
                    losses.add(BackupGroup.Series, "803", LossReason.AmbiguousMeaning)
                    reader.skip()
                }
                804 -> customDescription = reader.text()
                805 -> reader.addTextTo(customGenres)
                else -> if (isEarlyRecord(EARLY_HISTORY)) history.add(history(isEarly = true)) else skipUnknown(BackupGroup.Series)
            }
            if (field in 600..603 || field in 800..805 && field != 803) hasKomikkuFields = true
        }
        reader.require(1, 2)
        chapters.trimToSize()
        ImportedSeries(
            key = ImportedSeriesKey(sourceKey(source), key),
            title = stated(title, 3),
            artist = artist,
            author = author,
            description = description,
            genres = genres,
            status = stated(status, 8),
            coverAddress = coverAddress,
            isInLibrary = stated(isInLibrary, 100),
            addedAt = stated(milliseconds(addedAt), 13),
            membershipChangedAt = membershipChangedAt,
            changedAt = stated(seconds(changedAt), 106),
            version = stated(version, 109),
            nextUpdateAt = stated(milliseconds(nextUpdateAt), 113),
            legacyViewer = stated(legacyViewer, 14),
            viewerFlags = viewerFlags,
            chapterFlags = stated(chapterFlags, 101),
            updateStrategy = stated(updateStrategy, 105),
            excludedTranslators = excludedTranslators,
            notes = stated(notes, 110),
            hasDetails = stated(hasDetails, 111),
            categoryOrders = categoryOrders,
            chapters = chapters,
            history = history,
            trackers = trackers,
            mergedSeries = mergedSeries,
            customDetails = ImportedCustomDetails(
                customTitle, customArtist, customAuthor, customDescription, customGenres, stated(customStatus, 602),
                customCoverAddress, coverWritten = reader.has(603),
            ),
        )
    }

    private fun chapter(): ImportedChapter = reader.message("chapter") {
        var key = ""
        var name = ""
        var translation: String? = null
        var lastPage = 0L
        var fetchedAt = 0L
        var uploadedAt = 0L
        var number = 0f
        var order = 0L
        var changedAt = 0L
        var version = 0L
        var flags = 0
        var written = 0
        while (reader.next()) {
            when (reader.field) {
                1 -> key = reader.text()
                2 -> name = reader.text()
                3 -> translation = reader.text()
                4 -> {
                    if (reader.bool()) flags = flags or ImportedChapter.READ
                    written = written or ImportedChapter.READ
                }
                5 -> {
                    if (reader.bool()) flags = flags or ImportedChapter.BOOKMARKED
                    written = written or ImportedChapter.BOOKMARKED
                }
                6 -> {
                    lastPage = reader.int64()
                    written = written or ImportedChapter.LAST_PAGE
                }
                7 -> {
                    fetchedAt = reader.int64()
                    written = written or ImportedChapter.FETCHED_AT
                }
                8 -> {
                    uploadedAt = reader.int64()
                    written = written or ImportedChapter.UPLOADED_AT
                }
                9 -> {
                    number = reader.float()
                    written = written or ImportedChapter.NUMBER
                }
                10 -> {
                    order = reader.int64()
                    written = written or ImportedChapter.ORDER
                }
                11 -> {
                    changedAt = reader.int64()
                    written = written or ImportedChapter.CHANGED_AT
                    chapterChangedAt++
                }
                12 -> {
                    version = reader.int64()
                    written = written or ImportedChapter.VERSION
                    chapterVersion++
                }
                13 -> if (!reader.isEmptyJsonObject()) losses.add(BackupGroup.Chapters, "memo", LossReason.NotImported)
                else -> skipUnknown(BackupGroup.Chapters)
            }
        }
        reader.require(1, 2)
        if (!number.isFinite()) losses.add(BackupGroup.Chapters, "number", LossReason.OutOfRange)
        if (lastPage < 0) losses.add(BackupGroup.Chapters, "lastPage", LossReason.OutOfRange)
        ImportedChapter(key, name, translation, lastPage, fetchedAt, uploadedAt, number, order, changedAt, version, flags, written)
    }

    private fun history(isEarly: Boolean): ImportedHistory = reader.message("history", allowsFieldZero = isEarly) {
        val first = if (isEarly) 0 else 1
        var key = ""
        var lastRead = 0L
        var duration = 0L
        while (reader.next()) {
            when (reader.field) {
                first -> key = reader.text()
                first + 1 -> lastRead = reader.int64()
                3 -> if (isEarly) skipUnknown(BackupGroup.History) else duration = reader.int64()
                else -> skipUnknown(BackupGroup.History)
            }
        }
        reader.require(first, first + 1)
        if (lastRead == 0L) losses.add(BackupGroup.History, "lastRead", LossReason.UnknownTime)
        ImportedHistory(key, milliseconds(lastRead), stated(duration, 3))
    }

    private fun tracker(): ImportedTracker = reader.message("tracker") {
        var service = 0
        var libraryId = 0L
        var legacyMediaId = 0
        var address = ""
        var title = ""
        var lastChapterRead = 0f
        var totalChapters = 0
        var score = 0f
        var status = 0
        var startedAt = 0L
        var finishedAt = 0L
        var isPrivate = false
        var mediaId = 0L
        while (reader.next()) {
            when (reader.field) {
                1 -> service = reader.int32()
                2 -> libraryId = reader.int64()
                3 -> legacyMediaId = reader.int32()
                4 -> address = reader.text()
                5 -> title = reader.text()
                6 -> lastChapterRead = reader.float()
                7 -> totalChapters = reader.int32()
                8 -> score = reader.float()
                9 -> status = reader.int32()
                10 -> startedAt = reader.int64()
                11 -> finishedAt = reader.int64()
                12 -> isPrivate = reader.bool()
                100 -> mediaId = reader.int64()
                else -> skipUnknown(BackupGroup.Trackers)
            }
        }
        reader.require(1, 2)
        ImportedTracker(
            service, libraryId, stated(legacyMediaId, 3), stated(mediaId, 100), stated(address, 4), stated(title, 5), stated(lastChapterRead, 6),
            stated(totalChapters, 7), stated(score, 8), stated(status, 9), stated(milliseconds(startedAt), 10), stated(milliseconds(finishedAt), 11), stated(isPrivate, 12),
        )
    }

    private fun mergeReference(): ImportedMergeReference = reader.message("merge") {
        var suppliesDetails = false
        var updatesChapters = false
        var chapterSortMode = 0
        var chapterPriority = 0
        var downloadsChapters = false
        var mergedKey = ""
        var memberKey = ""
        var memberSource = 0L
        while (reader.next()) {
            when (reader.field) {
                1 -> suppliesDetails = reader.bool()
                2 -> updatesChapters = reader.bool()
                3 -> chapterSortMode = reader.int32()
                4 -> chapterPriority = reader.int32()
                5 -> downloadsChapters = reader.bool()
                6 -> mergedKey = reader.text()
                7 -> memberKey = reader.text()
                8 -> memberSource = reader.int64()
                else -> skipUnknown(BackupGroup.MergedSeries)
            }
        }
        reader.require(1, 2, 3, 4, 5, 6, 7, 8)
        ImportedMergeReference(ImportedSeriesKey(sourceKey(memberSource), memberKey), mergedKey, suppliesDetails, updatesChapters, chapterSortMode, chapterPriority, downloadsChapters)
    }

    private companion object {
        const val EARLY_SOURCES = 100
        const val EARLY_HISTORY = 102
    }
}
