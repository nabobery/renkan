package app.renkan.library.offline

import app.renkan.library.SettingsController
import app.renkan.library.SettingsNotice
import app.renkan.library.SettingsState
import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.refresh.scheduleDownloads
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class DownloadRuntimeTest {
    @Test
    fun aLateRuleSignalCannotRestoreTheOldNetworkRequirement() = queueTest {
        enqueue(chapters(source()).first())
        val submitted = mutableListOf<Boolean>()
        val runtime = DownloadRuntime(
            { db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope,
            onBackgroundRequested = { submitted += it },
        )
        try {
            db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
            runtime.settingsChanged()
            scheduleDownloads(true, runtime.ruleDownloadsQueued)
            assertEquals(listOf(false, false), submitted)
            db.write { it.settings[DeviceSetting.DownloadsPaused] = true }
            scheduleDownloads(true, runtime.ruleDownloadsQueued)
            assertEquals(listOf(false, false), submitted)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun settingsWaitForAPersonRequestBeforeReadingTheNewRule() = queueTest {
        visible.value = false
        enqueue(chapters(source()).first())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val submitted = Channel<Boolean>(Channel.UNLIMITED)
        val runtime = DownloadRuntime(
            { reads.incrementAndGet(); db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope,
            onPersonRequested = { entered.complete(Unit); release.await(); submitted.send(it) },
            onBackgroundRequested = { submitted.trySend(it).getOrThrow() },
        )
        try {
            val controls = assertNotNull(runtime.open())
            val person = scope.launch { controls.personRequested() }
            entered.await()
            db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
            val before = reads.get()
            val settings = scope.async(start = CoroutineStart.UNDISPATCHED) { runtime.settingsChanged() }
            assertEquals(before, reads.get())
            release.complete(Unit)
            person.join()
            settings.await()
            assertEquals(true, submitted.receive())
            assertEquals(false, submitted.receive())
        } finally {
            release.complete(Unit)
            runtime.close()
        }
    }

    @Test
    fun aRejectedJobLeavesTheSettingSavedAndAClosedRuntimeIgnoresChanges() = queueTest {
        enqueue(chapters(source()).first())
        var reads = 0
        val runtime = DownloadRuntime(
            { reads++; db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope,
            onBackgroundRequested = { error("Scheduling refused") },
        )
        val settings = SettingsController({ db }, scope, onDownloadSettingsChanged = runtime::settingsChanged)
        try {
            settings.load()
            settings.state.first { it is SettingsState.Ready }
            settings.set(DeviceSetting.UnmeteredOnly, false)
            val saved = settings.state.filterIsInstance<SettingsState.Ready>().first { it.saving.isEmpty() }
            assertFalse(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertEquals(setOf(SettingsNotice.Downloads), saved.notices)
            runtime.close()
            val before = reads
            runtime.settingsChanged()
            assertEquals(before, reads)
        } finally {
            settings.close()
            runtime.close()
        }
    }

    @Test
    fun settingsRescheduleQueuedWorkWithTheCommittedRuleEvenBeforeTheQueueOpens() = queueTest {
        val scheduled = mutableListOf<Boolean>()
        val personRequests = mutableListOf<Boolean>()
        val runtime = DownloadRuntime(
            { db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope,
            onBackgroundRequested = { scheduled += it },
            onPersonRequested = { personRequests += it },
        )
        val settings = SettingsController({ db }, scope, onDownloadSettingsChanged = runtime::settingsChanged)
        suspend fun change(key: DeviceSetting.Switch, value: Boolean) {
            settings.set(key, value)
            settings.state.first { it is SettingsState.Ready && it.saving.isEmpty() }
            assertEquals(value, db.read { it.settings[key] })
        }
        try {
            settings.load()
            settings.state.first { it is SettingsState.Ready }
            change(DeviceSetting.UnmeteredOnly, false)
            assertTrue(scheduled.isEmpty())
            val request = enqueue(chapters(source()).first()).single()
            change(DeviceSetting.UnmeteredOnly, true)
            change(DeviceSetting.UnmeteredOnly, false)
            assertEquals(listOf(true, false), scheduled)
            change(DeviceSetting.DownloadsPaused, true)
            change(DeviceSetting.UnmeteredOnly, true)
            assertEquals(listOf(true, false), scheduled)
            change(DeviceSetting.DownloadsPaused, false)
            assertEquals(listOf(true, false, true), scheduled)
            db.write { assertTrue(it.downloads.pause(request.id, DownloadState.Queued)) }
            change(DeviceSetting.UnmeteredOnly, false)
            assertEquals(listOf(true, false, true), scheduled)
            assertTrue(personRequests.isEmpty())
            assertNull(runtime.queue)
        } finally {
            settings.close()
            runtime.close()
        }
    }

    @Test
    fun changingDeviceSettingsUpdatesTheRunningQueueWithoutANetworkChange() = libraryTest { path ->
        withLibrary(path) { db ->
            val root = Path.of(path).resolveSibling("offline")
            val network = object : CurrentNetwork { override val kind = MutableStateFlow(NetworkKind.Metered) }
            val offlineStore = LazyOfflineStore { OfflineStore.open(root, db) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runtime = DownloadRuntime(
                { db }, offlineStore::get, DesktopDownloadSource, MutableStateFlow(true), network, scope, canRequest = false,
            )
            val settings = SettingsController({ db }, scope, onDownloadSettingsChanged = runtime::settingsChanged)
            try {
                withTimeout(10.seconds) {
                    settings.load()
                    settings.state.first { it is SettingsState.Ready }
                    val queue = assertNotNull(runtime.open()).queue
                    queue.state.first { it.hold == DownloadHold.Metered }
                    settings.set(DeviceSetting.DownloadsPaused, true)
                    settings.state.first { it is SettingsState.Ready && it.paused && it.saving.isEmpty() }
                    queue.state.first { it.hold == DownloadHold.Paused }
                    settings.set(DeviceSetting.DownloadsPaused, false)
                    queue.state.first { it.hold == DownloadHold.Metered }
                    settings.set(DeviceSetting.UnmeteredOnly, false)
                    queue.state.first { it.hold == null }
                    assertSame(queue, runtime.queue)
                }
            } finally {
                settings.close()
                runtime.close()
                offlineStore.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun personRequestsSignalAfterCommitWithTheCurrentDeviceRule() = queueTest {
        val source = source()
        val (edition, chapters) = edition(source)
        gateway.open(chapters[1]).close()
        val confirmed = AccountConfirmation(source, gateway.account(source))
        visible.value = false
        val calls = mutableListOf<Pair<Boolean, Int>>()
        val runtime = DownloadRuntime(
            { db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope, remote = gateway,
            onPersonRequested = { strict ->
                calls += strict to db.read { it.downloads.requests().size }
                error("Scheduling refused")
            },
        )
        try {
            val controls = assertNotNull(runtime.open())
            controls.start(confirmed, ChapterChoice.Next(edition, 1), shownCount = 1)
            assertEquals("Added 1 chapter.", controls.message.first { it != null })
            assertEquals(listOf(true to 1), calls)
            db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
            val reader = runtime.readerRequests.downloadAgain(chapters[1])
            assertEquals(reader, request(chapters[1]))
            assertEquals(listOf(true to 1, false to 2), calls)
            controls.dismissMessage()
            val selection = ChapterChoice.Selected(edition, chapters.drop(2))
            controls.start(confirmed, selection, shownCount = selection.chapters.size)
            assertEquals("Added 2 chapters.", controls.message.first { it != null })
            assertEquals(false to chapters.size, calls.last())
            controls.dismissMessage()
            controls.start(confirmed, ChapterChoice.Next(edition, 1), shownCount = 1)
            assertEquals("Added 0 chapters instead of 1.", controls.message.first { it != null })
            assertEquals(3, calls.size)
            db.write {
                assertTrue(it.downloads.finish(reader.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)))
            }
            gateway.open(chapters[1], replacing = reader.revisionId).close()
            assertEquals(NewDownloadPages.Queued, runtime.readerRequests.useNewPages(chapters[1]))
            assertEquals(DownloadStatus.Queued(), status(chapters[1]))
            assertEquals(4, calls.size)
            assertEquals(false to chapters.size, calls.last())
            assertSame(controls.queue, runtime.open()?.queue)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun onlySuccessfulRetryAndResumeSignalNewWork() = queueTest {
        val (one, two) = chapters(source())
        val (failed, paused) = enqueue(one, two)
        db.write {
            it.downloads.finish(failed.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted))
            it.downloads.pause(paused.id, DownloadState.Queued)
        }
        val signals = Channel<Int>(Channel.UNLIMITED)
        val controls = DownloadController(db, gateway, queue, scope, onPersonRequested = {
            signals.send(db.read { reader -> reader.downloads.requests().count { it.status is DownloadStatus.Queued } })
        })
        controls.retry(failed.id)
        assertEquals(1, signals.receive())
        controls.resumeAll()
        assertEquals(2, signals.receive())
        controls.retry(failed.id)
        controls.message.first { it != null }
        controls.dismissMessage()
        controls.resumeAll()
        controls.message.first { it != null }
        assertTrue(signals.tryReceive().isFailure)
    }

    @Test
    fun retentionCanUseTheStoreAfterTheQueueRetriesABusyOpen() = libraryTest { path ->
        withLibrary(path) { db ->
            val root = Path.of(path).resolveSibling("offline")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val offlineStore = LazyOfflineStore { OfflineStore.open(root, db) }
            val runtime = DownloadRuntime(
                { db }, offlineStore::get, DesktopDownloadSource, MutableStateFlow(false),
                DesktopNetworkPolicy(), scope, canRequest = false,
            )
            val busy = OfflineStore.open(root, db)
            val retention = DownloadStorageController(offlineStore::get, scope, { db }, ReaderAdmission())
            try {
                assertFailsWith<IllegalStateException> { retention.usage() }
                busy.close()
                assertNotNull(runtime.open())
                assertTrue(retention.usage().copies.isEmpty())
            } finally {
                busy.close()
                runtime.close()
                retention.close()
                offlineStore.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun theNextForegroundAccessRetriesABusyStoreAndKeepsOnlyOneQueue() = libraryTest { path ->
        withLibrary(path) { db ->
            val root = Path.of(path).resolveSibling("offline")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val network = object : CurrentNetwork { override val kind = MutableStateFlow(NetworkKind.Metered) }
            val attempts = AtomicInteger()
            val retrying = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val offlineStore = LazyOfflineStore {
                if (attempts.incrementAndGet() == 2) {
                    retrying.complete(Unit)
                    release.await()
                }
                OfflineStore.open(root, db)
            }
            val queueStore = CompletableDeferred<OfflineStore>()
            val runtime = DownloadRuntime(
                { db }, { offlineStore.get()?.also { queueStore.complete(it) } },
                DesktopDownloadSource, MutableStateFlow(true), network, scope, canRequest = false,
            )
            try {
                withTimeout(10.seconds) {
                    OfflineStore.open(root, db).use {
                        assertNull(runtime.open())
                        assertNull(runtime.controller.value)
                    }
                    runtime.shown()
                    retrying.await()
                    val reader = async(start = CoroutineStart.UNDISPATCHED) { offlineStore.get() }
                    release.complete(Unit)
                    val files = assertNotNull(reader.await())
                    assertSame(files, queueStore.await())
                    val controller = assertNotNull(runtime.open())
                    assertSame(controller, runtime.controller.value)
                    assertSame(controller.queue, runtime.queue)
                    controller.queue.state.first { it.hold == DownloadHold.Metered }
                    network.kind.value = NetworkKind.Unmetered
                    controller.queue.state.first { it.hold == null }
                    assertSame(controller, runtime.open())
                    assertEquals(2, attempts.get())
                    runtime.close()
                    assertSame(files, offlineStore.get())
                    assertFailsWith<OfflineStoreBusyException> { OfflineStore.open(root, db).close() }
                }
            } finally {
                runtime.close()
                offlineStore.close()
                scope.cancel()
            }
            assertNull(runtime.controller.value)
            assertNull(offlineStore.get())
            OfflineStore.open(root, db).close()
        }
    }

    @Test
    fun readerRequestStartsAColdQueueAfterTheStoreWasBusy() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = queueFixture(db, path) { chapters(source()).first() }
            val root = Path.of(path).resolveSibling("offline")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val offlineStore = LazyOfflineStore { OfflineStore.open(root, db) }
            val runtime = DownloadRuntime(
                { db }, offlineStore::get, DesktopDownloadSource, MutableStateFlow(true), DesktopNetworkPolicy(), scope, canRequest = false,
            )
            try {
                OfflineStore.open(root, db).use { assertNull(runtime.open()) }
                assertNull(runtime.controller.value)
                val request = runtime.readerRequests.downloadAgain(chapter)
                val controls = assertNotNull(runtime.controller.value)
                withTimeout(10.seconds) {
                    controls.state.first {
                        val row = it.rows.singleOrNull()
                        row?.id == request.id && row.status == DownloadStatus.Waiting(DownloadWait.SourceUnavailable)
                    }
                }
            } finally {
                runtime.close()
                offlineStore.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun desktopShutdownKeepsTheReadersLeaseUntilTheChapterCloses() = libraryTest { path ->
        withLibrary(path) { db ->
            val chapter = queueFixture(db, path) {
                val chapter = chapters(source()).first()
                assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(chapter))
                chapter
            }
            val revision = db.read { it.manifestRevisions(chapter).single() }
            val copy = assertNotNull(db.read { it.offline.copyOf(chapter, revision.id) })
            val root = Path.of(path).resolveSibling("offline")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val offlineStore = LazyOfflineStore { OfflineStore.open(root, db) }
            val runtime = DownloadRuntime(
                { db }, offlineStore::get, DesktopDownloadSource, MutableStateFlow(false), DesktopNetworkPolicy(), scope, canRequest = false,
            )
            try {
                assertNotNull(runtime.open())
                val reader = OfflineChapters(offlineStore::get)
                val pages = assertNotNull(reader.open(copy, revision.pages.size, source = null, wholeOnly = true))
                try {
                    runtime.close()
                    assertFailsWith<OfflineStoreBusyException> { OfflineStore.open(root, db).close() }
                    pages.lookAgain()
                    assertTrue(pages.complete)
                } finally {
                    pages.close()
                }
                withTimeout(10.seconds) { assertNotNull(offlineStore.get()).release(copy.id) }
                assertFailsWith<OfflineStoreBusyException> { OfflineStore.open(root, db).close() }
            } finally {
                runtime.close()
                offlineStore.close()
                scope.cancel()
            }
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
            val offlineStore = LazyOfflineStore { OfflineStore.open(root, db) }
            val runtime = DownloadRuntime({ db }, offlineStore::get, DesktopDownloadSource, visible, DesktopNetworkPolicy(), scope, canRequest = false)
            try {
                withTimeout(10.seconds) {
                    val files = assertNotNull(offlineStore.get())
                    assertNull(runtime.controller.value, "Opening the reader's store must not start the queue")
                    runtime.shown()
                    val controls = runtime.controller.filterNotNull().first()
                    val watching = launch(start = CoroutineStart.UNDISPATCHED) { controls.state.collect {} }
                    assertSame(files, offlineStore.get())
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
                offlineStore.close()
                scope.cancel()
            }
            assertTrue(db.read { it.downloads.requests().isEmpty() })
            OfflineStore.open(root, db).close()
        }
    }
}
