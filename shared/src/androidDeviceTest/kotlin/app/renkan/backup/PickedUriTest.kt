package app.renkan.backup

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.access.ArchiveStaging
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Reads through the device's own content resolver and pipes, which no host JVM has. */
class PickedUriTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.noBackupFilesDir, "picked-test")
    private val staging = ArchiveStaging(directory.toPath(), maxBytes = 10_000)

    private fun picked(name: String) = PickedUri(context.contentResolver, Uri.parse("content://${context.packageName}.picked/$name"))

    private suspend fun copy(name: String): Pair<ByteArray, Long?> =
        picked(name).read { stream, size -> staging.withStagedCopy({ stream }) { Files.readAllBytes(it) } to size }

    @AfterTest
    fun tearDown() {
        PickedFileProvider.rowRelease.countDown()
        PickedFileProvider.stalledWriter?.close()
        PickedFileProvider.stalledWriter = null
        directory.deleteRecursively()
    }

    @Test
    fun theSizeIsTheFilesOwnOrElseWhatTheProviderSays() = runBlocking<Unit> {
        val size = PickedFileProvider.CONTENT.size.toLong()
        for ((name, expected) in listOf(PickedFileProvider.FILE to size, PickedFileProvider.SIZED_PIPE to size, PickedFileProvider.PIPE to null, PickedFileProvider.EMPTY_SIZED_PIPE to 0L)) {
            val (bytes, given) = copy(name)
            assertContentEquals(PickedFileProvider.CONTENT, bytes, name)
            assertEquals(expected, given, name)
        }
    }

    @Test
    fun aProviderThatFailsPartWayOrRefusesGivesNoCopy() = runBlocking<Unit> {
        assertFailsWith<IOException> { copy(PickedFileProvider.FAILING_PIPE) }
        assertFailsWith<SecurityException> { copy(PickedFileProvider.REVOKED) }
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun cancellingEndsAnOpeningOrAReadThatIsStuck() = runBlocking<Unit> {
        for (name in listOf(PickedFileProvider.STALLED_OPEN, PickedFileProvider.STALLED_READ)) {
            PickedFileProvider.stalled = CompletableDeferred()
            val reading = launch(Dispatchers.Default) { copy(name) }
            withTimeout(10_000) {
                PickedFileProvider.stalled.await()
                reading.cancelAndJoin()
            }
            assertTrue(directory.listFiles().isNullOrEmpty(), name)
        }
    }

    @Test
    fun cancellingClosesTheFileWhileTheProviderStillHoldsItsSize() = runBlocking<Unit> {
        PickedFileProvider.stalled = CompletableDeferred()
        PickedFileProvider.rowRelease = CountDownLatch(1)
        val reading = launch(Dispatchers.Default) { copy(PickedFileProvider.STALLED_ROW) }
        withTimeout(10_000) {
            PickedFileProvider.stalled.await()
            reading.cancelAndJoin()
        }
        assertEquals(1, PickedFileProvider.rowRelease.count)
        assertFailsWith<IOException> { FileOutputStream(PickedFileProvider.stalledWriter!!.fileDescriptor).write(1) }
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun aSizeThatArrivesWhileCancellingDoesNotCloseTheFileAtTheSameTime() = runBlocking<Unit> {
        PickedFileProvider.stalled = CompletableDeferred()
        PickedFileProvider.rowRelease = CountDownLatch(1)
        val reading = launch(Dispatchers.Default) { copy(PickedFileProvider.SLOW_CLOSE_ROW) }
        withTimeout(10_000) {
            PickedFileProvider.stalled.await()
            val file = PickedFileProvider.slowToClose!!
            val cancelling = launch(Dispatchers.IO) { reading.cancel() }
            file.closing.await()
            PickedFileProvider.rowRelease.countDown()
            joinAll(cancelling, reading)
            assertEquals(1, file.closedTwiceAtOnce.count)
        }
    }

    @Test
    fun contentThatArrivesWhileCancellingDoesNotCloseTheFileAtTheSameTime() = runBlocking<Unit> {
        val copying = CompletableDeferred<Unit>()
        val reading = launch(Dispatchers.Default) {
            picked(PickedFileProvider.SLOW_CLOSE_READ).read { stream, _ ->
                val watched = object : FilterInputStream(stream) {
                    override fun read(into: ByteArray, offset: Int, count: Int): Int {
                        copying.complete(Unit)
                        return super.read(into, offset, count)
                    }
                }
                staging.withStagedCopy({ watched }) { }
            }
        }
        withTimeout(10_000) {
            copying.await()
            val file = PickedFileProvider.slowToClose!!
            reading.cancel()
            file.closing.await()
            FileOutputStream(PickedFileProvider.stalledWriter!!.fileDescriptor).write(1)
            reading.join()
            assertEquals(1, file.closedTwiceAtOnce.count)
        }
    }

    @Test
    fun readingKeepsNoLastingAccess() = runBlocking<Unit> {
        val before = context.contentResolver.persistedUriPermissions.map { it.uri }
        copy(PickedFileProvider.FILE)
        assertEquals(before, context.contentResolver.persistedUriPermissions.map { it.uri })
    }
}
