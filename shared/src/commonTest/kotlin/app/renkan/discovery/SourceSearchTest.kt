package app.renkan.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class SourceSearchTest {

    /** One configured source. Two profiles on one server differ only in [id]. */
    private data class Instance(val id: String, val server: String = "https://example.org")

    private data class Title(val key: String, val title: String = key)

    private data class Call(val source: Instance, val query: String, val page: Int)

    /** Answers each call when the test says so. Calls in [deaf] go on when cancelled, as a stuck host would. */
    private class Scripted {
        val calls = Channel<Call>(Channel.UNLIMITED)
        val cancelled = Channel<Call>(Channel.UNLIMITED)
        val deaf = HashSet<Call>()
        private val replies = HashMap<Call, ArrayDeque<CompletableDeferred<SearchReply<Title>>>>()

        suspend fun fetch(source: Instance, query: String, page: Int): SearchReply<Title> {
            val call = Call(source, query, page)
            val reply = CompletableDeferred<SearchReply<Title>>()
            replies.getOrPut(call) { ArrayDeque() }.addLast(reply)
            calls.send(call)
            return try {
                if (call in deaf) withContext(NonCancellable) { reply.await() } else reply.await()
            } catch (failure: CancellationException) {
                cancelled.trySend(call)
                throw failure
            }
        }

        /** Answers the earliest unanswered request for [call]. */
        fun answer(call: Call, vararg keys: String, hasMore: Boolean = false) =
            reply(call, SearchReply.Page(keys.map { Title(it) }, hasMore))

        fun reply(call: Call, reply: SearchReply<Title>) {
            replies.getValue(call).removeFirst().complete(reply)
        }

        fun replies(call: Call): List<CompletableDeferred<SearchReply<Title>>> = replies.getValue(call)

        fun assertNotAsked() = assertNull(calls.tryReceive().getOrNull())

        fun fail(call: Call, failure: Exception) {
            replies.getValue(call).removeFirst().completeExceptionally(failure)
        }
    }

    private class Bench(val scope: CoroutineScope, val host: Scripted, val search: SourceSearch<Instance, Title>) {
        fun results(source: Instance) = checkNotNull(search.state.value.of(source)) { "$source is not shown." }

        fun load(source: Instance) = assertIs<PageStatus.Loading>(results(source).status).job

        fun keys(source: Instance) = results(source).entries.map { it.key }

        suspend fun until(source: Instance, status: PageStatus) {
            search.state.first { it.of(source)?.status == status }
        }

        /** Waits until every load has ended, also those whose results are not wanted any more. */
        suspend fun settled() = scope.coroutineContext.job.children.toList().joinAll()
    }

    private fun searching(concurrency: Int = 5, body: suspend Bench.() -> Unit) = runBlocking {
        withTimeout(TIMEOUT) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val host = Scripted()
            try {
                Bench(scope, host, SourceSearch(scope, Title::key, concurrency, host::fetch)).body()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun equalEntriesOfTwoProfilesOnOneServerStayApart() = searching {
        val same = Title("/series/1", "One title")
        search.search("title", listOf(HOME, WORK))
        repeat(2) { host.calls.receive() }
        host.reply(Call(HOME, "title", 1), SearchReply.Page(listOf(same), hasMore = true))
        host.reply(Call(WORK, "title", 1), SearchReply.Page(listOf(same), hasMore = false))
        until(HOME, PageStatus.More)
        until(WORK, PageStatus.Complete)

        assertEquals(listOf(same), results(HOME).entries)
        assertEquals(listOf(same), results(WORK).entries)

        search.loadMore(HOME)
        assertEquals(Call(HOME, "title", 2), host.calls.receive())
        host.answer(Call(HOME, "title", 2), "/series/2")
        until(HOME, PageStatus.Complete)

        assertEquals(listOf("/series/1", "/series/2"), keys(HOME))
        assertEquals(listOf("/series/1"), keys(WORK))
    }

    @Test
    fun aSourceIsShownWhenItAnswersAndKeepsItsPlace() = searching {
        search.search("q", listOf(HOME, WORK))
        assertEquals(listOf(HOME, WORK), search.state.value.sources.map { it.source })
        assertEquals(setOf(Call(HOME, "q", 1), Call(WORK, "q", 1)), setOf(host.calls.receive(), host.calls.receive()))

        host.answer(Call(WORK, "q", 1), "w")
        until(WORK, PageStatus.Complete)

        assertIs<PageStatus.Loading>(results(HOME).status)
        assertEquals(listOf(HOME, WORK), search.state.value.sources.map { it.source })
    }

    @Test
    fun aSourceGivenTwiceIsAskedOnce() = searching {
        search.search("q", listOf(HOME, HOME.copy()))
        host.calls.receive()
        host.answer(Call(HOME, "q", 1), "a")
        settled()

        assertEquals(1, search.state.value.sources.size)
        host.assertNotAsked()
    }

    @Test
    fun aNewQueryCancelsTheEarlierOneAndIsSentVerbatim() = searching {
        search.search("old", listOf(HOME))
        host.calls.receive()
        search.search(" New ", listOf(HOME))

        assertEquals(Call(HOME, "old", 1), host.cancelled.receive())
        assertEquals(Call(HOME, " New ", 1), host.calls.receive())
        assertEquals(" New ", search.state.value.query)
    }

    @Test
    fun aLateAnswerToAnEarlierQueryChangesNothing() = searching {
        val old = Call(HOME, "old", 1)
        host.deaf += old
        search.search("old", listOf(HOME))
        host.calls.receive()
        search.search("new", listOf(HOME))
        host.calls.receive()
        host.answer(Call(HOME, "new", 1), "new")
        until(HOME, PageStatus.Complete)

        host.answer(old, "old", hasMore = true)
        settled()

        assertEquals(listOf("new"), keys(HOME))
        assertEquals(PageStatus.Complete, results(HOME).status)
    }

    @Test
    fun aLateAnswerToTheSameQueryAskedAgainChangesNothing() = searching {
        val call = Call(HOME, "q", 1)
        host.deaf += call
        search.search("q", listOf(HOME))
        host.calls.receive()
        val first = load(HOME)
        search.search("q", listOf(HOME))
        host.calls.receive()

        host.answer(call, "first")
        first.join()
        assertIs<PageStatus.Loading>(results(HOME).status)

        host.answer(call, "second")
        until(HOME, PageStatus.Complete)
        assertEquals(listOf("second"), keys(HOME))
    }

    @Test
    fun aBlankQueryClearsTheSearchAndAsksNoSource() = searching {
        search.search("q", listOf(HOME))
        host.calls.receive()
        search.search("  ", listOf(HOME))

        assertEquals(Call(HOME, "q", 1), host.cancelled.receive())
        settled()
        assertEquals(emptyList(), search.state.value.sources)
        host.assertNotAsked()
    }

    @Test
    fun pagesLoadOneAtATimeInOrder() = searching {
        search.search("q", listOf(HOME))
        host.calls.receive()
        search.loadMore(HOME)
        host.answer(Call(HOME, "q", 1), "a", "b", hasMore = true)
        until(HOME, PageStatus.More)
        assertEquals(1, results(HOME).pages)
        host.assertNotAsked()

        repeat(3) { search.loadMore(HOME) }
        assertEquals(Call(HOME, "q", 2), host.calls.receive())
        assertEquals(listOf("a", "b"), keys(HOME))
        host.answer(Call(HOME, "q", 2), "c")
        until(HOME, PageStatus.Complete)

        assertEquals(listOf("a", "b", "c"), keys(HOME))
        search.loadMore(HOME)
        search.retry(HOME)
        settled()
        host.assertNotAsked()
    }

    @Test
    fun entriesASourceRepeatsAreShownOnceWhereTheyCameFirst() = searching {
        search.search("q", listOf(HOME))
        host.calls.receive()
        host.answer(Call(HOME, "q", 1), "a", "b", "a", hasMore = true)
        until(HOME, PageStatus.More)
        search.loadMore(HOME)
        host.calls.receive()
        host.answer(Call(HOME, "q", 2), "b", "c", hasMore = true)
        until(HOME, PageStatus.More)

        assertEquals(listOf("a", "b", "c"), keys(HOME))
    }

    @Test
    fun aPageWithNothingNewEndsTheListingWhateverTheSourceSays() = searching {
        search.search("q", listOf(HOME, WORK))
        repeat(2) { host.calls.receive() }
        host.answer(Call(HOME, "q", 1), "a", hasMore = true)
        host.answer(Call(WORK, "q", 1), hasMore = true)
        until(HOME, PageStatus.More)
        until(WORK, PageStatus.Complete)
        search.loadMore(HOME)
        host.calls.receive()
        host.answer(Call(HOME, "q", 2), "a", hasMore = true)
        until(HOME, PageStatus.Complete)

        assertEquals(listOf("a"), keys(HOME))
        assertEquals(emptyList(), keys(WORK))
    }

    @Test
    fun emptyUnsupportedAndFailedSourcesAreToldApart() = searching {
        val broken = Instance("broken")
        search.search("q", listOf(HOME, WORK, broken, OTHER))
        repeat(4) { host.calls.receive() }
        host.answer(Call(HOME, "q", 1))
        host.reply(Call(WORK, "q", 1), SearchReply.Unsupported)
        host.fail(Call(broken, "q", 1), IllegalStateException("offline"))
        host.answer(Call(OTHER, "q", 1), "a")
        settled()

        assertEquals(PageStatus.Complete, results(HOME).status)
        assertEquals(PageStatus.Unsupported, results(WORK).status)
        assertEquals("offline", assertIs<PageStatus.Failed>(results(broken).status).cause.message)
        assertEquals(listOf("a"), keys(OTHER))

        search.retry(HOME)
        search.retry(WORK)
        search.loadMore(WORK)
        settled()
        host.assertNotAsked()
    }

    @Test
    fun aFailedPageIsRetriedOnlyWhenAskedAndKeepsEarlierPages() = searching {
        search.search("q", listOf(HOME, WORK))
        repeat(2) { host.calls.receive() }
        host.answer(Call(WORK, "q", 1), "w")
        host.answer(Call(HOME, "q", 1), "a", hasMore = true)
        until(HOME, PageStatus.More)
        until(WORK, PageStatus.Complete)
        val other = results(WORK)
        search.loadMore(HOME)
        host.calls.receive()
        host.fail(Call(HOME, "q", 2), IllegalStateException("throttled"))
        settled()

        assertIs<PageStatus.Failed>(results(HOME).status)
        assertEquals(listOf("a"), keys(HOME))
        search.loadMore(HOME)
        settled()
        host.assertNotAsked()

        search.retry(HOME)
        assertEquals(Call(HOME, "q", 2), host.calls.receive())
        host.answer(Call(HOME, "q", 2), "b")
        until(HOME, PageStatus.Complete)
        assertEquals(listOf("a", "b"), keys(HOME))
        assertSame(other, results(WORK))
    }

    @Test
    fun stoppingKeepsWhatArrivedAndARetryIgnoresTheStoppedAnswer() = searching {
        val next = Call(HOME, "q", 2)
        host.deaf += next
        search.search("q", listOf(HOME, WORK))
        repeat(2) { host.calls.receive() }
        host.answer(Call(HOME, "q", 1), "a", hasMore = true)
        until(HOME, PageStatus.More)
        search.loadMore(HOME)
        host.calls.receive()
        val stopped = load(HOME)

        search.stop()
        assertEquals(PageStatus.Stopped, results(HOME).status)
        assertEquals(PageStatus.Stopped, results(WORK).status)
        assertEquals(Call(WORK, "q", 1), host.cancelled.receive())

        search.retry(HOME)
        assertEquals(next, host.calls.receive())
        host.answer(next, "stopped")
        stopped.join()
        assertEquals(listOf("a"), keys(HOME))
        assertIs<PageStatus.Loading>(results(HOME).status)

        host.answer(next, "b")
        until(HOME, PageStatus.Complete)
        assertEquals(listOf("a", "b"), keys(HOME))
    }

    @Test
    fun aCancelledCallIsQuietAndResumingDoesNotRepeatIt() = searching {
        search.search("seed", listOf(HOME))
        val call = host.calls.receive()
        host.fail(call, CancellationException("cancelled by the caller"))
        settled()
        assertEquals(PageStatus.Cancelled, results(HOME).status)
        search.resume()
        assertEquals(PageStatus.Cancelled, results(HOME).status)
        search.retry(HOME)
        assertEquals(call, host.calls.receive())
        host.answer(call, "a")
        until(HOME, PageStatus.Complete)
    }

    @Test
    fun aTimeoutInsideTheSourceIsReportedSeparately() = runBlocking {
        withTimeout(TIMEOUT) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val search = SourceSearch<Instance, Title>(scope, Title::key) { _, _, _ ->
                withTimeout(1.milliseconds) { awaitCancellation() }
            }
            search.search("q", listOf(HOME))
            scope.coroutineContext.job.children.toList().joinAll()

            assertEquals(PageStatus.TimedOut, search.state.value.sources.single().status)
            scope.cancel()
        }
    }

    @Test
    fun closingTheOwnerEndsLoadsWithoutCallingThemFailed() = searching {
        search.search("q", listOf(HOME))
        host.calls.receive()
        val load = load(HOME)
        scope.cancel()
        load.join()

        assertIs<PageStatus.Loading>(results(HOME).status)
    }

    @Test
    fun onlyAsManySourcesAsAllowedAreAskedAtOnce() = searching(concurrency = 1) {
        search.search("old", listOf(HOME, WORK))
        assertEquals(Call(HOME, "old", 1), host.calls.receive())
        repeat(10) { yield() }
        host.assertNotAsked()
        host.fail(Call(HOME, "old", 1), IllegalStateException())
        assertEquals(Call(WORK, "old", 1), host.calls.receive())

        // Cancelled loads, running or waiting, leave their turn to the new query.
        search.search("new", listOf(OTHER))
        assertEquals(Call(OTHER, "new", 1), host.calls.receive())
    }

    @Test
    fun searchesFromSeveralThreadsLeaveOneCompleteSearch() = runBlocking {
        withTimeout(TIMEOUT) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val search = SourceSearch<Instance, Title>(scope, Title::key) { source, query, page ->
                SearchReply.Page(listOf(Title("${source.id} $query $page")), hasMore = page < 3)
            }
            List(8) { caller ->
                launch(Dispatchers.Default) {
                    repeat(200) {
                        search.search("$caller-$it", listOf(HOME, WORK))
                        search.loadMore(HOME)
                        if (it % 3 == 0) search.stop()
                        search.retry(WORK)
                    }
                }
            }.joinAll()
            search.search("last", listOf(HOME, WORK))
            repeat(2) { page ->
                search.state.first { state -> state.sources.all { it.status == PageStatus.More && it.pages == page + 1 } }
                search.loadMore(HOME)
                search.loadMore(WORK)
            }
            val state = search.state.first { state -> state.sources.all { it.status == PageStatus.Complete } }

            assertEquals("last", state.query)
            assertEquals(listOf(HOME, WORK), state.sources.map { it.source })
            state.sources.forEach { results ->
                assertEquals((1..3).map { "${results.source.id} last $it" }, results.entries.map { it.key })
            }
            scope.cancel()
        }
    }

    @Test
    fun stoppedLoadsAreResumedTogetherAndNothingElseIsAskedAgain() = searching {
        search.search("title", listOf(HOME, WORK, OTHER))
        repeat(3) { host.calls.receive() }
        host.answer(Call(HOME, "title", 1), "a")
        host.fail(Call(WORK, "title", 1), IllegalStateException())
        until(HOME, PageStatus.Complete)
        search.state.first { it.of(WORK)?.status is PageStatus.Failed }
        search.stop()
        assertEquals(PageStatus.Stopped, results(OTHER).status)

        search.resume()
        assertEquals(Call(OTHER, "title", 1), host.calls.receive())
        host.assertNotAsked()
        host.replies(Call(OTHER, "title", 1)).last().complete(SearchReply.Page(listOf(Title("o")), hasMore = false))
        until(OTHER, PageStatus.Complete)
        assertIs<PageStatus.Failed>(results(WORK).status)
        assertEquals(listOf("a"), keys(HOME))
    }

    @Test
    fun sourceThatIsNoLongerWantedLeavesWithItsResultsAndItsLoad() = searching {
        search.search("title", listOf(HOME, WORK))
        repeat(2) { host.calls.receive() }
        host.answer(Call(HOME, "title", 1), "a", hasMore = true)
        until(HOME, PageStatus.More)
        val load = load(WORK)

        search.retain { it == HOME }
        assertEquals(listOf(HOME), search.state.value.sources.map { it.source })
        load.join()
        assertEquals(Call(WORK, "title", 1), host.cancelled.receive())
        assertEquals(listOf("a"), keys(HOME))

        search.retain { false }
        assertEquals("title", search.state.value.query)
        search.loadMore(HOME)
        host.assertNotAsked()
    }

    private companion object {
        val HOME = Instance("home")
        val WORK = Instance("work")
        val OTHER = Instance("other")
        val TIMEOUT = 5.seconds
    }
}
