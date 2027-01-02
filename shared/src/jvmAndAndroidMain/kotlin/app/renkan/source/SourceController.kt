package app.renkan.source

import androidx.compose.ui.graphics.ImageBitmap
import app.renkan.activation.ExtensionsState
import app.renkan.activation.PackageApproval
import app.renkan.activation.RuntimePackage
import app.renkan.activation.Standing
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.RepositoriesState
import app.renkan.discovery.SearchReply
import app.renkan.discovery.SearchState
import app.renkan.discovery.SourceSearch
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.SourceLinkOutcome
import app.renkan.library.storage.SourceLinkCounts
import app.renkan.library.storage.SourceLinkOffer
import app.renkan.library.storage.SourceLinkRefusal
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportedEditionException
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.SavedSearch
import app.renkan.library.storage.MAX_SITES
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstance
import app.renkan.library.storage.SourceInstanceExistsException
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceServer
import app.renkan.reader.PageReading
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    reading: PageReading,
    repositories: Flow<RepositoriesState>,
    extensions: Flow<ExtensionsState>,
    private val scope: CoroutineScope,
    /** Accepts plain HTTP to this device, only for builds that replay fixtures. */
    private val allowLoopbackHttp: Boolean = false,
    private val siteSignIn: SiteSignIn = SiteSignIn { _, _ -> null },
) : Sources {
    /** What is known of the active versions, which the library does not say. */
    @Volatile
    private var known = KnownVersions()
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

    /**
     * Waits for the end of the latest opening of a title or action on it, which a later one replaces without waiting
     * for it. Waiting cannot cancel the work.
     */
    internal val currentOpeningEnd: (suspend () -> Unit)?
        get() {
            val job = synchronized(lock) { opening } ?: return null
            return suspend { job.join() }
        }
    private var failedBackupCheck: TitleListing? = null

    private sealed interface TitleAction {
        class Read(val chapter: String) : TitleAction
        class Add(val allowSameTitle: Boolean) : TitleAction
    }

    /** The last action requested for this title while the person decides or the link is being written. */
    private var requested: TitleAction? = null

    /** The source the pending link browses, as it was when the person found the title. */
    private var linkVisit: Visit? = null

    /** Whether the link being set up was chosen from a match, so the title it was chosen on owns it. */
    private var linkFromMatch = false

    /** The link on its way to being written, kept until its outcome arrives so leaving can end it. */
    private var writingLink: PendingSourceLink? = null

    /**
     * How the source of a link visit answered when the visit began, so any change of it ends the visit:
     * another connection, another standing, or another set of allowed sites. [account] is the one the source was
     * browsed as, once that was known, which a link is confirmed only as.
     */
    private data class Visit(
        val source: SourceInstanceId,
        val connection: Long,
        val standing: SourceStanding,
        val sites: Set<SiteOrigin>,
        val account: AccountStamp?,
    )

    /**
     * One visit of [source] over [connection], numbered [id] as [Browsing.visit] shows it. What it lists, opens and shows
     * covers of was found as [account], once that is known, and nothing of it is shown once the source asks as another.
     * Another visit takes its place then, and nothing changes this one but learning its account.
     */
    private data class BrowseVisit(val id: Long, val source: SourceInstanceId, val connection: Long, val website: Boolean, val account: AccountStamp?)

    /** The visit [SourcesState.browsing] shows, guarded by [lock] like [visits], which counts them. */
    private var visit: BrowseVisit? = null
    private var visits = 0L

    /** The account each source of the search was asked as, once its first page was. Guarded by [lock]. */
    private val searchedAs = HashMap<SourceInstanceId, AccountStamp>()

    /** The sources whose ended sign-ins [text] names, as the notice said it last. Guarded by [lock]. */
    private class EndedSignIns(val sources: List<SourceInstanceId>, val text: String)
    private var endedSignIns: EndedSignIns? = null
    private val refreshing = HashSet<EditionId>()
    private var describing: Job? = null

    /** Whether the search of all sources is what the person sees, or goes back to. */
    private var searching = false
    private val covers = SourceCovers(reading)

    /** What asks for the covers of the source browsed. */
    private var covering = SupervisorJob(work)

    /** The sources whose key is being changed, once for each change. What is asked for them meanwhile waits. */
    private val changingKeys = MutableStateFlow(emptyList<SourceInstanceId>())

    /** The sources whose page to sign in on was asked for, once for each time. Guarded by [lock]. */
    private val signingIn = mutableListOf<SourceInstanceId>()

    /** Asks one source at a time, since only one can run. */
    private val search = SourceSearch(CoroutineScope(scope.coroutineContext + work), ListedTitle::key, concurrency = 1, fetch = ::searched)
    override val found: StateFlow<SearchState<SearchedSource, ListedTitle>> = search.state

    init {
        // Read before anything is launched, the first publish included, so a check that ends meanwhile is still seen.
        val checksBefore = gateway.keyStoreChecked.value.checks
        scope.launch(work) {
            combine(repositories, extensions) { known, installed ->
                known.repositories.map { Triple(it.id, it.enabled, it.snapshot) } to
                    KnownVersions(installed.loaded, installed.available, installed.extensions.map { KnownVersion(it.active, it.standing, it.activeUsesRuntime) })
            }.distinctUntilChanged().collect { (_, versions) ->
                known = versions
                settle()
            }
        }
        for (changes in listOf(gateway.refusals, gateway.endedSignIns)) scope.launch(work) { changes.drop(1).collect { publish() } }
        val lost = gateway.lostSignIns.value
        scope.launch(work) {
            var seen = lost
            gateway.lostSignIns.collect { now ->
                val ended = now.filter { (source, count) -> count > (seen[source] ?: 0) }.keys
                seen = now
                // At once, since what the site shows a person signed out may be all the key store waits for.
                revalidate()
                sayEnded(ended)
            }
        }
        // Another account is not the one that found the title, so the visit that was under way ends.
        scope.launch(work) {
            gateway.accountsChanged.drop(1).collect {
                revalidate()
                endVisit()
            }
        }
        scope.launch(work) { gateway.keyStoreChecking.collect { checking -> synchronized(lock) { mutableState.update { it.copy(checkingKeyStore = checking) } } } }
        scope.launch(work) {
            var seen = checksBefore
            gateway.keyStoreChecked.collect { checked ->
                if (checked.checks == seen) return@collect
                // One passed over may have ended the wait.
                val skipped = checked.checks > seen + 1
                seen = checked.checks
                when (val answer = checked.answer) {
                    is KeyStoreCheck.Waiting -> if (skipped) publish() else showKeyStoreWaiting(answer.problem)
                    KeyStoreCheck.Ready, KeyStoreCheck.NoKey -> publish()
                    null -> if (skipped) publish()
                }
            }
        }
    }

    override fun checkKeyStore() {
        scope.launch(work) { gateway.checkKeyStore() }
    }

    override fun setUp(offer: SourceOffer, address: String, key: String) {
        val server = SourceServer.parse(address.trim()) ?: return say("Enter the server's address, such as https://komga.example.")
        if (!server.mayBeContacted()) return say("Renkan only connects to servers over https://.")
        val secret = usableKey(key) ?: return
        change {
            val checked = activeVersion(offer)
            refusalToSetUp(offer, checked)?.let { return@change it }
            val id = try {
                database().write {
                    it.requireActive(checked)
                    it.remote.addSource(SourceConfiguration(offer.packageName, offer.sourceId, server), offer.origin, SourceLabels(offer.name.ifBlank { null }, offer.language))
                }
            } catch (_: SourceInstanceExistsException) {
                return@change "${offer.name} is already set up for this server. Choose another of the extension's sources for another account."
            }
            // Without it the source asks for its key, also after ending right here.
            try {
                gateway.changeSecret(id, secret)
            } catch (failure: IOException) {
                failure.keyStoreProblem()?.let { return@change "${offer.name} was added, but its key couldn't be saved because ${it.refusal("choose Change key")}" }
                return@change "${offer.name} was added, but its key couldn't be saved. Choose Change key to enter it again."
            }
            publish()
            // Whatever the person opened while this was stored stays.
            synchronized(lock) { if (mutableState.value.browsing == null && !searching) browse(id) }
            null
        }
    }

    override fun setUpWebsite(offer: SourceOffer, sites: Set<SiteOrigin>) {
        if (offer.sites == null) return
        change {
            val checked = activeVersion(offer)
            refusalToSetUp(offer, checked)?.let { return@change it }
            val id = try {
                database().write {
                    it.requireActive(checked)
                    it.remote.addSource(SourceConfiguration(offer.packageName, offer.sourceId), offer.origin, SourceLabels(offer.name.ifBlank { null }, offer.language), sites)
                }
            } catch (_: SourceInstanceExistsException) {
                return@change "${offer.name} is already set up."
            }
            publish()
            // Whatever the person opened while this was stored stays.
            synchronized(lock) { if (mutableState.value.browsing == null && !searching) browse(id) }
            null
        }
    }

    private suspend fun activeVersion(offer: SourceOffer): PackageApproval =
        database().read { it.installed()[offer.packageName]?.first }?.takeIf { SourceOrigin(it.repositoryId!!, it.signer) == offer.origin }
            ?: throw LibraryStaleStateException("The extension changed meanwhile.")

    /** Another version, or another file of the same one, may not start, and nobody checked it. */
    private fun LibraryReader.requireActive(checked: PackageApproval) {
        if (installed()[checked.packageName]?.first != checked) throw LibraryStaleStateException("The extension changed meanwhile.")
    }

    /** Why a source of [offer] could not start with its [active] version, so that none is stored, or null when nothing speaks against it. */
    private suspend fun refusalToSetUp(offer: SourceOffer, active: PackageApproval): String? {
        // From before the file is asked for, since what is known may catch up meanwhile.
        val known = known
        val refusal = try {
            when (gateway.needsRuntime(offer.packageName, active.digest)) {
                false -> return null
                true -> "${offer.name} uses the Keiyoushi Runtime, which Renkan can't run for reading yet."
                null -> when {
                    !known.available -> "Renkan couldn't check its extensions when it started, so no source can be set up. Restart Renkan."
                    known.of(active)?.standing == Standing.Unreadable ->
                        "Renkan couldn't read the extension for ${offer.name} when it started. Restart Renkan, or install the extension again under Extension repositories."
                    // The library has its repository on, which what checks the files learns a moment later.
                    known.of(active)?.standing == Standing.TurnedOff -> "The extension for ${offer.name} is still being turned on. Try again."
                    else -> "Renkan can't use the extension for ${offer.name} now. Its file may be damaged or missing. Look for it under Extension repositories."
                }
            }
        } catch (_: IOException) {
            "Renkan couldn't read the extension for ${offer.name} just now. Try again."
        }
        // What was turned off, removed or updated meanwhile has no file to speak of.
        database().read { it.requireActive(active) }
        return refusal
    }

    override fun approveSite(source: SourceInstanceId, site: SiteOrigin) = change {
        if (database().read { it.remote.siteOrigins(source) }.size >= MAX_SITES) return@change "A source can use $MAX_SITES sites. Remove one first."
        gateway.approveSite(source, site)
        null
    }

    override fun removeSite(source: SourceInstanceId, site: SiteOrigin) = change {
        gateway.removeSite(source, site)
        null
    }

    override fun signIn(source: SourceInstanceId) {
        val shown = mutableState.value.sources.firstOrNull { it.id == source && it.standing == SourceStanding.Ready } ?: return
        val sites = shown.website?.sites.orEmpty().ifEmpty { return say("Allow one of its sites first.") }
        synchronized(lock) {
            if (signingIn.any { it != source }) return say("Another sign-in is open. Finish or cancel it first.")
            signingIn += source
        }
        scope.launch(work) {
            val cookies = try {
                siteSignIn.ask(source, sites)
            } finally {
                synchronized(lock) { signingIn -= source }
            } ?: return@launch
            if (cookies.isEmpty) return@launch say("The site kept nothing that signs you in. Try again, and choose Done once you are signed in.")
            replaceSignIn(source) { gateway.signIn(source, shown.connection, cookies) }
        }
    }

    override fun signOut(source: SourceInstanceId) = replaceSignIn(source) { gateway.signOut(source) }

    override fun changeKey(source: SourceInstanceId, key: String) {
        val secret = usableKey(key) ?: return
        replaceSignIn(source) { gateway.changeSecret(source, secret) }
    }

    private fun replaceSignIn(source: SourceInstanceId, replace: suspend () -> Unit) {
        // It may be another account's, which need not have what the one before found. Everything
        // asked for that ends before the new one is stored, so none of it is asked with that one.
        synchronized(lock) {
            changingKeys.update { it + source }
            search.search("", emptyList())
            searchedAs.clear()
            if (mutableState.value.browsing?.source == source) browse(null)
        }
        change {
            try {
                replace()
            } finally {
                changingKeys.update { it - source }
            }
            // An answer of the sign-in before may have ended it while this one was stored.
            synchronized(lock) { publishWithEnded() }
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
                gateway.reconnect(source.id, source.connection, other.origin)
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
            val known = mutableState.value.sources.firstOrNull { it.id == source }
            if (source != null && known == null) return enterLinkSource(source)
            if (known == null) {
                enterLinkSource(null)
                return endBrowsing()
            }
            search.stop()
            prepareVisit(known.id, known.connection, known.website != null).also { enterLinkSource(known.id) }
        }.forEach { it.start() }
    }

    /**
     * Begins another visit of [source] over [connection], which lists what is popular and asks what the source offers,
     * with the jobs it returns. Called under [lock]. Start them once it is released.
     */
    private fun prepareVisit(source: SourceInstanceId, connection: Long, website: Boolean): List<Job> {
        forget()
        describing?.cancel()
        forgetCovers()
        listed = 0
        // While its key is being changed, the visit is browsed as the account that comes of it.
        val account = if (source in changingKeys.value) null else gateway.knownAccount(source, website)
        val next = BrowseVisit(++visits, source, connection, website, account)
        visit = next
        // With the choice of a link's source, which browsing a source ends, so the two are shown together.
        mutableState.update { it.copy(linkSourceSelection = null, browsing = Browsing(source, connection = connection, visit = next.id)) }
        return listOfNotNull(prepareNext(), prepareFilters(), scope.launch(work, start = CoroutineStart.LAZY) { answerOf { showSaved(source) } })
    }

    /** Ends the visit, and with it browsing. Called under [lock]. */
    private fun endBrowsing() {
        forget()
        describing?.cancel()
        forgetCovers()
        visit = null
        mutableState.update { it.copy(browsing = null) }
    }

    /**
     * The visit [id] once the account it is browsed as is known, which waits while another one begins for its source, or
     * null once another visit took its place or the source asks as another account than it.
     */
    private suspend fun bound(id: Long): BrowseVisit? {
        while (true) {
            val source = synchronized(lock) { visit?.takeIf { it.id == id } }?.source ?: return null
            changingKeys.first { source !in it }
            val asked = synchronized(lock) { visit?.takeIf { it.id == id } } ?: return null
            asked.account?.let { account -> return asked.takeIf { gateway.isCurrent(account) } }
            val account = gateway.settledAccount(asked.source, asked.website)
            synchronized(lock) {
                val now = visit?.takeIf { it.id == id } ?: return null
                if (now.account == null && gateway.isCurrent(account)) {
                    visit = now.copy(account = account)
                    linkVisit?.takeIf { it.source == now.source && it.account == null }?.let { linkVisit = it.copy(account = account) }
                }
            }
        }
    }

    /** Whether this is still the visit browsed, as the account its source asks as now. Called under [lock]. */
    private fun BrowseVisit.isLive(): Boolean = visit == this && account != null && gateway.isCurrent(account)

    /**
     * Ends what was found as an account its source no longer asks as: the visit browsed, which another one replaces or
     * which closes when it showed only a found title, what the search found there, and the link that visit was for.
     */
    private fun revalidate() = synchronized(lock) {
        // Read before the visit is checked, so a sign-in shown as ended has ended what was found as it.
        val now = mutableState.value.sources.signedInNow()
        // With the notice of ended sign-ins, so none is shown beside a source that is signed in again.
        endStale().also { publishWithEnded { it.copy(sources = now) } }
    }.forEach { it() }

    /** These, each website signed in as its open session is now, which a later answer of the key store cannot undo. */
    private fun List<ConfiguredSource>.signedInNow(): List<ConfiguredSource> = map { source ->
        val website = source.website ?: return@map source
        val now = gateway.knownSignedIn(source.id) ?: return@map source
        if (now == website.signedIn) source else source.copy(website = website.copy(signedIn = now))
    }

    /** Says once that the sign-ins of [ended] ended, with those the notice shown named, but not of one signed in again since. */
    private fun sayEnded(ended: Set<SourceInstanceId>) = synchronized(lock) { publishWithEnded(ended) }

    /**
     * Publishes [change] with a notice of ended sign-ins that names [ended] and those it named as shown, but only the
     * sources whose open session is still signed out, and with none once no source is left. Whether the notice still
     * shows what it last said is seen in the same change, so a notice dismissed or said since stays as it is. Called
     * under [lock].
     */
    private fun publishWithEnded(ended: Collection<SourceInstanceId> = emptyList(), change: (SourcesState) -> SourcesState = { it }) {
        val before = endedSignIns
        var after = before
        mutableState.update { state ->
            val changed = change(state)
            val showing = before?.takeIf { state.notice == it.text }
            if (showing == null && ended.isEmpty()) {
                after = before
                return@update changed
            }
            val now = endedSignIns((showing?.sources.orEmpty() + ended).distinct(), changed)
            after = now
            if (showing == null && now == null) changed else changed.copy(notice = now?.text)
        }
        endedSignIns = after
    }

    /** Which of [sources] [state] shows while their open session has no sign-in, and the notice that names them, or null for none. */
    private fun endedSignIns(sources: List<SourceInstanceId>, state: SourcesState): EndedSignIns? {
        val still = sources.filter { source -> gateway.knownSignedIn(source) != true && state.sources.any { it.id == source } }
        if (still.isEmpty()) return null
        return EndedSignIns(still, signInEnded(still.mapNotNull { source -> state.sources.firstOrNull { it.id == source }?.name }))
    }

    /** Called under [lock]. Returns what to start once it is released. */
    private fun endStale(): List<() -> Unit> {
        val stale = searchedAs.filterValues { !gateway.isCurrent(it) }.keys
        if (stale.isNotEmpty()) {
            searchedAs -= stale
            search.retain { it.id !in stale }
        }
        if (linkVisit?.account?.let(gateway::isCurrent) == false) endVisit()
        val current = visit
        if (current?.account == null || gateway.isCurrent(current.account)) return emptyList()
        if (mutableState.value.browsing?.titleOnly == true) {
            endBrowsing()
            search.resume()
            return emptyList()
        }
        return prepareVisit(current.source, current.connection, current.website).map { job -> { job.start() } }
    }

    override fun loadFilters() {
        synchronized(lock) { prepareFilters() }?.start()
    }

    /** Called under [lock]. Start the job once it is released. */
    private fun prepareFilters(): Job? {
        val browsing = mutableState.value.browsing ?: return null
        val source = browsing.source
        describing?.cancel()
        show { it.copy(offersProblem = null) }
        return scope.launch(work, start = CoroutineStart.LAZY) {
            val job = coroutineContext[Job]
            val answer = browseAnswer { bound(browsing.visit)?.let { asked -> asked to gateway.abilities(source, browsing.connection) } }
            synchronized(lock) {
                if (describing !== job) return@synchronized
                // What the visit's account offers is not shown once the source asks as another.
                if (answer.isSuccess && answer.getOrNull()?.first?.isLive() != true) return@synchronized
                show { if (it.source == source) it.copy(offers = answer.getOrNull()?.second ?: it.offers, offersProblem = answer.exceptionOrNull()?.sourceProblem()) else it }
            }
        }.also { describing = it }
    }

    override fun choose(filters: List<FilterChoice>) = synchronized(lock) { show { it.copy(filters = filters) } }

    override fun saveSearch(name: String) {
        val browsing = mutableState.value.browsing ?: return
        val query = browsing.query as? SourceQuery.Search ?: return
        if (name.isBlank()) return say("Enter a name for the search.")
        change {
            database().write { it.remote.saveSearch(browsing.source, name.trim(), query) }
            showSaved(browsing.source)
            null
        }
    }

    override fun deleteSearch(search: SavedSearch) {
        val source = mutableState.value.browsing?.source ?: return
        change {
            database().write { it.remote.deleteSavedSearch(search.id) }
            showSaved(source)
            null
        }
    }

    private suspend fun showSaved(source: SourceInstanceId) = publishing.withLock {
        val saved = database().read { it.remote.savedSearches(source) }
        synchronized(lock) { show { if (it.source == source) it.copy(saved = saved) else it } }
    }

    override suspend fun cover(source: SourceInstanceId, address: String, from: Long?, visit: Long): ImageBitmap? {
        val asking = synchronized(lock) {
            val current = this.visit?.takeIf { it.id == visit && it.source == source } ?: return null
            if (current.account?.let(gateway::isCurrent) == false) return null
            val connection = mutableState.value.sources.firstOrNull { it.id == source && it.standing.mayGoOn }?.connection ?: return null
            // What one connection listed is not asked for over another.
            if (connection != current.connection || (from != null && from != connection)) return null
            scope.async(covering) {
                val asked = bound(visit) ?: return@async null
                var answer = askForCover(asked, address)
                // Each site is worth one more request, so this ends.
                val allowed = HashSet<SiteOrigin>()
                while (true) {
                    // What Renkan refused, since the extension may name another site or none.
                    val refused = (answer.exceptionOrNull() as? SourceFailure)?.refused.orEmpty() - allowed
                    if (refused.isEmpty()) break
                    allowed += allowedOf(refused, source, connection) ?: break
                    answer = askForCover(asked, address)
                }
                answer.getOrNull()?.let { asked to it }
            }
        }
        return try {
            val (asked, cover) = asking.await() ?: return null
            // The visit may have ended on its way here, or its source may ask as another account or over another connection.
            cover.takeIf { synchronized(lock) { asked.isLive() && mutableState.value.sources.any { it.id == source && it.connection == asked.connection && it.standing.mayGoOn } } }
        } catch (_: CancellationException) {
            // The person left the list, or whoever asked is gone.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            asking.cancel()
        }
    }

    /** Those of [sites] that the person lets [source] use, once there are any, or null when it cannot be asked over [connection] any more. */
    private suspend fun allowedOf(sites: Set<SiteOrigin>, source: SourceInstanceId, connection: Long): Set<SiteOrigin>? = state.map { shown ->
        shown.sources.firstOrNull { it.id == source && it.connection == connection && it.standing.mayGoOn }?.let { sites.intersect(it.website?.sites.orEmpty().toSet()) }
    }.first { it == null || it.isNotEmpty() }

    /** The cover at [address] in [asked], which is asked for only while that visit is live. */
    private suspend fun askForCover(asked: BrowseVisit, address: String): Result<ImageBitmap> = answerOf {
        covers.cover(CoverKey(asked.id, address)) {
            gateway.cover(asked.source, address, asked.connection) { if (!synchronized(lock) { asked.isLive() }) throw SourceFailure(SourceProblem.Unavailable) }
        }
    }

    /** What a cover is kept by: the visit that listed it, which has one connection and one account, and where it is. */
    private data class CoverKey(val visit: Long, val address: String)

    override fun list(query: SourceQuery) {
        synchronized(lock) {
            if (mutableState.value.browsing == null) return
            forget()
            listed = 0
            show {
                it.copy(
                    query = query, titles = emptyList(), hasMore = false, loading = false, problem = null, opened = null,
                    filters = (query as? SourceQuery.Search)?.filters ?: it.filters,
                )
            }
        }
        next()
    }

    override fun more() {
        if (mutableState.value.browsing?.hasMore == true) next()
    }

    /** Lists the part after the last one that was, unless one is on its way. */
    private fun next() {
        synchronized(lock) { prepareNext() }?.start()
    }

    /** Called under [lock]. Start the job once it is released. */
    private fun prepareNext(): Job? {
        val browsing = mutableState.value.browsing ?: return null
        if (browsing.loading) return null
        show { it.copy(loading = true, problem = null) }
        val page = listed + 1
        return scope.launch(work, start = CoroutineStart.LAZY) {
            val job = coroutineContext[Job]
            val asking = browseAnswer { bound(browsing.visit)?.let { asked -> asked to gateway.titles(browsing.source, browsing.query, page, browsing.connection) } }
            synchronized(lock) {
                if (listing !== job) return@synchronized
                // What the visit's account listed is not shown once the source asks as another, and another visit lists in its place.
                if (asking.isSuccess && asking.getOrNull()?.first?.isLive() != true) return@synchronized
                val answer = asking.map { checkNotNull(it).second }
                answer.onSuccess { listed = page }
                show { shown ->
                    answer.fold(
                        { part ->
                            val known = shown.titles.mapTo(HashSet()) { it.key }
                            val new = part.titles.filter { known.add(it.key) }
                            // A source that ignores the page number repeats itself and would never end.
                            shown.copy(titles = shown.titles + new, hasMore = part.hasMore && new.isNotEmpty(), loading = false)
                        },
                        { shown.copy(loading = false, problem = it.sourceProblem()) },
                    )
                }
            }
        }.also { listing = it }
    }

    override fun open(title: ListedTitle?, visit: Long) {
        synchronized(lock) {
            val browsing = mutableState.value.browsing ?: return
            // A title listed in a visit that is over, or as an account the source no longer asks as, is not opened.
            val current = this.visit?.takeIf { it.id == visit && browsing.visit == visit } ?: return
            if (title != null && current.account?.let(gateway::isCurrent) == false) return
            // A link chosen from a match belongs to the title it was chosen on, so leaving it ends it.
            if (linkFromMatch) endVisit()
            // Another title, or none, leaves the window the link was confirmed in, so a write that has
            // not checked its agreement yet refuses it.
            writingLink?.agreement?.end()
            writingLink = null
            if (mutableState.value.link == null) linkVisit = null
            if (title == null && browsing.titleOnly) {
                endBrowsing()
                return search.resume()
            }
            opening?.cancel()
            opened = null
            failedBackupCheck = null
            requested = null
            show { it.copy(opened = title?.let { title -> OpenedTitle(title, loading = true, matchLookup = MatchLookup.Checking) }) }
            if (title == null) return
            val pending = mutableState.value.link
            scope.launch(work, start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]
                val asking = browseAnswer {
                    bound(visit)?.let { asked ->
                        // Checked again once the source is held, since its site may have ended the sign-in meanwhile.
                        asked to gateway.chapters(browsing.source, title, browsing.connection) { if (!synchronized(lock) { asked.isLive() }) throw SourceFailure(SourceProblem.Unavailable) }
                    }
                }
                val asked = asking.getOrNull()?.first
                if (asking.isSuccess && asked == null) return@launch
                val answer = asking.map { checkNotNull(it).second }
                val found = answer.getOrNull()
                val offer = if (found != null && pending != null) offerFor(pending, browsing.source, found) else null
                // A change to Ready and the first matches for a title must not pass each other.
                publishing.withLock {
                    val lookup = if (found != null && pending == null) {
                        matchesFor(found, mutableState.value.sources, allowPartial = true)
                    } else null
                    synchronized(lock) {
                        if (opening !== job) return@launch
                        // Nothing found as an account the source no longer asks as is shown, and another visit begins in its place.
                        if (asked != null && !asked.isLive()) return@launch
                        opened = found
                        val state = mutableState.value
                        val source = state.sources.firstOrNull { it.id == browsing.source }
                        val link = offer.takeIf { state.link === pending }
                        val result = lookup.takeIf { state.link == null }
                        showTitle {
                            it.copy(
                                chapters = found?.listing?.chapters,
                                details = found?.details?.on(source) ?: it.details,
                                added = found?.inLibrary == true,
                                loading = false,
                                problem = answer.exceptionOrNull()?.sourceProblem(),
                                link = link?.first,
                                linkRefusal = link?.second,
                                matchLookup = result ?: MatchLookup.Failed(),
                            )
                        }
                        found?.let { afterLookup(it, skipped = result == null) }
                    }
                }?.start()
            }.also { opening = it }
        }.start()
    }

    override fun retry(visit: Long) {
        synchronized(lock) {
            val browsing = mutableState.value.browsing?.takeIf { it.visit == visit } ?: return
            val title = browsing.opened
            when {
                title != null -> null.also { if (title.problem != null) open(title.title, visit) }
                browsing.problem != null -> prepareNext()
                else -> null
            }
        }?.start()
    }

    override fun add(allowSameTitle: Boolean) = request(TitleAction.Add(allowSameTitle))

    /** Adds [listing], which asked about no match, saying what the library made of it. */
    private suspend fun addNow(listing: TitleListing, allowSameTitle: Boolean) {
        val title = listing.listing.seriesTitle
        try {
            // Leaving the title meanwhile must not keep what was stored from the library shown.
            withContext(NonCancellable) {
                val added = gateway.add(listing, allowSameTitle)
                showIfStillOpened(listing) { it.copy(added = true, asksSameTitle = false, matchLookup = MatchLookup.Known()) }
                library.showStored(
                    when (added.outcome) {
                        RemoteAddOutcome.Added -> "Added “$title” to your library."
                        RemoteAddOutcome.Restored -> "Restored “$title” to your library."
                        RemoteAddOutcome.AlreadyInLibrary -> "“$title” is already in your library."
                    },
                )
            }
        } catch (_: SameTitleException) {
            // A source that stopped being ready meanwhile withdrew the question with its matches.
            synchronized(lock) {
                if (opened === listing && listing.canMatch(mutableState.value.sources)) showTitle { it.copy(asksSameTitle = true) }
            }
        } catch (_: ImportedEditionException) {
            say(KEPT_SEPARATELY)
        }
    }

    override fun declineSameTitle() {
        synchronized(lock) {
            val shown = mutableState.value.browsing?.opened ?: return
            if (!shown.asksSameTitle) return
            if (!shown.keepsApart) return showTitle { it.copy(asksSameTitle = false) }
            prepareOpening { restoreChoice() }
        }.start()
    }

    /** Read may have stored the separate edition before it failed to open the chapter. Check again. */
    private suspend fun restoreChoice() {
        val job = currentCoroutineContext()[Job]
        val listing = synchronized(lock) {
            val shown = mutableState.value.browsing?.opened ?: return
            if (opening !== job || !shown.keepsApart || shown.added) return
            val current = opened ?: return
            showTitle { it.copy(matchLookup = MatchLookup.Checking) }
            current
        }
        checkMatches(listing)
    }

    private suspend fun checkMatches(listing: TitleListing) {
        val job = currentCoroutineContext()[Job]
        publishing.withLock {
            val lookup = matchesFor(listing, mutableState.value.sources)
            synchronized(lock) {
                val state = mutableState.value
                val shown = state.browsing?.opened ?: return
                if (opening !== job || opened !== listing || shown.matchLookup != MatchLookup.Checking) return
                val result = lookup.takeIf { state.link == null }
                showTitle { it.copy(asksSameTitle = false, keepsApart = false, matchLookup = result ?: MatchLookup.Failed()) }
                afterLookup(listing, skipped = result == null, reportFailure = !shown.keepsApart)
            }
        }?.start()
    }

    override fun read(chapterKey: String) = request(TitleAction.Read(chapterKey))

    override fun linkToSource(request: PendingSourceLink) {
        synchronized(lock) {
            if (writingLink != null || mutableState.value.link != null) endVisit()
            requested = null
            // A link the library starts outlives the title it was started from, until it is written or cancelled.
            linkFromMatch = false
            mutableState.update { it.copy(link = request, linkSourceSelection = LinkSourceSelection.Checking) }
        }
        scope.launch(work) {
            val collection = answerOf { library.importedCollectionOf(request.editionId) }.getOrNull()
            synchronized(lock) {
                val current = mutableState.value
                if (current.link !== request || current.linkSourceSelection != LinkSourceSelection.Checking) return@launch
                if (collection == null) {
                    endVisit()
                    say(SourceLinkRefusal.NotEligible.words)
                    return@launch
                }
                browse(collection.follows)
                if (collection.follows == null) {
                    mutableState.update { if (it.link === request) it.copy(linkSourceSelection = LinkSourceSelection.Choosing) else it }
                }
            }
        }
    }

    override fun chooseLinkSource(source: SourceInstanceId): Unit = synchronized(lock) {
        if (mutableState.value.linkSourceSelection == LinkSourceSelection.Choosing) browse(source)
    }

    override fun confirmLink() {
        // The link, the listing and the numbers the person was shown are read together, so they belong to
        // one title; without numbers on screen nothing was confirmed.
        val (pending, listed, shown) = synchronized(lock) {
            val pending = mutableState.value.link ?: return
            val listed = opened ?: return
            // Only as the account the title was found as, which an answer of its site may have ended meanwhile.
            val account = visit?.account
            if (account == null || !gateway.isCurrent(account) || linkVisit?.account?.let(gateway::isCurrent) == false) return endVisit()
            if (!mutableState.value.readyToLink(listed.ticket.sourceId)) {
                endVisit()
                say(SourceLinkRefusal.NotEligible.words)
                return
            }
            val shown = mutableState.value.browsing?.opened?.link?.counts ?: return
            // The agreement stays reachable until the write answered, so leaving can still end it.
            writingLink = pending
            linkFromMatch = false
            mutableState.update { it.copy(link = null, linkSourceSelection = null) }
            Triple(pending, listed, shown)
        }
        scope.launch(work) {
            // This call's own outcome, never a notice another action or an earlier one left.
            val outcome = library.linkSource(
                requestFor(pending, listed, shown), pending.hiddenCategory, pending.listingVersion, pending.agreement,
            )
            pending.agreement.end()
            val linked = outcome is SourceLinkOutcome.Linked
            val job = coroutineContext[Job]
            val asked = synchronized(lock) {
                if (writingLink !== pending) return@synchronized null
                writingLink = null
                linkVisit = null
                val action = requested
                requested = null
                // Only the chapter lookup belongs to the title. The link and its read-back have finished.
                if (linked && action is TitleAction.Read) opening = job
                action
            }
            if (linked && asked is TitleAction.Read) {
                var failed = false
                try {
                    failed = !library.openImportedChapter(outcome.editionId, asked.chapter)
                } finally {
                    synchronized(lock) {
                        val retry = failed && opening === job && opened === listed
                        say(if (retry) "${outcome.words} The chapter couldn't open. Open it again." else outcome.words)
                    }
                }
                return@launch
            }
            val rows = library.state.value
            val suggestAdding = linked && asked is TitleAction.Add && rows.categoriesCurrent &&
                rows.editions.none { it.id == outcome.editionId } && rows.removed.none { it.id == outcome.editionId }
            say(if (suggestAdding) "${outcome.words} Add it to your library with Add to library." else outcome.words)
        }
    }

    override fun cancelLink() {
        val pending = synchronized(lock) {
            val current = mutableState.value.link
            linkVisit = null
            linkFromMatch = false
            // Nothing the person asked for before cancelling is honoured afterwards.
            requested = null
            mutableState.update { it.copy(link = null, linkSourceSelection = null) }
            showTitle { it.copy(link = null, linkRefusal = null) }
            current
        }
        pending?.agreement?.end()
        browse(null)
    }

    override fun linkMatch(editionId: EditionId) {
        synchronized(lock) {
            val state = mutableState.value
            val browsing = state.browsing ?: return
            val shown = browsing.opened ?: return
            val listed = opened ?: return
            val source = browsing.source
            if (state.link != null || !state.readyToLink(source)) return
            if (shown.matches.none { it.editionId == editionId }) return

            val pending = PendingSourceLink(editionId, null, library.state.value.listingVersion, Agreement())
            linkFromMatch = true
            noteVisit(source)
            val counting = shown.copy(matchLookup = MatchLookup.Failed(), link = null, linkRefusal = null)
            mutableState.update { it.copy(link = pending, browsing = browsing.copy(opened = counting)) }
            prepareOpening {
                val offer = offerFor(pending, source, listed)
                synchronized(lock) {
                    if (mutableState.value.link === pending) {
                        showTitle { it.copy(link = offer.first, linkRefusal = offer.second) }
                    }
                }
            }
        }.start()
    }

    /** A library link survives the return to the sources list, where no source is being visited. Called under [lock]. */
    private fun enterLinkSource(source: SourceInstanceId?) {
        val state = mutableState.value
        if (state.link == null) return
        when {
            source == null -> linkVisit = null
            state.readyToLink(source) -> noteVisit(source)
            else -> {
                endVisit()
                say(SourceLinkRefusal.NotEligible.words)
            }
        }
    }

    /** Records how [source] answers now, so a change of it ends the link being set up with it. Called under [lock]. */
    private fun noteVisit(source: SourceInstanceId) {
        val known = mutableState.value.sources.firstOrNull { it.id == source }
        val account = visit?.takeIf { it.source == source }?.account
        linkVisit = known?.let { Visit(it.id, it.connection, it.standing, it.website?.sites.orEmpty().toSet(), account) }
    }

    override fun keepApart() {
        synchronized(lock) {
            val listing = opened ?: return
            val state = mutableState.value
            val shown = state.browsing?.opened ?: return
            if (state.link != null || writingLink != null || shown.added || shown.keepsApart || shown.matches.isEmpty()) return
            if (shown.matchLookup !is MatchLookup.Known) return@synchronized retryMatches(listing)
            val action = requested
            requested = null
            val job = action?.let { prepareAction(listing, it) }
            showTitle { it.copy(matchLookup = MatchLookup.Known(), keepsApart = true) }
            job
        }?.start()
    }

    /**
     * The numbers a link of [pending]'s title would make, or why it can't be written. A read that fails
     * says the title can't be linked, in words that name nothing, rather than escaping.
     */
    private suspend fun offerFor(
        pending: PendingSourceLink,
        source: SourceInstanceId,
        listed: TitleListing,
    ): Pair<SourceLinkChoice?, SourceLinkRefusal?> = try {
        val facts = if (mutableState.value.readyToLink(source)) library.importedCollectionOf(pending.editionId) else null
        if (facts == null) {
            null to SourceLinkRefusal.NotEligible
        } else {
            when (val offer = library.sourceLinkOffer(pending.editionId, source, listed.listing, pending.hiddenCategory)) {
                is SourceLinkOffer.Offer -> SourceLinkChoice(facts.editionId, facts.title, facts.collectionNumber, facts.firstImported, offer.counts) to null
                is SourceLinkOffer.Refused -> null to offer.reason
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null to SourceLinkRefusal.NotEligible
    }

    private fun TitleListing.canMatch(sources: List<ConfiguredSource>): Boolean =
        sources.any { it.id == ticket.sourceId && it.connection == ticket.connection && it.standing == SourceStanding.Ready }

    /** Null means a link took over before the lookup. A first opening can show the readable choices. */
    private suspend fun matchesFor(
        listed: TitleListing,
        sources: List<ConfiguredSource>,
        allowPartial: Boolean = false,
    ): MatchLookup? {
        val source = listed.ticket.sourceId
        if (listed.inLibrary) return MatchLookup.Known()
        if (mutableState.value.link != null) return null
        if (!listed.canMatch(sources)) return MatchLookup.Known()
        val found = answerOf { library.importedTitlesFor(source, listed.listing.seriesKey) }.getOrNull() ?: return MatchLookup.Failed()
        var incomplete = false
        val choices = found.mapNotNull { match ->
            val facts = answerOf {
                if (library.sourceLinkOffer(match.editionId, source, listed.listing) is SourceLinkOffer.Offer) {
                    library.importedCollectionOf(match.editionId)
                } else null
            }.getOrElse {
                if (!allowPartial) return MatchLookup.Failed()
                incomplete = true
                null
            } ?: return@mapNotNull null
            SourceLinkMatch(match.editionId, facts.title, match.collectionNumber, match.firstImported)
        }
        return if (incomplete) MatchLookup.Failed(choices) else MatchLookup.Known(choices)
    }

    private fun requestFor(pending: PendingSourceLink, listed: TitleListing, shown: SourceLinkCounts) =
        SourceLinkRequest(pending.editionId, listed.ticket.sourceId, listed.account, listed.sites, listed.ticket, listed.listing, shown, listed.websiteAccount)

    private fun SourcesState.readyToLink(source: SourceInstanceId): Boolean =
        sources.any { it.id == source && it.standing == SourceStanding.Ready }

    /** Decide and register the action under the same lock, so it belongs to the listing on screen. */
    private fun request(action: TitleAction) {
        synchronized(lock) {
            val state = mutableState.value
            val shown = state.browsing?.opened ?: return
            requested = action
            if (writingLink != null || state.link != null) {
                shown.linkRefusal?.let { say(it.words) }
                return
            }
            val listing = opened ?: return
            if (shown.matchLookup is MatchLookup.Failed) retryMatches(listing) else afterLookup(listing)
        }?.start()
    }

    private fun retryMatches(listing: TitleListing): Job {
        val retry = prepareOpening { checkMatches(listing) }
        showTitle { it.copy(matchLookup = MatchLookup.Checking) }
        return retry
    }

    /** Under [lock], release a waiting request only for the same title and a completed, empty lookup. */
    private fun afterLookup(listing: TitleListing, skipped: Boolean = false, reportFailure: Boolean = false): Job? {
        val action = requested
        val state = mutableState.value
        val shown = state.browsing?.opened ?: return null
        if (opened !== listing || state.link != null || writingLink != null) return null
        if (shown.matchLookup is MatchLookup.Known && failedBackupCheck === listing) {
            failedBackupCheck = null
            mutableState.update { if (it.notice == BACKUP_CHECK_FAILED) it.copy(notice = null) else it }
        }
        if (action == null && !reportFailure) return null
        when (val lookup = shown.matchLookup) {
            MatchLookup.Checking -> return null
            is MatchLookup.Failed -> {
                requested = null
                if (!skipped) {
                    failedBackupCheck = listing
                    say(BACKUP_CHECK_FAILED)
                }
                return null
            }
            is MatchLookup.Known -> if (lookup.matches.isNotEmpty()) return null
        }
        requested = null
        return action?.let { prepareAction(listing, it) }
    }

    private fun prepareAction(listing: TitleListing, action: TitleAction) = prepareOpening {
        when (action) {
            is TitleAction.Read -> library.openWhileWanted(gateway.keepForReading(listing, action.chapter))
            is TitleAction.Add -> addNow(listing, action.allowSameTitle)
        }
    }

    override fun search(text: String) {
        val link = linkIn(text)
        synchronized(lock) {
            val asked = mutableState.value.sources.filter { it.standing == SourceStanding.Ready && (link == null || it.titleKey(link) != null) }
            searchedAs.clear()
            search.search(link ?: text.trim(), asked.map { SearchedSource(it.id, it.connection) })
        }
    }

    override fun searchMore(source: SearchedSource) = search.loadMore(source)

    override fun retrySearch(source: SearchedSource) = search.retry(source)

    override fun pauseSearch() = synchronized(lock) {
        searching = false
        search.stop()
    }

    override fun resumeSearch() = synchronized(lock) {
        searching = true
        search.resume()
    }

    private suspend fun searched(source: SearchedSource, text: String, page: Int): SearchReply<ListedTitle> {
        val link = linkIn(text)
        val website = mutableState.value.sources.firstOrNull { it.id == source.id }?.website != null
        val account = searchedAccount(source.id, website, currentCoroutineContext()[Job])
        val reply = try {
            if (link == null) {
                gateway.titles(source.id, SourceQuery.Search(text), page, source.connection).let { SearchReply.Page(it.titles, it.hasMore) }
            } else {
                val key = mutableState.value.sources.firstOrNull { it.id == source.id }?.titleKey(link) ?: throw SourceFailure(SourceProblem.Unavailable)
                val listing = gateway.chapters(source.id, ListedTitle(key, link), source.connection).listing
                SearchReply.Page(listOf(ListedTitle(listing.seriesKey, listing.seriesTitle)), hasMore = false)
            }
        } catch (failure: SourceFailure) {
            when (failure.sourceProblem()) {
                SourceProblem.TimedOut -> SearchReply.TimedOut
                SourceProblem.Unsupported -> SearchReply.Unsupported
                else -> throw failure
            }
        }
        // Once the source asks as another account, what it found as this one goes.
        if (!gateway.isCurrent(account)) {
            revalidate()
            throw SourceFailure(SourceProblem.Unavailable)
        }
        return reply
    }

    /**
     * The account the search asks [source] as: the one its first page was asked as, or for that page the one the source
     * asks as once its key is kept and no other account begins. Only [fetching] while it is the search's binds it.
     */
    private suspend fun searchedAccount(source: SourceInstanceId, website: Boolean, fetching: Job?): AccountStamp {
        while (true) {
            changingKeys.first { source !in it }
            val settled = gateway.settledAccount(source, website)
            synchronized(lock) {
                // A search that replaced this one ended it, and what it binds belongs to the one that replaced it.
                if (fetching?.isActive == false) throw CancellationException("The search was replaced.")
                searchedAs[source]?.let { bound -> return bound.takeIf(gateway::isCurrent) ?: throw SourceFailure(SourceProblem.Unavailable) }
                if (gateway.isCurrent(settled)) return settled.also { searchedAs[source] = it }
            }
        }
    }

    private fun ConfiguredSource.titleKey(link: String): String? = ServerSignIn.of(packageName)?.titleKey(server, link)

    override fun openFound(source: SearchedSource, title: ListedTitle) {
        synchronized(lock) {
            if (!mutableState.value.mayAsk(source)) return say(SourceProblem.Unavailable.explanation())
            // The screen can still show a search that has ended.
            if (found.value.sources.none { it.source == source && title in it.entries }) return
            // Opened as the account that found it, which the source may no longer ask as.
            val account = searchedAs[source.id]?.takeIf(gateway::isCurrent) ?: return
            // A source runs alone, so the rest of the search would hold up this title.
            search.stop()
            forget()
            describing?.cancel()
            forgetCovers()
            val next = BrowseVisit(++visits, source.id, source.connection, account.website, account)
            visit = next
            enterLinkSource(source.id)
            mutableState.update { it.copy(browsing = Browsing(source.id, titleOnly = true, connection = source.connection, visit = next.id)) }
            open(title, next.id)
        }
    }

    /** Without a web page outside the person's server or the sites they allowed, which the extension alone would have chosen. */
    private fun TitleDetails.on(source: ConfiguredSource?): TitleDetails {
        source?.website?.let { website -> return if (page?.let { SiteOrigin.of(it, allowLoopbackHttp) } in website.sites) this else copy(page = null) }
        val server = source?.server.orEmpty()
        val address = page?.takeIf { it.all { character -> character in '!'..'~' } }?.let { SourceServer.parse(it.substringBefore('#').substringBefore('?'))?.address }
        return if (server.isNotEmpty() && address != null && (address == server || address.startsWith("$server/"))) this else copy(page = null)
    }

    /** Whether [source] is still the one that was searched and may go on. */
    private fun SourcesState.mayAsk(source: SearchedSource) =
        sources.any { it.id == source.id && it.connection == source.connection && it.standing.mayGoOn }

    /** Register under [lock] so leaving can cancel the job. Start it after releasing [lock]. */
    private fun prepareOpening(action: suspend () -> Unit): Job {
        opening?.cancel()
        return scope.launch(work, start = CoroutineStart.LAZY) {
            answerOf { action() }.onFailure {
                restoreChoice()
                say(it.sourceProblem().explanation())
            }
        }.also { opening = it }
    }

    override fun refresh(editionId: EditionId) {
        val title = library.state.value.editions.firstOrNull { it.id == editionId && it.fromSource }?.seriesTitle ?: return
        synchronized(lock) { if (!refreshing.add(editionId)) return }
        scope.launch(work) {
            try {
                library.showStored("Checking “$title” for new chapters…")
                val found = browseAnswer { gateway.refresh(editionId) }
                library.showStored(
                    found.fold(
                        { count ->
                            when (count) {
                                0 -> "“$title” has no new chapters."
                                1 -> "“$title” has 1 new chapter."
                                else -> "“$title” has $count new chapters."
                            }
                        },
                        { "“$title” wasn't checked. ${it.sourceProblem().explanation()}" },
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
            } catch (failure: Exception) {
                failure.keyStoreProblem()?.let { "Nothing was changed, because ${it.refusal("try again")}" } ?: "The change couldn't be saved. Try again."
            }
            if (refusal != null) say(refusal)
            withContext(NonCancellable) { settle() }
        }
    }

    /** Ends what is asked for covers and keeps none of them, since the next visit may be another account's. Called while holding [lock]. */
    private fun forgetCovers() {
        covering.cancel()
        covering = SupervisorJob(work)
        covers.forget()
    }

    /** Stops what is asked for the source browsed before. Called under [lock]. */
    private fun forget() {
        listing?.cancel()
        opening?.cancel()
        listing = null
        opening = null
        opened = null
        failedBackupCheck = null
        // What Read or Add asked for belongs to the title that was shown, not to the next one.
        requested = null
        // A link reached by choosing a match belongs to the title it was chosen on.
        if (linkFromMatch) endVisit()
        // A link on its way to being written has nobody to end it once this flow is left.
        writingLink?.agreement?.end()
        writingLink = null
        if (mutableState.value.link == null) linkVisit = null
    }

    /** Called under [lock]. */
    private fun show(change: (Browsing) -> Browsing) = mutableState.update { it.copy(browsing = it.browsing?.let(change)) }

    /** Called under [lock]. */
    private fun showTitle(change: (OpenedTitle) -> OpenedTitle) = show { it.copy(opened = it.opened?.let(change)) }

    private fun showIfStillOpened(listing: TitleListing, change: (OpenedTitle) -> OpenedTitle) =
        synchronized(lock) { if (opened === listing) showTitle(change) }

    /**
     * Ends the pending link, its offer and the agreements behind them, since the source it was found
     * with changed or the flow is left. The person asks again from the start.
     */
    private fun endVisit() {
        val (pending, writing) = synchronized(lock) {
            val current = mutableState.value.link
            val writing = writingLink
            writingLink = null
            linkVisit = null
            linkFromMatch = false
            if (current != null || writing != null) requested = null
            mutableState.update { it.copy(link = null, linkSourceSelection = null) }
            showTitle { it.copy(link = null, linkRefusal = null) }
            current to writing
        }
        pending?.agreement?.end()
        writing?.agreement?.end()
    }

    /** Ends what is no longer permitted and shows the sources as stored. */
    private suspend fun settle() {
        answerOf { gateway.endWhatIsNotPermitted() }
        publish()
    }

    /**
     * Shows [problem] for every source the key store keeps from starting, which a check found it still has, without
     * reading each source's secret again.
     */
    private suspend fun showKeyStoreWaiting(problem: KeyStoreProblem) = publishing.withLock {
        synchronized(lock) {
            mutableState.update { state ->
                state.copy(
                    sources = state.sources.map { source ->
                        if (source.standing is SourceStanding.KeyStoreUnavailable) source.copy(standing = SourceStanding.KeyStoreUnavailable(problem)) else source
                    },
                )
            }
        }
    }

    private suspend fun publish() = publishing.withLock {
        val known = this.known
        if (!known.loaded) return@withLock
        val (stored, sites) = try {
            database().read { reader -> Stored(reader.remote.sources(), reader.installed(), reader.offers(), reader.outdated().map { it.name.ifBlank { it.packageName } }) }
                .let { stored -> stored to stored.sources.filter { it.configuration.server == null }.associate { it.id to gateway.sites(it.id).toList() } }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            synchronized(lock) {
                // What is shown stays. Before anything is, waiting longer would not help.
                mutableState.update { if (it.loaded && !it.unread) it else it.copy(loaded = true, available = known.available, unread = true) }
            }
            return@withLock
        }
        // A store that could not answer may still keep the key, so its sources are not shown without one.
        val unanswered = HashMap<SourceInstanceId, KeyStoreProblem>()
        val keys = stored.sources.filterTo(HashSet()) { source ->
            try {
                if (source.configuration.server == null) gateway.isSignedIn(source.id) else secrets.read(source.id) != null
            } catch (failure: SourceSecretsUnavailableException) {
                unanswered[source.id] = failure.problem
                gateway.awaitKeyStore()
                false
            } catch (_: IOException) {
                false
            }
        }
        val sources = stored.sources.map { source ->
            val server = source.configuration.server
            ConfiguredSource(
                source.id, source.displayName, server?.address.orEmpty(), stored.standing(source, hasKey = server == null || source in keys, keyStore = unanswered[source.id], known),
                source.connection, source.configuration.packageName,
                if (server == null) WebsiteAccess(sites.getValue(source.id), gateway.asked(source.id), signedIn = source in keys, signInUnknown = source.id in unanswered) else null,
            )
        }
        // Publish Ready together with the rebuilt choice. A title may have been opened while its
        // extension was unreadable, or its earlier matches may have been withdrawn.
        val recheck = synchronized(lock) {
            val state = mutableState.value
            val shown = state.browsing?.opened
            opened?.takeIf { listed ->
                shown != null && !shown.added && !shown.keepsApart && state.link == null && writingLink == null &&
                    !state.readyToLink(listed.ticket.sourceId) && listed.canMatch(sources)
            }?.also { showTitle { it.copy(matchLookup = MatchLookup.Checking) } }
        }
        val recovered = recheck?.let { matchesFor(it, sources) }
        val (lookup, after) = synchronized(lock) {
            // Read before the visit is checked, so a sign-in shown as ended has already ended what was found as it.
            val shown = sources.signedInNow()
            val after = endStale()
            val checking = opened?.takeIf { mutableState.value.browsing?.opened?.matchLookup == MatchLookup.Checking }
            publishWithEnded { state ->
                // At once, so no title is shown with the web page of a site that is no longer allowed.
                val browsing = state.browsing?.run {
                    val configured = sources.firstOrNull { it.id == source }
                    // The matches go, and with them what the person answered about them.
                    val withdrawn = configured?.standing != SourceStanding.Ready || configured.connection != connection
                    copy(opened = opened?.copy(
                        details = opened.details.on(configured),
                        asksSameTitle = opened.asksSameTitle && !withdrawn,
                        keepsApart = opened.keepsApart && !withdrawn,
                        matchLookup = when {
                            withdrawn -> MatchLookup.Known()
                            checking != null && checking === recheck && writingLink == null ->
                                recovered.takeIf { state.link == null } ?: MatchLookup.Failed()
                            else -> opened.matchLookup
                        },
                    ))
                }
                state.copy(loaded = true, available = known.available, unread = false, sources = shown, offers = stored.offers, needingUpdate = stored.needingUpdate, browsing = browsing)
            }
            search.retain { mutableState.value.mayAsk(it) }
            // Connected again, turned off or on, given another extension, or allowed another site: the
            // source the visit was found with is not the one that answers now.
            val visit = linkVisit
            val now = visit?.let { source -> sources.firstOrNull { it.id == source.source } }
            val changed = visit != null && (
                now == null || now.connection != visit.connection || now.standing != visit.standing ||
                    now.website?.sites.orEmpty().toSet() != visit.sites
                )
            if (changed) endVisit()
            checking?.let { afterLookup(it, skipped = it === recheck && recovered == null) } to after
        }
        lookup?.start()
        after.forEach { it() }
    }

    private data class KnownVersion(val active: PackageApproval?, val standing: Standing, val usesRuntime: Boolean)

    /** [loaded] and [available] are those of the extensions. */
    private data class KnownVersions(val loaded: Boolean = false, val available: Boolean = true, val versions: List<KnownVersion> = emptyList()) {
        fun of(active: PackageApproval): KnownVersion? = versions.firstOrNull { it.active == active }
    }

    /** The active versions that may be used by name, each with its repository's address. */
    private class Stored(
        val sources: List<SourceInstance>,
        val installed: Map<String, Pair<PackageApproval, String>>,
        val offers: List<SourceOffer>,
        val needingUpdate: List<String>,
    ) {
        fun standing(source: SourceInstance, hasKey: Boolean, keyStore: KeyStoreProblem?, known: KnownVersions): SourceStanding {
            val (active, address) = installed[source.configuration.packageName] ?: return if (source.enabled) SourceStanding.ExtensionMissing else SourceStanding.OffWithoutExtension
            val origin = SourceOrigin(active.repositoryId!!, active.signer)
            val version = known.of(active)
            return when {
                origin != source.repositoryId?.let { SourceOrigin(it, source.signer) } -> SourceStanding.OtherExtension(origin, address, source.repositoryAddress)
                !source.enabled -> SourceStanding.Off
                !known.available -> SourceStanding.ExtensionsUnavailable
                version?.standing == Standing.Damaged -> SourceStanding.ExtensionDamaged
                version?.standing == Standing.Unreadable -> SourceStanding.ExtensionUnreadable
                version?.usesRuntime == true -> SourceStanding.RuntimeUnsupported
                keyStore != null -> SourceStanding.KeyStoreUnavailable(keyStore)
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

    /** What the repositories list for the active versions of extensions that read a server Renkan can sign in to, or websites. */
    private fun LibraryReader.offers(): List<SourceOffer> = installed().values.flatMap { (active, _) ->
        listed(active).firstOrNull { it.versionCode == active.versionCode }?.let { offered(active, it) }.orEmpty()
    }

    /** The newer versions listed for installed extensions with sources to set up. A repository vouches only for the sources of the version it lists. */
    private fun LibraryReader.outdated(): List<CatalogPackage> = installed().values.mapNotNull { (active, _) ->
        listed(active).firstOrNull { it.versionCode > active.versionCode && offered(active, it).isNotEmpty() }
    }

    private fun LibraryReader.listed(active: PackageApproval): List<CatalogPackage> =
        catalog.catalog(active.repositoryId!!)?.packages.orEmpty().filter { it.packageName == active.packageName }

    private fun offered(active: PackageApproval, listed: CatalogPackage): List<SourceOffer> {
        if (active.packageName == RuntimePackage.NAME) return emptyList()
        val needsServer = ServerSignIn.of(active.packageName) != null
        return listed.sources.mapNotNull { source ->
            val sites = if (needsServer) null else (listOf(source.homeUrl) + source.mirrorUrls).mapNotNull { SiteOrigin.of(it, allowLoopbackHttp) }.distinct().take(MAX_SITES)
            if (sites?.isEmpty() == true) null else SourceOffer(active.packageName, SourceOrigin(active.repositoryId!!, active.signer), source.id, source.name, source.language, sites)
        }
    }

    private fun LibraryReader.isOutdated(source: SourceInstanceId): Boolean {
        val packageName = remote.sources().firstOrNull { it.id == source }?.configuration?.packageName
        return outdated().any { it.packageName == packageName }
    }

    private companion object {
        /** Why a change that needed the key store was refused, and what helps, after which the person can [then]. It keeps what it held. */
        fun KeyStoreProblem.refusal(then: String): String = when (this) {
            KeyStoreProblem.Locked -> "this device's key store is locked. Unlock it, then $then."
            KeyStoreProblem.Denied -> "the system key store refused Renkan. Check that you're signed in to the same user account as before, then $then."
            KeyStoreProblem.Unavailable -> "this device's key store can't be used."
            KeyStoreProblem.Unreadable -> "Windows can't unlock the key Renkan keeps in this device's key store. What you signed in with is kept."
        }

        /** Said once for the sign-ins that the sites of the sources [names] ended by themselves. */
        fun signInEnded(names: List<String>) =
            if (names.size == 1) "Your sign-in to ${names.single()} ended." else "Your sign-ins to ${names.dropLast(1).joinToString(", ")} and ${names.last()} ended."

        const val BACKUP_CHECK_FAILED = "Renkan couldn't check this title against your backups, so nothing was stored. Try again."

        /** Shown when a title from a backup can't be added as an edition of its source, naming nothing of it. */
        const val KEPT_SEPARATELY =
            "This title is kept separately in your library, so it wasn't added. Use Add to library or Restore where it shows."

        /** A call may end while its screen stays open. Leaving the screen still cancels the job. */
        suspend fun <T> browseAnswer(ask: suspend () -> T): Result<T> = try {
            answerOf(ask)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(cancelled)
        }

        /** [ask]'s answer or why there is none, except for being cancelled. */
        suspend fun <T> answerOf(ask: suspend () -> T): Result<T> = try {
            Result.success(ask())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
}
