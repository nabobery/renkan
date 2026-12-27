package app.renkan.activation

import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.PackageHost
import app.renkan.catalog.PackageSupport
import app.renkan.catalog.UnsupportedReason
import app.renkan.library.storage.RepositoryId
import kotlin.jvm.JvmInline

/** A SHA-256 digest as 64 lowercase hexadecimal digits. */
@JvmInline
value class Sha256(val hex: String) {
    init {
        require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) { "A SHA-256 digest must be 64 lowercase hex digits." }
    }

    override fun toString(): String = hex
}

/** What the bytes of a package say about it, read and signature-checked without running any of its code. */
data class InspectedPackage(
    val packageName: String,
    val versionCode: Long,
    /** The extension library the package was built for, such as `1.6`, or null when it names none. */
    val extensionLibrary: String?,
    /** Digests of every certificate that signs this version. Certificates it was rotated from are not signers. */
    val signers: Set<Sha256>,
    /** The digest of the whole file. */
    val digest: Sha256,
    /** The warning the package gives itself, or [ContentWarning.Unspecified] when it gives none. */
    val contentWarning: ContentWarning,
    /** The full names of the classes to start it with. */
    val entryClasses: List<String>,
    /** Whether its code looks for the modules of a Runtime. */
    val usesRuntime: Boolean = false,
    val format: PackageFormat = PackageFormat.Apk,
    val versionName: String? = null,
    val containsAndroidCode: Boolean = false,
)

/**
 * A downloaded package offered for activation. Restoring the last working version is not a
 * candidate: it goes back to bytes that already passed, so the downgrade rule must not apply to it.
 */
data class PackageCandidate(
    val repositoryId: RepositoryId,
    val repository: CatalogRepository,
    val listed: CatalogPackage,
    /** The digest recorded when the download finished. */
    val stagedDigest: Sha256,
    val inspected: InspectedPackage,
)

/** A version already on the device. */
data class HeldPackage(val versionCode: Long, val digest: Sha256)

/** The two can differ: an open session keeps the version it started with after another is installed. */
data class HeldVersions(
    /** What the device has installed. */
    val installed: HeldPackage? = null,
    /** What Renkan last made active. */
    val active: HeldPackage? = null,
)

/**
 * The person's agreement to one version of a package from one repository with one signer. It extends
 * to later versions from that repository and signer, but not to other bytes for [versionCode].
 */
data class PackageApproval(
    /** Null once the repository was removed, which ended the approval. Adding its address again makes another repository. */
    val repositoryId: RepositoryId?,
    val packageName: String,
    val signer: Sha256,
    val versionCode: Long,
    val digest: Sha256,
    val format: PackageFormat = PackageFormat.Apk,
)

sealed interface CandidateVerdict {
    /** Nothing the person answers makes this candidate usable. */
    data class Rejected(val problems: List<CandidateProblem>) : CandidateVerdict

    /**
     * Ask the person about [reasons]. If they agree, [request] belongs to this attempt only. The active
     * version keeps its own approval until the candidate replaces it, so a failed attempt loses nothing.
     */
    data class NeedsApproval(val request: PackageApproval, val reasons: List<ApprovalReason>) : CandidateVerdict

    /** The candidate may be probed under [approval]. It is not known to work. */
    data class Eligible(val approval: PackageApproval) : CandidateVerdict
}

sealed interface CandidateProblem {
    /** The file is no longer the one that was downloaded. */
    data class BytesChanged(val staged: Sha256, val found: Sha256) : CandidateProblem

    data class UnsupportedListing(val reasons: List<UnsupportedReason>, val missingFor: PackageHost? = null) : CandidateProblem
    data class DifferentPackage(val listed: String, val found: String) : CandidateProblem
    data class DifferentVersion(val listed: Long, val found: Long, val listedName: String? = null, val foundName: String? = null) : CandidateProblem

    /** The package itself names an unsupported library or none, whatever its listing says. */
    data class UnsupportedLibrary(val found: String?) : CandidateProblem

    /** The package was built for another supported library than its listing says. */
    data class DifferentLibrary(val listed: String, val found: String) : CandidateProblem
    data object Unsigned : CandidateProblem

    /** Someone other than the holder of the repository's stated key signed the package, alone or as well. */
    data class UnexpectedSigner(val stated: String, val found: Set<Sha256>) : CandidateProblem
    data class OlderThanInstalled(val installed: Long, val found: Long) : CandidateProblem
    data class OlderThanActive(val active: Long, val found: Long) : CandidateProblem
}

sealed interface ApprovalReason {
    data object NotYetApproved : ApprovalReason
    data class RepositoryChanged(val previous: RepositoryId) : ApprovalReason
    data class SignerChanged(val previous: Sha256) : ApprovalReason

    /** The approved, installed or active package has this version code but other bytes. */
    data class SameVersionRebuilt(val versionCode: Long) : ApprovalReason
    data class OlderThanApproved(val approved: Long) : ApprovalReason

    /** The package warns of more than its listing does. Asked each time, because an earlier listing may have warned of as much. */
    data class ContentUnderstated(val listed: ContentWarning, val found: ContentWarning) : ApprovalReason
}

/**
 * Decides whether this candidate may be probed, given the [approval] of the active version. An
 * approval never outweighs a [CandidateProblem].
 */
fun PackageCandidate.evaluate(approval: PackageApproval?, held: HeldVersions): CandidateVerdict {
    val problems = problems(held)
    if (problems.isNotEmpty()) return CandidateVerdict.Rejected(problems)
    val request = PackageApproval(repositoryId, inspected.packageName, inspected.signers.first(), inspected.versionCode, inspected.digest, inspected.format)
    val previous = approval?.takeIf { it.repositoryId != null && it.packageName == request.packageName && it.format == request.format }
    val reasons = buildList {
        addAll(request.reasonsToAsk(previous, held))
        if (inspected.contentWarning.exceeds(listed.contentWarning)) {
            add(ApprovalReason.ContentUnderstated(listed.contentWarning, inspected.contentWarning))
        }
    }
    return if (reasons.isEmpty()) CandidateVerdict.Eligible(request) else CandidateVerdict.NeedsApproval(request, reasons)
}

private fun PackageCandidate.problems(held: HeldVersions): List<CandidateProblem> = buildList {
    if (inspected.digest != stagedDigest) add(CandidateProblem.BytesChanged(stagedDigest, inspected.digest))
    when (val support = listed.support(inspected.format.host)) {
        PackageSupport.Supported -> Unit
        is PackageSupport.Unsupported -> add(CandidateProblem.UnsupportedListing(support.reasons, support.missingFor))
    }
    if (inspected.packageName != listed.packageName) add(CandidateProblem.DifferentPackage(listed.packageName, inspected.packageName))
    if (inspected.format == PackageFormat.Jar && (inspected.versionName.isNullOrBlank() || inspected.versionName != listed.versionName)) {
        add(CandidateProblem.DifferentVersion(listed.versionCode, inspected.versionCode, listed.versionName, inspected.versionName))
    } else if (inspected.versionCode != listed.versionCode) {
        add(CandidateProblem.DifferentVersion(listed.versionCode, inspected.versionCode))
    }
    val library = inspected.extensionLibrary
    if (library == null || library !in CatalogPackage.SUPPORTED_LIBRARIES) {
        add(CandidateProblem.UnsupportedLibrary(library))
    } else if (library != listed.extensionLibrary) {
        add(CandidateProblem.DifferentLibrary(listed.extensionLibrary, library))
    }
    if (inspected.signers.isEmpty()) {
        add(CandidateProblem.Unsigned)
    } else if (inspected.signers.any { !it.hex.equals(repository.signingKey, ignoreCase = true) }) {
        add(CandidateProblem.UnexpectedSigner(repository.signingKey, inspected.signers))
    }
    held.installed?.let { if (inspected.versionCode < it.versionCode) add(CandidateProblem.OlderThanInstalled(it.versionCode, inspected.versionCode)) }
    held.active?.let { if (inspected.versionCode < it.versionCode) add(CandidateProblem.OlderThanActive(it.versionCode, inspected.versionCode)) }
}

private fun ContentWarning.exceeds(listed: ContentWarning): Boolean = when (this) {
    ContentWarning.Safe, ContentWarning.Unspecified -> false
    ContentWarning.Mixed -> listed != ContentWarning.Mixed && listed != ContentWarning.Nsfw
    ContentWarning.Nsfw -> listed != ContentWarning.Nsfw
    is ContentWarning.Unrecognized -> true
}

private fun PackageApproval.reasonsToAsk(previous: PackageApproval?, held: HeldVersions): List<ApprovalReason> = buildList {
    if (previous == null) {
        add(ApprovalReason.NotYetApproved)
    } else {
        if (previous.repositoryId != null && previous.repositoryId != repositoryId) add(ApprovalReason.RepositoryChanged(previous.repositoryId))
        if (previous.signer != signer) add(ApprovalReason.SignerChanged(previous.signer))
        if (versionCode < previous.versionCode) add(ApprovalReason.OlderThanApproved(previous.versionCode))
    }
    val known = listOfNotNull(previous?.let { HeldPackage(it.versionCode, it.digest) }, held.installed, held.active)
    if (previous != this@reasonsToAsk && known.any { it.versionCode == versionCode && it.digest != digest }) add(ApprovalReason.SameVersionRebuilt(versionCode))
}
