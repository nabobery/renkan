package app.renkan.catalog

import app.renkan.library.storage.RepositoryFailure
import app.renkan.library.storage.RepositoryId
import kotlin.time.Instant
import kotlinx.coroutines.flow.StateFlow

/**
 * The extension repositories the person added, and the last catalog each published.
 *
 * Nothing is fetched until the person adds or refreshes a repository. Repositories are refreshed
 * independently, so a slow one holds up no other. A refresh either replaces a repository's whole
 * catalog or leaves it as it was. Nothing here installs, trusts or runs an extension.
 */
interface SourceRepositories {
    val host: PackageHost
    val state: StateFlow<RepositoriesState>

    /** Adds the repository whose index is at [address] and refreshes it. An address that cannot be used is refused with a notice. */
    fun add(address: String)

    /** Fetches the repository's catalog again. Does nothing while it is refreshing or disabled. */
    fun refresh(id: RepositoryId)

    /** Stops refreshing the repository. A catalog already stored by then stays. */
    fun cancelRefresh(id: RepositoryId)

    /** Answers [question], which must still be the one the repository asks. Allowing it refreshes the repository again. */
    fun answer(id: RepositoryId, question: RepositoryQuestion, allow: Boolean)

    /** Enables or disables the repository, keeping its last catalog. Disabling stops a refresh. */
    fun setEnabled(id: RepositoryId, enabled: Boolean)

    /** Removes the repository and its catalog, and stops a refresh. The library and installed extensions stay. */
    fun remove(id: RepositoryId)

    /** Shows the catalog of [id] in [RepositoriesState.opened], or none. */
    fun open(id: RepositoryId?)

    /** Changes the choices to what [change] makes of the ones stored by then. */
    fun choose(change: (ContentChoices) -> ContentChoices)

    fun dismissNotice()
}

/**
 * [loaded] is false until the repositories were first read. [available] is false when the library
 * that stores them cannot be opened, and then nothing can be changed. [notice] says why the last
 * change was refused.
 */
data class RepositoriesState(
    val loaded: Boolean = false,
    val available: Boolean = true,
    val repositories: List<SourceRepository> = emptyList(),
    val choices: ContentChoices = ContentChoices(),
    val opened: OpenedCatalog? = null,
    val notice: String? = null,
)

/**
 * One repository. [published], [refreshedAt] and the counts describe its last catalog, and are null
 * and 0 before the first. [failure] is how the last refresh ended when none has succeeded since.
 */
data class SourceRepository(
    val id: RepositoryId,
    val address: String,
    /** The scheme, host and port the repository is fetched from. */
    val origin: String,
    val enabled: Boolean,
    /** Grows with each catalog and when the repository is turned off, so what was based on an earlier number has ended. */
    val snapshot: Long,
    val published: CatalogRepository?,
    val separateListUrl: String?,
    val refreshedAt: Instant?,
    val packageCount: Int,
    val sourceCount: Int,
    val failure: RepositoryFailure?,
    val refreshing: Boolean = false,
    val question: RepositoryQuestion? = null,
)

/** The catalog [repositoryId] published last, or null when it has none. */
data class OpenedCatalog(val repositoryId: RepositoryId, val snapshot: Long, val catalog: SourceCatalog?)

/** Something a refresh stopped for, because only the person can decide it. The last catalog stays meanwhile. */
sealed interface RepositoryQuestion {
    /** Whether the repository may also be fetched from [origin], which is not its own. */
    data class ContactOrigin(val use: OriginUse, val origin: String) : RepositoryQuestion

    /** Whether to accept a catalog stating another signing key than the last one did. */
    data class AcceptSigningKey(val previous: String, val stated: String) : RepositoryQuestion
}

enum class OriginUse { Redirect, PackageList, Package }
