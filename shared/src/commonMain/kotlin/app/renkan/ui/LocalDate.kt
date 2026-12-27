package app.renkan.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

internal expect fun localUtcOffset(at: Instant): Duration

internal val LocalUtcOffset = compositionLocalOf<(Instant) -> Duration> { ::localUtcOffset }

internal fun Instant.localDate(offset: Duration): String = (this + offset).toString().substringBefore('T')

internal fun Instant.previousLocalDate(offset: Duration): String = (this - 1.days).localDate(offset)

@Composable
internal fun Instant.localDate(): String = localDate(LocalUtcOffset.current(this))
