package app.renkan.library.index

import app.renkan.library.cause
import app.renkan.library.index.TestImages.png
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IndexCancellationTest {

    private val archive = TestZip.archive((1..200).map { TestZip.Entry("page-$it.png", png(4, 4, "x".repeat(10_000))) })

    @Test
    fun cancellingWhileOpeningOrReadingStopsAtOnceAndClosesTheArchive(): Unit = runBlocking {
        val complete = TrackingChannel(archive)
        LocalChapterIndexer().indexArchive(null) { complete }
        val totalReads = complete.reads

        for (cancelAt in listOf(1, 3, totalReads / 4, totalReads - 10)) {
            var readsAfterCancel = 0
            lateinit var channel: TrackingChannel
            val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { LocalChapterIndexer().indexArchive(null) { channel } }
            channel = TrackingChannel(archive) { tracked ->
                if (job.isCancelled) readsAfterCancel++
                if (tracked.reads == cancelAt) job.cancel()
            }
            val cause = job.cause()
            job.start()
            job.join()

            assertIs<CancellationException>(withTimeout(5_000) { cause.await() }, "cancelled at read $cancelAt")
            assertEquals(0, readsAfterCancel, "reads after cancelling at read $cancelAt of $totalReads")
            assertTrue(channel.closed, "closed after cancelling at read $cancelAt")
        }
    }

    @Test
    fun cancellingClosesAChannelWhoseReadIsBlocked(): Unit = runBlocking {
        // A supervisor keeps a failure of the call from cancelling this test before its own checks.
        for (blockAt in listOf(1, 40)) supervisorScope {
            val channel = BlockingChannel(archive, blockAt)
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { LocalChapterIndexer().indexArchive(null) { channel } }
            val cause = job.cause()
            try {
                job.start()
                assertTrue(channel.blocked.await(10, SECONDS), "read $blockAt should block")
                job.cancel()
                assertNotNull(withTimeoutOrNull(5_000) { job.join() }, "the call should end while read $blockAt is blocked")
            } finally {
                channel.close()
                job.join()
            }
            assertIs<CancellationException>(withTimeout(5_000) { cause.await() }, "blocked at read $blockAt")
        }
    }

    /** Serves [bytes] until read [blockAt], which waits until the channel is closed, like a stalled device. */
    private class BlockingChannel(private val bytes: ByteArray, private val blockAt: Int) : SeekableByteChannel {

        val blocked = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        private var position = 0L
        private var reads = 0

        override fun read(destination: ByteBuffer): Int {
            if (!isOpen) throw ClosedChannelException()
            if (++reads == blockAt) {
                blocked.countDown()
                closed.await()
                throw AsynchronousCloseException()
            }
            if (position >= bytes.size) return -1
            val count = minOf(destination.remaining().toLong(), bytes.size - position).toInt()
            destination.put(bytes, position.toInt(), count)
            position += count
            return count
        }

        override fun position(): Long = position

        override fun position(newPosition: Long): SeekableByteChannel = apply { position = newPosition }

        override fun size(): Long = bytes.size.toLong()

        override fun write(source: ByteBuffer): Int = throw NonWritableChannelException()

        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

        override fun isOpen(): Boolean = closed.count > 0

        override fun close() = closed.countDown()
    }
}
