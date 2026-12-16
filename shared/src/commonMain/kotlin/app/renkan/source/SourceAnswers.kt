package app.renkan.source

/**
 * A title as its source lists it. [key] finds it again in that source and says nothing elsewhere.
 * [cover] is an address only the source can be asked for.
 */
data class ListedTitle(val key: String, val title: String, val cover: String? = null)

/** One part of what a source lists. [hasMore] says whether asking for the next part makes sense. */
data class ListedTitles(val titles: List<ListedTitle>, val hasMore: Boolean)

/** A chapter as its source lists it. [number] is null when the source gives none. [groups] are who translated it. */
data class ListedChapter(val key: String, val name: String, val number: Float? = null, val groups: List<String> = emptyList())

/** A title's chapters from the first to the last. */
data class ListedChapters(val title: String, val chapters: List<ListedChapter>, val details: TitleDetails = TitleDetails())

/** What a source says about a title. [page] is its web page. */
data class TitleDetails(
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val status: TitleStatus? = null,
    val cover: String? = null,
    val page: String? = null,
)

enum class TitleStatus { Ongoing, Completed, Licensed, PublishingFinished, Cancelled, OnHiatus }

/** The longest text to search for, or link to open, in characters. */
const val MAX_SEARCH_TEXT = 4_096

/** What to list of a source. */
sealed interface SourceQuery {
    data object Popular : SourceQuery
    data object Latest : SourceQuery

    /** [filters] holds only what the person changed. */
    data class Search(val text: String, val filters: List<FilterChoice> = emptyList()) : SourceQuery
}

/** Why a source did not answer, as far as that decides what the person can do about it. */
enum class SourceProblem {
    /** The server wants someone to sign in, or no longer accepts how they did. */
    SignInNeeded,

    /** The account may not do this. */
    NotPermitted,
    NotFound,
    TooManyRequests,

    /** The server answered that it failed. */
    ServerFailed,

    /** Nothing answered at the address, such as without a network. */
    Unreachable,
    InsecureConnection,
    TimedOut,

    /** The source asked for an address outside the server it was set up for. */
    AddressRefused,
    TooLarge,

    /** The source needs something Renkan does not provide. */
    Unsupported,

    /** The source's extension cannot run now. */
    Unavailable,

    /** The extension failed in its own way, or answered something Renkan cannot read. */
    Failed,

    /** The source no longer has a filter the search was narrowed with. */
    FiltersChanged,
}

/** A failure that says why a source did not answer. */
interface HasSourceProblem {
    val problem: SourceProblem
}

fun Throwable.sourceProblem(): SourceProblem = (this as? HasSourceProblem)?.problem ?: SourceProblem.Failed

/** What to tell the person, who can usually try again. */
fun SourceProblem.explanation(): String = when (this) {
    SourceProblem.SignInNeeded -> "The server didn't accept the key for this source. Change the key under Sources."
    SourceProblem.NotPermitted -> "The account for this source may not open this."
    SourceProblem.NotFound -> "The source no longer has this."
    SourceProblem.TooManyRequests -> "The server has had too many requests. Wait a moment and try again."
    SourceProblem.ServerFailed -> "The server has a problem. Try again later."
    SourceProblem.Unreachable -> "Renkan couldn't reach the server. Check the connection and that the server is running."
    SourceProblem.InsecureConnection -> "Renkan needs a secure connection, and the server's couldn't be verified."
    SourceProblem.TimedOut -> "The source took too long to answer."
    SourceProblem.AddressRefused -> "The extension asked for an address outside this source's server, which Renkan doesn't allow."
    SourceProblem.TooLarge -> "The source sent more than Renkan accepts."
    SourceProblem.Unsupported -> "This source needs something Renkan doesn't support yet."
    SourceProblem.Unavailable -> "This source can't be used now. It or its extension was turned off, changed or removed."
    SourceProblem.Failed -> "The extension couldn't read what the source sent."
    SourceProblem.FiltersChanged -> "The source no longer offers a filter this search uses. Choose the filters again."
}
