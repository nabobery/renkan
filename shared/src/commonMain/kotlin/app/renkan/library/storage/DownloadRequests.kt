package app.renkan.library.storage

import app.renkan.library.downloads.NextUnreadChapter
import kotlin.jvm.JvmInline
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** One request to download a chapter. A chapter asked for again after its request was cancelled gets a new ID. */
@JvmInline
value class DownloadRequestId(val value: String) {
    init {
        require(Uuid.parseOrNull(value)?.toString() == value) { "A request ID is a lowercase UUID." }
    }

    companion object {
        fun random() = DownloadRequestId(Uuid.random().toString())
    }
}

/** Who asked for a download. A person asking for what a rule asked for makes it the person's. */
enum class DownloadOrigin(internal val code: String) {
    Person("person"),
    Rule("rule"),
}

enum class DownloadState(internal val code: String) {
    Queued("queued"),
    Waiting("waiting"),
    Paused("paused"),
    Failed("failed"),
}

/** Why a source refused a download for now. Waiting spends no attempt, and the request goes on once the cause is gone. */
enum class DownloadWait(internal val code: String) {
    SignInNeeded("sign_in_needed"),
    SiteNotApproved("site_not_approved"),

    /** The source, its extension or its repository is missing, or its extension has not passed its trial. */
    SourceUnavailable("source_unavailable"),
    SourceTurnedOff("source_turned_off"),
    RuntimeUnsupported("runtime_unsupported"),

    /**
     * The source has another account than the one the chapter's pages were downloaded as. Only the person's own
     * [DownloadRequestsWriter.confirm], their own [DownloadRequestsWriter.enqueue] of the chapter, or cancelling it ends this
     * wait: pausing, resuming and removing the edition leave it as it is.
     */
    AccountChanged("account_changed"),
}

enum class DownloadPause(internal val code: String) {
    ByPerson("by_person"),

    /** The chapter's edition was removed from the library. Its downloads are kept. */
    EditionRemoved("edition_removed"),
}

enum class DownloadFailure(internal val code: String) {
    /** The chapter could not be opened, or one of its pages read, in the attempts allowed. */
    RetriesExhausted("retries_exhausted"),

    /** The source lists other pages for the chapter than the request downloads. The person can use the new pages. */
    PagesChanged("pages_changed"),
}

sealed interface DownloadStatus {
    val state: DownloadState

    /** Ready to download, at [nextAttemptAt] at the earliest when an attempt failed. */
    data class Queued(val nextAttemptAt: Instant? = null) : DownloadStatus {
        override val state get() = DownloadState.Queued
    }

    data class Waiting(val reason: DownloadWait) : DownloadStatus {
        override val state get() = DownloadState.Waiting
    }

    data class Paused(val reason: DownloadPause) : DownloadStatus {
        override val state get() = DownloadState.Paused
    }

    data class Failed(val reason: DownloadFailure) : DownloadStatus {
        override val state get() = DownloadState.Failed
    }
}

/**
 * A chapter to download. [position] is its place in the queue, counted from 0. [revisionId] names the pages it
 * downloads, or is null until the chapter's pages are first known.
 */
data class DownloadRequest(
    val id: DownloadRequestId,
    val chapterId: ChapterId,
    val revisionId: ManifestRevisionId?,
    val position: Int,
    val status: DownloadStatus,
    val attempts: Int,
    val origin: DownloadOrigin,
    val requestedAt: Instant,
)

/** That the person was shown [source] as the account [token], and asked to download as it. */
data class AccountConfirmation(val source: SourceInstanceId, val token: AccountToken)

/** How one attempt to download a request ended. */
sealed interface DownloadOutcome {
    /** Every page is kept. The request is done and leaves the queue. */
    data object Downloaded : DownloadOutcome

    /** The attempt failed and counts. The request stays in its place and is tried again from [at]. */
    data class RetryAt(val at: Instant) : DownloadOutcome

    /** The source refused for now. Nothing counts. */
    data class Wait(val reason: DownloadWait) : DownloadOutcome

    /** The attempt failed and counts, and the request waits for the person. */
    data class Fail(val reason: DownloadFailure) : DownloadOutcome
}

interface DownloadRequestsReader {
    /** Every request in queue order. */
    fun requests(): List<DownloadRequest>

    fun request(id: DownloadRequestId): DownloadRequest?

    fun requestFor(chapterId: ChapterId): DownloadRequest?

    /** The source chapters of one title in listing order, with their current reading and download facts. */
    fun candidates(editionId: EditionId): List<NextUnreadChapter>

    /**
     * The first queued request of an edition in the library, in queue order, that may be tried at [now], of a source
     * other than those [skipping] names. On a [metered] network, skip titles that require unmetered access.
     * A request whose chapter has a copy being deleted waits until it is gone.
     */
    fun next(now: Instant, skipping: Set<SourceInstanceId> = emptySet(), metered: Boolean = false): DownloadRequest?
}

/**
 * Keeps the queue of chapters to download on this device. Every change of a request names its ID and the state the
 * caller saw it in, and does nothing, returning false, when the request is gone or in another state. See ADR 0030.
 */
interface DownloadRequestsWriter : DownloadRequestsReader {
    /**
     * Asks for [chapters], in that order, at the end of the queue, and returns their requests. A chapter that has a
     * request keeps it with its place and state. One asked for by a person becomes the person's. With [confirmed], which
     * only the person gives, each request goes on as that account, as [confirm] does.
     *
     * @throws DownloadRequestStaleException when a chapter is missing, its edition is not in the library, or it is not of
     *   the source [confirmed] names. Nothing is stored then.
     */
    fun enqueue(chapters: List<ChapterId>, origin: DownloadOrigin, at: Instant, confirmed: AccountConfirmation? = null): List<DownloadRequest>

    /**
     * Records how an attempt ended. Applies only to a request that is still queued, so [expected] other than
     * [DownloadState.Queued] does nothing. [DownloadOutcome.RetryAt] also does nothing for an edition not in the library.
     */
    fun finish(id: DownloadRequestId, expected: DownloadState, outcome: DownloadOutcome): Boolean

    /**
     * Makes a failed request download the pages of [revisionId]. Does nothing unless [expected] is [DownloadState.Failed].
     *
     * @throws DownloadRequestStaleException when [revisionId] is not a revision of the request's chapter.
     */
    fun usePages(id: DownloadRequestId, expected: DownloadState, revisionId: ManifestRevisionId): Boolean

    /**
     * Records that the request downloads the pages of [revisionId], once: only while it names no revision yet, in any state.
     *
     * @throws DownloadRequestStaleException when [revisionId] is not a revision of the request's chapter.
     */
    fun pinPages(id: DownloadRequestId, expected: DownloadState, revisionId: ManifestRevisionId): Boolean

    /** Pauses a queued or waiting request for the person. A request waiting on [DownloadWait.AccountChanged] stays as it is. */
    fun pause(id: DownloadRequestId, expected: DownloadState): Boolean

    /**
     * Queues a paused or waiting request of an edition in the library again, while it is still [expected], its reason
     * included. Its attempts still count. A request waiting on [DownloadWait.AccountChanged] stays as it is: [confirm] ends that.
     */
    fun resume(id: DownloadRequestId, expected: DownloadStatus): Boolean

    /**
     * Queues again a request of an edition in the library that waits on [DownloadWait.AccountChanged], and makes what its
     * copy kept count as [confirmed]'s account, so the download goes on as it. Its attempts still count.
     *
     * @throws DownloadRequestStaleException when the request's chapter is not of the source [confirmed] names.
     */
    fun confirm(id: DownloadRequestId, confirmed: AccountConfirmation): Boolean

    /** Queues a failed request of an edition in the library again with no attempts spent. Does nothing unless [expected] is [DownloadState.Failed]. */
    fun retry(id: DownloadRequestId, expected: DownloadState): Boolean

    /** Moves the request to [position], or to the end when the queue is shorter. */
    fun moveTo(id: DownloadRequestId, expected: DownloadState, position: Int): Boolean

    /** Deletes the request. Its downloaded pages stay. */
    fun cancel(id: DownloadRequestId, expected: DownloadState): Boolean

    /** Pauses every queued and waiting request for the person but those waiting on [DownloadWait.AccountChanged], and returns how many. */
    fun pauseAll(): Int

    /** Queues every request the person paused of an edition in the library again, and returns how many. */
    fun resumeAll(): Int

    /**
     * Pauses the edition's requests, because it was removed, and returns how many. Failed requests and those waiting on
     * [DownloadWait.AccountChanged] stay as they are.
     */
    fun pauseFor(editionId: EditionId): Int

    /**
     * Makes every request of [source] that would continue a partial copy kept as another account than [token] wait on
     * [DownloadWait.AccountChanged], whatever its state, and returns how many. A failed request loses its reason. The
     * download would wait once it began anyway; this shows it before.
     */
    fun awaitAccount(source: SourceInstanceId, token: AccountToken): Int

    /**
     * Queues again every waiting request of an edition in the library but those waiting on [DownloadWait.AccountChanged],
     * after something changed that may end their wait, and returns how many.
     */
    fun resumeWaiting(): Int
}

/** The chapter or revision a download names is not in the library as the caller expected. */
class DownloadRequestStaleException(message: String) : LibraryStaleStateException(message)
