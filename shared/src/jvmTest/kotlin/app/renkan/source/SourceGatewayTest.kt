package app.renkan.source

import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.Sha256
import app.renkan.backup.RenkanCopy
import app.renkan.backup.manual
import app.renkan.library.Agreement
import app.renkan.library.index.ByteArraySink
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.PageSink
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.TestImages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.NewChapterRule
import app.renkan.library.storage.ReconnectionResult
import app.renkan.library.storage.RecoveryAttempt
import app.renkan.library.storage.RecoveryResult
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.SnapshotLimits
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.source.SourceFixture.KOMGA
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.sourceIds
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Asks scripted sources through the real library database and session sharing. */
class SourceGatewayTest {
    private val title = ListedTitle("/series/1", "Seed")
    private val images = listOf(TestImages.png(30, 40), TestImages.png(40, 30), TestImages.png(50, 50))

    private inner class Fixture(val db: LibraryDatabase, val path: String, scope: CoroutineScope) {
        val server = ScriptedServer().apply {
            titles = { _, _ -> ListedTitles(listOf(title), hasMore = true) }
            chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "1 - One", 1f), ListedChapter("/b/2", " ", 2.5f, listOf("Group, Inc", "Other")))) }
            pages = { List(images.size) { SourcePage(it, "https://library.example/p$it?token=${listings.incrementAndGet()}", null) } }
            image = { images[it.index] }
        }
        val listings = AtomicInteger()
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()

        @Volatile var code: ActiveCode? = SourceFixture.code()
        val sessions = SourceSessions(runner, scope)

        /** Runs each time before the gateway gets the library. */
        @Volatile var turning: suspend () -> Unit = {}
        val signals = mutableListOf<Pair<Boolean, Int>>()
        val gateway = SourceGateway({ turning(); db }, sessions, { ActivePackages { _, _ -> code } }, secrets) { strict ->
            signals += strict to db.read { reader -> reader.downloads.requests().count { it.origin == DownloadOrigin.Rule } }
            error("Scheduling refused")
        }

        suspend fun source(id: Int = 0, packageName: String = KOMGA): SourceInstanceId =
            db.addSource(sourceIds[id], packageName).also { secrets.kept[it] = "key-$id" }

        suspend fun turnOffAndOn(source: SourceInstanceId) {
            db.write { it.remote.setSourceEnabled(source, false) }
            db.write { it.remote.setSourceEnabled(source, true) }
        }

        suspend fun revision(chapter: ChapterId): ManifestRevision? = db.read { it.manifestRevisions(chapter).lastOrNull() }

        suspend fun ChapterPages.bytes(chapter: ChapterId, index: Int): ByteArray =
            ByteArraySink().also { read(revision(chapter)!!.pages[index], it) }.bytes()

        suspend fun opened(source: SourceInstanceId): ChapterId = gateway.keepForReading(gateway.chapters(source, title), "/b/1")
    }

    private fun gatewayTest(body: suspend Fixture.() -> Unit) = libraryTest { path ->
        withLibrary(path) { db ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                withTimeout(60_000) { Fixture(db, path, scope).body() }
            } finally {
                scope.cancel()
            }
        }
    }

    private suspend fun assertProblem(problem: SourceProblem, block: suspend () -> Unit) =
        assertEquals(problem, assertFailsWith<SourceFailure> { block() }.problem)

    @Test
    fun unsupportedImageAfterListingEstablishesNoPageAndLeavesTheChapterUnread() = gatewayTest {
        val source = source()
        val listed = gateway.titles(source, SourceQuery.Popular, 1).titles.single()
        val chapter = gateway.keepForReading(gateway.chapters(source, listed), "/b/1")
        val body = ByteArrayOutputStream()
        FramedOutput(body).apply {
            write(images.first())
            fail(SourceFailure(SourceProblem.Unsupported))
        }
        server.response = { RemotePageImage(FramedInput(body.toByteArray().inputStream())) }

        gateway.open(chapter).use { pages ->
            assertEquals(images.size, revision(chapter)!!.pages.size)
            assertProblem(SourceProblem.Unsupported) { pages.bytes(chapter, 0) }
        }
        assertEquals(0, revision(chapter)!!.pages.count { it.contentSha256 != null })
        assertFalse(db.read { it.readingProgress(chapter).completed })
    }

    @Test
    fun refreshingOneTitleSignalsOnlyNewRuleRequestsAfterCommit() = gatewayTest {
        val source = source()
        val edition = gateway.add(gateway.chapters(source, title), allowSameTitle = false).editionId
        db.write {
            it.settings.setNewChapters(edition, NewChapterRule.Queue)
            it.settings[DeviceSetting.UnmeteredOnly] = false
        }
        val listed = server.chapters
        server.chapters = { listing -> listed(listing).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "3", 3f)) } }
        assertEquals(1, gateway.refresh(edition))
        assertEquals(0, gateway.refresh(edition))
        assertEquals(listOf(false to 1), signals)
    }

    @Test
    fun openingAMissingChapterSignalsTheRuleAfterCommit() = gatewayTest {
        val source = source()
        val edition = gateway.add(gateway.chapters(source, title), allowSameTitle = false).editionId
        db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
        val listed = server.chapters
        server.chapters = { listing -> listed(listing).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "3", 3f)) } }
        val fresh = gateway.chapters(source, title)
        val chapter = gateway.keepForReading(fresh, "/b/3")
        assertEquals(DownloadOrigin.Rule, db.read { it.downloads.requestFor(chapter)?.origin })
        assertEquals(chapter, gateway.keepForReading(fresh, "/b/3"))
        assertEquals(listOf(true to 1), signals)
    }

    @Test
    fun aRecoveredChapterUsesOnlyTheConfirmedListingAndAccount() = gatewayTest {
        val source = source()
        val old = "$path-old"
        val previous = SourceLinkFixture.addSources(old).first()
        val limits = SnapshotLimits(100, 10_000)
        val (edition, rows) = withLibrary(old) { original ->
            val edition = original.write { writer ->
                val prior = SourceLinkFixture.listing(listOf("old-key"), title = title.title)
                writer.remote.addEdition(writer.remote.sourceTicket(previous), prior, ImportFixture.at).editionId
            }
            edition to original.backupSnapshot(limits)
        }
        val attempt = RecoveryAttempt("recover", Sha256("a".repeat(64)))
        assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, rows), limits, ImportFixture.at))
        val chapter = db.read { it.chapters(edition).single().id }
        assertTrue(runner.started.isEmpty())
        val requests = AtomicInteger()
        val chapters = server.chapters
        server.chapters = { requests.incrementAndGet(); chapters(it) }
        val found = gateway.chapters(source, title)
        val chosen = mapOf(chapter to "/b/2")
        val stale = gateway.reviewReconnection(found, edition, chosen, Agreement())
        gateway.changeSecret(source, "another")
        assertProblem(SourceProblem.Unavailable) { stale.confirm() }
        assertNull(db.read { it.remote.remoteEdition(edition) })
        val current = gateway.chapters(source, title)
        val confirmedRequests = requests.get()
        assertEquals(2, confirmedRequests)
        val cancelled = gateway.reviewReconnection(current, edition, chosen, Agreement())
        cancelled.cancel()
        assertProblem(SourceProblem.Unavailable) { cancelled.confirm() }
        assertNull(db.read { it.remote.remoteEdition(edition) })
        val confirmed = gateway.reviewReconnection(current, edition, chosen, Agreement())
        assertEquals(ReconnectionResult.Reconnected, confirmed.confirm())
        assertEquals(ReconnectionResult.AlreadyReconnected, confirmed.confirm())
        assertEquals(confirmedRequests, requests.get())
        assertEquals(chapter, gateway.keepForReading(current, "/b/2"))
        assertEquals(confirmedRequests, requests.get())
        assertEquals(edition, db.read { it.remote.remoteEditionOf(chapter) })
        assertEquals(listOf(chapter), db.read { it.chapters(edition).map { chapter -> chapter.id } })
        assertEquals(0, listings.get())
        val asked = CompletableDeferred<ListedChapter>()
        val pages = server.pages
        server.pages = { asked.complete(it); pages(it) }
        gateway.open(chapter, replacing = null).close()
        assertEquals(confirmedRequests, requests.get())
        assertEquals(ListedChapter("/b/2", "", 2.5f, listOf("Group, Inc", "Other")), asked.await())
    }

    @Test
    fun sourceIsAskedWithoutItsKeyAndTheAnswerIsNotStored() = gatewayTest {
        val source = source()
        val asked = CompletableDeferred<Pair<SourceQuery, Int>>()
        server.titles = { query, page -> ListedTitles(listOf(title), hasMore = false).also { asked.complete(query to page) } }

        assertEquals(ListedTitles(listOf(title), hasMore = false), gateway.titles(source, SourceQuery.Search("seed"), 2))

        assertEquals(SourceQuery.Search("seed") to 2, asked.await())
        val start = runner.started.single().start
        assertEquals(mapOf("Address" to "https://library.example/komga", "API key" to ServerSignIn.PLACEHOLDER), start.settings)
        assertEquals("key-0", start.access.secret)
        assertEquals(sourceIds[0], start.sourceId)
        assertEquals(emptyList(), db.read { it.series() })
    }

    @Test
    fun aCallerDeadlineRemainsCancellation() = gatewayTest {
        val source = source()
        val entered = CompletableDeferred<Unit>()
        server.titles = { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        coroutineScope {
            val caller = async { withTimeout(1_000L) { gateway.titles(source, SourceQuery.Popular, 1) } }
            withTimeout(3_000) { entered.await() }
            assertFailsWith<TimeoutCancellationException> { caller.await() }
        }
    }

    @Test
    fun aDeadlineInsideStartupIsReportedOnceAndADeadlineInsideACallIsLocal() = gatewayTest {
        val source = source()
        var starts = 0
        runner.starting = { if (++starts == 1) withTimeout(1L) { awaitCancellation() } }
        val start = assertFailsWith<SourceFailure> { gateway.titles(source, SourceQuery.Popular, 1) }
        assertEquals(SourceProblem.TimedOut, start.problem)
        assertTrue(start.notStarted)
        assertEquals(1, starts)

        server.abilities = { withTimeout(1L) { awaitCancellation() } }
        val call = assertFailsWith<SourceFailure> { gateway.abilities(source) }
        assertEquals(SourceProblem.TimedOut, call.problem)
        assertFalse(call.notStarted)
        assertEquals(listOf(title), gateway.titles(source, SourceQuery.Popular, 1).titles)
    }

    @Test
    fun sourceThatMayOrCannotRunIsNamedAndNotStarted() = gatewayTest {
        val source = source()
        code = null
        assertProblem(SourceProblem.Unavailable) { gateway.titles(source, SourceQuery.Popular, 1) }
        code = SourceFixture.code(usesRuntime = true)
        assertProblem(SourceProblem.RuntimeUnsupported) { gateway.titles(source, SourceQuery.Popular, 1) }
        code = SourceFixture.code()
        secrets.kept.clear()
        assertProblem(SourceProblem.SignInNeeded) { gateway.titles(source, SourceQuery.Popular, 1) }
        db.write { it.remote.setSourceEnabled(source, false) }
        assertProblem(SourceProblem.Unavailable) { gateway.titles(source, SourceQuery.Popular, 1) }
        val unknown = source(packageName = "app.example.unknown")
        assertProblem(SourceProblem.Unsupported) { gateway.titles(unknown, SourceQuery.Popular, 1) }
        assertEquals(0, runner.started.size)
    }

    @Test
    fun lockedKeyStoreIsNoSignInAndKeepsTheKey() = gatewayTest {
        val source = source()
        secrets.locked = KeyStoreProblem.Locked
        val failure = assertFailsWith<SourceFailure> { gateway.titles(source, SourceQuery.Popular, 1) }
        assertEquals(SourceProblem.KeyStoreLocked, failure.problem)
        assertEquals(KeyStoreProblem.Locked, failure.keyStoreProblem())
        assertTrue(failure.notStarted)
        assertNull(failure.detail)
        assertEquals(0, runner.started.size)

        assertEquals(KeyStoreProblem.Locked, assertFailsWith<IOException> { gateway.changeSecret(source, "other") }.keyStoreProblem())
        val instance = db.read { it.remote.source(source)!! }
        val connection = db.read { it.remote.sourceTicket(source).connection }
        val reconnected = assertFailsWith<IOException> { gateway.reconnect(source, connection, SourceOrigin(instance.repositoryId!!, instance.signer)) }
        assertEquals(KeyStoreProblem.Locked, reconnected.keyStoreProblem())
        assertEquals(connection, db.read { it.remote.sourceTicket(source).connection })
        assertEquals("key-0", secrets.kept[source])

        secrets.locked = null
        gateway.titles(source, SourceQuery.Popular, 1)
        assertEquals("key-0", runner.started.single().start.access.secret)
    }

    @Test
    fun sourcesWaitingForTheKeyStoreShareOneCheckAndGoOnWithOneChange() = gatewayTest { waitingSourcesShareOneCheck() }

    private suspend fun Fixture.waitingSourcesShareOneCheck() = coroutineScope {
        val sources = listOf(source(0), source(1))
        secrets.locked = KeyStoreProblem.Locked
        val entered = Channel<Unit>(Channel.UNLIMITED)
        val answer = CompletableDeferred<Unit>()
        secrets.checking = {
            entered.send(Unit)
            answer.await()
        }
        gateway.keyStoreRetries = listOf(10.milliseconds)
        val changes = gateway.sourceChanges.value
        for (source in sources) assertProblem(SourceProblem.KeyStoreLocked) { gateway.titles(source, SourceQuery.Popular, 1) }
        withTimeout(10.seconds) { entered.receive() }
        // Taken while the one check waits at its start, where it has counted itself and nothing else can count.
        val sourceReads = secrets.storeReads.get() - secrets.checks.get()
        assertTrue(gateway.keyStoreChecking.value)

        // Asked again while the store's check runs, which joins it.
        val manual = async(start = CoroutineStart.UNDISPATCHED) { gateway.checkKeyStore() }
        // A wait of each source's own would have asked the store again by now.
        delay(300.milliseconds)
        assertTrue(entered.isEmpty, "One check runs for every waiting source.")
        assertEquals(1, secrets.checks.get())
        assertEquals(sourceReads, secrets.storeReads.get() - secrets.checks.get(), "The wait reads no source's secret.")

        secrets.locked = null
        answer.complete(Unit)
        assertEquals(KeyStoreCheck.Ready, manual.await())
        withTimeout(10.seconds) { gateway.sourceChanges.first { it > changes } }
        delay(200.milliseconds)
        assertEquals(changes + 1, gateway.sourceChanges.value, "An answer counts once, however many sources waited.")
        assertEquals(1, secrets.checks.get(), "The wait ended with the check that answered.")
        assertFalse(gateway.keyStoreChecking.value)
        for (source in sources) gateway.titles(source, SourceQuery.Popular, 1)
    }

    @Test
    fun aCheckWhoseCallerLeavesEndsTheWaitOnceAndALaterFailureWaitsAgain() = gatewayTest { leavingCallerEndsTheWaitOnce() }

    private suspend fun Fixture.leavingCallerEndsTheWaitOnce() = coroutineScope {
        val source = source()
        secrets.locked = KeyStoreProblem.Unreadable
        gateway.keyStoreRetries = listOf(1.hours)
        val failure = assertFailsWith<SourceFailure> { gateway.titles(source, SourceQuery.Popular, 1) }
        assertEquals(SourceProblem.KeyStoreUnreadable, failure.problem)
        assertEquals(KeyStoreProblem.Unreadable, failure.keyStoreProblem())
        assertTrue(failure.notStarted)

        val entered = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        secrets.checking = {
            entered.complete(Unit)
            answer.await()
        }
        val changes = gateway.sourceChanges.value
        val leaving = launch { gateway.checkKeyStore() }
        withTimeout(10.seconds) { entered.await() }
        leaving.cancelAndJoin()
        assertTrue(gateway.keyStoreChecking.value, "The check goes on for whatever else waits for it.")
        secrets.locked = null
        answer.complete(Unit)
        // Published once the check has settled the wait, so the count below starts after it.
        val checked = withTimeout(10.seconds) { gateway.keyStoreChecked.first { it.checks >= 1 } }
        assertEquals(CheckedKeyStore(1, KeyStoreCheck.Ready), checked)
        assertFalse(gateway.keyStoreChecking.value)
        assertEquals(changes + 1, gateway.sourceChanges.value)
        assertEquals(1, secrets.checks.get())
        assertEquals("key-0", secrets.kept[source])

        secrets.checking = {}
        secrets.locked = KeyStoreProblem.Locked
        gateway.keyStoreRetries = listOf(10.milliseconds)
        assertProblem(SourceProblem.KeyStoreLocked) { gateway.titles(source, SourceQuery.Popular, 1) }
        // Two checks that found it locked: the failure waits again, and the wait goes on.
        val locked = withTimeout(10.seconds) { gateway.keyStoreChecked.first { it.checks >= checked.checks + 2 } }
        assertEquals(KeyStoreCheck.Waiting(KeyStoreProblem.Locked), locked.answer)
        secrets.locked = null
        withTimeout(10.seconds) { gateway.sourceChanges.first { it > changes + 1 } }
        gateway.titles(source, SourceQuery.Popular, 1)
    }

    @Test
    fun checkAgainRightAfterACheckEndedAsksNothing() = gatewayTest {
        val time = TestTimeSource()
        gateway.keyStoreTime = time
        secrets.locked = KeyStoreProblem.Locked
        assertEquals(KeyStoreCheck.Waiting(KeyStoreProblem.Locked), gateway.checkKeyStore())
        secrets.locked = null
        time += 1.seconds
        assertEquals(KeyStoreCheck.Waiting(KeyStoreProblem.Locked), gateway.checkKeyStore(), "What the last check answered.")
        assertEquals(1, secrets.checks.get())
        time += 1.seconds
        assertEquals(KeyStoreCheck.Ready, gateway.checkKeyStore())
        assertEquals(2, secrets.checks.get())
    }

    @Test
    fun answerThatComesAfterThePermissionEndedIsDropped() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.pages = {
            asked.complete(Unit)
            answer.await()
            listOf(SourcePage(0, "/p", null))
        }
        val opening = scopeAsync { runCatching { gateway.open(chapter) } }
        withTimeout(10_000) { asked.await() }
        turnOffAndOn(source)
        answer.complete(Unit)

        assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { opening.await() }.exceptionOrNull() as SourceFailure).problem)
        assertNull(revision(chapter))
    }

    private fun <T> scopeAsync(block: suspend () -> T) = CoroutineScope(Dispatchers.Default).async { block() }

    @Test
    fun chapterOpenedFromABrowsedTitleIsStoredWithoutBeingAddedAndKeepsItsIdentityWhenAdded() = gatewayTest {
        val source = source()
        val listing = gateway.chapters(source, title)
        val chapter = gateway.keepForReading(listing, "/b/2")
        val edition = db.read { it.remote.remoteEditionOf(chapter) }!!
        assertTrue(db.read { !it.edition(edition)!!.added })
        assertEquals(listOf("1 - One", null), db.read { reader -> reader.remote.remoteChapters(edition).map { it.name } })
        assertEquals(listOf("1" to null, "2.5" to "Group, Inc, Other"), db.read { reader -> reader.chapters(edition).map { it.number to it.translation } })

        val added = gateway.add(listing, allowSameTitle = false)
        assertEquals(edition, added.editionId)
        assertEquals(RemoteAddOutcome.Added, added.outcome)
        assertEquals(chapter, gateway.keepForReading(listing, "/b/2"))
    }

    @Test
    fun chapterInTheLibraryIsAskedForWithItsNumberAndGroups() = gatewayTest {
        val source = source()
        val chapter = gateway.keepForReading(gateway.chapters(source, title), "/b/2")
        val asked = CompletableDeferred<ListedChapter>()
        val pages = server.pages
        server.pages = { asked.complete(it); pages(it) }
        gateway.open(chapter, replacing = null).close()
        assertEquals(ListedChapter("/b/2", "", 2.5f, listOf("Group, Inc", "Other")), asked.await())
    }

    @Test
    fun titleStoredBeforeIsAskedForAgainWhenItLacksTheChapter() = gatewayTest {
        val source = source()
        val before = opened(source)
        server.chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "1", 1f), ListedChapter("/b/3", "3", 3f))) }
        val fresh = gateway.chapters(source, title)
        val third = gateway.keepForReading(fresh, "/b/3")
        assertEquals(db.read { it.remote.remoteEditionOf(before) }, db.read { it.remote.remoteEditionOf(third) })
        assertProblem(SourceProblem.NotFound) { gateway.keepForReading(fresh, "/b/9") }
    }

    @Test
    fun missingChapterIsNotAskedForOverAnotherConnectionThanItsTitleWasListedOver() = gatewayTest {
        val source = source()
        val before = opened(source)
        val edition = db.read { it.remote.remoteEditionOf(before) }!!
        server.chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "1", 1f), ListedChapter("/b/3", "3", 3f))) }
        val fresh = gateway.chapters(source, title)
        val asked = AtomicInteger()
        server.chapters = { asked.incrementAndGet(); ListedChapters("Seed", listOf(ListedChapter("/b/3", "3", 3f))) }
        // The first turn finds that the chapter is missing, and the next one is to ask for it.
        val turns = AtomicInteger()
        turning = { if (turns.incrementAndGet() == 2) turnOffAndOn(source) }
        assertProblem(SourceProblem.Unavailable) { gateway.keepForReading(fresh, "/b/3") }
        assertEquals(2, turns.get())
        assertEquals(0, asked.get())
        assertEquals(listOf("/b/1", "/b/2"), db.read { it.remote.remoteChapters(edition) }.map { it.key })
    }

    @Test
    fun anotherEditionWithTheTitleIsAddedOnlyWhenThePersonSaysSo() = gatewayTest {
        val (one, two) = listOf(source(0), source(1))
        gateway.add(gateway.chapters(one, title), allowSameTitle = false)
        val other = gateway.chapters(two, title)
        assertFailsWith<SameTitleException> { gateway.add(other, allowSameTitle = false) }
        assertEquals(1, db.read { it.series() }.size)
        assertEquals(RemoteAddOutcome.Added, gateway.add(other, allowSameTitle = true).outcome)
        // The edition itself is no other one.
        assertEquals(RemoteAddOutcome.AlreadyInLibrary, gateway.add(gateway.chapters(one, title), allowSameTitle = true).outcome)
    }

    @Test
    fun aTitleFromABackupIsInTheLibraryWithoutAskingAboutAnotherOfItsName() = gatewayTest {
        val source = source()
        val kept = gateway.add(gateway.chapters(source, title), allowSameTitle = false).editionId
        rawExecute(
            path,
            "INSERT INTO import_collection (id, format) VALUES ('c', 'android')",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('${kept.value}', 'c', '7', '/series/1', 1)",
        )
        val other = source(1)
        gateway.add(gateway.chapters(other, title), allowSameTitle = true)

        val again = gateway.add(gateway.chapters(source, title), allowSameTitle = false)

        assertEquals(kept to RemoteAddOutcome.AlreadyInLibrary, again.editionId to again.outcome)
        assertTrue(again.imported)
        // Another edition of the name still asks, as an ordinary one does.
        assertFailsWith<SameTitleException> { gateway.add(gateway.chapters(other, title), allowSameTitle = false) }
    }

    @Test
    fun refreshCountsNewChaptersAndAnUnusableListingChangesNothing() = gatewayTest {
        val source = source()
        val edition = gateway.add(gateway.chapters(source, title), allowSameTitle = false).editionId
        val listed = server.chapters
        server.chapters = { listing -> listed(listing).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "3", 3f)) } }
        assertEquals(1, gateway.refresh(edition))
        val stored = db.read { it.remote.remoteChapters(edition) }
        assertEquals(3, stored.size)

        for (bad in listOf("/b/1", " ", "a\u0000b")) {
            server.chapters = { listing -> listed(listing).let { it.copy(chapters = it.chapters + ListedChapter(bad, "x", 9f)) } }
            assertProblem(SourceProblem.Failed) { gateway.refresh(edition) }
        }
        assertEquals(stored, db.read { it.remote.remoteChapters(edition) })
    }

    @Test
    fun pagesAreListedOnceKeepTheirFirstDigestsAndOpenAgainWithoutTheSource() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val pages = gateway.open(chapter)
        images.forEachIndexed { index, image -> assertContentEquals(image, pages.bytes(chapter, index)) }
        assertEquals(images.size, listings.get())
        val stored = revision(chapter)!!
        assertTrue(stored.pages.all { it.contentSha256 != null && it.size != null })
        assertTrue(stored.pages.none { "token" in it.entryName })

        server.pages = { throw SourceFailure(SourceProblem.Unreachable) }
        val offline = gateway.open(chapter)
        assertProblem(SourceProblem.Unreachable) { offline.bytes(chapter, 1) }
        server.pages = { List(images.size) { SourcePage(it, "/p", null) } }
        assertContentEquals(images[1], offline.bytes(chapter, 1))
        assertEquals(stored, revision(chapter))
    }

    @Test
    fun changedImageOrPageCountIsRefusedUntilThePersonReplacesThePages() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        gateway.open(chapter).bytes(chapter, 0)
        val first = revision(chapter)!!

        server.image = { images[2] }
        assertFailsWith<ChapterChangedException> { gateway.open(chapter).bytes(chapter, 0) }
        server.pages = { listOf(SourcePage(0, "/p", null)) }
        assertFailsWith<ChapterChangedException> { gateway.open(chapter).bytes(chapter, 1) }
        assertEquals(first, revision(chapter))

        val replaced = gateway.open(chapter, replacing = first.id)
        assertContentEquals(images[2], replaced.bytes(chapter, 0))
        assertEquals(listOf(2, 1), revision(chapter)!!.let { listOf(it.revision, it.pages.size) })
        assertNotEquals(first.pages[0].contentSha256, revision(chapter)!!.pages[0].contentSha256)
    }

    @Test
    fun openingFromBeforeTheSourceWasConnectedAgainReadsAndEstablishesNothingMore() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val pages = gateway.open(chapter)
        turnOffAndOn(source)
        assertProblem(SourceProblem.Unavailable) { pages.bytes(chapter, 0) }
        assertNull(revision(chapter)!!.pages[0].contentSha256)
        assertContentEquals(images[0], gateway.open(chapter).bytes(chapter, 0))

        // The permission ends while the image is on its way.
        val late = gateway.open(chapter)
        server.image = {
            turnOffAndOn(source)
            images[it.index]
        }
        assertProblem(SourceProblem.Unavailable) { late.bytes(chapter, 1) }
        assertNull(revision(chapter)!!.pages[1].contentSha256)

        // A page whose digest is known needs the permission just the same.
        server.image = { images[it.index] }
        val established = gateway.open(chapter)
        server.image = {
            turnOffAndOn(source)
            images[it.index]
        }
        assertProblem(SourceProblem.Unavailable) { established.bytes(chapter, 0) }
    }

    @Test
    fun sourceTurnedOffWhileItWaitsForAnotherOneIsNotStarted() = gatewayTest {
        val (one, two) = listOf(source(0), source(1))
        gateway.titles(one, SourceQuery.Popular, 1)
        val ending = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        server.ending = {
            ending.complete(Unit)
            ended.await()
        }
        val waiting = scopeAsync { runCatching { gateway.titles(two, SourceQuery.Popular, 1) } }
        // It has its permission by now, and starts once the other one ended.
        withTimeout(10_000) { ending.await() }
        db.write { it.remote.setSourceEnabled(two, false) }
        gateway.endWhatIsNotPermitted()
        ended.complete(Unit)

        assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { waiting.await() }.exceptionOrNull() as SourceFailure).problem)
        assertEquals(1, runner.started.size)
    }

    @Test
    fun twoInstancesWithTheSameKeysStaySeparateAndTakeTurns() = gatewayTest {
        val sources = listOf(source(0), source(1))
        val chapters = sources.map { opened(it) }
        assertEquals(2, chapters.toSet().size)
        gateway.open(chapters[0]).bytes(chapters[0], 0)
        assertNull(revision(chapters[1]))
        gateway.open(chapters[1]).bytes(chapters[1], 1)
        assertEquals(listOf(true, false, false), revision(chapters[0])!!.pages.map { it.contentSha256 != null })
        assertEquals(listOf(false, true, false), revision(chapters[1])!!.pages.map { it.contentSha256 != null })
        assertEquals(setOf("key-0", "key-1"), runner.started.map { it.start.access.secret }.toSet())
    }

    @Test
    fun newKeyIsUsedFromTheNextRequestOn() = gatewayTest {
        val source = source()
        gateway.titles(source, SourceQuery.Popular, 1)
        gateway.changeSecret(source, "another")
        gateway.titles(source, SourceQuery.Popular, 1)
        assertEquals(listOf("key-0", "another"), runner.started.map { it.start.access.secret })
    }

    @Test
    fun whatTheKeyBeforeListedIsNotStoredOnceAnotherIsOrMayBe() {
        for (saved in listOf(true, false)) gatewayTest {
            val source = source()
            val opened = gateway.chapters(source, title)
            val edition = gateway.add(opened, allowSameTitle = false).editionId
            val stored = db.read { it.remote.remoteChapters(edition) }
            val listed = server.chapters
            val answered = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            server.chapters = { listing ->
                turning = { if (answered.complete(Unit)) released.await() }
                listed(listing).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "3", 3f)) }
            }
            val refreshing = scopeAsync { runCatching { gateway.refresh(edition) } }
            withTimeout(10_000) { answered.await() }

            val ending = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<Unit>()
            server.ending = {
                ending.complete(Unit)
                ended.await()
            }
            if (!saved) secrets.keeping = { throw IOException("No space left") }
            val changing = scopeAsync { runCatching { gateway.changeSecret(source, "another") } }
            withTimeout(10_000) { ending.await() }
            assertEquals(if (saved) "another" else "key-0", secrets.key(source))
            // The source still ends while the earlier answer is ready to be stored.
            released.complete(Unit)
            val early = withTimeoutOrNull(200) { refreshing.await() }
            ended.complete(Unit)

            assertNull(early)
            assertEquals(saved, withTimeout(10_000) { changing.await() }.isSuccess)
            assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { refreshing.await() }.exceptionOrNull() as? SourceFailure)?.problem)
            assertProblem(SourceProblem.Unavailable) { gateway.add(opened, allowSameTitle = true) }
            assertProblem(SourceProblem.Unavailable) { gateway.keepForReading(opened, "/b/1") }
            assertEquals(stored, db.read { it.remote.remoteChapters(edition) })

            assertEquals(1, gateway.refresh(edition))
            assertEquals(if (saved) "another" else "key-0", runner.started.last().start.access.secret)
        }
    }

    @Test
    fun pagesListedForTheKeyBeforeAreNotStored() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val listed = server.pages
        val answered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        server.pages = { asked ->
            turning = { if (answered.complete(Unit)) released.await() }
            listed(asked)
        }
        val opening = scopeAsync { runCatching { gateway.open(chapter) } }
        withTimeout(10_000) { answered.await() }
        withTimeout(10_000) { gateway.changeSecret(source, "another") }
        released.complete(Unit)

        assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { opening.await() }.exceptionOrNull() as? SourceFailure)?.problem)
        assertNull(revision(chapter))
        gateway.open(chapter)
        assertEquals(images.size, revision(chapter)!!.pages.size)
    }

    @Test
    fun openChapterReadsOnWithAnotherKeyAndEstablishesNothingTheKeyBeforeWasSent() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val first = gateway.open(chapter)
        // The key changes while the image arrives.
        val bytes = ByteArraySink()
        val changing = object : PageSink by bytes {
            override fun begin(declaredBytes: Long?) {
                bytes.begin(declaredBytes)
                runBlocking { gateway.changeSecret(source, "another") }
            }
        }
        assertProblem(SourceProblem.Unavailable) { first.read(revision(chapter)!!.pages[0], changing) }
        assertNull(revision(chapter)!!.pages[0].contentSha256)

        val listed = server.pages
        val listing = AtomicInteger()
        server.pages = { listed(it).also { listing.incrementAndGet() } }
        assertContentEquals(images[1], first.bytes(chapter, 1))
        assertContentEquals(images[0], first.bytes(chapter, 0))
        // It was listed again for the other key, and only once.
        assertEquals(1, listing.get())
        assertEquals("another", runner.started.last().start.access.secret)
        // What it shows is still held to the pages stored before.
        server.pages = { listed(it).take(1) }
        gateway.changeSecret(source, "a-third")
        assertFailsWith<ChapterChangedException> { first.bytes(chapter, 2) }
        assertNull(revision(chapter)!!.pages[2].contentSha256)

        // Another permission still needs another opening, also when the key changed as well.
        turnOffAndOn(source)
        gateway.changeSecret(source, "a-fourth")
        server.pages = listed
        assertProblem(SourceProblem.Unavailable) { first.bytes(chapter, 2) }
        assertContentEquals(images[2], gateway.open(chapter).bytes(chapter, 2))
    }

    @Test
    fun readHeldUpBeforeItsImageSendsNothingTheKeyBeforeListedUnderTheNewKey() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val pages = gateway.open(chapter)
        val before = revision(chapter)!!.pages.map { it.id }
        val asked = CopyOnWriteArrayList<Pair<String, String>>()
        server.image = { page -> asked += page.url to runner.started.last().start.access.secret; images[page.index] }
        val heldUp = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        // The read has its listing and waits for the library before it gets the source.
        turning = { if (heldUp.complete(Unit)) go.await() }
        val reading = scopeAsync { runCatching { pages.bytes(chapter, 0) } }
        withTimeout(10_000) { heldUp.await() }
        withTimeout(10_000) { gateway.changeSecret(source, "another") }
        go.complete(Unit)

        assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { reading.await() }.exceptionOrNull() as? SourceFailure)?.problem)
        assertEquals(emptyList(), asked)
        // The next read lists the pages again as the new account and reads on.
        assertContentEquals(images[0], pages.bytes(chapter, 0))
        assertEquals(listOf("https://library.example/p0?token=4" to "another"), asked)
        assertEquals(before, revision(chapter)!!.pages.map { it.id })
    }

    @Test
    fun readWaitingForAnotherSourceToEndSendsNothingTheKeyBeforeListedUnderTheNewKey() = gatewayTest {
        val (source, other) = listOf(source(0), source(1))
        val chapter = opened(source)
        val pages = gateway.open(chapter)
        gateway.titles(other, SourceQuery.Popular, 1)
        val asked = CopyOnWriteArrayList<Pair<String, String>>()
        server.image = { page -> asked += page.url to runner.started.last().start.access.secret; images[page.index] }
        val ending = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        server.ending = {
            ending.complete(Unit)
            ended.await()
        }
        // The read has its listing and its permission, and waits for the other source to end before its own starts.
        val reading = scopeAsync { runCatching { pages.bytes(chapter, 0) } }
        withTimeout(10_000) { ending.await() }
        withTimeout(10_000) { gateway.changeSecret(source, "another") }
        ended.complete(Unit)

        assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { reading.await() }.exceptionOrNull() as? SourceFailure)?.problem)
        assertEquals(emptyList(), asked)
        assertContentEquals(images[0], pages.bytes(chapter, 0))
        assertEquals(listOf("https://library.example/p0?token=4" to "another"), asked)
    }

    @Test
    fun listingHeldUpBeforeItReachesTheSourceAsksNothingUnderTheNewKey() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        gateway.open(chapter).close()
        // Its pages are known, so this opening lists them only once a page is read.
        val pages = gateway.open(chapter)
        val asked = CopyOnWriteArrayList<String>()
        val listed = server.pages
        server.pages = { asked += "pages ${runner.started.last().start.access.secret}"; listed(it) }
        server.image = { page -> asked += "${page.url} ${runner.started.last().start.access.secret}"; images[page.index] }
        val heldUp = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        turning = { if (heldUp.complete(Unit)) go.await() }
        val reading = scopeAsync { runCatching { pages.bytes(chapter, 0) } }
        withTimeout(10_000) { heldUp.await() }
        withTimeout(10_000) { gateway.changeSecret(source, "another") }
        go.complete(Unit)

        assertEquals(SourceProblem.Unavailable, (withTimeout(10_000) { reading.await() }.exceptionOrNull() as? SourceFailure)?.problem)
        assertEquals(emptyList(), asked)
        assertContentEquals(images[0], pages.bytes(chapter, 0))
        assertEquals(listOf("pages another", "https://library.example/p0?token=4 another"), asked)
    }

    @Test
    fun closedChapterReadsNothingMoreAlsoWithAnotherKey() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val (closed, open) = List(2) { gateway.open(chapter) }
        assertContentEquals(images[0], closed.bytes(chapter, 0))
        closed.close()
        assertTrue(runCatching { closed.bytes(chapter, 1) }.isFailure)
        gateway.changeSecret(source, "another")
        val started = runner.started.size
        assertTrue(runCatching { closed.bytes(chapter, 1) }.isFailure)
        assertEquals(started, runner.started.size)
        // The permission is still the one it had.
        assertContentEquals(images[1], open.bytes(chapter, 1))
    }

    @Test
    fun sourceThatIsNoLongerPermittedEndsAndOneThatIsStays() = gatewayTest {
        val source = source()
        gateway.titles(source, SourceQuery.Popular, 1)
        gateway.endWhatIsNotPermitted()
        assertTrue(runner.started.single().alive)
        db.write { it.approveExtension(versionCode = 2) }
        gateway.endWhatIsNotPermitted()
        assertTrue(!runner.started.single().alive)
    }

    @Test
    fun cancelledRequestGivesTheSourceBack() = gatewayTest {
        val (one, two) = listOf(source(0), source(1))
        val asked = CompletableDeferred<Unit>()
        server.titles = { _, _ ->
            asked.complete(Unit)
            awaitCancellation()
        }
        val stalled = CoroutineScope(Dispatchers.Default).launch { gateway.titles(one, SourceQuery.Popular, 1) }
        withTimeout(10_000) { asked.await() }
        stalled.cancelAndJoin()
        server.titles = { _, _ -> ListedTitles(emptyList(), false) }
        withTimeout(10_000) { gateway.titles(two, SourceQuery.Popular, 1) }
        assertEquals(2, runner.started.size)
    }

    @Test
    fun retryAfterABodyThatEndedShortAsksForThePagesAgain() = gatewayTest {
        val source = source()
        val chapter = opened(source)
        val pages = gateway.open(chapter)
        val listed = server.pages
        val asked = AtomicInteger()
        server.pages = { asked.incrementAndGet(); listed(it) }
        // Addresses of the first listing have expired.
        server.response = { page ->
            if (page.url.substringAfter("token=").toInt() <= images.size) StreamingFakeSources.short(images[page.index]) else StreamingFakeSources.whole(images[page.index])
        }

        assertTrue(runCatching { pages.bytes(chapter, 0) }.isFailure)
        assertEquals(0, asked.get())
        assertContentEquals(images[0], pages.bytes(chapter, 0))
        assertEquals(1, asked.get())
        assertContentEquals(images[1], pages.bytes(chapter, 1))
        assertEquals(1, asked.get())
    }
}
