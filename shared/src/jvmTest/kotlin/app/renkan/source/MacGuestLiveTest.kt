package app.renkan.source

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * The macOS guest adapter against the real owner and guest that `macHost/vm/run.py --build-only` signs and stages,
 * on trusted synthetic code only. It runs only with `-Prenkan.macGuest=<macHost/vm/build>`, and writes what it
 * measured to `-Prenkan.macGuestOut`, which `run.py --record-live` checks and records.
 */
class MacGuestLiveTest {
    private val build = System.getProperty("renkan.macGuest")?.let(::Path)
    private lateinit var state: Path
    private lateinit var guest: MacGuest
    private val results = mutableListOf<String>()

    @BeforeTest
    fun requireGuest() {
        assumeTrue("Pass -Prenkan.macGuest to boot the real guest", build != null)
        state = createTempDirectory("renkan-guest-state")
        guest = guestIn(build!!, state)
    }

    @AfterTest
    fun removeState() {
        if (::state.isInitialized) state.toFile().deleteRecursively()
    }

    private fun launcher() = MacGuestLauncher(guest, setOf(System.getProperty("os.version")))

    private fun ledger() = GuestLedger(guest.record).read()

    private fun record(name: String, trials: List<Map<String, Any?>>) {
        val out = System.getProperty("renkan.macGuestOut")?.let(::Path) ?: return
        val hashes = mapOf("owner" to guest.owner, "kernel" to guest.kernel, "root" to guest.root)
            .mapValues { (_, path) -> MessageDigest.getInstance("SHA-256").digest(path.readBytes()).joinToString("") { "%02x".format(it) } }
        out.createDirectories()
        out.resolve("$name.json").writeText(json(mapOf("case" to name, "hashes" to hashes, "macOS" to System.getProperty("os.version"), "trials" to trials)))
    }

    @Test
    fun `a real guest is named before its hello and its end is confirmed`() = runBlocking {
        val trials = (1..5).map {
            val supervisor = HelperSupervisor(launcher())
            val started = TimeSource.Monotonic.markNow()
            val desktop = supervisor.start()
            val hello = started.elapsedNow()
            val named = assertNotNull(ledger()?.vm)
            assertEquals(VZ_SERVICE, named.command)
            val ending = TimeSource.Monotonic.markNow()
            desktop.end()
            val confirmed = desktop.awaitExit()
            assertTrue(confirmed)
            assertNull(SystemProcessTable.find(named.pid)?.takeIf { it == named })
            assertNull(ledger())
            assertTrue(guest.runs.listDirectoryEntries().isEmpty())
            mapOf("helloMs" to hello.inWholeMilliseconds, "endConfirmedMs" to ending.elapsedNow().inWholeMilliseconds, "confirmed" to confirmed)
        }
        record("gracefulEnd", trials)
    }

    @Test
    fun `a fresh start after the app was killed accounts for the earlier guest`() {
        record("appKilled", (1..5).map { crashAndRecover(killOwnerToo = false) })
        record("appAndOwnerKilled", (1..5).map { crashAndRecover(killOwnerToo = true) })
    }

    @Test
    fun `a restart while the earlier owner still runs ends that owner and confirms its VM`() = runBlocking {
        val trials = (1..5).map {
            val first = launcher().start()
            assertTrue(first.input.read() >= 0)
            val earlier = assertNotNull(ledger())
            val started = TimeSource.Monotonic.markNow()
            val second = launcher().start()
            val recovered = started.elapsedNow()
            val ownerGone = SystemProcessTable.find(earlier.owner!!.pid) != earlier.owner
            val vmGone = SystemProcessTable.find(earlier.vm!!.pid) != earlier.vm
            assertTrue(ownerGone && vmGone)
            assertTrue(first.awaitExit(1.seconds))
            second.killTree()
            assertTrue(second.awaitExit(5.seconds))
            mapOf("recoveredMs" to recovered.inWholeMilliseconds, "ownerGone" to ownerGone, "vmGone" to vmGone)
        }
        record("ownerSurvivedRestart", trials)
    }

    private fun crashAndRecover(killOwnerToo: Boolean): Map<String, Any?> {
        val java = Path(System.getProperty("java.home"), "bin", "java").toString()
        val app = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), MacGuestCrashApp::class.java.name, build.toString(), state.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val ready = app.inputStream.bufferedReader().readLine()
            assertEquals("named", ready, "The app's guest was not named")
            val earlier = assertNotNull(ledger())
            val scratch = guest.runs.resolve(earlier.directory)
            val killed = TimeSource.Monotonic.markNow()
            if (killOwnerToo) SystemProcessTable.kill(earlier.owner!!)
            app.destroyForcibly()
            assertTrue(app.waitFor(10, TimeUnit.SECONDS))
            val leftScratch = scratch.resolve("scratch.img").exists()
            val next = launcher().start()
            val recovered = killed.elapsedNow()
            assertTrue(SystemProcessTable.find(earlier.vm!!.pid) != earlier.vm)
            assertTrue(!scratch.exists())
            next.killTree()
            assertTrue(next.awaitExit(5.seconds))
            return mapOf("recoveredMs" to recovered.inWholeMilliseconds, "scratchFileLeftBeforeRecovery" to leftScratch, "confirmed" to true)
        } finally {
            app.destroyForcibly()
        }
    }

    companion object {
        internal fun guestIn(build: Path, state: Path) =
            MacGuest(build.resolve("bin/owner"), build.resolve("assets/Image"), build.resolve("assets/root.img"), state)

        private fun json(value: Any?): String = when (value) {
            null -> "null"
            is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            is Number, is Boolean -> value.toString()
            is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (key, item) -> json(key.toString()) + ":" + json(item) }
            is List<*> -> value.joinToString(",", "[", "]") { json(it) }
            else -> throw IllegalArgumentException("$value")
        }
    }
}

/** Plays the app for [MacGuestLiveTest]: starts one guest, says "named" once its VM is named, then waits to be killed. */
object MacGuestCrashApp {
    @JvmStatic
    fun main(args: Array<String>) {
        val guest = MacGuestLiveTest.guestIn(Path(args[0]), Path(args[1]))
        val process = try {
            MacGuestLauncher(guest, setOf(System.getProperty("os.version"))).start()
        } catch (failure: IOException) {
            failure.printStackTrace()
            exitProcess(2)
        }
        if (process.input.read() < 0) exitProcess(3)
        println("named")
        System.out.flush()
        Thread.sleep(Long.MAX_VALUE)
    }
}
