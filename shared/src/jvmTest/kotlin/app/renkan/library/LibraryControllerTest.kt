package app.renkan.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.activation.PackageApproval
import app.renkan.activation.Sha256
import app.renkan.backup.CountingDispatcher
import app.renkan.backup.RestoreDriver
import app.renkan.backup.privateField
import app.renkan.backup.until
import app.renkan.catalog.PackageFormat
import app.renkan.library.ChapterAvailability.Changed
import app.renkan.library.ChapterAvailability.Ready
import app.renkan.library.ChapterAvailability.Unavailable
import app.renkan.library.ChapterAvailability.Unresolved
import app.renkan.library.ChapterAvailability.Unverified
import app.renkan.library.LibraryActivity.Adding
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.FolderChildren
import app.renkan.library.access.GrantStore
import app.renkan.library.access.ListingIncompleteException
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.access.PathDocuments
import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.jpeg
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.offline.ChapterDownloadResult
import app.renkan.library.offline.ChapterDownloader
import app.renkan.library.offline.DesktopDownloadSource
import app.renkan.library.offline.DownloadRuntime
import app.renkan.library.offline.LazyOfflineStore
import app.renkan.library.offline.OfflineStore
import app.renkan.library.offline.OfflineStoreBusyException
import app.renkan.library.offline.QueueFixture
import app.renkan.library.offline.ReaderAdmission
import app.renkan.library.offline.queueFixture
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ChapterKind
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OutsideCounts
import app.renkan.library.storage.seedOutside
import app.renkan.library.storage.contents
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.rows
import app.renkan.library.storage.withRawConnection
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.rawExecuteBetweenTransactions
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Adds, rescans and relinks generated chapters through the coordinator, with real files, the desktop
 * file access and the on-disk library. The picker and the store of persisted grants are scripted.
 */
class LibraryControllerTest {

    /** Records grants the way a platform persists them: a pick takes one, and release drops it. */
    private class RecordingGrants : GrantStore {
        val held = linkedSetOf<String>()
        val released = mutableListOf<String>()

        override fun held(): Set<String> = synchronized(this) { held.toSet() }

        override fun release(grant: String) {
            synchronized(this) {
                held -= grant
                released += grant
            }
        }

        fun take(grant: String) = synchronized(this) { held += grant }
    }

    /** Answers picks in order. Each answer chooses a path, takes a new grant for it, or cancels. */
    private class ScriptedPicker(private val grants: RecordingGrants) : ChapterPicker {
        private val answers = ArrayDeque<Path?>()
        val asked = mutableListOf<String>()
        private var count = 0

        fun choose(vararg paths: Path?) = answers.addAll(paths)

        override suspend fun pickArchive(): LocalDocument? = pick("archive")

        override suspend fun pickFolder(): LocalDocument? = pick("folder")

        private fun pick(kind: String): LocalDocument? {
            asked += kind
            val path = answers.removeFirst() ?: return null
            val grant = "grant-${++count}"
            grants.take(grant)
            return PathDocuments.describe(path).copy(grant = grant)
        }
    }

    /** Reads through [PathDocuments], but each index waits at [gate] after signalling [entered]. */
    private class GatedDocuments(private val delegate: LocalDocuments = PathDocuments()) : LocalDocuments by delegate {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
            entered.complete(Unit)
            gate.await()
            return delegate.index(document, indexer)
        }
    }

    private class Library(val root: Path) {
        val databasePath: String = root.resolve("library.db").toString()
        val files: Path = Files.createDirectories(root.resolve("files"))
        val grants = RecordingGrants()
        val picker = ScriptedPicker(grants)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun open(
            documents: LocalDocuments = PathDocuments(),
            indexer: LocalChapterIndexer = LocalChapterIndexer(),
            scope: CoroutineScope = this.scope,
            afterCommit: suspend () -> Unit = {},
            database: (suspend (String) -> LibraryDatabase)? = null,
        ) = if (database == null) {
            LibraryController(databasePath, PackageFormat.Apk, documents, picker, grants, scope, indexer, afterCommit)
        } else {
            LibraryController(databasePath, PackageFormat.Apk, documents, picker, grants, scope, indexer, afterCommit, open = database)
        }

        /** A CBZ with one PNG page per label, so equal labels mean equal page bytes. */
        fun archive(relative: String, vararg labels: String): Path {
            val file = files.resolve(relative)
            Files.createDirectories(file.parent)
            val entries = labels.mapIndexed { index, label -> TestZip.Entry("${index + 1}.png", png(800, 1200, label), TestZip.DEFLATED) }
            Files.write(file, TestZip.archive(entries))
            return file
        }

        fun folder(relative: String, vararg labels: String): Path {
            val folder = Files.createDirectories(files.resolve(relative))
            labels.forEachIndexed { index, label -> Files.write(folder.resolve("${index + 1}.png"), png(800, 1200, label)) }
            return folder
        }
    }

    private fun library(test: suspend Library.() -> Unit) {
        val root = Files.createTempDirectory("renkan-controller")
        val library = Library(root)
        try {
            runBlocking { withTimeout(60_000) { library.test() } }
        } finally {
            library.scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun theLibraryOpensForTheChosenPackageFormat() = library {
        for (format in PackageFormat.entries) {
            val controller = LibraryController(root.resolve("$format.db").toString(), format, PathDocuments(), picker, grants, scope)
            try {
                val db = controller.openDatabase()
                val version = db.write {
                    val id = it.catalog.addRepository("https://one.example/index.pb")
                    val approval = PackageApproval(id, "app.one", Sha256("ab".repeat(32)), 1, Sha256("cd".repeat(32)), format)
                    it.activation.startProbe(approval, snapshot = 0)
                    approval
                }
                assertEquals(version, db.read { it.activation.record(version.packageName).probing })
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun startupReleasesAnExpiredDownloadWithoutWaitingForTheReader() = library {
        withLibrary(databasePath) { db ->
            queueFixture(db, databasePath) {
                val chapter = chapters(source()).first()
                assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(chapter))
                db.write { it.markRead(chapter, it.manifestRevisions(chapter).single().id, 0) }
            }
        }
        rawExecute(
            databasePath,
            "UPDATE offline_copy SET eligible_since = 1",
            "INSERT INTO device_setting VALUES ('download_retention', 'after:PT24H')",
        )
        val ready = CompletableDeferred<OfflineStore>()
        val controller = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), picker, grants, scope, offlineStore = ready::await)
        OfflineStore.open(root.resolve("offline"), controller.openDatabase()).use { store ->
            ready.complete(store)
            try {
                controller.idle()
            } finally {
                controller.close()
            }
        }
        assertEquals(emptyList(), withLibrary(databasePath) { db -> db.read { it.offline.all() } })
    }

    @Test
    fun completingAReplacementWakesTheLibraryStoreAndReleasesTheOlderCopy() = replacement(busyAtStartup = false)

    @Test
    fun completingAReplacementAfterABusyStartStillReleasesTheOlderCopy() = replacement(busyAtStartup = true)

    private fun replacement(busyAtStartup: Boolean) = library {
        val folder = root.resolve("offline")
        val ready = CompletableDeferred<LibraryController>()
        val attempted = CompletableDeferred<Unit>()
        val files = LazyOfflineStore {
            if (attempted.complete(Unit) && busyAtStartup) throw OfflineStoreBusyException()
            val owner = ready.await()
            OfflineStore.open(folder, owner.openDatabase(), onCompleted = owner::downloadCompleted)
        }
        val library = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), picker, grants, scope, offlineStore = files::get)
        ready.complete(library)
        val db = library.openDatabase()
        attempted.await()
        val store = assertNotNull(files.get())
        val downloads = QueueFixture(db, databasePath, folder)
        try {
            val source = downloads.source()
            val chapter = downloads.chapters(source).first()
            val downloader = ChapterDownloader(downloads.gateway, store, db)
            assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))
            val original = db.read { it.offline.all().single().copy }
            db.write { it.remote.storePages(it.remote.sourceTicket(source), chapter, original.revisionId, QueueFixture.IMAGES.size) }
            assertEquals(ChapterDownloadResult.Complete, downloader.download(chapter))
            withTimeout(5_000) { store.changes.first { it > 0 } }
            assertFalse(Files.exists(folder.resolve(original.id.value)))
            assertTrue(db.read { it.offline.all().single().copy.id != original.id })
        } finally {
            downloads.close()
            library.close()
            files.close()
        }
    }

    private suspend fun LibraryController.idle(): LibraryState =
        state.first { it.loaded && it.activity == null && !it.savingEditionChange }

    private suspend fun LibraryController.run(action: LibraryController.() -> Unit): LibraryState {
        idle()
        action()
        return idle()
    }

    private suspend fun LibraryController.question(): LibraryQuestion = state.mapNotNull { it.question }.first()

    /** Runs [action], answering every question it asks with [answer]. Returns the end state and the titles asked. */
    private suspend fun LibraryController.runAnswering(answer: Boolean, action: LibraryController.() -> Unit): Pair<LibraryState, List<String>> =
        coroutineScope {
            idle()
            val asked = mutableListOf<String>()
            val answering = launch {
                state.mapNotNull { it.question }.distinctUntilChanged { a, b -> a === b }.collect { question ->
                    synchronized(asked) { asked += question.title }
                    question.answer(answer)
                }
            }
            action()
            val end = idle()
            answering.cancel()
            end to synchronized(asked) { asked.toList() }
        }

    /** Runs coroutines on [Dispatchers.Default], or holds them while [paused] until [resume]. */
    private class PausableDispatcher : CoroutineDispatcher() {
        @Volatile
        var paused = false
        private val held = LinkedBlockingQueue<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) held += context to block else Dispatchers.Default.dispatch(context, block)
        }

        fun resume() {
            paused = false
            while (true) {
                val (context, block) = held.poll() ?: break
                Dispatchers.Default.dispatch(context, block)
            }
        }

        /** Guards [running], which is true while [runUntil] runs a held coroutine. */
        private val lock = ReentrantLock()
        private val ran = lock.newCondition()
        private var running = false

        /**
         * Runs held coroutines one at a time on the calling thread until [controller] shows a state
         * that satisfies [predicate], and returns it. Nothing held runs after that state is shown.
         */
        fun runUntil(controller: LibraryController, predicate: (LibraryState) -> Boolean): LibraryState {
            val deadline = System.nanoTime() + 10_000_000_000
            while (true) {
                val state = controller.state.value
                if (predicate(state)) return state
                check(System.nanoTime() < deadline) { "Never showed the expected state: $state" }
                // Work that finished elsewhere may show the state without dispatching here, so the wait is short.
                val (_, block) = held.poll(1, MILLISECONDS) ?: continue
                lock.withLock { running = true }
                try {
                    block.run()
                } finally {
                    lock.withLock {
                        running = false
                        ran.signalAll()
                    }
                }
            }
        }

        /**
         * Waits, on the library's thread as a transaction begins, until the coroutine [runUntil] runs has suspended. A
         * transaction that ended before its caller suspended would hand its result back without a dispatch, and the
         * caller would go on within the same run, past the states [runUntil] stops at.
         */
        fun awaitHeldSuspended() = lock.withLock {
            var left = 10_000_000_000L
            while (running) {
                check(left > 0) { "A held coroutine ran on while the library waited for it." }
                left = ran.awaitNanos(left)
            }
        }
    }

    private val LibraryState.chapters get() = editions.flatMap { it.chapters }

    private suspend fun Library.contents(): List<String> = withLibrary(databasePath) { it.contents() }

    private fun Library.withReaders(
        readerScope: CoroutineScope = scope,
        open: suspend (String) -> LibraryDatabase = { LibraryDatabase.open(it, PackageFormat.Apk) },
    ): LibraryController {
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        return LibraryController(
            databasePath, PackageFormat.Apk, PathDocuments(), picker, grants, readerScope, LocalChapterIndexer(), {},
            PageReading(resources, DesktopPageImaging()), multipleReaders = true, open = open,
        )
    }

    @Test
    fun refusedRestoreAllowsAnOpenBeforeTheListingIsReleased() = library {
        val controller = withReaders()
        val listing = controller.RestoreListing()
        try {
            picker.choose(series())
            val rows = controller.run { addFolder() }
            assertNull(listing.write(rows.listingVersion - 1, {}, { true }) { true })
            val chapter = rows.chapters.first().id
            assertEquals(chapter, controller.openReader(chapter)?.reader?.value?.chapterId)
        } finally {
            listing.release()
            controller.close()
        }
    }

    @Test
    fun openingAChapterAsksForItsReaderToBeFocusedAndAnOpenOneIsNotOpenedTwice() = library {
        val controller = withReaders()
        try {
            picker.choose(series())
            val chapter = controller.run { addFolder() }.chapters.first().id
            val focused = MutableStateFlow<List<ReaderHandle>>(emptyList())
            val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) { controller.focusRequests.collect { request -> focused.update { it + request } } }
            controller.openChapter(chapter)
            val handle = withTimeout(10_000) { focused.first { it.isNotEmpty() } }.single()
            controller.openChapter(chapter)
            assertEquals(listOf(handle, handle), withTimeout(10_000) { focused.first { it.size == 2 } })
            assertEquals(listOf(handle), controller.readers.value)
            collecting.cancel()
        } finally {
            controller.close()
        }
    }

    @Test
    fun aFocusRequestNotYetTakenGivesWayToTheNewestOne() = library {
        val controller = withReaders()
        try {
            archive("Series/Ch. 3.cbz", "3-1", "3-2")
            picker.choose(series())
            val (one, two, three) = controller.run { addFolder() }.chapters.map { it.id }
            val paused = CompletableDeferred<Unit>()
            val taken = MutableStateFlow<List<ReaderHandle>>(emptyList())
            val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                controller.focusRequests.collect { request ->
                    taken.update { it + request }
                    paused.await()
                }
            }
            val seen = MutableStateFlow(0)
            val watching = scope.launch(start = CoroutineStart.UNDISPATCHED) { controller.focusRequests.collect { seen.update { it + 1 } } }
            controller.openChapter(one)
            val first = withTimeout(10_000) { taken.first { it.isNotEmpty() } }.single()
            // Each request waits until the watcher took the one before it, so the watcher's own buffer drops none.
            withTimeout(10_000) { seen.first { it == 1 } }
            controller.openChapter(two)
            withTimeout(10_000) { seen.first { it == 2 } }
            controller.openChapter(three)
            withTimeout(10_000) { seen.first { it == 3 } }
            val newest = controller.readers.value.last()
            watching.cancel()
            paused.complete(Unit)
            assertEquals(listOf(first, newest), withTimeout(10_000) { taken.first { it.size == 2 } })
            assertEquals(three, newest.reader.value?.chapterId)
            collecting.cancel()
        } finally {
            controller.close()
        }
    }

    @Test
    fun closingAReaderDuringResetNotificationSkipsItAndStillNotifiesTheNextReader() = library {
        val dispatcher = PausableDispatcher()
        val controller = withReaders(CoroutineScope(scope.coroutineContext + dispatcher))
        try {
            archive("Series/Ch. 3.cbz", "3-1", "3-2")
            picker.choose(series())
            val chapters = controller.run { addFolder() }.chapters
            val handles = chapters.map { assertNotNull(controller.openReader(it.id)) }
            val (first, middle, last) = handles.map { handle ->
                assertNotNull(handle.reader.value).also { reader ->
                    reader.setViewport(400, 600)
                    reader.view.first { it is ReaderView.Showing }
                }
            }
            controller.openDatabase().write { writer ->
                chapters.forEach { writer.resetReading(it.id, writer.readingProgress(it.id).generation) }
            }
            // Detach on the first notice, keeping the background close queued until the checks finish.
            dispatcher.paused = true
            val closed = scope.launch(Dispatchers.Unconfined) {
                first.view.first { it is ReaderView.Showing && it.notice?.contains("reset") == true }
                handles[1].close()
            }
            controller.showStored(null)
            closed.join()
            assertNull(handles[1].reader.value)
            assertNull((middle.view.value as ReaderView.Showing).notice)
            assertTrue("reset" in assertNotNull((last.view.value as ReaderView.Showing).notice))
        } finally {
            dispatcher.resume()
            controller.close()
        }
    }

    @Test
    fun aLookupDuringTheFinalMergeProbeReservesItsChapterUntilCancellation() = library {
        val controller = withReaders()
        val listing = controller.RestoreListing()
        try {
            val version = controller.idle().listingVersion
            val sessions = controller.privateField("sessions") as ReaderAdmission
            val chapter = ChapterId("outside")
            lateinit var opening: Job
            val accepted = listing.claim(version, probe = {
                opening = scope.launch(start = CoroutineStart.UNDISPATCHED) { controller.openWhileWanted(chapter) }
                assertEquals(setOf(chapter), sessions.open())
            }, promote = { true }) { true }
            assertNull(accepted)
            opening.cancel()
            opening.join()
            assertTrue(sessions.open().isEmpty())
            assertTrue(controller.readers.value.isEmpty())
        } finally {
            listing.release()
            controller.close()
        }
    }

    @Test
    fun closingStopsReaderRequestsBeforeTheLibraryCloses() = library {
        lateinit var controller: LibraryController
        val store = LazyOfflineStore { OfflineStore.open(root.resolve("offline"), controller.openDatabase()) }
        val entered = Channel<Job>(capacity = 2)
        val runtime = DownloadRuntime({
            entered.send(checkNotNull(currentCoroutineContext()[Job]))
            awaitCancellation()
        }, store::get, DesktopDownloadSource, MutableStateFlow(false), DesktopNetworkPolicy(), scope, canRequest = false)
        controller = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), picker, grants, scope, downloads = runtime.readerRequests)
        try {
            controller.idle()
            val chapter = ChapterId("chapter")
            controller.downloadAgain(chapter)
            controller.useNewDownloadPages(chapter)
            val jobs = listOf(entered.receive(), entered.receive())
            runtime.close()
            controller.closeInBackground().join()
            assertTrue(jobs.all { it.isCompleted })
            val before = controller.state.value.downloadAgain
            controller.downloadAgain(chapter)
            assertEquals(before, controller.state.value.downloadAgain)
        } finally {
            runtime.close()
            controller.close()
            store.close()
        }
    }

    @Test
    fun addingTheSameFileTwiceKeepsOneChapterAndOnlyTheNewestGrant() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter, chapter)
        val controller = open()

        val first = controller.run { addFile() }
        val second = controller.run { addFile() }
        controller.close()

        assertEquals("Added 1 chapter.", first.notice)
        assertEquals("Already in your library.", second.notice)
        assertEquals(first.editions.map { it.copy(chapters = emptyList()) }, second.editions.map { it.copy(chapters = emptyList()) })
        assertEquals(listOf("Chapter 42"), second.chapters.map { it.title })
        assertEquals(listOf(3), second.chapters.map { it.pageCount })
        assertEquals(setOf("grant-2"), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
        val binding = withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.single()
        assertEquals("grant-2", binding.grantReference)
        assertEquals(ChapterKind.Archive, binding.kind)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun seriesFolderAddsItsArchivesAndImageFoldersAndSkipsLooseImagesAndBrokenFiles() = library {
        archive("Standard/Ch. 41.cbz", "41-1", "41-2")
        archive("Standard/Ch. 42 - Translation A.cbz", "42a-1", "42a-2")
        folder("Standard/Ch. 43", "43-1", "43-2")
        Files.write(files.resolve("Standard/cover.jpg"), jpeg(600, 900))
        Files.write(files.resolve("Standard/Broken.cbz"), TestZip.archive(listOf(TestZip.Entry("1.png", png(4, 4)))).copyOf(40))
        Files.createDirectories(files.resolve("Standard/Extras"))
        picker.choose(files.resolve("Standard"))
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 3 chapters. 1 file couldn't be read.", state.notice)
        val edition = state.editions.single()
        assertEquals("Standard", edition.seriesTitle)
        assertEquals(listOf("Ch. 41", "Ch. 42 - Translation A", "Ch. 43"), edition.chapters.map { it.title })
        val bindings = withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }
        assertEquals(listOf(null, ChapterKind.Archive, ChapterKind.Archive, ChapterKind.Folder), bindings.map { it.kind })
        assertEquals(listOf(null, "grant-1", "grant-1", "grant-1"), bindings.map { it.grantReference })
        assertTrue(bindings.first().editionId != null, "The folder itself is bound to the edition")
        assertEquals(setOf("grant-1"), grants.held)
    }

    private fun Library.series(): Path {
        archive("Series/Ch. 1.cbz", "1-1", "1-2")
        archive("Series/Ch. 2.cbz", "2-1", "2-2")
        return files.resolve("Series")
    }

    private suspend fun Library.bindingGrants(): Map<String, String?> =
        withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }
            .associate { Path.of(it.accessReference).fileName.toString() to it.grantReference }

    @Test
    fun fileInsideAnAddedFolderIsTheSameChapterWhenAddedAlone() = library {
        val folder = series()
        picker.choose(folder, folder.resolve("Ch. 1.cbz"))
        val controller = open()
        val first = controller.run { addFolder() }
        val second = controller.run { addFile() }
        controller.close()

        assertEquals("Already in your library.", second.notice)
        assertEquals(first.chapters.map { it.id }, second.chapters.map { it.id })
        assertEquals(mapOf("Series" to null, "Ch. 1.cbz" to "grant-2", "Ch. 2.cbz" to "grant-1"), bindingGrants())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun folderAddedAfterOneOfItsFilesJoinsThatFilesSeries() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder)
        val controller = open()
        val first = controller.run { addFile() }.chapters.single()
        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        val edition = state.editions.single()
        assertEquals("Ch. 1", edition.seriesTitle)
        assertEquals(listOf(first.id), edition.chapters.take(1).map { it.id })
        assertEquals(mapOf("Ch. 1.cbz" to "grant-2", "Series" to null, "Ch. 2.cbz" to "grant-2"), bindingGrants())
        assertEquals(setOf("grant-2"), grants.held)
    }

    @Test
    fun folderWhoseFilesWereAddedAsSeparateSeriesIsRefusedWithoutChanges() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder.resolve("Ch. 2.cbz"), folder)
        val controller = open()
        controller.run { addFile() }
        controller.run { addFile() }
        val before = contentsWhileOpen(controller)
        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Those files are already in your library in a different arrangement.", state.notice)
        assertEquals(before, contents())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun folderGrantIsReleasedOnceEveryChapterWasRelinkedElsewhere() = library {
        val folder = series()
        picker.choose(folder)
        val controller = open()
        val added = controller.run { addFolder() }.chapters
        val moved = Files.createDirectories(files.resolve("Moved"))
        for (chapter in listOf("Ch. 1.cbz", "Ch. 2.cbz")) Files.move(folder.resolve(chapter), moved.resolve(chapter))
        picker.choose(moved.resolve("Ch. 1.cbz"), moved.resolve("Ch. 2.cbz"))
        added.forEach { chapter -> controller.run { relink(chapter.id) } }
        controller.close()

        assertEquals(setOf("grant-2", "grant-3"), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
    }

    @Test
    fun folderOfImagesIsOneChapter() = library {
        picker.choose(folder("Long folder", "strip"))
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Long folder", state.editions.single().seriesTitle)
        assertEquals(listOf("Long folder"), state.chapters.map { it.title })
        assertEquals(ChapterKind.Folder, withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.single().kind)
    }

    @Test
    fun folderReturnedWhenAskedForAFileIsStoredAsAFolderAndStaysReadyAfterARescan() = library {
        picker.choose(folder("Chapter 7", "a", "b"))
        val controller = open()

        controller.run { addFile() }
        val scanned = controller.run { rescan() }
        controller.close()

        assertEquals(Ready, scanned.chapters.single().availability)
        assertEquals("All chapters are ready.", scanned.notice)
        assertEquals(ChapterKind.Folder, withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.single().kind)
    }

    @Test
    fun identicalCopyAtAnotherPathStaysASeparateChapter() = library {
        val original = archive("Original/Chapter 42.cbz", "a", "b", "c")
        val second = files.resolve("Second edition/Chapter 42.cbz")
        Files.createDirectories(second.parent)
        Files.copy(original, second)
        picker.choose(original, second)
        val controller = open()

        controller.run { addFile() }
        val state = controller.run { addFile() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        assertEquals(2, state.chapters.map { it.id }.distinct().size)
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun movedChapterIsFoundUnavailableAndRelinkedInPlaceWithoutAsking() = library {
        val original = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(original)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        val moved = files.resolve("Moved/Chapter 42.cbz")
        Files.createDirectories(moved.parent)
        Files.move(original, moved)
        val scanned = controller.run { rescan() }
        picker.choose(moved)
        val relinked = controller.run { relink(added.id) }
        controller.close()

        assertEquals(Unavailable, scanned.chapters.single().availability)
        assertEquals("1 chapter can't be opened. Use Relink to find it.", scanned.notice)
        assertEquals(listOf("archive", "archive"), picker.asked)
        assertEquals("Relinked “Chapter 42”.", relinked.notice)
        assertEquals(added.id, relinked.chapters.single().id)
        assertEquals(Ready, relinked.chapters.single().availability)
        val oldReference = original.toRealPathOf()
        assertEquals(before.map { it.replace(oldReference, moved.toRealPath().toString()) }, contents())
        assertEquals(setOf("grant-2"), grants.held)
    }

    @Test
    fun relinkToDifferentPagesAsksAndKeepsTheLibraryWhenDeclined() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        picker.choose(archive("Replacement/Chapter 42.cbz", "d", "e", "f"))
        controller.relink(added.id)
        val question = controller.question()
        assertEquals("Use these pages?", question.title)
        assertEquals("The pages in “Chapter 42.cbz” don't match “Chapter 42”. Use them as a new version of this chapter?", question.message)
        assertEquals("Use new pages", question.confirmLabel)
        assertEquals("Cancel", question.dismissLabel)
        question.answer(false)
        val declined = controller.idle()

        assertNull(declined.question)
        assertEquals(before, contentsWhileOpen(controller))
        assertEquals(setOf("grant-1"), grants.held)

        picker.choose(files.resolve("Replacement/Chapter 42.cbz"))
        controller.relink(added.id)
        controller.question().answer(true)
        val accepted = controller.idle()
        controller.close()

        assertEquals(added.id, accepted.chapters.single().id)
        val revisions = withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }
        assertEquals(listOf(1, 2), revisions.map { it.revision })
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun relinkToAFileSharingOnlySomePagesStillAsks() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()

        picker.choose(archive("Shared page/Chapter 42.cbz", "a", "e", "f"))
        controller.relink(added.id)
        val question = controller.question()
        question.answer(false)
        controller.idle()
        controller.close()

        assertEquals("Use these pages?", question.title)
        assertEquals(1, withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }.size)
    }

    @Test
    fun relinkToAnIdenticalCopyWithAnUnreadablePageStillAsks() = library {
        val original = files.resolve("Original/Chapter 42.cbz")
        Files.createDirectories(original.parent)
        val damaged = TestZip.Entry("2.png", png(800, 1200, "b"), TestZip.DEFLATED, compressed = ByteArray(64) { 0x7f })
        Files.write(original, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "a")), damaged)))
        val copy = files.resolve("Copy/Chapter 42.cbz")
        Files.createDirectories(copy.parent)
        Files.copy(original, copy)
        picker.choose(original, copy)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()

        controller.relink(added.id)
        val question = controller.question()
        question.answer(false)
        controller.idle()
        controller.close()

        assertEquals(1, added.failedPages)
        assertEquals("Use these pages?", question.title)
        assertEquals(original.toRealPath().toString(), withLibrary(databasePath) { db -> db.read { it.chapterBinding(added.id) } }?.accessReference)
    }

    @Test
    fun relinkOntoAFileOfAnotherChapterIsRefused() = library {
        val first = archive("A/Chapter 42.cbz", "a", "b", "c")
        val second = archive("B/Chapter 43.cbz", "d", "e", "f")
        picker.choose(first, second)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        controller.run { addFile() }
        val before = contentsWhileOpen(controller)

        picker.choose(second)
        val state = controller.run { relink(added.id) }
        controller.close()

        assertEquals("“Chapter 43.cbz” is already in your library.", state.notice)
        assertEquals(before, contents())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun changedPagesAtTheSamePathNeedAnExplicitUpdate() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        val time = Files.getLastModifiedTime(chapter)
        picker.choose(chapter)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        archive("Original/Chapter 42.cbz", "d", "e", "f")
        Files.setLastModifiedTime(chapter, time)
        picker.choose(chapter)
        controller.addFile()
        val readded = controller.question()
        readded.answer(false)
        val keptOnAdd = controller.idle()

        controller.rescan()
        val rescanned = controller.question()
        rescanned.answer(false)
        val keptOnRescan = controller.idle()
        val keptContents = contentsWhileOpen(controller)

        controller.rescan()
        controller.question().answer(true)
        val updated = controller.idle()
        controller.close()

        assertEquals("Update changed chapters?", readded.title)
        assertEquals(
            "1 chapter now has different pages.",
            readded.message,
        )
        assertEquals("Update", readded.confirmLabel)
        assertEquals("Keep current", readded.dismissLabel)
        assertEquals("Kept your library as it was.", keptOnAdd.notice)
        assertEquals(Changed, keptOnRescan.chapters.single().availability)
        assertEquals(before, keptContents)
        assertEquals("Updated 1 chapter.", updated.notice)
        assertEquals(Ready, updated.chapters.single().availability)
        assertEquals(added.id, updated.chapters.single().id)
        assertEquals(listOf(1, 2), withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }.map { it.revision })
    }

    @Test
    fun rescanAfterAnAcceptedUpdateFindsTheChapterReadyWithoutAsking() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter)
        val controller = open()
        controller.run { addFile() }
        archive("Original/Chapter 42.cbz", "d", "e", "f")
        val (updated, askedFirst) = controller.runAnswering(true) { rescan() }
        val (rescanned, askedAgain) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals("Updated 1 chapter.", updated.notice)
        assertEquals(listOf("Update changed chapters?"), askedFirst)
        assertEquals(emptyList(), askedAgain)
        assertEquals("All chapters are ready.", rescanned.notice)
        assertEquals(Ready, rescanned.chapters.single().availability)
    }

    @Test
    fun decliningToUpdateWhenAddingAFolderKeepsTheWholeLibraryAndReleasesTheFolderGrant() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        archive("Original/Chapter 42.cbz", "d", "e", "f")
        archive("Original/Extra.cbz", "x", "y")
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Original"))
        val (kept, askedToKeep) = controller.runAnswering(false) { addFolder() }
        val keptContents = contentsWhileOpen(controller)
        val heldAfterKeeping = grants.held.toSet()

        picker.choose(files.resolve("Original"))
        val (updated, askedToUpdate) = controller.runAnswering(true) { addFolder() }
        controller.close()

        assertEquals(listOf("Update changed chapters?"), askedToKeep)
        assertEquals("Kept your library as it was.", kept.notice)
        assertEquals(before, keptContents)
        assertEquals(setOf("grant-1"), heldAfterKeeping)
        assertEquals(listOf("Update changed chapters?"), askedToUpdate)
        assertEquals("Added 1 chapter. Updated 1 chapter.", updated.notice)
        val edition = updated.editions.single()
        assertEquals(setOf("Chapter 42", "Extra"), edition.chapters.mapTo(HashSet()) { it.title })
        assertTrue(added.id in edition.chapters.map { it.id })
        assertEquals(listOf(1, 2), withLibrary(databasePath) { db -> db.read { it.manifestRevisions(added.id) } }.map { it.revision })
        assertEquals(setOf("grant-3"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun folderWhoseChangedFilesBelongToSeparateSeriesIsRefusedWithoutAsking() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder.resolve("Ch. 2.cbz"))
        val controller = open()
        controller.run { addFile() }
        controller.run { addFile() }
        archive("Series/Ch. 1.cbz", "changed 1", "changed 2")
        val before = contentsWhileOpen(controller)

        for (answer in listOf(false, true)) {
            picker.choose(folder)
            val (state, asked) = controller.runAnswering(answer) { addFolder() }

            assertEquals(emptyList(), asked, "answering $answer")
            assertEquals("Those files are already in your library in a different arrangement.", state.notice)
            assertEquals(before, contentsWhileOpen(controller), "answering $answer")
        }
        controller.close()
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun folderWithAFileOfATitleKeptSeparatelyIsRefusedBeforeAnythingIsAsked() = library {
        archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        val kept = files.resolve("Selected/One.cbz").toRealPath().toString()
        withLibrary(databasePath) {}
        keepAway(kept)
        picker.choose(files.resolve("Selected"), files.resolve("Selected"), files.resolve("Selected"), files.resolve("Selected"))
        val controller = open()
        controller.idle()
        try {
            for ((variant, state) in listOf(
                "a member" to Triple(true, false, false),
                "outside the library" to Triple(false, false, false),
                "removed" to Triple(true, false, true),
                "hidden in a category" to Triple(true, true, false),
            )) {
                keepAway(kept, added = state.first, hidden = state.second, removed = state.third)
                val before = snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding", "edition_category")
                val (after, asked) = controller.runAnswering(true) { addFolder() }

                assertEquals(emptyList(), asked, variant)
                assertEquals(KEPT_FILES, after.notice, variant)
                assertFalse("One" in after.notice.orEmpty() || "Kept elsewhere" in after.notice.orEmpty(), variant)
                assertTrue(after.editions.none { it.seriesTitle == "Selected" }, variant)
                assertEquals(before, snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding", "edition_category"), variant)
            }
        } finally {
            controller.close()
        }
        assertEquals(emptySet<String>(), grants.held)
        assertEquals(listOf("grant-1", "grant-2", "grant-3", "grant-4"), grants.released)
    }

    @Test
    fun folderLeavingOutAFileOfATitleKeptSeparatelyIsRefusedBeforeAnythingIsAsked() = library {
        archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        // A subfolder with no pages of its own is not a chapter, so the import leaves it out.
        Files.createDirectories(files.resolve("Selected/Extras"))
        val kept = files.resolve("Selected/Extras").toRealPath().toString()
        withLibrary(databasePath) {}
        keepAway(kept)
        picker.choose(files.resolve("Selected"))
        // Read while no controller holds the database, before it opens and after it closed.
        val before = snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding", "edition_category")
        val controller = open()
        val (state, asked) = try {
            controller.idle()
            controller.runAnswering(true) { addFolder() }
        } finally {
            controller.close()
        }
        assertEquals(before, snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding", "edition_category"))

        assertEquals(emptyList(), asked)
        assertEquals(KEPT_FILES, state.notice)
        assertFalse("Extras" in state.notice.orEmpty() || "Kept elsewhere" in state.notice.orEmpty())
        assertTrue(state.editions.none { it.seriesTitle == "Selected" })
        assertEquals(emptySet<String>(), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
    }

    @Test
    fun folderNoLongerListingAFileOfATitleKeptSeparatelyIsRefusedBeforeAnythingIsAsked() = library {
        archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        // The file of a title from a backup is gone, so the folder no longer lists it although it is its parent.
        val gone = archive("Selected/Three.cbz", "3-1").toRealPath()
        withLibrary(databasePath) {}
        keepAway(gone.toString())
        Files.delete(gone)
        picker.choose(files.resolve("Selected"))
        // Read while no controller holds the database, before it opens and after it closed.
        val before = snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding", "edition_category")
        val controller = open()
        val (state, asked) = try {
            controller.idle()
            controller.runAnswering(true) { addFolder() }
        } finally {
            controller.close()
        }
        assertEquals(before, snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding", "edition_category"))

        assertEquals(emptyList(), asked)
        assertEquals(KEPT_FILES, state.notice)
        assertFalse("Three" in state.notice.orEmpty() || "Kept elsewhere" in state.notice.orEmpty())
        assertTrue(state.editions.none { it.seriesTitle == "Selected" })
        assertEquals(emptySet<String>(), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
    }

    @Test
    fun fileOfATitleKeptSeparatelyIsRefusedAndOnlyNewGrantsAreReleased() = library {
        val plain = archive("Plain/Unrelated.cbz", "p")
        val kept = archive("Kept/Chapter 42.cbz", "k")
        withLibrary(databasePath) {}
        keepAway(kept.toRealPath().toString())
        picker.choose(plain, kept)
        val controller = open()
        val unrelated = controller.run { addFile() }.editions.single { it.seriesTitle == "Unrelated" }.chapters.single()
        val before = snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding")
        val (state, asked) = controller.runAnswering(true) { addFile() }
        controller.close()

        assertEquals(emptyList(), asked)
        assertEquals(KEPT_FILES, state.notice)
        assertFalse("Chapter 42" in state.notice.orEmpty() || "Kept elsewhere" in state.notice.orEmpty())
        assertEquals(setOf("Unrelated", "Kept elsewhere"), state.editions.map { it.seriesTitle }.toSet())
        assertEquals(before, snapshot("edition", "chapter", "manifest_revision", "page", "local_file_binding"))
        assertEquals(listOf(unrelated.id), state.editions.single { it.seriesTitle == "Unrelated" }.chapters.map { it.id })
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(listOf("grant-2"), grants.released)
    }

    private val KEPT_FILES = "Those files are kept separately in your library, so they weren't added."

    /** Every row of these tables, to show that a refused add wrote nothing. */
    private fun Library.snapshot(vararg tables: String): List<String> = withRawConnection(databasePath) { connection ->
        tables.flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table $it" } }
    }

    /** Keeps one chapter of a title that came from a backup, with the file at [reference] bound to it. */
    private fun Library.keepAway(reference: String, added: Boolean = true, hidden: Boolean = false, removed: Boolean = false) {
        val statements = mutableListOf(
            "INSERT INTO import_collection (id, format) VALUES ('c', 'android') ON CONFLICT DO NOTHING",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7') ON CONFLICT DO NOTHING",
            "INSERT INTO series (id, title) VALUES ('s-kept', 'Kept elsewhere') ON CONFLICT DO NOTHING",
            "INSERT INTO edition (id, series_id) VALUES ('e-kept', 's-kept') ON CONFLICT DO NOTHING",
            "INSERT INTO chapter (id, edition_id, number) VALUES ('ch-kept', 'e-kept', '1') ON CONFLICT DO NOTHING",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e-kept', 'c', '7', '/kept', 1) ON CONFLICT DO NOTHING",
            "INSERT INTO local_file_binding (id, access_reference, chapter_id) VALUES ('b-kept', '$reference', 'ch-kept') ON CONFLICT DO NOTHING",
        )
        if (hidden) {
            statements += "INSERT INTO category (id, name, hidden) VALUES ('cat-kept', 'Private', 1) ON CONFLICT DO NOTHING"
            statements += "INSERT INTO edition_category (edition_id, category_id) VALUES ('e-kept', 'cat-kept') ON CONFLICT DO NOTHING"
        }
        rawExecute(databasePath, *statements.toTypedArray())
        rawExecute(
            databasePath,
            "UPDATE imported_edition SET added = ${if (added) 1 else 0} WHERE edition_id = 'e-kept'",
            "UPDATE edition SET removed_at = ${if (removed) 1700000000000L else "NULL"} WHERE id = 'e-kept'",
        )
    }

    @Test
    fun linksAndSpecialFilesInsideAnAddedFolderAreNotAdded() = library {
        val outside = archive("Outside/Elsewhere.cbz", "x")
        val images = folder("Outside/Images", "y")
        archive("Selected/Ch. 1.cbz", "1")
        Files.createSymbolicLink(files.resolve("Selected/Linked.cbz"), outside)
        Files.createSymbolicLink(files.resolve("Selected/Linked images"), images)
        picker.choose(files.resolve("Selected"))
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        assertEquals(listOf("Ch. 1"), state.chapters.map { it.title })
        val selected = files.resolve("Selected").toRealPath().toString()
        val references = withLibrary(databasePath) { db -> db.read { it.localFileBindings() } }.map { it.accessReference }
        assertEquals(listOf(selected, files.resolve("Selected/Ch. 1.cbz").toRealPath().toString()), references)
    }

    @Test
    fun chapterReplacedByALinkIsUnavailableAndStaysBoundToItsOwnPath() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter)
        val controller = open()
        controller.run { addFile() }
        val before = contentsWhileOpen(controller)
        val elsewhere = archive("Elsewhere/Chapter 42.cbz", "d", "e", "f")
        Files.delete(chapter)
        Files.createSymbolicLink(chapter, elsewhere)

        val (state, asked) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals(emptyList(), asked)
        assertEquals(Unavailable, state.chapters.single().availability)
        assertEquals(before, contents())
    }

    @Test
    fun folderStillBeingListedIsNotAddedInPartAndCanBeAddedOnceListed() = library {
        archive("Series/Ch. 1.cbz", "1-1", "1-2")
        folder("Series/Ch. 2", "2-1", "2-2")
        var incompleteListings = 1
        var incompleteChapters = 1
        val documents = object : LocalDocuments by PathDocuments() {
            override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren {
                if (folder.name == "Series" && incompleteListings-- > 0) throw ListingIncompleteException(folder.name)
                return PathDocuments().children(folder, limit)
            }

            override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex {
                if (document.name == "Ch. 2" && incompleteChapters-- > 0) throw ListingIncompleteException(document.name)
                return PathDocuments().index(document, indexer)
            }
        }
        picker.choose(files.resolve("Series"), files.resolve("Series"), files.resolve("Series"))
        val controller = open(documents)

        val listing = controller.run { addFolder() }
        val indexing = controller.run { addFolder() }
        val afterwards = contentsWhileOpen(controller)
        val complete = controller.run { addFolder() }
        controller.close()

        assertEquals("“Series” isn't fully available yet. Try again in a moment.", listing.notice)
        assertEquals("“Ch. 2” isn't fully available yet. Try again in a moment.", indexing.notice)
        assertEquals(emptyList(), afterwards)
        assertEquals("Added 2 chapters.", complete.notice)
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun folderWithMoreFilesThanTheLimitIsRefused() = library {
        repeat(5) { archive("Big/Ch. $it.cbz", "$it") }
        picker.choose(files.resolve("Big"))
        val controller = open(indexer = LocalChapterIndexer(ChapterIndexLimits(maxEntries = 3)))

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("“Big” has too many files to add.", state.notice)
        assertEquals(emptyList(), contents())
        assertEquals(emptySet(), grants.held)
    }

    @Test
    fun subfolderWithMoreFilesThanTheLimitRefusesTheWholeFolderBeforeLookingForPages() = library {
        val limits = ChapterIndexLimits(maxEntries = 3)
        picker.choose(archive("Other/Ch. 9.cbz", "9"))
        val controller = open(indexer = LocalChapterIndexer(limits))
        controller.run { addFile() }
        Files.write(files.resolve("Series/cover.jpg").also { Files.createDirectories(it.parent) }, jpeg(600, 900))
        val chapter = Files.createDirectories(files.resolve("Series/Ch. 1"))
        val notes = (1..4).map { Files.write(chapter.resolve("notes $it.txt"), byteArrayOf(1)) }
        val before = contentsWhileOpen(controller)

        // No page among the first entries listed, as when the pages come after the limit.
        picker.choose(files.resolve("Series"))
        val withoutPages = controller.run { addFolder() }
        val afterWithoutPages = contentsWhileOpen(controller)

        notes.drop(2).forEach(Files::delete)
        folder("Series/Ch. 1", "1-1", "1-2")
        picker.choose(files.resolve("Series"))
        val withPages = controller.run { addFolder() }
        val afterWithPages = contentsWhileOpen(controller)
        val heldAfterRefusals = grants.held.toSet()

        notes.take(2).forEach(Files::delete)
        picker.choose(files.resolve("Series"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals("“Ch. 1” has too many files to add.", withoutPages.notice)
        assertEquals("“Ch. 1” has too many files to add.", withPages.notice)
        assertEquals(before, afterWithoutPages)
        assertEquals(before, afterWithPages)
        assertEquals(setOf("grant-1"), heldAfterRefusals)
        assertEquals("Added 1 chapter.", retried.notice)
        assertEquals(listOf("Ch. 1"), retried.editions.single { it.seriesTitle == "Series" }.chapters.map { it.title })
        assertEquals(setOf("grant-1", "grant-4"), grants.held)
    }

    @Test
    fun folderIsRefusedWhenSkippingAnUnreadableFileWouldSeparateItFromItsSeries() = library {
        val one = archive("Selected/One.cbz", "1-1", "1-2")
        val good = Files.readAllBytes(one)
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        Files.write(one, "broken".encodeToByteArray())
        archive("Selected/Two.cbz", "2-1")
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val afterRefusal = contentsWhileOpen(controller)
        val heldAfterRefusal = grants.held.toSet()

        Files.write(one, good)
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }

        Files.write(one, "broken".encodeToByteArray())
        picker.choose(files.resolve("Selected"))
        val inItsSeries = controller.run { addFolder() }
        controller.close()

        assertEquals("“One.cbz” isn't a chapter Renkan can open.", refused.notice)
        assertEquals(before, afterRefusal)
        assertEquals(setOf("grant-1"), heldAfterRefusal)
        assertEquals("Added 1 chapter.", retried.notice)
        val edition = retried.editions.single()
        assertEquals(listOf(added.id), edition.chapters.filter { it.title == "One" }.map { it.id })
        assertEquals(setOf("One", "Two"), edition.chapters.mapTo(HashSet()) { it.title })
        assertEquals("1 file couldn't be read.", inItsSeries.notice)
        assertEquals(retried.editions.map { it.id }, inItsSeries.editions.map { it.id })
        assertEquals(setOf("grant-3", "grant-4"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    /**
     * Adds Selected/One.cbz alone, moves it away, puts [replacement] at its path and adds Selected,
     * which also holds [others]. Then restores One.cbz and adds Selected again.
     */
    private fun boundFileSkippedInsideAnAddedFolder(
        others: Library.() -> Unit,
        replacement: Library.(Path) -> Unit,
        check: suspend Library.(refused: LibraryState, retried: LibraryState, unchanged: Boolean, addedId: ChapterId) -> Unit,
    ) = library {
        val one = archive("Selected/One.cbz", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val moved = Files.move(one, files.resolve("One moved.cbz"))
        replacement(one)
        others()
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val unchanged = before == contentsWhileOpen(controller) && grants.held == setOf("grant-1")

        Files.deleteIfExists(one)
        Files.move(moved, one)
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        check(refused, retried, unchanged, added.id)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    private fun Library.linkToElsewhere(path: Path) {
        Files.createSymbolicLink(path, archive("Elsewhere/One.cbz", "x"))
    }

    private fun Library.namedPipe(path: Path) {
        check(ProcessBuilder("mkfifo", path.toString()).inheritIO().start().waitFor() == 0) { "mkfifo failed" }
    }

    private suspend fun Library.assertRefusedThenAddedToItsSeries(
        refused: LibraryState,
        retried: LibraryState,
        unchanged: Boolean,
        addedId: ChapterId,
        notice: String = "Renkan couldn't read “One.cbz”.",
    ) {
        assertEquals(notice, refused.notice)
        assertTrue(unchanged, "The refused folder changed the library or kept its grant.")
        assertEquals("Added 1 chapter.", retried.notice)
        val edition = retried.editions.single()
        assertEquals(listOf(addedId), edition.chapters.filter { it.title == "One" }.map { it.id })
        assertEquals(setOf("One", "Two"), edition.chapters.mapTo(HashSet()) { it.title })
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun folderIsRefusedWhenAFileOfItsSeriesWasReplacedByALinkAndAddedOnceRestored() = boundFileSkippedInsideAnAddedFolder(
        others = { archive("Selected/Two.cbz", "2-1") },
        replacement = { linkToElsewhere(it) },
        check = { refused, retried, unchanged, addedId -> assertRefusedThenAddedToItsSeries(refused, retried, unchanged, addedId) },
    )

    @Test
    fun folderIsRefusedWhenAFileOfItsSeriesWasReplacedByANamedPipeAndAddedOnceRestored() {
        if (isWindows) return
        boundFileSkippedInsideAnAddedFolder(
            others = { archive("Selected/Two.cbz", "2-1") },
            replacement = { namedPipe(it) },
            check = { refused, retried, unchanged, addedId -> assertRefusedThenAddedToItsSeries(refused, retried, unchanged, addedId) },
        )
    }

    @Test
    fun folderOfLooseImagesIsRefusedWhenAFileOfItsSeriesInsideItWasReplacedByALink() = boundFileSkippedInsideAnAddedFolder(
        others = { folder("Selected", "loose-1", "loose-2") },
        replacement = { linkToElsewhere(it) },
        check = { refused, retried, unchanged, addedId ->
            assertEquals("Renkan couldn't read “One.cbz”.", refused.notice)
            assertTrue(unchanged, "The refused folder changed the library or kept its grant.")
            assertEquals("Already in your library.", retried.notice)
            assertEquals(listOf(listOf(addedId)), retried.editions.map { edition -> edition.chapters.map { it.id } })
        },
    )

    private val oneMissingFromSelected =
        "“One.cbz” from your library is no longer in “Selected”. Put it back, or use Rescan and Relink to find it, then add the folder again."

    @Test
    fun folderIsRefusedWhenAFileOfItsSeriesIsMissingFromItAndAddedOnceRestored() = boundFileSkippedInsideAnAddedFolder(
        others = { archive("Selected/Two.cbz", "2-1") },
        replacement = {},
        check = { refused, retried, unchanged, addedId ->
            assertRefusedThenAddedToItsSeries(refused, retried, unchanged, addedId, notice = oneMissingFromSelected)
        },
    )

    @Test
    fun folderOfLooseImagesIsRefusedWhenAFileOfItsSeriesInsideItIsMissing() = boundFileSkippedInsideAnAddedFolder(
        others = { folder("Selected", "loose-1", "loose-2") },
        replacement = {},
        check = { refused, retried, unchanged, addedId ->
            assertEquals(oneMissingFromSelected, refused.notice)
            assertTrue(unchanged, "The refused folder changed the library or kept its grant.")
            assertEquals("Already in your library.", retried.notice)
            assertEquals(listOf(listOf(addedId)), retried.editions.map { edition -> edition.chapters.map { it.id } })
        },
    )

    @Test
    fun folderRefusedForAMissingFileIsAddedOnceThatFileIsRelinkedElsewhere() = library {
        val one = archive("Selected/One.cbz", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFile() }
        val moved = Files.move(one, files.resolve("One moved.cbz"))
        archive("Selected/Two.cbz", "2-1")

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val rescanned = controller.run { rescan() }
        picker.choose(moved)
        controller.run { relink(added.chapters.single().id) }
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals(oneMissingFromSelected, refused.notice)
        assertEquals(Unavailable, rescanned.chapters.single().availability)
        assertEquals("Added 1 chapter.", retried.notice)
        val oneId = added.chapters.single().id
        assertEquals(listOf(added.editions.single().id), retried.editions.filter { edition -> edition.chapters.any { it.id == oneId } }.map { it.id })
        assertEquals(listOf(listOf("Two")), retried.editions.filter { it.id != added.editions.single().id }.map { edition -> edition.chapters.map { it.title } })
        assertEquals(setOf("grant-3", "grant-4"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun chapterMissingFromAFolderOfItsOwnSeriesDoesNotStopAddingTheRest() = library {
        val one = archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        picker.choose(files.resolve("Selected"))
        val controller = open()
        val first = controller.run { addFolder() }
        val moved = Files.move(one, files.resolve("One moved.cbz"))
        archive("Selected/Three.cbz", "3-1")

        picker.choose(files.resolve("Selected"))
        val whileMissing = controller.run { addFolder() }
        Files.move(moved, one)
        picker.choose(files.resolve("Selected"))
        val restored = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", whileMissing.notice)
        assertEquals(first.editions.map { it.id }, whileMissing.editions.map { it.id })
        assertEquals(first.chapters.mapTo(HashSet()) { it.id }, whileMissing.chapters.filter { it.title != "Three" }.mapTo(HashSet()) { it.id })
        assertEquals("Already in your library.", restored.notice)
        assertEquals(whileMissing.chapters.mapTo(HashSet()) { it.id }, restored.chapters.mapTo(HashSet()) { it.id })
        assertEquals(setOf("grant-3"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun missingChaptersBesideTheFolderOrDeeperInsideItDoNotStopAddingIt() = library {
        val elsewhere = listOf(
            archive("Selected 2/One.cbz", "similar folder"),
            archive("SelectedOne.cbz", "same start"),
            archive("Selected/Sub/Deep.cbz", "deeper"),
        )
        picker.choose(*elsewhere.toTypedArray())
        val controller = open()
        elsewhere.forEach { _ -> controller.run { addFile() } }
        val away = Files.createDirectories(files.resolve("Away"))
        elsewhere.forEachIndexed { index, path -> Files.move(path, away.resolve("$index.cbz")) }
        archive("Selected/Two.cbz", "2-1")
        val before = controller.idle().editions

        picker.choose(files.resolve("Selected"))
        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", state.notice)
        assertEquals(before, state.editions.filter { edition -> edition.id in before.map { it.id } })
        assertEquals(listOf(listOf("Two")), state.editions.filter { edition -> edition.id !in before.map { it.id } }.map { e -> e.chapters.map { it.title } })
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun linkInPlaceOfAFileAlreadyInTheFoldersSeriesIsSkippedAndTheRestIsAdded() = library {
        val one = archive("Selected/One.cbz", "1-1")
        archive("Selected/Two.cbz", "2-1")
        picker.choose(files.resolve("Selected"))
        val controller = open()
        val first = controller.run { addFolder() }
        Files.delete(one)
        Files.createSymbolicLink(one, archive("Elsewhere/One.cbz", "x"))
        archive("Selected/Three.cbz", "3-1")

        picker.choose(files.resolve("Selected"))
        val second = controller.run { addFolder() }
        controller.close()

        assertEquals("Added 1 chapter.", second.notice)
        assertEquals(first.editions.map { it.id }, second.editions.map { it.id })
        assertEquals(setOf("One", "Two", "Three"), second.chapters.mapTo(HashSet()) { it.title })
        assertEquals(first.chapters.mapTo(HashSet()) { it.id }, second.chapters.filter { it.title != "Three" }.mapTo(HashSet()) { it.id })
    }

    @Test
    fun folderIsRefusedWhenAChapterFolderOfItsSeriesNoLongerHasPages() = library {
        val one = folder("Selected/One", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFolder() }.chapters.single()
        val pages = listOf(one.resolve("1.png"), one.resolve("2.png"))
        pages.forEach { Files.move(it, it.resolveSibling("${it.fileName}.hidden")) }
        archive("Selected/Two.cbz", "2-1")
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val afterRefusal = contentsWhileOpen(controller)

        pages.forEach { Files.move(it.resolveSibling("${it.fileName}.hidden"), it) }
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals("Renkan couldn't read “One”.", refused.notice)
        assertEquals(before, afterRefusal)
        assertEquals("Added 1 chapter.", retried.notice)
        assertEquals(listOf(added.id), retried.editions.single().chapters.filter { it.title == "One" }.map { it.id })
        assertEquals(setOf("grant-3"), grants.held)
    }

    @Test
    fun folderOfLooseImagesIsRefusedWhenAChapterFolderInsideItNoLongerHasPages() = library {
        val one = folder("Selected/One", "1-1", "1-2")
        picker.choose(one)
        val controller = open()
        val added = controller.run { addFolder() }.chapters.single()
        val pages = listOf(one.resolve("1.png"), one.resolve("2.png"))
        pages.forEach { Files.move(it, it.resolveSibling("${it.fileName}.hidden")) }
        Files.write(files.resolve("Selected/cover.jpg"), jpeg(600, 900))
        val before = contentsWhileOpen(controller)

        picker.choose(files.resolve("Selected"))
        val refused = controller.run { addFolder() }
        val afterRefusal = contentsWhileOpen(controller)

        pages.forEach { Files.move(it.resolveSibling("${it.fileName}.hidden"), it) }
        picker.choose(files.resolve("Selected"))
        val retried = controller.run { addFolder() }
        controller.close()

        assertEquals("Renkan couldn't read “One”.", refused.notice)
        assertEquals(before, afterRefusal)
        assertEquals("Already in your library.", retried.notice)
        assertEquals(listOf(added.id), retried.chapters.map { it.id })
        assertEquals(setOf("grant-3"), grants.held)
    }

    /** A CBZ whose second page cannot be inflated, so that page has no digest. */
    private fun Library.archiveWithUnreadablePage(relative: String, label: String): Path {
        val file = files.resolve(relative)
        Files.createDirectories(file.parent)
        val damaged = TestZip.Entry("2.png", png(800, 1200, "$label-2"), TestZip.DEFLATED, compressed = ByteArray(64) { 0x7f })
        Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "$label-1")), damaged)))
        return file
    }

    @Test
    fun chapterAddedWithAnUnreadablePageIsUnverifiedAtOnceAndAfterARescan() = library {
        picker.choose(archiveWithUnreadablePage("Original/Chapter 42.cbz", "a"))
        val controller = open()

        val added = controller.run { addFile() }.chapters.single()
        val (rescanned, _) = controller.runAnswering(false) { rescan() }
        controller.close()

        assertEquals(Unverified, added.availability)
        assertEquals(Unverified, rescanned.chapters.single().availability)
    }

    @Test
    fun chapterUpdatedToPagesWithoutDigestsIsUnverifiedAtOnceWhetherAddedRescannedOrRelinked() = library {
        val viaAdd = archive("Add/Chapter 1.cbz", "a1", "a2")
        val viaRescan = archive("Rescan/Chapter 2.cbz", "r1", "r2")
        val viaRelink = archive("Relink/Chapter 3.cbz", "l1", "l2")
        picker.choose(viaAdd, viaRescan, viaRelink)
        val controller = open()
        repeat(3) { controller.run { addFile() } }
        fun LibraryState.availabilityOf(title: String) = chapters.single { it.title == title }.availability

        archiveWithUnreadablePage("Add/Chapter 1.cbz", "a")
        picker.choose(viaAdd)
        val (updatedByAdd, askedOnAdd) = controller.runAnswering(true) { addFile() }

        archiveWithUnreadablePage("Rescan/Chapter 2.cbz", "r")
        val (updatedByRescan, askedOnRescan) = controller.runAnswering(true) { rescan() }

        val replacement = archiveWithUnreadablePage("Replacement/Chapter 3.cbz", "l")
        picker.choose(replacement)
        val relinkedId = updatedByRescan.chapters.single { it.title == "Chapter 3" }.id
        val (updatedByRelink, askedOnRelink) = controller.runAnswering(true) { relink(relinkedId) }

        val (rescanned, askedAgain) = controller.runAnswering(true) { rescan() }
        controller.close()

        assertEquals(listOf("Update changed chapters?"), askedOnAdd)
        assertEquals(Unverified, updatedByAdd.availabilityOf("Chapter 1"))
        assertEquals(listOf("Update changed chapters?"), askedOnRescan)
        assertEquals(Unverified, updatedByRescan.availabilityOf("Chapter 2"))
        assertEquals(Ready, updatedByRescan.availabilityOf("Chapter 3"))
        assertEquals(listOf("Use these pages?"), askedOnRelink)
        assertEquals(Unverified, updatedByRelink.availabilityOf("Chapter 3"))
        assertEquals(emptyList(), askedAgain)
        assertEquals(listOf(Unverified, Unverified, Unverified), listOf("Chapter 1", "Chapter 2", "Chapter 3").map(rescanned::availabilityOf))
    }

    @Test
    fun chapterWithUnreadablePagesIsUnverifiedAndRelinkingToItsOwnFileAsks() = library {
        val original = files.resolve("Original/Chapter 42.cbz")
        Files.createDirectories(original.parent)
        val damaged = TestZip.Entry("2.png", png(800, 1200, "b"), TestZip.DEFLATED, compressed = ByteArray(64) { 0x7f })
        Files.write(original, TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "a")), damaged)))
        picker.choose(original)
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        val (rescanned, askedOnRescan) = controller.runAnswering(true) { rescan() }
        picker.choose(original)
        val (relinked, askedOnRelink) = controller.runAnswering(false) { relink(added.id) }
        controller.close()

        assertEquals(emptyList(), askedOnRescan)
        assertEquals(Unverified, rescanned.chapters.single().availability)
        assertEquals("1 chapter has pages that can't be read, so it couldn't be fully checked.", rescanned.notice)
        assertEquals(listOf("Use these pages?"), askedOnRelink)
        assertNull(relinked.notice)
        assertEquals(before, contents())
    }

    @Test
    fun libraryThatCannotBeOpenedOffersNoActionAndNeverAsksForAFile() = library {
        rawExecute(databasePath, "PRAGMA application_id = ${0x524E4B4E}", "PRAGMA user_version = 99")
        picker.choose(archive("Original/Chapter 42.cbz", "a"), files.resolve("Original"))
        val controller = open()

        val loaded = controller.idle()
        controller.addFile()
        controller.addFolder()
        val state = controller.idle()
        controller.close()

        assertFalse(loaded.writable)
        assertEquals("Renkan can't open the library on this device.", state.notice)
        assertEquals(emptyList(), picker.asked)
        assertEquals(emptySet(), grants.held)
    }

    @Test
    fun actionCancelledBeforeItIsDispatchedEndsAndTheNextActionRuns() = library {
        val dispatcher = PausableDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val controller = open(scope = scope)
            controller.idle()

            dispatcher.paused = true
            controller.addFile()
            controller.cancel()
            dispatcher.resume()
            val cancelled = withTimeoutOrNull(5_000) { controller.idle() }

            picker.choose(archive("Original/Chapter 42.cbz", "a"))
            val next = withTimeoutOrNull(10_000) { controller.run { addFile() } }
            controller.close()

            assertNotNull(cancelled, "the cancelled action should end")
            assertEquals(listOf("archive"), picker.asked)
            assertEquals("Added 1 chapter.", next?.notice)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun actionCancelledWhileWaitingForAnEarlierOneEndsAndTheNextActionRuns() = library {
        val startUp = CountDownLatch(1)
        val documents = object : LocalDocuments by PathDocuments() {
            override fun discardStagedCopies() = startUp.await()
        }
        val controller = open(documents)

        controller.addFile()
        val waiting = controller.state.value.activity
        controller.cancel()
        startUp.countDown()
        val cancelled = withTimeoutOrNull(5_000) { controller.idle() }

        picker.choose(archive("Original/Chapter 42.cbz", "a"))
        val next = withTimeoutOrNull(10_000) { controller.run { addFile() } }
        controller.close()

        assertEquals(Adding, waiting)
        assertNotNull(cancelled, "the cancelled action should end")
        assertEquals(listOf("archive"), picker.asked)
        assertEquals("Added 1 chapter.", next?.notice)
    }

    @Test
    fun cancellingWhileReadingLeavesNoChapterAndReleasesTheNewGrant() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val documents = GatedDocuments()
        val controller = open(documents)
        controller.idle()

        controller.addFile()
        documents.entered.await()
        controller.cancel()
        val state = controller.idle()
        controller.close()

        assertEquals(emptyList(), state.editions)
        assertNull(state.notice)
        assertEquals(emptyList(), contents())
        assertEquals(emptySet(), grants.held)
        assertEquals(listOf("grant-1"), grants.released)
    }

    @Test
    fun cancellingWhileAQuestionIsOpenKeepsTheLibraryAndItsGrant() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val controller = open()
        val added = controller.run { addFile() }.chapters.single()
        val before = contentsWhileOpen(controller)

        picker.choose(archive("Replacement/Chapter 42.cbz", "d", "e", "f"))
        controller.relink(added.id)
        controller.question()
        controller.cancel()
        val state = controller.idle()
        controller.close()

        assertNull(state.question)
        assertEquals(before, contents())
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(listOf("grant-2"), grants.released)
    }

    @Test
    fun cancellingRightAfterCommitKeepsTheChapterAndTheGrantItUses() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        lateinit var controller: LibraryController
        controller = open(afterCommit = {
            controller.cancel()
            yield()
        })

        val state = controller.run { addFile() }
        controller.close()

        assertEquals(listOf("Chapter 42"), state.chapters.map { it.title })
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(emptyList(), grants.released)
    }

    @Test
    fun restartReleasesGrantsLeftByAnInterruptedPickAndKeepsTheLibrary() = library {
        picker.choose(archive("Original/Chapter 42.cbz", "a", "b", "c"))
        val first = open()
        val added = first.run { addFile() }.chapters.single()
        first.close()
        grants.take("grant-left-by-a-killed-process")

        val second = open()
        val reopened = second.idle()
        second.close()

        assertEquals(added.copy(availability = ChapterAvailability.Unchecked), reopened.chapters.single())
        assertEquals(setOf("grant-1"), grants.held)
        assertEquals(listOf("grant-left-by-a-killed-process"), grants.released)
    }

    @Test
    fun startDiscardsCopiesStagedByAnInterruptedRunBeforeAnyAction() = library {
        val events = mutableListOf<String>()
        val documents = object : LocalDocuments by PathDocuments() {
            override fun discardStagedCopies() {
                synchronized(events) { events += "discard" }
            }
        }
        picker.choose(null)
        val controller = open(documents)

        controller.run {
            synchronized(events) { events += "pick" }
            addFile()
        }
        controller.close()

        assertEquals(listOf("discard", "pick"), events)
    }

    @Test
    fun actionStartedWhileAnotherRunsIsIgnoredAndOneStartedRightAfterRuns() = library {
        val chapter = archive("Original/Chapter 42.cbz", "a", "b", "c")
        picker.choose(chapter, chapter)
        val controller = open()
        controller.idle()

        controller.addFile()
        controller.addFolder()
        controller.idle()
        controller.addFile()
        val state = controller.idle()
        controller.close()

        assertEquals(listOf("archive", "archive"), picker.asked)
        assertEquals("Already in your library.", state.notice)
    }

    @Test
    fun cancelledPickChangesNothing() = library {
        picker.choose(null)
        val controller = open()

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals(emptyList(), state.editions)
        assertNull(state.notice)
        assertEquals(emptySet(), grants.held)
    }

    @Test
    fun fileThatIsNotAChapterIsReportedAndItsGrantReleased() = library {
        val notes = files.resolve("notes.cbz")
        Files.write(notes, "not an archive".encodeToByteArray())
        picker.choose(notes)
        val controller = open()

        val state = controller.run { addFile() }
        controller.close()

        assertEquals("“notes.cbz” isn't a chapter Renkan can open.", state.notice)
        assertEquals(emptySet(), grants.held)
        assertNotEquals(emptyList(), grants.released)
    }

    /** Adds an edition of two chapters without pages, as adding it from a source does. */
    private suspend fun Library.remoteEdition(title: String) = withLibrary(databasePath) {}.also {
        withRawConnection(databasePath) { connection ->
            listOf(
                "INSERT INTO source_instance (id, package_name, source_id, profile_id, repository_address, signer, language) " +
                    "VALUES ('i1', 'app.example', 7, 'default', 'https://one.example/index.pb', '${"ab".repeat(32)}', '')",
                "INSERT INTO series (id, title) VALUES ('rs', '$title')",
                "INSERT INTO edition (id, series_id) VALUES ('re', 'rs')",
                "INSERT INTO remote_edition VALUES ('re', 'i1', '/series', NULL, 0, 0, 1)",
                "INSERT INTO chapter (id, edition_id, number) VALUES ('rc1', 're', '1'), ('rc2', 're', '2')",
                "INSERT INTO remote_chapter VALUES ('rc1', 're', '/1', 'First light', 0, 1), ('rc2', 're', '/2', NULL, 1, 1)",
            ).forEach(connection::execSQL)
        }
    }

    @Test
    fun chaptersWithoutPagesAreListedBesideLocalOnesAndOnlyTakeBookmarks() = library {
        remoteEdition("Remote")
        picker.choose(archive("Local/Chapter 1.cbz", "a"))
        val controller = open()
        controller.run { addFile() }

        val listed = controller.run { rescan() }
        val unresolved = listed.edition("Remote").chapters
        assertEquals(listOf("First light", "Chapter 2"), unresolved.map { it.title })
        assertEquals(listOf(Unresolved, Unresolved), unresolved.map { it.availability })
        assertEquals(listOf(null, null), unresolved.map { it.revision })
        assertEquals(Ready, listed.editions.single { it.seriesTitle != "Remote" }.chapters.single().availability)

        val notice = listed.notice
        controller.markRead(unresolved[0])
        controller.markUnread(unresolved[0])
        controller.setBookmark(unresolved[0].id, true)
        val marked = controller.state.first { it.edition("Remote").chapters[0].bookmarked }
        assertEquals(unresolved[0].copy(bookmarked = true), marked.edition("Remote").chapters[0])
        assertEquals(notice, marked.notice)
        controller.close()
    }

    @Test
    fun aFailedQueueReadAfterRemovalKeepsTheRemovalNoticeAndUndo() = library {
        remoteEdition("Remote")
        val controller = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), picker, grants, scope, onEditionRemoved = {
            error("Could not read the queue")
        })
        try {
            val remote = controller.idle().edition("Remote")
            controller.removeEdition(remote.id)
            val removed = controller.awaitState { it.removed.any { title -> title.id == remote.id } && !it.savingEditionChange }
            assertEquals("Removed “Remote” from your library. Renkan keeps its reading data so you can restore it. Nothing changed at its source.", removed.notice)
            assertEquals(remote.id, removed.undoableRemoval)
            controller.restoreEdition(remote.id)
            controller.awaitState { it.removed.isEmpty() && !it.savingEditionChange }
        } finally {
            controller.close()
        }
    }

    @Test
    fun removingASourceTitleEndsItsDownloadAfterTheRemovalCommits() = library {
        remoteEdition("Remote")
        val stopped = CompletableDeferred<EditionId>()
        lateinit var controller: LibraryController
        controller = LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), picker, grants, scope, onEditionRemoved = { id ->
            if (controller.openDatabase().read { it.edition(id)?.removedAt != null }) stopped.complete(id)
        })
        val remote = controller.idle().edition("Remote")
        controller.removeEdition(remote.id)
        controller.state.first { it.undoableRemoval != null && !it.savingEditionChange }
        assertTrue(stopped.isCompleted)
        assertEquals(remote.id, stopped.await())
        controller.close()
    }

    @Test
    fun removingAnEditionFromASourcePromisesNoFilesAndNoChangeAtTheSource() = library {
        remoteEdition("Remote")
        val controller = open()
        val remote = controller.idle().edition("Remote")
        assertEquals("7", remote.sourceName)
        assertNotNull(remote.sourceId)

        controller.removeEdition(remote.id)
        val removed = controller.state.first { it.undoableRemoval != null && !it.savingEditionChange }

        assertEquals("Removed “Remote” from your library. Renkan keeps its reading data so you can restore it. Nothing changed at its source.", removed.notice)
        assertTrue(removed.removed.single().fromSource)
        controller.restoreEdition(remote.id)
        assertEquals("Restored “Remote” to your library.", controller.state.first { it.removed.isEmpty() && !it.savingEditionChange }.notice)
        controller.close()
    }

    /** The synthetic seed as two real folders of CBZ files, each page labelled with its chapter and edition. */
    private fun Library.seedFolders(): Pair<Path, Path> {
        val standard = listOf("Ch. 41" to 3, "Ch. 42 - Translation A" to 3, "Ch. 42 - Translation B" to 3, "Ch. 42.5 - Extra" to 2, "Ch. 43" to 3)
        val collector = listOf("Ch. 41" to 3, "Ch. 42" to 3, "Ch. 43" to 3)
        for ((edition, chapters) in listOf("Standard" to standard, "Collector" to collector)) {
            for ((name, pages) in chapters) archive("$edition/$name.cbz", *Array(pages) { "$edition $name ${it + 1}" })
        }
        return files.resolve("Standard") to files.resolve("Collector")
    }

    private suspend fun LibraryController.awaitState(predicate: (LibraryState) -> Boolean): LibraryState =
        withTimeout(10_000) { state.first(predicate) }

    private fun LibraryState.edition(title: String): LibraryEdition = editions.single { it.seriesTitle == title }

    private fun LibraryState.chapter(edition: String, title: String): LibraryChapter = edition(edition).chapters.single { it.title == title }

    private fun Library.completionGenerations(chapterId: ChapterId): List<Long> = withRawConnection(databasePath) { connection ->
        connection.rows("SELECT generation FROM chapter_completion WHERE chapter_id = '${chapterId.value}' ORDER BY generation")
    }.map { it.toLong() }

    @Test
    fun seedFoldersStayTwoEditionsAndMarksOnEachTranslationOf42SurviveARestart() = library {
        val (standardFolder, collectorFolder) = seedFolders()
        picker.choose(standardFolder, collectorFolder)
        val controller = open()
        controller.run { addFolder() }
        val added = controller.run { addFolder() }

        assertEquals(listOf("Standard", "Collector"), added.editions.map { it.seriesTitle })
        val a = added.chapter("Standard", "Ch. 42 - Translation A")
        val b = added.chapter("Standard", "Ch. 42 - Translation B")
        val extra = added.chapter("Standard", "Ch. 42.5 - Extra")
        val standard41 = added.chapter("Standard", "Ch. 41")
        assertNotEquals(a.id, b.id)
        assertNotEquals(standard41.id, added.chapter("Collector", "Ch. 41").id)

        controller.markRead(a)
        controller.markRead(b)
        controller.setBookmark(extra.id, bookmarked = true)
        controller.awaitState { it.chapter("Standard", "Ch. 42 - Translation B").read && it.chapter("Standard", "Ch. 42.5 - Extra").bookmarked }
        controller.markUnread(b)
        controller.markRead(standard41)
        controller.awaitState { it.chapter("Standard", "Ch. 41").read && !it.chapter("Standard", "Ch. 42 - Translation B").read }
        controller.markUnread(standard41)
        val marked = controller.awaitState { !it.chapter("Standard", "Ch. 41").read }
        assertEquals("Marked “Ch. 41” unread.", marked.notice)
        controller.close()

        val reopened = open()
        val state = reopened.idle()
        reopened.close()

        assertEquals(listOf("Standard", "Collector"), state.editions.map { it.seriesTitle })
        assertEquals(true, state.chapter("Standard", "Ch. 42 - Translation A").read)
        assertEquals(0, state.chapter("Standard", "Ch. 42 - Translation A").generation)
        assertEquals(false, state.chapter("Standard", "Ch. 42 - Translation B").read)
        assertEquals(1, state.chapter("Standard", "Ch. 42 - Translation B").generation)
        assertEquals(true, state.chapter("Standard", "Ch. 42.5 - Extra").bookmarked)
        assertEquals(false, state.chapter("Standard", "Ch. 41").read)
        assertEquals(false, state.chapter("Collector", "Ch. 41").read)
        assertEquals(emptyList(), state.history, "Marks are not reading.")
        assertEquals(listOf(0L), completionGenerations(b.id))
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun markFromAnOutdatedListingIsRefusedWithANotice() = library {
        picker.choose(archive("Original/Ch. 1.cbz", "a"))
        val controller = open()
        val chapter = controller.run { addFile() }.chapters.single()
        withLibrary(databasePath) { db -> db.write { it.resetReading(chapter.id, expectedGeneration = 0) } }

        controller.markRead(chapter)
        val refused = controller.awaitState { it.notice != null && it.notice != "Added 1 chapter." }
        controller.close()

        assertEquals("“Ch. 1” changed since the library showed it, so it wasn't marked. Try again.", refused.notice)
        val progress = withLibrary(databasePath) { db -> db.read { it.readingProgress(chapter.id) } }
        assertEquals(false, progress.completed)
        assertEquals(1, progress.generation)
    }

    @Test
    fun removedEditionStaysOutOfListsAndRescansAcrossARestartKeepsItsFilesAndAccessAndComesBack() = library {
        val (standardFolder, collectorFolder) = seedFolders()
        picker.choose(standardFolder, collectorFolder)
        val controller = open()
        controller.run { addFolder() }
        val added = controller.run { addFolder() }
        val before = contentsWhileOpen(controller)
        val bytes = Files.walk(files).use { paths -> paths.filter(Files::isRegularFile).toList() }.associateWith { Files.readAllBytes(it).toList() }
        val standard = added.edition("Standard")

        controller.removeEdition(standard.id)
        val removed = controller.awaitState { state -> state.removed.isNotEmpty() }

        assertEquals(listOf("Collector"), removed.editions.map { it.seriesTitle })
        assertEquals(listOf(standard.id), removed.removed.map { it.id })
        assertEquals(standard.id, removed.undoableRemoval)
        assertEquals(
            "Removed “Standard” from your library. Its files stay on this device, and Renkan keeps access to them and their reading data so you can restore it.",
            removed.notice,
        )
        val moved = Files.move(standardFolder.resolve("Ch. 43.cbz"), files.resolve("Ch. 43.cbz"))
        assertEquals("All chapters are ready.", controller.run { rescan() }.notice)
        Files.move(moved, standardFolder.resolve("Ch. 43.cbz"))
        controller.close()
        assertEquals(setOf("grant-1", "grant-2"), grants.held)

        val reopened = open()
        val restarted = reopened.idle()
        assertEquals(listOf("Collector"), restarted.editions.map { it.seriesTitle })
        assertEquals(listOf(standard.id), restarted.removed.map { it.id })
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
        reopened.restoreEdition(standard.id)
        val restored = reopened.awaitState { it.removed.isEmpty() }
        assertEquals(listOf("Standard", "Collector"), restored.editions.map { it.seriesTitle })
        assertEquals(added.editions.map { e -> e.chapters.map { it.id } }, restored.editions.map { e -> e.chapters.map { it.id } })
        assertEquals("Restored “Standard” to your library.", restored.notice)
        assertEquals(before, contentsWhileOpen(reopened))

        reopened.removeEdition(standard.id)
        reopened.awaitState { it.removed.isNotEmpty() }
        picker.choose(standardFolder)
        val readded = reopened.run { addFolder() }
        reopened.close()

        assertEquals("Restored “Standard” to your library.", readded.notice)
        assertEquals(emptyList(), readded.removed)
        assertEquals(added.editions.map { e -> e.chapters.map { it.id } }, readded.editions.map { e -> e.chapters.map { it.id } })
        assertEquals(before, contents())
        assertEquals(bytes, Files.walk(files).use { paths -> paths.filter(Files::isRegularFile).toList() }.associateWith { Files.readAllBytes(it).toList() })
        assertEquals(setOf("grant-2", "grant-3"), grants.held)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun undoRestoresTheEditionJustRemoved() = library {
        val folder = series()
        picker.choose(folder)
        val controller = open()
        val edition = controller.run { addFolder() }.editions.single()

        controller.removeEdition(edition.id)
        val removed = controller.awaitState { it.undoableRemoval == edition.id }
        controller.restoreEdition(removed.undoableRemoval!!)
        val undone = controller.awaitState { it.removed.isEmpty() }
        controller.close()

        assertEquals(listOf(edition.id), undone.editions.map { it.id })
        assertNull(undone.undoableRemoval)
    }

    @Test
    fun folderSpanningARemovedEditionAndAnotherIsRefusedAndKeepsTheRemovedEditionAndItsGrant() = library {
        val folder = series()
        picker.choose(folder.resolve("Ch. 1.cbz"), folder.resolve("Ch. 2.cbz"), folder)
        val controller = open()
        val first = controller.run { addFile() }.editions.single()
        controller.run { addFile() }
        controller.removeEdition(first.id)
        controller.awaitState { it.removed.isNotEmpty() }
        val before = contentsWhileOpen(controller)

        val state = controller.run { addFolder() }
        controller.close()

        assertEquals("Those files are already in your library in a different arrangement.", state.notice)
        assertEquals(listOf(first.id), state.removed.map { it.id })
        assertEquals(before, contents())
        assertEquals(setOf("grant-1", "grant-2"), grants.held)
    }

    @Test
    fun favoritesAndCategoriesIncludingHiddenOnesArePublishedAndSurviveARestart() = library {
        val (standardFolder, collectorFolder) = seedFolders()
        picker.choose(standardFolder, collectorFolder)
        val controller = open()
        controller.run { addFolder() }
        val added = controller.run { addFolder() }
        val standard = added.edition("Standard").id
        val collector = added.edition("Collector").id

        controller.createCategory("Fixture Reading")
        controller.createCategory("  Fixture Hidden ")
        val created = controller.awaitState { it.categories.size == 2 }
        val (reading, hidden) = created.categories.map { it.id }
        controller.hideCategory(hidden)
        controller.setCategoryMember(standard, reading, member = true)
        controller.setCategoryMember(collector, hidden, member = true)
        controller.setFavorite(standard, favorite = true)
        controller.createCategory("fixture reading")
        val taken = controller.awaitState { it.notice?.startsWith("A category") == true }
        assertEquals("A category named “fixture reading” already exists.", taken.notice)
        controller.createCategory("   ")
        assertEquals("Enter a name for the category.", controller.awaitState { it.notice?.startsWith("Enter") == true }.notice)
        controller.close()

        val reopened = open()
        val state = reopened.idle()
        reopened.close()

        assertEquals(listOf(LibraryCategory(reading, "Fixture Reading", false), LibraryCategory(hidden, "Fixture Hidden", true)), state.categories)
        assertEquals(setOf(reading), state.edition("Standard").categories)
        assertEquals(setOf(hidden), state.edition("Collector").categories)
        assertEquals(listOf(true, false), state.editions.map { it.favorite })
        assertEquals(listOf("Standard"), state.editionsFor(LibraryFilter.All).map { it.seriesTitle })
        assertEquals(listOf("Collector"), state.editionsFor(LibraryFilter.Category(hidden)).map { it.seriesTitle })
    }

    @Test
    fun changesMadeWhileAnImportWaitsArePublishedAtOnceAndKeptOnceItFinishes() = library {
        val folder = series()
        picker.choose(folder)
        val documents = GatedDocuments()
        documents.gate.complete(Unit)
        val first = open(documents)
        val edition = first.run { addFolder() }.editions.single()
        first.close()

        val gated = GatedDocuments()
        val controller = open(gated)
        controller.idle()
        picker.choose(archive("Other/Ch. 9.cbz", "9"))
        controller.addFile()
        gated.entered.await()
        controller.setFavorite(edition.id, favorite = true)
        controller.setBookmark(edition.chapters.first().id, bookmarked = true)
        val during = controller.awaitState { state -> state.editions.single().favorite && state.editions.single().chapters.first().bookmarked }
        controller.removeEdition(edition.id)
        val refused = controller.awaitState { it.notice != null }

        gated.gate.complete(Unit)
        val after = controller.idle()
        controller.close()

        assertEquals(Adding, during.activity)
        assertEquals("“Series” wasn't removed because another action was running. Try again.", refused.notice)
        assertEquals(2, after.editions.size)
        assertTrue(after.editions.first { it.id == edition.id }.favorite)
        assertTrue(after.editions.first { it.id == edition.id }.chapters.first().bookmarked)
        assertEquals(emptyList(), after.removed)
    }

    @Test
    fun closingWhileTheDatabaseOpensEndsLookupsButSavesAcceptedEdits() = library {
        val opening = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller = withReaders { path ->
            opening.complete(Unit)
            release.await()
            LibraryDatabase.open(path, PackageFormat.Apk)
        }
        try {
            opening.await()
            controller.createCategory("Later")
            val lookup = scope.async(start = CoroutineStart.UNDISPATCHED) {
                controller.openImportedReader(EditionId("outside"), "/1")
            }
            assertFalse(lookup.isCompleted)
            val closing = controller.closeInBackground()
            withTimeout(5_000) { lookup.join() }
            release.complete(Unit)
            withTimeout(5_000) { closing.join() }

            val names = withLibrary(databasePath) { db -> db.read { reader -> reader.categories().map { it.name } } }
            assertEquals(listOf("Later"), names)
            assertNull(lookup.await())
        } finally {
            release.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun closingEndsAChapterLookupAndClosesADatabaseReturnedAfterCancellation() = library {
        val opened = CompletableDeferred<LibraryDatabase>()
        val release = CompletableDeferred<Unit>()
        val controller = withReaders { path ->
            val database = LibraryDatabase.open(path, PackageFormat.Apk)
            opened.complete(database)
            try {
                release.await()
            } catch (_: CancellationException) {
                // The file already opened. Return it even if shutdown cancelled the open.
            }
            database
        }
        val database = opened.await()
        try {
            val chapter = ChapterId("outside")
            controller.openChapter(chapter)
            val sessions = controller.privateField("sessions") as ReaderAdmission
            assertEquals(setOf(chapter), sessions.open())
            val closing = controller.closeInBackground()
            withTimeout(5_000) { closing.join() }
            assertFalse(closing.isCancelled)
            assertTrue(sessions.open().isEmpty())
        } finally {
            release.complete(Unit)
            controller.close()
        }
        assertFailsWith<IllegalStateException> { database.read { Unit } }
    }

    @Test
    fun closingWhileTheDatabaseOpensWaitsUntilItsFileIsClosed() = library {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connections = AtomicInteger()
        val opened = AtomicInteger()
        // The file opens on a thread that cancelling does not stop, as a real open does.
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                opening.countDown()
                check(release.await(10, SECONDS))
                val connection = BundledSQLiteDriver().open(fileName)
                opened.incrementAndGet()
                connections.incrementAndGet()
                return object : SQLiteConnection by connection {
                    override fun close() {
                        connection.close()
                        connections.decrementAndGet()
                    }
                }
            }
        }
        val controller = withReaders { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) }
        try {
            check(opening.await(10, SECONDS))
            val chapter = ChapterId("outside")
            controller.openChapter(chapter)
            val sessions = controller.privateField("sessions") as ReaderAdmission
            assertEquals(setOf(chapter), sessions.open())
            val closing = controller.closeInBackground()
            withTimeout(5_000) { until { sessions.open().isEmpty() } }
            assertNull(withTimeoutOrNull(500) { closing.join() }, "Closing ended while the database was still opening")
            release.countDown()
            closing.join()
            assertEquals(1, opened.get())
            assertEquals(0, connections.get())
        } finally {
            release.countDown()
            controller.close()
        }
    }

    @Test
    fun anEditAcceptedWhileAnUnstoppableOpenIsPendingIsSavedBeforeClosingEnds() = library {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The file opens on a thread that cancelling does not stop, as a real open does.
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                opening.countDown()
                check(release.await(10, SECONDS))
                return BundledSQLiteDriver().open(fileName)
            }
        }
        val controller = open(database = { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) })
        try {
            check(opening.await(10, SECONDS))
            controller.createCategory("Later")
            val closing = controller.closeInBackground()
            // Closing takes no more changes just before it waits for the queued ones.
            val edits = controller.privateField("edits") as Channel<*>
            withTimeout(5_000) { until { edits.isClosedForSend } }
            assertNull(withTimeoutOrNull(300) { closing.join() }, "Closing ended while the database was still opening")
            release.countDown()
            withTimeout(5_000) { closing.join() }

            assertFalse(closing.isCancelled)
            val names = withLibrary(databasePath) { db -> db.read { reader -> reader.categories().map { it.name } } }
            assertEquals(listOf("Later"), names)
        } finally {
            release.countDown()
            controller.close()
        }
    }

    @Test
    fun aLibraryWhoseScopeIsAlreadyCancelledDoesNotLeaveCallersWaitingForItsDatabase() = library {
        val opens = AtomicInteger()
        val cancelled = CoroutineScope(SupervisorJob().apply { cancel() })
        val controller = open(scope = cancelled, database = { path -> opens.incrementAndGet(); LibraryDatabase.open(path, PackageFormat.Apk) })

        val failure = runCatching { withTimeout(5_000) { controller.openDatabase() } }.exceptionOrNull()

        assertTrue(failure is CancellationException && failure !is TimeoutCancellationException, "Got $failure")
        assertEquals(0, opens.get())
    }

    @Test
    fun changesAskedForJustBeforeClosingAreSavedInOrder() = library {
        val folder = series()
        picker.choose(folder)
        val controller = open()
        val edition = controller.run { addFolder() }.editions.single()

        controller.setFavorite(edition.id, favorite = true)
        controller.setFavorite(edition.id, favorite = false)
        controller.setFavorite(edition.id, favorite = true)
        controller.createCategory("Later")
        controller.close()

        val reopened = open()
        val state = reopened.idle()
        reopened.close()
        assertTrue(state.editions.single().favorite)
        assertEquals(listOf("Later"), state.categories.map { it.name })
    }

    @Test
    fun markFromAListingShownBeforeARescanReplacedThePagesIsRefusedAndSaysWhy() = library {
        val parked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var commits = 0
        val controller = open(afterCommit = {
            if (++commits == 2) {
                parked.complete(Unit)
                release.await()
            }
        })
        picker.choose(archive("Ch1.cbz", "old"))
        val shown = controller.run { addFile() }.chapters.single()
        try {
            archive("Ch1.cbz", "new", "other")
            controller.rescan()
            controller.question().answer(true)
            parked.await()
            assertEquals(1, controller.state.value.chapters.single().pageCount)

            controller.markRead(shown)
            controller.setBookmark(shown.id, bookmarked = true)
            val changed = controller.awaitState { it.chapters.single().bookmarked }
            assertEquals(2, changed.chapters.single().pageCount)
            assertFalse(changed.chapters.single().read, "A mark made on the shown pages completed the new ones.")
        } finally {
            release.complete(Unit)
        }
        val after = controller.idle()
        controller.close()

        assertFalse(after.chapters.single().read)
        assertEquals(emptyList(), completionGenerations(shown.id))
        assertEquals("Updated 1 chapter. “Ch1” changed since the library showed it, so it wasn't marked. Try again.", after.notice)
    }

    @Test
    fun refusalDuringAnActionIsShownWhileItRunsAndKeptWithItsResult() = library {
        val folder = series()
        picker.choose(folder)
        val documents = GatedDocuments()
        documents.gate.complete(Unit)
        val first = open(documents)
        val edition = first.run { addFolder() }.editions.single()
        first.close()

        val gated = GatedDocuments()
        val controller = open(gated)
        controller.idle()
        picker.choose(archive("Other/Ch. 9.cbz", "9"))
        controller.addFile()
        gated.entered.await()
        controller.removeEdition(edition.id)
        val refused = controller.awaitState { it.notice != null }

        gated.gate.complete(Unit)
        val after = controller.idle()
        controller.close()

        assertEquals(Adding, refused.activity)
        assertFalse(refused.savingEditionChange)
        assertTrue(after.canStartAction)
        assertEquals("Added 1 chapter. ${refused.notice}", after.notice)
        assertEquals("“Series” wasn't removed because another action was running. Try again.", refused.notice)
        assertNull(after.undoableRemoval)
        assertEquals(2, after.editions.size)
        assertEquals(emptyList(), after.removed)
    }

    @Test
    fun removalAskedForWhileIdleIsSavedWithItsUndoAndAnActionAskedForRightAfterIsIgnored() = library {
        val dispatcher = PausableDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            picker.choose(series())
            val controller = open(scope = scope)
            val edition = controller.run { addFolder() }.editions.single()
            picker.choose(archive("Other/Ch. 9.cbz", "9"))

            dispatcher.paused = true
            controller.removeEdition(edition.id)
            controller.addFile()
            dispatcher.resume()
            val after = controller.awaitState { it.activity == null && (it.removed.isNotEmpty() || it.notice == "Added 1 chapter.") }
            controller.close()

            assertEquals(listOf(edition.id), after.removed.map { it.id })
            assertEquals(edition.id, after.undoableRemoval)
            assertTrue(after.notice!!.startsWith("Removed “Series” from your library."), after.notice)
            assertEquals(listOf("folder"), picker.asked)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun actionsStayUnavailableFromAcceptingRemovalsAndRestoresUntilTheLastOneIsShownEvenWhenOneFails() = library {
        val dispatcher = PausableDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                val connection = BundledSQLiteDriver().open(fileName)
                return object : SQLiteConnection by connection {
                    override fun prepare(sql: String): SQLiteStatement {
                        if (sql.startsWith("BEGIN")) dispatcher.awaitHeldSuspended()
                        return connection.prepare(sql)
                    }
                }
            }
        }
        try {
            picker.choose(series(), archive("Other/Ch. 9.cbz", "9"))
            val controller = open(scope = scope, database = { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) })
            controller.run { addFolder() }
            val (series, other) = controller.run { addFile() }.editions
            val asked = picker.asked.toList()

            dispatcher.paused = true
            controller.setFavorite(other.id, favorite = true)
            val afterQuickEdit = controller.state.value
            controller.removeEdition(series.id)
            val accepted = controller.state.value
            controller.removeEdition(other.id)
            // Still listed, so accepted, and refused as stale once the first removal is saved.
            controller.removeEdition(series.id)
            controller.addFile()
            val firstShown = dispatcher.runUntil(controller) { it.removed.size == 1 }
            controller.addFolder()
            val bothShown = dispatcher.runUntil(controller) { it.removed.size == 2 }
            controller.addFile()
            val lastShown = dispatcher.runUntil(controller) { !it.savingEditionChange }
            dispatcher.resume()
            controller.restoreEdition(other.id)
            val restored = controller.awaitState { it.removed.size == 1 && !it.savingEditionChange }
            picker.choose(archive("Third/Ch. 1.cbz", "x"))
            val added = controller.run { addFile() }
            controller.close()
            controller.removeEdition(added.editions.first().id)
            val closed = controller.state.value

            assertTrue(afterQuickEdit.canStartAction)
            assertTrue(accepted.savingEditionChange)
            assertFalse(accepted.canStartAction)
            assertFalse(firstShown.canStartAction)
            assertFalse(bothShown.canStartAction)
            assertTrue(lastShown.canStartAction)
            assertEquals("The library changed while this was running. Try again.", lastShown.notice)
            assertEquals(listOf(other.id), restored.editions.map { it.id })
            assertFalse(restored.savingEditionChange)
            assertEquals(asked + "archive", picker.asked)
            assertEquals("Added 1 chapter.", added.notice)
            assertFalse(closed.savingEditionChange)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun recentReadingOutsideHiddenCategoriesIsNotCrowdedOutByHiddenChapters() = library {
        repeat(50) { archive("Later/$it.cbz", "i$it") }
        picker.choose(archive("First.cbz", "first"), files.resolve("Later"))
        val controller = open()
        val earlier = controller.run { addFile() }.chapters.single()
        val later = controller.run { addFolder() }.edition("Later")
        controller.createCategory("Hidden")
        controller.createCategory("Also hidden")
        val categories = controller.awaitState { it.categories.size == 2 }.categories
        for (category in categories) {
            controller.hideCategory(category.id)
            controller.setCategoryMember(later.id, category.id, member = true)
        }
        controller.awaitState { state -> state.edition("Later").categories.size == 2 }
        controller.close()
        rawExecute(databasePath, "INSERT INTO reading_history (chapter_id, read_at) SELECT id, rowid FROM chapter")

        val reopened = open()
        val state = reopened.idle()
        reopened.close()

        assertEquals(50, state.historyFor(includeHidden = true).size)
        assertEquals(50, state.historyFor(includeHidden = true).map { it.chapterId }.toSet().size)
        assertEquals(listOf(earlier.id), state.historyFor(includeHidden = false).map { it.chapterId })
    }

    @Test
    fun visibleHistoryStartsBeyondFiftyOneHiddenNonmembers() = library {
        seedOutside(databasePath)
        val controller = open()
        try {
            val state = controller.idle()
            assertTrue(state.categoriesCurrent)
            assertTrue(state.editions.isEmpty() && state.removed.isEmpty())
            assertEquals((51 downTo 2).map { "Visible $it" }, state.historyFor(false).map { it.seriesTitle })
            assertEquals((51 downTo 2).map { "Private $it" }, state.historyFor(true).map { it.seriesTitle })
            assertEquals(100, state.history.map { it.chapterId }.distinct().size)
            assertTrue(controller.openDatabase().read { it.readingHistory(50).isEmpty() })
        } finally {
            controller.close()
        }
    }

    @Test
    fun anOlderLocalTimeWinsEvenWhenItFallsOutsideTheWindow() = library {
        seedOutside(databasePath)
        rawExecute(
            databasePath,
            "INSERT INTO reading_history (chapter_id, read_at) SELECT chapter_id, -1 FROM imported_chapter WHERE chapter_key = 'v-51'",
        )
        val controller = open()
        try {
            val state = controller.idle()
            assertTrue(state.categoriesCurrent)
            assertEquals((50 downTo 1).map { "Visible $it" }, state.historyFor(false).map { it.seriesTitle })
            assertEquals(-1L, controller.openDatabase().read { it.readingHistory(50).single().readAt.toEpochMilliseconds() })
        } finally {
            controller.close()
        }
    }

    @Test
    fun listingFollowsCurrentPositionsEvenWhenTheChapterRowsHaveTheirOldOrder() = library {
        withLibrary(databasePath) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
        }
        rawExecute(
            databasePath,
            "UPDATE imported_chapter SET position = 5 WHERE chapter_key = '/2a'",
            "UPDATE imported_chapter SET position = 1 WHERE chapter_key = '/2b'",
            "UPDATE imported_chapter SET position = 2 WHERE chapter_key = '/2a'",
        )
        val controller = open()
        try {
            val state = controller.idle()
            assertTrue(state.categoriesCurrent)
            val edition = state.editions.single { it.seriesTitle == "Untitled" }
            val expected = controller.openDatabase().read { it.imports.chapters(edition.id) }
            assertEquals(listOf("/1", "/2b", "/2a", "/3", "/4"), expected.map { it.facts.key })
            assertEquals(expected.map { it.chapterId }, edition.chapters.map { it.id })
            assertEquals(listOf(false, false, true, false, false), edition.chapters.map { it.bookmarked })
            assertTrue(edition.chapters.none { state.canOpen(edition, it) || it.read || it.started || it.revision != null })
        } finally {
            controller.close()
        }
    }

    @Test
    fun clearingAnImportedClaimRelistsAndRejectsAnOldMenuAfterReopen() = library {
        withLibrary(databasePath) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
        }
        val first = open()
        val claimed = try {
            val chapter = first.idle().edition("Untitled").chapters[1]
            assertTrue(chapter.claim?.isRead == true && chapter.bookmarked)
            first.clearImportedReading(chapter)
            first.awaitState { it.edition("Untitled").chapters[1].generation == 1L }
            chapter
        } finally {
            first.close()
        }
        val second = open()
        try {
            val after = second.idle().edition("Untitled").chapters[1]
            assertTrue(after.claim == null && after.bookmarked && !after.started && !after.read)
            second.clearImportedReading(claimed)
            second.awaitState { it.notice?.contains("changed") == true }
            assertEquals(after, second.state.value.edition("Untitled").chapters[1])
        } finally {
            second.close()
        }
    }

    @Test
    fun changedDisclosureCountsRefuseTheOldConfirmation() = library {
        seedOutside(databasePath)
        val controller = open()
        try {
            val state = controller.idle()
            val id = state.categories.single { it.hidden }.id
            val impact = assertNotNull(controller.categoryImpact(id))
            assertEquals(51, impact.outside)
            controller.hideCategory(state.categories.single { !it.hidden }.id)
            controller.awaitState { it.categoriesCurrent && it.categories.all { category -> category.hidden } }
            controller.confirmCategoryChange(impact, delete = true)
            val after = controller.awaitState { it.notice?.contains("changed") == true }
            assertEquals(2, after.categories.size)
            assertEquals(0, controller.categoryImpact(id)?.outside)
        } finally {
            controller.close()
        }
    }

    @Test
    fun failedReloadDropsImportedNamesAndRetryReadsCurrentVisibility() = library {
        withLibrary(databasePath) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(), ImportFixture.at) }
        }
        val controller = open()
        try {
            // A chapter of the imported title that Renkan linked a file to and then read itself, so
            // its history is one of the library's own rows rather than the other app's.
            val seeded = controller.idle()
            val linked = seeded.editions.single { edition -> edition.chapters.isNotEmpty() }
                .chapters.single { it.title == "Name of /1" }
            picker.choose(archive("Linked/Ch. 1.cbz", "1"))
            controller.linkFile(linked, hiddenCategory = null, seeded.listingVersion, Agreement())
            controller.state.first { it.notice == "Linked 1 chapter." }
            val linkedListing = controller.state.first { it.notice == "Linked 1 chapter." && it.activity == null }.listingVersion
            controller.rawExecuteBetweenTransactions(databasePath, "INSERT INTO reading_history (chapter_id, read_at) VALUES ('${linked.id.value}', 1700000000000)")
            controller.retryListing()

            // The listing that read the row, not the one the link left.
            val before = controller.awaitState {
                it.listingVersion > linkedListing && it.categoriesCurrent && it.history.any { entry -> entry.chapterId == linked.id }
            }
            assertEquals(2, before.history.size)
            // Nothing about the row tells that its chapter came from a backup, now that it has pages.
            val linkedEntry = before.history.single { it.chapterId == linked.id }
            assertTrue(!linkedEntry.fromBackup && !linkedEntry.disconnected)

            controller.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE reading_history RENAME TO history_away")
            controller.hideCategory(before.categories.single { it.name == "Reading" }.id)
            val after = controller.awaitState { it.listingVersion >= before.listingVersion + 2 }
            assertTrue(!after.categoriesCurrent && after.history.isEmpty() && after.editions.isEmpty())
            controller.rawExecuteBetweenTransactions(databasePath, "ALTER TABLE history_away RENAME TO reading_history")
            controller.retryListing()
            val refreshed = controller.awaitState { it.categoriesCurrent }
            assertTrue(refreshed.historyFor(false).isEmpty())
            assertEquals(2, refreshed.historyFor(true).size)
            assertTrue(refreshed.historyFor(true).any { it.chapterId == linked.id })
            assertEquals(1, refreshed.outside.hidden)
        } finally {
            controller.close()
        }
    }

    @Test
    fun markingAChapterTheLibraryDoesNotHaveWritesNothingAndShowsARefusal() = library {
        picker.choose(archive("Standard/Ch. 1.cbz", "1"))
        val controller = open()
        val listed = controller.run { addFile() }
        val chapter = listed.editions.single().chapters.single()
        val missing = chapter.copy(id = ChapterId("missing"))

        val before = controller.idle()
        controller.markRead(missing)
        val after = controller.awaitState { it.listingVersion > before.listingVersion }
        controller.close()

        assertEquals("“${chapter.title}” changed since the library showed it, so it wasn't marked. Try again.", after.notice)
        assertEquals(emptyList(), completionGenerations(missing.id))
        assertEquals(emptyList(), completionGenerations(chapter.id))
    }

    @Test
    fun markingAChapterOfATitleThatWasRemovedWritesNothing() = library {
        picker.choose(archive("Standard/Ch. 1.cbz", "1"))
        val controller = open()
        val listed = controller.run { addFile() }
        val edition = listed.editions.single()
        val chapter = edition.chapters.single()

        controller.removeEdition(edition.id)
        val removed = controller.awaitState { it.removed.isNotEmpty() }
        controller.markUnread(chapter)
        val after = controller.awaitState { it.listingVersion > removed.listingVersion }
        controller.close()

        assertEquals("“${chapter.title}” changed since the library showed it, so it wasn't marked. Try again.", after.notice)
        assertEquals(emptyList(), completionGenerations(chapter.id))
        assertEquals(0, withLibrary(databasePath) { db -> db.read { it.readingProgress(chapter.id) }.generation })
    }

    @Test
    fun anOrdinaryTitleInAHiddenCategoryStillTakesAMark() = library {
        picker.choose(archive("Standard/Ch. 1.cbz", "1"))
        val controller = open()
        val listed = controller.run { addFile() }
        val edition = listed.editions.single()
        val chapter = edition.chapters.single()

        // The title the library lists is put in a category, and that category is hidden.
        controller.createCategory("Private")
        val category = controller.awaitState { it.categories.isNotEmpty() }.categories.single()
        controller.setCategoryMember(edition.id, category.id, member = true)
        controller.awaitState { it.editions.single().categories == setOf(category.id) }
        val before = controller.idle().listingVersion
        controller.hideCategory(category.id)
        val hidden = controller.awaitState {
            it.categoriesCurrent && it.listingVersion > before && it.categories.single().hidden
        }

        // A title the library lists takes its mark whether or not its category is shown.
        controller.markRead(chapter)
        val after = controller.awaitState { it.listingVersion > hidden.listingVersion }
        controller.close()

        assertTrue(after.editions.single().chapters.single().read)
        assertEquals(listOf(0L), completionGenerations(chapter.id))
        assertEquals(hidden.notice, after.notice)
    }

    /** One imported title outside the library and visible, and one hidden in the category named "Private". */
    private suspend fun Library.seedAddable() {
        val visible = ImportFixture.title("/visible", "0", added = false).let {
            it.copy(shownTitle = "Visible", facts = it.facts.copy(isInLibrary = false))
        }
        val hidden = ImportFixture.title("/private", "0", added = false, mustStayHidden = true, categories = setOf(1)).copy(shownTitle = "Private title")
        val counts = mapOf(
            ImportRecord.Nonmember to 2, ImportRecord.Category to 2, ImportRecord.Assignment to 1,
        ).mapValues { mapOf(ImportOutcome.Stored to it.value) }
        withLibrary(databasePath) { db ->
            db.write {
                it.imports.restoreFresh(
                    ImportFixture.attempt(),
                    ImportFixture.restore(listOf(visible, hidden), counts, listOf(ImportFixture.open, ImportFixture.hidden)),
                    ImportFixture.at,
                )
            }
        }
    }

    @Test
    fun addingAnOutsideTitleMovesItIntoTheLibraryAndKeepsWhatTheFileSaid() = library {
        seedAddable()
        val controller = open()
        val listed = controller.idle()
        val outside = controller.outsideTitles(null, 0).rows.single()
        assertEquals(OutsideCounts(1, 1), listed.outside)

        controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, Agreement())
        val added = controller.awaitState { it.outside.visible == 0 }
        val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
        controller.close()

        assertEquals("Added “Imported title” to your library.", added.notice)
        assertEquals(listOf("Visible"), added.editions.map { it.seriesTitle })
        assertEquals(OutsideCounts(0, 1), added.outside)
        assertEquals(true, stored?.added)
        // The membership the file stated stays as it was.
        assertEquals(false, stored?.facts?.isInLibrary)
    }

    @Test
    fun addingAnOutsideTitleIsRefusedWhileAnActionRuns() = library {
        seedAddable()
        picker.choose(archive("Later/Ch. 9.cbz", "9"))
        val gated = GatedDocuments()
        val controller = open(gated)
        val listed = controller.idle()
        val outside = controller.outsideTitles(null, 0).rows.single()

        controller.addFile()
        gated.entered.await()
        controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, Agreement())
        val refused = controller.awaitState { it.notice != null }
        gated.gate.complete(Unit)
        val after = controller.idle()
        val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
        controller.close()

        assertEquals(Adding, refused.activity)
        assertEquals("“Imported title” wasn't added because another action was running. Try again.", refused.notice)
        assertEquals(OutsideCounts(1, 1), after.outside)
        assertEquals(false, stored?.added)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun addingAnOutsideTitleRefusesAListingThatChangedBeforeItRan() = library {
        seedAddable()
        val controller = open()
        val listed = controller.idle()
        val outside = controller.outsideTitles(null, 0).rows.single()

        controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion - 1, Agreement())
        val refused = controller.awaitState { it.notice != null }
        val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
        controller.close()

        assertEquals("The library changed, so the title wasn't added. Try again.", refused.notice)
        assertEquals(OutsideCounts(1, 1), refused.outside)
        assertEquals(false, stored?.added)
    }

    /** A merge holds the listing, so the title it was agreed for is no longer the one shown. */
    @Test
    fun addingAnOutsideTitleWaitsForAMergeThatIsBeingWritten() = library {
        seedAddable()
        val controller = open()
        val listed = controller.idle()
        val outside = controller.outsideTitles(null, 0).rows.single()
        val gate = controller.RestoreListing()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val claim = scope.async {
            gate.claim(listed.listingVersion, probe = {}, promote = { true }) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            entered.await()
            controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, Agreement())
            // Accepted behind the merge: it waits and writes nothing meanwhile.
            val waiting = controller.awaitState { it.savingEditionChange }
            assertFalse(waiting.canStartAction)
            assertNull(waiting.notice)
            assertEquals(false, controller.openDatabase().read { it.imports.title(outside.editionId)?.added })
        } finally {
            release.complete(Unit)
        }
        claim.await()
        gate.release()
        val after = controller.awaitState { !it.savingEditionChange && it.categoriesCurrent }
        val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
        controller.close()

        assertEquals("The library changed, so the title wasn't added. Try again.", after.notice)
        assertEquals(OutsideCounts(1, 1), after.outside)
        assertEquals(false, stored?.added)
    }

    /**
     * Another listing is being published when the add runs, so the one it agreed to is no longer
     * shown. The add waits for that publication and then refuses, writing nothing.
     */
    @Test
    fun addingAnOutsideTitleWaitsForAListingThatIsBeingPublishedAndThenRefuses() = library {
        seedAddable()
        val driver = RestoreDriver()
        val tasks = CountingDispatcher()
        val published = CoroutineScope(SupervisorJob() + tasks)
        val controller = open(scope = published, database = { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) })
        val publishing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val listed = controller.idle()
            val outside = controller.outsideTitles(null, 0).rows.single()
            // The publication holds the listing while it reads it, so the agreement ends only once it shows.
            driver.beforeListing = {
                driver.beforeListing = {}
                publishing.complete(Unit)
                check(release.await(10, SECONDS))
            }
            controller.retryListing()
            publishing.await()
            // Held here, so the add runs while that publication is in progress.
            tasks.hold()
            controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, Agreement())
            until { !tasks.isIdle }
            tasks.release()
            // The add waits for the listing, and the publication ends only once it is released.
            until { tasks.isIdle }
            release.countDown()
            val after = controller.idle()
            val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
            assertEquals("The library changed, so the title wasn't added. Try again.", after.notice)
            assertEquals(OutsideCounts(1, 1), after.outside)
            assertEquals(false, stored?.added)
        } finally {
            release.countDown()
            controller.close()
            published.cancel()
        }
    }

    /**
     * The window that showed the title closes, or reveals another category, while the add waits to
     * run. The agreement ended there, so the add writes nothing and says the library changed.
     */
    @Test
    fun addingAnOutsideTitleRefusesAnAgreementThatEndedWhileItWaited() = library {
        seedAddable()
        val tasks = CountingDispatcher()
        val published = CoroutineScope(SupervisorJob() + tasks)
        val controller = open(scope = published)
        try {
            val listed = controller.idle()
            val outside = controller.outsideTitles(null, 0).rows.single()
            val agreement = Agreement()
            // Accepted here, then held, so the agreement ends before the add runs.
            tasks.hold()
            controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, agreement)
            until { !tasks.isIdle }
            agreement.end()
            tasks.release()
            val after = controller.idle()
            val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
            assertEquals("The library changed, so the title wasn't added. Try again.", after.notice)
            assertEquals(OutsideCounts(1, 1), after.outside)
            assertEquals(false, stored?.added)
        } finally {
            controller.close()
            published.cancel()
        }
    }

    /**
     * Another transaction holds the library's connection when the add reaches its write, so the write
     * waits there. The window that showed the title closes meanwhile, which ends the agreement, so
     * nothing is added and the add says the library changed.
     */
    @Test
    fun addingAnOutsideTitleRefusesAnAgreementThatEndedWhileItsWriteWaitedForTheDatabase() = library {
        seedAddable()
        val driver = RestoreDriver()
        val tasks = CountingDispatcher()
        val published = CoroutineScope(SupervisorJob() + tasks)
        val controller = open(scope = published, database = { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) })
        val holding = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val began = AtomicInteger()
        try {
            val listed = controller.idle()
            // The library's start has released what it held, so only the add waits for the database.
            until { tasks.isIdle }
            val outside = controller.outsideTitles(null, 0).rows.single()
            // The next transaction holds the connection, and says so from the database's own thread.
            driver.beforeBegin = {
                if (began.getAndIncrement() == 0) {
                    holding.complete(Unit)
                    check(released.await(10, SECONDS))
                }
            }
            val holder = scope.async { controller.openDatabase().read { it.imports.title(outside.editionId) } }
            holding.await()
            val agreement = Agreement()
            tasks.hold()
            controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, agreement)
            until { !tasks.isIdle }
            tasks.release()
            // The add ran as far as its write and waits there, since only this test's transaction began.
            until { tasks.isIdle }
            assertEquals(1, began.get())
            assertTrue(controller.state.value.savingEditionChange)
            assertNull(controller.state.value.notice)
            agreement.end()
            released.countDown()
            holder.await()
            val after = controller.idle()
            val stored = controller.openDatabase().read { it.imports.title(outside.editionId) }
            assertEquals("The library changed, so the title wasn't added. Try again.", after.notice)
            assertEquals(OutsideCounts(1, 1), after.outside)
            assertEquals(false, stored?.added)
        } finally {
            released.countDown()
            controller.close()
            published.cancel()
        }
    }

    /**
     * Closing begins while the add waits to run. Closing drains every change it accepted, so the add
     * has to refuse rather than commit while the library shuts down.
     */
    @Test
    fun addingAnOutsideTitleWritesNothingWhenClosingBeginsWhileItWaits() = library {
        seedAddable()
        val tasks = CountingDispatcher()
        val published = CoroutineScope(SupervisorJob() + tasks)
        val controller = open(scope = published)
        val listed = controller.idle()
        val outside = controller.outsideTitles(null, 0).rows.single()
        tasks.hold()
        controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, Agreement())
        until { !tasks.isIdle }
        val closing = controller.closeInBackground()
        tasks.release()
        try {
            withTimeout(10_000) { closing.join() }
            // Read once the library closed, when a drained add would have committed.
            val stored = withLibrary(databasePath) { db -> db.read { reader -> reader.imports.title(outside.editionId) } }
            assertEquals(false, stored?.added)
        } finally {
            published.cancel()
        }
    }

    /**
     * Another transaction holds the library's connection when the add reaches its write, so the write
     * waits there. Closing begins meanwhile, which refuses the add, so nothing is added.
     */
    @Test
    fun addingAnOutsideTitleWritesNothingWhenClosingBeganWhileItsWriteWaitedForTheDatabase() = library {
        seedAddable()
        val driver = RestoreDriver()
        val tasks = CountingDispatcher()
        val published = CoroutineScope(SupervisorJob() + tasks)
        val controller = open(scope = published, database = { path -> LibraryDatabase.open(path, driver, PackageFormat.Apk) })
        val holding = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val began = AtomicInteger()
        try {
            val listed = controller.idle()
            // The library's start has released what it held, so only the add waits for the database.
            until { tasks.isIdle }
            val outside = controller.outsideTitles(null, 0).rows.single()
            // The next transaction holds the connection, and says so from the database's own thread.
            driver.beforeBegin = {
                if (began.getAndIncrement() == 0) {
                    holding.complete(Unit)
                    check(released.await(10, SECONDS))
                }
            }
            val holder = scope.async { controller.openDatabase().read { it.imports.title(outside.editionId) } }
            holding.await()
            tasks.hold()
            controller.addToLibrary(outside.editionId, hiddenCategory = null, listed.listingVersion, Agreement())
            until { !tasks.isIdle }
            tasks.release()
            // The add ran as far as its write and waits there, since only this test's transaction began.
            until { tasks.isIdle }
            assertEquals(1, began.get())
            assertTrue(controller.state.value.savingEditionChange)
            val closing = controller.closeInBackground()
            released.countDown()
            holder.await()
            withTimeout(10_000) { closing.join() }
            // Read once the library closed, when a drained add would have committed.
            val stored = withLibrary(databasePath) { db -> db.read { reader -> reader.imports.title(outside.editionId) } }
            assertEquals(false, stored?.added)
        } finally {
            released.countDown()
            published.cancel()
        }
    }

    private suspend fun Library.contentsWhileOpen(controller: LibraryController): List<String> {
        controller.idle()
        return withLibrary(databasePath) { it.contents() }
    }

    private fun Path.toRealPathOf(): String = parent.toRealPath().resolve(fileName).toString()
}
