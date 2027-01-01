package app.renkan.backup

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** How a [LockChannels] channel lets go of its lock: as the file system does, or failing after it has. */
internal enum class LettingGo { Normally, FailingToUnlock, FailingToClose }

/** Fails to open a lock file as a file this process may not open does. */
internal val denied: (Path) -> IOException? = { AccessDeniedException(it.toString()) }

/**
 * Opens lock files as [openLockFile] does, calling [beforeLock] just before a channel waits for its lock, and letting go
 * as [lettingGo] says. Opening fails with what [refusal] returns for the file, unless that is null.
 */
internal class LockChannels(@Volatile var lettingGo: LettingGo = LettingGo.Normally, @Volatile var refusal: (Path) -> IOException? = { null }) {
    @Volatile var beforeLock: () -> Unit = {}

    /** Called first whenever a lock file is opened, before [refusal] decides whether it opens. */
    @Volatile var beforeOpen: () -> Unit = {}

    /** The file system's own channel for each lock file opened, which an interrupt closes. */
    val opened = ConcurrentLinkedQueue<FileChannel>()

    fun open(path: Path): FileChannel {
        beforeOpen()
        refusal(path)?.let { throw it }
        return Hooked(openLockFile(path).also(opened::add))
    }

    private inner class Hooked(private val file: FileChannel) : FileChannel() {
        private val failing = lettingGo

        override fun lock(position: Long, size: Long, shared: Boolean): FileLock {
            beforeLock()
            return Held(file.lock(position, size, shared), failing == LettingGo.FailingToUnlock)
        }

        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? =
            file.tryLock(position, size, shared)?.let { Held(it, failing == LettingGo.FailingToUnlock) }

        override fun implCloseChannel() {
            file.close()
            if (failing == LettingGo.FailingToClose) throw IOException("Closing the lock file failed after it closed")
        }

        private inner class Held(private val lock: FileLock, private val failing: Boolean) : FileLock(this@Hooked, lock.position(), lock.size(), lock.isShared) {
            override fun isValid() = lock.isValid

            override fun release() {
                lock.release()
                if (failing) throw IOException("Letting go of the lock failed after it let go")
            }
        }

        override fun read(dst: ByteBuffer) = file.read(dst)
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int) = file.read(dsts, offset, length)
        override fun write(src: ByteBuffer) = file.write(src)
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int) = file.write(srcs, offset, length)
        override fun position() = file.position()
        override fun position(newPosition: Long): FileChannel = apply { file.position(newPosition) }
        override fun size() = file.size()
        override fun truncate(size: Long): FileChannel = apply { file.truncate(size) }
        override fun force(metaData: Boolean) = file.force(metaData)
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel) = file.transferTo(position, count, target)
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long) = file.transferFrom(src, position, count)
        override fun read(dst: ByteBuffer, position: Long) = file.read(dst, position)
        override fun write(src: ByteBuffer, position: Long) = file.write(src, position)
        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = file.map(mode, position, size)
    }
}

class SettingsFileLockTest {
    @Test
    fun whatTheBlockDidIsKeptWhenLettingGoFails() {
        val root = Files.createTempDirectory("settings-lock")
        try {
            for (failing in listOf(LettingGo.FailingToUnlock, LettingGo.FailingToClose)) {
                val lock = SettingsFileLock(root.resolve("$failing.lock"), LockChannels(failing)::open)
                assertEquals("done", lock.holding { "done" }, "$failing")
                assertEquals("again", lock.holding { "again" }, "$failing leaves the lock free")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun aLockThatCannotBeTakenRunsNothing() {
        val root = Files.createTempDirectory("settings-lock")
        try {
            val taken = Files.createDirectories(root.resolve("taken.lock"))
            val ran = AtomicBoolean(false)
            assertIs<IOException>(runCatching { SettingsFileLock(taken).holding { ran.set(true) } }.exceptionOrNull())
            assertFalse(ran.get())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun aWaitThatIsInterruptedRunsNothingAndSaysSo() = runBlocking {
        val root = Files.createTempDirectory("settings-lock")
        val file = root.resolve("held.lock")
        val holder = holdLocks(file)
        val ran = AtomicBoolean(false)
        val channels = LockChannels()
        val waiting = CompletableDeferred<Thread>()
        channels.beforeLock = { waiting.complete(Thread.currentThread()) }
        val outcome = CompletableFuture<Throwable?>()
        try {
            endingAfter(
                {
                    holder.awaitLocked()
                    val lock = SettingsFileLock(file, channels::open)
                    Thread { outcome.complete(runCatching { lock.holding { ran.set(true) } }.exceptionOrNull()) }.start()
                    val waiter = withTimeout(20_000) { waiting.await() }
                    // On Windows an interrupt closes the waiting channel but then waits for its lock call to return,
                    // which it does only once the holder lets go. So the interrupt comes from a thread of its own, and
                    // the holder ends once the channel is closed, so the lock can no longer be taken for the waiter.
                    val interrupting = CompletableFuture.runAsync { waiter.interrupt() }
                    val channel = channels.opened.single()
                    withTimeout(20_000) { until { !channel.isOpen } }
                    withTimeout(20_000) { holder.reaped() }
                    assertIs<IOException>(outcome.get(20, TimeUnit.SECONDS))
                    assertFalse(ran.get())
                    withTimeout(20_000) { interrupting.await() }
                },
                { holder.reaped() },
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
