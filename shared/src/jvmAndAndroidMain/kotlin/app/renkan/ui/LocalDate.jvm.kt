package app.renkan.ui

import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant

internal actual fun localUtcOffset(at: Instant): Duration =
    ZoneId.systemDefault().rules.getOffset(at.toJavaInstant()).totalSeconds.seconds
