package app.renkan.activation

import app.renkan.activation.DesktopExtensionBench.Listing
import app.renkan.library.storage.libraryTest
import app.renkan.source.ChildProcessLauncher
import app.renkan.source.HelperLauncher
import app.renkan.source.HelperLimits
import app.renkan.source.HelperProcess
import app.renkan.source.HelperSupervisor
import app.renkan.source.HelperVerdict
import app.renkan.source.ScriptedHelper
import app.renkan.source.TestCode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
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
        override fun start(): HelperProcess {
            val process = launcher.start()
            return object : HelperProcess by process {
                override fun awaitVerdict(timeout: Duration) = verdict
            }
        }
    }

    private fun trial(mode: String, verdict: HelperVerdict = PASSED, code: VerifiedJar = TestCode.jar()): TrialReport = trial(Judged(scripted(mode), verdict), code)

    private fun trial(launcher: HelperLauncher, code: VerifiedJar = TestCode.jar()): TrialReport = runBlocking {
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

    private companion object {
        val PASSED = HelperVerdict(HelperVerdict.PASS, 0)
    }
}
