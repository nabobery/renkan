package app.renkan.library.offline

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.PackageFormat
import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.useThenClose
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class ReaderDownloadRequestsTest {
    private suspend fun QueueFixture.idleQueue(): Downloads {
        val controls = DownloadController(db, gateway, queue, scope)
        grouping = { awaitCancellation() }
        network.value = NetworkKind.Metered
        start()
        queue.state.first { it.hold == DownloadHold.Metered }
        network.value = NetworkKind.Unmetered
        queue.state.first { it.hold == null && it.running == null }
        return Downloads({ db }, { store }, gateway, onRequested = controls::personRequested)
    }

    private suspend fun QueueFixture.changedPages(chapter: ChapterId): DownloadRequest {
        gateway.open(chapter).close()
        val request = enqueue(chapter).single()
        assertTrue(db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) })
        gateway.open(chapter, replacing = request.revisionId).close()
        return request
    }

    private fun QueueFixture.runtime(offlineStore: LazyOfflineStore) =
        DownloadRuntime({ db }, offlineStore::get, gateway, visible, DesktopNetworkPolicy(), scope, remote = gateway)

    @Test
    fun aCommittedRequestStillSchedulesWhenTheStoreCannotOpen() = queueTest {
        val chapter = chapters(source()).first()
        db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
        val signals = mutableListOf<Pair<Boolean, DownloadStatus?>>()
        val runtime = DownloadRuntime(
            { db }, { null }, gateway, visible, DesktopNetworkPolicy(), scope, remote = gateway,
            onPersonRequested = { strict ->
                signals += strict to status(chapter)
                error("Scheduling refused")
            },
        )
        try {
            val committed = runtime.readerRequests.downloadAgain(chapter)
            assertNull(runtime.controller.value)
            assertEquals(committed, request(chapter))
            assertEquals(false to DownloadStatus.Queued(), signals.single())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun downloadAgainReturnsTheCommittedRequestAfterTheQueueClosed() = queueTest {
        val chapter = chapters(source()).first()
        val runtime = runtime(LazyOfflineStore { store })
        runtime.close()
        val committed = runtime.readerRequests.downloadAgain(chapter)
        assertEquals(committed, request(chapter))
        assertNull(runtime.controller.value)
    }

    @Test
    fun useNewPagesReturnsQueuedAfterTheQueueClosed() = queueTest {
        val chapter = chapters(source()).first()
        val failed = changedPages(chapter)
        val runtime = runtime(LazyOfflineStore { store })
        runtime.close()
        assertEquals(NewDownloadPages.Queued, runtime.readerRequests.useNewPages(chapter))
        assertEquals(failed.id, request(chapter)?.id)
        assertEquals(DownloadStatus.Queued(), status(chapter))
    }

    @Test
    fun closingDuringAnOpenDoesNotCancelTheCaller() = queueTest {
        val opening = CompletableDeferred<Unit>()
        val runtime = runtime(LazyOfflineStore {
            opening.complete(Unit)
            awaitCancellation()
        })
        val caller = scope.async { runtime.open() }
        opening.await()
        runtime.close()
        assertNull(caller.await())
    }

    @Test
    fun cancellingTheCallerStillCancelsItsWaitForTheRuntime() = queueTest {
        val opening = CompletableDeferred<Unit>()
        val runtime = runtime(LazyOfflineStore {
            opening.complete(Unit)
            awaitCancellation()
        })
        try {
            val cancelled = CompletableDeferred<Boolean>()
            val caller = scope.launch {
                cancelled.complete(runCatching { runtime.open() }.exceptionOrNull() is CancellationException)
            }
            opening.await()
            caller.cancelAndJoin()
            assertTrue(cancelled.await())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun downloadAgainWakesAnIdleVisibleQueue() = queueTest {
        val chapter = chapters(source()).first()
        val request = idleQueue().downloadAgain(chapter)
        withTimeout(10.seconds) { queue.state.first { it.running == request.id } }
    }

    @Test
    fun useNewPagesWakesAnIdleVisibleQueue() = queueTest {
        val chapter = chapters(source()).first()
        val request = changedPages(chapter)
        assertEquals(NewDownloadPages.Queued, idleQueue().useNewPages(chapter))
        withTimeout(10.seconds) { queue.state.first { it.running == request.id } }
    }

    /**
     * Refuses to delete a request, so the library cannot store a finished download, until the person asks for its chapter
     * again: asking marks the request as the person's in the write that returns it. Every retry of the queue before that
     * fails, so none can store the outcome first.
     */
    private class RefusingFinish : SQLiteDriver {
        val refusing = AtomicBoolean(false)

        override fun open(fileName: String): SQLiteConnection {
            val connection = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    if (sql.startsWith("UPDATE download_request SET origin")) refusing.set(false)
                    if (refusing.get() && sql.startsWith("DELETE FROM download_request")) throw SQLiteException("refused")
                    return connection.prepare(sql)
                }
            }
        }
    }

    private fun queueTest(driver: SQLiteDriver, body: suspend QueueFixture.() -> Unit) = libraryTest { path ->
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db -> queueFixture(db, path) { body() } }
    }

    private val refusingFinish = RefusingFinish()

    @Test
    fun askingAgainForTheSameRequestRetriesAnUnsavedOutcome() = queueTest(refusingFinish) {
        val chapter = chapters(source()).first()
        enqueue(chapter)
        refusingFinish.refusing.set(true)
        val runtime = runtime(LazyOfflineStore { store })
        try {
            val running = checkNotNull(runtime.open()).queue
            running.state.first { it.stopped == DownloadQueueStop.StatusNotSaved && it.running == null }
            val unchanged = checkNotNull(request(chapter))
            assertEquals(unchanged, runtime.readerRequests.downloadAgain(chapter))
            withTimeout(5.seconds) { running.state.first { it.stopped == null } }
            assertNull(request(chapter))
            assertEquals(listOf(0, 1, 2), requested.map { it.second })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun everySuccessfulRequestSignalsAndAFailedSignalKeepsTheCommittedResult() = queueTest {
        val (one, two) = chapters(source())
        val failed = changedPages(two)
        val seen = mutableListOf<List<DownloadRequest>>()
        val actions = Downloads({ db }, { store }, gateway, onRequested = {
            seen += db.read { it.downloads.requests() }
            error("Could not start the queue")
        })

        val requested = actions.downloadAgain(one)
        assertEquals(requested, request(one))
        assertEquals(requested, seen.single().single { it.chapterId == one })
        assertEquals(requested, actions.downloadAgain(one))
        assertEquals(2, seen.size)
        assertEquals(NewDownloadPages.Stale, actions.useNewPages(one))
        assertEquals(2, seen.size)

        assertEquals(NewDownloadPages.Queued, actions.useNewPages(two))
        val retried = seen.last().single { it.id == failed.id }
        assertEquals(DownloadStatus.Queued(), retried.status)
        assertEquals(retried, request(two))
        assertEquals(3, seen.size)
    }

    @Test
    fun aChangeOfOriginSignalsAndCancellationPropagatesAfterTheCommit() = queueTest {
        val chapter = chapters(source()).first()
        db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Rule, now) }
        val actions = Downloads({ db }, { store }, gateway, onRequested = { throw CancellationException() })
        assertFailsWith<CancellationException> { actions.downloadAgain(chapter) }
        assertEquals(DownloadOrigin.Person, request(chapter)?.origin)
    }
}
