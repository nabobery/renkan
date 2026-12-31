package app.renkan.catalog

import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.library.LibraryController
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SyntheticSeed
import app.renkan.library.storage.contents
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import app.renkan.testing.Gate

/** Drives the controller with the library's real controller and database, and a scripted network. */
class RepositoryControllerTest {

    private fun catalog(vararg packages: String, key: String = "ab".repeat(32)): ByteArray =
        gzip(CatalogFixtures.store(packages.map { extension(it, listOf(source(it.hashCode().toLong()))) }, signingKey = key))

    /** One request the test answers when it chooses. */
    private class Request(val address: String) {
        val answer = CompletableDeferred<CatalogResponse>()

        fun reply(bytes: ByteArray) = answer.complete(CatalogResponse.Body(bytes))
        fun redirect(to: String) = answer.complete(CatalogResponse.Redirect(to))
        fun fail(problem: RefreshProblem) = answer.completeExceptionally(CatalogFetchException(problem))
    }

    /** Holds each request until the test answers it. A [deaf] one ignores cancellation, as a late reply does. */
    private class GatedTransport(private val deaf: Boolean = false) : CatalogTransport {
        val all = ConcurrentLinkedQueue<Request>()
        private val arrivals = ConcurrentHashMap<String, Channel<Request>>()

        private fun arrivalsAt(address: String) = arrivals.computeIfAbsent(address) { Channel(Channel.UNLIMITED) }

        /** Waits for the next request to [address] that no earlier call returned. */
        suspend fun next(address: String): Request = withTimeout(30.seconds) { arrivalsAt(address).receive() }

        override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse {
            val request = Request(address.text)
            all += request
            arrivalsAt(address.text).send(request)
            return if (deaf) withContext(NonCancellable) { request.answer.await() } else request.answer.await()
        }
    }

    private object SteppingClock : Clock {
        private val ticks = AtomicInteger()
        override fun now(): Instant = Instant.fromEpochSeconds(1_700_000_000L + ticks.incrementAndGet())
    }

    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    private class App(val library: LibraryController, val repositories: RepositoryController, val transport: GatedTransport) {
        val state get() = repositories.state.value

        suspend fun until(condition: (RepositoriesState) -> Boolean): RepositoriesState = withTimeout(30.seconds) { repositories.state.first(condition) }

        suspend fun idle(id: RepositoryId) = until { state -> state.repositories.none { it.id == id && it.refreshing } }

        /** Adds [address] and returns it once its first request arrived. */
        suspend fun add(address: String): Pair<RepositoryId, Request> {
            repositories.add(address)
            val request = transport.next(address)
            return until { state -> state.repositories.any { it.address == address } }.repositories.first { it.address == address }.id to request
        }

        suspend fun addWith(address: String, bytes: ByteArray): RepositoryId {
            val (id, request) = add(address)
            request.reply(bytes)
            until { state -> state.of(id)?.let { it.published != null && !it.refreshing } == true }
            return id
        }

        suspend fun refresh(id: RepositoryId): Request {
            repositories.refresh(id)
            return transport.next(checkNotNull(state.of(id)).address)
        }

        suspend fun packages(id: RepositoryId): List<String>? =
            library.openDatabase().read { it.catalog.catalog(id) }?.packages?.map { it.packageName }
    }

    /** Runs [body] with the library's and the repositories' production controllers over [path], and closes both. */
    private suspend fun app(
        path: String,
        transport: GatedTransport = GatedTransport(),
        deadline: Duration = 10.seconds * 60,
        clock: Clock = SteppingClock,
        body: suspend App.() -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope)
        val repositories = RepositoryController(library::openDatabase, scope, RepositoryFetcher(transport), library.packageFormat.host, clock, deadline)
        val app = App(library, repositories, transport)
        try {
            app.until { it.loaded }
            app.body()
        } finally {
            transport.all.forEach { it.fail(RefreshProblem.Unreachable) }
            withTimeout(30.seconds) {
                repositories.close()
                library.close()
            }
            scope.cancel()
        }
    }

    private val one = "https://one.example/index.pb"
    private val two = "https://two.example/index.pb"

    @Test
    fun aSlowRepositoryDoesNotHoldUpAFastOne() = libraryTest { path ->
        app(path) {
            val (slow, pending) = add(one)
            val fast = addWith(two, catalog("app.fast"))

            assertEquals(listOf("app.fast"), packages(fast))
            assertEquals(true, state.of(slow)?.refreshing)
            assertNull(state.of(slow)?.published)

            pending.reply(catalog("app.slow"))
            until { it.of(slow)?.published != null }
            assertEquals(listOf("app.slow"), packages(slow))
            assertEquals(listOf("app.fast"), packages(fast))
        }
    }

    @Test
    fun moreStalledRepositoriesThanRunAtOnceOnlyDelayTheRest() = libraryTest { path ->
        app(path) {
            val stalled = (1..8).map { add("https://stalled$it.example/index.pb") }
            repositories.add(one)
            val waiting = until { state -> state.repositories.any { it.address == one && it.refreshing } }.repositories.first { it.address == one }.id
            assertNull(withTimeoutOrNull(200.milliseconds) { transport.next(one) }, "All places are taken")

            repositories.cancelRefresh(stalled[3].first)
            transport.next(one).reply(catalog("app.one"))
            until { it.of(waiting)?.published != null }

            // The freed place is taken by a repository that stalls too, so each of these must free its own.
            add("https://stalled9.example/index.pb")
            repositories.add(two)
            repositories.setEnabled(stalled[4].first, false)
            transport.next(two)
            idle(waiting)
            repositories.refresh(waiting)
            repositories.remove(stalled[5].first)
            transport.next(one).reply(catalog("app.one"))
        }
    }

    @Test
    fun aLateFirstResponseDoesNotReplaceTheSecond() = libraryTest { path ->
        app(path, GatedTransport(deaf = true)) {
            val (id, late) = add(one)
            repositories.cancelRefresh(id)
            idle(id)
            refresh(id).reply(catalog("app.second"))
            until { it.of(id)?.published != null }

            late.reply(catalog("app.first"))
            // Closing waits for the late response to be dealt with.
            withTimeout(30.seconds) { repositories.close() }
            assertEquals(listOf("app.second"), packages(id))
        }
    }

    @Test
    fun responsesAfterRemovingDisablingOrAddingAgainChangeNothing() {
        for (end in listOf("remove", "disable", "disable and enable", "remove and add")) libraryTest { path ->
            app(path, GatedTransport(deaf = true)) {
                val id = addWith(one, catalog("app.kept"))
                val other = addWith(two, catalog("app.other"))
                val kept = state.of(id)
                val late = refresh(id)
                when (end) {
                    "remove" -> repositories.remove(id).also { until { it.of(id) == null } }
                    "disable" -> repositories.setEnabled(id, false).also { until { it.of(id)?.enabled == false } }
                    "disable and enable" -> {
                        repositories.setEnabled(id, false)
                        repositories.setEnabled(id, true)
                        addWith("https://after.example/index.pb", catalog("app.after"))
                    }
                    else -> {
                        repositories.remove(id)
                        val (again, request) = add(one)
                        assertNotEquals(id, again)
                        // Deaf to cancellation, so closing would wait for it without an answer.
                        request.fail(RefreshProblem.Unreachable)
                    }
                }
                late.reply(catalog("app.late"))
                // Closing waits for the late response to be dealt with.
                withTimeout(30.seconds) { repositories.close() }

                val after = library.openDatabase().read { it.catalog.repositories() }
                assertEquals(listOf("app.other"), packages(other), end)
                if (end.startsWith("remove")) {
                    assertNull(packages(id), end)
                    assertTrue(after.none { it.id == id }, end)
                } else {
                    assertEquals(listOf("app.kept"), packages(id), end)
                    assertEquals(kept?.refreshedAt, after.first { it.id == id }.refreshedAt, end)
                    assertNull(after.first { it.id == id }.failure, end)
                }
            }
            assertEquals(emptyList(), integrityProblems(path))
        }
    }

    @Test
    fun failedRefreshKeepsTheLastCatalogAcrossAnOfflineRestartWithoutARequest() = libraryTest { path ->
        var id: RepositoryId? = null
        app(path) {
            id = addWith(one, catalog("app.kept"))
            refresh(id).reply(catalog("app.damaged").dropLast(9).toByteArray())
            until { it.of(id)?.failure?.reason == RefreshProblem.InvalidIndex && it.of(id)?.refreshing == false }
            refresh(id).fail(RefreshProblem.Unreachable)
            until { it.of(id)?.failure?.reason == RefreshProblem.Unreachable }
        }
        val offline = GatedTransport()
        app(path, offline) {
            val stored = assertNotNull(state.of(assertNotNull(id)))
            assertEquals(RefreshProblem.Unreachable, stored.failure?.reason)
            assertTrue(assertNotNull(stored.failure).at > assertNotNull(stored.refreshedAt))
            repositories.open(id)
            assertEquals(listOf("app.kept"), until { it.opened?.catalog != null }.opened?.catalog?.packages?.map { it.packageName })
            assertEquals(emptyList(), offline.all.toList())

            refresh(stored.id).reply(catalog("app.recovered"))
            val recovered = until { state -> state.opened?.catalog?.packages?.single()?.packageName == "app.recovered" }
            assertNull(recovered.of(stored.id)?.failure)
        }
    }

    @Test
    fun cancellingKeepsTheCatalogAndReportsNoFailure() {
        for (again in listOf(false, true)) libraryTest { path ->
            app(path) {
                val id = addWith(one, catalog("app.kept"))
                refresh(id)
                repositories.cancelRefresh(id)
                idle(id)
                if (again) {
                    refresh(id).reply(catalog("app.new"))
                    idle(id)
                }
                // Closing waits for the cancelled refresh to be done with the database.
                withTimeout(30.seconds) { repositories.close() }
                assertEquals(listOf(if (again) "app.new" else "app.kept"), packages(id))
                assertNull(library.openDatabase().read { it.catalog.repository(id) }?.failure)
            }
        }
    }

    @Test
    fun cancellingOrDisablingWhileTheCatalogIsStoredKeepsTheLastOne() {
        for (stop in listOf("cancel", "disable")) for (arrived in listOf(true, false)) libraryTest { path ->
            // The controller reads the clock inside the transaction that stores what a refresh ended with.
            var whileStoring = {}
            val clock = object : Clock {
                override fun now(): Instant = SteppingClock.now().also { whileStoring() }
            }
            app(path, clock = clock) {
                val id = addWith(one, catalog("app.kept"))
                val kept = state.of(id)
                whileStoring = { if (stop == "cancel") repositories.cancelRefresh(id) else repositories.setEnabled(id, false) }
                refresh(id).let { if (arrived) it.reply(catalog("app.new")) else it.fail(RefreshProblem.Unreachable) }
                idle(id)
                withTimeout(30.seconds) { repositories.close() }

                assertEquals(listOf("app.kept"), packages(id), stop)
                val after = library.openDatabase().read { it.catalog.repository(id) }
                assertEquals(kept?.refreshedAt, after?.refreshedAt, stop)
                assertNull(after?.failure, stop)
            }
        }
    }

    @Test
    fun aRefreshCancelledWhileItAsksAsksNothing() = libraryTest { path ->
        var whileStoring = {}
        val clock = object : Clock {
            override fun now(): Instant = SteppingClock.now().also { whileStoring() }
        }
        app(path, clock = clock) {
            val (id, request) = add(one)
            val shown = CompletableDeferred<RepositoryQuestion?>()
            // The question is known by now, and the refresh has yet to record that it needs an answer.
            whileStoring = {
                repositories.cancelRefresh(id)
                shown.complete(state.of(id)?.question)
            }
            request.redirect("https://cdn.example/index.pb")
            assertNull(withTimeout(30.seconds) { shown.await() })
            withTimeout(30.seconds) { repositories.close() }
            assertNull(state.of(id)?.question)
        }
    }

    @Test
    fun aRepositoryAboutToBeDisabledOrRemovedIsNotRefreshed() {
        for (end in listOf("disable", "remove")) libraryTest { path ->
            app(path) {
                val id = addWith(one, catalog("app.kept"))
                val release = Gate("choosing what to change")
                repositories.choose { choices -> choices.also { release.pass(30.seconds) } }
                try {
                    if (end == "disable") repositories.setEnabled(id, false) else repositories.remove(id)
                    repositories.refresh(id)
                    assertEquals(false, state.of(id)?.refreshing, end)
                } finally {
                    release.release()
                }
                release.open()
                until { it.of(id)?.enabled != true }
                assertEquals(1, transport.all.size, end)

                if (end == "disable") {
                    repositories.setEnabled(id, true)
                    until { it.of(id)?.enabled == true }
                    refresh(id).reply(catalog("app.again"))
                    idle(id)
                    assertEquals(listOf("app.again"), packages(id))
                }
            }
        }
    }

    @Test
    fun closingWaitsForRefreshesAlreadyCancelled() = libraryTest { path ->
        app(path, GatedTransport(deaf = true)) {
            val (id, pending) = add(one)
            repositories.cancelRefresh(id)
            coroutineScope {
                val closing = async { repositories.close() }
                assertNull(withTimeoutOrNull(200.milliseconds) { closing.join() })
                pending.fail(RefreshProblem.Unreachable)
                withTimeout(30.seconds) { closing.await() }
            }
        }
    }

    @Test
    fun aRepositoryThatNeverFinishesTimesOut() = libraryTest { path ->
        app(path, deadline = 50.milliseconds) {
            val (id, _) = add(one)
            assertEquals(RefreshProblem.TimedOut, until { it.of(id)?.failure != null }.of(id)?.failure?.reason)
            assertEquals(false, idle(id).of(id)?.refreshing)
        }
    }

    @Test
    fun anotherOriginIsContactedOnlyAfterItIsAllowedAndThenRemembered() = libraryTest { path ->
        val elsewhere = "https://cdn.example/index.pb"
        app(path) {
            val (id, first) = add(one)
            first.redirect(elsewhere)
            val question = RepositoryQuestion.ContactOrigin(OriginUse.Redirect, "https://cdn.example")
            assertEquals(RefreshProblem.NeedsApproval, until { it.of(id)?.question == question }.of(id)?.failure?.reason)

            repositories.answer(id, question.copy(origin = "https://stale.example"), allow = true)
            assertEquals(question, state.of(id)?.question)
            repositories.answer(id, question, allow = false)
            until { it.of(id)?.question == null }
            assertEquals(listOf(one), transport.all.map { it.address })

            refresh(id).redirect(elsewhere)
            until { it.of(id)?.question == question }
            repositories.answer(id, question, allow = true)
            transport.next(one).redirect(elsewhere)
            transport.next(elsewhere).reply(catalog("app.cdn"))
            until { it.of(id)?.published != null }
        }
        app(path) {
            val id = state.repositories.single().id
            refresh(id).redirect(elsewhere)
            transport.next(elsewhere).reply(catalog("app.again"))
            until { it.of(id)?.packageCount == 1 && it.of(id)?.refreshing == false }
            assertEquals(listOf("app.again"), packages(id))
        }
    }

    @Test
    fun anotherSigningKeyReplacesTheCatalogOnlyOnceAccepted() = libraryTest { path ->
        app(path) {
            val id = addWith(one, catalog("app.kept", key = "old"))
            refresh(id).reply(catalog("app.new", key = "new"))
            val question = RepositoryQuestion.AcceptSigningKey("old", "new")
            // The question is asked only once it can be answered.
            assertEquals(false, until { it.of(id)?.question == question }.of(id)?.refreshing)
            repositories.answer(id, question, allow = true)
            assertEquals(listOf("app.kept"), packages(id))
            // Accepting one key accepts no other.
            transport.next(one).reply(catalog("app.newer", key = "newer"))
            val next = RepositoryQuestion.AcceptSigningKey("old", "newer")
            until { it.of(id)?.question == next }
            assertEquals(listOf("app.kept"), packages(id))

            repositories.answer(id, next, allow = true)
            transport.next(one).reply(catalog("app.newer", key = "newer"))
            until { it.of(id)?.published?.signingKey == "newer" }
            assertEquals(listOf("app.newer"), packages(id))
        }
    }

    @Test
    fun aCatalogThatCannotBeStoredLeavesTheLastOneAndSaysSo() = libraryTest { path ->
        var id: RepositoryId? = null
        app(path) { id = addWith(one, catalog("app.kept")) }
        rawExecute(path, "CREATE TRIGGER full BEFORE INSERT ON catalog_source WHEN NEW.name <> '' BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        app(path) {
            refresh(assertNotNull(id)).reply(catalog("app.new"))
            assertEquals(RefreshProblem.NotStored, until { it.of(id)?.failure != null }.of(id)?.failure?.reason)
            assertEquals(listOf("app.kept"), packages(id))
        }
    }

    @Test
    fun theLibraryIsUntouchedAndUsableWhileARepositoryStalls() = libraryTest { path ->
        val before = withLibrary(path) { db ->
            db.write { it.importEdition(SyntheticSeed.standard) }
            db.contents()
        }
        app(path) {
            val (id, _) = add(one)
            withTimeout(30.seconds) { library.state.first { it.loaded } }
            val edition = library.state.value.editions.single().id
            library.setFavorite(edition, true)
            withTimeout(30.seconds) { library.state.first { it.editions.single().favorite } }
            assertEquals(true, state.of(id)?.refreshing)
            repositories.remove(id)
            until { it.repositories.isEmpty() }
        }
        assertEquals(before, withLibrary(path) { it.contents() })
    }

    @Test
    fun aNameWithANulCharacterIsKeptWhole() = libraryTest { path ->
        val name = "before\u0000after"
        app(path) {
            val id = addWith(one, gzip(CatalogFixtures.store(listOf(extension("app.nul", listOf(source(1)), name = name)))))
            assertEquals(name, library.openDatabase().read { it.catalog.catalog(id) }?.packages?.single()?.name)
        }
    }

    @Test
    fun unusableAndRepeatedAddressesAreRefusedWithoutARequest() = libraryTest { path ->
        app(path) {
            addWith(one, catalog("app.one"))
            repositories.add(" HTTPS://ONE.example:443/index.pb ")
            assertEquals("You already added this repository.", until { it.notice != null }.notice)
            repositories.dismissNotice()
            repositories.add("http://one.example/index.pb")
            assertEquals("Enter the full https:// address of the repository's index.", state.notice)
            assertEquals(1, transport.all.size)
            assertEquals(1, state.repositories.size)
        }
    }

    @Test
    fun choicesAreKeptAcrossARestart() = libraryTest { path ->
        val choices = ContentChoices(setOf("en"), setOf(ContentKind.Nsfw))
        app(path) {
            repositories.choose { it.copy(languages = setOf("en")) }
            repositories.choose { it.copy(content = setOf(ContentKind.Nsfw)) }
            until { it.choices == choices }
        }
        app(path) { assertEquals(choices, state.choices) }
    }

    @Test
    fun anUnreadableLibraryLeavesRepositoriesUnavailable() = libraryTest { path ->
        rawExecute(path, "CREATE TABLE notes (body TEXT)")
        app(path) { assertEquals(false, state.available) }
    }
}

private fun RepositoriesState.of(id: RepositoryId?): SourceRepository? = repositories.firstOrNull { it.id == id }
