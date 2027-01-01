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

    private fun records() = GuestLedger(guest.state).records()

    private fun gone(facts: ProcessFacts) = SystemProcessTable.observe(facts.pid).presenceOf(facts) == Presence.Gone

    private fun running(facts: ProcessFacts) = SystemProcessTable.observe(facts.pid) == Observation.Running(facts)

    /** Sends [signal] by PID to the trusted owner this test's app started, once it checks out as the recorded process. */
    private fun signal(owner: ProcessFacts, signal: String) {
        assertTrue(running(owner), "The owner to signal is not the recorded one")
        assertEquals(0, ProcessBuilder("/bin/kill", "-$signal", owner.pid.toString()).start().waitFor())
    }

    /**
     * Writes one case's trials with what they ran on: the owner, kernel and root, the adapter's and this test's
     * sources, the host, and the ID of the `run.py --live adapter` invocation that started this Gradle run.
     */
    private fun record(name: String, trials: List<Map<String, Any?>>) {
        val out = System.getProperty("renkan.macGuestOut")?.let(::Path) ?: return
        val invocation = requireNotNull(System.getProperty("renkan.macGuestRun")) { "Pass -Prenkan.macGuestRun with -Prenkan.macGuestOut" }
        val hashes = mapOf("owner" to guest.owner, "kernel" to guest.kernel, "root" to guest.root).mapValues { (_, path) -> sha256(path) }
        val sources = SOURCES.associateWith { sha256(Path(it.removePrefix("shared/"))) }
        out.createDirectories()
        out.resolve("$name.json").writeText(
            json(
                mapOf(
                    "case" to name, "hashes" to hashes, "sources" to sources, "invocation" to invocation,
                    "macOS" to System.getProperty("os.version"), "arch" to System.getProperty("os.arch"), "trials" to trials,
                ),
            ),
        )
    }

    @Test
    fun realGuestIsNamedBeforeItsHelloAndItsEndIsConfirmed() = runBlocking {
        val trials = (1..5).map {
            val supervisor = HelperSupervisor(launcher())
            val started = TimeSource.Monotonic.markNow()
            val desktop = supervisor.start()
            val hello = started.elapsedNow()
            val named = assertNotNull(records().single().vm)
            assertEquals(VZ_SERVICE, named.command)
            val ending = TimeSource.Monotonic.markNow()
            desktop.end()
            val confirmed = desktop.awaitExit()
            assertTrue(confirmed)
            assertTrue(gone(named))
            assertTrue(records().isEmpty())
            assertTrue(guest.runs.listDirectoryEntries().isEmpty())
            mapOf("helloMs" to hello.inWholeMilliseconds, "endConfirmedMs" to ending.elapsedNow().inWholeMilliseconds, "confirmed" to confirmed)
        }
        record("gracefulEnd", trials)
    }

    @Test
    fun freshStartAfterTheAppWasKilledAccountsForTheEarlierGuest() {
        record("appKilled", (1..5).map { crashAndRecover(killOwnerToo = false) })
        record("appAndOwnerKilled", (1..5).map { crashAndRecover(killOwnerToo = true) })
    }

    /**
     * Restarts while the earlier owner still runs after its app died. Recovery signals nothing: the owner sees its
     * parent exit and ends itself. The restarted run then ends, and a third start accounts for it before the
     * restarted run confirms its own exit, which must leave the third run's record in place.
     */
    @Test
    fun restartWhileTheEarlierOwnerStillRunsWaitsForItToEndOnItsOwn() {
        val trials = (1..5).map {
            val (app, earlier) = crashedApp()
            try {
                app.destroyForcibly()
                assertTrue(app.waitFor(10, TimeUnit.SECONDS))
                val ownerRunningAtRestart = running(earlier.owner!!)
                val started = TimeSource.Monotonic.markNow()
                val second = launcher().start()
                val recovered = started.elapsedNow()
                val ownerGone = gone(earlier.owner!!)
                val vmGone = gone(earlier.vm!!)
                assertTrue(ownerGone && vmGone)
                assertTrue(second.input.read() >= 0)
                second.killTree()
                val third = launcher().start()
                // Once the third owner has named its VM, its record changes no more.
                assertTrue(third.input.read() >= 0)
                val thirdRecord = records().single()
                assertTrue(second.awaitExit(1.seconds))
                val secondRecordKept = records() == listOf(thirdRecord)
                assertTrue(secondRecordKept, "The restarted run's end removed the next run's record")
                third.killTree()
                assertTrue(third.awaitExit(5.seconds))
                mapOf(
                    "recoveredMs" to recovered.inWholeMilliseconds, "ownerRunningAtRestart" to ownerRunningAtRestart,
                    "ownerGone" to ownerGone, "vmGone" to vmGone, "secondRecordKept" to secondRecordKept,
                )
            } finally {
                app.destroyForcibly()
            }
        }
        record("ownerSurvivedRestart", trials)
    }

    /**
     * Stops the earlier owner before its app dies, so it outlives its parent as one would that missed the parent's
     * exit. Recovery must refuse and keep the record. Once the owner resumes, it sees its parent gone and ends
     * itself, and the next start recovers.
     */
    @Test
    fun anOwnerThatOutlivesItsParentMakesRecoveryRefuseUntilItEnds() {
        val trials = (1..5).map {
            val (app, earlier) = crashedApp()
            var stopped = false
            try {
                signal(earlier.owner!!, "STOP")
                stopped = true
                app.destroyForcibly()
                assertTrue(app.waitFor(10, TimeUnit.SECONDS))
                val refused = runCatching { launcher().start() }.exceptionOrNull() is IOException
                val recordKept = records() == listOf(earlier) && guest.runs.resolve(earlier.directory).exists()
                val ownerRanOn = running(earlier.owner!!)
                assertTrue(refused && recordKept && ownerRanOn)
                signal(earlier.owner!!, "CONT")
                stopped = false
                val resumed = TimeSource.Monotonic.markNow()
                val next = launcher().start()
                val recovered = resumed.elapsedNow()
                val recoveredAfterResume = gone(earlier.owner!!) && gone(earlier.vm!!) && !guest.runs.resolve(earlier.directory).exists()
                assertTrue(recoveredAfterResume)
                next.killTree()
                assertTrue(next.awaitExit(5.seconds))
                mapOf(
                    "refused" to refused, "recordKept" to recordKept, "ownerRanOn" to ownerRanOn,
                    "recoveredAfterResume" to recoveredAfterResume, "recoveredMs" to recovered.inWholeMilliseconds,
                )
            } finally {
                if (stopped) signal(earlier.owner!!, "CONT")
                app.destroyForcibly()
            }
        }
        record("ownerOutlivedParent", trials)
    }

    /** Starts [MacGuestCrashApp] and returns it with its run's record once its VM is named. */
    private fun crashedApp(): Pair<Process, GuestRun> {
        val java = Path(System.getProperty("java.home"), "bin", "java").toString()
        val app = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), MacGuestCrashApp::class.java.name, build.toString(), state.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("named", app.inputStream.bufferedReader().readLine(), "The app's guest was not named")
            return app to records().single()
        } catch (failure: Throwable) {
            app.destroyForcibly()
            throw failure
        }
    }

    private fun crashAndRecover(killOwnerToo: Boolean): Map<String, Any?> {
        val (app, earlier) = crashedApp()
        try {
            val scratch = guest.runs.resolve(earlier.directory)
            val killed = TimeSource.Monotonic.markNow()
            if (killOwnerToo) signal(earlier.owner!!, "KILL")
            app.destroyForcibly()
            assertTrue(app.waitFor(10, TimeUnit.SECONDS))
            val leftScratch = scratch.resolve("scratch.img").exists()
            val next = launcher().start()
            val recovered = killed.elapsedNow()
            assertTrue(gone(earlier.vm!!))
            assertTrue(!scratch.exists())
            next.killTree()
            assertTrue(next.awaitExit(5.seconds))
            return mapOf("recoveredMs" to recovered.inWholeMilliseconds, "scratchFileLeftBeforeRecovery" to leftScratch, "confirmed" to true)
        } finally {
            app.destroyForcibly()
        }
    }

    companion object {
        /** The adapter's sources and this test's, from the repository root. */
        private val SOURCES = listOf(
            "shared/src/jvmMain/kotlin/app/renkan/source/MacGuestLauncher.kt",
            "shared/src/jvmMain/kotlin/app/renkan/source/ProcessTable.kt",
            "shared/src/jvmMain/kotlin/app/renkan/source/HelperProcess.kt",
            "shared/src/jvmMain/kotlin/app/renkan/source/HelperSupervisor.kt",
            "shared/src/jvmTest/kotlin/app/renkan/source/MacGuestLiveTest.kt",
        )

        private fun sha256(path: Path) = MessageDigest.getInstance("SHA-256").digest(path.readBytes()).joinToString("") { "%02x".format(it) }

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

/**
 * Plays the app for [MacGuestLiveTest]: starts one guest, says "named" once its VM is named, then blocks reading its
 * input, which the test holds open until it kills this process.
 */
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
        while (System.`in`.read() >= 0) continue
    }
}
