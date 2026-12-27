package app.renkan.ui

import platform.Foundation.NSDate
import platform.Foundation.NSTimeZone
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localTimeZone
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal actual fun localUtcOffset(at: Instant): Duration {
    val date = NSDate.dateWithTimeIntervalSince1970(at.epochSeconds.toDouble())
    return NSTimeZone.localTimeZone.secondsFromGMTForDate(date).seconds
}
