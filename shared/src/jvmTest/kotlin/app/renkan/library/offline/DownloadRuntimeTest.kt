package app.renkan.library.offline

import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class DownloadRuntimeTest {
    @Test
    fun theNextForegroundAccessRetriesABusyStoreAndKeepsOnlyOneQueue() = libraryTest { path ->
        withLibrary(path) { db ->
            val root = Path.of(path).resolveSibling("offline")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val network = object : CurrentNetwork { override val kind = MutableStateFlow(NetworkKind.Metered) }
            val attempts = AtomicInteger()
            val retrying = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runtime = DownloadRuntime({
                if (attempts.incrementAndGet() == 2) {
                    retrying.complete(Unit)
                    release.await()
                }
                db
            }, root, DesktopDownloadSource, MutableStateFlow(true), network, scope, canRequest = false)
            try {
                withTimeout(10.seconds) {
                    OfflineStore.open(root, db).use {
                        assertNull(runtime.open())
                        assertNull(runtime.controller.value)
                        assertNull(runtime.store)
                    }
                    runtime.shown()
                    retrying.await()
                    val reader = async(start = CoroutineStart.UNDISPATCHED) { runtime.openStore() }
                    release.complete(Unit)
                    val files = assertNotNull(reader.await())
                    assertSame(files, runtime.store)
                    val controller = assertNotNull(runtime.open())
                    assertSame(controller, runtime.controller.value)
                    assertSame(controller.queue, runtime.queue)
                    controller.queue.state.first { it.hold == DownloadHold.Metered }
                    network.kind.value = NetworkKind.Unmetered
                    controller.queue.state.first { it.hold == null }
                    assertSame(files, runtime.openStore())
                    assertSame(controller, runtime.open())
                    assertEquals(2, attempts.get())
                }
            } finally {
                runtime.close()
                scope.cancel()
            }
            assertNull(runtime.controller.value)
            assertNull(runtime.store)
            OfflineStore.open(root, db).close()
        }
    }

    @Test
    fun aHiddenTitleKeepsItsControlsWithoutDisclosingItsNames() = queueTest {
        val (edition, chapters) = edition(source())
        val (request) = enqueue(chapters.first())
        db.write { writer ->
            val category = writer.createCategory("Hidden")
            writer.setCategoryMembership(edition, category, true)
            writer.setCategoryHidden(category, true)
        }
        val downloads = DownloadController(db, gateway, queue, scope)
        val row = downloads.state.first { it.rows.isNotEmpty() }.rows.single()
        assertEquals(request.id, row.id)
        assertEquals("Hidden source", row.source.name)
        assertTrue(row.source.id.value.isNotEmpty())
        assertEquals("Hidden title", row.title)
        assertEquals("Hidden chapter", row.chapter)
    }

    @Test
    fun theDesktopWaitsForAnUnavailableSourceAndReleasesOwnershipOnClose() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = queueFixture(db, path) { enqueue(chapters(source()).first()).single().chapterId }
            val root = Path.of(path).resolveSibling("offline")
            val visible = MutableStateFlow(false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runtime = DownloadRuntime({ db }, root, DesktopDownloadSource, visible, DesktopNetworkPolicy(), scope, canRequest = false)
            try {
                withTimeout(10.seconds) {
                    val files = assertNotNull(runtime.openStore())
                    runtime.shown()
                    val controls = runtime.controller.filterNotNull().first()
                    val watching = launch(start = CoroutineStart.UNDISPATCHED) { controls.state.collect {} }
                    assertSame(files, runtime.store)
                    assertFalse(controls.canRequest)
                    val queued = controls.state.first { it.rows.isNotEmpty() }.rows.single()
                    assertEquals(DownloadStatus.Queued(), queued.status)
                    visible.value = true
                    controls.state.first { it.rows.singleOrNull()?.status == DownloadStatus.Waiting(DownloadWait.SourceUnavailable) }
                    controls.cancel(queued.id, DownloadState.Waiting)
                    controls.state.first { it.rows.isEmpty() }
                    val again = runtime.readerRequests.downloadAgain(chapter)
                    controls.state.first {
                        val row = it.rows.singleOrNull()
                        row?.id == again.id && row.status == DownloadStatus.Waiting(DownloadWait.SourceUnavailable)
                    }
                    controls.cancel(again.id, DownloadState.Waiting)
                    controls.state.first { it.rows.isEmpty() }
                    watching.cancel()
                }
            } finally {
                runtime.close()
                scope.cancel()
            }
            assertTrue(db.read { it.downloads.requests().isEmpty() })
            OfflineStore.open(root, db).close()
        }
    }
}
