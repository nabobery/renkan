package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.LibraryState
import app.renkan.library.storage.libraryTest
import java.awt.EventQueue
import java.awt.Toolkit
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class PickedPathTest {
    private val directory: Path = Files.createTempDirectory("picked")
    private val file = directory.resolve("library.tachibk")

    @AfterTest
    fun tearDown() {
        file.deleteIfExists()
        directory.deleteIfExists()
    }

    @Test
    fun theFileIsReadWithItsSizeAndClosed() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        lateinit var kept: InputStream
        PickedPath(file).read { stream, size ->
            kept = stream
            assertEquals(3, size)
            assertContentEquals(byteArrayOf(1, 2, 3), stream.readBytes())
        }
        assertFailsWith<IOException> { kept.read() }
        assertFailsWith<IllegalStateException> { PickedPath(file).read { stream, _ -> kept = stream; error("stop") } }
        assertFailsWith<IOException> { kept.read() }
    }

    /** Some dialogs go on listing an earlier selection after another name was typed. */
    @Test
    fun theNameTheDialogCommittedIsTheFile() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val inFolder = "$directory${File.separator}"
        assertEquals(3, PickedPath.of(inFolder, "library.tachibk")!!.read { _, size -> size })
        assertEquals(3, PickedPath.of(directory.toString(), "library.tachibk")!!.read { _, size -> size })
        assertEquals(3, PickedPath.of("${File.separator}elsewhere", file.toString())!!.read { _, size -> size })
        assertEquals(3, PickedPath.of(null, file.toString())!!.read { _, size -> size })
        assertFailsWith<IOException> { PickedPath.of(inFolder, "typed.data")!!.read { _, _ -> error("opened") } }
    }

    /** Counts how often it is closed. */
    private class Counted(private val file: SeekableByteChannel) : SeekableByteChannel by file {
        val closed = AtomicInteger()
        override fun close() { closed.incrementAndGet(); file.close() }
    }

    /** Opens files that stall until [answer], as on a disk that stopped answering. */
    private inner class Stalled {
        val answer = CountDownLatch(1)
        val entered = Semaphore(0)
        val opened = CopyOnWriteArrayList<Counted>()
        val open = { path: Path ->
            entered.release()
            answer.await()
            Counted(Files.newByteChannel(path)).also(opened::add)
        }

        suspend fun enter() = withContext(Dispatchers.IO) { assertTrue(entered.tryAcquire(10, TimeUnit.SECONDS)) }
    }

    private suspend fun untilClosed(stalled: Stalled, count: Int) = withTimeout(10_000) {
        while (stalled.opened.size < count || stalled.opened.any { it.closed.get() == 0 }) delay(5)
    }

    @Test
    fun theSizeIsThatOfTheFileThatIsRead() = runBlocking<Unit> {
        val original = directory.resolve("original")
        val bytes = byteArrayOf(1, 2, 3)
        file.writeBytes(ByteArray(9))
        try {
            original.writeBytes(bytes)
            val replaced = PickedPath(file, PendingOpens(4)) { path ->
                assertEquals(file, path)
                Files.newByteChannel(original)
            }
            replaced.read { stream, size ->
                assertEquals(bytes.size.toLong(), size)
                assertContentEquals(bytes, stream.readBytes())
            }
        } finally {
            original.deleteIfExists()
        }
    }

    @Test
    fun cancellingLeavesAStalledOpeningWhichIsClosedOnceItAnswers() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val stalled = Stalled()
        try {
            val reading = launch(Dispatchers.Default) { PickedPath(file, PendingOpens(4), stalled.open).read { _, _ -> error("read") } }
            stalled.enter()
            withTimeout(5_000) { reading.cancelAndJoin() }
        } finally {
            stalled.answer.countDown()
        }
        untilClosed(stalled, 1)
        assertEquals(1, stalled.opened.single().closed.get())
    }

    @Test
    fun aStalledFileHoldsUpOnlyItselfAndFewStalledFilesRefuseTheNext() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val sibling = directory.resolve("sibling").apply { writeBytes(byteArrayOf(4)) }
        val pending = PendingOpens(2)
        val stalled = Stalled()
        try {
            repeat(3) { attempt ->
                val reading = launch(Dispatchers.Default) { PickedPath(file, pending, stalled.open).read { _, _ -> error("read") } }
                if (attempt == 0) stalled.enter() else assertNull(withTimeoutOrNull(100) { reading.join() }, "the same file is still being opened")
                withTimeout(5_000) { reading.cancelAndJoin() }
            }
            assertEquals(0, stalled.entered.availablePermits(), "one opening for one file")
            withTimeout(5_000) { PickedPath(sibling, pending) { Files.newByteChannel(it) }.read { _, size -> assertEquals(1, size) } }

            val another = launch(Dispatchers.Default) { PickedPath(directory.resolve("another"), pending, stalled.open).read { _, _ -> error("read") } }
            stalled.enter()
            withTimeout(5_000) {
                another.cancelAndJoin()
                assertFailsWith<IOException> { PickedPath(sibling, pending) { error("opened") }.read { _, _ -> error("read") } }
            }
        } finally {
            stalled.answer.countDown()
        }
        untilClosed(stalled, 1)
        withTimeout(10_000) {
            while (true) {
                try {
                    return@withTimeout PickedPath(file, pending) { Files.newByteChannel(it) }.read { _, size -> assertEquals(3, size) }
                } catch (_: IOException) {
                    delay(5)
                }
            }
        }
        assertEquals(1, stalled.opened.single().closed.get())
        sibling.deleteIfExists()
    }

    @Test
    fun quittingAndChoosingAgainDoNotWaitForAStalledFile() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val stalled = Stalled()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val picks = ArrayDeque(listOf<PickedBackup?>(PickedPath(file, PendingOpens(4), stalled.open), null))
            val backups = BackupController({ picks.removeFirst() }, directory.resolve("copies"), MutableStateFlow(LibraryState(loaded = true)), 1L shl 30, scope)
            backups.choose()
            stalled.enter()
            backups.choose()
            withTimeout(5_000) { backups.state.first { it == BackupState.Idle() } }
            withTimeout(5_000) { backups.end() }
        } finally {
            stalled.answer.countDown()
            scope.cancel()
        }
        untilClosed(stalled, 1)
        directory.resolve("copies").toFile().deleteRecursively()
    }

    private class Dialog(override val folder: String?, private val typed: String?, private val onShow: () -> Unit = {}) : FileNameDialog {
        var disposed = 0
        override val name get() = typed.also { assertEquals(0, disposed, "read before it is gone") }
        override fun show() = onShow()
        override fun dispose() { assertTrue(EventQueue.isDispatchThread()); disposed++ }
    }

    @Test
    fun refusedRestoreDoesNotShowTheDialogOrReturnItsFile() = runBlocking<Unit> {
        var claims = 0
        var shown = false
        val dialog = Dialog(directory.toString(), "library.tachibk") { shown = true }
        val picker = desktopBackupPicker { dialog }
        val picked = picker.pick {
            assertTrue(EventQueue.isDispatchThread())
            claims++
            false
        }
        assertEquals(1, claims)
        assertFalse(shown)
        assertNull(picked)
        assertEquals(1, dialog.disposed)
    }

    @Test
    fun cancellationDuringDialogCreationDoesNotShowIt() = runBlocking<Unit> {
        var shown = false
        val dialog = Dialog(null, null) { shown = true }
        val picking = launch {
            desktopBackupPicker {
                cancel()
                dialog
            }.pick()
        }
        withTimeout(5_000) { picking.join() }
        EventQueue.invokeAndWait {
            assertFalse(shown)
            assertTrue(dialog.disposed > 0)
        }
    }

    @Test
    fun oneDesktopWindowRestoresThenMergesAndRefusesAnOversizedFile() = libraryTest { path ->
        val budget = 128L shl 20
        val shares = BackupShares.within(budget, merging = true)
        val probe = ShareProbe(checkNotNull(shares.mergeLimits))
        val fixture = RestoreFixture(path, available = budget, merge = MergePolicy.within(shares, probe))
        try {
            withTimeout(20_000) {
                fixture.ready()
                fixture.driver.seesMerges = true
                val picker = desktopBackupPicker { Dialog(directory.toString(), "library.tachibk") }
                val window = fixture.controller.openWindow(picker)
                suspend fun choose(fields: Fields) {
                    file.writeBytes(proto(fields))
                    window.choose()
                    val frame = window.frame.first { it.state !is BackupState.Working }
                    assertFalse(frame.state is BackupState.Idle, "No file chosen: ${frame.state}")
                    if (frame.state is BackupState.AppNeeded) window.readAs(AndroidBackupApp.Komikku)
                }
                val db = fixture.library.openDatabase()
                choose { series(7, "a") { text(3, "First") } }
                window.review().confirm()
                val restored = window.status.first { it is RestoreStatus.Imported }
                assertFalse(assertIs<RestoreStatus.Imported>(restored).isMerge)
                assertEquals(listOf("First"), db.read { it.series().map { series -> series.title } })

                choose { series(7, "b") { text(3, "Second") } }
                window.asked()
                assertTrue(window.comparedWith().canReview)
                window.reviewedMerge().confirm()
                assertTrue(assertIs<RestoreStatus.Imported>(window.mergeResult()).isMerge)
                assertEquals(setOf("First", "Second"), db.read { it.series().map { series -> series.title }.toSet() })
                assertEquals(1, db.read { it.imports.collections(10).size })
                assertEquals(2, db.read { it.imports.receipts().size })
                assertEquals(2, fixture.driver.writes)

                // Staging recreates this directory and leaves it behind even after deleting the copy.
                Files.delete(fixture.directory)
                RandomAccessFile(file.toFile(), "rw").use { it.setLength(shares.preview.backup.maxCompressedBytes + 1) }
                val checks = fixture.usage.size
                window.choose()
                val refused = window.frame.first { it.step == RestoreStep.Refused }
                assertEquals(BackupState.Idle(PreviewProblem.TooLarge), refused.state)
                assertTrue(Files.notExists(fixture.directory), "The oversized backup reached staging")
                assertEquals(checks, fixture.usage.size)
                assertEquals(2, fixture.driver.writes)
                assertEquals(2, db.read { it.imports.receipts().size })
            }
        } finally {
            fixture.end()
        }
    }

    @Test
    fun theDialogIsDisposedHoweverItEnds() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val chosen = Dialog(directory.toString(), "library.tachibk")
        assertEquals(3, desktopBackupPicker { chosen }.pick()!!.read { _, size -> size })
        val left = Dialog(directory.toString(), null)
        assertNull(desktopBackupPicker { left }.pick())
        val failing = Dialog(null, null) { error("no display") }
        assertFailsWith<IllegalStateException> { desktopBackupPicker { failing }.pick() }
        assertEquals(listOf(1, 1, 1), listOf(chosen, left, failing).map { it.disposed })
    }

    @Test
    fun cancellingClosesTheDialogWhileItIsOpen() = runBlocking<Unit> {
        val shown = CompletableDeferred<Unit>()
        val disposedWhileOpen = CompletableDeferred<Boolean>()
        val loop = Toolkit.getDefaultToolkit().systemEventQueue.createSecondaryLoop()
        val dialog = object : FileNameDialog {
            override val folder = null
            override val name = null
            private var disposed = false

            override fun show() {
                EventQueue.invokeLater { shown.complete(Unit) }
                loop.enter()
                disposedWhileOpen.complete(disposed)
            }

            override fun dispose() {
                disposed = true
                loop.exit()
            }
        }
        val picking = launch(Dispatchers.Default) { desktopBackupPicker { dialog }.pick() }
        try {
            withTimeout(10_000) {
                shown.await()
                picking.cancelAndJoin()
                assertTrue(disposedWhileOpen.await(), "cancellation must dispose the dialog before show returns")
            }
        } finally {
            EventQueue.invokeLater { loop.exit() }
        }
    }

    @Test
    fun noNameOrPlaceMeansNothingWasChosen() {
        for ((folder, name) in listOf(directory.toString() to null, directory.toString() to "", null to null, null to "library.tachibk")) {
            assertNull(PickedPath.of(folder, name), "$folder $name")
        }
    }

    @Test
    fun aFolderOrAMissingFileIsRefusedBeforeAnythingIsRead() = runBlocking<Unit> {
        for (path in listOf(directory, file)) {
            assertFailsWith<IOException> { PickedPath(path).read { _, _ -> error("opened") } }
        }
    }
}
