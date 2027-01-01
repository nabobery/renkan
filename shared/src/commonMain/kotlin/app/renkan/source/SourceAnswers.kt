package app.renkan.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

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

/** How an action ended. The specific problem or standing supplies the explanation and recovery. */
internal enum class SourceStatus { Unsupported, Unavailable, Denied, TimedOut, Cancelled, Failed }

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

    /** The source asked for an address outside its server, or one no website may have. */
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

    /** The source asked for a site the person has not let it use. */
    OriginNotApproved,

    /** The source's extension uses the Keiyoushi Runtime, beside which no source runs yet. */
    RuntimeUnsupported,

    /**
     * This device's key store is locked, so how the person signs in to the source can't be read. Renkan says so itself;
     * an extension never can, so its explanation can be trusted.
     */
    KeyStoreLocked,

    /** This device's key store refused Renkan access. Renkan says so itself, as for [KeyStoreLocked]. */
    KeyStoreDenied,

    /** This system's key store can't be used, or there is none Renkan supports. Renkan says so itself, as for [KeyStoreLocked]. */
    KeyStoreUnavailable,

    /** The host refused permission to start a source. Only the host can report this. */
    PermissionDenied,

    /** A cancelled request whose screen is still open. Never sent by an extension. */
    Cancelled,

    /** The host cannot start this source at all, regardless of the operation requested. */
    HostUnsupported,

    /** The key store can't unlock the key Renkan keeps in it, as after a Windows password reset. Renkan says so itself, as for [KeyStoreLocked]. */
    KeyStoreUnreadable,
}

internal val SourceProblem.status: SourceStatus
    get() = when (this) {
        SourceProblem.Unsupported, SourceProblem.HostUnsupported, SourceProblem.RuntimeUnsupported -> SourceStatus.Unsupported
        SourceProblem.Unavailable, SourceProblem.KeyStoreUnavailable, SourceProblem.KeyStoreLocked, SourceProblem.KeyStoreUnreadable -> SourceStatus.Unavailable
        SourceProblem.NotPermitted, SourceProblem.AddressRefused, SourceProblem.OriginNotApproved, SourceProblem.SignInNeeded,
        SourceProblem.PermissionDenied, SourceProblem.KeyStoreDenied -> SourceStatus.Denied
        SourceProblem.TimedOut -> SourceStatus.TimedOut
        SourceProblem.Cancelled -> SourceStatus.Cancelled
        SourceProblem.NotFound, SourceProblem.TooManyRequests, SourceProblem.ServerFailed, SourceProblem.Unreachable,
        SourceProblem.InsecureConnection, SourceProblem.TooLarge, SourceProblem.Failed, SourceProblem.FiltersChanged -> SourceStatus.Failed
    }

/** Whether another explicit attempt here can help, including after allowing a site or signing in. */
internal val SourceProblem.canRetry: Boolean
    get() = when (status) {
        SourceStatus.Unsupported -> false
        SourceStatus.Unavailable -> this == SourceProblem.KeyStoreLocked
        SourceStatus.Denied -> this == SourceProblem.OriginNotApproved || this == SourceProblem.SignInNeeded || this == SourceProblem.KeyStoreDenied
        SourceStatus.TimedOut, SourceStatus.Cancelled -> true
        SourceStatus.Failed -> this != SourceProblem.FiltersChanged
    }

/** Why the key store could not answer now. Each may pass, so none of them means there is no secret. */
enum class KeyStoreProblem(internal val reason: String) {
    /** The store is locked, as before the person signs in to it. */
    Locked("is locked"),

    /** The person or the system refused Renkan access. */
    Denied("refused access"),

    /** The store is not running or failed. */
    Unavailable("cannot be reached"),

    /**
     * The store holds Renkan's key but can't unlock it, as Windows answers after the account's password was reset
     * instead of changed. It may never pass, yet nothing says it won't, so it means no more than the others.
     */
    Unreadable("cannot unlock its key"),
}

/** What a source whose secret the key store could not give fails with. */
val KeyStoreProblem.sourceProblem: SourceProblem
    get() = when (this) {
        KeyStoreProblem.Locked -> SourceProblem.KeyStoreLocked
        KeyStoreProblem.Denied -> SourceProblem.KeyStoreDenied
        KeyStoreProblem.Unavailable -> SourceProblem.KeyStoreUnavailable
        KeyStoreProblem.Unreadable -> SourceProblem.KeyStoreUnreadable
    }

/** Why the key store could not answer, when that is what kept a source from answering, or null. */
val SourceProblem.keyStoreProblem: KeyStoreProblem?
    get() = KeyStoreProblem.entries.firstOrNull { it.sourceProblem == this }

/** A failure that says why a source did not answer. */
interface HasSourceProblem {
    val problem: SourceProblem
    val notStarted: Boolean get() = false
}

fun Throwable.sourceProblem(): SourceProblem = when (this) {
    is HasSourceProblem -> if (notStarted && problem == SourceProblem.Unsupported) SourceProblem.HostUnsupported else problem
    is TimeoutCancellationException -> SourceProblem.TimedOut
    is CancellationException -> SourceProblem.Cancelled
    else -> SourceProblem.Failed
}

/** What to tell the person, who can usually try again. */
fun SourceProblem.explanation(): String = when (this) {
    SourceProblem.SignInNeeded -> "The source didn't accept how you're signed in to it. Change its key or sign in again under Sources."
    SourceProblem.PermissionDenied -> "This device denied permission to start the source. Check the device's restrictions on Renkan."
    SourceProblem.Cancelled -> "Cancelled."
    SourceProblem.NotPermitted -> "The account for this source may not open this."
    SourceProblem.NotFound -> "The source no longer has this."
    SourceProblem.TooManyRequests -> "The server has had too many requests. Wait a moment and try again."
    SourceProblem.ServerFailed -> "The server has a problem. Try again later."
    SourceProblem.Unreachable -> "Renkan couldn't reach the server. Check the connection and that the server is running."
    SourceProblem.InsecureConnection -> "Renkan needs a secure connection, and the server's couldn't be verified."
    SourceProblem.TimedOut -> "The source took too long to answer."
    SourceProblem.AddressRefused -> "The extension asked for an address that Renkan doesn't let this source use."
    SourceProblem.TooLarge -> "The source sent more than Renkan accepts."
    SourceProblem.HostUnsupported -> "Renkan can't run this source on this device."
    SourceProblem.Unsupported -> "This source needs something Renkan doesn't support yet."
    SourceProblem.Unavailable -> "This source can't be used now. It or its extension was turned off, changed or removed, or the extension's file can't be used."
    SourceProblem.Failed -> "The extension couldn't read what the source sent."
    SourceProblem.FiltersChanged -> "The source no longer offers a filter this search uses. Choose the filters again."
    SourceProblem.OriginNotApproved -> "The source needs a site you haven't allowed. Choose which sites it may use under Sources, then try again."
    SourceProblem.RuntimeUnsupported -> "This source's extension uses the Keiyoushi Runtime, which Renkan can't run for reading yet."
    SourceProblem.KeyStoreLocked -> "This device's key store is locked, so Renkan can't read how you sign in to this source. Unlock it, then try again."
    SourceProblem.KeyStoreDenied -> "The system key store refused Renkan, so Renkan can't read how you sign in to this source. Try again, or check that you're signed in to the same user account as before."
    SourceProblem.KeyStoreUnavailable -> "This device's key store can't be used, so Renkan can't read how you sign in to this source."
    SourceProblem.KeyStoreUnreadable ->
        "Windows can't unlock the key that Renkan keeps in this device's key store, so Renkan can't read how you sign in to this source. This can happen after a Windows password was reset instead of changed."
}
