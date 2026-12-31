package app.renkan.library.offline

import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.AccountChangedException
import app.renkan.source.DownloadOpening
import app.renkan.source.DownloadSource
import app.renkan.source.FakeSecrets
import app.renkan.source.KeyStoreProblem
import app.renkan.source.ScriptedBody
import app.renkan.source.SiteCookies
import app.renkan.source.SourceAccess
import app.renkan.source.StreamingFakeSources
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A download goes on only as the account its copy's pages were kept as, and as another only once the person confirms the
 * account they were shown, also after a restart, a pause, a preemption or an account that went away unseen.
 */
class DownloadAccountTest {
    private val held = DownloadStatus.Waiting(DownloadWait.AccountChanged)

    /** Downloads the first page of [chapter] and stops the queue while page 1 streams, so the copy is partial. */
    private suspend fun QueueFixture.partial(chapter: ChapterId) {
        val body = stalled(1)
        val before = respond
        respond = { key, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else before(key, index) }
        enqueue(chapter)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        visible.value = false
        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        respond = before
        assertEquals(listOf(0), kept(chapter))
        assertEquals(DownloadStatus.Queued(), status(chapter))
    }

    /** Lets the queue run, and checks that the request of [chapter] waits for the person while nothing more was kept or asked for. */
    private suspend fun QueueFixture.waitsBeforeAnyPage(chapter: ChapterId, kept: List<Int> = listOf(0), asked: Int = 0) {
        visible.value = true
        untilStatus(chapter, held)
        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        delay(QueueFixture.QUIET)
        assertEquals(held, status(chapter))
        assertEquals(kept, kept(chapter))
        assertEquals(asked, requested.size, "pages asked for: $requested")
    }

    private suspend fun QueueFixture.tokenOf(chapter: ChapterId): AccountToken? = db.read { reader ->
        reader.offline.copyOf(chapter, reader.manifestRevisions(chapter).last().id)?.accountToken
    }

    private suspend fun QueueFixture.digests(chapter: ChapterId): List<String?> = db.read { reader -> reader.manifestRevisions(chapter).last().pages.map { it.contentSha256 } }

    /** Ends the sign-in of the source that runs, as an answer of its site does. */
    private fun QueueFixture.signInEnds() {
        (runner.started.last().start.access as SourceAccess.Sites).renew(site, "session", null)
    }

    /** Connects [source] again to the extension it has. */
    private suspend fun QueueFixture.reconnect(source: SourceInstanceId) {
        val (connection, origin) = db.read { reader ->
            val stored = checkNotNull(reader.remote.source(source))
            stored.connection to SourceOrigin(checkNotNull(stored.repositoryId), stored.signer)
        }
        gateway.reconnect(source, connection, origin)
    }

    /** Refuses every change of a request, so no change of an account can show its downloads wait. */
    private suspend fun QueueFixture.refuseHolds() =
        whenFree("CREATE TRIGGER refuse_hold BEFORE UPDATE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")

    private suspend fun QueueFixture.allowHolds() = whenFree("DROP TRIGGER refuse_hold")

    @Test
    fun aRequestThatKeptPagesAsAnotherAccountWaitsForThePersonAcrossARestart() = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                val source = source()
                val (chapter) = chapters(source)
                partial(chapter)
                gateway.changeSecret(source, "another")
                assertEquals(held, status(chapter))
                source to chapter
            }
        }
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                start()
                delay(QueueFixture.QUIET)
                assertEquals(emptyList(), requested, "a restart asks nothing")
                assertEquals(held, status(chapter))

                assertTrue(queue.resume(request(chapter)!!.id, held, gateway.account(source)))

                untilDownloaded(chapter)
                assertEquals(listOf("/b/1" to 1, "/b/1" to 2), requested)
            }
        }
    }

    @Test
    fun aPausedRequestThatKeptPagesWaitsForThePersonsConfirmationAfterAnotherAccount() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        val request = request(chapter)!!
        assertTrue(db.write { it.downloads.pause(request.id, DownloadState.Queued) })
        visible.value = true

        gateway.changeSecret(source, "another")

        assertEquals(held, status(chapter))
        assertFalse(queue.resume(request.id, DownloadStatus.Paused(DownloadPause.ByPerson)), "resuming the pause the person saw is not a confirmation")
        assertFailsWith<IllegalArgumentException> { queue.resume(request.id, held) }
        assertEquals(0, db.write { it.downloads.resumeAll() })
        delay(QueueFixture.QUIET)
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1), requested)

        assertTrue(queue.resume(request.id, held, gateway.account(source)))
        untilDownloaded(chapter)
    }

    @Test
    fun aPreemptedDownloadDoesNotGoOnAsAnotherAccount() = queueTest {
        val mine = source(0)
        val (chapter) = chapters(mine)
        val (theirs) = chapters(source(1))
        val body = stalled(1)
        respond = { key, index -> if (key == "/b/1" && index == 1 && requested.count { it == key to 1 } == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        // The person's chapter, whose listing keeps the other source in use until the account changed. Once nothing uses
        // the source, it would idle out and let the download go on under the old account first.
        val holding = AtomicBoolean(false)
        val listingTheirs = CompletableDeferred<Unit>()
        val theirsListed = CompletableDeferred<Unit>()
        listed = {
            if (holding.compareAndSet(true, false)) {
                listingTheirs.complete(Unit)
                withTimeout(10.seconds) { theirsListed.await() }
            }
        }
        enqueue(chapter)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        holding.set(true)
        val opening = scope.async { gateway.open(theirs) }
        withTimeout(10.seconds) { listingTheirs.await() }
        withTimeout(10.seconds) { queue.state.first { it.waitingForTurn } }
        gateway.changeSecret(mine, "another")
        theirsListed.complete(Unit)
        opening.await().close()

        untilStatus(chapter, held)
        delay(QueueFixture.QUIET)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1), requested.filter { it.first == "/b/1" })
    }

    @Test
    fun aDownloadOpenedJustAfterTheAccountChangedKeepsNothing() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        val opening = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        downloads = object : DownloadSource by gateway {
            override suspend fun openForDownload(chapterId: ChapterId): DownloadOpening {
                opening.complete(Unit)
                withTimeout(10.seconds) { proceed.await() }
                return gateway.openForDownload(chapterId)
            }
        }
        visible.value = true
        withTimeout(10.seconds) { opening.await() }
        gateway.changeSecret(source, "another")
        proceed.complete(Unit)

        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        delay(QueueFixture.QUIET)
        assertEquals(held, status(chapter))
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1), requested)
    }

    @Test
    fun aKeyChangeWhoseDownloadsCannotShowTheyWaitStillHoldsThemBeforeAnyPage() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        requested.clear()
        val accounts = gateway.accountsChanged.value
        refuseHolds()

        gateway.changeSecret(source, "another")

        assertEquals(accounts + 1, gateway.accountsChanged.value)
        assertEquals(DownloadStatus.Queued(), status(chapter), "the library refused to show it")
        allowHolds()
        waitsBeforeAnyPage(chapter)
    }

    @Test
    fun aSignOutWhoseDownloadsCannotShowTheyWaitKeepsNoPageSignedOut() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        requested.clear()
        refuseHolds()

        gateway.signOut(source)

        assertNull(secrets.kept[source])
        assertEquals(DownloadStatus.Queued(), status(chapter))
        allowHolds()
        waitsBeforeAnyPage(chapter)
    }

    @Test
    fun anAccountChangeBeforeTheFirstPageIsKeptLeavesTheRequestToTheNewAccount() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        val body = stalled(0)
        val stalling = AtomicBoolean(true)
        val before = respond
        respond = { key, index -> if (index == 0 && stalling.getAndSet(false)) body.image(QueueFixture.IMAGES[0].size.toLong()) else before(key, index) }
        enqueue(chapter)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        // A source that ends breaks off the page it was sending, as the end of its process does.
        runner.ending = { body.close() }

        gateway.changeSecret(source, "another")

        untilDownloaded(chapter)
        assertEquals(listOf(0, 1, 2), kept(chapter))
    }

    /**
     * Keeps the first page of a chapter, changes the source's account with [change] while nothing can show its downloads
     * wait, as when the app ends just after storing the account, and checks that the next start asks for no page until
     * the person confirms the account.
     */
    private fun changedThenRestarted(website: Boolean, change: suspend QueueFixture.(SourceInstanceId) -> Unit) = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                val source = if (website) website().also { signIn(it) } else source()
                val (chapter) = chapters(source)
                partial(chapter)
                refuseHolds()
                change(source)
                assertEquals(DownloadStatus.Queued(), status(chapter))
                stop()
                allowHolds()
                source to chapter
            }
        }
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                start()
                waitsBeforeAnyPage(chapter)

                assertTrue(queue.resume(request(chapter)!!.id, held, gateway.account(source)))

                untilDownloaded(chapter)
                assertEquals(listOf("/b/1" to 1, "/b/1" to 2), requested, "the person was asked once")
            }
        }
    }

    @Test
    fun aSignInFollowedByARestartHoldsTheDownload() = changedThenRestarted(website = true) { signIn(it) }

    @Test
    fun aKeyChangeFollowedByARestartHoldsTheDownload() = changedThenRestarted(website = false) { gateway.changeSecret(it, "another") }

    @Test
    fun aSignOutFollowedByARestartHoldsTheDownload() = changedThenRestarted(website = true) { gateway.signOut(it) }

    @Test
    fun aReconnectionFollowedByARestartHoldsTheDownload() = changedThenRestarted(website = false) { reconnect(it) }

    @Test
    fun cookiesThatCannotBeReadAfterARestartHoldTheDownloadsOnce() = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                val source = website()
                signIn(source)
                val (chapter) = chapters(source)
                partial(chapter)
                source to chapter
            }
        }
        secrets.unreadable += source
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                start()
                waitsBeforeAnyPage(chapter)
                assertEquals(AccountToken.None, gateway.account(source), "the source asks as nobody")

                assertTrue(queue.resume(request(chapter)!!.id, held, gateway.account(source)))

                untilDownloaded(chapter)
                assertEquals(listOf(0, 1, 2), kept(chapter), "the person was asked once")
            }
        }
    }

    @Test
    fun aDownloadAfterAStartWaitsForALockedKeyStoreWithoutSpendingAnAttempt() = libraryTest { path ->
        val secrets = FakeSecrets()
        val chapter = withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                val (chapter) = chapters(source())
                enqueue(chapter)
                chapter
            }
        }
        secrets.locked = KeyStoreProblem.Locked
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                start()
                untilStatus(chapter, DownloadStatus.Waiting(DownloadWait.SourceUnavailable))
                assertEquals(0, request(chapter)!!.attempts)
                assertEquals(emptyList(), requested)

                secrets.locked = null
                queue.sourcesHaveChanged()
                untilDownloaded(chapter)
                assertEquals(listOf(0, 1, 2), kept(chapter), "every page was kept")
                assertEquals(listOf(0, 1, 2), requested.map { it.second }, "each page was asked for once")
            }
        }
    }

    @Test
    fun aDownloadWaitingForALockedKeyStoreGoesOnOnceItAnswersWithoutAnySourceChange() = libraryTest { path ->
        val secrets = FakeSecrets()
        val chapter = withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                val (chapter) = chapters(source())
                enqueue(chapter)
                chapter
            }
        }
        secrets.locked = KeyStoreProblem.Locked
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                gateway.keyStoreRetries = listOf(50.milliseconds)
                start()
                untilStatus(chapter, DownloadStatus.Waiting(DownloadWait.SourceUnavailable))
                val reads = secrets.storeReads.get()
                until("the store is asked again while it is locked") { secrets.storeReads.get() > reads }
                assertEquals(DownloadStatus.Waiting(DownloadWait.SourceUnavailable), status(chapter))

                secrets.locked = null
                untilDownloaded(chapter)
                assertEquals(listOf(0, 1, 2), kept(chapter), "every page was kept")
                assertEquals(listOf(0, 1, 2), requested.map { it.second }, "each page was asked for once")
            }
        }
    }

    @Test
    fun aSignInThatEndedUnseenKeepsNoPageAsNobodyWhileItsEndIsBeingStored() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        val signedIn = tokenOf(chapter)
        requested.clear()
        val deleting = CompletableDeferred<Unit>()
        val delete = CompletableDeferred<Unit>()
        val deleted = CompletableDeferred<Unit>()
        secrets.deleting = { deleting.complete(Unit); delete.await() }
        secrets.deletedOne = { deleted.complete(Unit) }
        val bytes = QueueFixture.IMAGES[1]
        val body = ScriptedBody(bytes)
        respond = { _, _ ->
            signInEnds()
            withTimeout(10.seconds) { deleting.await() }
            body.image(bytes.size.toLong())
        }
        try {
            visible.value = true
            withTimeout(10.seconds) { body.closed.await() }
            val read = scope.async(start = CoroutineStart.UNDISPATCHED) { gateway.account(source) }
            assertNull(withTimeoutOrNull(QueueFixture.QUIET) { read.await() }, "the account is read once its end is stored")
            assertEquals(listOf(0), kept(chapter), "nothing is kept while the end of the sign-in is not stored")
            assertEquals(signedIn, tokenOf(chapter))
            assertEquals(DownloadStatus.Queued(), status(chapter))
            delete.complete(Unit)
            withTimeout(10.seconds) { deleted.await() }
            assertEquals(AccountToken.None, withTimeout(10.seconds) { read.await() })
        } finally {
            delete.complete(Unit)
        }
        untilStatus(chapter, held)
        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        assertEquals(listOf("/b/1" to 1), requested)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(signedIn, tokenOf(chapter))
        assertNull(digests(chapter)[1], "the page that came as anyone's establishes nothing")
        assertNull(secrets.kept[source])
    }

    @Test
    fun aSignInThatEndedUnseenAndCouldNotBeForgottenKeepsNoPageAsNobody() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        val signedIn = tokenOf(chapter)
        requested.clear()
        secrets.deleting = {
            secrets.deleting = {}
            throw IOException("refused")
        }
        respond = { _, index ->
            signInEnds()
            StreamingFakeSources.whole(QueueFixture.IMAGES[index])
        }

        waitsBeforeAnyPage(chapter, asked = 1)

        assertEquals(listOf("/b/1" to 1), requested)
        assertEquals(signedIn, tokenOf(chapter))
        assertNull(digests(chapter)[1])
        assertEquals(signedIn, SiteCookies.decodeStored(checkNotNull(secrets.kept[source]))?.token, "the device still keeps the sign-in")
        assertEquals(AccountToken.None, gateway.account(source))
    }

    @Test
    fun aSignInThatEndsWithTheListingAsksForNoImageAsNobody() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        val signedIn = tokenOf(chapter)
        val digest = digests(chapter)[0]
        requested.clear()
        val listedBefore = listings.get()
        listed = { signInEnds() }

        waitsBeforeAnyPage(chapter)

        assertEquals(listedBefore + 1, listings.get(), "the pages were listed once")
        assertEquals(listOf(digest, null, null), digests(chapter))
        assertEquals(signedIn, tokenOf(chapter))
    }

    @Test
    fun aSignInThatEndsInAnImagesAnswerEstablishesNoDigest() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        val signedIn = tokenOf(chapter)
        val digest = digests(chapter)[0]
        requested.clear()
        respond = { _, index ->
            signInEnds()
            StreamingFakeSources.whole(QueueFixture.IMAGES[index])
        }

        waitsBeforeAnyPage(chapter, asked = 1)

        assertEquals(listOf("/b/1" to 1), requested)
        assertEquals(listOf(digest, null, null), digests(chapter))
        assertEquals(signedIn, tokenOf(chapter))
    }

    @Test
    fun aSignInThatEndsJustBeforeAPageIsKeptKeepsNoPageAsIt() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        val signedIn = tokenOf(chapter)
        requested.clear()
        gateway.beforeAccountWrite = {
            gateway.beforeAccountWrite = {}
            signInEnds()
        }

        waitsBeforeAnyPage(chapter, asked = 1)

        assertEquals(signedIn, tokenOf(chapter))
    }

    @Test
    fun aSignInThatEndsJustBeforeItsConfirmationIsStoredIsNotConfirmed() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        val signedIn = tokenOf(chapter)
        signIn(source)
        assertEquals(held, status(chapter))
        // Starts the source as the new account.
        gateway.chapters(source, title)
        val shown = gateway.account(source)
        gateway.beforeAccountWrite = {
            gateway.beforeAccountWrite = {}
            signInEnds()
        }

        assertFailsWith<AccountChangedException> { queue.resume(request(chapter)!!.id, held, shown) }

        assertEquals(held, status(chapter))
        assertEquals(signedIn, tokenOf(chapter))
        assertEquals(AccountToken.None, gateway.account(source))
    }

    @Test
    fun aReconnectedServerSourceHoldsItsDownloadsUntilThePersonConfirms() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        val before = gateway.account(source)

        reconnect(source)

        assertEquals(held, status(chapter))
        assertEquals("key-0", secrets.key(source), "the key stays")
        val after = gateway.account(source)
        assertTrue(after != before && AccountToken.parseOrNull(after.value) == after)
        assertTrue(queue.resume(request(chapter)!!.id, held, after))
        visible.value = true
        untilDownloaded(chapter)
        assertEquals(listOf(0, 1, 2), kept(chapter))
    }

    @Test
    fun aServerSourceTurnedOffAndOnKeepsItsAccount() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        val before = gateway.account(source)

        db.write { it.remote.setSourceEnabled(source, false) }
        db.write { it.remote.setSourceEnabled(source, true) }

        assertEquals(before, gateway.account(source))
        visible.value = true
        untilDownloaded(chapter)
    }

    @Test
    fun aCompleteCopyThatLostAPageWaitsForThePersonAfterAnotherAccount() = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                val source = source()
                val (chapter) = chapters(source)
                enqueue(chapter)
                start()
                untilDownloaded(chapter)
                val copy = db.read { reader -> reader.offline.copyOf(chapter, reader.manifestRevisions(chapter).last().id)!!.id }
                stop()
                Files.delete(root.resolve(copy.value).resolve("2"))
                source to chapter
            }
        }
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                assertEquals(listOf(0, 1), kept(chapter))
                assertEquals(AccountToken.Legacy, tokenOf(chapter), "the copy keeps its account while it has a page")
                gateway.changeSecret(source, "another")

                db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Rule, now) }
                start()

                waitsBeforeAnyPage(chapter, kept = listOf(0, 1))
            }
        }
    }

    @Test
    fun aConfirmationOfAnAccountTheSourceNoLongerHasIsRefused() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        gateway.changeSecret(source, "second")
        val shown = gateway.account(source)
        val id = request(chapter)!!.id

        gateway.changeSecret(source, "third")

        assertFailsWith<AccountChangedException> { queue.resume(id, held, shown) }
        assertEquals(held, status(chapter))
        assertEquals(AccountToken.Legacy, tokenOf(chapter))
        visible.value = true
        delay(QueueFixture.QUIET)
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1), requested)

        assertTrue(queue.resume(id, held, gateway.account(source)))
        untilDownloaded(chapter)
        assertEquals(listOf(0, 1, 2), kept(chapter))
    }

    @Test
    fun selectingAChapterWaitingForTheNewAccountConfirmsItsPartialCopy() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val chapter = ids.first()
        partial(chapter)
        val original = checkNotNull(request(chapter))
        gateway.changeSecret(source, "another")
        val shown = gateway.account(source)
        assertEquals(held, status(chapter))
        assertTrue(tokenOf(chapter) != shown)

        val downloads = DownloadController(db, gateway, queue, scope)
        val choice = ChapterChoice.Selected(edition, listOf(chapter))
        assertEquals(ids.drop(1), downloads.preview(source, ChapterChoice.Next(edition, 5)).first())
        val preview = checkNotNull(downloads.preview(source, choice).first())
        assertEquals(listOf(chapter), preview)
        downloads.start(AccountConfirmation(source, shown), choice, preview.size)
        assertEquals("Added 1 chapter.", downloads.message.first { it != null })
        assertEquals(original.id, request(chapter)?.id)
        assertEquals(DownloadStatus.Queued(), status(chapter))
        assertEquals(shown, tokenOf(chapter))
        assertEquals(listOf(0), kept(chapter))
        assertEquals(emptyList(), downloads.preview(source, choice).first())
    }

    @Test
    fun aPersonsRequestAsTheAccountTheySawConfirmsItAndARulesNeverDoes() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        gateway.changeSecret(source, "another")
        assertTrue(queue.cancel(request(chapter)!!.id, DownloadState.Waiting))
        requested.clear()

        db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Rule, now) }
        waitsBeforeAnyPage(chapter)
        assertTrue(queue.cancel(request(chapter)!!.id, DownloadState.Waiting))
        val before = gateway.account(source)
        gateway.changeSecret(source, "third")
        assertFailsWith<AccountChangedException> { queue.enqueue(source, before, listOf(chapter)) }
        assertNull(request(chapter))

        assertEquals(DownloadStatus.Queued(), queue.enqueue(source, gateway.account(source), listOf(chapter)).single().status)

        untilDownloaded(chapter)
        assertEquals(listOf("/b/1" to 1, "/b/1" to 2), requested)
    }

    @Test
    fun aHeldRequestWhosePagesChangedFailsAsChangedOnceConfirmedAndThenTakesTheNewPages() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        val old = db.read { it.manifestRevisions(chapter).single().id }
        gateway.open(chapter, replacing = old).close()
        val new = db.read { it.manifestRevisions(chapter).last().id }
        visible.value = true
        untilStatus(chapter, DownloadStatus.Failed(DownloadFailure.PagesChanged))

        gateway.changeSecret(source, "another")
        assertEquals(held, status(chapter), "the hold replaces the failed request's reason")
        val id = request(chapter)!!.id

        assertTrue(queue.resume(id, held, gateway.account(source)))
        untilStatus(chapter, DownloadStatus.Failed(DownloadFailure.PagesChanged))
        assertTrue(db.write { it.downloads.usePages(id, DownloadState.Failed, new) })
        assertTrue(db.write { it.downloads.retry(id, DownloadState.Failed) })
        queue.wake()

        untilDownloaded(chapter)
        assertEquals(listOf(0, 1, 2), kept(chapter))
    }
}
