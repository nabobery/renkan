package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.source.SourceQuery
import kotlin.jvm.JvmInline
import kotlin.time.Instant

/**
 * Permission to store what a source answers. It ends once the library stored that the source was
 * turned off or connected again, its repository was removed or turned off, or another version of its
 * extension became active. Replacing, removing or turning off the Keiyoushi Runtime ends it too.
 * Undoing such a change does not bring the permission back.
 */
data class SourceTicket(val sourceId: SourceInstanceId, val connection: Long, val extension: Sha256)

/** Permission to store one refresh of [editionId]. It also ends when another begins or the edition is removed. */
data class EditionRefreshTicket(val source: SourceTicket, val editionId: EditionId, val request: Long)

/**
 * What a refresh stored. [newChapterIds] are the chapters the source listed for the first time, in its order, also
 * those only a backup had until then, which keep their IDs. A chapter listed again after the source dropped it is
 * not new.
 */
data class RefreshedEdition(val newChapterIds: List<ChapterId>)

/** Where an edition comes from. */
data class RemoteEdition(
    val editionId: EditionId,
    val sourceId: SourceInstanceId,
    val seriesKey: String,
    val editionKey: String?,
    val refreshedAt: Instant,
)

/**
 * A chapter of a remote edition. It exists before any of its pages are known, and then has no
 * manifest revision. [position] is its place in the source's order when last [listed].
 */
data class RemoteChapter(
    val chapterId: ChapterId,
    val key: String,
    val name: String?,
    val position: Int,
    /** Whether the last listing still had it. A chapter the source dropped keeps its reading state. */
    val listed: Boolean,
    val number: String? = null,
    val groups: List<String> = emptyList(),
)

@JvmInline
value class SavedSearchId(val value: String)

/** A search of one source the person kept under [name]. */
data class SavedSearch(val id: SavedSearchId, val name: String, val query: SourceQuery.Search)

enum class RemoteAddOutcome {
    /** The edition is new to the library, with any reading done before it was added. */
    Added,

    /** The edition had been removed from the library and is back with the same identities. */
    Restored,

    /** The edition is in the library already and was left as it was. */
    AlreadyInLibrary,
}

/**
 * What [RemoteLibraryWriter.addEdition] made of a listing. [imported] says that the edition it found
 * came from a backup, whose membership only Add to library and Restore change.
 */
data class RemoteAddResult(val seriesId: SeriesId, val editionId: EditionId, val outcome: RemoteAddOutcome, val imported: Boolean = false)

/** The source is set up already, as [existing]. The write rolls back. */
class SourceInstanceExistsException(val existing: SourceInstanceId) : Exception("This source is set up already.")

/**
 * The edition the listing names came from a backup and is not a member that nothing removed, so
 * adding it would change what that backup says. Only Add to library and Restore change it. The write
 * rolls back, and nothing of the title is named.
 */
class ImportedEditionException : Exception("The title is kept separately in this library.")

interface RemoteLibraryReader {
    /** Every configured source in the order it was added, including those that cannot be used now. */
    fun sources(): List<SourceInstance>

    fun source(id: SourceInstanceId): SourceInstance?

    /**
     * Permission to ask [id] for something and store the answer. Ask outside any transaction. It
     * does not say that the extension can run: its file may be damaged, which the library does not
     * record, and its code decides whether it still has the source.
     *
     * @throws LibraryStaleStateException when the source is off, its repository is off or removed,
     *   or no version of its extension from that repository and signer is active.
     */
    fun sourceTicket(id: SourceInstanceId): SourceTicket

    /** The sites a website source may use. A source on the person's own server has none. */
    fun siteOrigins(id: SourceInstanceId): Set<SiteOrigin>

    /** Where [editionId] comes from, or null for an edition of local files. */
    fun remoteEdition(editionId: EditionId): RemoteEdition?

    /** The edition that has [chapterId], in the library or not, or null for a chapter of local files. */
    fun remoteEditionOf(chapterId: ChapterId): EditionId?

    /** Chapters in the source's order. One it no longer lists comes after the one that took its place. */
    fun remoteChapters(editionId: EditionId): List<RemoteChapter>

    /** Whether the source's last listing of its title has [chapterId], or null for a chapter that comes from no source. */
    fun isListed(chapterId: ChapterId): Boolean?

    /**
     * The editions in the library, from files or any source, whose series has the same title,
     * ignoring case and spacing, except titles from a backup that a hidden category conceals. Use it
     * to ask before adding, never to join entries.
     */
    fun editionsTitled(title: String): List<EditionId>

    /** Whether the edition [source] lists with these keys is in the library, and not only read before or removed. */
    fun isInLibrary(source: SourceInstanceId, seriesKey: String, editionKey: String?): Boolean

    /** The searches kept for [source], in the order they were first saved. */
    fun savedSearches(source: SourceInstanceId): List<SavedSearch>

    /**
     * What linking [editionId] to [source] with [listing] would do, read without writing: the chapters
     * that match, are new and are missing, or why it can't be linked. The checks are those
     * [linkImportedEdition] makes, and [hiddenCategory] is the one hidden category the window that
     * showed the title reveals.
     */
    fun sourceLinkOffer(editionId: EditionId, source: SourceInstanceId, listing: RemoteEditionListing, hiddenCategory: CategoryId? = null): SourceLinkOffer
}

/** A write that fails rolls back, even when its block catches the exception. */
interface RemoteLibraryWriter : RemoteLibraryReader {
    /**
     * Sets up a source that the repository of [origin] lists for the version of a package active with
     * its approval. Once it lists another version, the extension is updated first. Its library starts
     * empty, also when a source that lost its connection was configured the same way.
     *
     * A source without a server starts with [sites], which the person approved.
     *
     * @throws SourceInstanceExistsException when [origin] has a source with this [configuration].
     * @throws LibraryStaleStateException when the package is not approved from [origin], or its
     *   catalog does not list the source for the active version.
     */
    fun addSource(configuration: SourceConfiguration, origin: SourceOrigin, labels: SourceLabels, sites: Set<SiteOrigin> = emptySet()): SourceInstanceId

    /** Lets a website source use [site] as well. What it has open goes on. */
    fun approveSite(id: SourceInstanceId, site: SiteOrigin)

    /** Takes back the approval of [site], if there was one, and with it every permission given before. */
    fun removeSite(id: SourceInstanceId, site: SiteOrigin)

    /** Ends every permission given to [id] before, as when the person signed out of it. */
    fun endPermission(id: SourceInstanceId)

    /** Keeps [query] for [source] under [name], in place of one saved under the same name before. */
    fun saveSearch(source: SourceInstanceId, name: String, query: SourceQuery.Search): SavedSearchId

    fun deleteSavedSearch(id: SavedSearchId)

    fun setSourceLabels(id: SourceInstanceId, labels: SourceLabels)

    /** Turns the source off, which ends its requests, or on again. Turning it on connects it to nothing new. */
    fun setSourceEnabled(id: SourceInstanceId, enabled: Boolean)

    /**
     * Connects a source to [origin] and turns it on, because the person said it is the same source.
     * Its configuration and everything added from it stay.
     *
     * @throws SourceInstanceExistsException when [origin] has another source with its configuration.
     * @throws LibraryStaleStateException when its connection is not [expectedConnection] or its
     *   package is not approved from [origin], or its catalog does not list the source for the
     *   active version.
     */
    fun reconnectSource(id: SourceInstanceId, expectedConnection: Long, origin: SourceOrigin)

    /**
     * Adds [listing] as an edition of its own, with its chapters and without pages or file access,
     * or the one its keys name, with its identities and reading, when that was only read or removed.
     * An edition that came from a backup is never added, restored or changed: it is reported as in
     * the library when it is a member that nothing removed, and refused otherwise.
     *
     * @throws LibraryStaleStateException when [ticket] has ended.
     * @throws ImportedEditionException when the edition came from a backup and is not a member that
     *   nothing removed.
     */
    fun addEdition(ticket: SourceTicket, listing: RemoteEditionListing, at: Instant): RemoteAddResult

    /**
     * Stores [listing] without adding it to the library, so a chapter opened from a source can save
     * its place, and returns its edition. Opening one is when to call this, not finding it in a
     * search. An edition stored before stays as it is, whether it was added, only read or removed,
     * so update one that lacks the chapter with [beginOpening]. [addEdition] later adds it with the
     * same identities.
     *
     * @throws LibraryStaleStateException when [ticket] has ended.
     */
    fun keepForReading(ticket: SourceTicket, listing: RemoteEditionListing, at: Instant): EditionId

    /**
     * Permission to look for changes of an edition in the library, also without the person asking.
     *
     * @throws LibraryStaleStateException when the edition is local, removed or was never added, or
     *   as [sourceTicket].
     */
    fun beginRefresh(editionId: EditionId): EditionRefreshTicket

    /**
     * Permission to update an edition because the person opens it from its source, whether it is in
     * the library, only read or removed. Storing the update neither adds nor restores it. Removing
     * the edition meanwhile ends the permission, as it ends one from [beginRefresh].
     *
     * @throws LibraryStaleStateException when the edition is local, or as [sourceTicket].
     */
    fun beginOpening(editionId: EditionId): EditionRefreshTicket

    /**
     * Updates names, numbers and order and adds new chapters. A chapter [listing] lacks is kept as
     * no longer listed. Pages, progress, history and bookmarks stay as they are.
     *
     * @throws LibraryStaleStateException when [ticket] has ended.
     */
    fun refreshEdition(ticket: EditionRefreshTicket, listing: RemoteEditionListing, at: Instant): RefreshedEdition

    /**
     * Records that [chapterId] has [pageCount] pages, whose images are not known yet. The pages are
     * named by their place, never by an address, which may expire. [replacing] is the revision the
     * person chose to replace, which stays with its pages, or null for a chapter without pages.
     *
     * @throws LibraryStaleStateException when [ticket] has ended or is of another source, or the
     *   chapter's current revision is not [replacing].
     */
    fun storePages(ticket: SourceTicket, chapterId: ChapterId, replacing: ManifestRevisionId?, pageCount: Int): ManifestRevision

    /**
     * Returns the digest that every image of [pageId] must have: the one recorded before, or else
     * [sha256] of the first image that was read whole and passed its checks, which this records with
     * its [size] and [orientation].
     *
     * @throws LibraryStaleStateException when [ticket] has ended or is of another source, or the page
     *   is not in [revisionId] or that is no longer the chapter's current revision.
     */
    fun establishPage(
        ticket: SourceTicket,
        chapterId: ChapterId,
        revisionId: ManifestRevisionId,
        pageId: PageId,
        sha256: String,
        size: PageSize,
        orientation: PageOrientation,
    ): String

    /**
     * Links the imported title of [SourceLinkWrite] to the source of its ticket and stores what
     * [SourceLinkWrite.listing] lists now. The title keeps its ID, its imported origin, every imported
     * fact, the name the backup gave it and the membership the import stated, which
     * `remote_edition.added` copies. Chapters the listing names keep their IDs, claims, bookmarks and
     * history, and chapters it doesn't name get no record of the source.
     *
     * Every fact is checked again in this write: the ticket, the collection and its format, the source
     * ID text, the removal, that it shows in the listing that reveals
     * [SourceLinkWrite.hiddenCategory], that the title has neither a file nor a source, the source its
     * collection follows, the exact series key, an exact chapter key when the title has chapters,
     * that no edition of this source holds the series key under any edition key, and that the chapters
     * the title and the listing give now are counted as [SourceLinkWrite.counts] says.
     *
     * @throws LibraryStaleStateException when the ticket has ended, the listing is of another title,
     *   the title has a source already, or the counts the person confirmed are not the ones the title
     *   and the listing give now.
     * @throws SourceLinkNotEligibleException when the collection's format, the title's source ID, its
     *   removal, the listing that shows it, its file or its collection's source refuse it.
     * @throws SourceLinkNoOverlapException when the title has chapters and the listing names none.
     * @throws SourceLinkOwnedException when an edition of this source already has the series key.
     */
    fun linkImportedEdition(link: SourceLinkWrite): SourceLink
}

/** What a link keeps: which configured source an imported title follows now, and under which keys. */
data class SourceLink(
    val editionId: EditionId,
    val source: SourceInstanceId,
    val collection: ImportCollectionId,
    val seriesKey: String,
    val editionKey: String?,
)

/**
 * What one listing would do to the chapters a backup has for a title, by exact key: [matched] are its
 * chapters whose key is exactly an imported chapter's key, [added] the chapters the backup has no
 * chapter for, and [missing] the imported chapters the listing doesn't name.
 */
data class SourceLinkCounts(val matched: Int, val added: Int, val missing: Int)

/** What [listing] would do to chapters with [importedKeys], compared only for exact equality. */
fun sourceLinkCounts(importedKeys: Collection<String>, listing: RemoteEditionListing): SourceLinkCounts {
    val keys = importedKeys.toSet()
    val listed = HashSet<String>()
    var matched = 0
    for (chapter in listing.chapters) {
        listed += chapter.key
        if (chapter.key in keys) matched++
    }
    return SourceLinkCounts(matched = matched, added = listing.chapters.size - matched, missing = keys.count { it !in listed })
}

/**
 * What linking an imported title to a source would do with the listing the person found: the chapters
 * that match, are new and are missing, or why it can't be linked. A refusal is never silent, because
 * the person picked a title and hears which of the four it is.
 */
sealed interface SourceLinkOffer {
    /** The link is possible, with the numbers the person confirms. */
    data class Offer(val counts: SourceLinkCounts) : SourceLinkOffer

    /** The link would be refused, for [reason]. */
    data class Refused(val reason: SourceLinkRefusal) : SourceLinkOffer
}

/** Why a link the person asked for can't be written. Each says only what happened, naming nothing. */
enum class SourceLinkRefusal(val words: String) {
    /** Another edition of this source holds the series key, as a member, only read, removed or hidden. */
    KeptSeparately("The title is kept separately in this library."),

    /** The title has chapters and none of their keys is the listing's. */
    NoChapterInCommon("No chapter of the source is a chapter of the title."),

    /** The format, the source ID text, the removal, the revealing category, a file, or the collection's source. */
    NotEligible("The title can't be linked to this source."),

    /** The library changed since the listing the person saw. */
    LibraryChanged("The library changed, so the title wasn't linked. Try again."),
}

/**
 * A listing the person found, offered to link to [editionId]: the source it came from, the account and
 * the approved sites it was asked with, the permission that found it, what it listed, and the [counts]
 * the person was shown and confirmed for that listing.
 */
data class SourceLinkRequest(
    val editionId: EditionId,
    val source: SourceInstanceId,
    val account: Int,
    val sites: Set<SiteOrigin>,
    val ticket: SourceTicket,
    val listing: RemoteEditionListing,
    val counts: SourceLinkCounts,
    /** For a website, the account its session asked as, which the write checks against the session it has then. */
    val websiteAccount: AccountToken? = null,
)

/**
 * What a person found and agreed to: [listing] as the source of [ticket] lists it now, for the
 * imported title [editionId] of [collection], with the [counts] they confirmed for it. The membership
 * the write stores is the one the import states, which no caller supplies.
 */
data class SourceLinkWrite(
    val ticket: SourceTicket,
    val editionId: EditionId,
    val collection: ImportCollectionId,
    val listing: RemoteEditionListing,
    /** What the person was shown and confirmed. The write refuses the link when the library and the listing now give other counts. */
    val counts: SourceLinkCounts,
    /** The hidden category whose listing showed the title, or null for a title in none of them. */
    val hiddenCategory: CategoryId? = null,
    val at: Instant,
)

/** The title can't be linked as the library and its import are now. Nothing is written and nothing is named. */
class SourceLinkNotEligibleException : LibraryStaleStateException("The title can't be linked to this source.")

/**
 * The source changed since the listing the person found: another account, a permission ended, or a site
 * it used was taken back. Nothing is written, and the flow asks again from the start.
 */
class SourceLinkSourceChangedException : LibraryStaleStateException("The source changed, so the title wasn't linked. Try again.")

/** The title has chapters and none of their keys is a chapter's in this listing. */
class SourceLinkNoOverlapException : LibraryStaleStateException("No chapter of the source is a chapter of the title.")

/** An edition of this source already holds the series key, under some edition key. */
class SourceLinkOwnedException : LibraryImportConflictException("The title is kept separately in this library.")

/**
 * A listing names a key that another chapter of the same edition already holds. Nothing of the
 * listing is stored, and the chapters stored before stay as they are.
 */
class LinkedChapterKeyException : LibraryStaleStateException("A chapter key of this title is another chapter's.")
