package app.renkan.backup

import android.net.Uri
import android.os.ParcelFileDescriptor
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Reads through the device's own content resolver and pipes, which no host JVM has. */
class PickedUriTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.noBackupFilesDir, "picked-test")
    private val staging = ArchiveStaging(directory.toPath(), maxBytes = 10_000)

    private fun picked(name: String, pending: PendingOpens = PendingOpens.shared) =
        PickedUri(context.contentResolver, Uri.parse("content://${context.packageName}.picked/$name"), pending)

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

    /** A cancelled opening whose provider still holds the size stays behind, so it holds up its own document and a place. */
    @Test
    fun aStalledDocumentIsOpenedOnceAndFewStalledOnesRefuseTheNext() = runBlocking<Unit> {
        val pending = PendingOpens(limit = 2)
        PickedFileProvider.rowRelease = CountDownLatch(1)
        val writers = mutableListOf<ParcelFileDescriptor>()
        try {
            // The provider tells documents apart by the last part of the address only.
            for (name in listOf(PickedFileProvider.STALLED_ROW, "second/${PickedFileProvider.STALLED_ROW}")) {
                PickedFileProvider.stalled = CompletableDeferred()
                val reading = launch(Dispatchers.Default) { picked(name, pending).read { _, _ -> error("read") } }
                withTimeout(10_000) {
                    PickedFileProvider.stalled.await()
                    reading.cancelAndJoin()
                }
                writers += PickedFileProvider.stalledWriter!!
            }
            PickedFileProvider.stalled = CompletableDeferred()
            val again = launch(Dispatchers.Default) { picked(PickedFileProvider.STALLED_ROW, pending).read { _, _ -> error("read") } }
            assertNull(withTimeoutOrNull(200) { again.join() }, "the same document is still being opened")
            assertFalse(PickedFileProvider.stalled.isCompleted, "and is not asked for again")
            withTimeout(10_000) { again.cancelAndJoin() }
            withTimeout(10_000) { assertFailsWith<IOException> { picked(PickedFileProvider.FILE, pending).read { _, _ -> error("read") } } }

            PickedFileProvider.rowRelease.countDown()
            val size = withTimeout(10_000) {
                var read: Long? = null
                while (read == null) {
                    read = try {
                        picked(PickedFileProvider.FILE, pending).read { _, size -> size }
                    } catch (_: IOException) {
                        delay(5)
                        null
                    }
                }
                read
            }
            assertEquals(PickedFileProvider.CONTENT.size.toLong(), size)
        } finally {
            PickedFileProvider.rowRelease.countDown()
            writers.forEach { it.close() }
        }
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
