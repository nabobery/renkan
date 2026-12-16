package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.library.RemoteChapters
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageDigests
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePageSource
import app.renkan.library.index.RemotePages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.RemoteAddResult
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.SourceInstance
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceTicket
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A title's chapters as [ticket]'s source listed them, ready to be stored while that permission lasts
 * and the source keeps its [account].
 */
class TitleListing internal constructor(val ticket: SourceTicket, val listing: RemoteEditionListing, internal val account: Int, val details: TitleDetails = TitleDetails(), val inLibrary: Boolean = false)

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
) : RemoteChapters {
    /**
     * Held while a source gets another account, until the one before can answer nothing more, and while
     * storing what an account sent. So that is stored before such a change begins, or not at all.
     */
    private val accounts = Mutex()

    /** How often each source got another account, or may have. Guarded by [accounts]. */
    private val accountChanges = HashMap<SourceInstanceId, Int>()

    /**
     * Part [page] of what [source] lists for [query], counted from 1. Stores nothing. A source that
     * cannot answer such a query fails with [SourceProblem.Unsupported].
     */
    suspend fun titles(source: SourceInstanceId, query: SourceQuery, page: Int, connection: Long? = null): ListedTitles {
        require(page >= 1) { "Parts are counted from 1." }
        return ask(source, connection = connection) { it.titles(query, page) }.value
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
                    val image = lease.source.cover(address)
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
        TitleListing(found.ticket, found.listing, found.account, found.details, load { it.remote.isInLibrary(source, found.listing.seriesKey, found.listing.editionKey) })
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
     */
    suspend fun add(title: TitleListing, allowSameTitle: Boolean): RemoteAddResult = storeListed(title) { writer ->
        val others = writer.remote.editionsTitled(title.listing.seriesTitle)
        val added = writer.remote.addEdition(title.ticket, title.listing, Clock.System.now())
        if (!allowSameTitle && others.any { it != added.editionId }) throw SameTitleException(title.listing.seriesTitle)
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
            val answer = ask(source) { it.pages(chapter) }
            if (answer.value.isEmpty()) throw SourceFailure(SourceProblem.Failed, "It lists no pages for this chapter.")
            val revision = storeFrom(source, account) { it.remote.storePages(answer.ticket, chapterId, known?.id, answer.value.size) }
            OpenedChapter(chapterId, revision.id, revision.pages.size, source, account, chapter, answer)
        }
        return RemotePages(limits, opened, opened)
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
        try {
            change()
        } finally {
            withContext(NonCancellable) { sessions.end { (it as SourceTicket).sourceId == source } }
        }
    }

    /** Called while holding [accounts]. */
    private fun accountOf(source: SourceInstanceId): Int = accountChanges[source] ?: 0

    /**
     * The pages of one opening of a chapter. The source is asked where they are once, when the first
     * one is needed, and again after a failure, since such addresses may expire. All of it happens
     * under the one permission the first answer had and while the source keeps its [account], so pages
     * from before and after the source was connected again or got another key never mix: opening the
     * chapter again gets another one.
     */
    private inner class OpenedChapter(
        private val chapterId: ChapterId,
        private val revisionId: ManifestRevisionId,
        private val pageCount: Int,
        private val source: SourceInstanceId,
        private val account: Int,
        private val chapter: ListedChapter,
        private var listed: Answer<List<SourcePage>>?,
    ) : RemotePageSource, PageDigests {
        /** Guards [listed]. */
        private val listing = Mutex()

        @Volatile
        private var permission: SourceTicket? = listed?.ticket

        override suspend fun open(page: PageReference): RemotePageImage {
            accounts.withLock { requireAccount(source, account) }
            val answer = listing.withLock {
                listed ?: ask(source, permission) { it.pages(chapter) }.also {
                    permission = it.ticket
                    listed = it
                }
            }
            if (answer.value.size != pageCount) throw ChapterChangedException("The source lists ${answer.value.size} pages instead of $pageCount.")
            val lease = use(source, answer.ticket).first
            try {
                val image = lease.source.image(answer.value[page.ordinal])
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
        val answer = ask(source, permission, connection) { it.chapters(title) }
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
        request: suspend (RunningSource) -> T,
    ): Answer<T> {
        val (lease, ticket) = use(source, permission, connection)
        val value = lease.use { request(it.source) }
        if (load { it.remote.sourceTicket(source) } != ticket) throw SourceFailure(SourceProblem.Unavailable)
        return Answer(ticket, value)
    }

    private suspend fun use(source: SourceInstanceId, permission: SourceTicket?, connection: Long? = null): Pair<SourceSessions.Lease, SourceTicket> {
        val (ticket, instance) = load { it.remote.sourceTicket(source) to it.remote.source(source)!! }
        if ((permission != null && permission != ticket) || (connection != null && connection != ticket.connection)) throw SourceFailure(SourceProblem.Unavailable)
        return sessions.acquire(ticket) { start(instance, ticket) } to ticket
    }

    /** Checks the permission, the extension's file and whether Renkan can sign in for it, just before it starts. */
    private suspend fun start(instance: SourceInstance, ticket: SourceTicket): SourceStart {
        // Other sources may have had their turn since it was given.
        if (load { it.remote.sourceTicket(instance.id) } != ticket) throw SourceFailure(SourceProblem.Unavailable)
        val configuration = instance.configuration
        val signIn = ServerSignIn.of(configuration.packageName) ?: throw SourceFailure(SourceProblem.Unsupported)
        val server = configuration.server ?: throw SourceFailure(SourceProblem.Unsupported)
        val active = try {
            packages().code(configuration.packageName, ticket.extension)
        } catch (failure: IOException) {
            throw SourceFailure(SourceProblem.Unavailable, cause = failure)
        } ?: throw SourceFailure(SourceProblem.Unavailable)
        if (active.usesRuntime) throw SourceFailure(SourceProblem.Unsupported)
        val secret = try {
            secrets.read(instance.id)
        } catch (failure: IOException) {
            throw SourceFailure(SourceProblem.SignInNeeded, cause = failure)
        } ?: throw SourceFailure(SourceProblem.SignInNeeded)
        return SourceStart(active.code, configuration.sourceId, signIn.settings(server.address), SourceAccess(server, signIn.header, secret))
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
