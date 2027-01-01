package app.renkan.source

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

internal class MacGuestLauncherTest {
    private val folder = createTempDirectory("renkan-mac-guest")
    private val guest = MacGuest(
        owner = Files.createFile(folder.resolve("renkan-vm-owner")),
        kernel = folder.resolve("Image"),
        root = folder.resolve("root.img"),
        state = folder.resolve("state").createDirectories(),
    )
    private val ownerCommand = guest.owner.toRealPath().toString()
    private val now = Instant.parse("2027-01-02T10:00:00.000Z")
    private val table = FakeTable()
    private val owners = ArrayDeque<FakeOwner>()
    private val spawned = CopyOnWriteArrayList<List<String>>()
    private val limits = HelperLimits(connect = 5.seconds, call = 5.seconds, gracefulEnd = 200.milliseconds, exitConfirm = 300.milliseconds)

    /** A VZ service another app started a day before this run, such as Docker's. */
    private val bystander = ProcessFacts(900, now.minusSeconds(86_400), VZ_SERVICE)

    @AfterTest
    fun removeFolder() {
        folder.toFile().deleteRecursively()
    }

    private fun launcher(verified: Set<String> = setOf("26.5.2"), host: String = "26.5.2", architecture: String = "aarch64") =
        MacGuestLauncher(guest, verified, table, ::spawn, limits, host, architecture, clock = { now })

    private fun spawn(command: List<String>): OwnerProcess {
        spawned += command
        return owners.removeFirst().also { table.put(ProcessFacts(it.pid, now, ownerCommand)) }
    }

    /** Queues an owner for the next start, whose process joins the table once it is started. */
    private fun owner(pid: Long, hello: Boolean = false): FakeOwner = FakeOwner(pid, table, hello).also { owners += it }

    private fun vm(pid: Long, start: Instant = now.plusMillis(12)) = ProcessFacts(pid, start, VZ_SERVICE)

    private fun attributed(vm: ProcessFacts) =
        """{"event":"attributed","vm":${vm.pid},"vmStartSec":${vm.start.epochSecond},"vmStartUsec":${vm.start.nano / 1000},"vmPidVersion":7}"""

    private fun ledger() = GuestLedger(guest.record).read()

    private fun readAsync(process: HelperProcess): CompletableFuture<Int> = CompletableFuture.supplyAsync { process.input.read() }

    private fun CompletableFuture<Int>.failure(): Throwable = assertFailsWith<ExecutionException> { get(5, TimeUnit.SECONDS) }.cause!!

    @Test
    fun `the guest's stream stays shut until the owner names its VM`() {
        val owner = owner(100)
        val process = launcher().start()
        owner.guestSays(7)
        val read = readAsync(process)
        // Nothing signals that a read is still held back; a short wait shows it did not get through.
        assertFailsWith<TimeoutException> { read.get(200, TimeUnit.MILLISECONDS) }

        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))

        assertEquals(7, read.get(5, TimeUnit.SECONDS))
        assertEquals(vm, ledger()?.vm)
        assertEquals(listOf(guest.owner.toString(), "--kernel", guest.kernel.toString(), "--root", guest.root.toString(), "--scratch"), spawned.single().dropLast(1))
    }

    @Test
    fun `an owner that cannot name its VM never opens the stream`() {
        val owner = owner(100)
        val process = launcher().start()
        owner.guestSays(7)
        val read = readAsync(process)
        owner.report("""{"event":"attribution-failed","reason":"peer is not the VZ service"}""")

        assertIs<IOException>(read.failure())
        assertNull(ledger()?.vm)
    }

    @Test
    fun `an owner that ends without naming its VM never opens the stream`() {
        val owner = owner(100)
        val process = launcher().start()
        val read = readAsync(process)
        owner.exit()

        assertIs<IOException>(read.failure())
    }

    @Test
    fun `a named process that is not the VZ service is refused`() {
        val owner = owner(100)
        val process = launcher().start()
        val impostor = ProcessFacts(200, now.plusMillis(12), "/usr/bin/true").also(table::put)
        val read = readAsync(process)
        owner.report(attributed(impostor))

        assertIs<IOException>(read.failure())
    }

    @Test
    fun `a named VM that started before the run is refused`() {
        val owner = owner(100)
        table.put(bystander)
        val process = launcher().start()
        val read = readAsync(process)
        owner.report(attributed(bystander))

        assertIs<IOException>(read.failure())
    }

    @Test
    fun `a named VM whose start time differs from the owner's report is refused`() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200)
        table.put(vm.copy(start = vm.start.plusMillis(1)))
        val read = readAsync(process)
        owner.report(attributed(vm))

        assertIs<IOException>(read.failure())
    }

    @Test
    fun `exit is confirmed only once the owner and its named VM are both gone`() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        assertEquals(1, process.input.read())
        val scratch = guest.runs.listDirectoryEntries().single()

        process.killTree()
        // The owner is gone and the VM is not, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))
        assertTrue(scratch.exists())
        assertEquals(vm, ledger()?.vm)

        table.remove(vm.pid)
        assertTrue(process.awaitExit(1.seconds))
        assertFalse(scratch.exists())
        assertNull(ledger())
    }

    @Test
    fun `an owner still running leaves its exit unconfirmed`() {
        owner(100)
        val process = launcher().start()
        // The fake owner ends only when killed or told to, so the wait runs out.
        assertFalse(process.awaitExit(100.milliseconds))
    }

    @Test
    fun `a reused process ID counts as the named VM gone`() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        process.input.read()
        table.put(vm.copy(start = vm.start.plusSeconds(30), command = "/usr/bin/true"))

        process.killTree()
        assertTrue(process.awaitExit(1.seconds))
    }

    @Test
    fun `before its VM is named, a VZ service that started during the run keeps the exit unconfirmed`() {
        owner(100)
        table.put(bystander)
        val process = launcher().start()
        val unnamed = vm(300).also(table::put)

        process.killTree()
        // The unnamed VM may be the run's own, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))

        table.remove(unnamed.pid)
        assertTrue(process.awaitExit(1.seconds), "A VZ service that started before the run is not the run's VM")
    }

    @Test
    fun `a start after a crash refuses while the earlier run's VM is running`() {
        val directory = guest.runs.resolve("run-00000000-0000-0000-0000-000000000001").createDirectories()
        Files.writeString(directory.resolve("scratch.img"), "earlier")
        val stale = guest.runs.resolve("run-00000000-0000-0000-0000-000000000002").createDirectories()
        val vm = vm(200).also(table::put)
        GuestLedger(guest.record).write(GuestRun(directory.fileName.toString(), now.minusSeconds(60), ProcessFacts(100, now.minusSeconds(60), ownerCommand), vm))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
        assertTrue(directory.exists())
        assertEquals(vm, ledger()?.vm)

        table.remove(vm.pid)
        launcher().start()
        assertFalse(directory.exists())
        assertFalse(stale.exists())
        assertEquals(1, spawned.size)
        assertEquals(101, ledger()?.owner?.pid)
    }

    @Test
    fun `a surviving owner from an earlier run is ended before its VM is checked`() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand).also(table::put)
        table.killRemoves = true
        GuestLedger(guest.record).write(GuestRun("run-00000000-0000-0000-0000-000000000001", now.minusSeconds(60), earlier))
        owner(101)

        launcher().start()

        assertEquals(listOf(earlier), table.killed)
        assertEquals(1, spawned.size)
    }

    @Test
    fun `an owner whose process ID now names another process is never ended`() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand)
        table.put(earlier.copy(start = now.minusSeconds(5), command = "/usr/bin/true"))
        GuestLedger(guest.record).write(GuestRun("run-00000000-0000-0000-0000-000000000001", now.minusSeconds(60), earlier))
        owner(101)

        launcher().start()

        assertTrue(table.killed.isEmpty())
    }

    @Test
    fun `an unnamed VM from an earlier run refuses every start until it is gone`() {
        table.put(bystander)
        val unnamed = vm(300, now.minusSeconds(59)).also(table::put)
        GuestLedger(guest.record).write(GuestRun("run-00000000-0000-0000-0000-000000000001", now.minusSeconds(60)))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())

        table.remove(unnamed.pid)
        launcher().start()
        assertEquals(1, spawned.size)
    }

    @Test
    fun `an earlier owner that was never recorded refuses while an owner may still run`() {
        table.put(ProcessFacts(100, now.minusSeconds(59), ownerCommand))
        GuestLedger(guest.record).write(GuestRun("run-00000000-0000-0000-0000-000000000001", now.minusSeconds(60)))
        owners += FakeOwner(101, table, hello = false)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a record that cannot be read refuses`() {
        guest.record.writeText("version=1\ndirectory=../elsewhere\nnotBefore=0\n")
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `scratch that cannot be removed refuses`() {
        val directory = guest.runs.resolve("run-00000000-0000-0000-0000-000000000001").createDirectories()
        Files.writeString(directory.resolve("scratch.img"), "earlier")
        directory.toFile().setWritable(false)
        owner(101)
        try {
            assertFailsWith<IOException> { launcher().start() }
            assertTrue(spawned.isEmpty())
        } finally {
            directory.toFile().setWritable(true)
        }
    }

    @Test
    fun `an unverified host never starts an owner`() {
        owner(101)

        assertFailsWith<IOException> { launcher(host = "26.6").start() }
        assertFailsWith<IOException> { launcher(architecture = "x86_64").start() }
        assertTrue(spawned.isEmpty())
        assertFalse(guest.record.exists())
    }

    @Test
    fun `a restarted supervisor refuses sources until an unconfirmed VM is gone`() = runBlocking {
        val owner = owner(100, hello = true)
        val vm = vm(200).also(table::put)
        val supervisor = HelperSupervisor(launcher(), limits)
        val starting = async(Dispatchers.IO) { supervisor.start() }
        owner.report(attributed(vm))
        val guestSide = starting.await()

        guestSide.end()
        assertFalse(guestSide.awaitExit())
        assertEquals(owner.pid, supervisor.unconfirmedHelper)

        val restarted = HelperSupervisor(launcher(), limits)
        val refused = assertFailsWith<SourceFailure> { restarted.start() }
        assertEquals(SourceProblem.Unavailable, refused.problem)

        table.remove(vm.pid)
        val next = owner(101, hello = true)
        val secondVm = vm(201, now.plusMillis(40)).also(table::put)
        val again = async(Dispatchers.IO) { restarted.start() }
        next.report(attributed(secondVm))
        val second = again.await()
        assertEquals(101, second.pid)
        second.end()
    }

    @Test
    fun `owner reports are read only as flat objects`() {
        assertEquals(
            mapOf("event" to "attributed", "vm" to "200", "path" to "/System/x", "note" to "a\"b"),
            ownerReport("""{"event":"attributed","vm":200,"path":"\/System\/x","note":"a\"b"}"""),
        )
        assertNull(ownerReport("""{"event":"attributed","vm":{"pid":200}}"""))
        assertNull(ownerReport("""{"event":"attributed"} trailing"""))
        assertNull(ownerReport("not json"))
    }

    private class FakeTable : ProcessTable {
        private val processes = ConcurrentHashMap<Long, ProcessFacts>()
        val killed = CopyOnWriteArrayList<ProcessFacts>()

        @Volatile
        var killRemoves = false

        fun put(facts: ProcessFacts) {
            processes[facts.pid] = facts
        }

        fun remove(pid: Long) {
            processes.remove(pid)
        }

        override fun find(pid: Long) = processes[pid]

        override fun running(command: String) = processes.values.filter { it.command == command }

        override fun kill(process: ProcessFacts) {
            killed += process
            if (killRemoves) processes.remove(process.pid, process)
        }
    }

    /** Bytes handed out one chunk at a time, until [end]. */
    private class QueueStream : InputStream() {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        private var current = ByteArray(0)
        private var offset = 0

        fun add(bytes: ByteArray) = chunks.put(bytes)

        fun end() = chunks.put(END)

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (this.offset == current.size) {
                current = chunks.take()
                this.offset = 0
                if (current === END) {
                    chunks.put(END)
                    return -1
                }
            }
            val count = minOf(length, current.size - this.offset)
            current.copyInto(buffer, offset, this.offset, this.offset + count)
            this.offset += count
            return count
        }

        private companion object {
            val END = ByteArray(0)
        }
    }

    /** An owner that is no process. Its guest says hello if [hello], and it ends when killed or told to [exit]. */
    private class FakeOwner(override val pid: Long, private val table: FakeTable, hello: Boolean) : OwnerProcess {
        private val guest = QueueStream()
        private val lines = QueueStream()
        private val ended = CountDownLatch(1)

        override val input: InputStream = guest
        override val output: OutputStream = OutputStream.nullOutputStream()
        override val reports: InputStream = lines

        init {
            if (hello) guest.add(ByteArrayOutputStream().also { HelperFrameWriter(it).write(HelperFrame(HelperFrameType.Hello, 0)) }.toByteArray())
        }

        fun guestSays(vararg bytes: Int) = guest.add(ByteArray(bytes.size) { bytes[it].toByte() })

        fun report(line: String) = lines.add((line + "\n").encodeToByteArray())

        fun exit() {
            if (ended.count == 0L) return
            table.remove(pid)
            lines.end()
            guest.end()
            ended.countDown()
        }

        override fun kill() = exit()

        override fun waitFor(timeout: Duration) = ended.await(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
}
