package app.renkan.activation

import app.renkan.source.FramedInput
import app.renkan.source.HelperDeadlineException
import app.renkan.source.HelperSupervisor
import app.renkan.source.SourceFailure
import app.renkan.source.readAtMost
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Tries a desktop version in a helper that [supervisor] starts, which its platform's adapter confines.
 * Just before the start the approved file is checked again and snapshotted as ADR 0039 requires, and
 * only that snapshot reaches the helper, in frames. The helper makes no request while it tries the
 * version, and its epoch ends however the trial does.
 */
internal class DesktopTrial(private val files: PackageFiles, private val supervisor: HelperSupervisor) : PackageTrial {
    override suspend fun run(tried: PackageCode, runtime: PackageCode?): TrialReport {
        // The Runtime publishes no JAR, so a desktop version never runs beside it.
        if (runtime != null) return TrialReport(TrialOutcome.RuntimeFailed(TrialOutcome.Unavailable))
        val approval = tried.approval ?: return TrialReport(TrialOutcome.Failed("The version has no approval to check."))
        val jar = JarPackageInspector.snapshot(files, approval) ?: return TrialReport(TrialOutcome.Failed("The package no longer passes its checks."))
        val guest = try {
            supervisor.start()
        } catch (_: SourceFailure) {
            return TrialReport(TrialOutcome.Unavailable)
        }
        try {
            val line = try {
                guest.trial(jar)
            } catch (failure: SourceFailure) {
                return TrialReport(TrialOutcome.Failed(failure.message.orEmpty()))
            }
            val answer = try {
                line.use { runInterruptible(Dispatchers.IO) { FramedInput(it.input).readAtMost(TrialAnswer.MAX_BYTES) } }
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                return TrialReport(if (guest.endedBecause is HelperDeadlineException) TrialOutcome.TimedOut else TrialOutcome.Died)
            }
            return TrialAnswer.decode(answer) ?: TrialReport(TrialOutcome.Failed("Its answer is not one Renkan can read."))
        } finally {
            withContext(NonCancellable) { guest.end() }
        }
    }
}
