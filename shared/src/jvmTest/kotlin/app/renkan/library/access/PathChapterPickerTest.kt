package app.renkan.library.access

import app.renkan.catalog.PackageFormat
import app.renkan.library.LibraryController
import app.renkan.library.index.LocalChapterIndexer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What a file dialog chose is read as a dropped path is read, so a share that stopped answering can't hold the pick. */
class PathChapterPickerTest {
    private val root: Path = Files.createTempDirectory("renkan-picked").toRealPath()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val released = CountDownLatch(1)
    private val started = CompletableDeferred<Unit>()

    /** Blocks until [released], as reading a path on a share that stopped answering does. */
    private fun stall(): LocalDocument {
        started.complete(Unit)
        check(released.await(5, TimeUnit.SECONDS))
        throw NoSuchFileException("released")
    }

    /** Hands each lookup over only once it has started, so its timeout can't end it while it still waits for a thread. */
    private val startedBeforeHandedOver = java.util.concurrent.Executor { task ->
        PATH_LOOKUPS.asExecutor().execute(task)
        runBlocking { withTimeout(5_000) { started.await() } }
    }

    private val chosen = root.resolve("Share/Chapter.cbz")

    private fun stalledPicker() = PathChapterPicker({ chosen }, { chosen }, { stall() }, 200.milliseconds, startedBeforeHandedOver)

    @AfterTest
    fun cleanUp() {
        released.countDown()
        scope.cancel()
        root.toFile().deleteRecursively()
    }

    @Test
    fun aChosenFileOnAShareThatStopsAnsweringEndsTheAddWithANotice() {
        assertAddNotice(stalledPicker(), "Renkan is still waiting for a drive or network share. Try again shortly.")
    }

    @Test
    fun aChoiceThatNeverGetsALookupThreadShowsTheSameNotice() {
        val picker = PathChapterPicker({ chosen }, { chosen }, { error("Unexpected lookup") }, 200.milliseconds) { }
        assertAddNotice(picker, "Renkan is still waiting for a drive or network share. Try again shortly.")
    }

    @Test
    fun aFileSystemErrorDoesNotExposeThePathOrReason() {
        val picker = PathChapterPicker({ chosen }, { chosen }, {
            throw java.nio.file.FileSystemException(it.toString(), null, "private reason")
        }, 200.milliseconds) { it.run() }
        assertAddNotice(picker, "Renkan couldn't read the files.")
    }

    @Test
    fun aPlainReadFailureKeepsTheGeneralNotice() {
        val picker = PathChapterPicker({ throw IOException("Can't read $chosen") }, { null })
        assertAddNotice(picker, "Renkan couldn't read the files.")
    }

    private fun assertAddNotice(picker: ChapterPicker, expected: String) = runBlocking {
        val library = LibraryController(
            root.resolve("library.db").toString(), PackageFormat.Jar, PathDocuments(), picker, NoGrants, scope, LocalChapterIndexer(), afterCommit = {},
        )
        try {
            withTimeout(5_000) {
                library.state.first { it.loaded && it.activity == null }
                library.addFile()
                val end = library.state.first { it.activity == null && it.notice != null }
                assertEquals(expected, end.notice)
                assertTrue(end.editions.isEmpty())
            }
        } finally {
            released.countDown()
            withTimeout(5_000) { library.close() }
        }
    }

    @Test
    fun aChosenFolderThatDoesNotAnswerInTimeIsRefusedAsUnreachable() = runBlocking {
        // Picked apart from the wait, so a pick that blocks on the share fails the test in time instead of holding it.
        val pick = scope.async { runCatching { stalledPicker().pickFolder() } }
        val outcome = withTimeoutOrNull(5_000) { pick.await() } ?: fail("The pick still waited for the share after 5 seconds.")
        val failure = assertIs<IOException>(outcome.exceptionOrNull(), "The pick ended with $outcome.")
        assertEquals("“Chapter.cbz” can't be reached. Check that its drive or network share is connected.", failure.message)
    }

    @Test
    fun aClosedDialogReadsNothing() = runBlocking {
        val picker = PathChapterPicker({ null }, { null }, { error("A closed dialog read a path") }, 200.milliseconds, PATH_LOOKUPS.asExecutor())
        assertNull(picker.pickArchive())
        assertNull(picker.pickFolder())
    }
}
