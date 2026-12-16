package app.renkan.activation

import app.renkan.library.storage.RepositoryId

/**
 * What is stored about one package's versions, each with the approval it runs under. Activating a
 * candidate leaves the other versions' files alone, so going back never needs an installation.
 */
data class ActivationRecord(
    /** The version new sessions use. */
    val active: PackageApproval? = null,
    /** The version that was active before [active], kept in case its file is damaged. */
    val lastGood: PackageApproval? = null,
    /** The candidate whose code may be running. Stored before any of it runs. */
    val probing: PackageApproval? = null,
) {
    /** The files that must be kept. */
    val digests: Set<Sha256> get() = setOfNotNull(active?.digest, lastGood?.digest, probing?.digest)

    /** The record to store before running [candidate], or null while another candidate is being probed. */
    fun startProbe(candidate: PackageApproval): ActivationRecord? = if (probing == null) copy(probing = candidate) else null

    /** The record after [candidate] worked, or null when its probe is no longer the current one. */
    fun probeSucceeded(candidate: PackageApproval): ActivationRecord? = when {
        probing != candidate -> null
        active?.digest == candidate.digest -> copy(active = candidate, probing = null)
        else -> ActivationRecord(active = candidate, lastGood = active)
    }

    /** The record after [candidate] failed, or null when its probe is no longer the current one. */
    fun probeFailed(candidate: PackageApproval): ActivationRecord? = if (probing == candidate) copy(probing = null) else null
}

/** Whether a stored version may still be used, found by checking its file and its repository. */
enum class Standing {
    Usable,

    /** Its file is missing or no longer has the recorded digest. */
    Damaged,

    /** Its file could not be read when Renkan started, which says nothing about its bytes. The next start looks again. */
    Unreadable,

    /** Its repository is turned off. It may be used again once the repository is turned on. */
    TurnedOff,

    /** Its repository was removed, which ended its approval. */
    Revoked,
}

/**
 * Whether this version may be used while the repositories [enabled] are on, the files of [damaged] are
 * missing or changed and those of [unreadable] could not be read.
 */
internal fun PackageApproval.standing(enabled: Set<RepositoryId>, damaged: Set<Sha256>, unreadable: Set<Sha256> = emptySet()): Standing = when {
    repositoryId == null -> Standing.Revoked
    repositoryId !in enabled -> Standing.TurnedOff
    digest in damaged -> Standing.Damaged
    digest in unreadable -> Standing.Unreadable
    else -> Standing.Usable
}

/** What to store and serve after a start. */
data class Recovery(
    val record: ActivationRecord,
    val outcome: RecoveryOutcome,
    /** A candidate whose probe did not finish. It counts as failed and runs again only if the person retries. */
    val interrupted: PackageApproval?,
)

sealed interface RecoveryOutcome {
    /** Nothing has ever worked, so there is nothing to serve. */
    data object Inactive : RecoveryOutcome
    data class Serve(val version: PackageApproval) : RecoveryOutcome

    /** The active version's file was damaged, so the one before it is active again. */
    data class Restored(val version: PackageApproval, val damaged: PackageApproval) : RecoveryOutcome

    /** No version may be used until the person acts. */
    data class Suspended(val version: PackageApproval, val because: Standing) : RecoveryOutcome
}

/**
 * Settles what an earlier process left behind. Run it on every start, before any extension code.
 * A version the person ended the use of, by removing or turning off its repository, is not replaced by an older one.
 */
fun ActivationRecord.recover(standing: (PackageApproval) -> Standing): Recovery {
    val settled = copy(probing = null)
    if (active == null) return Recovery(settled, RecoveryOutcome.Inactive, probing)
    val found = standing(active)
    return when {
        found == Standing.Usable -> Recovery(settled, RecoveryOutcome.Serve(active), probing)
        found == Standing.Damaged && lastGood != null && standing(lastGood) == Standing.Usable ->
            Recovery(ActivationRecord(active = lastGood), RecoveryOutcome.Restored(lastGood, damaged = active), probing)
        else -> Recovery(settled, RecoveryOutcome.Suspended(active, found), probing)
    }
}
