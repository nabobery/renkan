package app.renkan.activation

import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.RepositoryId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ActivationRecordTest {

    private fun version(code: Long, digest: String = code.toString(), repository: String = "r1") =
        PackageApproval(RepositoryId(repository), "app.example.one", Sha256("ab".repeat(32)), code, Sha256(digest.padStart(64, '0')), PackageFormat.Apk)

    private val old = version(19)
    private val current = version(20)
    private val next = version(21, repository = "r2")

    private fun ActivationRecord.recoverWith(vararg unusable: Pair<PackageApproval, Standing>): Recovery {
        val standings = unusable.toMap()
        return recover { standings[it] ?: Standing.Usable }
    }

    @Test
    fun successfulProbeReplacesTheActiveVersionTogetherWithItsApproval() {
        val probing = assertNotNull(ActivationRecord(active = current, lastGood = old).startProbe(next))

        assertEquals(ActivationRecord(current, old, next), probing)
        assertEquals(ActivationRecord(active = next, lastGood = current), probing.probeSucceeded(next))
    }

    @Test
    fun failedProbeKeepsTheActiveVersionAndItsApproval() {
        val before = ActivationRecord(active = current, lastGood = old)
        assertEquals(before, before.startProbe(next)?.probeFailed(next))
        assertEquals(ActivationRecord(), ActivationRecord().startProbe(next)?.probeFailed(next))
    }

    @Test
    fun activatingTheSameBytesAgainKeepsTheOlderVersion() {
        val moved = current.copy(repositoryId = RepositoryId("r2"))
        val probing = assertNotNull(ActivationRecord(active = current, lastGood = old).startProbe(moved))

        assertEquals(ActivationRecord(active = moved, lastGood = old), probing.probeSucceeded(moved))
    }

    @Test
    fun onlyTheCurrentProbeCanChangeTheRecord() {
        val probing = ActivationRecord(active = current, probing = next)

        assertNull(probing.startProbe(version(22)))
        assertNull(probing.probeSucceeded(version(22)))
        assertNull(probing.probeFailed(version(22)))
        assertNull(ActivationRecord(active = next).probeSucceeded(next))
    }

    @Test
    fun everyStoredVersionKeepsItsFile() {
        assertEquals(setOf(old.digest, current.digest, next.digest), ActivationRecord(current, old, next).digests)
    }

    @Test
    fun interruptedProbeIsAFailureAndNeverRunsAgainByItself() {
        val recovery = ActivationRecord(current, old, next).recoverWith()

        assertEquals(Recovery(ActivationRecord(current, old), RecoveryOutcome.Serve(current), interrupted = next), recovery)
        assertEquals(Recovery(recovery.record, recovery.outcome, interrupted = null), recovery.record.recoverWith())
    }

    @Test
    fun interruptedFirstProbeLeavesThePackageInactive() {
        assertEquals(
            Recovery(ActivationRecord(), RecoveryOutcome.Inactive, interrupted = next),
            ActivationRecord(probing = next).recoverWith(),
        )
    }

    @Test
    fun damagedActiveVersionGivesWayToTheOneBeforeIt() {
        val recovery = ActivationRecord(current, old).recoverWith(current to Standing.Damaged)

        assertEquals(Recovery(ActivationRecord(active = old), RecoveryOutcome.Restored(old, damaged = current), null), recovery)
        assertEquals(RecoveryOutcome.Serve(old), recovery.record.recoverWith(current to Standing.Damaged).outcome)
    }

    @Test
    fun damagedActiveVersionWithNoUsablePredecessorIsSuspended() {
        for (standing in listOf(Standing.Damaged, Standing.Revoked)) {
            val record = ActivationRecord(current, old)
            val recovery = record.recoverWith(current to Standing.Damaged, old to standing)
            assertEquals(Recovery(record, RecoveryOutcome.Suspended(current, Standing.Damaged), null), recovery)
        }
        assertEquals(
            RecoveryOutcome.Suspended(current, Standing.Damaged),
            ActivationRecord(active = current).recoverWith(current to Standing.Damaged).outcome,
        )
    }

    @Test
    fun versionThePersonEndedIsNotReplacedByAnOlderOne() {
        val record = ActivationRecord(current, old)
        for (standing in listOf(Standing.Revoked, Standing.TurnedOff)) {
            assertEquals(
                Recovery(record, RecoveryOutcome.Suspended(current, standing), interrupted = next),
                record.copy(probing = next).recoverWith(current to standing),
            )
        }
    }
}
