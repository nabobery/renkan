package app.renkan.library.offline

import androidx.sqlite.SQLiteException
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.source.DownloadOpening
import app.renkan.source.DownloadSource
import app.renkan.source.FakeSecrets
import app.renkan.source.SiteCookies
import app.renkan.source.SiteSessions
import app.renkan.source.StreamingFakeSources
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * A download that kept pages as one account goes on as another only once the person confirms it, also after a
 * restart, a pause or a preemption.
 */
class DownloadAccountTest {
    private val held = DownloadStatus.Waiting(DownloadWait.AccountChanged)

    /** Runs [sql] on a connection of its own once the queue's connection is not writing, since it waits for none. */
    private suspend fun QueueFixture.whenFree(sql: String) = until("the library is free for $sql") {
        try {
            rawExecute(path, sql)
            true
        } catch (busy: SQLiteException) {
            if (busy.message?.contains("database is locked") != true) throw busy
            false
        }
    }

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

    @Test
    fun aRequestThatKeptPagesAsAnotherAccountWaitsForThePersonAcrossARestart() = libraryTest { path ->
        val (source, chapter) = withLibrary(path) { db ->
            queueFixture(db, path) {
                val source = source()
                val (chapter) = chapters(source)
                partial(chapter)
                gateway.changeSecret(source, "another")
                assertEquals(held, status(chapter))
                stop()
                source to chapter
            }
        }
        withLibrary(path) { db ->
            queueFixture(db, path) {
                secrets.kept[source] = "another"
                start()
                delay(QueueFixture.QUIET)
                assertEquals(emptyList(), requested, "a restart asks nothing")
                assertEquals(held, status(chapter))

                assertTrue(queue.resume(request(chapter)!!.id, held))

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
        assertEquals(0, db.write { it.downloads.resumeAll() })
        delay(QueueFixture.QUIET)
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1), requested)

        assertTrue(queue.resume(request.id, held))
        untilDownloaded(chapter)
    }

    @Test
    fun aPreemptedDownloadDoesNotGoOnAsAnotherAccount() = queueTest {
        val mine = source(0)
        val (chapter) = chapters(mine)
        val (theirs) = chapters(source(1))
        val body = stalled(1)
        respond = { key, index -> if (key == "/b/1" && index == 1 && requested.count { it == key to 1 } == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        enqueue(chapter)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        val read = gateway.open(theirs)
        withTimeout(10.seconds) { queue.state.first { it.waitingForTurn } }
        gateway.changeSecret(mine, "another")
        read.close()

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
    fun anAccountChangeWhoseMarkCannotBeStoredDoesNotHappen() = queueTest {
        val source = source()
        val (chapter) = chapters(source)
        partial(chapter)
        val accounts = gateway.accountsChanged.value
        whenFree("CREATE TRIGGER refuse_mark BEFORE UPDATE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")

        assertFails { gateway.changeSecret(source, "another") }

        assertEquals("key-0", secrets.kept[source])
        assertEquals(accounts, gateway.accountsChanged.value)
        assertEquals(DownloadStatus.Queued(), status(chapter))
        whenFree("DROP TRIGGER refuse_mark")
        visible.value = true
        untilDownloaded(chapter)
    }

    @Test
    fun aSignOutWhoseMarkCannotBeStoredKeepsNoPageOfItsDownloadsUntilTheMarkIsStored() = queueTest {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        whenFree("CREATE TRIGGER refuse_mark BEFORE UPDATE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        assertFails { gateway.signOut(source) }
        assertEquals(DownloadStatus.Queued(), status(chapter))

        visible.value = true
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved } }
        assertEquals(listOf(0), kept(chapter), "nothing is kept signed out while the mark cannot be stored")

        whenFree("DROP TRIGGER refuse_mark")
        hideAndShow()
        untilStatus(chapter, held)
        withTimeout(10.seconds) { queue.state.first { it.running == null && it.stopped == null } }
        delay(QueueFixture.QUIET)
        assertEquals(held, status(chapter))
        assertEquals(listOf(0), kept(chapter), "the download waits for the person once the mark is stored")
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

        gateway.changeSecret(source, "another")

        untilDownloaded(chapter)
        assertEquals(listOf(0, 1, 2), kept(chapter))
    }

    /** Signs a website in, keeps the first page of its chapter, then signs out while the hold cannot be stored. */
    private suspend fun QueueFixture.signedOutUnheld(): Pair<SourceInstanceId, ChapterId> {
        val source = website()
        signIn(source)
        val (chapter) = chapters(source)
        partial(chapter)
        whenFree("CREATE TRIGGER refuse_mark BEFORE UPDATE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        assertFails { gateway.signOut(source) }
        stop()
        return source to chapter
    }

    @Test
    fun aSignOutWhoseHoldCouldNotBeStoredKeepsNoPageAfterARestartUntilTheHoldIsStored() = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db -> queueFixture(db, path, secrets) { signedOutUnheld() } }
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                // The site serves its pages to anyone signed out as well.
                assertFalse(gateway.isSignedIn(source))
                start()
                withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved } }
                assertEquals(listOf(0), kept(chapter), "nothing is kept signed out while the hold cannot be stored")
                assertEquals(DownloadStatus.Queued(), status(chapter))

                whenFree("DROP TRIGGER refuse_mark")
                queue.shown()
                untilStatus(chapter, held)
                withTimeout(10.seconds) { queue.state.first { it.running == null && it.stopped == null } }
                delay(QueueFixture.QUIET)
                assertEquals(held, status(chapter))
                assertEquals(listOf(0), kept(chapter))
                assertNull(secrets.kept[source], "what waited to be held is forgotten once it is")
            }
        }
    }

    @Test
    fun aSignInAfterARestartHoldsTheDownloadsOfASignOutWhoseHoldCouldNotBeStored() = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db -> queueFixture(db, path, secrets) { signedOutUnheld() } }
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                assertEquals(SiteSessions.UNCONFIRMED_SIGN_OUT, secrets.kept[source])
                assertEquals(DownloadStatus.Queued(), status(chapter))
                whenFree("DROP TRIGGER refuse_mark")

                signIn(source)

                assertEquals(held, status(chapter))
                assertNotNull(SiteCookies.decode(secrets.kept[source]!!), "the sign-in's cookies took its place")
            }
        }
    }

    @Test
    fun aSignOutWhoseHoldCouldNotBeStoredHoldsTheDownloadsAfterARestartAlsoWhenWhatItKeptCannotBeRead() = libraryTest { path ->
        val secrets = FakeSecrets()
        val (source, chapter) = withLibrary(path) { db -> queueFixture(db, path, secrets) { signedOutUnheld() } }
        secrets.unreadable += source
        withLibrary(path) { db ->
            queueFixture(db, path, secrets) {
                whenFree("DROP TRIGGER refuse_mark")
                assertFalse(gateway.isSignedIn(source))
                start()
                untilStatus(chapter, held)
                withTimeout(10.seconds) { queue.state.first { it.running == null && it.stopped == null } }
                delay(QueueFixture.QUIET)
                assertEquals(held, status(chapter))
                assertEquals(listOf(0), kept(chapter), "nothing is kept as the source signed out")
                assertNull(secrets.kept[source], "what could not be read is forgotten once the downloads are held")
            }
        }
    }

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
                untilStatus(chapter, held)
                withTimeout(10.seconds) { queue.state.first { it.running == null && it.stopped == null } }
                assertEquals(listOf(0), kept(chapter), "the cookies may have been another account's")
                assertNull(secrets.kept[source])

                assertTrue(queue.resume(request(chapter)!!.id, held))

                untilDownloaded(chapter)
                assertEquals(listOf(0, 1, 2), kept(chapter), "the person was asked once")
            }
        }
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
        assertEquals(held, status(chapter), "the mark replaces the failed request's reason")
        val id = request(chapter)!!.id

        assertTrue(queue.resume(id, held))
        untilStatus(chapter, DownloadStatus.Failed(DownloadFailure.PagesChanged))
        assertTrue(db.write { it.downloads.usePages(id, DownloadState.Failed, new) })
        assertTrue(db.write { it.downloads.retry(id, DownloadState.Failed) })
        queue.wake()

        untilDownloaded(chapter)
        assertEquals(listOf(0, 1, 2), kept(chapter))
    }
}
