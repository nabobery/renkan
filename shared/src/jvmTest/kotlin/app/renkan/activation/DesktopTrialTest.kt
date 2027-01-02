package app.renkan.activation

import app.renkan.activation.DesktopExtensionBench.Listing
import app.renkan.library.storage.SourceServer
import app.renkan.library.storage.libraryTest
import app.renkan.source.ChildProcessLauncher
import app.renkan.source.HelperFrameType
import app.renkan.source.HelperLauncher
import app.renkan.source.HelperLimits
import app.renkan.source.HelperProcess
import app.renkan.source.HelperSupervisor
import app.renkan.source.HelperVerdict
import app.renkan.source.ScriptedHelper
import app.renkan.source.SourceAccess
import app.renkan.source.SourceBroker
import app.renkan.source.HelperWire
import app.renkan.source.TestCode
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * [DesktopTrial] against [ScriptedHelper]s, which run no code they receive, behind the real supervisor. Each
 * helper's trusted verdict is the one a test gives it, in place of the Windows launcher's.
 */
internal class DesktopTrialTest {
    private val java = Path(System.getProperty("java.home"), "bin", "java").toString()
    private val limits = HelperLimits(connect = 20.seconds, call = 20.seconds, trial = 2.seconds)
    private val directory: Path = Files.createTempDirectory("renkan-desktop-trial")

    @AfterTest
    fun deleteFiles() {
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    private fun scripted(mode: String) = ChildProcessLauncher(
        listOf(java, "-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"), ScriptedHelper::class.java.name, mode),
    )

    /** Starts helpers with [launcher] whose trusted side says [verdict] once each is gone. */
    private class Judged(private val launcher: HelperLauncher, @Volatile var verdict: HelperVerdict) : HelperLauncher {
        /** When set, each helper's trusted side gives its verdict only once this is released, as a launcher that exits late would. */
        @Volatile
        var held: CountDownLatch? = null

        /** Completes when a held verdict was asked for. */
        val askedHeld = CompletableDeferred<Unit>()

        override fun start(): HelperProcess {
            val process = launcher.start()
            return object : HelperProcess by process {
                override fun awaitVerdict(timeout: Duration): HelperVerdict {
                    held?.let {
                        askedHeld.complete(Unit)
                        it.await()
                    }
                    return verdict
                }
            }
        }
    }

    /**
     * Starts helpers with [launcher] whose every read, once Renkan asked the helper to end, hands over what it read
     * only when the supervisor closed the stream or [hold] passed, as a reader the system schedules late would. With
     * no [hold], only the close hands it over.
     */
    private class HeldReader(private val launcher: HelperLauncher, private val hold: Duration?) : HelperLauncher {
        /** Whether a hold ran out while the stream was still open, so the reader went on while the connection ran. */
        @Volatile
        var ranOut = false
            private set

        override fun start(): HelperProcess {
            val process = launcher.start()
            val asked = CountDownLatch(1)
            val closed = CountDownLatch(1)
            fun held(count: Int) = count.also {
                if (asked.count != 0L) return@also
                if (hold == null) closed.await() else if (!closed.await(hold.inWholeMilliseconds, TimeUnit.MILLISECONDS)) ranOut = true
            }
            val input = object : FilterInputStream(process.input) {
                override fun read(): Int = super.read().also { held(1) }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = held(super.read(bytes, offset, length))

                override fun close() {
                    closed.countDown()
                    super.close()
                }
            }
            val output = object : FilterOutputStream(process.output) {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    // The writer writes each header on its own, so this is the Close before the helper can read it.
                    if (length == HelperWire.HEADER_BYTES && bytes[offset + 1].toInt() == HelperFrameType.Close.code) asked.countDown()
                    out.write(bytes, offset, length)
                }
            }
            return object : HelperProcess by process {
                override val input: InputStream = input
                override val output: OutputStream = output
            }
        }
    }

    private fun trial(mode: String, verdict: HelperVerdict = PASSED, code: VerifiedJar = TestCode.jar()): TrialReport = trial(Judged(scripted(mode), verdict), code)

    private fun trial(launcher: HelperLauncher, code: VerifiedJar = TestCode.jar(), limits: HelperLimits = this.limits): TrialReport = runBlocking {
        withTimeout(60.seconds) {
            val guest = HelperSupervisor(launcher, limits).start()
            DesktopTrial.tryIn(guest, code).also { assertTrue(guest.awaitExit()) }
        }
    }

    @Test
    fun aVersionStartsWhenItsWholeAnswerEndedAndTheLauncherPassedItsHelper() {
        assertEquals(TrialReport(TrialOutcome.Started(listOf(ScriptedHelper.TRIAL_SOURCE))), trial("echo"))
    }

    @Test
    fun aVersionWhoseHelperTheLauncherDidNotPassFails() {
        for (verdict in listOf(
            HelperVerdict("fail storage write", 2), HelperVerdict("inconclusive storage accounting", 4), HelperVerdict(HelperVerdict.PASS, 2),
            HelperVerdict(HelperVerdict.PASS, null), HelperVerdict(null, 0), HelperVerdict.NONE,
        )) {
            assertIs<TrialOutcome.Failed>(trial("echo", verdict).outcome, "$verdict")
        }
    }

    @Test
    fun aHelperThatNoTrustedLauncherJudgedNeverPassesATrial() {
        assertIs<TrialOutcome.Failed>(trial(scripted("echo")).outcome)
    }

    @Test
    fun aReportCutShortFails() {
        assertEquals(TrialOutcome.Died, trial("trial-truncated").outcome)
    }

    @Test
    fun aReportWhoseAnswerNeverEndsTimesOut() {
        assertEquals(TrialOutcome.TimedOut, trial("trial-no-end").outcome)
    }

    @Test
    fun aBreakOfTheProtocolAfterTheReportFails() {
        assertEquals(TrialOutcome.Died, trial("trial-break").outcome)
    }

    @Test
    fun aMalformedFrameAfterTheAnswerEndedFailsEvenWhenItsReaderIsLate() {
        val held = HeldReader(Judged(scripted("trial-after-malformed"), PASSED), 300.milliseconds)
        assertEquals(TrialOutcome.Died, trial(held).outcome)
        assertTrue(held.ranOut)
    }

    @Test
    fun aFrameCutShortAfterTheAnswerEndedFails() {
        assertEquals(TrialOutcome.Died, trial("trial-after-truncated").outcome)
    }

    @Test
    fun aHelperWhoseOutputIsNotReadToItsEndWithinItsGracefulEndFails() {
        val report = trial(HeldReader(Judged(scripted("echo"), PASSED), hold = null), limits = limits.copy(gracefulEnd = 1.seconds))
        assertEquals(TrialOutcome.TimedOut, report.outcome)
    }

    @Test
    fun aLateReaderThatReachesTheEndOfTheOutputInTimeStillPasses() {
        val held = HeldReader(Judged(scripted("echo"), PASSED), 300.milliseconds)
        assertEquals(TrialReport(TrialOutcome.Started(listOf(ScriptedHelper.TRIAL_SOURCE))), trial(held))
        assertTrue(held.ranOut)
    }

    @Test
    fun aHelperThatEndsAfterItsReportButBeforeItsAnswerEndsFails() {
        assertEquals(TrialOutcome.Died, trial("trial-disconnect").outcome)
    }

    @Test
    fun anythingAfterTheReportFails() {
        assertIs<TrialOutcome.Failed>(trial("trial-extra").outcome)
    }

    @Test
    fun aWholeAnswerBeforeTheCodeWasAllWrittenTimesOut() {
        // More code than any pipe holds, which a helper that stops reading never takes.
        val code = TestCode.jar("large" to ByteArray(4 shl 20))
        assertEquals(TrialOutcome.TimedOut, trial("trial-early", code = code).outcome)
    }

    @Test
    fun aVersionWhoseHelperTheLauncherFailsLeavesTheActiveVersionInPlace() = libraryTest { path ->
        val fixtures = FixtureJars(directory)
        val launcher = Judged(scripted("echo"), PASSED)
        val bench = DesktopExtensionBench.open(path, directory.resolve("store"), launcher, fixtures.signer, limits)
        val packageName = "fixture.calm"
        // The code is only bytes here: the scripted helper defines none of its classes.
        fun listing(version: Long) = Listing(packageName, version, ScriptedHelper.TRIAL_SOURCE.id.value, fixtures.jar(packageName, version, "fixture.calm.CalmFactory", "fixture/calm"))
        try {
            bench.listings = listOf(listing(20))
            val id = bench.addRepository()
            assertNull(bench.install(id, packageName).problem)
            val active = assertNotNull(bench.record(packageName).active)
            assertEquals(20, active.versionCode)

            launcher.verdict = HelperVerdict("fail folder changed", 2)
            bench.listings = listOf(listing(21))
            bench.refresh(id)
            val problem = assertIs<ExtensionProblem.TrialFailed>(bench.install(id, packageName).problem)
            assertEquals(21, problem.versionCode)
            assertIs<TrialOutcome.Failed>(problem.outcome)
            val after = bench.record(packageName)
            assertEquals(active, after.active)
            assertNull(after.probing)
        } finally {
            withTimeout(60.seconds) { bench.close() }
        }
    }

    @Test
    fun closingTheBenchEndsTheHelperOfASourceItOpened() = libraryTest { path ->
        val fixtures = FixtureJars(directory)
        val launcher = Judged(scripted("echo"), PASSED)
        val bench = DesktopExtensionBench.open(path, directory.resolve("store"), launcher, fixtures.signer, limits)
        val packageName = "fixture.calm"
        val broker = SourceBroker(SourceAccess.Server(SourceServer.parse("http://127.0.0.1:9")!!, "X-API-Key", "key"), allowLoopbackHttp = true)
        val guest = try {
            bench.listings = listOf(Listing(packageName, 20, ScriptedHelper.TRIAL_SOURCE.id.value, fixtures.jar(packageName, 20, "fixture.calm.CalmFactory", "fixture/calm")))
            assertNull(bench.install(bench.addRepository(), packageName).problem)
            // A test that fails before it ends the source leaves it to the bench.
            bench.open(packageName, ScriptedHelper.TRIAL_SOURCE.id.value, broker).first
        } catch (failure: Throwable) {
            withTimeout(60.seconds) { bench.close() }
            throw failure
        }
        // A launcher's verdict comes once it exited, so a bench that waits for it leaves no launcher holding its lock.
        val release = CountDownLatch(1)
        launcher.held = release
        coroutineScope {
            val closing = async { withTimeout(60.seconds) { bench.close() } }
            try {
                launcher.askedHeld.await()
                assertTrue(closing.isActive, "The bench closed before the launcher's verdict came.")
            } finally {
                release.countDown()
            }
            closing.await()
        }
        assertTrue(guest.died)
        assertTrue(withTimeout(10.seconds) { guest.awaitExit() })
    }

    private companion object {
        val PASSED = HelperVerdict(HelperVerdict.PASS, 0)
    }
}
