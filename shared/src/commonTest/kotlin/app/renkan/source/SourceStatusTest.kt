package app.renkan.source

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SourceStatusTest {
    @Test
    fun statusPreservesTheReasonAndSeparatesCancellationFromFailure() {
        assertEquals(SourceStatus.Unsupported, SourceProblem.Unsupported.status)
        assertEquals(SourceStatus.Unsupported, SourceProblem.HostUnsupported.status)
        assertEquals(SourceStatus.Unsupported, SourceStanding.RuntimeUnsupported.status)
        assertEquals(SourceStatus.Unavailable, SourceStanding.ExtensionsUnavailable.status)
        assertEquals(SourceStatus.Unavailable, SourceProblem.Unavailable.status)
        assertEquals(SourceStatus.Denied, SourceStanding.KeyStoreUnavailable(KeyStoreProblem.Denied).status)
        assertEquals(SourceStatus.Unavailable, SourceStanding.KeyStoreUnavailable(KeyStoreProblem.Unreadable).status)
        for (problem in listOf(SourceProblem.OriginNotApproved, SourceProblem.AddressRefused, SourceProblem.NotPermitted, SourceProblem.PermissionDenied)) {
            assertEquals(SourceStatus.Denied, problem.status)
        }
        assertEquals(SourceStatus.TimedOut, SourceProblem.TimedOut.status)
        assertEquals(SourceStatus.Cancelled, kotlinx.coroutines.CancellationException().sourceProblem().status)
        assertEquals(SourceStatus.Failed, SourceProblem.ServerFailed.status)
    }

    @Test
    fun onlyActionsThatCanRecoverOfferAnotherAttempt() {
        for (reason in listOf(SourceProblem.TimedOut, SourceProblem.OriginNotApproved, SourceProblem.SignInNeeded, SourceProblem.Cancelled, SourceProblem.ServerFailed)) {
            assertEquals(true, reason.canRetry, reason.name)
        }
        for (reason in listOf(SourceProblem.Unsupported, SourceProblem.RuntimeUnsupported, SourceProblem.PermissionDenied, SourceProblem.NotPermitted, SourceProblem.Unavailable, SourceProblem.AddressRefused, SourceProblem.KeyStoreUnreadable)) {
            assertEquals(false, reason.canRetry, reason.name)
        }
    }

    @Test
    fun aSourceDeadlineIsNotAnUnknownFailure() = runBlocking {
        val timeout = runCatching { withTimeout(1L) { awaitCancellation() } }.exceptionOrNull()!!
        assertEquals(SourceProblem.TimedOut, timeout.sourceProblem())
        assertEquals(SourceProblem.Failed, Exception("untrusted").sourceProblem())
    }
}
