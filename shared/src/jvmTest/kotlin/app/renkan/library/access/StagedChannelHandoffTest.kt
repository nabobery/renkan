package app.renkan.library.access

import com.sun.management.UnixOperatingSystemMXBean
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.listDirectoryEntries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A staged channel belongs to its caller only once it is returned, so one opened for a caller that was cancelled meanwhile is closed. */
class StagedChannelHandoffTest {

    /** Runs on [delegate], except that once [holdNext] is called the next task waits in [held] until the test runs it. */
    private class HoldingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        @Volatile private var holding = false
        val held = CompletableFuture<Runnable>()

        fun holdNext() {
            holding = true
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holding) {
                holding = false
                held.complete(block)
            } else {
                delegate.dispatch(context, block)
            }
        }
    }

    /** Open descriptors of this process, where the platform reports them. */
    private fun openDescriptors(): Long? = (ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean)?.openFileDescriptorCount

    @Test
    fun callerCancelledWhileTheChannelIsHandedBackGetsItClosedAndTheCopyDeleted(): Unit = runBlocking {
        val directory = Files.createTempDirectory("renkan-staging")
        val executor = Executors.newSingleThreadExecutor()
        val caller = HoldingDispatcher(executor.asCoroutineDispatcher())
        try {
            val staging = ArchiveStaging(directory, maxBytes = 1_000_000)
            // Loads everything staging uses, so that only the channel under test can change the count of descriptors.
            staging.stagedChannel { ByteArrayInputStream(ByteArray(100)) }.close()
            val before = openDescriptors()
            val pipe = object : InputStream() {
                private var served = false

                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (!served) {
                        served = true
                        return 100
                    }
                    // What follows the end of the copy, opening the channel included, returns through the caller's dispatcher.
                    caller.holdNext()
                    return -1
                }
            }

            var failure: Throwable? = null
            val job = launch(caller) { staging.stagedChannel { pipe } }
            job.invokeOnCompletion { failure = it }
            val handBack = caller.held.get(10, SECONDS)
            job.cancel()
            executor.execute(handBack)
            withTimeout(10_000) { job.join() }

            assertIs<CancellationException>(failure)
            assertEquals(emptyList(), directory.listDirectoryEntries())
            assertEquals(before, openDescriptors(), "The staged channel was left open.")
        } finally {
            executor.shutdown()
            directory.toFile().deleteRecursively()
        }
    }
}
