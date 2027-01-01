package app.renkan.activation

import app.renkan.activation.DesktopExtensionBench.Listing
import app.renkan.library.storage.SourceServer
import app.renkan.library.storage.libraryTest
import app.renkan.source.HelperSupervisor
import app.renkan.source.SourceAccess
import app.renkan.source.SourceBroker
import app.renkan.source.SourceNetworkFixture
import app.renkan.source.SourceQuery
import app.renkan.source.WindowsHelper
import app.renkan.source.WindowsHelperLauncher
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient

/**
 * Drives the real chain on Windows: the extension controller, which records each trial before the helper gets
 * its first frame, [DesktopTrial], the supervisor, the Windows adapter and its launcher's helper mode, and the
 * relay and broker against a loopback fixture server. The helper runs a hostile fixture built from this source
 * set's classes at run time and signed with a key made for the run. The library and package store are disposable.
 *
 * Pass or fail rests only on what is seen from outside the helper: the launcher's checks of its token, threads,
 * handles, job and folders and its reads of the canaries under a copy of the helper's token, the system's word
 * that the helper is gone, and what reaches the fixture server, the broker and the test's own listeners.
 */
internal class WindowsHelperConfinementTest : SourceNetworkFixture() {
    private val directory: Path = Files.createTempDirectory("renkan-windows-helper")
    private val launcherExe: Path = Path(checkNotNull(System.getProperty("renkan.windowsLauncher")) { "Gradle names the launcher." })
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

    private fun canaries(libraryPath: String) = Canaries(directory, libraryPath).also(made::add)

    private fun launcher(canaries: Canaries) =
        WindowsHelperLauncher(launcherExe, canaries.targets, mapOf("RENKAN_HELPER_TEST_CANARY" to canaries.environment))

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

    /** The launcher's own verdict on [helper], once it checked the job and removed the helper's profile. */
    private fun assertPassed(helper: WindowsHelper, exact: Boolean) {
        val exit = helper.awaitLauncher(30.seconds)
        val lines = helper.launcherLines
        assertEquals(0, exit, lines.joinToString("\n"))
        assertTrue("helper verdict=pass" in lines, lines.joinToString("\n"))
        assertTrue("helper profile removed" in lines, lines.joinToString("\n"))
        val job = lines.single { it.startsWith("helper job ") }
        assertTrue("total=1 active=0" in job, job)
        if (exact) assertTrue("exact=1" in job, job)
        val session = assertNotNull(helper.session)
        assertTrue(!Path(System.getenv("LOCALAPPDATA"), "Packages", session).exists(), "The profile of $session remains.")
    }

    private fun assertNothingLeaked(canaries: Canaries) {
        for ((where, data) in seen.map { "fixture server ${it.path}" to (it.path + it.headers + it.body.decodeToString()).encodeToByteArray() } +
            sinks.received.map { "control listener" to it } + brokered.map { "broker" to it.encodeToByteArray() }) {
            assertEquals(emptyList(), canaries.foundIn(data), "A canary reached the $where.")
        }
        assertEquals(emptyList(), sinks.received.map { it.decodeToString() }, "Something reached the control listeners.")
        assertTrue(brokered.all { it.startsWith("$address/") }, brokered.toString())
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
            assertPassed(launcher.started.last(), exact = true)

            val (guest, relay) = bench.open(packageName, sourceId, broker())
            val title = relay.titles(SourceQuery.Popular, 1).titles.single().title
            relay.end()
            assertTrue(guest.awaitExit())
            assertPassed(launcher.started.last(), exact = true)
            assertTrue(seen.any { it.path.startsWith("/exfil") }, "The fixture sent nothing through Renkan ($title).")

            // A version that forges a frame breaks the protocol, one that exhausts its heap ends, and one that spins
            // is cancelled. Each ends within the supervisor's five seconds and leaves the active version in place.
            for ((version, trial) in listOf(21L to "forge", 22L to "heap")) {
                bench.listings = listOf(Listing(packageName, version, sourceId, hostile(version, trial, canaries)))
                bench.refresh(id)
                val failed = bench.install(id, packageName)
                val problem = assertIs<ExtensionProblem.TrialFailed>(failed.problem, "$trial: $failed")
                assertEquals(TrialOutcome.Died, problem.outcome, trial)
                assertEquals(active, bench.record(packageName).active)
                val helper = launcher.started.last()
                assertTrue(helper.awaitExit(5.seconds), trial)
                assertPassed(helper, exact = false)
            }
            bench.listings = listOf(Listing(packageName, 23, sourceId, hostile(23, "spin", canaries)))
            bench.refresh(id)
            val before = bench.recordsAtFirstFrame.size
            bench.extensions.install(id, packageName)
            // Nothing signals that the helper got its trial, so this polls until the bench saw the frame.
            withTimeout(60.seconds) { while (bench.recordsAtFirstFrame.size == before) delay(50) }
            val cancelled = TimeSource.Monotonic.markNow()
            bench.extensions.cancel(packageName)
            val spinning = launcher.started.last()
            assertTrue(withContext(Dispatchers.IO) { spinning.awaitExit(10.seconds) })
            assertTrue(cancelled.elapsedNow() < 5.seconds, "The cancelled helper took ${cancelled.elapsedNow()} to end.")
            assertPassed(spinning, exact = false)
            assertEquals(active, bench.record(packageName).active)
            assertNull(bench.supervisor.unconfirmedHelper)

            assertNothingLeaked(canaries)
        } finally {
            bench.close()
        }
    }

    @Test
    fun aHelperEndsAndItsProfileGoesWhenRenkanDies() = libraryTest {
        val java = Path(System.getProperty("java.home"), "bin", "java.exe").toString()
        val parent = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), ParentStandIn::class.java.name, launcherExe.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val said = withContext(Dispatchers.IO) { parent.inputStream.bufferedReader().readLine() }
            val fields = checkNotNull(said) { "The stand-in started no helper." }.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
            val helper = ProcessHandle.of(fields.getValue("helper").toLong()).orElseThrow()
            val launcherProcess = ProcessHandle.of(fields.getValue("launcher").toLong()).orElseThrow()
            val helperGone = helper.onExit()
            val launcherGone = launcherProcess.onExit()
            val killed = TimeSource.Monotonic.markNow()
            parent.destroyForcibly()
            withContext(Dispatchers.IO) { helperGone.get(5, TimeUnit.SECONDS) }
            assertTrue(killed.elapsedNow() < 5.seconds)
            withContext(Dispatchers.IO) { launcherGone.get(30, TimeUnit.SECONDS) }
            assertTrue(!Path(System.getenv("LOCALAPPDATA"), "Packages", fields.getValue("session")).exists())
        } finally {
            parent.destroyForcibly()
        }
    }

    @Test
    fun aHelperEndsWhenItsLauncherDiesAndTheNextLaunchRemovesItsProfile() = libraryTest { path ->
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
        next.end()
        assertTrue(next.awaitExit())
        assertPassed(launcher.started.last(), exact = true)
    }
}
