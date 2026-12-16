package app.renkan.source

import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.catalog.SourceId
import kotlinx.coroutines.flow.StateFlow

/**
 * The sources the person set up with an extension and what one of them lists. A source is asked only
 * when the person does something here, opens one of its chapters or looks for new ones. Nothing it
 * lists is kept until a chapter is read or the title is added.
 */
interface Sources {
    val state: StateFlow<SourcesState>

    /** Sets up [offer] for the server at [address], signing in with [key], and lists what it has. */
    fun setUp(offer: SourceOffer, address: String, key: String)

    fun changeKey(source: SourceInstanceId, key: String)

    fun setEnabled(source: SourceInstanceId, enabled: Boolean)

    /** Uses the extension that [source]'s standing names from now on, if that is still what it was when shown. */
    fun reconnect(source: ConfiguredSource)

    /** Lists what [source] has, or stops asking for anything when it is null. */
    fun browse(source: SourceInstanceId?)

    fun list(query: SourceQuery)

    /** Lists the next part. Does nothing while something is listed or when there is none. */
    fun more()

    /** Shows the chapters of [title], or the list again when it is null. */
    fun open(title: ListedTitle?)

    /** Asks again for what failed last. */
    fun retry()

    /** Adds the title shown to the library. With another one of the same name there, asks first unless [allowSameTitle]. */
    fun add(allowSameTitle: Boolean = false)

    /** Takes back an [add] that asked. */
    fun declineSameTitle()

    /** Opens a chapter of the title shown for reading, without adding the title to the library. */
    fun read(chapterKey: String)

    /** Looks for new chapters of [editionId], which is in the library. The library says what was found. */
    fun refresh(editionId: EditionId)

    fun dismissNotice()
}

/** [offers] are the sources of installed extensions that Renkan knows how to set up. [notice] says why the last change failed. */
data class SourcesState(
    val loaded: Boolean = false,
    val sources: List<ConfiguredSource> = emptyList(),
    val offers: List<SourceOffer> = emptyList(),
    /** Installed extensions, by name, whose repository lists a newer version. They offer nothing until updated. */
    val needingUpdate: List<String> = emptyList(),
    val browsing: Browsing? = null,
    val notice: String? = null,
)

/** A source that [origin]'s version of [packageName] provides. */
data class SourceOffer(val packageName: String, val origin: SourceOrigin, val sourceId: SourceId, val name: String, val language: String)

data class ConfiguredSource(
    val id: SourceInstanceId,
    val name: String,
    /** The address of the person's server. */
    val server: String,
    val standing: SourceStanding,
    /** Which connection the person sees, so a choice about it is refused once it changed. */
    val connection: Long,
)

/** Whether a configured source can be asked. */
sealed interface SourceStanding {
    data object Ready : SourceStanding
    data object Off : SourceStanding

    /** This device has no key for it. */
    data object KeyMissing : SourceStanding

    /** The extension it was set up with is not installed, or its repository is off. */
    data object ExtensionMissing : SourceStanding

    /** An extension of the same name is installed from [origin] at [address], not from [before]. */
    data class OtherExtension(val origin: SourceOrigin, val address: String, val before: String) : SourceStanding
}

/** What [source] lists for [query] so far. [problem] is why the last part is missing. */
data class Browsing(
    val source: SourceInstanceId,
    val query: SourceQuery = SourceQuery.Popular,
    val titles: List<ListedTitle> = emptyList(),
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val problem: SourceProblem? = null,
    val opened: OpenedTitle? = null,
)

/** One title with its [chapters] in reading order once they are known. */
data class OpenedTitle(
    val title: ListedTitle,
    val chapters: List<RemoteChapterListing>? = null,
    val loading: Boolean = false,
    val problem: SourceProblem? = null,
    /** Whether it was added to the library from here. */
    val added: Boolean = false,
    /** Whether adding it waits for the person, since the library has another edition of this name. */
    val asksSameTitle: Boolean = false,
)
