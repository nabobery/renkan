package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.library.index.ByteArraySink
import app.renkan.library.index.TestImages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceProfileId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.sourceIds
import app.renkan.testing.Gate
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Website sources through the real database and session sharing. The scripted source uses its access as the broker does. */
class WebsiteGatewayTest {
    private val packageName = "app.example.site"
    private val site = SiteOrigin.of("https://manga.example")!!
    private val images = SiteOrigin.of("https://img.manga.example")!!
    private val title = ListedTitle("/series/1", "Seed")

    private inner class Fixture(val db: LibraryDatabase, val scope: CoroutineScope) {
        val server = ScriptedServer().apply {
            titles = { _, _ -> request(site); ListedTitles(listOf(title), hasMore = false) }
            chapters = { request(site); ListedChapters("Seed", listOf(ListedChapter("/1", "One", 1f))) }
            pages = { request(site); listOf(SourcePage(0, "/1", null), SourcePage(1, "/2", null)) }
            image = { request(images); TestImages.png(30, 40L + it.index) }
        }
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        @Volatile var database: suspend () -> LibraryDatabase = { db }
        val gateway = SourceGateway({ database() }, SourceSessions(runner, scope), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)

        val access: SourceAccess.Sites get() = runner.started.last().start.access as SourceAccess.Sites

        /** What the broker does with a request, whatever the extension then makes of it. */
        fun request(to: SiteOrigin) {
            if (to in access.origins) return
            access.requests.refused(to)
            throw SourceFailure(SourceProblem.OriginNotApproved, to.address)
        }

        suspend fun source(profile: SourceProfileId = SourceProfileId.Default, sites: Set<SiteOrigin> = setOf(site)): SourceInstanceId = db.write {
            it.remote.addSource(SourceConfiguration(packageName, sourceIds[0], server = null, profile), it.approveExtension(packageName), SourceLabels("Site", "en"), sites)
        }

        suspend fun connection(id: SourceInstanceId) = db.read { it.remote.sourceTicket(id).connection }
        suspend fun opened(id: SourceInstanceId): ChapterId = gateway.keepForReading(gateway.chapters(id, title), "/1")
        suspend fun read(chapter: ChapterId) = gateway.open(chapter, null).let { pages -> suspend { index: Int ->
            ByteArraySink().also { sink -> pages.read(db.read { it.manifestRevisions(chapter).last() }.pages[index], sink) }.bytes().size
        } }
        fun cookies(value: String) = SiteCookies.signedIn(mapOf(site to "session=$value"))

        /**
         * Starts [change] in [stored] while the library's connection is busy, so that its write still waits when it first
         * suspends and it resumes after the write through [stored]. A write that ended before would return to it directly.
         */
        suspend fun <T> startHeld(stored: HeldDispatcher, change: suspend () -> T): Deferred<T> {
            val busy = Gate("the library's connection")
            val reading = CompletableDeferred<Unit>()
            val blocking = scope.async { db.read { reading.complete(Unit); busy.pass(10.seconds) } }
            try {
                withTimeout(10.seconds) { reading.await() }
                return CoroutineScope(stored).async(start = CoroutineStart.UNDISPATCHED) { change() }
            } finally {
                busy.release()
                blocking.await()
                busy.open()
            }
        }
    }

    /** Holds what would go on in it until [release]. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()
        private var released = false
        val holds = CompletableDeferred<Unit>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(held) {
                if (!released) {
                    held += context to block
                    holds.complete(Unit)
                    return
                }
            }
            Dispatchers.Default.dispatch(context, block)
        }

        fun release() = synchronized(held) {
            released = true
            held.forEach { (context, block) -> Dispatchers.Default.dispatch(context, block) }
        }
    }

    private fun websiteTest(body: suspend Fixture.() -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try { withTimeout(60.seconds) { Fixture(db, scope).body() } } finally { scope.cancel() }
        }
    }

    private suspend fun assertProblem(problem: SourceProblem, block: suspend () -> Unit) = assertEquals(problem, assertFailsWith<SourceFailure> { block() }.problem)

    @Test
    fun websiteStartsWithItsApprovedSitesAndNothingThatCouldSignIn() = websiteTest {
        val source = source()
        assertEquals(listOf(title), gateway.titles(source, SourceQuery.Popular, 1).titles)
        assertEquals(setOf(site), access.origins)
        assertNull(access.session.header(site))
        assertEquals(emptyMap(), runner.started.single().start.settings)
    }

    @Test
    fun lockedKeyStoreIsNoSignInAndKeepsTheCookies() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        val kept = secrets.kept.getValue(source)
        // A gateway that starts while the store is locked has read none of it yet.
        val fresh = SourceGateway({ db }, SourceSessions(runner, scope), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)
        secrets.locked = KeyStoreProblem.Denied
        val failure = assertFailsWith<SourceFailure> { fresh.titles(source, SourceQuery.Popular, 1) }
        assertEquals(SourceProblem.KeyStoreDenied, failure.problem)
        assertEquals(KeyStoreProblem.Denied, failure.keyStoreProblem())
        assertTrue(failure.notStarted)
        assertEquals(KeyStoreProblem.Denied, assertFailsWith<IOException> { fresh.isSignedIn(source) }.keyStoreProblem())
        assertEquals(kept, secrets.kept[source])

        secrets.locked = null
        assertEquals(listOf(title), fresh.titles(source, SourceQuery.Popular, 1).titles)
        assertEquals("session=one", access.session.header(site))
    }

    @Test
    fun refusedSiteIsNamedWhateverTheExtensionSaysAndWorksOnceAllowed() = websiteTest {
        val source = source()
        val honest = server.image
        server.image = { try { honest(it) } catch (_: SourceFailure) { throw SourceFailure(SourceProblem.Failed, "No image.") } }
        val chapter = opened(source)
        val read = read(chapter)
        val before = connection(source)
        assertProblem(SourceProblem.OriginNotApproved) { read(0) }
        assertEquals(listOf(images), gateway.asked(source))
        assertTrue(gateway.refusals.value > 0)

        gateway.approveSite(source, images)

        assertEquals(emptyList(), gateway.asked(source))
        assertTrue(read(0) > 0, "The chapter opened before goes on.")
        assertEquals(before, connection(source))
        assertEquals(1, runner.started.size)
    }

    @Test
    fun siteCountsAsAllowedOnlyOnceTheRunningSourceMayUseIt() = websiteTest {
        val source = source()
        gateway.titles(source, SourceQuery.Popular, 1)
        val stored = HeldDispatcher()
        val approving = startHeld(stored) { gateway.approveSite(source, images) }
        withTimeout(10.seconds) { stored.holds.await() }
        assertEquals(setOf(site, images), db.read { it.remote.siteOrigins(source) })
        val sites = CoroutineScope(Dispatchers.Default).async { gateway.sites(source) }
        assertNull(withTimeoutOrNull(200) { sites.await() })
        assertEquals(setOf(site), access.origins)
        stored.release()

        assertEquals(setOf(site, images), withTimeout(10.seconds) { sites.await() })
        assertEquals(setOf(site, images), access.origins)
        approving.await()
    }

    @Test
    fun failureAfterAnEarlierRefusalKeepsItsOwnReason() = websiteTest {
        val source = source()
        server.titles = { _, _ -> request(images); error("unreachable") }
        assertProblem(SourceProblem.OriginNotApproved) { gateway.titles(source, SourceQuery.Popular, 1) }
        server.titles = { _, _ -> throw SourceFailure(SourceProblem.ServerFailed) }
        assertProblem(SourceProblem.ServerFailed) { gateway.titles(source, SourceQuery.Popular, 1) }
        server.titles = { _, _ -> access.requests.signInAsked(); throw SourceFailure(SourceProblem.Failed) }
        assertProblem(SourceProblem.SignInNeeded) { gateway.titles(source, SourceQuery.Popular, 1) }
    }

    @Test
    fun extensionCannotInventAnUnapprovedSite() = reportedProblem(SourceProblem.OriginNotApproved)

    @Test
    fun extensionCannotInventASignInRequest() = reportedProblem(SourceProblem.SignInNeeded)

    @Test
    fun extensionCannotInventAnAddressRefusal() = reportedProblem(SourceProblem.AddressRefused)

    @Test
    fun extensionCannotInventAnAccountRefusal() = reportedProblem(SourceProblem.NotPermitted)

    private fun reportedProblem(problem: SourceProblem) = websiteTest {
        val source = source()
        val runner = SourceRunner { start ->
            val broker = SourceBroker(start.access, allowLoopbackHttp = false)
            val guest = object : SourceGuest {
                override val died = false
                override fun cancel(number: Int) = Unit
                override suspend fun end() = Unit
                override fun call(number: Int, kind: SourceCall, argument: ByteArray): SourceLine {
                    if (kind == SourceCall.Latest) {
                        val request = FetchRequest("GET", images.address, emptyList(), null)
                        broker.Exchange(request).run(ByteArrayOutputStream())
                    }
                    val bytes = SourceWire.bytes { FramedOutput(this).fail(SourceFailure(problem, images.address)) }
                    return object : SourceLine {
                        override val input = bytes.inputStream()
                        override val output get() = error("The guest only answers.")
                        override fun close() = input.close()
                    }
                }
            }
            SourceRelay(guest, broker, 5.seconds, imageDeadline = { error("No images requested.") })
        }
        val sessions = SourceSessions(runner, scope)
        val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)
        suspend fun failure(query: SourceQuery) = assertFailsWith<SourceFailure> { gateway.titles(source, query, 1) }
        try {
            val invented = failure(SourceQuery.Popular)
            assertEquals(emptySet(), invented.refused)
            assertEquals(emptyList(), gateway.asked(source))
            assertEquals(0L, gateway.refusals.value)
            assertEquals(SourceProblem.Failed, invented.problem)

            val refused = failure(SourceQuery.Latest)
            assertEquals(SourceProblem.OriginNotApproved, refused.problem)
            assertEquals(setOf(images), refused.refused)
            assertEquals(listOf(images), gateway.asked(source))
            assertEquals(1L, gateway.refusals.value)

            val later = failure(SourceQuery.Popular)
            assertEquals(SourceProblem.Failed, later.problem)
            assertEquals(emptySet(), later.refused)
            assertEquals(1L, gateway.refusals.value)
        } finally {
            sessions.end { true }
        }
    }

    @Test
    fun refusalDuringAnOverlappingCallCountsForBothCalls() = websiteTest {
        val source = source()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.titles = { query, _ ->
            if (query == SourceQuery.Latest) request(images)
            asked.complete(Unit)
            answer.await()
            throw SourceFailure(SourceProblem.Failed)
        }
        coroutineScope {
            val slow = async { assertFailsWith<SourceFailure> { gateway.titles(source, SourceQuery.Popular, 1) } }
            asked.await()
            assertProblem(SourceProblem.OriginNotApproved) { gateway.titles(source, SourceQuery.Latest, 1) }
            answer.complete(Unit)
            val failure = slow.await()
            assertEquals(SourceProblem.OriginNotApproved, failure.problem)
            assertEquals(setOf(images), failure.refused)
        }
    }

    @Test
    fun refusalOfAnotherCallDoesNotHideWhyThisOneFailed() = websiteTest {
        val source = source()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.titles = { query, _ ->
            if (query == SourceQuery.Latest) request(images)
            asked.complete(Unit)
            answer.await()
            throw SourceFailure(SourceProblem.TimedOut)
        }
        val slow = CoroutineScope(Dispatchers.Default).async { runCatching { gateway.titles(source, SourceQuery.Popular, 1) } }
        asked.await()
        assertProblem(SourceProblem.OriginNotApproved) { gateway.titles(source, SourceQuery.Latest, 1) }
        answer.complete(Unit)
        assertProblem(SourceProblem.TimedOut) { slow.await().getOrThrow() }
        assertEquals(listOf(images), gateway.asked(source))
    }

    @Test
    fun siteAllowedBeforeItsRefusalIsRecordedIsNotAskedFor() = websiteTest {
        val source = source()
        server.titles = { _, _ ->
            gateway.approveSite(source, images)
            access.requests.refused(images)
            throw SourceFailure(SourceProblem.Failed)
        }
        assertProblem(SourceProblem.OriginNotApproved) { gateway.titles(source, SourceQuery.Popular, 1) }
        assertEquals(emptyList(), gateway.asked(source))
        assertEquals(setOf(site, images), gateway.sites(source))
    }

    @Test
    fun emptyListFromASiteThatWantsASignInIsNoAnswer() = websiteTest {
        val source = source()
        server.titles = { _, _ -> access.requests.signInAsked(); ListedTitles(emptyList(), false) }
        assertProblem(SourceProblem.SignInNeeded) { gateway.titles(source, SourceQuery.Popular, 1) }
        server.chapters = { access.requests.signInAsked(); ListedChapters("Seed", emptyList()) }
        assertProblem(SourceProblem.SignInNeeded) { gateway.chapters(source, title) }
        server.titles = { _, _ -> access.requests.signInAsked(); ListedTitles(listOf(title), false) }
        assertEquals(listOf(title), gateway.titles(source, SourceQuery.Popular, 1).titles)
    }

    @Test
    fun siteRefusedWhileTheSourceStartsIsNamedAndCanBeAllowed() = websiteTest {
        val source = source()
        runner.starting = { start ->
            val access = start.access as SourceAccess.Sites
            if (images !in access.origins) {
                access.requests.refused(images)
                throw SourceFailure(SourceProblem.Failed, "It failed to start.")
            }
        }
        val before = gateway.refusals.value
        assertProblem(SourceProblem.OriginNotApproved) { gateway.titles(source, SourceQuery.Popular, 1) }
        assertEquals(listOf(images), gateway.asked(source))
        assertTrue(gateway.refusals.value > before)
        gateway.approveSite(source, images)
        assertEquals(listOf(title), gateway.titles(source, SourceQuery.Popular, 1).titles)
    }

    @Test
    fun removingASiteDropsTheAnswerOnItsWayAndEndsTheOpenChapter() = websiteTest {
        val source = source(sites = setOf(site, images))
        val read = read(opened(source))
        assertTrue(read(0) > 0)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.titles = { _, _ -> asked.complete(Unit); answer.await(); ListedTitles(listOf(title), false) }
        val listing = CoroutineScope(Dispatchers.Default).async { runCatching { gateway.titles(source, SourceQuery.Popular, 1) } }
        asked.await()
        val running = access

        gateway.removeSite(source, images)

        answer.complete(Unit)
        assertTrue(listing.await().isFailure)
        assertTrue(images !in running.origins)
        assertProblem(SourceProblem.Unavailable) { read(1) }
        assertProblem(SourceProblem.OriginNotApproved) { read(opened(source))(1) }
    }

    @Test
    fun signingInRestartsTheSourceAndLeavesTheOpenChapterUsable() = websiteTest {
        val source = source(sites = setOf(site, images))
        val read = read(opened(source))
        assertTrue(read(0) > 0)
        val before = connection(source)

        gateway.signIn(source, before, cookies("one"))

        assertTrue(read(1) > 0)
        assertEquals(2, runner.started.size)
        assertEquals("session=one", access.session.header(site))
        assertNull(access.session.header(images))
        assertEquals(before, connection(source))
        assertTrue("one" !in runner.started.last().start.settings.toString() && "one" !in access.toString())
    }

    @Test
    fun signInForASourceThatChangedMeanwhileIsNotStored() = websiteTest {
        val source = source()
        val before = connection(source)
        db.write { it.remote.setSourceEnabled(source, false) }
        assertFailsWith<LibraryStaleStateException> { gateway.signIn(source, before, cookies("one")) }
        db.write { it.remote.setSourceEnabled(source, true) }
        assertFailsWith<LibraryStaleStateException> { gateway.signIn(source, before, cookies("one")) }
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun signingOutWhileASignInIsStoredLeavesNothingOfIt() = websiteTest {
        val source = source()
        val storing = CompletableDeferred<Unit>()
        val stored = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); stored.await() }
        val before = connection(source)
        val signingIn = CoroutineScope(Dispatchers.Default).async { runCatching { gateway.signIn(source, before, cookies("one")) } }
        storing.await()
        val signingOut = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) { gateway.signOut(source) }
        stored.complete(Unit)
        signingIn.await()
        signingOut.await()
        assertEquals(emptyMap(), secrets.kept.toMap())
        gateway.titles(source, SourceQuery.Popular, 1)
        assertNull(access.session.header(site))
    }

    @Test
    fun signingOutForgetsTheSessionAndEndsWhatWasOpenedWithIt() = websiteTest {
        val source = source(sites = setOf(site, images))
        gateway.signIn(source, connection(source), cookies("one"))
        val read = read(opened(source))

        gateway.signOut(source)

        assertProblem(SourceProblem.Unavailable) { read(0) }
        gateway.titles(source, SourceQuery.Popular, 1)
        assertNull(access.session.header(site))
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun twoProfilesOfOneSiteKeepTheirOwnSessionsAlsoAfterARestart() = websiteTest {
        val first = source()
        val second = source(SourceProfileId("second"))
        gateway.signIn(first, connection(first), cookies("one"))
        gateway.signIn(second, connection(second), cookies("two"))
        val restarted = SourceGateway({ db }, SourceSessions(runner, CoroutineScope(Dispatchers.Default)), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)
        for (asking in listOf(gateway, restarted)) {
            for ((source, expected) in listOf(first to "one", second to "two")) {
                asking.titles(source, SourceQuery.Popular, 1)
                assertEquals("session=$expected", access.session.header(site))
            }
            runner.started.last().crashed = true
        }
    }

    @Test
    fun cookieAnAnswerRenewedIsStoredOnceTheCallIsOver() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        val stored = CompletableDeferred<Unit>()
        secrets.keptOne = { stored.complete(Unit) }
        server.titles = { _, _ -> access.renew(site, "session", "renewed"); ListedTitles(emptyList(), false) }
        gateway.titles(source, SourceQuery.Popular, 1)
        stored.await()
        assertEquals("session=renewed", assertNotNull(SiteCookies.decode(secrets.kept.getValue(source))).header(site))
    }

    @Test
    fun cookieAnAnswerEndedIsForgottenAlsoWhenTheCallFails() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        val deleted = CompletableDeferred<Unit>()
        secrets.deletedOne = { deleted.complete(Unit) }
        server.titles = { _, _ -> access.renew(site, "session", null); throw SourceFailure(SourceProblem.SignInNeeded) }
        assertProblem(SourceProblem.SignInNeeded) { gateway.titles(source, SourceQuery.Popular, 1) }
        deleted.await()
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun cookieThatCouldNotBeForgottenIsOverAndForgottenWithTheNextRequest() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        assertTrue(gateway.isSignedIn(source))
        secrets.deleting = { throw IOException("broken") }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(title), false) }
        gateway.titles(source, SourceQuery.Popular, 1)
        withTimeout(10.seconds) { gateway.endedSignIns.first { it == 1L } }
        assertFalse(gateway.isSignedIn(source))
        assertEquals(cookies("one"), SiteCookies.decode(secrets.kept.getValue(source)))

        val deleted = CompletableDeferred<Unit>()
        secrets.deletedOne = { deleted.complete(Unit) }
        secrets.deleting = {}
        gateway.titles(source, SourceQuery.Popular, 1)
        withTimeout(10.seconds) { deleted.await() }
        assertEquals(emptyMap(), secrets.kept.toMap())
        // What ran as the sign-in that ended may keep what it found as it, so the next request starts it again.
        assertEquals(2, runner.started.size)
    }

    @Test
    fun forgettingAgainNeverTakesALaterSignIn() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        secrets.deleting = { throw IOException("broken") }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(title), false) }
        gateway.titles(source, SourceQuery.Popular, 1)
        withTimeout(10.seconds) { gateway.endedSignIns.first { it == 1L } }
        gateway.signIn(source, connection(source), cookies("two"))
        secrets.deleting = {}
        server.titles = { _, _ -> ListedTitles(listOf(title), false) }
        repeat(2) { gateway.titles(source, SourceQuery.Popular, 1) }
        assertTrue(gateway.isSignedIn(source))
        assertEquals("session=two", access.session.header(site))
        assertEquals(cookies("two"), SiteCookies.decode(secrets.kept.getValue(source)))
    }

    @Test
    fun chapterOpenedBeforeASignOutReadsOnlyWhenNothingOfItWasListed() = websiteTest {
        val source = source(sites = setOf(site, images))
        gateway.signIn(source, connection(source), cookies("one"))
        val chapter = opened(source)
        read(chapter)(0)
        val (unlisted, listed) = List(2) { read(chapter) }
        assertTrue(listed(0) > 0)
        val sent = mutableListOf<String?>()
        val image = server.image
        server.image = { sent += access.session.header(site); image(it) }
        gateway.signOut(source)
        assertProblem(SourceProblem.Unavailable) { listed(1) }
        assertTrue(unlisted(1) > 0)
        assertEquals(listOf(null), sent.toList())
    }

    @Test
    fun storingARenewedCookieHoldsUpNeitherAnAnswerNorLeaving() = websiteTest {
        val source = source(sites = setOf(site, images))
        val read = read(opened(source))
        gateway.signIn(source, connection(source), cookies("one"))
        val storing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stored = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); release.await() }
        secrets.keptOne = { stored.complete(Unit) }
        server.image = { access.renew(site, "session", "renewed"); TestImages.png(30, 40) }
        assertTrue(read(0) > 0)
        storing.await()

        val asked = CompletableDeferred<Unit>()
        server.titles = { _, _ -> access.renew(site, "session", "again"); asked.complete(Unit); awaitCancellation() }
        val leaving = CoroutineScope(Dispatchers.Default).async { gateway.titles(source, SourceQuery.Popular, 1) }
        asked.await()
        leaving.cancelAndJoin()

        assertEquals(emptyList(), gateway.asked(source))
        assertEquals("session=one", assertNotNull(SiteCookies.decode(secrets.kept.getValue(source))).header(site))
        release.complete(Unit)
        stored.await()
    }

    @Test
    fun cookieRestoredWhileItsRenewalIsStoredIsTheOneKept() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        val storing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val restored = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); release.await() }
        secrets.keptOne = { if (SiteCookies.decode(secrets.kept.getValue(source)) == cookies("one")) restored.complete(Unit) }
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.titles = { _, _ -> asked.complete(Unit); answer.await(); access.renew(site, "session", "one"); ListedTitles(listOf(title), false) }
        val restoring = CoroutineScope(Dispatchers.Default).async { gateway.titles(source, SourceQuery.Popular, 1) }
        asked.await()
        server.titles = { _, _ -> access.renew(site, "session", "renewed"); ListedTitles(listOf(title), false) }
        gateway.titles(source, SourceQuery.Popular, 1)
        storing.await()
        answer.complete(Unit)
        restoring.await()
        release.complete(Unit)
        withTimeout(10.seconds) { restored.await() }
        assertEquals("session=one", access.session.header(site))
    }

    @Test
    fun cookieRenewedAfterItsCallWasOverIsStored() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        gateway.titles(source, SourceQuery.Popular, 1)
        val stored = CompletableDeferred<Unit>()
        secrets.keptOne = { stored.complete(Unit) }
        assertTrue(access.renew(site, "session", "renewed"))
        withTimeout(10.seconds) { stored.await() }
        assertEquals(cookies("renewed"), SiteCookies.decode(secrets.kept.getValue(source)))
    }

    @Test
    fun answerToAnEarlierStartOfTheSourceChangesNoCookie() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        gateway.titles(source, SourceQuery.Popular, 1)
        val earlier = access
        runner.started.last().crashed = true
        gateway.titles(source, SourceQuery.Popular, 1)
        assertTrue(earlier !== access && earlier.session === access.session)
        assertFalse(earlier.renew(site, "session", "late"))
        assertFalse(earlier.renew(site, "session", null))
        assertEquals("session=one", access.session.header(site))
        gateway.removeSite(source, site)
        assertFalse(earlier.renew(site, "session", "late"))
    }

    @Test
    fun cookieThatCannotBeStoredLeavesTheAnswerAndTheNextOne() = websiteTest {
        val source = source(sites = setOf(site, images))
        val read = read(opened(source))
        gateway.signIn(source, connection(source), cookies("one"))
        val failing = CompletableDeferred<Unit>()
        secrets.keeping = { failing.complete(Unit); error("broken") }
        server.image = { access.renew(site, "session", "renewed"); TestImages.png(30, 40L + it.index) }
        assertTrue(read(0) > 0)
        failing.await()
        assertTrue(read(1) > 0)
        assertEquals("session=renewed", access.session.header(site))
        gateway.signOut(source)
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun noPagesFromASiteThatWantsASignInAreNoAnswer() = websiteTest {
        val source = source(sites = setOf(site, images))
        val honest = server.pages
        val chapter = opened(source)
        server.pages = { access.requests.signInAsked(); emptyList() }
        assertProblem(SourceProblem.SignInNeeded) { gateway.open(chapter, null) }

        server.pages = honest
        read(chapter)
        val again = read(chapter)
        server.pages = { access.requests.signInAsked(); emptyList() }
        assertProblem(SourceProblem.SignInNeeded) { again(0) }
        server.pages = honest
        assertTrue(again(0) > 0)
    }

    @Test
    fun siteRemovedBeforeItsApprovalReachedTheSourceStaysRemoved() = websiteTest {
        val source = source()
        gateway.titles(source, SourceQuery.Popular, 1)
        val stored = HeldDispatcher()
        val approving = startHeld(stored) { gateway.approveSite(source, images) }
        withTimeout(10.seconds) { stored.holds.await() }
        assertEquals(setOf(site, images), db.read { it.remote.siteOrigins(source) })

        val removing = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) { gateway.removeSite(source, images) }
        stored.release()
        withTimeout(10.seconds) { approving.await(); removing.await() }
        assertEquals(setOf(site), access.origins)
        gateway.titles(source, SourceQuery.Popular, 1)

        assertEquals(2, runner.started.size)
        assertEquals(setOf(site), access.origins)
    }

    @Test
    fun signingOutThatTheLibraryCannotStoreStillEndsWhatRunsWithTheSession() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        gateway.titles(source, SourceQuery.Popular, 1)
        assertEquals("session=one", access.session.header(site))

        database = { throw IOException("full") }
        assertFailsWith<IOException> { gateway.signOut(source) }
        database = { db }

        gateway.titles(source, SourceQuery.Popular, 1)
        assertNull(access.session.header(site))
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun whatWasListedBeforeASignInIsNotStoredOnceItIsOrMayBeReplaced() = listedBefore(
        change = { gateway.signIn(it, connection(it), cookies("two")) },
        fail = { secrets.keeping = { throw IOException("No space left") } },
        keptAfterFailure = "session=one",
        keptAfterSuccess = "session=two",
    )

    @Test
    fun whatWasListedBeforeASignOutIsNotStoredOnceItIsOrMayBeOver() = listedBefore(
        change = { gateway.signOut(it) },
        fail = { secrets.deletedOne = { database = { database = { db }; throw IOException("full") } } },
        keptAfterFailure = null,
        keptAfterSuccess = null,
    )

    /** A refresh has its answer but stored nothing yet when the person makes [change], which stores everything or, after [fail], not. */
    private fun listedBefore(change: suspend Fixture.(SourceInstanceId) -> Unit, fail: Fixture.() -> Unit, keptAfterFailure: String?, keptAfterSuccess: String?) {
        for (succeeds in listOf(true, false)) websiteTest {
            val source = source()
            gateway.signIn(source, connection(source), cookies("one"))
            val opened = gateway.chapters(source, title)
            val edition = gateway.add(opened, allowSameTitle = false).editionId
            val stored = db.read { it.remote.remoteChapters(edition) }
            val listed = server.chapters
            val answered = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            server.chapters = { listing ->
                database = {
                    database = { db }
                    answered.complete(Unit)
                    released.await()
                    db
                }
                listed(listing).let { it.copy(chapters = it.chapters + ListedChapter("/2", "Two", 2f)) }
            }
            val refreshing = CoroutineScope(Dispatchers.Default).async { runCatching { gateway.refresh(edition) } }
            withTimeout(10_000) { answered.await() }

            val ending = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<Unit>()
            server.ending = {
                ending.complete(Unit)
                ended.await()
            }
            if (!succeeds) fail()
            val changing = CoroutineScope(Dispatchers.Default).async { runCatching { change(source) } }
            withTimeout(10_000) { ending.await() }
            // The source still ends while the earlier answer is ready to be stored.
            released.complete(Unit)
            val early = withTimeoutOrNull(200) { refreshing.await() }
            ended.complete(Unit)

            assertFalse(early?.isSuccess == true)
            assertEquals(succeeds, withTimeout(10_000) { changing.await() }.isSuccess)
            assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { refreshing.await() }.exceptionOrNull() as? SourceFailure)?.problem)
            assertProblem(SourceProblem.Unavailable) { gateway.add(opened, allowSameTitle = true) }
            assertProblem(SourceProblem.Unavailable) { gateway.keepForReading(opened, "/1") }
            assertEquals(stored, db.read { it.remote.remoteChapters(edition) })

            assertEquals(1, gateway.refresh(edition))
            assertEquals(if (succeeds) keptAfterSuccess else keptAfterFailure, access.session.header(site))
        }
    }

    @Test
    fun siteChangeStoredBeforeItsCallerWasCancelledTakesEffectAndIsCounted() = websiteTest {
        val source = source()
        gateway.titles(source, SourceQuery.Popular, 1)
        val running = runner.started.single()

        for (approving in listOf(true, false)) {
            val counted = gateway.sourceChanges.value
            val stored = HeldDispatcher()
            val change = startHeld(stored) { if (approving) gateway.approveSite(source, images) else gateway.removeSite(source, images) }
            withTimeout(10.seconds) { stored.holds.await() }
            change.cancel()
            stored.release()
            assertTrue(runCatching { change.await() }.isFailure)

            assertEquals(if (approving) setOf(site, images) else setOf(site), db.read { it.remote.siteOrigins(source) })
            assertTrue(gateway.sourceChanges.value > counted, "The change was not counted.")
            assertEquals(if (approving) setOf(site, images) else setOf(site), running.start.access.let { it as SourceAccess.Sites }.origins)
        }
        assertFalse(running.alive, "The source went on after a site it used was taken back.")
    }

    @Test
    fun sourceWhoseSiteEndedTheSignInWhileItStartedIsStartedAgainBeforeItIsAsked() = websiteTest {
        val source = source()
        gateway.signIn(source, connection(source), cookies("one"))
        // As an extension that lists while it opens and keeps what it found, and whose site ends the sign-in in that answer.
        val kept = ConcurrentHashMap<SourceAccess, ListedTitles>()
        val ending = AtomicBoolean(true)
        runner.starting = { start ->
            val sites = start.access as SourceAccess.Sites
            kept[sites] = ListedTitles(listOf(ListedTitle(if (sites.session.header(site) != null) "/s/private" else "/s/public", "Title")), hasMore = false)
            if (ending.compareAndSet(true, false)) assertTrue(sites.renew(site, "session", null))
        }
        server.titles = { _, _ -> kept.getValue(access) }
        val before = runner.started.size

        assertEquals(listOf("/s/public"), gateway.titles(source, SourceQuery.Popular, 1).titles.map(ListedTitle::key))
        assertEquals(2, runner.started.size - before)
        assertFalse(runner.started[before].alive)
    }
}
