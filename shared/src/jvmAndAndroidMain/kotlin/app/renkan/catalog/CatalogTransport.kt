package app.renkan.catalog

import app.renkan.library.storage.RefreshProblem

/** Fetches one address over the network without following redirects. */
internal interface CatalogTransport {
    /**
     * Requests [address] and returns its answer. No more than [maxBytes] of a body are kept. With
     * [publicOnly], a host whose name leads to this device or its local network is not contacted.
     * Returns promptly when the caller is cancelled, whatever the server does.
     *
     * @throws CatalogFetchException when there is no usable answer.
     */
    suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse
}

internal sealed interface CatalogResponse {
    class Body(val bytes: ByteArray) : CatalogResponse

    /** The server names another address, verbatim, or none. */
    data class Redirect(val location: String?) : CatalogResponse
}

internal class CatalogFetchException(val problem: RefreshProblem, cause: Throwable? = null) : Exception(problem.name, cause)
