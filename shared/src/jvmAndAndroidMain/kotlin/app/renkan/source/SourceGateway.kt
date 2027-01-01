package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.activation.Sha256
import app.renkan.library.Agreement
import app.renkan.library.ChapterRequirement
import app.renkan.library.RemoteChapters
import app.renkan.library.RemoteLinks
import app.renkan.library.downloads.DownloadRules
import app.renkan.library.titleInLibrary
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageDigests
import app.renkan.library.index.PageSink
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePageSource
import app.renkan.library.index.RemotePages
import app.renkan.library.refresh.ListingRefusedException
import app.renkan.library.refresh.RefreshChanges
import app.renkan.library.refresh.RefreshSource
import app.renkan.library.refresh.scheduleDownloads
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.EditionRefreshTicket
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.LinkedChapterKeyException
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PageToKeep
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.ReconnectionResult
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.RemoteAddResult
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.RemoteLibraryWriter
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.SourceLinkSourceChangedException
import app.renkan.library.storage.SourceInstance
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceTicket
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A title's chapters as [ticket]'s source listed them, ready to be stored while that permission lasts
 * and the source keeps its [account].
 */
class TitleListing internal constructor(
    val ticket: SourceTicket,
    val listing: RemoteEditionListing,
    internal val account: Int,
    val details: TitleDetails = TitleDetails(),
    val inLibrary: Boolean = false,
    /** The sites the source was allowed to use when it was asked, which a link checks again. */
    val sites: Set<SiteOrigin> = emptySet(),
    /** For a website, the account its session made the request as, which a link is stored only while it still does. */
    internal val websiteAccount: AccountToken? = null,
)

/** The library has another edition titled [title], which may be the same one from elsewhere. */
class SameTitleException(val title: String) : Exception("The library has another edition with this title.")

/**
 * Asks the configured sources and stores what they answer. Nothing is asked within a transaction.
 * Every call first gets the library's permission to use the source and checks it again once the
 * answer is there, so one that comes after the source was turned off, connected again or got
 * another extension is dropped.
 *
 * Every call throws [SourceFailure] when the source does not answer or may not be asked, and
 * cancelling one returns at once. One given a connection asks the source only while it still has
 * that one. [database] returns the library's one open database.
 */
class SourceGateway(
    private val database: suspend () -> LibraryDatabase,
    private val sessions: SourceSessions,
    private val packages: () -> ActivePackages,
    private val secrets: SourceSecrets,
    private val limits: ChapterIndexLimits = ChapterIndexLimits(),
    private val onDownloadsQueued: (suspend (unmeteredOnly: Boolean) -> Unit)? = null,
) : RemoteChapters, RemoteLinks, DownloadSource, RefreshSource {
    /**
     * Held while a source gets another account, until the one before can answer nothing more, and while
     * storing what an account sent. So that is stored before such a change begins, or not at all.
     */
    private val accounts = Mutex()

    /** How often each source got another account, or may have. Changed only while holding [accounts], and read by [knownAccount] without it. */
    private val accountChanges = ConcurrentHashMap<SourceInstanceId, Int>()

    /** The sources another account begins for, until the one before can answer nothing more. */
    private val beginning = MutableStateFlow(emptySet<SourceInstanceId>())

    /** The account of each server source, as its stored key says once it was read. Guarded by [accounts]. */
    private val serverTokens = HashMap<SourceInstanceId, AccountToken>()

    private val siteSessions = SiteSessions(secrets)

    /** Runs once a write was checked against the source's account, before it is stored, so tests can change something then. */
    internal var beforeAccountWrite: suspend () -> Unit = {}

    /** How long the gateway waits before it asks a key store that could not answer again. The last wait repeats. */
    internal var keyStoreRetries: List<Duration> = listOf(15.seconds, 1.minutes, 5.minutes)

    /** What tells how long ago the key store was last checked. */
    internal var keyStoreTime: TimeSource = TimeSource.Monotonic

    /** The one wait for the key store, whichever sources it keeps from starting. */
    private val keyStore = KeyStoreWait(sessions.scope, secrets::checkKeyStore, { keyStoreRetries }, { keyStoreTime }) {
        mutableSourceChanges.update { it + 1 }
    }

    /** Whether the key store is being checked. */
    val keyStoreChecking: StateFlow<Boolean> get() = keyStore.checking

    /** How many checks of the key store ended, and what the last one answered. */
    val keyStoreChecked: StateFlow<CheckedKeyStore> get() = keyStore.checked
    private val mutableRefusals = MutableStateFlow(0L)
    private val mutableAccounts = MutableStateFlow(0L)
    private val mutableEndedSignIns = MutableStateFlow(0L)
    private val mutableLostSignIns = MutableStateFlow(emptyMap<SourceInstanceId, Int>())

    /** What became of each website source's requests, also of those before it last started. */
    private val requests = ConcurrentHashMap<SourceInstanceId, SiteRequests>()

    /** What each website source may use, as it last started. */
    private val websites = ConcurrentHashMap<SourceInstanceId, SourceAccess.Sites>()

    /** Held while [websites] takes over which sites the library allows, so none of them goes back to what it allowed before. */
    private val permitting = Mutex()

    /**
     * Part [page] of what [source] lists for [query], counted from 1. Stores nothing. A source that
     * cannot answer such a query fails with [SourceProblem.Unsupported].
     */
    suspend fun titles(source: SourceInstanceId, query: SourceQuery, page: Int, connection: Long? = null): ListedTitles {
        require(page >= 1) { "Parts are counted from 1." }
        return ask(source, SourcePriority.Foreground, connection = connection, isEmpty = { it.titles.isEmpty() }) { it.titles(query, page) }.value
    }

    /** What [source] offers beside its popular titles. */
    suspend fun abilities(source: SourceInstanceId, connection: Long? = null): SourceAbilities = ask(source, SourcePriority.Foreground, connection = connection) { it.abilities() }.value

    /**
     * The one page that is the cover at [address], requested by [source] and checked like a page of
     * a chapter. Nothing is kept to compare it with. [admit] runs once the source is held, before it is asked.
     */
    internal fun cover(source: SourceInstanceId, address: String, connection: Long, admit: suspend () -> Unit = {}): ChapterPages {
        var permission: SourceTicket? = null
        return RemotePages(
            limits.copy(maxEntryBytes = MAX_COVER_BYTES, maxImagePixels = MAX_COVER_PIXELS),
            source = {
                val (lease, ticket) = use(source, SourcePriority.Foreground, permission, connection, admit = admit)
                permission = ticket
                try {
                    val image = reporting(source) { lease.call { it.cover(address) } }
                    RemotePageImage(ReleasingStream(image.bytes, lease), image.byteCount)
                } catch (failure: Throwable) {
                    lease.close()
                    throw failure
                }
            },
            digests = { _, sha256, _ ->
                if (load { it.remote.sourceTicket(source) } != permission) throw SourceFailure(SourceProblem.Unavailable)
                sha256
            },
        )
    }

    /** The chapters of [title]. Stores nothing. [admit] runs once the source is held, before it is asked. */
    suspend fun chapters(source: SourceInstanceId, title: ListedTitle, connection: Long? = null, admit: suspend () -> Unit = {}): TitleListing =
        listing(source, title, permission = null, connection, admit = admit).let { found ->
            TitleListing(
                found.ticket, found.listing, found.account, found.details,
                load { it.remote.isInLibrary(source, found.listing.seriesKey, found.listing.editionKey) },
                sites(source), found.websiteAccount,
            )
        }

    internal suspend fun reviewReconnection(
        title: TitleListing,
        edition: EditionId,
        keys: Map<ChapterId, String>,
        agreement: Agreement,
        hiddenCategory: CategoryId? = null,
    ): Reconnection = accounts.withLock {
        requireAccount(title.ticket.sourceId, title.account)
        val library = database()
        val match = permitted {
            library.reviewReconnection(edition, title.ticket, title.listing, keys, agreement, hiddenCategory, title.sites)
        }
        Reconnection(agreement) {
            accounts.withLock {
                requireAccount(title.ticket.sourceId, title.account)
                permitted { database().confirmReconnection(match) }
            }
        }
    }

    /**
     * Runs [write] in one library write, under the account and the sites [link] was found with, so a
     * link stores nothing once the source got another account or lost a site it used meanwhile.
     */
    override suspend fun <T> linkFrom(link: SourceLinkRequest, write: (LibraryWriter) -> T): T = accounts.withLock {
        if (accountOf(link.source) != link.account) throw SourceLinkSourceChangedException()
        database().write { writer ->
            // The source itself, before the title: one connected again, turned off or given another
            // extension meanwhile is not the one the person found the title with.
            val current = try {
                writer.remote.sourceTicket(link.source)
            } catch (_: LibraryStaleStateException) {
                throw SourceLinkSourceChangedException()
            }
            if (current != link.ticket) throw SourceLinkSourceChangedException()
            if (!writer.remote.siteOrigins(link.source).containsAll(link.sites)) throw SourceLinkSourceChangedException()
            // An answer of the site may have ended the sign-in the title was found as, which begins no other account.
            if (link.websiteAccount != null && siteSessions.known(link.source)?.token != link.websiteAccount) throw SourceLinkSourceChangedException()
            write(writer)
        }
    }

    /**
     * Stores [title] so [chapterKey] of it can be opened, without adding it to the library, and
     * returns that chapter. Does nothing to an edition stored before, unless it lacks the chapter.
     */
    suspend fun keepForReading(title: TitleListing, chapterKey: String): ChapterId {
        // Together, so a missing chapter is asked for under the permission the title was listed with.
        val (editionId, opening) = storeListed(title) { writer ->
            val kept = writer.remote.keepForReading(title.ticket, title.listing, Clock.System.now())
            writer.chapter(kept, chapterKey)?.let { return@storeListed kept to null }
            kept to writer.remote.beginOpening(kept)
        }
        if (opening == null) return load { it.chapter(editionId, chapterKey) } ?: throw SourceFailure(SourceProblem.NotFound)
        val fresh = listing(opening.source.sourceId, ListedTitle(title.listing.seriesKey, title.listing.seriesTitle), opening.source)
        refreshListed(opening, fresh)
        return load { it.chapter(editionId, chapterKey) } ?: throw SourceFailure(SourceProblem.NotFound)
    }

    /**
     * Adds [title] to the library.
     *
     * @throws SameTitleException unless [allowSameTitle], when another edition there has its title.
     *   A title from a backup that is in the library already asks about nothing.
     */
    suspend fun add(title: TitleListing, allowSameTitle: Boolean): RemoteAddResult = storeListed(title) { writer ->
        val others = writer.remote.editionsTitled(title.listing.seriesTitle)
        val added = writer.remote.addEdition(title.ticket, title.listing, Clock.System.now())
        val known = added.imported && added.outcome == RemoteAddOutcome.AlreadyInLibrary
        if (!allowSameTitle && !known && others.any { it != added.editionId }) throw SameTitleException(title.listing.seriesTitle)
        added
    }

    /** Looks for changes of [editionId], which is in the library, and returns how many chapters are new. */
    suspend fun refresh(editionId: EditionId): Int {
        val ticket = store { it.remote.beginRefresh(editionId) }
        val fresh = listing(ticket.source.sourceId, load { it.listedTitle(editionId) }, ticket.source)
        return refreshListed(ticket, fresh)
    }

    private suspend fun refreshListed(ticket: EditionRefreshTicket, fresh: TitleListing): Int {
        val (added, unmeteredOnly) = commitRefresh(fresh) { writer ->
            val changes = storeRefresh(writer, ticket, fresh.listing)
            changes.newChapters to changes.downloadRule(writer)
        }
        scheduleDownloads(unmeteredOnly, onDownloadsQueued)
        return added
    }

    override suspend fun <T> refreshTitle(editionId: EditionId, askedByPerson: Boolean, admit: suspend () -> Unit, alsoStore: (LibraryWriter, RefreshChanges) -> T): T {
        val priority = if (askedByPerson) SourcePriority.Foreground else SourcePriority.Background
        val ticket = store { it.remote.beginRefresh(editionId) }
        val fresh = listing(ticket.source.sourceId, load { it.listedTitle(editionId) }, ticket.source, priority = priority, admit = admit, refused = ::ListingRefusedException)
        return commitRefresh(fresh) { writer ->
            val refreshed = try {
                storeRefresh(writer, ticket, fresh.listing)
            } catch (contradiction: LinkedChapterKeyException) {
                throw ListingRefusedException(contradiction)
            }
            alsoStore(writer, refreshed)
        }
    }

    private suspend fun <T> commitRefresh(listed: TitleListing, write: (LibraryWriter) -> T): T = accounts.withLock {
        requireAccount(listed.ticket.sourceId, listed.account)
        val caller = currentCoroutineContext()
        // Once the write begins, deliver its result across the database dispatcher even if the caller cancels.
        withContext(NonCancellable) {
            store { writer ->
                caller.ensureActive()
                write(writer)
            }
        }
    }

    /** Stores a refresh of the edition [ticket] names, with the downloads its rules ask for, in [writer]'s write. */
    private fun storeRefresh(writer: LibraryWriter, ticket: EditionRefreshTicket, listing: RemoteEditionListing): RefreshChanges {
        val at = Clock.System.now()
        val added = writer.remote.refreshEdition(ticket, listing, at).newChapterIds
        val queued = DownloadRules.queueNewChapters(writer, ticket.editionId, added, at)
        return RefreshChanges(added.size, queued.size)
    }

    override suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId?, requires: Set<ChapterRequirement>): ChapterPages =
        OpenedPages(opening(chapterId, replacing, SourcePriority.Foreground, requires = requires))

    /** Opens [chapterId] in the background, under the permission it has now even when its pages are known. */
    override suspend fun openForDownload(chapterId: ChapterId): DownloadOpening =
        PinnedPages(opening(chapterId, replacing = null, SourcePriority.Background, pinned = true, requires = setOf(ChapterRequirement.Listed)))

    override suspend fun group(chapterId: ChapterId): SourceInstanceId? = load { reader ->
        reader.remote.remoteEditionOf(chapterId)?.let(reader.remote::remoteEdition)?.sourceId
    }

    private val mutableSourceChanges = MutableStateFlow(0L)
    override val sourceChanges: StateFlow<Long> = mutableSourceChanges.asStateFlow()

    override val waitingForTurn: StateFlow<Boolean> get() = sessions.backgroundWaiting

    /** Throws [ChapterNotListedException] or [TitleNotInLibraryException] unless [chapterId] meets [requires]. */
    private suspend fun requireChapter(chapterId: ChapterId, requires: Set<ChapterRequirement>) {
        if (requires.isNotEmpty()) load { reader -> requireChapter(reader, chapterId, requires) }
    }

    private fun requireChapter(reader: LibraryReader, chapterId: ChapterId, requires: Set<ChapterRequirement>) {
        if (ChapterRequirement.Listed in requires && reader.remote.isListed(chapterId) != true) throw ChapterNotListedException()
        if (ChapterRequirement.InLibrary in requires && !reader.titleInLibrary(chapterId)) throw TitleNotInLibraryException()
    }

    /**
     * An opening of [chapterId] that asks for nothing unless [requires] holds. One [pinned] keeps the permission it has
     * now also when its pages are known, and lists them only under that one.
     */
    private suspend fun opening(
        chapterId: ChapterId,
        replacing: ManifestRevisionId?,
        priority: SourcePriority,
        pinned: Boolean = false,
        requires: Set<ChapterRequirement> = emptySet(),
    ): OpenedChapter {
        val (source, chapter, known, server) = load { reader ->
            val edition = reader.remote.remoteEditionOf(chapterId)?.let(reader.remote::remoteEdition) ?: return@load null
            val stored = reader.remote.remoteChapters(edition.editionId).first { it.chapterId == chapterId }
            requireChapter(reader, chapterId, requires)
            ChapterOfSource(
                edition.sourceId,
                ListedChapter(stored.key, stored.name.orEmpty(), stored.number?.toFloatOrNull(), stored.groups),
                reader.manifestRevisions(chapterId).lastOrNull(),
                reader.remote.source(edition.sourceId)?.configuration?.server != null,
            )
        } ?: throw SourceFailure(SourceProblem.NotFound)
        val (account, pin) = accounts.withLock { accountOf(source).let { it to if (pinned) Pin(it, currentAccount(source, server).token, server) else null } }
        val opening = suspend {
            // Pages replaced by an earlier try of the same choice are not replaced again.
            if (known != null && known.id != replacing) {
                val permission = if (pin != null) load { it.remote.sourceTicket(source) }.also { requirePinnedAccount(source, pin) } else null
                OpenedChapter(chapterId, known.id, known.pages.size, source, account, pin, chapter, priority, requires, listed = null, permission)
            } else {
                val answer = ask(source, priority, isEmpty = { it.isEmpty() }, pin = pin, admit = { requireChapter(chapterId, requires) }) { it.pages(chapter) }
                if (answer.value.isEmpty()) throw SourceFailure(SourceProblem.Failed, "It lists no pages for this chapter.")
                val revision = storeFrom(source, account, pin) { writer ->
                    // What the person asked for gets no pages once its requirements stopped holding while the source listed them.
                    // A download keeps the store's own rules, which its pinned permission and account already guard.
                    if (pin == null) requireChapter(writer, chapterId, requires)
                    storeListedPages(writer, answer, chapterId, known, replacing)
                }
                OpenedChapter(chapterId, revision.id, revision.pages.size, source, account, pin, chapter, priority, requires, answer)
            }
        }
        return if (pin != null) pinnedTo(source, pin, opening) else opening()
    }

    /**
     * Stores the pages [answer] lists, after [known]. A first opening finds the first revision another
     * opening of the chapter stored meanwhile, and uses it when it has as many pages. Once that was
     * replaced too, the chapter changed.
     */
    private fun storeListedPages(
        writer: LibraryWriter,
        answer: Answer<List<SourcePage>>,
        chapterId: ChapterId,
        known: ManifestRevision?,
        replacing: ManifestRevisionId?,
    ): ManifestRevision {
        val stored = writer.manifestRevisions(chapterId)
        if (known != null || replacing != null || stored.isEmpty()) return writer.remote.storePages(answer.ticket, chapterId, known?.id, answer.value.size)
        if (writer.remote.sourceTicket(answer.ticket.sourceId) != answer.ticket) throw SourceFailure(SourceProblem.Unavailable)
        val first = stored.singleOrNull() ?: throw ChapterChangedException("The chapter was listed again meanwhile.")
        if (first.pages.size != answer.value.size) throw ChapterChangedException("The source lists ${answer.value.size} pages instead of ${first.pages.size}.")
        return first
    }

    private data class ChapterOfSource(val source: SourceInstanceId, val chapter: ListedChapter, val known: ManifestRevision?, val server: Boolean)

    /**
     * The one account an opening for a download asks as: the source's [account] changes counted when it opened, and the
     * account [token] it then made its requests as. A [server] source signs in with a key, any other on websites.
     */
    private class Pin(val account: Int, val token: AccountToken, val server: Boolean)

    /** Throws [AccountChangedException] once [source] asks as another account than [pin], with [cause] if given. */
    private suspend fun requirePinnedAccount(source: SourceInstanceId, pin: Pin, cause: Throwable? = null) = accounts.withLock { checkPin(source, pin, cause) }

    /** Called while holding [accounts]. */
    private suspend fun checkPin(source: SourceInstanceId, pin: Pin, cause: Throwable? = null) {
        // A website's sign-in also ends when an answer removed its last cookie, which changes no account count.
        if (accountOf(source) != pin.account || currentAccount(source, pin.server).token != pin.token) throw AccountChangedException(cause)
    }

    /**
     * Runs [block] for an opening pinned to [pin] of [source]. Once the source asks as another account,
     * what [block] fails with is [AccountChangedException]. Cancellation and [SourcePreemptedException]
     * stay as they are.
     */
    private suspend fun <T> pinnedTo(source: SourceInstanceId, pin: Pin, block: suspend () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        if (failure is CancellationException || failure is SourcePreemptedException || failure is AccountChangedException) throw failure
        requirePinnedAccount(source, pin, failure)
        throw failure
    }

    /** Ends a running source that may no longer be used. Call after anything that can end a permission. */
    suspend fun endWhatIsNotPermitted() {
        try {
            sessions.end { key ->
                val ticket = key as SourceTicket
                try {
                    database().read { it.remote.sourceTicket(ticket.sourceId) } != ticket
                } catch (_: LibraryStaleStateException) {
                    true
                }
            }
        } finally {
            mutableSourceChanges.update { it + 1 }
        }
    }

    /**
     * Keeps [secret], the key of server source [source], as a new account, and lets nothing go on with the one before. The
     * key and its account are stored in one write.
     */
    suspend fun changeSecret(source: SourceInstanceId, secret: String) = changingAccount(source) { keepAsNewAccount(source, secret) }

    /**
     * Connects [source] to the extension of [origin], if it still has [connection], as [RemoteLibraryWriter.reconnectSource]
     * does. A server source then signs in as a new account with the same key, stored before it is connected, so one
     * connected again never goes on as the account before. Turning a source off and on changes no account.
     */
    suspend fun reconnect(source: SourceInstanceId, connection: Long, origin: SourceOrigin) {
        if (!isServer(source)) return database().write { it.remote.reconnectSource(source, connection, origin) }
        changingAccount(source) {
            serverTokens -= source
            val key = secrets.read(source)?.let(ServerKey::decode)?.key
            val token = if (key == null) AccountToken.None.also { serverTokens[source] = it } else keepAsNewAccount(source, key)
            database().write { it.remote.reconnectSource(source, connection, origin) }
            token
        }
    }

    /** Stores [key] for server source [source] as a new account, and returns that account. Called while holding [accounts]. */
    private suspend fun keepAsNewAccount(source: SourceInstanceId, key: String): AccountToken {
        serverTokens -= source
        val token = AccountToken.random()
        secrets.write(source, ServerKey(key, token).encode())
        serverTokens[source] = token
        return token
    }

    /**
     * Runs [change], which gives [source] the account it returns, then ends [source], so nothing the account before listed
     * is stored any more. Also when [change] fails, because part of it may have been stored. Then, as far as the library
     * can store it now, the downloads whose copies kept pages as another account show that they wait for the person. Each
     * would wait once it began anyway.
     */
    private suspend fun changingAccount(source: SourceInstanceId, change: suspend () -> AccountToken) = accounts.withLock {
        beginning.update { it + source }
        accountChanges[source] = accountOf(source) + 1
        mutableAccounts.update { it + 1 }
        val token = try {
            change()
        } finally {
            try {
                withContext(NonCancellable) { sessions.end { (it as SourceTicket).sourceId == source } }
            } finally {
                beginning.update { it - source }
                mutableSourceChanges.update { it + 1 }
            }
        }
        try {
            database().write { it.downloads.awaitAccount(source, token) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // Shown once the download begins.
        }
    }

    /**
     * The account [source], a [server] source or a website source, makes its requests as now, and whether that is not
     * stored yet. Called while holding [accounts].
     */
    private suspend fun currentAccount(source: SourceInstanceId, server: Boolean): CurrentAccount {
        return try {
            if (server) {
                CurrentAccount(serverTokens.getOrPut(source) { secrets.read(source)?.let(ServerKey::decode)?.token ?: AccountToken.None }, unsaved = false, session = null)
            } else {
                val session = siteSessions.open(source)
                CurrentAccount(session.token, session.isTokenUnsaved, session)
            }
        } catch (failure: SourceSecretsUnavailableException) {
            throw keyStoreFailure(failure)
        } catch (failure: IOException) {
            throw SourceFailure(SourceProblem.Unavailable, cause = failure)
        }
    }

    /**
     * The account a source makes its requests as, and whether that is [unsaved]. A website's [session] may lose it when
     * an answer removes the last cookie, which takes no lock, so [isStill] reads it again. A server's changes only under
     * [accounts].
     */
    private class CurrentAccount(val token: AccountToken, val unsaved: Boolean, private val session: SiteSession?) {
        fun isStill(token: AccountToken) = session == null || session.token == token
    }

    private suspend fun isServer(source: SourceInstanceId): Boolean =
        (load { it.remote.source(source) } ?: throw SourceFailure(SourceProblem.Unavailable)).configuration.server != null

    override suspend fun account(source: SourceInstanceId): AccountToken {
        val server = isServer(source)
        return accounts.withLock { currentAccount(source, server).token }
    }

    override suspend fun <T> asAccount(source: SourceInstanceId, shown: AccountToken, write: (LibraryWriter) -> T): T {
        val server = isServer(source)
        return accounts.withLock {
            val current = currentAccount(source, server)
            if (current.token != shown) throw AccountChangedException()
            beforeAccountWrite()
            database().write { writer ->
                if (!current.isStill(shown)) throw AccountChangedException()
                write(writer)
            }
        }
    }

    /** Called while holding [accounts]. */
    private fun accountOf(source: SourceInstanceId): Int = accountChanges[source] ?: 0

    /** Counts the requests for sites the person did not allow, so [asked] may have changed when it does. */
    val refusals: StateFlow<Long> = mutableRefusals.asStateFlow()

    /** Counts the sources that got another account, so what was found under the one before is not used. */
    val accountsChanged: StateFlow<Long> = mutableAccounts.asStateFlow()

    /** Counts the sign-ins that an answer of their site ended. */
    val endedSignIns: StateFlow<Long> = mutableEndedSignIns.asStateFlow()

    /**
     * Counts, for each website source, the sign-ins that an answer of its site ended, at once and before that is
     * stored, so nothing waits for the key store to hear of it.
     */
    val lostSignIns: StateFlow<Map<SourceInstanceId, Int>> = mutableLostSignIns.asStateFlow()

    /**
     * The account [source] makes its requests as now, as far as is known without waiting: null while another one
     * begins, and for a [website] whose session was not read yet. Pass the same [website] for a source each time.
     */
    internal fun knownAccount(source: SourceInstanceId, website: Boolean): AccountStamp? {
        // Read before what is beginning, which is noted before the count changes, so a change under way is not missed.
        val changes = accountChanges[source] ?: 0
        if (source in beginning.value) return null
        val token = if (website) (siteSessions.known(source) ?: return null).token else null
        return AccountStamp(source, website, changes, token)
    }

    /** Whether [account] is still the one its source makes its requests as. */
    internal fun isCurrent(account: AccountStamp): Boolean = knownAccount(account.source, account.website) == account

    /** The account [source] makes its requests as, once no other one begins and a [website]'s session was read. */
    internal suspend fun settledAccount(source: SourceInstanceId, website: Boolean): AccountStamp {
        while (true) {
            beginning.first { source !in it }
            if (website) siteSession(source)
            knownAccount(source, website)?.let { return it }
        }
    }

    /** Whether [source] is signed in now, as its open session says without waiting, or null before it was opened. */
    internal fun knownSignedIn(source: SourceInstanceId): Boolean? = siteSessions.known(source)?.let { !it.cookies.isEmpty }

    /** Whether [source] is signed in to any of its sites, as far as its answers said. */
    @Throws(IOException::class)
    suspend fun isSignedIn(source: SourceInstanceId): Boolean = siteSessions.isSignedIn(source)

    /** The sites [source] asked for that the person has not allowed. */
    fun asked(source: SourceInstanceId): List<SiteOrigin> {
        // A request may be refused just before its site is allowed and say so just after.
        val allowed = websites[source]?.origins.orEmpty()
        return requests[source]?.refused?.value.orEmpty().filter { it !in allowed }
    }

    /** The sites [source] may use, also one that already runs. */
    suspend fun sites(source: SourceInstanceId): Set<SiteOrigin> = permitting.withLock { database().read { it.remote.siteOrigins(source) } }

    /** Lets [source] use [site] from its next request on, also while it runs. */
    suspend fun approveSite(source: SourceInstanceId, site: SiteOrigin) {
        try {
            permitting.withLock {
                try {
                    database().write { it.remote.approveSite(source, site) }
                } catch (failure: CancellationException) {
                    // It may have been stored before the caller was cancelled.
                    val stored = withContext(NonCancellable) { runCatching { database().read { it.remote.siteOrigins(source) } }.getOrNull() }
                    if (stored != null && site in stored) approved(source, site)
                    throw failure
                }
                approved(source, site)
            }
        } finally {
            mutableSourceChanges.update { it + 1 }
        }
    }

    /** Called while holding [permitting]. */
    private fun approved(source: SourceInstanceId, site: SiteOrigin) {
        websites[source]?.approve(site)
        requests[source]?.approved(site)
    }

    /** Ends what [source] does, and every opening of its chapters, so nothing more comes from [site]. */
    suspend fun removeSite(source: SourceInstanceId, site: SiteOrigin) {
        try {
            permitting.withLock {
                try {
                    database().write { it.remote.removeSite(source, site) }
                } finally {
                    // Also when it may not have been stored, which only takes a site away too early.
                    websites[source]?.remove(site)
                }
            }
        } finally {
            withContext(NonCancellable) { endWhatIsNotPermitted() }
        }
    }

    /**
     * Signs [source] in with [cookies], if it still has the [connection] the person saw. Openings of
     * its chapters go on with them.
     *
     * @throws LibraryStaleStateException when the source was changed or turned off meanwhile.
     */
    suspend fun signIn(source: SourceInstanceId, connection: Long, cookies: SiteCookies) = changingAccount(source) {
        siteSessions.signIn(source, cookies) {
            if (database().read { it.remote.sourceTicket(source) }.connection != connection) throw LibraryStaleStateException("The source was changed meanwhile.")
        }
    }

    /** Forgets how the person signed in to [source], which then has no account, and ends what it does. */
    suspend fun signOut(source: SourceInstanceId) = changingAccount(source) {
        siteSessions.signOut(source) { database().write { it.remote.endPermission(source) } }
        AccountToken.None
    }

    /**
     * Whether version [extension] of [packageName] needs the Keiyoushi Runtime, beside which no source
     * runs yet, or null when that version cannot be used, such as when its file is damaged.
     *
     * @throws IOException when its file cannot be read now.
     */
    suspend fun needsRuntime(packageName: String, extension: Sha256): Boolean? = packages().code(packageName, extension)?.usesRuntime

    /**
     * The pages of one opening of a chapter. A read that starts after the source got another account
     * asks as that one, so the person can sign in and read on. What the account before was asked for
     * is still refused.
     */
    private inner class OpenedPages(private var opened: OpenedChapter) : ChapterPages {
        /** Pages of [opened], after those of each account before. Guarded by itself, as is [opened]. */
        private val pages = mutableListOf(RemotePages(limits, opened, opened))
        private var closed = false

        override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
            val account = accounts.withLock { accountOf(opened.source) }
            val current = synchronized(pages) {
                if (account > opened.account) {
                    opened = opened.askedAs(account)
                    // Closed with this opening, which ends what still arrives for the account before.
                    pages += RemotePages(limits, opened, opened).also { if (closed) it.close() }
                }
                pages.last()
            }
            return current.read(page, sink)
        }

        override fun close() = synchronized(pages) {
            closed = true
            pages.forEach { it.close() }
        }
    }

    /** The pages of one opening for a download, read only as the account [opened] began with. */
    private inner class PinnedPages(private val opened: OpenedChapter) : DownloadOpening {
        private val pages = RemotePages(limits, opened, opened)
        override val revision: ManifestRevisionId get() = opened.revisionId
        private val pin = checkNotNull(opened.pin)
        override val token: AccountToken get() = pin.token

        override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
            requirePinnedAccount(opened.source, pin)
            val preemption = ReadPreemption()
            try {
                return pinnedTo(opened.source, pin) { withContext(preemption) { pages.read(page, sink) } }
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                // Closing the response ends its read with whatever reading it then fails with.
                if (failure is AccountChangedException || failure is SourcePreemptedException || !preemption.happened) throw failure
                throw SourcePreemptedException(failure)
            }
        }

        override suspend fun keep(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState =
            opened.keep(copy, page, byteCount, at)

        override fun close() = pages.close()
    }

    /**
     * Where the pages of one opening are, as one [account] of the source sees them. The source is
     * asked once, when the first one is needed, and again after a failure, since such addresses may
     * expire. All of it happens under the one permission the first answer had, so pages from before
     * and after the source was connected again never mix: opening the chapter again gets another one.
     */
    private inner class OpenedChapter(
        private val chapterId: ChapterId,
        val revisionId: ManifestRevisionId,
        private val pageCount: Int,
        val source: SourceInstanceId,
        val account: Int,
        /** The one account it asks as, if any, and ends with [AccountChangedException] once the source asks as another. */
        val pin: Pin?,
        private val chapter: ListedChapter,
        private val priority: SourcePriority,
        /** Checked before each request once the source is held. */
        private val requires: Set<ChapterRequirement>,
        listed: Answer<List<SourcePage>>?,
        @Volatile private var permission: SourceTicket? = listed?.ticket,
    ) : RemotePageSource, PageDigests {
        /** Held while the pages are listed, so they are asked for once at a time. */
        private val listing = Mutex()
        private val listed = AtomicReference(listed)

        /** The same opening under the same permission, with nothing listed yet. */
        fun askedAs(account: Int) = OpenedChapter(chapterId, revisionId, pageCount, source, account, pin, chapter, priority, requires, listed = null, permission)

        /**
         * Runs once the source is held, before it is asked. An unpinned opening asks nothing once the source got another
         * account, which may already run: what it listed was found as the one before, and the next read lists again.
         */
        private suspend fun admit() {
            requireChapter(chapterId, requires)
            if (pin == null) accounts.withLock { requireAccount(source, account) }
        }

        override suspend fun open(page: PageReference): RemotePageImage {
            if (pin != null) requirePinnedAccount(source, pin) else accounts.withLock { requireAccount(source, account) }
            val answer = listing.withLock {
                listed.get() ?: ask(source, priority, permission, isEmpty = { it.isEmpty() }, pin = pin, admit = ::admit) { it.pages(chapter) }.also {
                    permission = it.ticket
                    listed.set(it)
                }
            }
            try {
                if (answer.value.size != pageCount) throw ChapterChangedException("The source lists ${answer.value.size} pages instead of $pageCount.")
                val lease = use(source, priority, answer.ticket, pin = pin, admit = ::admit).first
                try {
                    val preemption = currentCoroutineContext()[ReadPreemption]
                    lease.whenPreempted { preemption?.happened = true }
                    val image = reporting(source) { lease.call { it.image(answer.value[page.ordinal]) } }
                    val bytes = ReleasingStream(image.bytes, lease)
                    lease.whenPreempted { bytes.closeQuietly() }
                    return RemotePageImage(bytes, image.byteCount, image.sha256) { if (!lease.preempted) dropListing(answer) }
                } catch (failure: Throwable) {
                    lease.close()
                    throw failure
                }
            } catch (failure: Throwable) {
                if (failure !is CancellationException && failure !is SourcePreemptedException) dropListing(answer)
                throw failure
            }
        }

        /** Makes the next read list the pages again, unless one did since [answer]. */
        private fun dropListing(answer: Answer<List<SourcePage>>) {
            listed.compareAndSet(answer, null)
        }

        /**
         * Records a kept page of [copy] in the write that checks [permission], while no other account can begin. The page is
         * kept only while the source is still the account it was [pin]ned to, also when the write runs, that is stored, and
         * the copy has no pages of another one. A copy of another revision is refused like one being deleted.
         */
        suspend fun keep(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState = accounts.withLock {
            val pin = checkNotNull(pin)
            val token = pin.token
            val current = currentAccount(source, pin.server)
            var kept: AccountToken? = null
            val state = if (accountOf(source) != account || current.token != token || current.unsaved) {
                kept = load { it.offline.copyOf(chapterId, revisionId) }?.takeIf { it.id == copy }?.accountToken
                null
            } else {
                beforeAccountWrite()
                database().write { writer ->
                    val ticket = try {
                        writer.remote.sourceTicket(source)
                    } catch (failure: LibraryStaleStateException) {
                        throw SourceFailure(SourceProblem.Unavailable, cause = failure)
                    }
                    if (ticket != checkNotNull(permission)) throw SourceFailure(SourceProblem.Unavailable)
                    val stored = writer.offline.copyOf(chapterId, revisionId)?.takeIf { it.id == copy }
                        ?: throw OfflineCopyStaleException("The download is not of these pages.")
                    kept = stored.accountToken
                    if (!current.isStill(token) || (kept ?: token) != token) null else writer.offline.keepPage(copy, page.pageId, page.sha256, byteCount, at, token)
                }
            }
            if (state != null) return@withLock state
            // A copy with pages of another account than the source's would make every attempt end here, and so would one
            // whose account went away unsaved, until the person confirms.
            val now = currentAccount(source, pin.server)
            if (now.unsaved || (kept != null && kept != now.token)) awaitPerson()
            throw AccountChangedException()
        }

        /** Makes the chapter's queued request wait for the person, as far as the library can store that now. */
        private suspend fun awaitPerson() = try {
            database().write { writer ->
                val request = writer.downloads.requestFor(chapterId)?.takeIf { it.status is DownloadStatus.Queued } ?: return@write
                writer.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged))
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // Its next attempt waits once it began.
        }

        override suspend fun establish(page: PageReference, sha256: String, image: CheckedImage): String = storeFrom(source, account, pin) {
            it.remote.establishPage(
                checkNotNull(permission), chapterId, revisionId, page.id, sha256, PageSize(image.width, image.height, image.byteCount), image.orientation,
            )
        }
    }

    /** Keeps the source running until its answer was read or given up. */
    private class ReleasingStream(input: InputStream, private val lease: AutoCloseable) : FilterInputStream(input) {
        override fun close() = lease.use { super.close() }

        fun closeQuietly() = try {
            close()
        } catch (_: IOException) {
            // A read blocked on it ends either way.
        }
    }

    private class Answer<T>(val ticket: SourceTicket, val value: T)

    /**
     * What [source] lists for [title], asked with [priority]. One in the background asks as the account it has now,
     * and fails with [AccountChangedException] once the source got another before it answered. [admit] runs once the
     * source is held, before it is asked. A listing the library cannot take fails with what
     * [refused] makes of it.
     */
    private suspend fun listing(
        source: SourceInstanceId,
        title: ListedTitle,
        permission: SourceTicket?,
        connection: Long? = null,
        priority: SourcePriority = SourcePriority.Foreground,
        admit: suspend () -> Unit = {},
        refused: (IllegalArgumentException) -> Exception = { SourceFailure(SourceProblem.Failed, it.message, it) },
    ): TitleListing {
        val server = priority == SourcePriority.Background && load { it.remote.source(source)?.configuration?.server != null }
        val (account, pin) = accounts.withLock {
            accountOf(source).let { it to if (priority == SourcePriority.Background) Pin(it, currentAccount(source, server).token, server) else null }
        }
        // The account a website's session asks as once the source is held, which is the one the answer belongs to.
        var asked: AccountToken? = null
        val admitted: suspend () -> Unit = {
            admit()
            asked = websites[source]?.session?.token
        }
        val asking = suspend { ask(source, priority, permission, connection, isEmpty = { it.chapters.isEmpty() }, pin = pin, admit = admitted) { it.chapters(title) } }
        // Ending the source for another account fails what it was asked, which then says so.
        val answer = if (pin != null) pinnedTo(source, pin, asking) else asking()
        val listing = try {
            RemoteEditionListing(
                title.key,
                answer.value.title.ifBlank { title.title },
                answer.value.chapters.map {
                    RemoteChapterListing(it.key, it.name.ifBlank { null }, it.number?.asText(), it.groups.filter(String::isNotBlank).joinToString(", ").ifEmpty { null }, it.groups.filter(String::isNotBlank))
                },
            )
        } catch (failure: IllegalArgumentException) {
            throw refused(failure)
        }
        return TitleListing(answer.ticket, listing, account, answer.value.details, websiteAccount = asked)
    }

    /**
     * Asks [source] once, under [permission] if given and only as [pin] if given, and returns the
     * answer unless the permission ended meanwhile.
     */
    private suspend fun <T> ask(
        source: SourceInstanceId,
        priority: SourcePriority,
        permission: SourceTicket? = null,
        connection: Long? = null,
        isEmpty: (T) -> Boolean = { false },
        pin: Pin? = null,
        admit: suspend () -> Unit = {},
        request: suspend (RunningSource) -> T,
    ): Answer<T> {
        val (lease, ticket) = use(source, priority, permission, connection, pin, admit)
        val value = lease.use { reporting(source, isEmpty) { it.call(request) } }
        if (load { it.remote.sourceTicket(source) } != ticket) throw SourceFailure(SourceProblem.Unavailable)
        return Answer(ticket, value)
    }

    /**
     * Runs [request] of [source]. When the extension fails without a reason of its own, what Renkan
     * saw of its requests says why. That may come from another call at the same time, so a known
     * reason stays. An answer that [isEmpty] counts for nothing when a site asked to sign in.
     */
    private suspend fun <T> reporting(source: SourceInstanceId, isEmpty: (T) -> Boolean = { false }, request: suspend () -> T): T {
        val seen = requests.computeIfAbsent(source) { SiteRequests() }
        val before = seen.mark()
        try {
            val answer = request()
            if (isEmpty(answer) && seen.problemSince(before) == SourceProblem.SignInNeeded) throw SourceFailure(SourceProblem.SignInNeeded)
            return answer
        } catch (failure: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw SourceFailure(SourceProblem.TimedOut, cause = failure)
        } catch (failure: SourceFailure) {
            val problem = if (failure.problem == SourceProblem.Failed) seen.problemSince(before) ?: failure.problem else failure.problem
            val refused = if (problem == SourceProblem.OriginNotApproved) seen.refusedSince(before) else emptySet()
            if (problem == failure.problem && refused.isEmpty()) throw failure
            throw SourceFailure(problem, failure.detail, failure, refused, failure.notStarted)
        } finally {
            if (seen.problemSince(before) == SourceProblem.OriginNotApproved) mutableRefusals.update { it + 1 }
        }
    }

    /** Keeps renewed cookies, for which nobody waits. */
    private fun keep(source: SourceInstanceId, session: SiteSession) {
        if (session.cookies.isEmpty) {
            // What runs may keep what it found as the account that ended, so the next request starts it again.
            sessions.retire { (it as SourceTicket).sourceId == source }
            mutableLostSignIns.update { it + (source to (it[source] ?: 0) + 1) }
        }
        sessions.scope.launch {
            save(session)
            if (session.cookies.isEmpty) mutableEndedSignIns.update { it + 1 }
        }
    }

    /** Without them the site may ask to sign in again, which the person can do. What fails here is tried again with the next request. */
    private suspend fun save(session: SiteSession) = try {
        siteSessions.save(session)
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        // The session goes on as it is.
    }

    /**
     * A lease of [source] under [permission] if given, and as [pin] if given, which it then refuses to start or use as another account.
     * [admit] runs once the lease is held, before [pin] is checked and anything is asked, and its failure gives the lease back.
     */
    private suspend fun use(
        source: SourceInstanceId,
        priority: SourcePriority,
        permission: SourceTicket?,
        connection: Long? = null,
        pin: Pin? = null,
        admit: suspend () -> Unit = {},
    ): Pair<SourceSessions.Lease, SourceTicket> {
        // What the background prepares ahead of its turn is checked in it only against an account.
        require(priority == SourcePriority.Foreground || pin != null) { "A request in the background asks as one account." }
        val (ticket, instance) = load { it.remote.sourceTicket(source) to it.remote.source(source)!! }
        if ((permission != null && permission != ticket) || (connection != null && connection != ticket.connection)) throw SourceFailure(SourceProblem.Unavailable)
        websites[source]?.session?.takeIf { it.isUnsaved }?.let { sessions.scope.launch { save(it) } }
        val lease = try {
            reporting(source) { sessions.acquire(ticket, priority) { prepare(instance, ticket, pin) } }
        } catch (failure: SourceFailure) {
            // Under a permission that changed meanwhile, the next call may start it.
            if (failure.notStarted || load { it.remote.sourceTicket(source) } != ticket) throw failure
            throw SourceFailure(failure.problem, failure.detail, failure, failure.refused, notStarted = true)
        } catch (failure: IOException) {
            // Such as the isolated process's channel that could not be opened.
            if (load { it.remote.sourceTicket(source) } != ticket) throw failure
            throw SourceFailure(SourceProblem.Failed, cause = failure, notStarted = true)
        }
        try {
            admit()
            // One that runs already may have started for another account, and checked last so an account change under way is waited for.
            if (pin != null) requirePinnedAccount(source, pin)
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
        return lease to ticket
    }

    /**
     * Reads the extension's file and how Renkan signs in for it. Just before it starts, checks the
     * permission and [pin] if given, since other sources may have had their turn meanwhile, and
     * lets it use its sites.
     */
    private suspend fun prepare(instance: SourceInstance, ticket: SourceTicket, pin: Pin?): SourcePreparation {
        if (pin != null) requirePinnedAccount(instance.id, pin)
        val configuration = instance.configuration
        val signIn = ServerSignIn.of(configuration.packageName)
        // One that needs a server has it, and any other reads websites.
        if ((signIn == null) != (configuration.server == null)) throw SourceFailure(SourceProblem.Unsupported)
        val active = try {
            packages().code(configuration.packageName, ticket.extension)
        } catch (failure: IOException) {
            throw SourceFailure(SourceProblem.Unavailable, cause = failure)
        } ?: throw SourceFailure(SourceProblem.Unavailable)
        if (active.usesRuntime) throw SourceFailure(SourceProblem.RuntimeUnsupported)
        val server = if (signIn == null || configuration.server == null) null else SourceAccess.Server(configuration.server, signIn.header, secret(instance.id))
        val site = if (server == null) siteSession(instance.id) else null
        val settings = configuration.server?.let { signIn?.settings(it.address) }.orEmpty()
        return SourcePreparation {
            if (pin != null) requirePinnedAccount(instance.id, pin)
            if (load { it.remote.sourceTicket(instance.id) } != ticket) throw SourceFailure(SourceProblem.Unavailable)
            // Signing in or out meanwhile began another session, which the source starts with next time.
            if (site != null && siteSessions.known(instance.id) !== site) throw SourceFailure(SourceProblem.Unavailable, notStarted = true)
            SourceStart(active.code, configuration.sourceId, settings, server ?: website(instance.id, checkNotNull(site)))
        }
    }

    private suspend fun secret(source: SourceInstanceId): String = try {
        secrets.read(source)
    } catch (failure: SourceSecretsUnavailableException) {
        throw keyStoreFailure(failure)
    } catch (failure: IOException) {
        throw SourceFailure(SourceProblem.SignInNeeded, cause = failure)
    }?.let(ServerKey::decode)?.key ?: throw SourceFailure(SourceProblem.SignInNeeded)

    /** The session [source] starts with: one already open, which waits for nothing being stored, or the one kept. */
    private suspend fun siteSession(source: SourceInstanceId): SiteSession = try {
        siteSessions.known(source) ?: siteSessions.open(source)
    } catch (failure: SourceSecretsUnavailableException) {
        throw keyStoreFailure(failure)
    } catch (failure: IOException) {
        throw SourceFailure(SourceProblem.SignInNeeded, cause = failure)
    }

    /**
     * Checks the key store now, or joins the check under way, and ends the wait for it if it answers. Changes nothing
     * the store keeps. Just after a check ended, answers what it did without asking again.
     */
    suspend fun checkKeyStore(): KeyStoreCheck = keyStore.checkAgain()

    /** Waits for a key store that could not answer, unless that is under way, as after a source failed for it. */
    internal fun awaitKeyStore() = keyStore.await()

    /**
     * A key store that could not answer keeps what the person signed in with, so it is no reason to sign in again. The
     * source can't be started for anything until the store answers, and nothing kept is deleted or replaced meanwhile.
     * One wait for every such source checks the store after each of [keyStoreRetries] until it answers, which counts
     * as one source change.
     */
    private fun keyStoreFailure(failure: SourceSecretsUnavailableException): SourceFailure {
        keyStore.await()
        return SourceFailure(failure.problem.sourceProblem, cause = failure, notStarted = true)
    }

    /** The sites [source] may use with [session], which the source that starts now gets in place of the one before. */
    private suspend fun website(source: SourceInstanceId, session: SiteSession): SourceAccess.Sites {
        return permitting.withLock {
            // An answer to the start before may still be on its way, and what it changes would go unseen here.
            websites[source]?.end()
            SourceAccess.Sites(load { it.remote.siteOrigins(source) }, session, requests.computeIfAbsent(source) { SiteRequests() }) { keep(source, session) }
                .also { websites[source] = it }
        }
    }

    private suspend fun <T> load(read: (LibraryReader) -> T): T = permitted { database().read(read) }

    private suspend fun <T> store(write: (LibraryWriter) -> T): T = permitted { database().write(write) }

    private suspend fun <T> storeListed(listed: TitleListing, write: (LibraryWriter) -> T): T = storeFrom(listed.ticket.sourceId, listed.account, write = write)

    /**
     * Stores with [write] what [source] answered, unless it got another account than the [account] it was asked with, or
     * asks as another account than [pin] if given.
     */
    private suspend fun <T> storeFrom(source: SourceInstanceId, account: Int, pin: Pin? = null, write: (LibraryWriter) -> T): T = accounts.withLock {
        if (pin != null) checkPin(source, pin) else requireAccount(source, account)
        store(write)
    }

    /** Called while holding [accounts]. */
    private fun requireAccount(source: SourceInstanceId, account: Int) {
        if (accountOf(source) != account) throw SourceFailure(SourceProblem.Unavailable)
    }

    private inline fun <T> permitted(block: () -> T): T = try {
        block()
    } catch (failure: LibraryStaleStateException) {
        throw SourceFailure(SourceProblem.Unavailable, cause = failure)
    }

    private companion object {
        const val MAX_COVER_BYTES = 8 * 1024 * 1024
        const val MAX_COVER_PIXELS = 40_000_000L

        fun LibraryReader.chapter(editionId: EditionId, key: String): ChapterId? =
            remote.remoteChapters(editionId).firstOrNull { it.key == key }?.chapterId

        /** What a source is asked to list for [editionId] again. */
        fun LibraryReader.listedTitle(editionId: EditionId): ListedTitle =
            ListedTitle(remote.remoteEdition(editionId)!!.seriesKey, display.seriesTitle(edition(editionId)!!.seriesId))

        /** As people write it, such as 12 or 12.5, or null for what is no number of a chapter. */
        fun Float.asText(): String? = when {
            isNaN() || isInfinite() || this < 0 -> null
            this == toLong().toFloat() -> toLong().toString()
            else -> toString()
        }
    }
}

/**
 * The account [source] made its requests as: how often it got another one, and for a [website] the account its session
 * signed in as, which an answer can take away without another one beginning. A server's key changes only with another.
 */
internal data class AccountStamp(val source: SourceInstanceId, val website: Boolean, val changes: Int, val token: AccountToken?)

/** Set once the foreground ended a request of the read in whose context it is. */
private class ReadPreemption : AbstractCoroutineContextElement(ReadPreemption) {
    companion object Key : CoroutineContext.Key<ReadPreemption>

    @Volatile
    var happened = false
}

internal class Reconnection(private val agreement: Agreement, private val connect: suspend () -> ReconnectionResult) {
    fun cancel() = agreement.end()
    suspend fun confirm() = connect()
}
