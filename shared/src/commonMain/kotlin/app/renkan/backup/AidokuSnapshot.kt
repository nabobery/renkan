package app.renkan.backup

import kotlin.math.abs
import kotlin.math.roundToLong

enum class AidokuContainer { Json, BinaryPlist }

enum class TimeEpoch(internal val offsetSeconds: Long) { Since1970(0), Since2001(978_307_200) }

/** A time exactly as stored. [isUnknown] marks the values Aidoku writes in this field when it has no time. */
data class AidokuTime(val seconds: Double, val epoch: TimeEpoch, val isUnknown: Boolean) {

    /** Null when the time is unknown or too large for milliseconds. */
    val epochMilliseconds: Long?
        get() = if (isUnknown || abs(seconds) > MAX_SECONDS) null else (seconds * 1000).roundToLong() + epoch.offsetSeconds * 1000

    private companion object {
        const val MAX_SECONDS = 1e15
    }
}

/**
 * One Aidoku backup as decoded, without any choice about the library. A null table was not in the file
 * and an empty one was. Neither says that the person had none, so never remove anything because of it.
 *
 * Rows keep their order and every copy. They can hold what Aidoku hid, so use the [AidokuReport] decoded
 * with them before showing or applying one.
 */
data class AidokuSnapshot(
    val container: AidokuContainer,
    /** As stored. Renaming an old backup keeps it, so it tells neither the writer nor the container. */
    val version: String?,
    val name: String?,
    val createdAt: AidokuTime,
    /** Details of titles, in the library or not. */
    val manga: List<AidokuManga>?,
    /** Library membership. It says nothing about Renkan's star. */
    val library: List<AidokuMembership>?,
    val chapters: List<AidokuChapter>?,
    val history: List<AidokuHistory>?,
    /** Links to trackers. They stay inactive. */
    val trackers: List<AidokuTracker>?,
    val categories: List<AidokuCategory>?,
    /** Sources the app had. A key can tell of a title that is withheld, so show only those of eligible titles. */
    val sources: List<ImportedSourceKey.Scoped>?,
    val locks: AidokuLocks,
)

data class AidokuManga(
    val key: ImportedSeriesKey,
    val title: String,
    val author: String?,
    val artist: String?,
    val description: String?,
    val tags: List<String>?,
    /**
     * An HTTP or HTTPS address exactly as stored, or null. It can hold a token, so treat it as private:
     * don't log, show, store or export it. It permits no request.
     */
    val coverAddress: String?,
    /** Like [coverAddress]. */
    val address: String?,
    val status: Long,
    val contentRating: Long,
    val viewer: Long,
    val neverUpdate: Boolean?,
    val nextUpdateAt: AidokuTime?,
    val chapterFlags: Long?,
    val languageFilter: String?,
    val groupFilter: List<String>?,
    val editedKeys: Long?,
)

data class AidokuMembership(
    val series: ImportedSeriesKey,
    /** Null when the file leaves the list out, which is not the same as no category. */
    val categories: List<String>?,
    val addedAt: AidokuTime,
    /** Always set in a snapshot. Null only in a row from [BackupDecoding.AidokuDecoded.visibleMembership]. */
    val openedAt: AidokuTime?,
    val updatedAt: AidokuTime,
    val readAt: AidokuTime?,
    val chaptersUpdatedAt: AidokuTime?,
    val latestChapterAt: AidokuTime?,
)

data class AidokuChapter(
    val series: ImportedSeriesKey,
    val key: String,
    val title: String?,
    val group: String?,
    val language: String,
    /** As stored. Null was not in the file, -1 means none, and 0 can be a number an older version lost. */
    val number: Float?,
    /** Like [number]. */
    val volume: Float?,
    val uploadedAt: AidokuTime?,
    val order: Long,
    /** Like [AidokuManga.coverAddress]. */
    val address: String?,
    /** Like [AidokuManga.coverAddress]. */
    val thumbnailAddress: String?,
    val isLocked: Boolean?,
)

data class AidokuHistory(
    val series: ImportedSeriesKey,
    val chapterKey: String,
    val lastReadAt: AidokuTime,
    /** It may lie outside the chapter. The last page does not mean read. */
    val progress: ImportedPage?,
    val total: Long?,
    val isCompleted: Boolean,
)

data class AidokuTracker(val series: ImportedSeriesKey, val id: String, val trackerId: String, val title: String?, val chapterOffset: Long?)

data class AidokuCategory(
    val title: String?,
    val order: Long?,
    /** A saved filter holds no titles and is not imported. */
    val isSavedFilter: Boolean,
)

enum class AidokuLock { On, Off, Unknown }

/** What the backup says about hiding. Files from before Aidoku 0.7.2 say nothing. */
data class AidokuLocks(
    val library: AidokuLock,
    /** Null when the file has no readable list. */
    val lockedCategories: List<String>?,
    val history: AidokuLock,
)
