package app.renkan.discovery

import kotlinx.coroutines.Job

/** What a search of several sources shows, with one entry of [sources] for each source asked, in the order given. */
data class SearchState<S : Any, E : Any>(
    /** The text searched for, verbatim, or blank when nothing is. */
    val query: String = "",
    val sources: List<SourceResults<S, E>> = emptyList(),
) {
    fun of(source: S): SourceResults<S, E>? = sources.firstOrNull { it.source == source }
}

/**
 * What one source returned for the query. [entries] holds its first [pages] pages in the source's
 * order, whatever [status] says about the next one. Equal entries of two sources are never joined.
 */
data class SourceResults<S : Any, E : Any>(
    val source: S,
    val status: PageStatus,
    val entries: List<E> = emptyList(),
    val pages: Int = 0,
)

/** What is known about the page after those a source returned. */
sealed interface PageStatus {
    /** It is being fetched or waits for other sources. Each load is equal only to itself. */
    class Loading internal constructor(internal val job: Job) : PageStatus

    /** It can be loaded. */
    data object More : PageStatus

    /** There is none. A source without entries found nothing. */
    data object Complete : PageStatus

    /** The source cannot search, which says nothing about what it has. */
    data object Unsupported : PageStatus

    /** A source deadline expired. The same page can be requested again. */
    data object TimedOut : PageStatus

    /** Fetching it failed with [cause]. */
    data class Failed(val cause: Exception) : PageStatus

    /** The request was cancelled independently of navigation. Only an explicit retry starts it again. */
    data object Cancelled : PageStatus

    /** [SourceSearch.stop] ended the load. It can be retried. */
    data object Stopped : PageStatus
}

/** What a source answered when asked for one page. */
sealed interface SearchReply<out E> {
    data class Page<E>(val entries: List<E>, val hasMore: Boolean) : SearchReply<E>

    data object Unsupported : SearchReply<Nothing>
    data object TimedOut : SearchReply<Nothing>
}
