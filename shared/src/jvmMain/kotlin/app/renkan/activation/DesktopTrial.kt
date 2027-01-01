package app.renkan.activation

import app.renkan.source.DesktopGuest
import app.renkan.source.FramedInput
import app.renkan.source.HelperDeadlineException
import app.renkan.source.HelperDrain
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
        return tryIn(guest, jar)
    }

    companion object {
        /**
         * Tries [jar] in [guest]'s epoch, which this ends. A report that the version started counts only when
         * all of this held: the report came whole and nothing followed it; its answer ended; all of the code was
         * written to the helper; the epoch was still running then; once asked to end, the helper's stream ended
         * between frames within [app.renkan.source.HelperLimits.gracefulEnd], before the connection ended, and no
         * frame it sent broke the protocol; and the adapter's trusted side then said `pass` with status 0. Anything
         * less fails the trial, so the version that is active stays so.
         */
        suspend fun tryIn(guest: DesktopGuest, jar: VerifiedJar): TrialReport {
            val claimed = try {
                claim(guest, jar)
            } finally {
                withContext(NonCancellable) { guest.end() }
            }
            if (claimed.outcome !is TrialOutcome.Started) return claimed
            if (guest.brokenBy != null) return TrialReport(TrialOutcome.Died)
            when (guest.drained) {
                HelperDrain.Whole -> Unit
                HelperDrain.Late -> return TrialReport(TrialOutcome.TimedOut)
                HelperDrain.Cut, null -> return TrialReport(TrialOutcome.Died)
            }
            val verdict = guest.awaitVerdict()
            if (!verdict.passed) return TrialReport(TrialOutcome.Failed("The helper's confinement was not confirmed: $verdict."))
            return claimed
        }

        /** What the helper says its trial found, once its answer and the code's transfer both ended while the epoch ran. */
        private suspend fun claim(guest: DesktopGuest, jar: VerifiedJar): TrialReport {
            val line = try {
                guest.trial(jar)
            } catch (failure: SourceFailure) {
                return TrialReport(TrialOutcome.Failed(failure.message.orEmpty()))
            }
            val answer = try {
                line.use {
                    runInterruptible(Dispatchers.IO) {
                        val report = FramedInput(it.input).readAtMost(TrialAnswer.MAX_BYTES)
                        // Only the answer's end may follow the report.
                        report.takeIf { _ -> it.input.read() == -1 }
                    }
                }
            } catch (_: IOException) {
                return ended(guest)
            } ?: return TrialReport(TrialOutcome.Failed("The helper sent more than its report."))
            val report = TrialAnswer.decode(answer) ?: return TrialReport(TrialOutcome.Failed("Its answer is not one Renkan can read."))
            try {
                guest.awaitAnsweredWhole()
            } catch (_: IOException) {
                return ended(guest)
            }
            if (guest.died || guest.brokenBy != null) return ended(guest)
            return report
        }

        private suspend fun ended(guest: DesktopGuest): TrialReport {
            currentCoroutineContext().ensureActive()
            return TrialReport(if (guest.endedBecause is HelperDeadlineException) TrialOutcome.TimedOut else TrialOutcome.Died)
        }
    }
}
