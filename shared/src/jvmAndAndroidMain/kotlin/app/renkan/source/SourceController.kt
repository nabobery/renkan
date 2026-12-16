package app.renkan.source

import app.renkan.activation.ExtensionsState
import app.renkan.activation.PackageApproval
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.RepositoriesState
import app.renkan.library.LibraryController
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstance
import app.renkan.library.storage.SourceInstanceExistsException
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceServer
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sets up sources in the library's database and browses them through [gateway].
 *
 * A change of the repositories or extensions, or of a source here, ends what a source that may no
 * longer be used still does, whoever asked for it. What is listed lives only as long as this
 * controller. Close it before the library.
 */
class SourceController(
    private val database: suspend () -> LibraryDatabase,
    private val gateway: SourceGateway,
    private val secrets: SourceSecrets,
    private val library: LibraryController,
    repositories: Flow<RepositoriesState>,
    extensions: Flow<ExtensionsState>,
    private val scope: CoroutineScope,
    /** Accepts plain HTTP to this device, only for builds that replay fixtures. */
    private val allowLoopbackHttp: Boolean = false,
) : Sources {
    private val mutableState = MutableStateFlow(SourcesState())
    override val state: StateFlow<SourcesState> = mutableState.asStateFlow()
    private val work = SupervisorJob(scope.coroutineContext[Job])

    /** Held from reading the sources until showing them, so what is shown never goes back. */
    private val publishing = Mutex()

    /** Guards what follows, and every change of what is browsed. Never held while suspending. */
    private val lock = Any()
    private var listing: Job? = null
    private var listed = 0
    private var opening: Job? = null
    private var opened: TitleListing? = null
    private val refreshing = HashSet<EditionId>()

    init {
        scope.launch(work) {
            combine(repositories, extensions) { known, installed ->
                known.repositories.map { Triple(it.id, it.enabled, it.snapshot) } to installed.extensions.map { it.active to it.standing }
            }.distinctUntilChanged().collect { settle() }
        }
    }

    override fun setUp(offer: SourceOffer, address: String, key: String) {
        val server = SourceServer.parse(address.trim()) ?: return say("Enter the server's address, such as https://komga.example.")
        if (!server.mayBeContacted()) return say("Renkan only connects to servers over https://.")
        val secret = usableKey(key) ?: return
        change {
            val id = try {
                database().write {
                    it.remote.addSource(SourceConfiguration(offer.packageName, offer.sourceId, server), offer.origin, SourceLabels(offer.name.ifBlank { null }, offer.language))
                }
            } catch (_: SourceInstanceExistsException) {
                return@change "${offer.name} is already set up for this server. Choose another of the extension's sources for another account."
            }
            // Without it the source asks for its key, also after ending right here.
            try {
                gateway.changeSecret(id, secret)
            } catch (_: IOException) {
                return@change "${offer.name} was added, but its key couldn't be saved. Choose Change key to enter it again."
            }
            publish()
            browse(id)
            null
        }
    }

    override fun changeKey(source: SourceInstanceId, key: String) {
        val secret = usableKey(key) ?: return
        change {
            gateway.changeSecret(source, secret)
            null
        }
    }

    override fun setEnabled(source: SourceInstanceId, enabled: Boolean) = change {
        database().write { it.remote.setSourceEnabled(source, enabled) }
        null
    }

    override fun reconnect(source: ConfiguredSource) {
        val other = source.standing as? SourceStanding.OtherExtension ?: return
        change {
            try {
                database().write { it.remote.reconnectSource(source.id, source.connection, other.origin) }
                null
            } catch (_: SourceInstanceExistsException) {
                "This source is already set up with that extension."
            } catch (stale: LibraryStaleStateException) {
                if (!database().read { reader -> reader.isOutdated(source.id) }) throw stale
                "The repository lists a newer version of this extension. Update it, then try again."
            }
        }
    }

    override fun browse(source: SourceInstanceId?) {
        synchronized(lock) {
            forget()
            mutableState.update { it.copy(browsing = source?.let(::Browsing)) }
        }
        if (source != null) list(SourceQuery.Popular)
    }

    override fun list(query: SourceQuery) {
        synchronized(lock) {
            val source = mutableState.value.browsing?.source ?: return
            forget()
            listed = 0
            mutableState.update { it.copy(browsing = Browsing(source, query)) }
        }
        next()
    }

    override fun more() {
        if (mutableState.value.browsing?.hasMore == true) next()
    }

    /** Lists the part after the last one that was, unless one is on its way. */
    private fun next() {
        synchronized(lock) {
            val browsing = mutableState.value.browsing ?: return
            if (browsing.loading) return
            show { it.copy(loading = true, problem = null) }
            val page = listed + 1
            scope.launch(work, start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]
                val answer = answerOf { gateway.titles(browsing.source, browsing.query, page) }
                synchronized(lock) {
                    if (listing !== job) return@synchronized
                    answer.onSuccess { listed = page }
                    show { shown ->
                        answer.fold(
                            { part -> shown.copy(titles = shown.titles + part.titles, hasMore = part.hasMore && part.titles.isNotEmpty(), loading = false) },
                            { shown.copy(loading = false, problem = it.problem()) },
                        )
                    }
                }
            }.also { listing = it }
        }.start()
    }

    override fun open(title: ListedTitle?) {
        synchronized(lock) {
            val browsing = mutableState.value.browsing ?: return
            opening?.cancel()
            opened = null
            show { it.copy(opened = title?.let { title -> OpenedTitle(title, loading = true) }) }
            if (title == null) return
            scope.launch(work, start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]
                val answer = answerOf { gateway.chapters(browsing.source, title) }
                synchronized(lock) {
                    if (opening !== job) return@synchronized
                    opened = answer.getOrNull()
                    showTitle { it.copy(chapters = answer.getOrNull()?.listing?.chapters, loading = false, problem = answer.exceptionOrNull()?.problem()) }
                }
            }.also { opening = it }
        }.start()
    }

    override fun retry() {
        val browsing = mutableState.value.browsing ?: return
        val title = browsing.opened
        when {
            title != null -> if (title.problem != null) open(title.title)
            browsing.problem != null -> next()
        }
    }

    override fun add(allowSameTitle: Boolean) = withOpened { listing ->
        val title = listing.listing.seriesTitle
        try {
            // Leaving the title meanwhile must not keep what was stored from the library shown.
            withContext(NonCancellable) {
                val added = gateway.add(listing, allowSameTitle)
                showIfStillOpened(listing) { it.copy(added = true, asksSameTitle = false) }
                library.showStored(
                    when (added.outcome) {
                        RemoteAddOutcome.Added -> "Added “$title” to your library."
                        RemoteAddOutcome.Restored -> "Restored “$title” to your library."
                        RemoteAddOutcome.AlreadyInLibrary -> "“$title” is already in your library."
                    },
                )
            }
        } catch (_: SameTitleException) {
            showIfStillOpened(listing) { it.copy(asksSameTitle = true) }
        }
    }

    override fun declineSameTitle() = synchronized(lock) { showTitle { it.copy(asksSameTitle = false) } }

    override fun read(chapterKey: String) = withOpened { listing -> library.openWhileWanted(gateway.keepForReading(listing, chapterKey)) }

    /** Runs [action] with the listing shown, until the person leaves it, and says why it failed. */
    private fun withOpened(action: suspend (TitleListing) -> Unit) {
        synchronized(lock) {
            val listing = opened ?: return
            opening?.cancel()
            scope.launch(work, start = CoroutineStart.LAZY) {
                answerOf { action(listing) }.onFailure { say(it.problem().explanation()) }
            }.also { opening = it }
        }.start()
    }

    override fun refresh(editionId: EditionId) {
        val title = library.state.value.editions.firstOrNull { it.id == editionId && it.fromSource }?.seriesTitle ?: return
        synchronized(lock) { if (!refreshing.add(editionId)) return }
        scope.launch(work) {
            try {
                library.showStored("Checking “$title” for new chapters…")
                val found = answerOf { gateway.refresh(editionId) }
                library.showStored(
                    found.fold(
                        { count ->
                            when (count) {
                                0 -> "“$title” has no new chapters."
                                1 -> "“$title” has 1 new chapter."
                                else -> "“$title” has $count new chapters."
                            }
                        },
                        { "“$title” wasn't checked. ${it.problem().explanation()}" },
                    ),
                )
            } finally {
                synchronized(lock) { refreshing -= editionId }
            }
        }
    }

    override fun dismissNotice() = mutableState.update { it.copy(notice = null) }

    /** Ends every request and waits until none uses the database. */
    suspend fun close() {
        work.cancel()
        work.join()
    }

    private fun say(notice: String) = mutableState.update { it.copy(notice = notice) }

    /** The key as a header carries it, or null after saying why it cannot be one. */
    private fun usableKey(key: String): String? =
        key.trim().takeIf { it.isNotEmpty() && it.all { character -> character in '!'..'~' } }.also { if (it == null) say("Enter the key exactly as the server shows it.") }

    private fun SourceServer.mayBeContacted(): Boolean =
        address.startsWith("https://") || (allowLoopbackHttp && address.removePrefix("http://").substringBefore('/').substringBefore(':') in setOf("localhost", "127.0.0.1"))

    /** Runs [change], which returns why it was refused, if it was, and shows the sources as stored. */
    private fun change(change: suspend () -> String?) {
        mutableState.update { it.copy(notice = null) }
        scope.launch(work) {
            val refusal = try {
                change()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: LibraryStaleStateException) {
                "The source or its extension changed meanwhile. Check it and try again."
            } catch (_: Exception) {
                "The change couldn't be saved. Try again."
            }
            if (refusal != null) say(refusal)
            withContext(NonCancellable) { settle() }
        }
    }

    /** Stops what is asked for the source browsed before. Called under [lock]. */
    private fun forget() {
        listing?.cancel()
        opening?.cancel()
        listing = null
        opening = null
        opened = null
    }

    /** Called under [lock]. */
    private fun show(change: (Browsing) -> Browsing) = mutableState.update { it.copy(browsing = it.browsing?.let(change)) }

    /** Called under [lock]. */
    private fun showTitle(change: (OpenedTitle) -> OpenedTitle) = show { it.copy(opened = it.opened?.let(change)) }

    private fun showIfStillOpened(listing: TitleListing, change: (OpenedTitle) -> OpenedTitle) =
        synchronized(lock) { if (opened === listing) showTitle(change) }

    /** Ends what is no longer permitted and shows the sources as stored. */
    private suspend fun settle() {
        answerOf { gateway.endWhatIsNotPermitted() }
        publish()
    }

    private suspend fun publish() = publishing.withLock {
        val stored = try {
            database().read { reader -> Stored(reader.remote.sources(), reader.installed(), reader.offers(), reader.outdated().map { it.name.ifBlank { it.packageName } }) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return@withLock
        }
        val keys = stored.sources.filterTo(HashSet()) { source ->
            try {
                secrets.read(source.id) != null
            } catch (_: IOException) {
                false
            }
        }
        mutableState.update { current ->
            current.copy(
                loaded = true,
                sources = stored.sources.map { source ->
                    ConfiguredSource(source.id, source.displayName, source.configuration.server?.address.orEmpty(), stored.standing(source, hasKey = source in keys), source.connection)
                },
                offers = stored.offers,
                needingUpdate = stored.needingUpdate,
            )
        }
    }

    /** The active versions that may be used by name, each with its repository's address. */
    private class Stored(
        val sources: List<SourceInstance>,
        val installed: Map<String, Pair<PackageApproval, String>>,
        val offers: List<SourceOffer>,
        val needingUpdate: List<String>,
    ) {
        fun standing(source: SourceInstance, hasKey: Boolean): SourceStanding {
            val (active, address) = installed[source.configuration.packageName] ?: return if (source.enabled) SourceStanding.ExtensionMissing else SourceStanding.Off
            val origin = SourceOrigin(active.repositoryId!!, active.signer)
            return when {
                origin != source.repositoryId?.let { SourceOrigin(it, source.signer) } -> SourceStanding.OtherExtension(origin, address, source.repositoryAddress)
                !source.enabled -> SourceStanding.Off
                !hasKey -> SourceStanding.KeyMissing
                else -> SourceStanding.Ready
            }
        }
    }

    private fun LibraryReader.installed(): Map<String, Pair<PackageApproval, String>> {
        val repositories = catalog.repositories().filter { it.enabled }.associateBy { it.id }
        return activation.records().values.mapNotNull { it.active }
            .mapNotNull { active -> repositories[active.repositoryId]?.let { active.packageName to (active to it.address) } }.toMap()
    }

    /** What the repositories list for the active versions of extensions Renkan can sign in for. */
    private fun LibraryReader.offers(): List<SourceOffer> = installed().values.map { it.first }.filter { ServerSignIn.of(it.packageName) != null }.flatMap { active ->
        val listed = catalog.catalog(active.repositoryId!!)?.packages?.firstOrNull { it.packageName == active.packageName && it.versionCode == active.versionCode }
        listed?.sources.orEmpty().map { SourceOffer(active.packageName, SourceOrigin(active.repositoryId, active.signer), it.id, it.name, it.language) }
    }

    /** The newer versions listed for installed extensions Renkan can sign in for. A repository vouches only for the sources of the version it lists. */
    private fun LibraryReader.outdated(): List<CatalogPackage> = installed().values.map { it.first }.filter { ServerSignIn.of(it.packageName) != null }.mapNotNull { active ->
        catalog.catalog(active.repositoryId!!)?.packages?.firstOrNull { it.packageName == active.packageName && it.versionCode > active.versionCode }
    }

    private fun LibraryReader.isOutdated(source: SourceInstanceId): Boolean {
        val packageName = remote.sources().firstOrNull { it.id == source }?.configuration?.packageName
        return outdated().any { it.packageName == packageName }
    }

    private companion object {
        /** [ask]'s answer or why there is none, except for being cancelled. */
        suspend fun <T> answerOf(ask: suspend () -> T): Result<T> = try {
            Result.success(ask())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Result.failure(failure)
        }

        fun Throwable.problem(): SourceProblem = (this as? SourceFailure)?.problem ?: SourceProblem.Failed
    }
}
