package app.renkan.library.storage

import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.SourceCatalog
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/** App-owned identity of a repository the person added. Adding a removed address again makes a new one. */
@JvmInline
value class RepositoryId(val value: String)

/**
 * A repository as stored. [snapshot] is 0 until the first catalog and grows with each one, and when
 * the repository is turned off, so whatever was based on an earlier number has ended. [published], [refreshedAt] and the counts describe the last one, which stays until another
 * replaces it, also after a later [failure] and while the repository is not [enabled].
 */
data class RepositoryRecord(
    val id: RepositoryId,
    val address: String,
    val enabled: Boolean,
    val snapshot: Long,
    val published: CatalogRepository?,
    val separateListUrl: String?,
    val refreshedAt: Instant?,
    val packageCount: Int,
    val sourceCount: Int,
    val failure: RepositoryFailure?,
)

/** How the last refresh failed, when none has succeeded since. */
data class RepositoryFailure(val reason: RefreshProblem, val at: Instant)

enum class RefreshProblem(internal val code: String) {
    /** No connection, or no such server. */
    Unreachable("unreachable"),
    TimedOut("timed_out"),

    /** The server's certificate or encryption was not acceptable. */
    InsecureConnection("insecure_connection"),

    /** The server answered with an error, or without the index. */
    Refused("refused"),

    /** A redirect or package list address that is malformed, not HTTPS, or one of too many. */
    UnusableAddress("unusable_address"),

    /** A redirect or package list address on this device or its local network. */
    LocalAddress("local_address"),
    TooLarge("too_large"),

    /** What the server sent is not an index Renkan can read. */
    InvalidIndex("invalid_index"),

    /** The refresh stopped to ask a question that was not answered since. */
    NeedsApproval("needs_approval"),

    /** The index was read but could not be stored. */
    NotStored("not_stored"),
    ;

    companion object {
        internal fun fromCode(code: String): RefreshProblem =
            entries.firstOrNull { it.code == code } ?: throw IllegalArgumentException("Unknown refresh problem $code")
    }
}

/**
 * Permission to publish the outcome of one refresh. It ends when another refresh of the repository
 * begins, when this one publishes a catalog, and when the repository is disabled or removed.
 */
data class RefreshTicket(val repositoryId: RepositoryId, val request: Long, val snapshot: Long)

class RepositoryExistsException(val address: String) : Exception("A repository at $address already exists.")

interface RepositoryReader {
    /** Every repository in the order it was added. */
    fun repositories(): List<RepositoryRecord>

    fun repository(id: RepositoryId): RepositoryRecord?

    /** The last catalog [id] published, exactly as it was published, or null when it has none. */
    fun catalog(id: RepositoryId): SourceCatalog?

    /** Every repository that is on and whose last catalog lists [packageName], in the order it was added. */
    fun repositoriesListing(packageName: String): List<RepositoryRecord>

    /** Origins other than its own that the person allowed [id] to be fetched from. */
    fun approvedOrigins(id: RepositoryId): Set<String>

    fun contentChoices(): ContentChoices
}

interface RepositoryWriter : RepositoryReader {
    /** @throws RepositoryExistsException when a repository has this [address]. */
    fun addRepository(address: String): RepositoryId

    /** @throws LibraryStaleStateException when the repository was removed or is disabled. */
    fun beginRefresh(id: RepositoryId): RefreshTicket

    /**
     * Replaces the repository's whole catalog with [catalog] and clears its last failure.
     *
     * @throws LibraryStaleStateException when [ticket] has ended. Nothing is stored then.
     */
    fun activateCatalog(ticket: RefreshTicket, catalog: SourceCatalog, at: Instant)

    /**
     * Records that the refresh failed, keeping the catalog.
     *
     * @throws LibraryStaleStateException when [ticket] has ended. Nothing is stored then.
     */
    fun recordRefreshFailure(ticket: RefreshTicket, reason: RefreshProblem, at: Instant)

    /**
     * Enables or disables the repository, keeping its catalog. Disabling ends a running
     * refresh, any probe of an extension from it and whatever waits for one.
     *
     * @throws LibraryStaleStateException when the repository was removed.
     */
    fun setRepositoryEnabled(id: RepositoryId, enabled: Boolean)

    /**
     * Deletes the repository, its catalog and its approvals, and ends any probe of an extension from
     * it. A version that was active stays recorded without an approval, so it can no longer be used.
     */
    fun removeRepository(id: RepositoryId)

    /** @throws LibraryStaleStateException when the repository was removed. */
    fun approveOrigin(id: RepositoryId, origin: String)

    fun setContentChoices(choices: ContentChoices)
}
