package app.renkan.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Searches several sources for one text and loads further pages of each when asked.
 *
 * Sources are independent: each shows its pages as they arrive, and one that is slow or fails
 * changes no other. A source loads one page at a time, because it may count pages itself. Up to
 * `concurrency` pages are fetched at once, and others wait for one to end. Pages count from 1.
 *
 * [fetch] throws when a page cannot be fetched, which is never repeated without being asked. It
 * must end in bounded time and soon after it is cancelled, because it keeps its turn until then.
 * Whatever it returns after its load was replaced or stopped is dropped.
 *
 * [keyOf] names an entry within its source, and an entry whose key the source listed before is left
 * out. Titles and addresses are not compared. Every function can be called from any thread, and
 * loads end with [scope].
 */
class SourceSearch<S : Any, E : Any>(
    private val scope: CoroutineScope,
    private val keyOf: (E) -> Any,
    concurrency: Int = 5,
    private val fetch: suspend (source: S, query: String, page: Int) -> SearchReply<E>,
) {
    private val mutableState = MutableStateFlow(SearchState<S, E>())
    val state: StateFlow<SearchState<S, E>> = mutableState.asStateFlow()

    private val slots = Semaphore(concurrency)

    /** Replaces the search with one for [query], or with none when it is blank. An equal query is asked again. */
    fun search(query: String, sources: List<S>) {
        val next: SearchState<S, E> = when {
            query.isBlank() -> SearchState()
            else -> SearchState(query, sources.distinct().map { SourceResults(it, load(it, query, page = 1)) })
        }
        mutableState.getAndUpdate { next }.loads.forEach { it.job.cancel() }
        next.loads.forEach { it.job.start() }
    }

    /** Loads the next page of [source] when its status is [PageStatus.More]. */
    fun loadMore(source: S) = loadNext(source) { it == PageStatus.More }

    /** Loads the page of [source] again that failed or was stopped. */
    fun retry(source: S) = loadNext(source) { status ->
        status is PageStatus.Failed || status == PageStatus.TimedOut || status == PageStatus.Stopped || status == PageStatus.Cancelled
    }

    /** Stops every load and keeps the pages that arrived. */
    fun stop() {
        mutableState.getAndUpdate { state ->
            state.copy(sources = state.sources.map { if (it.status is PageStatus.Loading) it.copy(status = PageStatus.Stopped) else it })
        }.loads.forEach { it.job.cancel() }
    }

    /** Loads again what [stop] ended. */
    fun resume() = mutableState.value.sources.filter { it.status == PageStatus.Stopped }.forEach { retry(it.source) }

    /** Forgets the sources that are not [wanted], with what they listed, and ends their loads. */
    fun retain(wanted: (S) -> Boolean) {
        val before = mutableState.getAndUpdate { state -> state.copy(sources = state.sources.filter { wanted(it.source) }) }
        before.copy(sources = before.sources.filterNot { wanted(it.source) }).loads.forEach { it.job.cancel() }
    }

    private fun loadNext(source: S, allowed: (PageStatus) -> Boolean) {
        val state = mutableState.value
        val results = state.of(source)?.takeIf { allowed(it.status) } ?: return
        val load = load(source, state.query, results.pages + 1)
        // The same results object belongs to the same search, so nothing happened in between.
        mutableState.update { now -> now.change(source) { if (it === results) it.copy(status = load) else it } }
        if (mutableState.value.of(source)?.status === load) load.job.start() else load.job.cancel()
    }

    /** A load that starts once it is in [state], where its identity tells whether its result is still wanted. */
    private fun load(source: S, query: String, page: Int): PageStatus.Loading {
        lateinit var load: PageStatus.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val reply = slots.withPermit { fetch(source, query, page) }
                publish(source, load) { it.after(reply) }
            } catch (failure: Exception) {
                // A timeout inside the source is a cancellation too, but not of this load.
                currentCoroutineContext().ensureActive()
                val status = when (failure) {
                    is TimeoutCancellationException -> PageStatus.TimedOut
                    is CancellationException -> PageStatus.Cancelled
                    else -> PageStatus.Failed(failure)
                }
                publish(source, load) { it.copy(status = status) }
            }
        }
        load = PageStatus.Loading(job)
        return load
    }

    private fun publish(source: S, load: PageStatus.Loading, change: (SourceResults<S, E>) -> SourceResults<S, E>) =
        mutableState.update { now -> now.change(source) { if (it.status === load) change(it) else it } }

    private fun SourceResults<S, E>.after(reply: SearchReply<E>): SourceResults<S, E> = when (reply) {
        SearchReply.TimedOut -> copy(status = PageStatus.TimedOut)
        SearchReply.Unsupported -> copy(status = PageStatus.Unsupported)
        is SearchReply.Page -> {
            val keys = entries.mapTo(HashSet(), keyOf)
            val new = reply.entries.filter { keys.add(keyOf(it)) }
            // A source that ignores the page number repeats itself and would never end.
            copy(status = if (reply.hasMore && new.isNotEmpty()) PageStatus.More else PageStatus.Complete, entries = entries + new, pages = pages + 1)
        }
    }

    private fun SearchState<S, E>.change(source: S, change: (SourceResults<S, E>) -> SourceResults<S, E>) =
        copy(sources = sources.map { if (it.source == source) change(it) else it })

    private val SearchState<S, E>.loads get() = sources.mapNotNull { it.status as? PageStatus.Loading }
}
