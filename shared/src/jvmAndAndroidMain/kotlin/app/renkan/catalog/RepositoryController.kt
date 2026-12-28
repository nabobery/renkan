package app.renkan.catalog

import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RefreshTicket
import app.renkan.library.storage.RepositoryExistsException
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.RepositoryRecord
import app.renkan.library.storage.RepositoryWriter
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the repositories in the library's database, apart from the library's own actions.
 *
 * Each refresh is its own job. It takes a ticket in one transaction, fetches and decodes outside any,
 * and publishes in another that checks the ticket, so a response that arrives after the repository
 * was refreshed again, disabled or removed changes nothing. Up to [MAX_RUNNING] refreshes run at
 * once, and others wait for one to end. Each has [deadline] to fetch and decode, and what it got in
 * time is stored even when storing takes longer.
 *
 * Changes run one at a time in the order they were asked for and never wait for a refresh. Whatever
 * is shown is read after the commits it reflects, also when a refresh was cancelled while it
 * committed. Questions and running refreshes live only as long as this controller.
 *
 * [database] returns the library's one open database. Close this controller before the library.
 */
class RepositoryController internal constructor(
    private val database: suspend () -> LibraryDatabase,
    private val scope: CoroutineScope,
    private val fetcher: RepositoryFetcher,
    override val host: PackageHost,
    private val clock: Clock = Clock.System,
    private val deadline: Duration = 60.seconds,
) : SourceRepositories {

    /** [allowLoopbackHttp] accepts plain HTTP to this device, only for builds that replay fixtures. */
    constructor(database: suspend () -> LibraryDatabase, scope: CoroutineScope, host: PackageHost, allowLoopbackHttp: Boolean = false) :
        this(database, scope, RepositoryFetcher(HttpCatalogTransport(), allowLoopbackHttp = allowLoopbackHttp), host)

    private val mutableState = MutableStateFlow(RepositoriesState())
    override val state: StateFlow<RepositoriesState> = mutableState.asStateFlow()

    private val slots = Semaphore(MAX_RUNNING)

    /** Every refresh and read until it is done with the database, including those no longer in [running]. */
    private val work = SupervisorJob(scope.coroutineContext[Job])

    /** Guards what follows, and every change of [state]. Never held while suspending. */
    private val lock = Any()
    private var records = emptyList<RepositoryRecord>()
    private val running = HashMap<RepositoryId, Job>()
    private val questions = HashMap<RepositoryId, RepositoryQuestion>()

    /** How many changes that end a repository's refresh are waiting or being stored. */
    private val ending = HashMap<RepositoryId, Int>()
    private var openId: RepositoryId? = null
    private var closed = false

    /** Held from reading the repositories until showing them, so what is shown never goes back to an earlier read. */
    private val listing = Mutex()

    private val changes = Channel<suspend (LibraryDatabase) -> String?>(Channel.UNLIMITED)
    private val editor: Job = scope.launch {
        publish()
        for (change in changes) apply(change)
    }

    override fun add(address: String) {
        val parsed = fetcher.address(address.trim())
            ?: return show("Enter the full https:// address of the repository's index.")
        change { db ->
            val id = db.write { writer ->
                if (writer.catalog.repositories().size >= MAX_REPOSITORIES) null else writer.catalog.addRepository(parsed.text)
            } ?: return@change "Renkan keeps up to $MAX_REPOSITORIES repositories. Remove one first."
            publish()
            refresh(id)
            null
        }
    }

    override fun refresh(id: RepositoryId) = start(id, acceptedKey = null)

    private fun start(id: RepositoryId, acceptedKey: String?) {
        synchronized(lock) {
            if (closed || id in running || id in ending || records.none { it.id == id && it.enabled }) return
            questions -= id
            val job = scope.launch(work, start = CoroutineStart.LAZY) { run(id, acceptedKey) }
            running[id] = job
            render()
            job.invokeOnCompletion { ended(id, job) }
            job
        }.start()
    }

    override fun cancelRefresh(id: RepositoryId) {
        synchronized(lock) { stop(id) }
    }

    override fun answer(id: RepositoryId, question: RepositoryQuestion, allow: Boolean) {
        synchronized(lock) {
            if (id in running || questions[id] != question) return
            questions -= id
            render()
        }
        if (!allow) return
        when (question) {
            is RepositoryQuestion.AcceptSigningKey -> start(id, acceptedKey = question.stated)
            is RepositoryQuestion.ContactOrigin -> change { db ->
                db.write { it.catalog.approveOrigin(id, question.origin) }
                refresh(id)
                null
            }
        }
    }

    override fun setEnabled(id: RepositoryId, enabled: Boolean) = changeAndStop(id) { db ->
        db.write { it.catalog.setRepositoryEnabled(id, enabled) }
        null
    }

    override fun remove(id: RepositoryId) = changeAndStop(id) { db ->
        db.write { it.catalog.removeRepository(id) }
        null
    }

    override fun open(id: RepositoryId?) {
        synchronized(lock) {
            openId = id
            if (mutableState.value.opened?.repositoryId != id) mutableState.value = mutableState.value.copy(opened = null)
        }
        if (id != null) scope.launch(work) { publish() }
    }

    override fun choose(change: (ContentChoices) -> ContentChoices) = change { db ->
        db.write { it.catalog.setContentChoices(change(it.catalog.contentChoices())) }
        null
    }

    override fun dismissNotice() = show(null)

    /** Stops every refresh and waits for changes already asked for. Nothing starts afterwards. */
    suspend fun close() {
        synchronized(lock) { closed = true }
        work.cancel()
        changes.close()
        editor.join()
        work.join()
    }

    /**
     * Stops the refresh of [id] before queueing [change], so a slow server delays neither. Until the
     * change is stored no other refresh starts, because it would belong to the repository as it was.
     */
    private fun changeAndStop(id: RepositoryId, change: suspend (LibraryDatabase) -> String?) {
        synchronized(lock) {
            stop(id)
            questions -= id
            ending[id] = (ending[id] ?: 0) + 1
            render()
        }
        change { db ->
            try {
                change(db)
            } finally {
                synchronized(lock) { if (ending.getValue(id) == 1) ending -= id else ending[id] = ending.getValue(id) - 1 }
            }
        }
    }

    /** Called under [lock]. */
    private fun stop(id: RepositoryId) {
        val job = running.remove(id) ?: return
        // It may have asked already, without having recorded that it did.
        questions -= id
        job.cancel()
        render()
    }

    private fun ended(id: RepositoryId, job: Job) {
        synchronized(lock) {
            if (running[id] === job) {
                running -= id
                render()
            }
        }
    }

    private fun change(change: suspend (LibraryDatabase) -> String?) {
        changes.trySend(change)
    }

    private suspend fun apply(change: suspend (LibraryDatabase) -> String?) {
        val notice = try {
            change(database())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            describe(failure)
        }
        publish()
        if (notice != null) show(notice)
    }

    private suspend fun run(id: RepositoryId, acceptedKey: String?) {
        try {
            slots.withPermit {
                val db = database()
                val ticket = db.write { it.catalog.beginRefresh(id) }
                val problem = try {
                    val fetched = withTimeoutOrNull(deadline) { fetch(db, id) } ?: throw CatalogFetchException(RefreshProblem.TimedOut)
                    publishOrAsk(db, ticket, fetched, acceptedKey)
                } catch (failure: CatalogFetchException) {
                    failure.problem
                }
                if (problem != null) db.writeUnlessCancelled { it.recordRefreshFailure(ticket, problem, clock.now()) }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: LibraryStaleStateException) {
            // The repository moved on, so this refresh has nothing to say about it.
        } catch (_: Exception) {
            show("Renkan couldn't update its repositories. Try again.")
        } finally {
            // Cancelling can arrive after the commit, so only the database says what was stored.
            withContext(NonCancellable) { publish() }
        }
    }

    /** Commits what [block] stores, unless this refresh was cancelled by the time it is done. */
    private suspend fun LibraryDatabase.writeUnlessCancelled(block: (RepositoryWriter) -> Unit) {
        val refresh = currentCoroutineContext()
        write {
            block(it.catalog)
            refresh.ensureActive()
        }
    }

    private suspend fun fetch(db: LibraryDatabase, id: RepositoryId): FetchOutcome {
        val (record, approved) = db.read { it.catalog.repository(id) to it.catalog.approvedOrigins(id) }
        val address = record?.let { fetcher.address(it.address) } ?: throw CatalogFetchException(RefreshProblem.UnusableAddress)
        return fetcher.fetch(address, approved)
    }

    /** Stores what was fetched, or asks about it. Returns why nothing was stored, or null when it was. */
    private suspend fun publishOrAsk(db: LibraryDatabase, ticket: RefreshTicket, fetched: FetchOutcome, acceptedKey: String?): RefreshProblem? {
        val catalog = when (fetched) {
            is FetchOutcome.Fetched -> fetched.catalog
            is FetchOutcome.NeedsApproval -> return ask(ticket, RepositoryQuestion.ContactOrigin(fetched.use, fetched.origin))
        }
        val stated = catalog.repository.signingKey
        val previous = db.read { it.catalog.repository(ticket.repositoryId) }?.published?.signingKey
        if (previous != null && stated != previous && stated != acceptedKey) return ask(ticket, RepositoryQuestion.AcceptSigningKey(previous, stated))
        return try {
            db.writeUnlessCancelled { it.activateCatalog(ticket, catalog, clock.now()) }
            null
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: LibraryStaleStateException) {
            throw failure
        } catch (_: Exception) {
            RefreshProblem.NotStored
        }
    }

    private suspend fun ask(ticket: RefreshTicket, question: RepositoryQuestion): RefreshProblem {
        val job = currentCoroutineContext()[Job]
        synchronized(lock) {
            if (running[ticket.repositoryId] === job) questions[ticket.repositoryId] = question
        }
        return RefreshProblem.NeedsApproval
    }

    private fun show(notice: String?) {
        synchronized(lock) { mutableState.value = mutableState.value.copy(notice = notice) }
    }

    /** Reads the repositories and shows them. When they cannot be read, what is shown stays. */
    private suspend fun publish() {
        listing.withLock {
            val (wanted, shown) = synchronized(lock) { openId to mutableState.value.opened }
            val read = try {
                database().read { reader ->
                    val catalog = reader.catalog
                    val records = catalog.repositories()
                    val current = records.firstOrNull { it.id == wanted }
                    val opened = when {
                        current == null -> null
                        shown?.repositoryId == current.id && shown.snapshot == current.snapshot -> shown
                        else -> OpenedCatalog(current.id, current.snapshot, catalog.catalog(current.id))
                    }
                    Triple(records, catalog.contentChoices(), opened)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                synchronized(lock) {
                    if (!mutableState.value.loaded) mutableState.value = mutableState.value.copy(loaded = true, available = false)
                }
                return
            }
            synchronized(lock) {
                val (stored, choices, opened) = read
                records = stored
                questions.keys.retainAll(stored.mapTo(HashSet()) { it.id })
                val shownNow = mutableState.value
                render(shownNow.copy(loaded = true, available = true, choices = choices, opened = if (openId == wanted) opened else shownNow.opened))
            }
        }
    }

    /** Shows [state] with [records], what runs and what is asked now, all at once. Called under [lock]. */
    private fun render(state: RepositoriesState = mutableState.value) {
        mutableState.value = state.copy(
            repositories = records.map { record ->
                SourceRepository(
                    id = record.id,
                    address = record.address,
                    origin = fetcher.address(record.address)?.origin ?: record.address,
                    enabled = record.enabled,
                    snapshot = record.snapshot,
                    published = record.published,
                    separateListUrl = record.separateListUrl,
                    refreshedAt = record.refreshedAt,
                    packageCount = record.packageCount,
                    sourceCount = record.sourceCount,
                    failure = record.failure,
                    refreshing = record.id in running,
                    // A refresh that asks is still running for a moment, and could not be started again.
                    question = questions[record.id].takeIf { record.id !in running },
                )
            },
        )
    }

    private fun describe(failure: Exception): String = when (failure) {
        is RepositoryExistsException -> "You already added this repository."
        is LibraryStaleStateException -> "That repository changed meanwhile. Try again."
        else -> "Renkan couldn't save that change. Try again."
    }

    private companion object {
        const val MAX_RUNNING = 8
        const val MAX_REPOSITORIES = 100
    }
}
