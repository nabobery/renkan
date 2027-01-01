package app.renkan.source

import app.renkan.discovery.SearchState
import app.renkan.library.Agreement
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.SourceLinkCounts
import app.renkan.library.storage.SourceLinkRefusal
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.SavedSearch
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import androidx.compose.ui.graphics.ImageBitmap
import app.renkan.catalog.SourceId
import kotlin.time.Instant
import kotlinx.coroutines.flow.StateFlow

/**
 * The sources the person set up with an extension and what one of them lists. A source is asked only
 * when the person does something here, opens one of its chapters or looks for new ones. Nothing it
 * lists is kept until a chapter is read or the title is added.
 */
interface Sources {
    val state: StateFlow<SourcesState>

    /** What each source has for the last [search]. A source that can no longer be asked is left out. */
    val found: StateFlow<SearchState<SearchedSource, ListedTitle>>

    /** Sets up [offer] for the server at [address], signing in with [key], and lists what it has. */
    fun setUp(offer: SourceOffer, address: String, key: String)

    /** Sets up [offer], which reads websites, lets it use [sites] and lists what it has. */
    fun setUpWebsite(offer: SourceOffer, sites: Set<SiteOrigin>)

    /** Lets a website source use [site] as well. Nothing that failed before is asked again by itself. */
    fun approveSite(source: SourceInstanceId, site: SiteOrigin)

    /** Takes that back, which ends what the source still does. */
    fun removeSite(source: SourceInstanceId, site: SiteOrigin)

    /** Shows the pages of [source]'s sites, where the person can sign in. Nothing changes when they leave without. */
    fun signIn(source: SourceInstanceId)

    /** Forgets how the person signed in to [source]'s sites, which ends what it still does. */
    fun signOut(source: SourceInstanceId)

    fun changeKey(source: SourceInstanceId, key: String)

    /**
     * Asks the key store again whether it can give the key, for every source it keeps from starting. Nothing it keeps
     * is changed. Does nothing while a check runs or just after one ended.
     */
    fun checkKeyStore()

    fun setEnabled(source: SourceInstanceId, enabled: Boolean)

    /** Uses the extension that [source]'s standing names from now on, if that is still what it was when shown. */
    fun reconnect(source: ConfiguredSource)

    /**
     * Lists what [source] has, or stops asking for anything when it is null. Everything asked while
     * browsing it goes to the connection it has now, so once that ends it has to be browsed again.
     */
    fun browse(source: SourceInstanceId?)

    fun list(query: SourceQuery)

    /** Keeps [filters] for the next search of the source browsed. */
    fun choose(filters: List<FilterChoice>)

    /** Asks again what the source browsed offers. */
    fun loadFilters()

    /** Keeps the search shown for its source under [name], in place of one of that name. */
    fun saveSearch(name: String)

    fun deleteSearch(search: SavedSearch)

    /**
     * The image at [address], which [source] gave as a cover in [visit], at a size for lists, or null when there
     * is none to show, also once that visit is over. With [from], only that connection of the source is asked. While a
     * site it needs is not allowed, this waits until one that was refused is, and then asks again.
     */
    suspend fun cover(source: SourceInstanceId, address: String, from: Long? = null, visit: Long): ImageBitmap?

    /** Lists the next part. Does nothing while something is listed or when there is none. */
    fun more()

    /** Shows the chapters of [title], or the list again when it is null, unless [visit], where it was chosen, is over. */
    fun open(title: ListedTitle?, visit: Long)

    /** Asks again for what failed last in [visit], unless it is over. */
    fun retry(visit: Long)

    /**
     * Searches every source that can be asked for [text], or forgets the last search when it is
     * blank. A link to a title is looked up only in the sources set up for its server.
     */
    fun search(text: String)

    /** Lists the next part of what [source] found. */
    fun searchMore(source: SearchedSource)

    /** Asks [source] again for the part that failed. */
    fun retrySearch(source: SearchedSource)

    /** Ends what the search still asks for and keeps what was found, once the person leaves it. */
    fun pauseSearch()

    /** Asks for what [pauseSearch] ended, once the person sees the search again. */
    fun resumeSearch()

    /** Shows the chapters of [title], which [source] found. Going back from it ends browsing [source]. */
    fun openFound(source: SearchedSource, title: ListedTitle)

    /** Adds the title shown to the library. With another one of the same name there, asks first unless [allowSameTitle]. */
    fun add(allowSameTitle: Boolean = false)

    /** Takes back an [add] that asked. */
    fun declineSameTitle()

    /** Opens a chapter of the title shown for reading, without adding the title to the library. */
    fun read(chapterKey: String)

    /**
     * Starts a link for [editionId], a title from a backup, as the window that showed it saw it: the
     * listing [PendingSourceLink.listingVersion] and the one category it revealed. Browse that source
     * to find the title, then [confirmLink] writes it. The visit ends on [cancelLink], when the person
     * leaves the flow, or on any change of the source, and the write checks all of it again.
     */
    fun linkToSource(request: PendingSourceLink) = Unit

    /** Browses [source] to find the pending link's title, once the person chose the collection's source. */
    fun chooseLinkSource(source: SourceInstanceId) = Unit

    /** Links the title shown to the pending link's title, after the person confirmed the counts. */
    fun confirmLink() = Unit

    /** Ends the pending link and what it agreed to, keeping what the source lists. Nothing is stored. */
    fun cancelLink() = Unit

    /** Links one of [OpenedTitle.matches] to the title shown instead of storing the source's edition. */
    fun linkMatch(editionId: EditionId) = Unit

    /** Keeps the title shown apart from every match, so Read or Add store the source's edition as usual. */
    fun keepApart() = Unit

    /** Looks for new chapters of [editionId], which is in the library. The library says what was found. */
    fun refresh(editionId: EditionId)

    fun dismissNotice()
}

/**
 * [loaded] is false until the extensions were checked, since nothing says before whether a source can
 * be asked. [available] is false when that check failed, so no source can be used or set up until
 * Renkan restarts. [unread] is true while the sources could not be read, so nothing else here says
 * which there are. [offers] are the sources of installed extensions that Renkan knows how to set up.
 * [notice] says why the last change failed.
 */
data class SourcesState(
    val loaded: Boolean = false,
    val available: Boolean = true,
    val unread: Boolean = false,
    val sources: List<ConfiguredSource> = emptyList(),
    val offers: List<SourceOffer> = emptyList(),
    /** Installed extensions, by name, whose repository lists a newer version. They offer nothing until updated. */
    val needingUpdate: List<String> = emptyList(),
    val browsing: Browsing? = null,
    val notice: String? = null,
    /** The link being set up from the library, or null when there is none. */
    val link: PendingSourceLink? = null,
    val linkSourceSelection: LinkSourceSelection? = null,
    /** Whether the key store is being checked, so Check again waits for that check. */
    val checkingKeyStore: Boolean = false,
)

/** A choice is available only once the collection is known to follow no source. */
enum class LinkSourceSelection { Checking, Choosing }

/**
 * A source that [origin]'s version of [packageName] provides. [sites] are the websites its repository
 * names for it, or null when it needs the person's own server.
 */
data class SourceOffer(
    val packageName: String,
    val origin: SourceOrigin,
    val sourceId: SourceId,
    val name: String,
    val language: String,
    val sites: List<SiteOrigin>? = null,
)

data class ConfiguredSource(
    val id: SourceInstanceId,
    val name: String,
    /** The address of the person's server, or empty for a source that reads [website]. */
    val server: String,
    val standing: SourceStanding,
    /** Which connection the person sees, so a choice about it is refused once it changed. */
    val connection: Long,
    val packageName: String,
    val website: WebsiteAccess? = null,
)

/**
 * What a website source may use. [asked] are sites it asked for that the person did not allow, since the app started.
 * [signInUnknown] says the key store could not say whether a sign-in is kept, so one may be, and signing out, which
 * needs no key, is offered.
 */
data class WebsiteAccess(val sites: List<SiteOrigin>, val asked: List<SiteOrigin> = emptyList(), val signedIn: Boolean = false, val signInUnknown: Boolean = false)

/** Whether a configured source can be asked. */
sealed interface SourceStanding {
    data object Ready : SourceStanding
    data object Off : SourceStanding

    /** This device has no key for it. */
    data object KeyMissing : SourceStanding

    /** This device's key store could not answer because of [problem], so how the person signs in to it can't be read now. It is kept. */
    data class KeyStoreUnavailable(val problem: KeyStoreProblem) : SourceStanding

    /** The extension it was set up with is not installed, or its repository is off. */
    data object ExtensionMissing : SourceStanding

    /** Both of these: the person turned it off, and its extension is missing. */
    data object OffWithoutExtension : SourceStanding

    /** The file of its extension is damaged or missing. */
    data object ExtensionDamaged : SourceStanding

    /** The file of its extension could not be read when Renkan started, and is looked at again when it next starts. */
    data object ExtensionUnreadable : SourceStanding

    /** Its extension uses the Keiyoushi Runtime, beside which no source runs yet. */
    data object RuntimeUnsupported : SourceStanding

    /** Renkan could not check the extensions when it started, so it uses none. */
    data object ExtensionsUnavailable : SourceStanding

    /** An extension of the same name is installed from [origin] at [address], not from [before]. */
    data class OtherExtension(val origin: SourceOrigin, val address: String, val before: String) : SourceStanding
}

internal val SourceStanding.status: SourceStatus?
    get() = when (this) {
        SourceStanding.Ready -> null
        SourceStanding.RuntimeUnsupported -> SourceStatus.Unsupported
        is SourceStanding.KeyStoreUnavailable -> problem.sourceProblem.status
        is SourceStanding.OtherExtension -> SourceStatus.Denied
        SourceStanding.Off, SourceStanding.KeyMissing, SourceStanding.ExtensionMissing, SourceStanding.OffWithoutExtension,
        SourceStanding.ExtensionDamaged, SourceStanding.ExtensionUnreadable, SourceStanding.ExtensionsUnavailable -> SourceStatus.Unavailable
    }

/**
 * Whether what the person already sees of the source may go on. A damaged or unreadable file only
 * keeps its extension from starting, not from finishing what it was started for.
 */
internal val SourceStanding.mayGoOn: Boolean
    get() = this == SourceStanding.Ready || this == SourceStanding.ExtensionDamaged || this == SourceStanding.ExtensionUnreadable

/** A configured source as it was when searched. What it found is not offered once it is connected to another extension. */
data class SearchedSource(val id: SourceInstanceId, val connection: Long)

/** What [source] lists for [query] so far. [problem] is why the last part is missing. */
data class Browsing(
    val source: SourceInstanceId,
    val query: SourceQuery = SourceQuery.Popular,
    val titles: List<ListedTitle> = emptyList(),
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val problem: SourceProblem? = null,
    val opened: OpenedTitle? = null,
    /** Whether only [opened] is shown, because it came from a search of all sources or a link. */
    val titleOnly: Boolean = false,
    /** The only connection of the source that what is shown may come from. */
    val connection: Long? = null,
    /**
     * Which visit of the source this is. A visit ends when the source asks as another account, also when its site ended
     * the sign-in, and nothing listed in one is shown or asked for in another.
     */
    val visit: Long = 0,
    /** What the source offers, once it said so, or [offersProblem] why it did not. */
    val offers: SourceAbilities? = null,
    val offersProblem: SourceProblem? = null,
    /** What the next search is narrowed with. */
    val filters: List<FilterChoice> = emptyList(),
    val saved: List<SavedSearch> = emptyList(),
)

/** Only a completed lookup can establish that a source edition may be stored without asking. */
sealed interface MatchLookup {
    val matches: List<SourceLinkMatch> get() = emptyList()

    data object Checking : MatchLookup
    data class Known(override val matches: List<SourceLinkMatch> = emptyList()) : MatchLookup
    data class Failed(override val matches: List<SourceLinkMatch> = emptyList()) : MatchLookup
}

/** One title with its [chapters] in reading order once they are known. */
data class OpenedTitle(
    val title: ListedTitle,
    val chapters: List<RemoteChapterListing>? = null,
    val details: TitleDetails = TitleDetails(),
    val loading: Boolean = false,
    val problem: SourceProblem? = null,
    /** Whether it is in the library. */
    val added: Boolean = false,
    /** Whether adding it waits for the person, since the library has another edition of this name. */
    val asksSameTitle: Boolean = false,
    /** What this title would become as a link to the pending title, when it can be linked. */
    val link: SourceLinkChoice? = null,
    /** Why it cannot be linked, when the person asked to, so they hear which it is. */
    val linkRefusal: SourceLinkRefusal? = null,
    /** The imported titles Read or Add would find before storing an edition of this one. */
    val matchLookup: MatchLookup = MatchLookup.Known(),
    /** Whether the person kept this title apart from every match. */
    val keepsApart: Boolean = false,
) {
    val matches: List<SourceLinkMatch> get() = matchLookup.matches
}

/**
 * The title a link is being set up for, and what the window that showed it agreed to.
 *
 * A link the library started and the person hasn't confirmed stays while they browse sources for its
 * title, and ends when they cancel it, leave the link flow, or the source it was found with changes.
 * Once confirmed, or when chosen from a match on the title shown, leaving that title ends [agreement]:
 * opening another title, going back to the list, or leaving the source.
 *
 * The write checks [agreement] inside its transaction. A link left before that check is refused with
 * fixed words and nothing is written. One left after it is written and read back, since a link handed to
 * the database finishes.
 */
data class PendingSourceLink(
    val editionId: EditionId,
    val hiddenCategory: CategoryId?,
    val listingVersion: Long,
    val agreement: Agreement,
)

/** What the title being browsed would become if it were linked, with the numbers the person confirms. */
data class SourceLinkChoice(
    val editionId: EditionId,
    val title: String,
    val collectionNumber: Int,
    val firstImported: Instant,
    val counts: SourceLinkCounts,
)

/** An imported title Read or Add would find before storing the source's edition, with where it came from. */
data class SourceLinkMatch(
    val editionId: EditionId,
    val title: String,
    val collectionNumber: Int,
    val firstImported: Instant,
)
