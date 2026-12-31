package app.renkan.reader

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.fail
import kotlin.time.Duration

/**
 * Waits up to [timeout] for pages on show that match [predicate]. When the chapter fails to open
 * instead, this fails at once with the reason it shows rather than waiting out the time.
 */
suspend fun ChapterReader.showingUnlessFailed(timeout: Duration, predicate: (ReaderView.Showing) -> Boolean = { true }): ReaderView.Showing =
    when (val reached = withTimeout(timeout) { view.first { it is ReaderView.Failed || (it is ReaderView.Showing && predicate(it)) } }) {
        is ReaderView.Failed -> fail("The chapter failed to open while pages on show were awaited: ${reached.message}")
        else -> reached as ReaderView.Showing
    }
