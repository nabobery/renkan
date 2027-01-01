package app.renkan.source

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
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
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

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

    @BeforeTest
    fun requirePosix() {
        assumeTrue("The macOS guest's state needs POSIX permissions", "posix" in FileSystems.getDefault().supportedFileAttributeViews())
    }

    @AfterTest
    fun removeFolder() {
        folder.toFile().deleteRecursively()
    }

    private fun launcher(
        verified: Set<String> = setOf("26.5.2"),
        host: String = "26.5.2",
        architecture: String = "aarch64",
        time: TimeSource = TimeSource.Monotonic,
        clock: () -> Instant = { now },
    ) = MacGuestLauncher(guest, verified, table, ::spawn, limits, host, architecture, clock, time)

    private fun spawn(command: List<String>): OwnerProcess {
        spawned += command
        return owners.removeFirst().also { owner ->
            table.put(ProcessFacts(owner.pid, now, ownerCommand))
            startsWith.remove(owner.pid)?.let(table::put)
        }
    }

    /** The VM that joins the table as each owner starts, by the owner's process ID. */
    private val startsWith = ConcurrentHashMap<Long, ProcessFacts>()

    /** Queues an owner for the next start, whose process, and [vm] if given, join the table once it is started. */
    private fun owner(pid: Long, hello: Boolean = false, vm: ProcessFacts? = null): FakeOwner = FakeOwner(pid, table, hello).also {
        owners += it
        table.owners[pid] = it
        vm?.let { facts -> startsWith[pid] = facts }
    }

    private fun vm(pid: Long, start: Instant = now.plusMillis(12)) = ProcessFacts(pid, start, VZ_SERVICE)

    private fun attributed(vm: ProcessFacts) =
        """{"event":"attributed","vm":${vm.pid},"vmStartSec":${vm.start.epochSecond},"vmStartUsec":${vm.start.nano / 1000},"vmPidVersion":7}"""

    private fun records() = GuestLedger(guest.state).records()

    private fun record() = records().singleOrNull()

    /** Leaves a run in the ledger as a Renkan that was killed would, with its scratch directory when [scratch]. */
    private fun earlier(
        owner: ProcessFacts? = null,
        vm: ProcessFacts? = null,
        ownersBefore: Set<ProcessId> = emptySet(),
        vmsBefore: Set<ProcessId> = emptySet(),
        scratch: Boolean = false,
    ): GuestRun {
        val run = GuestRun(EARLIER, now.minusSeconds(60), ownersBefore, vmsBefore, owner, vm, vm?.let { 7 })
        val ledger = GuestLedger(guest.state)
        ledger.create(run)
        if (scratch) Files.writeString(ledger.createScratch(run).resolve("scratch.img"), "earlier")
        return run
    }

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
        assertEquals(vm, record()?.vm)
        assertEquals(7, record()?.vmPidVersion)
        assertEquals(listOf(guest.owner.toString(), "--kernel", guest.kernel.toString(), "--root", guest.root.toString(), "--scratch"), spawned.single().dropLast(1))
    }

    @Test
    fun `a wall clock finer than the record's milliseconds still lets the owner be taken on`() {
        val owner = owner(100)
        val process = launcher(clock = { now.plusNanos(123_456) }).start()
        val vm = vm(200).also(table::put)
        owner.guestSays(7)
        val read = readAsync(process)
        owner.report(attributed(vm))

        assertEquals(7, read.get(5, TimeUnit.SECONDS))
        assertEquals(vm, record()?.vm)
    }

    @Test
    fun `an owner that cannot name its VM never opens the stream`() {
        val owner = owner(100)
        val process = launcher().start()
        owner.guestSays(7)
        val read = readAsync(process)
        owner.report("""{"event":"attribution-failed","reason":"peer is not the VZ service"}""")

        assertIs<IOException>(read.failure())
        assertNull(record()?.vm)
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
    fun `a named VM that was there before the run is refused`() {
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
    fun `a report without the VM's PID version is refused`() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200).also(table::put)
        owner.guestSays(7)
        val read = readAsync(process)
        owner.report("""{"event":"attributed","vm":${vm.pid},"vmStartSec":${vm.start.epochSecond},"vmStartUsec":${vm.start.nano / 1000}}""")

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
        assertEquals(vm, record()?.vm)

        table.remove(vm.pid)
        assertTrue(process.awaitExit(1.seconds))
        assertFalse(scratch.exists())
        assertNull(record())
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
    fun `a named VM that cannot be read keeps the exit unconfirmed`() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        process.input.read()
        table.unreadable += vm.pid

        process.killTree()
        // An unreadable process may still be the VM, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))
        assertEquals(vm, record()?.vm)
    }

    @Test
    fun `before its VM is named, a VZ service that was not there before the run keeps the exit unconfirmed`() {
        owner(100)
        table.put(bystander)
        val process = launcher().start()
        val unnamed = vm(300).also(table::put)

        process.killTree()
        // The unnamed VM may be the run's own, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))

        table.remove(unnamed.pid)
        assertTrue(process.awaitExit(1.seconds), "A VZ service that was there before the run is not the run's VM")
    }

    @Test
    fun `a VM that reads as older than the run after a backward clock step keeps the exit unconfirmed`() {
        owner(100)
        val process = launcher().start()
        table.put(vm(300, now.minusSeconds(30)))

        process.killTree()
        // The VM may be the run's own, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))
    }

    @Test
    fun `before its VM is named, a new process the table cannot read keeps the exit unconfirmed`() {
        owner(100)
        val process = launcher().start()
        table.put(ProcessFacts(300, now.plusMillis(12), "/unreadable"))
        table.unreadable += 300L

        process.killTree()
        // The unreadable process may be the run's VM, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))

        table.remove(300)
        assertTrue(process.awaitExit(1.seconds))
    }

    @Test
    fun `before its VM is named, an incomplete process table keeps the exit unconfirmed`() {
        owner(100)
        val process = launcher().start()
        table.incomplete = true

        process.killTree()
        // No complete read of the table comes, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))

        table.incomplete = false
        assertTrue(process.awaitExit(1.seconds))
    }

    @Test
    fun `before its VM is named, a clock that stepped during the run keeps the exit unconfirmed`() {
        owner(100)
        var wall = now
        val process = launcher(clock = { wall }).start()
        wall = now.minusSeconds(10)

        process.killTree()
        // The inventory taken before the owner started no longer tells old processes from new ones.
        assertFalse(process.awaitExit(200.milliseconds))

        wall = now
        assertTrue(process.awaitExit(1.seconds))
    }

    @Test
    fun `an exit confirmed only after its deadline is not reported`() {
        val time = TestTimeSource()
        val owner = owner(100)
        val process = launcher(time = time).start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        assertEquals(1, process.input.read())
        table.remove(vm.pid)
        table.onRead = { time += 1.seconds }

        process.killTree()
        assertFalse(process.awaitExit(500.milliseconds))
        assertEquals(vm, record()?.vm)
    }

    @Test
    fun `a finished run leaves another run's record in place`() {
        table.killRemoves = true
        owner(100)
        val first = launcher().start()
        owner(101)
        launcher().start()

        assertTrue(first.awaitExit(1.seconds))
        assertEquals(listOf(101L), records().map { it.owner?.pid })
    }

    @Test
    fun `a start waits while another process holds the ledger`() {
        val java = Path(System.getProperty("java.home"), "bin", "java").toString()
        val holder = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), MacGuestLedgerHolder::class.java.name, guest.state.resolve("lock").toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("locked", holder.inputReader().readLine())
            owner(101)
            assertFailsWith<IOException> { launcher().start() }
            assertTrue(spawned.isEmpty())

            holder.outputStream.close()
            assertTrue(holder.waitFor(10, TimeUnit.SECONDS))
            launcher().start()
            assertEquals(1, spawned.size)
        } finally {
            holder.destroyForcibly()
        }
    }

    @Test
    fun `a failure after the owner started ends that owner and removes its record once both exits are confirmed`() {
        val owner = owner(100)
        table.unreadable += 100

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(owner.inputClosed)
        assertTrue(owner.ended)
        assertTrue(records().isEmpty())
        assertTrue(guest.runs.listDirectoryEntries().isEmpty())
    }

    @Test
    fun `a failure after the owner started keeps its record while a VM it may have started remains`() {
        val owner = object : FakeOwner(100, table, hello = false) {
            override fun kill() {
                table.put(vm(300))
                super.kill()
            }
        }
        owners += owner
        table.owners[100] = owner
        table.unreadable += 100

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(owner.ended)
        val left = assertIs<GuestRun>(record())
        assertNull(left.owner)
        assertTrue(guest.runs.resolve(left.directory).exists())
    }

    @Test
    fun `a start after a crash refuses while the earlier run's VM is running`() {
        val vm = vm(200).also(table::put)
        val run = earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), vm, scratch = true)
        val directory = guest.runs.resolve(run.directory)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
        assertTrue(directory.exists())
        assertEquals(vm, record()?.vm)

        table.remove(vm.pid)
        launcher().start()
        assertFalse(directory.exists())
        assertEquals(1, spawned.size)
        assertEquals(listOf(101L), records().map { it.owner?.pid })
    }

    @Test
    fun `a surviving owner from an earlier run is ended before its VM is checked`() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand).also(table::put)
        table.killRemoves = true
        earlier(earlier)
        owner(101)

        launcher().start()

        assertEquals(listOf(earlier), table.killed)
        assertEquals(1, spawned.size)
    }

    @Test
    fun `an owner whose process ID now names another process is never ended`() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand)
        table.put(earlier.copy(start = now.minusSeconds(5), command = "/usr/bin/true"))
        earlier(earlier)
        owner(101)

        launcher().start()

        assertTrue(table.killed.isEmpty())
    }

    @Test
    fun `a record naming a live VZ process as its owner never signals that process`() {
        val service = vm(300, now.minusSeconds(30)).also(table::put)
        earlier(owner = service)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(table.killed.isEmpty())
        assertTrue(spawned.isEmpty())
        assertEquals(service, record()?.owner)
    }

    @Test
    fun `a recorded owner whose process now runs another executable at the same start is neither ended nor counted gone`() {
        val recorded = ProcessFacts(100, now.minusSeconds(60), ownerCommand)
        table.put(recorded.copy(command = "/usr/bin/true"))
        earlier(recorded)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(table.killed.isEmpty())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a recorded owner that cannot be read refuses`() {
        val recorded = ProcessFacts(100, now.minusSeconds(60), ownerCommand).also(table::put)
        table.unreadable += recorded.pid
        earlier(recorded)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(table.killed.isEmpty())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a record whose VM is not the VZ service is refused`() {
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), ProcessFacts(200, now.minusSeconds(59), "/usr/bin/true"))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a record whose VM started before its owner is refused`() {
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), vm(200, now.minusSeconds(61)))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `an unnamed VM from an earlier run refuses every start until it is gone`() {
        table.put(bystander)
        val unnamed = vm(300, now.minusSeconds(59)).also(table::put)
        earlier(vmsBefore = setOf(bystander.id))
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
        earlier()
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `recovery while the process table cannot be read whole refuses`() {
        earlier()
        table.incomplete = true
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `recovery confirmed only after its deadline refuses`() {
        val time = TestTimeSource()
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), vm(200, now.minusSeconds(59)))
        table.onRead = { time += 10.seconds }
        owner(101)

        assertFailsWith<IOException> { launcher(time = time).start() }
        assertTrue(spawned.isEmpty())
        assertEquals(1, records().size)
    }

    @Test
    fun `recovery with a clock behind the earlier run refuses`() {
        earlier()
        owner(101)

        assertFailsWith<IOException> { launcher(clock = { now.minusSeconds(120) }).start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a record that cannot be read refuses`() {
        guest.state.resolve("$EARLIER.record").writeText("version=2\ndirectory=../elsewhere\nbegan=0\nownersBefore=\nvmsBefore=\n")
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `scratch that cannot be removed refuses`() {
        val run = earlier(scratch = true)
        val directory = guest.runs.resolve(run.directory)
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
    fun `scratch that belongs to no recorded run is refused and kept`() {
        val stray = guest.runs.createDirectories().resolve(EARLIER).createDirectories().resolve("scratch.img").also { it.writeText("earlier") }
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(stray.exists())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a link in place of the runs folder is refused and nothing behind it is removed`() {
        val elsewhere = folder.resolve("elsewhere").createDirectories()
        val kept = elsewhere.resolve(EARLIER).createDirectories().resolve("scratch.img").also { it.writeText("kept") }
        Files.createSymbolicLink(guest.runs, elsewhere)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(kept.exists())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a link in a run's scratch directory is refused and its target kept`() {
        val run = earlier()
        val victim = folder.resolve("victim").also { it.writeText("kept") }
        val directory = GuestLedger(guest.state).createScratch(run)
        Files.createSymbolicLink(directory.resolve("scratch.img"), victim)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertEquals("kept", victim.readText())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a link in the state folder is refused`() {
        val victim = folder.resolve("victim").also { it.writeText("kept") }
        Files.createSymbolicLink(guest.state.resolve("run.json.partial"), victim)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertEquals("kept", victim.readText())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a record is never written through a link`() {
        val victim = folder.resolve("victim").also { it.writeText("kept") }
        val run = GuestRun(EARLIER, now, emptySet(), emptySet())
        Files.createSymbolicLink(guest.state.resolve("$EARLIER.record.partial"), victim)

        assertFailsWith<IOException> { GuestLedger(guest.state).create(run) }
        assertEquals("kept", victim.readText())
        assertFalse(guest.state.resolve("$EARLIER.record").exists())
    }

    @Test
    fun `a state folder others can write is refused`() {
        Files.setPosixFilePermissions(guest.state, PosixFilePermissions.fromString("rwxrwxrwx"))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `a state folder reached through a link that changes after the first start is refused`() {
        val link = folder.resolve("state-link")
        Files.createSymbolicLink(link, guest.state)
        val linked = MacGuest(guest.owner, guest.kernel, guest.root, link)
        val launcher = MacGuestLauncher(linked, setOf("26.5.2"), table, ::spawn, limits, "26.5.2", "aarch64", { now })
        owner(101)
        launcher.start().killTree()

        val elsewhere = folder.resolve("elsewhere").createDirectories()
        Files.delete(link)
        Files.createSymbolicLink(link, elsewhere)
        owner(102)
        assertFailsWith<IOException> { launcher.start() }
        assertEquals(1, spawned.size)
    }

    @Test
    fun `an unexpected entry in the state folder is refused`() {
        guest.state.resolve("notes").writeText("?")
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun `an unverified host never starts an owner`() {
        owner(101)

        assertFailsWith<IOException> { launcher(host = "26.6").start() }
        assertFailsWith<IOException> { launcher(architecture = "x86_64").start() }
        assertTrue(spawned.isEmpty())
        assertTrue(guest.state.listDirectoryEntries().none { it.name.endsWith(".record") })
    }

    @Test
    fun `a restarted supervisor refuses sources until an unconfirmed VM is gone`() = runBlocking {
        val vm = vm(200)
        val owner = owner(100, hello = true, vm = vm)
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
        val secondVm = vm(201, now.plusMillis(40))
        val next = owner(101, hello = true, vm = secondVm)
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

    private companion object {
        const val EARLIER = "run-00000000-0000-0000-0000-000000000001"
    }

    private class FakeTable : ProcessTable {
        private val processes = ConcurrentHashMap<Long, ProcessFacts>()
        val killed = CopyOnWriteArrayList<ProcessFacts>()
        val owners = ConcurrentHashMap<Long, FakeOwner>()

        /** Processes that are there but whose executable the table does not show. */
        val unreadable: MutableSet<Long> = ConcurrentHashMap.newKeySet()

        /** Whether a read of the whole table finds a process without a start time. */
        @Volatile
        var incomplete = false

        /** Runs on every read of the table, as the time a read takes. */
        @Volatile
        var onRead: () -> Unit = {}

        @Volatile
        var killRemoves = false

        fun put(facts: ProcessFacts) {
            processes[facts.pid] = facts
        }

        fun remove(pid: Long) {
            processes.remove(pid)
            unreadable.remove(pid)
        }

        override fun observe(pid: Long): Observation {
            onRead()
            val facts = processes[pid] ?: return Observation.Absent
            return if (pid in unreadable) Observation.Unreadable else Observation.Running(facts)
        }

        override fun running(command: String): Inventory? {
            onRead()
            if (incomplete) return null
            val (hidden, shown) = processes.values.partition { it.pid in unreadable }
            return Inventory(shown.filter { it.command == command }.map { it.id }.toSet(), hidden.map { it.id }.toSet())
        }

        override fun kill(process: ProcessFacts) {
            killed += process
            if (killRemoves && processes.remove(process.pid, process)) owners[process.pid]?.exit()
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
    private open class FakeOwner(override val pid: Long, private val table: FakeTable, hello: Boolean) : OwnerProcess {
        private val guest = QueueStream()
        private val lines = QueueStream()
        private val exited = CountDownLatch(1)

        @Volatile
        var inputClosed = false

        val ended: Boolean get() = exited.count == 0L

        override val input: InputStream = guest
        override val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) = Unit

            override fun close() {
                inputClosed = true
            }
        }
        override val reports: InputStream = lines

        init {
            if (hello) guest.add(ByteArrayOutputStream().also { HelperFrameWriter(it).write(HelperFrame(HelperFrameType.Hello, 0)) }.toByteArray())
        }

        fun guestSays(vararg bytes: Int) = guest.add(ByteArray(bytes.size) { bytes[it].toByte() })

        fun report(line: String) = lines.add((line + "\n").encodeToByteArray())

        fun exit() {
            if (exited.count == 0L) return
            table.remove(pid)
            lines.end()
            guest.end()
            exited.countDown()
        }

        override fun kill() = exit()

        override fun waitFor(timeout: Duration) = exited.await(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
}
