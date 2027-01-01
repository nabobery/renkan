package app.renkan.capacity

import androidx.sqlite.SQLiteConnection
import app.renkan.testing.Gate
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CapacityObservationTest {
    @Test
    fun observationsCrossingAPhaseStayOnlyInOverallPeak() {
        val dir = Files.createTempDirectory("capacity-observations")
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val observed = CountDownLatch(2)
        val probe = object : Probe {
            override val platform = "test"
            private fun observe(): Long {
                entered.countDown()
                check(release.await(5, SECONDS))
                observed.countDown()
                return 123L
            }
            private val sampled = java.util.concurrent.atomic.AtomicBoolean()
            private val paged = java.util.concurrent.atomic.AtomicBoolean()
            override fun sample() = MemorySample(if (sampled.compareAndSet(false, true)) observe() else 0L)
            override fun pages() = if (paged.compareAndSet(false, true)) observe() else 0L
        }
        val sampler = Sampler(probe, dir.resolve("library.db"), dir)
        try {
            sampler.at("before")
            sampler.start()
            assertTrue(entered.await(5, SECONDS))
            sampler.at("after")
            release.countDown()
            assertTrue(observed.await(5, SECONDS))
            sampler.stop()
            assertEquals(123L, sampler.peaks().getValue("all").javaBytes)
            assertEquals(123L, sampler.peaks().getValue("all").pssOrRssBytes)
            assertEquals(0L, sampler.peaks()["after"]?.javaBytes ?: 0L)
            assertEquals(0L, sampler.peaks()["after"]?.pssOrRssBytes ?: 0L)
        } finally {
            release.countDown()
            sampler.stop()
            dir.toFile().deleteRecursively()
        }
    }

    /** Answers the thread that stops the sampler with [stopping], and the sampling threads with [sampling]. */
    private class ByThread(private val stopping: Long, private val sampling: () -> Long?) : Probe {
        private val stopper = Thread.currentThread()
        override val platform = "test"
        override fun sample() = MemorySample(if (Thread.currentThread() === stopper) stopping else sampling() ?: throw IllegalStateException("withheld"))
    }

    @Test
    fun aRunWhoseSamplerReadNoHeapGetsOneReadingForItsOverallPeakOnly() {
        val dir = Files.createTempDirectory("capacity-no-reading")
        val asked = CountDownLatch(1)
        val sampler = Sampler(ByThread(stopping = 123L) { asked.countDown(); null }, dir.resolve("library.db"), dir)
        try {
            sampler.at("reopen")
            sampler.start()
            assertTrue(asked.await(5, SECONDS))
            sampler.stop()
            assertEquals(123L, sampler.peaks().getValue("all").javaBytes)
            assertEquals(null, sampler.peaks()["reopen"])
        } finally {
            sampler.stop()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun stoppingLeavesWhatTheSamplerReadAsItWas() {
        val dir = Files.createTempDirectory("capacity-read")
        val read = CountDownLatch(1)
        val sampler = Sampler(ByThread(stopping = 500L) { 123L.also { read.countDown() } }, dir.resolve("library.db"), dir)
        try {
            sampler.at("reopen")
            sampler.start()
            assertTrue(read.await(5, SECONDS))
            sampler.stop()
            assertEquals(123L, sampler.peaks().getValue("all").javaBytes)
            assertEquals(123L, sampler.peaks().getValue("reopen").javaBytes)
        } finally {
            sampler.stop()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun stoppingWaitsForAReadingUnderWayAndKeepsIt() = stopWhileTheSamplerReads(interruptTheStop = false)

    @Test
    fun anInterruptedStopStillWaitsForTheReadingAndKeepsTheInterrupt() = stopWhileTheSamplerReads(interruptTheStop = true)

    @Test
    fun aSetupWaitThatFailsStillStopsTheSampler() {
        assertFailsWith<InterruptedException> { stopWhileTheSamplerReads(interruptTheStop = false, interruptTheSetup = true) }
        val left = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name in setOf("capacity-sampler", "capacity-pages") }
        assertTrue(left.isEmpty(), "sampler threads left running: ${left.map { it.name }}")
    }

    /**
     * Stops the sampler on another thread while its reading is held, then lets the reading end. [interruptTheSetup]
     * makes the wait for the reading fail, as an interrupt of the test does.
     */
    private fun stopWhileTheSamplerReads(interruptTheStop: Boolean, interruptTheSetup: Boolean = false) {
        val dir = Files.createTempDirectory("capacity-slow-reading")
        val reading = CountDownLatch(1)
        val release = Gate("the sampler's reading")
        val stopper = AtomicReference<Thread>()
        val probe = object : Probe {
            override val platform = "test"
            override fun sample(): MemorySample {
                if (Thread.currentThread() === stopper.get()) return MemorySample(500L)
                reading.countDown()
                release.pass(20.seconds)
                return MemorySample(123L)
            }
        }
        val sampler = Sampler(probe, dir.resolve("library.db"), dir)
        val keptInterrupt = AtomicBoolean()
        val stopped = CountDownLatch(1)
        val stopping = Thread {
            sampler.stop()
            keptInterrupt.set(Thread.currentThread().isInterrupted)
            stopped.countDown()
        }
        stopper.set(stopping)
        var failure: Throwable? = null
        var stopStarted = false
        try {
            sampler.at("reopen")
            sampler.start()
            if (interruptTheSetup) Thread.currentThread().interrupt()
            assertTrue(reading.await(5, SECONDS))
            stopping.start()
            stopStarted = true
            assertTrue(sampler.stopBegun.await(5, SECONDS))
            // An untimed join parks as WAITING, and one with a deadline as TIMED_WAITING.
            assertEquals(Thread.State.WAITING, parkedIn(stopping, stopped), "stop() waits for the reading with a deadline")
            if (interruptTheStop) {
                stopping.interrupt()
                // Nothing signals that stop() waits again after the interrupt; one that gave up would count down `stopped` meanwhile.
                assertFalse(stopped.await(300, MILLISECONDS), "stop() returned once it was interrupted")
            }
        } catch (thrown: Throwable) {
            failure = thrown
        }
        // Each step runs whatever failed before, and its own failure comes after the first one.
        fun cleanUp(step: () -> Unit) = try {
            step()
        } catch (thrown: Throwable) {
            failure?.addSuppressed(thrown) ?: run { failure = thrown }
        }
        cleanUp { release.release() }
        cleanUp { if (stopStarted) assertTrue(stopped.await(20, SECONDS), "stop() did not return once the reading ended") else sampler.stop() }
        cleanUp { release.open() }
        dir.toFile().deleteRecursively()
        failure?.let { throw it }
        assertEquals(123L, sampler.peaks().getValue("all").javaBytes)
        assertEquals(123L, sampler.peaks().getValue("reopen").javaBytes)
        assertEquals(interruptTheStop, keptInterrupt.get())
    }

    /**
     * Waits until [stopping] parks in stop() and says how. Nothing signals that a thread parked, so this polls, and
     * between checks waits on [stopped], which a stop() that gave up counts down.
     */
    private fun parkedIn(stopping: Thread, stopped: CountDownLatch): Thread.State {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            // Taken before the check, so a thread that parked while this thread was held up still counts.
            val late = System.nanoTime() - deadline >= 0
            val state = stopping.state
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) return state
            assertFalse(late, "stop() did not park within 5 s; it is $state")
            assertFalse(stopped.await(1, MILLISECONDS), "stop() returned while the reading was under way")
        }
    }

    @Test
    fun concurrentDesktopRunnerRefusesAndLockCanBeReacquired() = withLockOfItsOwn {
        DesktopRunLock.acquire().use {
            val failure = assertFailsWith<IllegalStateException> { DesktopRunLock.acquire() }
            assertTrue(failure.message.orEmpty().contains("Another desktop capacity runner"))
        }
        DesktopRunLock.acquire().use { }
    }

    @Test
    fun aRefusedRunnerInTheSameProcessLeavesTheLockHeldForOtherProcesses() = withLockOfItsOwn {
        DesktopRunLock.acquire().use {
            assertFailsWith<IllegalStateException> { DesktopRunLock.acquire() }
            assertEquals("BLOCKED", lockFromAnotherProcess())
        }
        assertEquals("ACQUIRED", lockFromAnotherProcess())
    }

    /**
     * Runs [block] with [DesktopRunLock] in a directory of its own. Its file is otherwise in the user's temporary
     * directory, where the test runs of every other checkout on the machine take it too.
     */
    private fun withLockOfItsOwn(block: () -> Unit) {
        val dir = Files.createTempDirectory("capacity-lock")
        val original = System.getProperty("java.io.tmpdir")
        try {
            System.setProperty("java.io.tmpdir", dir.toString())
            assertEquals(dir.resolve("renkan-capacity.lock"), DesktopRunLock.path)
            block()
        } finally {
            System.setProperty("java.io.tmpdir", original)
            dir.toFile().deleteRecursively()
        }
    }

    private fun lockFromAnotherProcess(): String {
        val dir = Files.createTempDirectory("capacity-lock-probe")
        try {
            val source = dir.resolve("LockProbe.java")
            Files.writeString(
                source,
                """
                import java.nio.channels.FileChannel;
                import java.nio.file.*;
                public class LockProbe {
                    public static void main(String[] args) throws Exception {
                        try (FileChannel c = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                            var lock = c.tryLock();
                            System.out.print(lock == null ? "BLOCKED" : "ACQUIRED");
                        }
                    }
                }
                """.trimIndent(),
            )
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val process = ProcessBuilder(java, source.toString(), DesktopRunLock.path.toString())
                .redirectErrorStream(true)
                .start()
            try {
                assertTrue(process.waitFor(60, SECONDS), "lock probe did not finish")
                return process.inputStream.readAllBytes().decodeToString().trim()
            } finally {
                process.destroyForcibly()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun residentProbeTimesOutBeforeReadingAndClosesStreams() {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return
        var waited = false
        var destroyed = false
        var closed = 0
        val input = object : java.io.InputStream() {
            override fun read(): Int = error("read before process exit")
            override fun close() { closed++ }
        }
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) = Unit
            override fun close() { closed++ }
        }
        val process = object : Process() {
            override fun getInputStream() = input
            override fun getErrorStream() = input
            override fun getOutputStream() = output
            override fun waitFor(): Int = error("unbounded wait")
            override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean { waited = true; return false }
            override fun exitValue(): Int = throw IllegalThreadStateException()
            override fun destroy() { destroyed = true }
            override fun destroyForcibly(): Process { destroyed = true; return this }
            override fun isAlive() = true
        }
        assertEquals(null, DesktopProbe { process }.pages())
        assertTrue(waited)
        assertTrue(destroyed)
        assertEquals(3, closed)
    }

    @Test
    fun cacheReadsFollowTheConnectionThatOwnsThePages() {
        val extension = CapacityDesktopChild.sqliteExtension() ?: return
        val driver = TimingDriver(extension)
        fun SQLiteConnection.cache() = prepare("SELECT renkan_cache_bytes()").use {
            check(it.step())
            it.getLong(0)
        }
        driver.open(":memory:").use { db ->
            driver.open(":memory:").use { control ->
                val before = db.cache()
                val untouched = control.cache()
                db.prepare("BEGIN IMMEDIATE").use { it.step() }
                db.prepare("CREATE TABLE payload AS SELECT zeroblob(131072)").use { it.step() }
                assertTrue(db.cache() > before)
                assertEquals(untouched, control.cache())
                db.prepare("ROLLBACK").use { it.step() }
            }
        }
    }

    @Test
    fun listingSamplesStopAtTheFirstCommit() {
        val extension = CapacityDesktopChild.sqliteExtension() ?: return
        val driver = TimingDriver(extension)
        val profile = SqliteProfile()
        driver.reset(profile)
        driver.open(":memory:").use { db ->
            fun execute(sql: String) = db.prepare(sql).use { it.step() }
            fun listMembers() {
                execute("BEGIN DEFERRED")
                execute("SELECT * FROM series s, series e ORDER BY s.rowid, e.rowid")
                execute("COMMIT")
            }
            execute("BEGIN IMMEDIATE")
            execute("CREATE TABLE series (id INTEGER)")
            execute("COMMIT")
            listMembers()
            assertTrue(profile.complete)
            val count = profile.listing.count
            val maximum = profile.listing.maxBytes
            assertTrue(count > 0 && maximum > 0)

            execute("CREATE TABLE payload AS SELECT zeroblob(131072)")
            listMembers()
            assertEquals(count, profile.listing.count)
            assertEquals(maximum, profile.listing.maxBytes)
        }
    }

    @Test
    fun aReopenedConnectionCannotSupplyMissingListingSamples() {
        val extension = CapacityDesktopChild.sqliteExtension() ?: return
        val driver = TimingDriver(extension)
        val profile = SqliteProfile()
        driver.reset(profile)
        driver.open(":memory:").use { db ->
            db.prepare("BEGIN IMMEDIATE").use { it.step() }
            db.prepare("CREATE TABLE series (id INTEGER)").use { it.step() }
            db.prepare("COMMIT").use { it.step() }
        }
        driver.open(":memory:").use { db ->
            db.prepare("CREATE TABLE series (id INTEGER)").use { it.step() }
            db.prepare("BEGIN DEFERRED").use { it.step() }
            db.prepare("SELECT * FROM series s, series e ORDER BY s.rowid, e.rowid").use { it.step() }
            db.prepare("COMMIT").use { it.step() }
        }
        assertFalse(profile.complete)
        assertEquals(0, profile.listing.count)
    }

    @Test
    fun failedBeginDoesNotSignalAWrite() {
        val driver = TimingDriver()
        var signalled = false
        driver.onWriteBegun = { signalled = true }
        driver.open(":memory:").use { db ->
            db.prepare("BEGIN").use { it.step() }
            assertFailsWith<Exception> { db.prepare("BEGIN IMMEDIATE").use { it.step() } }
            assertEquals(0, driver.writeCount)
            assertFalse(signalled)
        }
    }

    @Test
    fun aConstraintFailureUnderTheCapIsNotFullDisk() {
        val driver = TimingDriver()
        driver.capPagesAfterFirstSeriesInsert = true
        driver.open(":memory:").use { db ->
            db.prepare("CREATE TABLE series (id INTEGER PRIMARY KEY)").use { it.step() }
            db.prepare("INSERT INTO series VALUES (1)").use { it.step() }
            db.prepare("BEGIN IMMEDIATE").use { it.step() }
            assertFailsWith<Exception> { db.prepare("INSERT INTO series VALUES (1)").use { it.step() } }
            assertTrue(driver.capApplied)
            assertFalse(driver.pageCapReached)
        }
    }
}
