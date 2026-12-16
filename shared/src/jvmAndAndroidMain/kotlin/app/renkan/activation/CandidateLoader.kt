package app.renkan.activation

import app.renkan.catalog.CatalogFetchException
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.OriginUse
import app.renkan.catalog.PackageFetch
import app.renkan.catalog.PackageSupport
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.UnsupportedReason
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryId
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeoutOrNull

/** Reads a package file without running any of its code. */
fun interface PackageInspector {
    /**
     * Describes [file], or returns null when it is damaged, has no valid signature over the whole file or it is not an extension.
     *
     * @throws IOException when [file] cannot be read now.
     */
    suspend fun inspect(file: Path): InspectedPackage?
}

/**
 * Downloads a package a repository lists, stores it in [files] and checks it, without running any of
 * it or recording it. The download takes at most [deadline]. A file that is not used later stays until
 * [PackageFiles.keepOnly] deletes it.
 */
internal class CandidateLoader(
    private val database: suspend () -> LibraryDatabase,
    private val fetcher: RepositoryFetcher,
    private val files: PackageFiles,
    private val inspector: PackageInspector,
    private val deadline: Duration = 60.seconds,
) {
    /** Loads what [repositoryId] lists as [packageName]. Cancelling stops the download. */
    suspend fun load(repositoryId: RepositoryId, packageName: String): CandidateLoad {
        val offer = database().read { it.offer(repositoryId, packageName) } ?: return CandidateLoad.NotOffered
        when (val support = offer.listed.support) {
            PackageSupport.Supported -> Unit
            is PackageSupport.Unsupported -> return CandidateLoad.Unsupported(support.reasons)
        }
        val fetched = try {
            withTimeoutOrNull(deadline) { fetch(offer) } ?: return CandidateLoad.NotDownloaded(RefreshProblem.TimedOut)
        } catch (failure: CatalogFetchException) {
            return CandidateLoad.NotDownloaded(failure.problem)
        }
        val bytes = when (fetched) {
            is PackageFetch.Fetched -> fetched.bytes
            is PackageFetch.NeedsApproval -> return CandidateLoad.NeedsApproval(offer.repository.name, fetched.use, fetched.origin, offer.snapshot)
        }
        val digest = try {
            files.add { ByteArrayInputStream(bytes) }
        } catch (_: IOException) {
            return CandidateLoad.NotDownloaded(RefreshProblem.NotStored)
        }
        val inspected = try {
            val file = files.find(digest) ?: return CandidateLoad.NotDownloaded(RefreshProblem.NotStored)
            inspector.inspect(file) ?: return CandidateLoad.NotAnExtension
        } catch (_: IOException) {
            return CandidateLoad.NotRead
        }
        val candidate = PackageCandidate(repositoryId, offer.repository, offer.listed, digest, inspected)
        val record = database().read { reader ->
            if (reader.catalog.repository(repositoryId)?.takeIf { it.enabled }?.snapshot != offer.snapshot) return@read null
            reader.activation.record(packageName)
        } ?: return CandidateLoad.NotOffered
        val held = HeldVersions(active = record.active?.let { HeldPackage(it.versionCode, it.digest) })
        return CandidateLoad.Checked(candidate, offer.snapshot, candidate.evaluate(record.active, held))
    }

    private class Offer(
        val address: String,
        val approvedOrigins: Set<String>,
        val snapshot: Long,
        val repository: CatalogRepository,
        val listed: CatalogPackage,
    )

    private fun LibraryReader.offer(repositoryId: RepositoryId, packageName: String): Offer? {
        val record = catalog.repository(repositoryId)?.takeIf { it.enabled } ?: return null
        val published = catalog.catalog(repositoryId) ?: return null
        val listed = published.packages.firstOrNull { it.packageName == packageName } ?: return null
        return Offer(record.address, catalog.approvedOrigins(repositoryId), record.snapshot, published.repository, listed)
    }

    private suspend fun fetch(offer: Offer): PackageFetch {
        val address = fetcher.address(offer.address) ?: throw CatalogFetchException(RefreshProblem.UnusableAddress)
        return fetcher.fetchPackage(address, offer.approvedOrigins, offer.listed.apkUrl, files.maxBytes)
    }
}

internal sealed interface CandidateLoad {
    /** The package is stored and [verdict] says whether it may be probed. Nothing of it ran. */
    data class Checked(val candidate: PackageCandidate, val snapshot: Long, val verdict: CandidateVerdict) : CandidateLoad

    /** The catalog published as [snapshot] keeps the package on [origin], which nobody approved for the repository. It was not contacted. */
    data class NeedsApproval(val repositoryName: String, val use: OriginUse, val origin: String, val snapshot: Long) : CandidateLoad

    data class NotDownloaded(val problem: RefreshProblem) : CandidateLoad

    /** The listing rules the package out, so it was not downloaded. */
    data class Unsupported(val reasons: List<UnsupportedReason>) : CandidateLoad

    /** What arrived is no extension with a signature that holds. */
    data object NotAnExtension : CandidateLoad

    /** The package is stored, but its file cannot be read now. */
    data object NotRead : CandidateLoad

    /** The repository does not offer the package, or was turned off, removed or refreshed meanwhile. */
    data object NotOffered : CandidateLoad
}
