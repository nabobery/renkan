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
import kotlin.time.TimeMark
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
        ledger: GuestLedger = GuestLedger(guest.state),
    ) = MacGuestLauncher(guest, verified, table, ::spawn, limits, host, architecture, clock, time, ledger)

    /** The ledger, with each lock taking [lockTakes], each read of its records [readTakes] and each removal [removeTakes] of [time]. */
    private inner class SlowLedger(private val time: TestTimeSource) : GuestLedger(guest.state) {
        @Volatile
        var lockTakes = Duration.ZERO

        @Volatile
        var readTakes = Duration.ZERO

        @Volatile
        var removeTakes = Duration.ZERO

        override fun <T> locked(deadline: TimeMark, block: () -> T): T {
            time += lockTakes
            return super.locked(deadline, block)
        }

        override fun records(): List<GuestRun> = super.records().also { time += readTakes }

        override fun remove(run: GuestRun) {
            super.remove(run)
            time += removeTakes
        }
    }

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
    fun theGuestsStreamStaysShutUntilTheOwnerNamesItsVm() {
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
    fun aWallClockFinerThanTheRecordsMillisecondsStillLetsTheOwnerBeTakenOn() {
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
    fun anOwnerThatCannotNameItsVmNeverOpensTheStream() {
        val owner = owner(100)
        val process = launcher().start()
        owner.guestSays(7)
        val read = readAsync(process)
        owner.report("""{"event":"attribution-failed","reason":"peer is not the VZ service"}""")

        assertIs<IOException>(read.failure())
        assertNull(record()?.vm)
    }

    @Test
    fun anOwnerThatEndsWithoutNamingItsVmNeverOpensTheStream() {
        val owner = owner(100)
        val process = launcher().start()
        val read = readAsync(process)
        owner.exit()

        assertIs<IOException>(read.failure())
    }

    @Test
    fun aNamedProcessThatIsNotTheVzServiceIsRefused() {
        val owner = owner(100)
        val process = launcher().start()
        val impostor = ProcessFacts(200, now.plusMillis(12), "/usr/bin/true").also(table::put)
        val read = readAsync(process)
        owner.report(attributed(impostor))

        assertIs<IOException>(read.failure())
    }

    @Test
    fun aNamedVmThatWasThereBeforeTheRunIsRefused() {
        val owner = owner(100)
        table.put(bystander)
        val process = launcher().start()
        val read = readAsync(process)
        owner.report(attributed(bystander))

        assertIs<IOException>(read.failure())
    }

    @Test
    fun aNamedVmWhoseStartTimeDiffersFromTheOwnersReportIsRefused() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200)
        table.put(vm.copy(start = vm.start.plusMillis(1)))
        val read = readAsync(process)
        owner.report(attributed(vm))

        assertIs<IOException>(read.failure())
    }

    @Test
    fun aReportWithoutTheVmsPidVersionIsRefused() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200).also(table::put)
        owner.guestSays(7)
        val read = readAsync(process)
        owner.report("""{"event":"attributed","vm":${vm.pid},"vmStartSec":${vm.start.epochSecond},"vmStartUsec":${vm.start.nano / 1000}}""")

        assertIs<IOException>(read.failure())
    }

    @Test
    fun exitIsConfirmedOnlyOnceTheOwnerAndItsNamedVmAreBothGone() {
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
    fun anOwnerStillRunningLeavesItsExitUnconfirmed() {
        owner(100)
        val process = launcher().start()
        // The fake owner ends only when killed or told to, so the wait runs out.
        assertFalse(process.awaitExit(100.milliseconds))
    }

    @Test
    fun aReusedProcessIdCountsAsTheNamedVmGone() {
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
    fun aNamedVmThatCannotBeReadKeepsTheExitUnconfirmed() {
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
    fun beforeItsVmIsNamedAVzServiceThatWasNotThereBeforeTheRunKeepsTheExitUnconfirmed() {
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
    fun aVmThatReadsAsOlderThanTheRunAfterABackwardClockStepKeepsTheExitUnconfirmed() {
        owner(100)
        val process = launcher().start()
        table.put(vm(300, now.minusSeconds(30)))

        process.killTree()
        // The VM may be the run's own, so no confirmation can come before the timeout.
        assertFalse(process.awaitExit(200.milliseconds))
    }

    @Test
    fun beforeItsVmIsNamedANewProcessTheTableCannotReadKeepsTheExitUnconfirmed() {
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
    fun beforeItsVmIsNamedAnIncompleteProcessTableKeepsTheExitUnconfirmed() {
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
    fun beforeItsVmIsNamedAClockThatSteppedDuringTheRunKeepsTheExitUnconfirmed() {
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
    fun anExitConfirmedOnlyAfterItsDeadlineIsNotReported() {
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
    fun anExitWhoseLedgerLockIsTakenAfterItsDeadlineIsNotReported() {
        val time = TestTimeSource()
        val ledger = SlowLedger(time)
        val owner = owner(100)
        val process = launcher(time = time, ledger = ledger).start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        assertEquals(1, process.input.read())
        table.remove(vm.pid)
        ledger.lockTakes = 1.seconds

        process.killTree()
        assertFalse(process.awaitExit(500.milliseconds))
        assertEquals(vm, record()?.vm)
    }

    @Test
    fun anExitWhoseCleanupFinishesAfterItsDeadlineIsNotReported() {
        val time = TestTimeSource()
        val ledger = SlowLedger(time)
        val owner = owner(100)
        val process = launcher(time = time, ledger = ledger).start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        assertEquals(1, process.input.read())
        table.remove(vm.pid)
        ledger.removeTakes = 1.seconds

        process.killTree()
        assertFalse(process.awaitExit(500.milliseconds))
    }

    @Test
    fun anExitWhoseScratchCannotBeCheckedStaysUnconfirmedAndKeepsItsRecord() {
        val owner = owner(100)
        val process = launcher().start()
        val vm = vm(200).also(table::put)
        owner.report(attributed(vm))
        owner.guestSays(1)
        assertEquals(1, process.input.read())
        table.remove(vm.pid)

        process.killTree()
        // Nobody can look inside the runs folder, so whether the run's scratch directory is gone cannot be told.
        Files.setPosixFilePermissions(guest.runs, PosixFilePermissions.fromString("---------"))
        try {
            assertFalse(process.awaitExit(1.seconds))
            assertTrue(guest.state.listDirectoryEntries().any { it.name.endsWith(".record") })
        } finally {
            Files.setPosixFilePermissions(guest.runs, PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(vm, record()?.vm)

        assertTrue(process.awaitExit(1.seconds))
        assertNull(record())
    }

    @Test
    fun aFinishedRunLeavesAnotherRunsRecordInPlace() {
        val firstOwner = owner(100)
        val first = launcher().start()
        // The first owner ends on its own, as it does once its parent is gone, before its run confirms the exit.
        firstOwner.exit()
        owner(101)
        launcher().start()

        assertTrue(first.awaitExit(1.seconds))
        assertEquals(listOf(101L), records().map { it.owner?.pid })
    }

    @Test
    fun aStartWaitsWhileAnotherProcessHoldsTheLedger() {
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
    fun aFailureAfterTheOwnerStartedEndsThatOwnerAndRemovesItsRecordOnceBothExitsAreConfirmed() {
        val owner = owner(100)
        table.unreadable += 100

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(owner.inputClosed)
        assertTrue(owner.ended)
        assertTrue(records().isEmpty())
        assertTrue(guest.runs.listDirectoryEntries().isEmpty())
    }

    @Test
    fun aFailureAfterTheOwnerStartedKeepsItsRecordWhileAVmItMayHaveStartedRemains() {
        val owner = object : FakeOwner(100, table, hello = false) {
            override fun kill() {
                table.put(vm(300))
                super.kill()
            }
        }
        owners += owner
        table.unreadable += 100

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(owner.ended)
        val left = assertIs<GuestRun>(record())
        assertNull(left.owner)
        assertTrue(guest.runs.resolve(left.directory).exists())
    }

    @Test
    fun aStartAfterACrashRefusesWhileTheEarlierRunsVmIsRunning() {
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
    fun anEarlierOwnerThatEndsOnItsOwnDuringRecoveryLetsTheStartProceedUnsignalled() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand).also(table::put)
        earlier(earlier)
        var reads = 0
        // The owner notices that its parent is gone and ends while recovery waits for it.
        table.onRead = { if (++reads == 3) table.remove(earlier.pid) }
        owner(101)

        launcher().start()

        assertEquals(1, spawned.size)
        assertEquals(listOf(101L), records().map { it.owner?.pid })
    }

    @Test
    fun anEarlierOwnerThatOutlivesItsParentMakesRecoveryRefuseAndKeepsItsRecord() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand).also(table::put)
        val run = earlier(earlier, scratch = true)
        owner(101)

        // Something else holds the owner's input open, so it runs on after its parent died.
        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
        assertEquals(run, record())
        assertTrue(guest.runs.resolve(run.directory).resolve("scratch.img").exists())
    }

    @Test
    fun anOwnerWhoseProcessIdNowNamesAnotherProcessCountsAsGone() {
        val earlier = ProcessFacts(100, now.minusSeconds(60), ownerCommand)
        table.put(earlier.copy(start = now.minusSeconds(5), command = "/usr/bin/true"))
        earlier(earlier)
        owner(101)

        launcher().start()

        assertEquals(1, spawned.size)
    }

    @Test
    fun aRecordNamingALiveVzProcessAsItsOwnerNeverSignalsThatProcess() {
        val service = vm(300, now.minusSeconds(30)).also(table::put)
        earlier(owner = service)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
        assertEquals(service, record()?.owner)
    }

    @Test
    fun aRecordedOwnerWhoseProcessNowRunsAnotherExecutableAtTheSameStartIsNeitherEndedNorCountedGone() {
        val recorded = ProcessFacts(100, now.minusSeconds(60), ownerCommand)
        table.put(recorded.copy(command = "/usr/bin/true"))
        earlier(recorded)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aRecordedOwnerThatCannotBeReadRefuses() {
        val recorded = ProcessFacts(100, now.minusSeconds(60), ownerCommand).also(table::put)
        table.unreadable += recorded.pid
        earlier(recorded)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aRecordWhoseVmIsNotTheVzServiceIsRefused() {
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), ProcessFacts(200, now.minusSeconds(59), "/usr/bin/true"))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aRecordWhoseVmStartedBeforeItsOwnerIsRefused() {
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), vm(200, now.minusSeconds(61)))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun anUnnamedVmFromAnEarlierRunRefusesEveryStartUntilItIsGone() {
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
    fun anEarlierOwnerThatWasNeverRecordedRefusesWhileAnOwnerMayStillRun() {
        table.put(ProcessFacts(100, now.minusSeconds(59), ownerCommand))
        earlier()
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun recoveryWhileTheProcessTableCannotBeReadWholeRefuses() {
        earlier()
        table.incomplete = true
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun recoveryConfirmedOnlyAfterItsDeadlineRefuses() {
        val time = TestTimeSource()
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), vm(200, now.minusSeconds(59)))
        table.onRead = { time += 10.seconds }
        owner(101)

        assertFailsWith<IOException> { launcher(time = time).start() }
        assertTrue(spawned.isEmpty())
        assertEquals(1, records().size)
    }

    @Test
    fun aLedgerLockTakenAfterTheStartsDeadlineRefuses() {
        val time = TestTimeSource()
        owner(101)

        assertFailsWith<IOException> { launcher(time = time, ledger = SlowLedger(time).apply { lockTakes = 1.seconds }).start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun anEmptyLedgerReadAfterTheStartsDeadlineRefuses() {
        val time = TestTimeSource()
        owner(101)

        assertFailsWith<IOException> { launcher(time = time, ledger = SlowLedger(time).apply { readTakes = 1.seconds }).start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun recoveryCountsTheTimeTheLockTookAgainstItsBudget() {
        val time = TestTimeSource()
        val earlierVm = vm(200, now.minusSeconds(59)).also(table::put)
        earlier(ProcessFacts(100, now.minusSeconds(60), ownerCommand), earlierVm)
        val began = time.markNow()
        // The lock takes 200 ms of the 300 ms budget, and the earlier VM ends 400 ms into the start.
        table.onRead = {
            time += 10.milliseconds
            if (began.elapsedNow() >= 400.milliseconds) table.remove(earlierVm.pid)
        }
        owner(101)

        assertFailsWith<IOException> { launcher(time = time, ledger = SlowLedger(time).apply { lockTakes = 200.milliseconds }).start() }
        assertTrue(spawned.isEmpty())
        assertEquals(1, records().size)
    }

    @Test
    fun recoveryWithAClockBehindTheEarlierRunRefuses() {
        earlier()
        owner(101)

        assertFailsWith<IOException> { launcher(clock = { now.minusSeconds(120) }).start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aRecordThatCannotBeReadRefuses() {
        guest.state.resolve("$EARLIER.record").writeText("version=2\ndirectory=../elsewhere\nbegan=0\nownersBefore=\nvmsBefore=\n")
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aRecordOfAnOwnerAtANonAsciiPathReadsBackWhole() {
        val owner = ProcessFacts(100, now.minusSeconds(60), "/Users/Zoë/Applications/Renkan 漫画.app/Contents/Helpers/renkan-vm-owner")
        val run = GuestRun(EARLIER, now.minusSeconds(60), emptySet(), emptySet(), owner)
        GuestLedger(guest.state).create(run)

        assertEquals(listOf(run), records())
    }

    @Test
    fun aRecordWithAMalformedEscapeRefusesAsAnUnreadableRecord() {
        guest.state.resolve("$EARLIER.record").writeText("version=2\ndirectory=$EARLIER\nbegan=0\nownersBefore=\nvmsBefore=\nowner.command=\\uZZZZ\n")
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun scratchThatCannotBeRemovedRefuses() {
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
    fun scratchThatBelongsToNoRecordedRunIsRefusedAndKept() {
        val stray = guest.runs.createDirectories().resolve(EARLIER).createDirectories().resolve("scratch.img").also { it.writeText("earlier") }
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(stray.exists())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aLinkInPlaceOfTheRunsFolderIsRefusedAndNothingBehindItIsRemoved() {
        val elsewhere = folder.resolve("elsewhere").createDirectories()
        val kept = elsewhere.resolve(EARLIER).createDirectories().resolve("scratch.img").also { it.writeText("kept") }
        Files.createSymbolicLink(guest.runs, elsewhere)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(kept.exists())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aLinkInARunsScratchDirectoryIsRefusedAndItsTargetKept() {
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
    fun aLinkInTheStateFolderIsRefused() {
        val victim = folder.resolve("victim").also { it.writeText("kept") }
        Files.createSymbolicLink(guest.state.resolve("run.json.partial"), victim)
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertEquals("kept", victim.readText())
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aRecordIsNeverWrittenThroughALink() {
        val victim = folder.resolve("victim").also { it.writeText("kept") }
        val run = GuestRun(EARLIER, now, emptySet(), emptySet())
        Files.createSymbolicLink(guest.state.resolve("$EARLIER.record.partial"), victim)

        assertFailsWith<IOException> { GuestLedger(guest.state).create(run) }
        assertEquals("kept", victim.readText())
        assertFalse(guest.state.resolve("$EARLIER.record").exists())
    }

    @Test
    fun aStateFolderOthersCanWriteIsRefused() {
        Files.setPosixFilePermissions(guest.state, PosixFilePermissions.fromString("rwxrwxrwx"))
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun aStateFolderReachedThroughALinkThatChangesAfterTheFirstStartIsRefused() {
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
    fun anUnexpectedEntryInTheStateFolderIsRefused() {
        guest.state.resolve("notes").writeText("?")
        owner(101)

        assertFailsWith<IOException> { launcher().start() }
        assertTrue(spawned.isEmpty())
    }

    @Test
    fun anUnverifiedHostNeverStartsAnOwner() {
        owner(101)

        assertFailsWith<IOException> { launcher(host = "26.6").start() }
        assertFailsWith<IOException> { launcher(architecture = "x86_64").start() }
        assertTrue(spawned.isEmpty())
        assertTrue(guest.state.listDirectoryEntries().none { it.name.endsWith(".record") })
    }

    @Test
    fun aRestartedSupervisorRefusesSourcesUntilAnUnconfirmedVmIsGone() = runBlocking {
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
    fun ownerReportsAreReadOnlyAsFlatObjects() {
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

        /** Processes that are there but whose executable the table does not show. */
        val unreadable: MutableSet<Long> = ConcurrentHashMap.newKeySet()

        /** Whether a read of the whole table finds a process without a start time. */
        @Volatile
        var incomplete = false

        /** Runs on every read of the table, as the time a read takes. */
        @Volatile
        var onRead: () -> Unit = {}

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
