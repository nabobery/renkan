package app.renkan.catalog

import app.renkan.library.storage.RefreshProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Fetches what a repository publishes and decodes its catalog, without storing anything.
 *
 * Redirects, the separate package list and packages are followed within the repository's own origin. Another
 * origin is contacted only once the person approved it, and an origin on this device or its local
 * network only for a repository that is itself there. Each step must be an address [CatalogAddress]
 * accepts. Decoding runs one catalog at a time, so its memory does not add up.
 */
internal class RepositoryFetcher(
    private val transport: CatalogTransport,
    private val limits: CatalogLimits = CatalogLimits(),
    private val allowLoopbackHttp: Boolean = false,
) {
    private val decoding = Semaphore(1)

    fun address(text: String): CatalogAddress? = CatalogAddress.parse(text, allowLoopbackHttp)

    /** @throws CatalogFetchException when the repository publishes nothing usable. */
    suspend fun fetch(repository: CatalogAddress, approvedOrigins: Set<String>): FetchOutcome {
        val visit = Visit(repository, approvedOrigins)
        val (indexAddress, index) = when (val step = visit.download(repository)) {
            is Step.Asks -> return FetchOutcome.NeedsApproval(OriginUse.Redirect, step.origin)
            is Step.Arrived -> step.at to decode { CompressedCatalog.decode(step.bytes, limits) }
        }
        val listUrl = index.separateListUrl ?: return FetchOutcome.Fetched(index)
        val listAddress = visit.follow(indexAddress, listUrl)
        if (!visit.mayContact(listAddress)) return FetchOutcome.NeedsApproval(OriginUse.PackageList, listAddress.origin)
        return when (val step = visit.download(listAddress)) {
            is Step.Asks -> FetchOutcome.NeedsApproval(OriginUse.Redirect, step.origin)
            is Step.Arrived -> FetchOutcome.Fetched(decode { CompressedCatalog.decodeSeparateList(step.bytes, index, limits) })
        }
    }

    /**
     * Fetches the package [repository] lists at [packageUrl], of at most [maxBytes]. A relative address
     * is read as a link at the repository's own.
     *
     * @throws CatalogFetchException when nothing usable arrives.
     */
    suspend fun fetchPackage(repository: CatalogAddress, approvedOrigins: Set<String>, packageUrl: String, maxBytes: Int): PackageFetch {
        val visit = Visit(repository, approvedOrigins)
        val address = visit.follow(repository, packageUrl)
        if (!visit.mayContact(address)) return PackageFetch.NeedsApproval(OriginUse.Package, address.origin)
        return when (val step = visit.download(address, maxBytes)) {
            is Step.Asks -> PackageFetch.NeedsApproval(OriginUse.Redirect, step.origin)
            is Step.Arrived -> PackageFetch.Fetched(step.bytes)
        }
    }

    private suspend fun decode(decode: () -> CatalogDecoding): SourceCatalog =
        when (val result = decoding.withPermit { withContext(Dispatchers.Default) { decode() } }) {
            is CatalogDecoding.Decoded -> result.catalog
            is CatalogDecoding.Rejected -> throw CatalogFetchException(
                when (result.problem) {
                    is CatalogProblem.InflatedTooLarge, is CatalogProblem.CompressedTooLarge, is CatalogProblem.TooMany,
                    is CatalogProblem.RecordTooLarge, is CatalogProblem.TextTooLong,
                    -> RefreshProblem.TooLarge
                    else -> RefreshProblem.InvalidIndex
                },
                CatalogRejection(result.problem),
            )
        }

    private sealed interface Step {
        class Arrived(val at: CatalogAddress, val bytes: ByteArray) : Step

        class Asks(val origin: String) : Step
    }

    private inner class Visit(private val repository: CatalogAddress, private val approvedOrigins: Set<String>) {
        private var redirects = 0

        fun mayContact(address: CatalogAddress): Boolean = address.origin == repository.origin || address.origin in approvedOrigins

        /** The address [reference] names at [from]. */
        fun follow(from: CatalogAddress, reference: String): CatalogAddress {
            val address = CatalogAddress.resolve(from, reference, allowLoopbackHttp) ?: throw CatalogFetchException(RefreshProblem.UnusableAddress)
            if (address.isLocal && !repository.isLocal) throw CatalogFetchException(RefreshProblem.LocalAddress)
            return address
        }

        suspend fun download(start: CatalogAddress, maxBytes: Int = limits.maxCompressedBytes): Step {
            var address = start
            while (true) {
                val publicOnly = address.origin != repository.origin && !repository.isLocal
                when (val response = transport.get(address, maxBytes, publicOnly)) {
                    is CatalogResponse.Body -> return Step.Arrived(address, response.bytes)
                    is CatalogResponse.Redirect -> {
                        if (++redirects > MAX_REDIRECTS) throw CatalogFetchException(RefreshProblem.UnusableAddress)
                        address = follow(address, response.location ?: throw CatalogFetchException(RefreshProblem.UnusableAddress))
                        if (!mayContact(address)) return Step.Asks(address.origin)
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 5
    }
}

internal sealed interface FetchOutcome {
    class Fetched(val catalog: SourceCatalog) : FetchOutcome

    /** The repository leads to [origin], which nobody approved for it. It was not contacted. */
    data class NeedsApproval(val use: OriginUse, val origin: String) : FetchOutcome
}

internal sealed interface PackageFetch {
    class Fetched(val bytes: ByteArray) : PackageFetch

    /** The package leads to [origin], which nobody approved for the repository. It was not contacted. */
    data class NeedsApproval(val use: OriginUse, val origin: String) : PackageFetch
}
