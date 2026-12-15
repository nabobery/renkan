package app.renkan.library.storage

import app.renkan.activation.ActivationRecord
import app.renkan.activation.PackageApproval
import app.renkan.activation.Recovery
import app.renkan.activation.Sha256

interface ActivationReader {
    /** The stored versions of [packageName], or an empty record when it has none. */
    fun record(packageName: String): ActivationRecord

    /** The stored versions of every package that has any, by package name. */
    fun records(): Map<String, ActivationRecord>
}

/**
 * Records which versions of extension packages may run. Removing a repository, in the same
 * transaction, ends the approval of every version from it and any probe of one. Turning it off ends
 * its probes and keeps its approvals.
 */
interface ActivationWriter : ActivationReader {
    /**
     * Records that code of [candidate] is about to run. It was checked against the catalog its
     * repository published as number [snapshot].
     *
     * @throws LibraryStaleStateException when the repository was removed, turned off or refreshed
     *   since, even when it was turned on again, or another candidate for the package is being probed. Nothing is stored then.
     */
    fun startProbe(candidate: PackageApproval, snapshot: Long)

    /**
     * Makes [candidate] the active version, under its own approval, because its probe succeeded.
     *
     * @throws LibraryStaleStateException when its probe has ended, or its repository was removed,
     *   turned off or states another signing key since. Nothing is stored then.
     */
    fun activate(candidate: PackageApproval)

    /** Ends the probe of [candidate] without activating it. Does nothing when it has ended already. */
    fun abandonProbe(candidate: PackageApproval)

    /**
     * Settles what an earlier process left behind, by package name. [damaged] holds the recorded
     * digests whose files are missing or changed, and [unreadable] those that could not be checked.
     * A version of either kind never replaces a damaged one, but an active unreadable one keeps its
     * place. Run it before any extension code.
     */
    fun recover(damaged: Set<Sha256>, unreadable: Set<Sha256> = emptySet()): Map<String, Recovery>

    /** Forgets every version of [packageName], so its files are no longer kept. */
    fun remove(packageName: String)
}
