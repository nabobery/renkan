package app.renkan.library

import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.SourceLinkRequest

/**
 * Stores a link under what the title was found with. The whole write happens inside one transaction,
 * once the source still has [SourceLinkRequest.account] and every site in [SourceLinkRequest.sites].
 *
 * Lock order: `serial -> listing -> accounts -> permitting -> db.write`. Nothing here takes the
 * library's `serial` or listing mutex, and nothing takes `permitting` before `accounts`, so a link
 * waits for a site approval and for another account rather than the other way round.
 */
interface RemoteLinks {
    /**
     * Runs [write] inside one library write, after checking again that the source has the account the
     * listing was asked with and every site it used.
     *
     * @throws app.renkan.library.storage.SourceLinkSourceChangedException when either changed.
     */
    suspend fun <T> linkFrom(link: SourceLinkRequest, write: (LibraryWriter) -> T): T
}
