package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.activation.Sha256
import app.renkan.library.Agreement
import app.renkan.library.RemoteChapters
import app.renkan.library.RemoteLinks
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageDigests
import app.renkan.library.index.PageSink
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePageSource
import app.renkan.library.index.RemotePages
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.ReconnectionResult
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.RemoteAddResult
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.SourceLinkSourceChangedException
import app.renkan.library.storage.SourceInstance
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceTicket
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
) : RemoteChapters, RemoteLinks {
    /**
     * Held while a source gets another account, until the one before can answer nothing more, and while
     * storing what an account sent. So that is stored before such a change begins, or not at all.
     */
    private val accounts = Mutex()

    /** How often each source got another account, or may have. Guarded by [accounts]. */
    private val accountChanges = HashMap<SourceInstanceId, Int>()

    private val siteSessions = SiteSessions(secrets)
    private val mutableRefusals = MutableStateFlow(0L)
    private val mutableAccounts = MutableStateFlow(0L)
    private val mutableEndedSignIns = MutableStateFlow(0L)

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
        return ask(source, connection = connection, isEmpty = { it.titles.isEmpty() }) { it.titles(query, page) }.value
    }

    /** What [source] offers beside its popular titles. */
    suspend fun abilities(source: SourceInstanceId, connection: Long? = null): SourceAbilities = ask(source, connection = connection) { it.abilities() }.value

    /**
     * The one page that is the cover at [address], requested by [source] and checked like a page of
     * a chapter. Nothing is kept to compare it with.
     */
    internal fun cover(source: SourceInstanceId, address: String, connection: Long): ChapterPages {
        var permission: SourceTicket? = null
        return RemotePages(
            limits.copy(maxEntryBytes = MAX_COVER_BYTES, maxImagePixels = MAX_COVER_PIXELS),
            source = {
                val (lease, ticket) = use(source, permission, connection)
                permission = ticket
                try {
                    val image = reporting(source) { lease.source.cover(address) }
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

    /** The chapters of [title]. Stores nothing. */
    suspend fun chapters(source: SourceInstanceId, title: ListedTitle, connection: Long? = null): TitleListing = listing(source, title, permission = null, connection).let { found ->
        TitleListing(
            found.ticket, found.listing, found.account, found.details,
            load { it.remote.isInLibrary(source, found.listing.seriesKey, found.listing.editionKey) },
            sites(source),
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
        storeListed(fresh) { it.remote.refreshEdition(opening, fresh.listing, Clock.System.now()) }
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
        val title = load { reader ->
            val key = reader.remote.remoteEdition(editionId)!!.seriesKey
            ListedTitle(key, reader.seriesTitle(editionId))
        }
        val fresh = listing(ticket.source.sourceId, title, ticket.source)
        return storeListed(fresh) { writer ->
            val known = writer.remote.remoteChapters(editionId).size
            writer.remote.refreshEdition(ticket, fresh.listing, Clock.System.now())
            writer.remote.remoteChapters(editionId).size - known
        }
    }

    override suspend fun open(chapterId: ChapterId, replacing: ManifestRevisionId?): ChapterPages {
        val (source, chapter, known) = load { reader ->
            val edition = reader.remote.remoteEditionOf(chapterId)?.let(reader.remote::remoteEdition) ?: return@load null
            val stored = reader.remote.remoteChapters(edition.editionId).first { it.chapterId == chapterId }
            Triple(edition.sourceId, ListedChapter(stored.key, stored.name.orEmpty(), stored.number?.toFloatOrNull(), stored.groups), reader.manifestRevisions(chapterId).lastOrNull())
        } ?: throw SourceFailure(SourceProblem.NotFound)
        val account = accounts.withLock { accountOf(source) }
        // Pages replaced by an earlier try of the same choice are not replaced again.
        val opened = if (known != null && known.id != replacing) {
            OpenedChapter(chapterId, known.id, known.pages.size, source, account, chapter, listed = null)
        } else {
            val answer = ask(source, isEmpty = { it.isEmpty() }) { it.pages(chapter) }
            if (answer.value.isEmpty()) throw SourceFailure(SourceProblem.Failed, "It lists no pages for this chapter.")
            val revision = storeFrom(source, account) { it.remote.storePages(answer.ticket, chapterId, known?.id, answer.value.size) }
            OpenedChapter(chapterId, revision.id, revision.pages.size, source, account, chapter, answer)
        }
        return OpenedPages(opened)
    }

    /** Ends a running source that may no longer be used. Call after anything that can end a permission. */
    suspend fun endWhatIsNotPermitted() = sessions.end { key ->
        val ticket = key as SourceTicket
        try {
            database().read { it.remote.sourceTicket(ticket.sourceId) } != ticket
        } catch (_: LibraryStaleStateException) {
            true
        }
    }

    /** Keeps [secret] for [source] and lets nothing go on with the one before. */
    suspend fun changeSecret(source: SourceInstanceId, secret: String) = changingAccount(source) { secrets.write(source, secret) }

    /**
     * Runs [change], then ends [source], so nothing the account before listed is stored any more. Also
     * when [change] fails, because part of it may have been stored.
     */
    private suspend fun changingAccount(source: SourceInstanceId, change: suspend () -> Unit) = accounts.withLock {
        accountChanges[source] = accountOf(source) + 1
        mutableAccounts.update { it + 1 }
        try {
            change()
        } finally {
            withContext(NonCancellable) { sessions.end { (it as SourceTicket).sourceId == source } }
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
        permitting.withLock {
            database().write { it.remote.approveSite(source, site) }
            websites[source]?.approve(site)
            requests[source]?.approved(site)
        }
    }

    /** Ends what [source] does, and every opening of its chapters, so nothing more comes from [site]. */
    suspend fun removeSite(source: SourceInstanceId, site: SiteOrigin) {
        permitting.withLock {
            database().write { it.remote.removeSite(source, site) }
            websites[source]?.remove(site)
        }
        endWhatIsNotPermitted()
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

    /** Forgets how the person signed in to [source] and ends what it does. */
    suspend fun signOut(source: SourceInstanceId) = changingAccount(source) {
        siteSessions.signOut(source) { database().write { it.remote.endPermission(source) } }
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

    /**
     * Where the pages of one opening are, as one [account] of the source sees them. The source is
     * asked once, when the first one is needed, and again after a failure, since such addresses may
     * expire. All of it happens under the one permission the first answer had, so pages from before
     * and after the source was connected again never mix: opening the chapter again gets another one.
     */
    private inner class OpenedChapter(
        private val chapterId: ChapterId,
        private val revisionId: ManifestRevisionId,
        private val pageCount: Int,
        val source: SourceInstanceId,
        val account: Int,
        private val chapter: ListedChapter,
        private var listed: Answer<List<SourcePage>>?,
        @Volatile private var permission: SourceTicket? = listed?.ticket,
    ) : RemotePageSource, PageDigests {
        /** Guards [listed]. */
        private val listing = Mutex()

        /** The same opening under the same permission, with nothing listed yet. */
        fun askedAs(account: Int) = OpenedChapter(chapterId, revisionId, pageCount, source, account, chapter, listed = null, permission)

        override suspend fun open(page: PageReference): RemotePageImage {
            accounts.withLock { requireAccount(source, account) }
            val answer = listing.withLock {
                listed ?: ask(source, permission, isEmpty = { it.isEmpty() }) { it.pages(chapter) }.also {
                    permission = it.ticket
                    listed = it
                }
            }
            if (answer.value.size != pageCount) throw ChapterChangedException("The source lists ${answer.value.size} pages instead of $pageCount.")
            val lease = use(source, answer.ticket).first
            try {
                val image = reporting(source) { lease.source.image(answer.value[page.ordinal]) }
                return RemotePageImage(ReleasingStream(image.bytes, lease), image.byteCount, image.sha256)
            } catch (failure: Throwable) {
                lease.close()
                listing.withLock { if (listed === answer) listed = null }
                throw failure
            }
        }

        override suspend fun establish(page: PageReference, sha256: String, image: CheckedImage): String = storeFrom(source, account) {
            it.remote.establishPage(
                checkNotNull(permission), chapterId, revisionId, page.id, sha256, PageSize(image.width, image.height, image.byteCount), image.orientation,
            )
        }
    }

    /** Keeps the source running until its answer was read or given up. */
    private class ReleasingStream(input: InputStream, private val lease: AutoCloseable) : FilterInputStream(input) {
        override fun close() = lease.use { super.close() }
    }

    private class Answer<T>(val ticket: SourceTicket, val value: T)

    private suspend fun listing(source: SourceInstanceId, title: ListedTitle, permission: SourceTicket?, connection: Long? = null): TitleListing {
        val account = accounts.withLock { accountOf(source) }
        val answer = ask(source, permission, connection, isEmpty = { it.chapters.isEmpty() }) { it.chapters(title) }
        val listing = try {
            RemoteEditionListing(
                title.key,
                answer.value.title.ifBlank { title.title },
                answer.value.chapters.map {
                    RemoteChapterListing(it.key, it.name.ifBlank { null }, it.number?.asText(), it.groups.filter(String::isNotBlank).joinToString(", ").ifEmpty { null }, it.groups.filter(String::isNotBlank))
                },
            )
        } catch (failure: IllegalArgumentException) {
            throw SourceFailure(SourceProblem.Failed, failure.message, failure)
        }
        return TitleListing(answer.ticket, listing, account, answer.value.details)
    }

    /** Asks [source] once, under [permission] if given, and returns the answer unless that ended meanwhile. */
    private suspend fun <T> ask(
        source: SourceInstanceId,
        permission: SourceTicket? = null,
        connection: Long? = null,
        isEmpty: (T) -> Boolean = { false },
        request: suspend (RunningSource) -> T,
    ): Answer<T> {
        val (lease, ticket) = use(source, permission, connection)
        val value = lease.use { reporting(source, isEmpty) { request(it.source) } }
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
        } catch (failure: SourceFailure) {
            val problem = if (failure.problem == SourceProblem.Failed) seen.problemSince(before) ?: failure.problem else failure.problem
            val refused = if (problem == SourceProblem.OriginNotApproved) seen.refusedSince(before) else emptySet()
            if (problem == failure.problem && refused.isEmpty()) throw failure
            throw SourceFailure(problem, failure.detail, failure, refused)
        } finally {
            if (seen.problemSince(before) == SourceProblem.OriginNotApproved) mutableRefusals.update { it + 1 }
        }
    }

    /** Keeps renewed cookies, for which nobody waits. */
    private fun keep(session: SiteSession) {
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

    private suspend fun use(source: SourceInstanceId, permission: SourceTicket?, connection: Long? = null): Pair<SourceSessions.Lease, SourceTicket> {
        val (ticket, instance) = load { it.remote.sourceTicket(source) to it.remote.source(source)!! }
        if ((permission != null && permission != ticket) || (connection != null && connection != ticket.connection)) throw SourceFailure(SourceProblem.Unavailable)
        websites[source]?.session?.takeIf { it.isUnsaved }?.let { sessions.scope.launch { save(it) } }
        return reporting(source) { sessions.acquire(ticket) { start(instance, ticket) } } to ticket
    }

    /** Checks the permission, the extension's file and whether Renkan can sign in for it, just before it starts. */
    private suspend fun start(instance: SourceInstance, ticket: SourceTicket): SourceStart {
        // Other sources may have had their turn since it was given.
        if (load { it.remote.sourceTicket(instance.id) } != ticket) throw SourceFailure(SourceProblem.Unavailable)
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
        val access = if (signIn == null || configuration.server == null) website(instance.id) else SourceAccess.Server(configuration.server, signIn.header, secret(instance.id))
        return SourceStart(active.code, configuration.sourceId, configuration.server?.let { signIn?.settings(it.address) }.orEmpty(), access)
    }

    private suspend fun secret(source: SourceInstanceId): String = try {
        secrets.read(source)
    } catch (failure: IOException) {
        throw SourceFailure(SourceProblem.SignInNeeded, cause = failure)
    } ?: throw SourceFailure(SourceProblem.SignInNeeded)

    private suspend fun website(source: SourceInstanceId): SourceAccess.Sites {
        val session = try {
            siteSessions.open(source)
        } catch (failure: IOException) {
            throw SourceFailure(SourceProblem.SignInNeeded, cause = failure)
        }
        return permitting.withLock {
            // An answer to the start before may still be on its way, and what it changes would go unseen here.
            websites[source]?.end()
            SourceAccess.Sites(load { it.remote.siteOrigins(source) }, session, requests.computeIfAbsent(source) { SiteRequests() }) { keep(session) }
                .also { websites[source] = it }
        }
    }

    private suspend fun <T> load(read: (LibraryReader) -> T): T = permitted { database().read(read) }

    private suspend fun <T> store(write: (LibraryWriter) -> T): T = permitted { database().write(write) }

    private suspend fun <T> storeListed(listed: TitleListing, write: (LibraryWriter) -> T): T = storeFrom(listed.ticket.sourceId, listed.account, write)

    /** Stores with [write] what [source] answered, unless it got another account than the [account] it was asked with. */
    private suspend fun <T> storeFrom(source: SourceInstanceId, account: Int, write: (LibraryWriter) -> T): T = accounts.withLock {
        requireAccount(source, account)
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

        fun LibraryReader.seriesTitle(editionId: EditionId): String {
            val series = edition(editionId)!!.seriesId
            return series().first { it.id == series }.title
        }

        /** As people write it, such as 12 or 12.5, or null for what is no number of a chapter. */
        fun Float.asText(): String? = when {
            isNaN() || isInfinite() || this < 0 -> null
            this == toLong().toFloat() -> toLong().toString()
            else -> toString()
        }
    }
}

internal class Reconnection(private val agreement: Agreement, private val connect: suspend () -> ReconnectionResult) {
    fun cancel() = agreement.end()
    suspend fun confirm() = connect()
}
