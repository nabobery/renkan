package app.renkan.library

import app.renkan.backup.privateField
import app.renkan.backup.until
import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryActivity.Adding
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.GrantStore
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.offline.ReaderAdmission
import app.renkan.library.offline.queueFixture
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Closing the library while its database is still opening, or while a chapter lookup is between its read and its reader. */
class LibraryShutdownTest {

    private object NoGrants : GrantStore {
        override fun held(): Set<String> = emptySet()
        override fun release(grant: String) = Unit
    }

    /** Picks nothing, and counts how often it was asked. */
    private class CountingPicker : ChapterPicker {
        val asked = AtomicInteger()
        override suspend fun pickArchive(): LocalDocument? = null.also { asked.incrementAndGet() }
        override suspend fun pickFolder(): LocalDocument? = null.also { asked.incrementAndGet() }
    }

    /** Readers of a source's chapters, which are never asked for pages here. */
    private class UnusedRemoteChapters : RemoteChapters {
        val opened = AtomicInteger()
        override suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId?, requires: Set<ChapterRequirement>): ChapterPages {
            opened.incrementAndGet()
            throw IOException("Not expected to be asked.")
        }
    }

    private class Library(val root: Path) {
        val databasePath: String = root.resolve("library.db").toString()
        val picker = CountingPicker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun open(open: suspend (String) -> LibraryDatabase) =
            LibraryController(databasePath, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {}, open = open)

        fun withReaders(
            remoteChapters: RemoteChapters? = null,
            beforeReading: () -> suspend () -> Unit = { {} },
            open: suspend (String) -> LibraryDatabase = { LibraryDatabase.open(it, PackageFormat.Apk) },
        ): LibraryController {
            val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
            return LibraryController(
                databasePath, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), {},
                PageReading(resources, DesktopPageImaging()), remoteChapters,
                beforeReading = beforeReading, multipleReaders = true, open = open,
            )
        }
    }

    private fun library(test: suspend Library.() -> Unit) {
        val root = Files.createTempDirectory("renkan-shutdown").toRealPath()
        val library = Library(root)
        try {
            runBlocking { withTimeout(60_000) { library.test() } }
        } finally {
            library.scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    private val LibraryController.sessions get() = privateField("sessions") as ReaderAdmission

    @Test
    fun closingStopsAnActionAdmittedWhileTheDatabaseNeverOpens() = library {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller = open { path ->
            entered.complete(Unit)
            release.await()
            LibraryDatabase.open(path, PackageFormat.Apk)
        }
        try {
            entered.await()
            controller.addFile()
            assertEquals(Adding, controller.state.value.activity)

            val closing = controller.closeInBackground()
            assertNotNull(withTimeoutOrNull(5_000) { closing.join() }, "Closing waited for a database that was still opening")

            assertFalse(closing.isCancelled)
            assertNull(controller.state.value.activity)
            assertEquals(0, picker.asked.get())
            val failure = runCatching { withTimeout(5_000) { controller.openDatabase() } }.exceptionOrNull()
            assertTrue(failure is CancellationException && failure !is TimeoutCancellationException, "Got $failure")
        } finally {
            release.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun anEditAcceptedWhileTheDatabaseOpensIsSavedAlongsideAnAdmittedAction() = library {
        // Created before, so that closing once the open goes on waits for no new schema.
        withLibrary(databasePath) {}
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller = open { path ->
            entered.complete(Unit)
            release.await()
            LibraryDatabase.open(path, PackageFormat.Apk)
        }
        try {
            entered.await()
            controller.addFile()
            assertEquals(Adding, controller.state.value.activity)
            val action = controller.privateField("running") as Job
            controller.createCategory("Later")

            val closing = controller.closeInBackground()
            withTimeout(5_000) { until { action.isCancelled } }
            assertNull(withTimeoutOrNull(300) { closing.join() }, "Closing ended before the accepted edit was saved")
            release.complete(Unit)
            withTimeout(5_000) { closing.join() }

            assertFalse(closing.isCancelled)
            assertEquals(0, picker.asked.get())
            val names = withLibrary(databasePath) { db -> db.read { reader -> reader.categories().map { it.name } } }
            assertEquals(listOf("Later"), names)
        } finally {
            release.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun closingEndsBothLookupsWhenTheDatabaseFailsToOpen() = library {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val controller = withReaders { _ ->
            opens.incrementAndGet()
            entered.complete(Unit)
            // The open is blocked in I/O that cancelling does not stop, and then fails.
            check(release.await(10, SECONDS))
            throw IOException("The disk is gone.")
        }
        try {
            entered.await()
            val chapter = ChapterId("outside")
            val direct = scope.async(start = CoroutineStart.UNDISPATCHED) { controller.openReader(chapter) }
            val imported = scope.async(start = CoroutineStart.UNDISPATCHED) { controller.openImportedReader(EditionId("outside"), "/1") }
            assertFalse(direct.isCompleted)
            assertFalse(imported.isCompleted)
            assertEquals(setOf(chapter), controller.sessions.open())

            val closing = controller.closeInBackground()
            withTimeout(5_000) {
                assertNull(direct.await())
                assertNull(imported.await())
            }
            assertTrue(controller.sessions.open().isEmpty())
            assertNull(withTimeoutOrNull(300) { closing.join() }, "Closing ended while the database was still opening")
            release.countDown()
            withTimeout(5_000) { closing.join() }

            assertFalse(closing.isCancelled)
            assertEquals(1, opens.get())
            assertTrue(controller.readers.value.isEmpty())
            assertTrue(controller.sessions.open().isEmpty())
        } finally {
            release.countDown()
            controller.close()
        }
    }

    @Test
    fun bothLookupsEndWhenTheDatabaseFailsToOpenWhileTheyWait() = library {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller = withReaders { _ ->
            entered.complete(Unit)
            release.await()
            throw IOException("The disk is gone.")
        }
        try {
            entered.await()
            val chapter = ChapterId("outside")
            val direct = scope.async(start = CoroutineStart.UNDISPATCHED) { controller.openReader(chapter) }
            val imported = scope.async(start = CoroutineStart.UNDISPATCHED) { controller.openImportedReader(EditionId("outside"), "/1") }
            assertFalse(direct.isCompleted)
            assertFalse(imported.isCompleted)
            assertEquals(setOf(chapter), controller.sessions.open())

            release.complete(Unit)
            withTimeout(5_000) {
                assertNull(direct.await())
                assertNull(imported.await())
            }
            assertTrue(controller.sessions.open().isEmpty())

            val closing = controller.closeInBackground()
            withTimeout(5_000) { closing.join() }
            assertFalse(closing.isCancelled)
            assertTrue(controller.readers.value.isEmpty())
        } finally {
            release.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun closingAfterALookupFoundTheChapterOpensNoReader() = library {
        val kept = withLibrary(databasePath) { db ->
            queueFixture(db, databasePath) { gateway.keepForReading(gateway.chapters(source(), title), "/b/1") }
        }
        val remote = UnusedRemoteChapters()
        val attaching = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val armed = AtomicInteger(1)
        val controller = withReaders(
            remoteChapters = remote,
            beforeReading = {
                if (armed.getAndDecrement() == 1) {
                    attaching.complete(Unit)
                    check(resume.await(10, SECONDS))
                }
                {}
            },
        )
        try {
            controller.openDatabase()
            val lookup = scope.async { controller.openReader(kept) }
            withTimeout(5_000) { attaching.await() }
            assertEquals(setOf(kept), controller.sessions.open())

            val closing = controller.closeInBackground()
            resume.countDown()
            withTimeout(5_000) {
                assertNull(lookup.await())
                closing.join()
            }

            assertFalse(closing.isCancelled)
            assertTrue(controller.readers.value.isEmpty())
            assertTrue(controller.sessions.open().isEmpty())
            assertEquals(0, remote.opened.get())
        } finally {
            resume.countDown()
            controller.close()
        }
    }
}
