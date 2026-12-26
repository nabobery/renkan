package app.renkan.library.refresh

import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryWriter

/** What the title's listing added and its rule requested in the same write. */
data class RefreshChanges(val newChapters: Int, val downloadsQueued: Int)

/** Where a run of [LibraryRefresh] gets a title's chapters. The gateway of ADR 0012 implements it. */
interface RefreshSource {
    /**
     * Asks the source of [editionId], which is in the library, for its chapters, in the foreground when
     * [askedByPerson] and in the background otherwise. [admit] runs once the source is held, just before it is
     * asked, and what it throws ends the call. Stores the listing, the downloads its rules ask for and what
     * [alsoStore] writes in one library write, which nothing else is asked within; what [alsoStore] throws stores
     * none of it.
     *
     * @throws app.renkan.source.SourceFailure when the source does not answer or may not be asked, also once the
     *   title left the library.
     * @throws app.renkan.source.SourcePreemptedException in the background, when the person needed the source's process.
     * @throws app.renkan.source.AccountChangedException in the background, when the source got another account meanwhile.
     * @throws ListingRefusedException when the library refused what the source listed. Nothing was stored.
     */
    suspend fun <T> refreshTitle(editionId: EditionId, askedByPerson: Boolean, admit: suspend () -> Unit, alsoStore: (LibraryWriter, RefreshChanges) -> T): T
}

/** The library refused a title's listing, such as one that repeats a chapter key. It names nothing of the source. */
class ListingRefusedException(cause: Throwable? = null) : Exception("The library refused the source's listing.", cause)
