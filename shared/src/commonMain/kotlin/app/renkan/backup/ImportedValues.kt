package app.renkan.backup

import app.renkan.catalog.SourceId
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * A field the format gives a default. [isWritten] tells a value the file holds, even one equal to the
 * default, from one the file left out.
 */
data class Stated<out T>(val value: T, val isWritten: Boolean)

enum class TimeUnit { EpochMilliseconds, EpochSeconds }

/** A time exactly as stored. The reference apps write 0 for a time they don't know. */
data class ImportedTime(val raw: Long, val unit: TimeUnit) {

    /** Null when the time is unknown or too large for milliseconds. */
    val epochMilliseconds: Long?
        get() = when {
            raw == 0L -> null
            unit == TimeUnit.EpochMilliseconds -> raw
            raw > Long.MAX_VALUE / 1000 || raw < Long.MIN_VALUE / 1000 -> null
            else -> raw * 1000
        }
}

enum class PageBase {
    Zero,

    /** The app has counted from 0 and from 1, and nothing in the file tells which one applies. */
    Unknown,
}

/** A page position as stored, which may lie outside the chapter. The last page does not mean read. */
data class ImportedPage(val index: Long, val base: PageBase)

/** Identifies a source in the app a backup came from. */
sealed interface ImportedSourceKey {

    /** Text that identifies the source when no name is known. */
    val exactText: String

    data class Numbered(val id: SourceId) : ImportedSourceKey {
        override val exactText: String get() = id.toString()

        /** The reference Android apps keep ID 0 for files on the device. */
        val isLocalFiles: Boolean get() = id.value == 0L
    }

    /**
     * Text that identifies a source within one Aidoku library. It can hold a name the person typed and can
     * mean another source on another device. It never equals a numbered ID.
     */
    data class Scoped(val text: String) : ImportedSourceKey {
        override val exactText: String get() = text
    }
}

/** Identifies a series. The key is kept as stored and is never opened as an address. */
data class ImportedSeriesKey(val source: ImportedSourceKey, val key: String)

/**
 * The shortest decimal that gives [number] back, such as `42.1`, so a 32-bit value never shows as
 * `42.099998`. The same on every platform, for display only. Null for a value that is not finite, is
 * 1,000,000,000 or more, or needs over six decimal places.
 */
fun chapterNumberText(number: Float): String? {
    if (!number.isFinite() || abs(number) >= 1.0E9f) return null
    var scale = 1L
    for (places in 0..6) {
        val scaled = abs(number.toDouble() * scale).roundToLong()
        if ((scaled.toDouble() / scale).toFloat() == abs(number)) {
            val whole = (scaled / scale).toString()
            val fraction = if (places == 0) "" else "." + (scaled % scale).toString().padStart(places, '0')
            return (if (number < 0) "-" else "") + whole + fraction
        }
        scale *= 10
    }
    return null
}

/**
 * Whether the library can store [text] from a backup as a key. Some databases cut text at a NUL character,
 * so two keys could become one. The backup decoders already refuse half of a surrogate pair.
 */
fun isUsableIdentity(text: String): Boolean = text.isNotBlank() && '\u0000' !in text
