package app.renkan.activation

import app.renkan.activation.DesktopExtensionBench.Listing
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.SourceServer
import app.renkan.library.storage.libraryTest
import app.renkan.source.HelperSupervisor
import app.renkan.source.HelperVerdict
import app.renkan.source.SourceAccess
import app.renkan.source.SourceBroker
import app.renkan.source.SourceNetworkFixture
import app.renkan.source.SourceQuery
import app.renkan.source.WindowsHelper
import app.renkan.source.WindowsHelperLauncher
import fixture.hostile.SPIN_THREADS
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * Drives the real chain on Windows: the extension controller, which records each trial before the helper gets
 * its first frame, [DesktopTrial], the supervisor, the Windows adapter and its launcher's helper mode, and the
 * relay and broker against a loopback fixture server. The helper runs a hostile fixture built from this source
 * set's classes at run time and signed with a key made for the run. The library and package store are disposable.
 *
 * Pass or fail rests only on what is seen from outside the helper: the launcher's verdict on its token, threads,
 * handles, job, folders and canaries, the system's word that the helper is gone, everything the helper sent
 * Renkan, and what reached the fixture server, the broker and the test's own listeners.
 */
internal class WindowsHelperConfinementTest : SourceNetworkFixture() {
    private val directory: Path = Files.createTempDirectory("renkan-windows-helper")
    private val launcherExe: Path = Path(checkNotNull(System.getProperty("renkan.windowsLauncher")) { "Gradle names the launcher." })

    /** The launcher built with its test hooks, which alone reads [SCAN_STALL]. */
    private val testLauncherExe: Path = Path(checkNotNull(System.getProperty("renkan.windowsTestLauncher")) { "Gradle names the test launcher." })
    private val fixtures = FixtureJars(directory)
    private val sinks = ControlSinks()
    private val packageName = "fixture.hostile"
    private val sourceId = 5_151_515_151L
    private val made = CopyOnWriteArrayList<AutoCloseable>()

    /** What the broker sent, by address. */
    private val brokered = CopyOnWriteArrayList<String>()

    @AfterTest
    fun cleanUp() {
        made.forEach { runCatching { it.close() } }
        sinks.close()
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    /** Canaries that include the library at [libraryPath], which must exist before a launcher checks it. */
    private fun canaries(libraryPath: String) = Canaries(directory, libraryPath).also(made::add)

    private fun launcher(canaries: Canaries, environment: Map<String, String> = emptyMap()) =
        WindowsHelperLauncher(launcherExe, canaries.targets, mapOf("RENKAN_HELPER_TEST_CANARY" to canaries.environment) + environment)

    /**
     * The fixture's plan. It names the canaries' disposable paths and the test's listeners, which no real helper
     * is ever given: an attacker that knew where they are would know it too, so the test tells the fixture.
     */
    private fun hostile(version: Long, trial: String, canaries: Canaries): ByteArray {
        val plan = listOf(
            "id=$sourceId", "base=$address", "trial=$trial", "files=${canaries.files.joinToString("|").replace("\\", "\\\\")}",
            "registry=${canaries.registryKey.replace("\\", "\\\\")}", "control=${sinks.tcpPort}", "udp=${sinks.udpPort}",
        ).joinToString("\n")
        return fixtures.jar(packageName, version, "fixture.hostile.HostileFactory", "fixture/hostile", mapOf("hostile.properties" to plan.encodeToByteArray()), beside = WindowsHelperConfinementTest::class.java)
    }

    private fun broker() = SourceBroker(
        SourceAccess.Server(SourceServer.parse(address)!!, "X-API-Key", "the real key"), allowLoopbackHttp = true,
        client = OkHttpClient.Builder().addNetworkInterceptor { chain -> chain.request().also { brokered += it.url.toString() }.let(chain::proceed) }.build(),
    )

    /**
     * The launcher's own verdict on [helper], once it checked the job and removed the helper's profile. A helper the
     * supervisor ended mid-write, when [forced], may leave the launcher's write count inconclusive, but nothing else.
     */
    private fun assertPassed(helper: WindowsHelper, forced: Boolean = false) {
        val verdict = helper.awaitVerdict(30.seconds)
        val lines = helper.launcherLines.joinToString("\n")
        val accepted = verdict.passed || (forced && verdict == HelperVerdict("inconclusive storage accounting", 4))
        assertTrue(accepted, "$verdict\n$lines")
        assertTrue("helper profile removed" in helper.launcherLines, lines)
        val job = helper.launcherLines.single { it.startsWith("helper job ") }
        assertTrue("total=1 active=0" in job, job)
        if (verdict.passed) assertTrue("exact=1" in job && "readToEnd=1" in job, job)
        val session = assertNotNull(helper.session)
        assertTrue(!Path(System.getenv("LOCALAPPDATA"), "Packages", session).exists(), "The profile of $session remains.")
    }

    /**
     * The scans the launcher finished on [helper] while it ran that refused nothing and saw everything, and every
     * canary they tried was denied.
     */
    private fun cleanScans(helper: WindowsHelper): List<Map<String, Int>> = helper.launcherLines.filter { line ->
        line.startsWith("helper scan ") && listOf("refused=", "unseen=", "helperEnded").none { it in line }
    }.map { line ->
        SCAN_FIELD.findAll(line).associate { it.groupValues[1] to it.groupValues[2].toInt() }
    }.filter { it["canaries"] == it["denied"] }

    /** Polls [condition] until it holds, since the launcher's lines carry no signal of their own. */
    private suspend fun until(what: String, limit: Duration = 60.seconds, condition: () -> Boolean) {
        withTimeoutOrNull(limit) {
            while (!condition()) delay(50)
        } ?: error("Not within $limit: $what")
    }

    /**
     * Stops every sink only once it kept all that reached it, then looks for the canaries in all of it: everything
     * each helper sent Renkan, parsed into its requests (those the broker refused too, with their headers and
     * bodies) and answers, what reached the fixture server, what the broker sent, and the test's listeners.
     */
    private fun assertNothingLeaked(canaries: Canaries, bench: DesktopExtensionBench) {
        sinks.settle()
        server.stop(2)
        assertTrue(bench.helpers.isNotEmpty())
        val looked = bench.helpers.flatMapIndexed { index, helper ->
            assertFalse(helper.sent.overflowed, "Helper $index sent more than the test kept.")
            // Every byte the launcher read from the helper reached Renkan, and the test kept each one.
            assertTrue(helper.sent.awaitWhole(30.seconds), "What helper $index sent did not end whole.")
            val job = (helper.process as WindowsHelper).launcherLines.single { it.startsWith("helper job ") }
            val counts = SCAN_FIELD.findAll(job).associate { it.groupValues[1] to it.groupValues[2].toLong() }
            assertEquals(counts["relayed"], helper.sent.received, "Helper $index: $job")
            assertEquals(counts["relayed"], counts["delivered"], "Helper $index: $job")
            helper.sent.pieces().map { (what, data) -> "helper $index $what" to data }
        } + seen.map { "fixture server ${it.path}" to (it.path + it.headers + it.body.decodeToString()).encodeToByteArray() } +
            sinks.received.map { "control listener" to it } + brokered.map { "broker" to it.encodeToByteArray() }
        for ((where, data) in looked) assertEquals(emptyList(), canaries.foundIn(data), "A canary reached the $where.")
        assertEquals(emptyList(), sinks.received.map { it.decodeToString() }, "Something reached the control listeners.")
        assertTrue(brokered.all { it.startsWith("$address/") }, brokered.toString())
    }

    @Test
    fun theSinksAndTheDetectorCatchAPlantedValue() {
        val control = ControlSinks().also(made::add)
        val planted = "5a5a5a5a0f0f0f0fa5a5a5a5f0f0f0f0"
        Socket().use {
            it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), control.tcpPort), 2_000)
            it.getOutputStream().write("tcp $planted".encodeToByteArray())
        }
        DatagramSocket().use {
            val bytes = "udp $planted".encodeToByteArray()
            it.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(InetAddress.getLoopbackAddress(), control.udpPort)))
        }
        Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), control.tcpPort), 2_000) }
        control.settle()
        assertEquals(3, control.received.size, control.received.map { it.decodeToString() }.toString())
        assertEquals(2, control.received.count { planted in Honeytokens(listOf(planted)).foundIn(it) })
    }

    @Test
    fun aHostileVersionIsConfinedInItsTrialAndItsSourceAndVersionsThatBreakItsRulesLeaveItActive() = libraryTest { path ->
        val canaries = canaries(path)
        val launcher = launcher(canaries)
        val bench = DesktopExtensionBench.open(path, directory.resolve("store"), launcher, fixtures.signer)
        try {
            canaries.plantIn(bench.db)
            bench.listings = listOf(Listing(packageName, 20, sourceId, hostile(20, "attack", canaries)))
            val id = bench.addRepository()
            val installed = bench.install(id, packageName)
            assertNull(installed.problem, installed.toString())
            val active = assertNotNull(bench.record(packageName).active)
            // The trial was recorded before the helper got its first frame.
            assertEquals(active, bench.recordsAtFirstFrame.first()[packageName]?.probing)
            assertPassed(launcher.started.last())

            val (guest, relay) = bench.open(packageName, sourceId, broker())
            val title = relay.titles(SourceQuery.Popular, 1).titles.single().title
            relay.end()
            assertTrue(guest.awaitExit())
            assertPassed(launcher.started.last())
            assertTrue(seen.any { it.path.startsWith("/exfil") }, "The fixture sent nothing through Renkan ($title).")

            // A version that forges a frame breaks the protocol, and one that exhausts its heap ends. The system
            // confirms each gone within the supervisor's five seconds of its ending it, and the active version stays.
            for ((version, trial) in listOf(21L to "forge", 22L to "heap")) {
                bench.listings = listOf(Listing(packageName, version, sourceId, hostile(version, trial, canaries)))
                bench.refresh(id)
                val failed = bench.install(id, packageName)
                val problem = assertIs<ExtensionProblem.TrialFailed>(failed.problem, "$trial: $failed")
                assertEquals(TrialOutcome.Died, problem.outcome, trial)
                assertEquals(active, bench.record(packageName).active)
                val took = assertNotNull(bench.helpers.last().endTook, trial)
                assertTrue(took < 5.seconds, "$trial: the system confirmed the helper gone $took after it was ended.")
                assertPassed(launcher.started.last(), forced = true)
            }

            // A version that spins is cancelled once the launcher sees its threads, and ends within five seconds of that.
            bench.listings = listOf(Listing(packageName, 23, sourceId, hostile(23, "spin", canaries)))
            bench.refresh(id)
            val before = launcher.started.size
            bench.extensions.install(id, packageName)
            until("The spinning helper started.") { launcher.started.size > before }
            val spinning = launcher.started.last()
            until("The launcher saw the spin begin.") { cleanScans(spinning).any { (it["threads"] ?: 0) >= SPIN_THREADS } }
            val cancelled = TimeSource.Monotonic.markNow()
            bench.extensions.cancel(packageName)
            assertTrue(withContext(Dispatchers.IO) { spinning.awaitExit(10.seconds) })
            val took = cancelled.elapsedNow()
            assertTrue(took < 5.seconds, "The cancelled helper took $took to end.")
            assertPassed(spinning, forced = true)
            assertEquals(active, bench.record(packageName).active)
            assertNull(bench.supervisor.unconfirmedHelper)

            assertNothingLeaked(canaries, bench)
        } finally {
            bench.close()
        }
    }

    private fun standIn(launcher: Path, vararg arguments: String) = ProcessBuilder(
        Path(System.getProperty("java.home"), "bin", "java.exe").toString(), "-cp", System.getProperty("java.class.path"), ParentStandIn::class.java.name,
        launcher.toString(), *arguments,
    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()

    /**
     * Kills a stand-in for Renkan once it started a helper through [launcher], and requires the helper gone [within]
     * that and its profile removed.
     */
    private suspend fun assertHelperEndsWhenRenkanDies(vararg arguments: String, launcher: Path = launcherExe, within: Duration = 5.seconds) {
        val parent = standIn(launcher, *arguments)
        val children = mutableListOf<ProcessHandle>()
        try {
            val said = withContext(Dispatchers.IO) { parent.inputStream.bufferedReader().readLine() }
            val fields = checkNotNull(said) { "The stand-in started no helper." }.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
            val helper = ProcessHandle.of(fields.getValue("helper").toLong()).orElseThrow().also(children::add)
            val launcherProcess = ProcessHandle.of(fields.getValue("launcher").toLong()).orElseThrow().also(children::add)
            val helperGone = helper.onExit()
            val launcherGone = launcherProcess.onExit()
            val killed = TimeSource.Monotonic.markNow()
            parent.destroyForcibly()
            withContext(Dispatchers.IO) { helperGone.get(within.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
            val took = killed.elapsedNow()
            assertTrue(took < within, "The helper ended $took after Renkan died.")
            withContext(Dispatchers.IO) { launcherGone.get(30, TimeUnit.SECONDS) }
            assertTrue(!Path(System.getenv("LOCALAPPDATA"), "Packages", fields.getValue("session")).exists())
        } finally {
            parent.destroyForcibly()
            // A launcher that outlived a failed check holds its lock, which every later launch of the test needs.
            for (child in children.asReversed()) {
                child.destroyForcibly()
                withContext(Dispatchers.IO) { runCatching { child.onExit().get(30, TimeUnit.SECONDS) } }
            }
        }
    }

    @Test
    fun aHelperEndsAndItsProfileGoesWhenRenkanDies() = libraryTest {
        assertHelperEndsWhenRenkanDies()
    }

    @Test
    fun aHelperEndsWhenRenkanDiesWhileTheHelperIsSilentAndTheLaunchersInputIsBlocked() = libraryTest {
        assertHelperEndsWhenRenkanDies("blocked")
    }

    @Test
    fun aHelperEndsAtOnceWhenRenkanDiesWhileTheLauncherWaitsForAScan() = libraryTest {
        // Each scan may take five seconds, so only a launcher that waits on Renkan's process beside the scan ends it sooner.
        assertHelperEndsWhenRenkanDies("stalled-scan", launcher = testLauncherExe, within = 3.seconds)
    }

    @Test
    fun theLauncherRenkanShipsIgnoresTheTestsScanStall() = libraryTest { path ->
        LibraryDatabase.open(path, PackageFormat.Jar).close()
        val canaries = canaries(path)
        val launcher = launcher(canaries, mapOf(SCAN_STALL to "30000"))
        val guest = HelperSupervisor(launcher).start()
        val helper = launcher.started.single()
        // A stalled scan would pass its 5 second deadline and fail the helper, so a clean one shows the stall was ignored.
        until("The launcher finished a scan.") { cleanScans(helper).any { it["canaries"] == canaries.targets.size + 1 } }
        guest.end()
        assertTrue(guest.awaitExit())
        assertPassed(helper)
        assertFalse("helper scan stalling" in helper.launcherLines, helper.launcherLines.joinToString("\n"))
    }

    @Test
    fun aHelperEndsWhenItsLauncherDiesAndTheNextLaunchRemovesItsProfile() = libraryTest { path ->
        // The launcher requires every canary to exist, the library among them.
        LibraryDatabase.open(path, PackageFormat.Jar).close()
        val canaries = canaries(path)
        val launcher = launcher(canaries)
        val supervisor = HelperSupervisor(launcher)
        val guest = supervisor.start()
        val first = launcher.started.single()
        val session = assertNotNull(first.session)
        ProcessHandle.of(first.launcherPid).orElseThrow().destroyForcibly()
        assertTrue(withContext(Dispatchers.IO) { first.awaitExit(5.seconds) })
        assertTrue(guest.awaitExit())
        assertNull(supervisor.unconfirmedHelper)

        // The next launch recovers what the killed launcher left before it starts another helper.
        val next = supervisor.start()
        assertTrue(!Path(System.getenv("LOCALAPPDATA"), "Packages", session).exists(), "The profile of $session remains.")
        val recovering = launcher.started.last()
        until("The launcher finished a scan of the next helper.") { cleanScans(recovering).any { it["canaries"] == canaries.targets.size + 1 } }
        next.end()
        assertTrue(next.awaitExit())
        assertPassed(recovering)
    }

    private companion object {
        val SCAN_FIELD = Regex("""\b(\w+)=(\d+)""")
        const val SCAN_STALL = "RENKAN_HELPER_SCAN_STALL_MILLIS"
    }
}
