package app.renkan.source

import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionsState
import app.renkan.activation.PackageApproval
import app.renkan.activation.Standing
import app.renkan.backup.CountingDispatcher
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.RepositoriesState
import app.renkan.discovery.PageStatus
import app.renkan.discovery.SearchState
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.RemoteLinks
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestImages
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.SourceLinkSourceChangedException
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceProfileId
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.source.SourceFixture.KOMGA
import app.renkan.source.SourceFixture.approveExtension
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** What the person does with a website source, through the real gateway, library and database. */
class WebsiteControllerTest {
    private companion object {
        const val SITES_INDEX = "https://sites.example/index.pb"
    }

    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    private val site = SiteOrigin.of("https://manga.example")!!
    private val mirror = SiteOrigin.of("https://mirror.example")!!
    private val images = SiteOrigin.of("https://img.example")!!
    private val packageName = "app.example.site"
    private val cookies = SiteCookies.signedIn(mapOf(site to "session=one"))

    private inner class Fixture(val root: Path, dispatcher: CoroutineDispatcher) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = ScriptedServer().apply {
            titles = { query, _ -> ListedTitles(listOf(ListedTitle("/s/1", (query as? SourceQuery.Search)?.text ?: "Title")), hasMore = false) }
            chapters = { ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f)), TitleDetails(page = "https://manga.example/s/1")) }
            cover = { TestImages.png(30, 40) }
        }
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        @Volatile var code: ActiveCode? = SourceFixture.code()
        @Volatile var readable = true
        /** Whether the controller's own reads of the library fail, as when the library cannot be read for now. */
        @Volatile var libraryFails = false

        /** Runs once the file of the active version was checked. */
        @Volatile var whenChecked: suspend () -> Unit = {}
        /** Runs whenever the gateway turns to the library. */
        @Volatile var beforeLibrary: suspend () -> Unit = {}
        /** Runs before a link the person confirmed is handed to the gateway's write, and with what came of that write. */
        @Volatile var beforeLink: suspend () -> Unit = {}
        @Volatile var afterLink: (Result<*>) -> Unit = {}
        /** The sessions of the gateway the sources run through, which a restart ends. */
        private var sessions = SourceSessions(runner, scope)
        var gateway: SourceGateway = gateway(secrets)
            private set

        private fun gateway(secrets: SourceSecrets) =
            SourceGateway({ beforeLibrary(); library.openDatabase() }, sessions, { ActivePackages { _, _ -> if (readable) code.also { whenChecked() } else throw IOException("unreadable") } }, secrets)

        private val links = object : RemoteLinks {
            override suspend fun <T> linkFrom(link: SourceLinkRequest, write: (LibraryWriter) -> T): T {
                beforeLink()
                return runCatching { gateway.linkFrom(link, write) }.also(afterLink).getOrThrow()
            }
        }
        private val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE)), DesktopPageImaging())
        val library: LibraryController = LibraryController(root.resolve("library.db").toString(), PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope, reading, gateway, links)
        @Volatile var signIn: suspend (List<SiteOrigin>) -> SiteCookies? = { null }
        val installed = MutableStateFlow(ExtensionsState(loaded = true))
        private val controllerScope = CoroutineScope(scope.coroutineContext + dispatcher)
        var sources = controller(gateway, secrets)
            private set

        private fun controller(gateway: SourceGateway, secrets: SourceSecrets) = SourceController(
            { if (libraryFails) error("unreadable") else library.openDatabase() }, gateway, secrets, library, reading, MutableStateFlow(RepositoriesState()), installed, controllerScope,
            siteSignIn = { _, sites -> signIn(sites) },
        )

        /** Starts the sources again with [secrets], as Renkan does when it starts, and with nothing read before. */
        suspend fun restart(secrets: SourceSecrets) {
            sources.close()
            sessions.end { true }
            sessions = SourceSessions(runner, scope)
            gateway = gateway(secrets)
            sources = controller(gateway, secrets)
        }

        val access: SourceAccess.Sites get() = runner.started.last().start.access as SourceAccess.Sites

        suspend fun until(condition: (SourcesState) -> Boolean): SourcesState = withTimeout(20_000) { sources.state.first(condition) }
        suspend fun listed(): Browsing = until { it.browsing?.let { browsing -> !browsing.loading && browsing.titles.isNotEmpty() } == true }.browsing!!

        /** What the visit after [before] lists, once it did. */
        suspend fun listedAfter(before: Long): Browsing = until { it.browsing?.let { browsing -> browsing.visit != before && !browsing.loading && browsing.titles.isNotEmpty() } == true }.browsing!!

        /** The visit shown now, or 0, which numbers none, when nothing is browsed. */
        fun visit(): Long = sources.state.value.browsing?.visit ?: 0L

        /** Signs in to the source of [source] and browses it as that account, until it listed something. */
        suspend fun signedIn(source: ConfiguredSource): Browsing {
            signIn = { cookies }
            sources.signIn(source.id)
            source { it.website!!.signedIn }
            sources.browse(source.id)
            return listed()
        }

        /** Ends the sign-in as an answer of its site does, by taking its last cookie away. */
        fun endSignIn() = assertTrue(access.renew(site, "session", null))
        suspend fun notice(): String = until { it.notice != null }.notice!!.also { sources.dismissNotice() }
        fun source(): ConfiguredSource = sources.state.value.sources.single()
        suspend fun source(condition: (ConfiguredSource) -> Boolean): ConfiguredSource = until { it.sources.singleOrNull()?.let(condition) == true }.sources.single()

        suspend fun approve(versionCode: Long = 1) {
            library.openDatabase().write { it.approveSite(versionCode) }
            publish()
        }

        /** Shows what was written to the library, which tells nobody by itself, as any change does. */
        suspend fun publish() {
            sources.setEnabled(SourceInstanceId("none"), true)
            notice()
        }

        /** Says what its controller found of the active version. */
        suspend fun found(status: (ExtensionStatus) -> ExtensionStatus) {
            val active = library.openDatabase().read { it.activation.record(packageName).active }
            installed.value = ExtensionsState(loaded = true, extensions = listOf(status(ExtensionStatus(packageName, active = active))))
        }

        /** Asks for the website to be set up and returns why it was not, or null when it was. */
        suspend fun refusal(): String? {
            sources.setUpWebsite(until { it.offers.isNotEmpty() }.offers.first { it.sites != null }, setOf(site))
            return until { it.notice != null || it.sources.isNotEmpty() }.notice
        }

        suspend fun setUp(): ConfiguredSource {
            approve()
            sources.setUpWebsite(until { it.offers.isNotEmpty() }.offers.first { it.sites != null }, setOf(site))
            listed()
            return source { it.website != null }
        }

        /** A title from a backup that names [source], with the chapter the scripted source lists. */
        suspend fun seedImported(source: ConfiguredSource, seriesKey: String = "/s/1"): EditionId {
            val db = library.openDatabase()
            val stated = db.read { it.remote.source(source.id)!!.configuration.sourceId.value.toString() }
            return SourceLinkFixture.restore(
                db,
                listOf(
                    SourceLinkFixture.title(
                        seriesKey = seriesKey,
                        sourceKey = stated,
                        added = false,
                        chapters = listOf(SourceLinkFixture.chapter("/b/1")),
                    ),
                ),
            ).getValue(seriesKey)
        }

        /** The link being set up, once what it would do is shown for the title the person is on. */
        suspend fun linked(): PendingSourceLink {
            val shown = until { it.browsing?.opened?.let { title -> title.link != null || title.linkRefusal != null } == true }.browsing!!.opened!!
            // A refusal says the title can't be linked, and there is no link to set up.
            assertNull(shown.linkRefusal)
            return until { it.link != null }.link!!
        }
    }

    private fun LibraryWriter.approveSite(versionCode: Long = 1) {
        val id = listSite(versionCode)
        val version = PackageApproval(id, packageName, SourceFixture.signer, versionCode, SourceFixture.digest(versionCode), PackageFormat.Apk)
        activation.startProbe(version, checkNotNull(catalog.repository(id)).snapshot)
        activation.activate(version)
    }

    private fun LibraryWriter.listSite(versionCode: Long): RepositoryId {
        val id = catalog.repositories().firstOrNull { it.address == SITES_INDEX }?.id ?: catalog.addRepository(SITES_INDEX)
        val listed = CatalogFixtures.extension(
            packageName,
            listOf(
                CatalogFixtures.source(7, homeUrl = "https://manga.example/home", mirrors = listOf("https://mirror.example", "https://manga.example/", "http://plain.example", "https://192.168.1.1")),
                CatalogFixtures.source(8, homeUrl = ""),
            ),
            versionCode = versionCode,
        )
        val index = CatalogFixtures.store(listOf(listed), signingKey = SourceFixture.signer.hex)
        catalog.activateCatalog(catalog.beginRefresh(id), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog, Instant.fromEpochSeconds(1))
        return id
    }

    private fun websiteTest(dispatcher: CoroutineDispatcher = Dispatchers.Default, test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-websites").toRealPath()
        try {
            runBlocking {
                withTimeout(60_000) {
                    val fixture = Fixture(root, dispatcher)
                    try {
                        fixture.test()
                    } finally {
                        fixture.sources.close()
                        fixture.library.close()
                        fixture.scope.cancel()
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun websiteIsOfferedWithThePublicSitesItsRepositoryNames() = websiteTest {
        library.openDatabase().write { it.approveExtension(KOMGA) }
        approve()
        val offers = until { state -> state.offers.any { it.packageName == packageName } }.offers
        assertEquals(listOf(listOf(site, mirror)), offers.filter { it.packageName == packageName }.map { it.sites })
        assertTrue(offers.filter { it.packageName == KOMGA }.let { it.isNotEmpty() && it.all { offer -> offer.sites == null } })
    }

    @Test
    fun settingUpAllowsOnlyWhatThePersonChoseAndListsWhatThereIs() = websiteTest {
        val source = setUp()
        assertEquals(SourceStanding.Ready, source.standing)
        assertEquals(WebsiteAccess(listOf(site)), source.website)
        assertEquals(setOf(site), access.origins)
        assertEquals(emptyMap(), secrets.kept.toMap())
        sources.setUpWebsite(sources.state.value.offers.first { it.sites != null }, setOf(site, mirror))
        assertTrue("already set up" in notice())
        assertEquals(listOf(site), source().website!!.sites)
    }

    @Test
    fun extensionThatNeedsTheRuntimeIsNotSetUp() = websiteTest {
        approve()
        code = SourceFixture.code(usesRuntime = true)
        sources.setUpWebsite(until { it.offers.isNotEmpty() }.offers.first { it.sites != null }, setOf(site))
        assertTrue("Runtime" in notice())
        assertEquals(emptyList(), library.openDatabase().read { it.remote.sources() })
    }

    @Test
    fun extensionThatIsDamagedIsSetUpOnlyOnceItIsRepaired() = websiteTest {
        approve()
        code = null
        val refusal = assertNotNull(refusal())
        assertTrue("damaged" in refusal, refusal)
        assertEquals(emptyList(), library.openDatabase().read { it.remote.sources() })
        assertEquals(0, runner.started.size)

        code = SourceFixture.code()
        assertNull(refusal())
        assertEquals(WebsiteAccess(listOf(site)), source { it.standing == SourceStanding.Ready }.website)
    }

    @Test
    fun extensionWhoseRepositoryWasJustTurnedOnIsNotCalledDamaged() = websiteTest {
        setUp()
        // A turned-off extension shows no other standing, so the sources show one that does first. Ready
        // again can then only come from what they know once they have taken in that it is turned off.
        found { it.copy(standing = Standing.Unreadable) }
        source { it.standing == SourceStanding.ExtensionUnreadable }
        found { it.copy(standing = Standing.TurnedOff) }
        source { it.standing == SourceStanding.Ready }
        // Its controller gives no file before it knows that the repository is on.
        code = null
        publish()
        sources.setUpWebsite(sources.state.value.offers.first { it.sites != null }, setOf(site))
        val refusal = notice()
        assertTrue("Try again" in refusal && "damaged" !in refusal, refusal)
    }

    @Test
    fun websiteIsNotSetUpWithAnotherVersionThanTheOneChecked() = websiteTest {
        approve()
        whenChecked = {
            whenChecked = {}
            library.openDatabase().write { it.approveSite(versionCode = 2) }
            code = SourceFixture.code(versionCode = 2, usesRuntime = true)
        }
        val refusal = refusal()
        assertEquals(emptyList(), library.openDatabase().read { it.remote.sources() })
        assertTrue("changed meanwhile" in refusal.orEmpty(), refusal)
    }

    @Test
    fun extensionThatCannotBeReadForNowIsSetUpOnTheNextTry() = websiteTest {
        approve()
        readable = false
        val refusal = assertNotNull(refusal())
        assertTrue(listOf("damaged", "saved").none { it in refusal }, refusal)
        assertEquals(emptyList(), library.openDatabase().read { it.remote.sources() })
        assertEquals(0, runner.started.size)

        readable = true
        assertNull(refusal())
        assertEquals(WebsiteAccess(listOf(site)), source { it.standing == SourceStanding.Ready }.website)
    }

    @Test
    fun setUpSaysThatTheFileCouldNotBeReadWhenRenkanStarted() = websiteTest {
        setUp()
        code = null
        found { it.copy(standing = Standing.Unreadable) }
        source { it.standing == SourceStanding.ExtensionUnreadable }
        sources.setUpWebsite(sources.state.value.offers.first { it.sites != null }, setOf(site))
        val refusal = notice()
        assertTrue("Restart Renkan" in refusal && "damaged" !in refusal, refusal)
    }

    @Test
    fun sourceWhoseUpdateNeedsTheRuntimeSaysSoInsteadOfAskingForAnInstallation() = websiteTest {
        setUp()
        val started = runner.started.size
        code = SourceFixture.code(versionCode = 2, usesRuntime = true)
        library.openDatabase().write { it.approveSite(versionCode = 2) }
        found { it.copy(activeUsesRuntime = true) }
        source { it.standing == SourceStanding.RuntimeUnsupported }
        assertEquals(started, runner.started.size)
        // A request that comes anyway is still refused.
        sources.browse(source().id)
        val problem = until { it.browsing?.problem != null }.browsing!!.problem!!
        assertEquals(SourceProblem.RuntimeUnsupported, problem)
        assertTrue("Keiyoushi Runtime" in problem.explanation())
        assertTrue(listOf("install", "update").none { problem.explanation().contains(it, ignoreCase = true) })
        assertEquals(started, runner.started.size)
    }

    @Test
    fun siteThatWasRefusedIsShownAndAskedAgainOnlyWhenThePersonSaysSo() = websiteTest {
        setUp()
        var asked = 0
        server.titles = { _, _ ->
            asked++
            if (images !in access.origins) { access.requests.refused(images); throw SourceFailure(SourceProblem.Failed) }
            ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false)
        }
        sources.list(SourceQuery.Latest)
        assertEquals(SourceProblem.OriginNotApproved, until { it.browsing?.problem != null }.browsing!!.problem)
        assertEquals(listOf(images), source { it.website!!.asked.isNotEmpty() }.website!!.asked)

        sources.approveSite(source().id, images)

        assertEquals(WebsiteAccess(listOf(site, images)), source { images in it.website!!.sites }.website)
        assertEquals(1, asked)
        assertEquals(SourceProblem.OriginNotApproved, sources.state.value.browsing!!.problem)
        sources.retry(visit())
        assertEquals(listOf("Second"), listed().titles.map { it.title })
    }

    @Test
    fun removingASiteEndsWhatTheSourceDoes() = websiteTest {
        val before = setUp()
        sources.removeSite(before.id, site)
        source { it.website!!.sites.isEmpty() && it.connection > before.connection }
        withTimeout(20_000) { runner.started.first().ending.await() }
    }

    @Test
    fun leavingTheSignInPageChangesNothing() = websiteTest {
        val source = setUp()
        val left = CompletableDeferred<List<SiteOrigin>>()
        signIn = { left.complete(it); null }
        sources.signIn(source.id)
        assertEquals(listOf(site), left.await())
        signIn = { SiteCookies.None }
        sources.signIn(source.id)
        assertTrue("sign" in notice())
        assertNotNull(sources.state.value.browsing)
        assertFalse(source().website!!.signedIn)
        assertEquals(1, runner.started.size)
    }

    @Test
    fun signingInDropsWhatWasFoundBeforeItIsStored() = websiteTest {
        val source = setUp()
        sources.browse(null)
        sources.search("before")
        withTimeout(20_000) { sources.found.first { it.sources.singleOrNull()?.entries?.isNotEmpty() == true } }
        val storing = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); go.await() }
        signIn = { cookies }
        sources.signIn(source.id)
        withTimeout(20_000) { storing.await() }
        assertEquals(SearchState<SearchedSource, ListedTitle>(), sources.found.value)
        sources.browse(source.id)
        assertTrue(sources.state.value.browsing!!.loading)
        go.complete(Unit)
        listed()
        assertEquals("session=one", access.session.header(site))
        val after = source { it.website!!.signedIn }
        assertEquals(source.connection, after.connection)
        assertFalse("one" in sources.state.value.toString())
    }

    @Test
    fun websiteNeverSignedInIsReadyAndSignedOutWhileTheStoreIsLocked() = websiteTest {
        secrets.locked = KeyStoreProblem.Locked
        val source = setUp()
        assertEquals(SourceStanding.Ready, source.standing)
        assertEquals(WebsiteAccess(listOf(site)), source.website)
    }

    @Test
    fun signInKeptBehindALockedStoreCanBeSignedOutWithoutUnlockingIt() = websiteTest {
        val id = setUp().id
        val store = MemoryWrappingKeyStore()
        val folder = root.resolve("source-secrets")
        DesktopSourceSecrets(folder, store).write(id, cookies.encode(AccountToken.random()))
        val saved = store.saves.get()
        store.problem = KeyStoreProblem.Locked
        restart(DesktopSourceSecrets(folder, store))
        publish()
        val shown = source { it.standing == SourceStanding.KeyStoreUnavailable(KeyStoreProblem.Locked) }
        assertEquals(WebsiteAccess(listOf(site), signInUnknown = true), shown.website)

        sources.signOut(id)
        val after = source { it.standing == SourceStanding.Ready }
        assertEquals(WebsiteAccess(listOf(site)), after.website)
        assertEquals(emptyList(), Files.list(folder).use { it.toList() })
        assertEquals(KeyStoreProblem.Locked, store.problem)
        assertEquals(saved, store.saves.get())
    }

    @Test
    fun signInThatCannotBeStoredSaysSoAndLeavesThePersonSignedOut() = websiteTest {
        val source = setUp()
        secrets.keeping = { throw IOException("full") }
        signIn = { cookies }
        sources.signIn(source.id)
        assertTrue("couldn't be saved" in notice())
        assertFalse(source().website!!.signedIn)
    }

    @Test
    fun sourceTurnedOffWhileThePageWasOpenKeepsNoSignIn() = websiteTest {
        val source = setUp()
        val open = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        signIn = { open.complete(Unit); done.await(); cookies }
        sources.signIn(source.id)
        withTimeout(20_000) { open.await() }
        sources.setEnabled(source.id, false)
        source { it.standing == SourceStanding.Off }
        done.complete(Unit)
        assertTrue("changed meanwhile" in notice())
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun signingOutForgetsItAndTheListItGave() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        sources.signOut(source.id)
        source { !it.website!!.signedIn && it.connection > source.connection }
        assertNull(sources.state.value.browsing)
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun titlesWebPageIsOfferedOnlyOnAnAllowedSite() = websiteTest {
        setUp()
        suspend fun page(): String? {
            sources.open(ListedTitle("/s/1", "Title"), visit())
            return until { it.browsing?.opened?.chapters != null }.browsing!!.opened!!.details.page.also { sources.open(null, visit()) }
        }
        assertEquals("https://manga.example/s/1", page())
        server.chapters = { ListedChapters(it.title, emptyList(), TitleDetails(page = "https://other.example/s/1")) }
        assertNull(page())
    }

    @Test
    fun webPageOfTheOpenTitleIsOfferedNoLongerThanItsSiteIsAllowed() = websiteTest {
        val source = setUp()
        sources.approveSite(source.id, mirror)
        source { mirror in it.website!!.sites }
        sources.open(ListedTitle("/s/1", "Title"), visit())
        assertEquals("https://manga.example/s/1", until { it.browsing?.opened?.chapters != null }.browsing!!.opened!!.details.page)
        sources.removeSite(source.id, mirror)
        suspend fun pageOnceShown(sites: List<SiteOrigin>) = until { it.sources.single().website!!.sites == sites }.browsing!!.opened!!.details.page
        assertEquals("https://manga.example/s/1", pageOnceShown(listOf(site)))
        sources.removeSite(source.id, site)
        assertNull(pageOnceShown(emptyList()))
    }

    @Test
    fun websiteExtensionWhoseRepositoryListsANewerVersionAsksForItsUpdate() = websiteTest {
        val source = setUp()
        library.openDatabase().write { it.listSite(versionCode = 2) }
        publish()
        val outdated = until { it.offers.isEmpty() }
        assertEquals(1, outdated.needingUpdate.size)
        assertEquals(SourceStanding.Ready, outdated.sources.single { it.id == source.id }.standing)
    }

    @Test
    fun coverIsAskedForAgainOnceTheSiteItLedToIsAllowed() = websiteTest {
        val source = setUp()
        var asked = 0
        server.cover = {
            asked++
            for (wanted in listOf(images, mirror)) if (wanted !in access.origins) {
                access.requests.refused(wanted)
                throw SourceFailure(SourceProblem.OriginNotApproved, wanted.address)
            }
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png", visit = visit()) }
        source { images in it.website!!.asked }
        sources.approveSite(source.id, SiteOrigin.of("https://unrelated.example")!!)
        source { it.website!!.sites.size == 2 }
        assertEquals(1, asked)
        sources.approveSite(source.id, images)
        source { mirror in it.website!!.asked }
        sources.approveSite(source.id, mirror)
        assertNotNull(cover.await())
        assertEquals(3, asked)
    }

    @Test
    fun coverIsAskedForAgainWhenItsSiteWasAllowedBeforeTheRefusalWasAnswered() = websiteTest {
        val source = setUp()
        val refused = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        var asked = 0
        server.cover = {
            asked++
            if (images !in access.origins) {
                access.requests.refused(images)
                refused.complete(Unit)
                released.await()
                throw SourceFailure(SourceProblem.OriginNotApproved, images.address)
            }
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png", visit = visit()) }
        withTimeout(20_000) { refused.await() }
        sources.approveSite(source.id, images)
        source { images in it.website!!.sites && images !in it.website!!.asked }
        released.complete(Unit)

        assertNotNull(withTimeout(20_000) { cover.await() })
        assertEquals(2, asked)
    }

    @Test
    fun coverWaitsForItsSiteNoLongerThanTheSourceStaysConnected() = websiteTest {
        val source = setUp()
        server.cover = {
            access.requests.refused(images)
            throw SourceFailure(SourceProblem.OriginNotApproved, images.address)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png", visit = visit()) }
        source { images in it.website!!.asked }
        sources.setEnabled(source.id, false)
        assertNull(withTimeout(20_000) { cover.await() })
    }

    @Test
    fun coverStillWaitsForItsSiteWhileTheFileOfTheRunningExtensionIsFoundDamaged() = websiteTest {
        val source = setUp()
        server.cover = {
            if (images !in access.origins) {
                access.requests.refused(images)
                throw SourceFailure(SourceProblem.OriginNotApproved, images.address)
            }
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png", visit = visit()) }
        source { images in it.website!!.asked }
        code = null
        found { it.copy(standing = Standing.Damaged) }
        source { it.standing == SourceStanding.ExtensionDamaged }
        sources.approveSite(source.id, images)

        assertNotNull(withTimeout(20_000) { cover.await() })
        assertEquals(1, runner.started.size)
    }

    @Test
    fun coverStillRefusedOnceItsSiteIsAllowedIsNotAskedForWithoutEnd() = websiteTest {
        val source = setUp()
        var asked = 0
        server.cover = {
            asked++
            access.requests.refused(images)
            throw SourceFailure(SourceProblem.OriginNotApproved, images.address)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png", visit = visit()) }
        source { images in it.website!!.asked }
        sources.approveSite(source.id, images)
        assertNull(withTimeout(20_000) { cover.await() })
        assertEquals(2, asked)
    }

    @Test
    fun coverThatIsMissingForAnotherReasonIsNotAskedForAgain() = websiteTest {
        val source = setUp()
        var asked = 0
        server.cover = { asked++; access.requests.refused(images); throw SourceFailure(SourceProblem.NotFound) }
        assertNull(sources.cover(source.id, "https://manga.example/1.png", visit = visit()))
        assertEquals(1, asked)
    }

    @Test
    fun sourceOfAWebsiteIsNamedWithItsLanguage() = websiteTest {
        val source = setUp()
        val language = library.openDatabase().read { it.remote.source(source.id) }!!.labels.language
        assertTrue(language.isNotEmpty())
        assertTrue(source.name.endsWith(" ($language)"), source.name)
        sources.open(ListedTitle("/s/1", "Title"), visit())
        until { it.browsing?.opened?.chapters != null }
        sources.add()
        val edition = withTimeout(20_000) { library.state.first { it.editions.isNotEmpty() } }.editions.single()
        assertEquals(source.name, edition.sourceName)
    }

    @Test
    fun signInThatAnAnswerEndedIsNoLongerShown() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        val forgotten = CompletableDeferred<Unit>()
        secrets.deletedOne = { forgotten.complete(Unit) }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        withTimeout(20_000) { forgotten.await() }
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun coverShownWhileSignedInIsAskedForAgainOnceAnAnswerEndedTheSignIn() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        val asked = CopyOnWriteArrayList<Boolean>()
        server.cover = {
            val signedIn = access.session.header(site) != null
            asked += signedIn
            if (signedIn) TestImages.png(30, 40) else TestImages.png(40, 30)
        }
        val first = assertNotNull(sources.cover(source.id, "https://manga.example/1.png", visit = before.visit))
        assertEquals(30 to 40, first.width to first.height)

        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        val after = listedAfter(before.visit)
        assertEquals(listOf("/s/2"), after.titles.map(ListedTitle::key))
        val second = assertNotNull(sources.cover(source.id, "https://manga.example/1.png", visit = after.visit))
        assertEquals(40 to 30, second.width to second.height)
        assertEquals(listOf(true, false), asked)
    }

    @Test
    fun coverAskedForWhileSignedInIsDroppedOnceAnAnswerEndedTheSignIn() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.cover = {
            asked.complete(Unit)
            answer.await()
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png", visit = before.visit) }
        withTimeout(20_000) { asked.await() }

        endSignIn()
        answer.complete(Unit)
        assertNull(withTimeout(20_000) { cover.await() })
    }

    @Test
    fun signedCoverAddressGivesNothingOnceAnAnswerEndedTheSignIn() = websiteTest {
        val source = setUp()
        val signed = "https://manga.example/private.png?token=secret"
        val public = "https://manga.example/public.png"
        server.titles = { _, _ ->
            val title = if (access.session.header(site) != null) ListedTitle("/s/private", "Private", signed) else ListedTitle("/s/public", "Public", public)
            ListedTitles(listOf(title), hasMore = false)
        }
        val asked = CopyOnWriteArrayList<String>()
        // Whoever has the signed address gets the private image, with cookies or without.
        server.cover = { asked += it; if (it == signed) TestImages.png(30, 40) else TestImages.png(40, 30) }
        val before = signedIn(source)
        assertEquals(listOf(signed), before.titles.map { it.cover })
        assertEquals(30 to 40, assertNotNull(sources.cover(source.id, signed, visit = before.visit)).let { it.width to it.height })

        endSignIn()
        assertNull(sources.cover(source.id, signed, visit = before.visit))
        val after = listedAfter(before.visit)
        assertEquals(listOf(public), after.titles.map { it.cover })
        assertEquals(40 to 30, assertNotNull(sources.cover(source.id, public, visit = after.visit)).let { it.width to it.height })
        assertEquals(listOf(signed, public), asked)
    }

    @Test
    fun neitherCoverOfATitleOpenedWhileSignedInIsAskedForOnceAnAnswerEndedTheSignIn() = websiteTest {
        val source = setUp()
        val listedCover = "https://manga.example/listed.png?token=secret"
        val detailsCover = "https://manga.example/details.png?token=secret"
        server.titles = { _, _ -> ListedTitles(listOf(ListedTitle("/s/1", "Title", listedCover)), hasMore = false) }
        server.chapters = { ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f)), TitleDetails(cover = detailsCover)) }
        val asked = CopyOnWriteArrayList<String>()
        server.cover = { asked += it; TestImages.png(30, 40) }
        val before = signedIn(source)
        sources.open(before.titles.single(), before.visit)
        val opened = until { it.browsing?.opened?.chapters != null }.browsing!!.opened!!
        assertEquals(listedCover to detailsCover, opened.title.cover to opened.details.cover)

        endSignIn()
        // The details name one cover and the list another, and the title shows either.
        assertNull(sources.cover(source.id, detailsCover, visit = before.visit))
        assertNull(sources.cover(source.id, listedCover, visit = before.visit))
        assertNull(listedAfter(before.visit).opened)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun titleChosenInAVisitAnAnswerSignedOutOfIsNotOpened() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        val asked = CopyOnWriteArrayList<String>()
        server.chapters = { asked += it.key; ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f))) }

        endSignIn()
        // The row the visit before listed is still on screen when the person chooses it.
        sources.open(before.titles.single(), before.visit)
        assertNull(sources.state.value.browsing?.opened)
        assertNull(listedAfter(before.visit).opened)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun visitEndsAtOnceWhenAnAnswerEndsTheSignInAlsoBeforeThatIsStored() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        val asked = CopyOnWriteArrayList<Boolean>()
        server.cover = {
            val signedIn = access.session.header(site) != null
            asked += signedIn
            if (signedIn) TestImages.png(30, 40) else TestImages.png(40, 30)
        }
        assertEquals(30 to 40, assertNotNull(sources.cover(source.id, "https://manga.example/1.png", visit = before.visit)).let { it.width to it.height })
        val forgetting = CompletableDeferred<Unit>()
        val forgotten = CompletableDeferred<Unit>()
        secrets.deleting = { forgetting.complete(Unit); forgotten.await() }

        endSignIn()
        withTimeout(20_000) { forgetting.await() }
        // The cookies are not forgotten on the device yet, and another visit lists and shows covers as the person signed out.
        val after = listedAfter(before.visit)
        assertEquals(40 to 30, assertNotNull(sources.cover(source.id, "https://manga.example/1.png", visit = after.visit)).let { it.width to it.height })
        assertEquals(listOf(true, false), asked)
        forgotten.complete(Unit)
        source { !it.website!!.signedIn }
    }

    @Test
    fun visitEndsWhenAnAnswerEndsTheSignInAlsoWhileTheLibraryCannotBeRead() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        libraryFails = true
        endSignIn()
        assertEquals("/s/1", listedAfter(before.visit).titles.single().key)
    }

    @Test
    fun visitBegunOnceAnAnswerEndedTheSignInIsNotEndedForIt() {
        val dispatcher = CountingDispatcher()
        websiteTest(dispatcher) {
            val source = setUp()
            signedIn(source)
            val listings = AtomicInteger()
            server.titles = { _, _ -> listings.incrementAndGet(); ListedTitles(listOf(ListedTitle("/s/1", "Title")), hasMore = false) }
            dispatcher.hold()
            val begun = try {
                endSignIn()
                // The person browses the source again before the controller hears that the site ended the sign-in.
                sources.browse(source.id)
                visit()
            } finally {
                dispatcher.release()
            }
            assertEquals("Your sign-in to ${source.name} ended.", notice())
            assertEquals(begun, listed().visit)
            assertEquals(1, listings.get())
        }
    }

    @Test
    fun signInThatAnAnswerEndedIsSaidToHaveEndedOnce() = websiteTest {
        val source = setUp()
        signedIn(source)
        val renewed = CompletableDeferred<Unit>()
        secrets.keptOne = { renewed.complete(Unit) }
        assertTrue(access.renew(site, "session", "two"))
        withTimeout(20_000) { renewed.await() }
        assertNull(sources.state.value.notice)

        val ended = gateway.endedSignIns.value
        endSignIn()
        assertEquals("Your sign-in to ${source.name} ended.", notice())
        // Neither storing that, which is said later, nor signing out again says it once more.
        withTimeout(20_000) { gateway.endedSignIns.first { it > ended } }
        source { !it.website!!.signedIn }
        assertNull(sources.state.value.notice)
        signedIn(source)
        sources.signOut(source.id)
        source { !it.website!!.signedIn }
        assertNull(sources.state.value.notice)
    }

    @Test
    fun titleFoundBeforeAnAnswerEndedTheSignInGoesWithWhatTheSearchFound() = websiteTest {
        val source = setUp()
        signedIn(source)
        sources.browse(null)
        sources.search("secret")
        val result = withTimeout(20_000) { sources.found.first { it.sources.singleOrNull()?.entries?.isNotEmpty() == true } }.sources.single()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.chapters = {
            asked.complete(Unit)
            answer.await()
            ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f)), TitleDetails(cover = "https://manga.example/details.png?token=secret"))
        }
        sources.openFound(result.source, result.entries.single())
        withTimeout(20_000) { asked.await() }

        endSignIn()
        answer.complete(Unit)
        assertNull(until { it.browsing == null || it.browsing?.opened?.chapters != null }.browsing)
        withTimeout(20_000) { sources.found.first { it.sources.isEmpty() } }
    }

    @Test
    fun whatTheSearchFoundBeforeAnAnswerEndedTheSignInIsNotOpened() {
        val dispatcher = CountingDispatcher()
        websiteTest(dispatcher) {
            val source = setUp()
            signedIn(source)
            sources.browse(null)
            sources.search("secret")
            val result = withTimeout(20_000) { sources.found.first { it.sources.singleOrNull()?.entries?.isNotEmpty() == true } }.sources.single()

            dispatcher.hold()
            try {
                endSignIn()
                // The controller has not heard of it, so the search still shows what it found as the account that ended.
                assertEquals(result, sources.found.value.sources.single())
                sources.openFound(result.source, result.entries.single())
                assertNull(sources.state.value.browsing)
            } finally {
                dispatcher.release()
            }
            withTimeout(20_000) { sources.found.first { it.sources.isEmpty() } }
        }
    }

    @Test
    fun partOfASearchThatArrivesOnceAnAnswerEndedTheSignInIsNotShown() = websiteTest {
        val source = setUp()
        signedIn(source)
        sources.browse(null)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.titles = { query, _ ->
            asked.complete(Unit)
            answer.await()
            ListedTitles(listOf(ListedTitle("/s/private", (query as SourceQuery.Search).text)), hasMore = false)
        }
        sources.search("secret")
        withTimeout(20_000) { asked.await() }

        endSignIn()
        answer.complete(Unit)
        assertEquals(emptyList(), withTimeout(20_000) { sources.found.first { it.sources.isEmpty() || it.sources.single().status !is PageStatus.Loading } }.sources)
    }

    @Test
    fun searchAskedForWhileASignInIsStoredFindsAsThatAccount() {
        val dispatcher = CountingDispatcher()
        websiteTest(dispatcher) { searchWhileASignInIsStored(dispatcher) }
    }

    private suspend fun Fixture.searchWhileASignInIsStored(dispatcher: CountingDispatcher) {
        val source = setUp()
        sources.browse(null)
        val storing = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); go.await() }
        signIn = { cookies }
        sources.signIn(source.id)
        withTimeout(20_000) { storing.await() }
        server.titles = { _, _ -> ListedTitles(listOf(ListedTitle(if (access.session.header(site) != null) "/s/private" else "/s/public", "Title")), hasMore = false) }
        sources.search("after")
        // Nothing says when the search's request begins to wait for the sign-in, but nothing else of the controller runs then.
        withTimeout(20_000) { while (!dispatcher.isIdle) delay(5) }
        go.complete(Unit)
        val found = withTimeout(20_000) { sources.found.first { it.sources.singleOrNull()?.entries?.isNotEmpty() == true } }.sources.single()
        assertEquals(listOf("/s/private"), found.entries.map(ListedTitle::key))

        endSignIn()
        source { !it.website!!.signedIn }
        sources.openFound(found.source, found.entries.single())
        assertNull(sources.state.value.browsing)
    }

    @Test
    fun coverOfAnotherWebsiteStaysAskedForWhenAnAnswerEndsASignIn() = websiteTest {
        val first = setUp()
        val second = library.openDatabase().write {
            val stored = it.remote.source(first.id)!!
            it.remote.addSource(stored.configuration.copy(profile = SourceProfileId("second")), it.activation.record(packageName).active!!.let { active -> SourceOrigin(active.repositoryId!!, active.signer) }, stored.labels, setOf(site))
        }
        sources.setEnabled(SourceInstanceId("none"), true)
        notice()
        until { it.sources.size == 2 }
        signIn = { cookies }
        sources.signIn(first.id)
        until { state -> state.sources.single { it.id == first.id }.website!!.signedIn }
        sources.browse(second)
        val visit = listed().visit
        server.cover = {
            if (images !in access.origins) {
                access.requests.refused(images)
                throw SourceFailure(SourceProblem.OriginNotApproved, images.address)
            }
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(second, "https://manga.example/1.png", visit = visit) }
        until { state -> images in state.sources.single { it.id == second }.website!!.asked }

        // The first website answers while the second one is shown, and that ends its sign-in.
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(emptyList(), hasMore = false) }
        gateway.titles(first.id, SourceQuery.Popular, 1)
        assertEquals("Your sign-in to ${first.name} ended.", notice())
        sources.approveSite(second, images)
        assertNotNull(withTimeout(20_000) { cover.await() })
        assertEquals(visit, sources.state.value.browsing!!.visit)
    }

    @Test
    fun anotherVisitListsTheFirstPartOnceTheAnswerToTheNextEndsTheSignIn() = websiteTest {
        val source = setUp()
        val pages = CopyOnWriteArrayList<Int>()
        server.titles = { _, page ->
            pages += page
            if (page == 2) access.renew(site, "session", null)
            ListedTitles(listOf(ListedTitle("/s/$page", "Title")), hasMore = page < 2)
        }
        val storing = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); go.await() }
        signIn = { cookies }
        sources.signIn(source.id)
        withTimeout(20_000) { storing.await() }
        // Browsed while the sign-in is stored, and so as the account that comes of it.
        sources.browse(source.id)
        go.complete(Unit)
        val before = listed()
        source { it.website!!.signedIn }
        assertEquals("session=one", access.session.header(site))
        pages.clear()

        // The next part's answer ends the sign-in, so it is not shown, and another visit lists from the first part.
        sources.more()
        val after = listedAfter(before.visit)
        assertEquals(listOf("/s/1"), after.titles.map(ListedTitle::key))
        assertEquals(listOf(2, 1), pages)
    }

    @Test
    fun coverFoundBeforeAnAnswerEndedTheSignInIsNotShownAfterIt() {
        val controller = CountingDispatcher()
        websiteTest(controller) {
            val source = setUp()
            val before = signedIn(source)
            server.cover = { TestImages.png(30, 40) }
            assertNotNull(sources.cover(source.id, "https://manga.example/1.png", visit = before.visit))
            val caller = CountingDispatcher()
            val delivering = CompletableDeferred<Unit>()
            caller.onDispatch = { delivering.complete(Unit) }
            controller.hold()
            caller.hold()
            // Kept from before, asked for by a caller that waits for it on a dispatcher of its own.
            val cover = scope.async(caller, start = CoroutineStart.UNDISPATCHED) { sources.cover(source.id, "https://manga.example/1.png", visit = before.visit) }
            assertFalse(cover.isCompleted)
            controller.release()
            // Found, and on its way back to the caller.
            withTimeout(20_000) { delivering.await() }

            endSignIn()
            caller.release()
            assertNull(withTimeout(20_000) { cover.await() })
        }
    }

    @Test
    fun signInThatAnAnswerEndedIsNoLongerShownAlsoWhenItCannotBeForgotten() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        val tried = CompletableDeferred<Unit>()
        secrets.deleting = { tried.complete(Unit); throw IOException("broken") }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        withTimeout(20_000) { tried.await() }
        withTimeout(20_000) { gateway.endedSignIns.first { it > 0 } }
        assertEquals(setOf(source.id), secrets.kept.keys.toSet())
    }

    @Test
    fun signingInToAnotherSourceWhileAPageIsOpenSaysSo() = websiteTest {
        val first = setUp()
        val second = library.openDatabase().write {
            val stored = it.remote.source(first.id)!!
            it.remote.addSource(stored.configuration.copy(profile = SourceProfileId("second")), it.activation.record(packageName).active!!.let { active -> SourceOrigin(active.repositoryId!!, active.signer) }, stored.labels, setOf(site))
        }
        sources.setEnabled(SourceInstanceId("none"), true)
        notice()
        until { it.sources.size == 2 }
        val open = CompletableDeferred<Unit>()
        val left = CompletableDeferred<Unit>()
        var pages = 0
        signIn = { pages++; open.complete(Unit); left.await(); null }
        sources.signIn(first.id)
        withTimeout(20_000) { open.await() }
        sources.signIn(second)
        assertTrue("sign-in" in notice())
        assertEquals(1, pages)
        left.complete(Unit)
    }

    @Test
    fun chapterOfAWebsiteOpensInTheReader() = websiteTest {
        setUp()
        server.pages = { listOf(SourcePage(0, "/1", null), SourcePage(1, "/2", null)) }
        server.image = { TestImages.png(30, 40L + it.index) }
        sources.open(ListedTitle("/s/1", "Title"), visit())
        until { it.browsing?.opened?.chapters != null }
        sources.read("/b/1")
        assertEquals("One", withTimeout(20_000) { library.reader.filterNotNull().first() }.title)
        library.closeChapter()
    }

    @Test
    fun aWebsiteListingRecordsItsApprovedSite() = websiteTest {
        val source = setUp()
        val listed = gateway.chapters(source.id, ListedTitle("/s/1", "Title"))
        assertEquals(setOf(site), listed.sites)
    }

    @Test
    fun removingASiteEndsTheLinkVisit() = websiteTest {
        val source = setUp()
        val edition = seedImported(source)
        val version = withTimeout(20_000) { library.state.first { it.loaded }.listingVersion }
        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        listed()
        sources.open(ListedTitle("/s/1", "Title"), visit())
        val chosen = assertNotNull(linked())

        // A site the listing was asked under is no longer allowed.
        sources.removeSite(source.id, site)

        // The dialog and the offer go with the visit, and so does the agreement behind them.
        assertNull(until { it.browsing?.opened?.link == null }.browsing!!.opened!!.link)
        assertNull(until { it.link == null }.link)
        chosen.agreement.awaitInvalidation()
    }

    @Test
    fun approvingASiteEndsTheLinkVisit() = websiteTest {
        val source = setUp()
        val edition = seedImported(source)
        val version = withTimeout(20_000) { library.state.first { it.loaded }.listingVersion }
        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        listed()
        sources.open(ListedTitle("/s/1", "Title"), visit())
        val chosen = assertNotNull(linked())

        // The source may use another site from now on, which the visit was not found with.
        sources.approveSite(source.id, mirror)

        assertNull(until { it.browsing?.opened?.link == null }.browsing!!.opened!!.link)
        assertNull(until { it.link == null }.link)
        chosen.agreement.awaitInvalidation()
    }

    @Test
    fun removingASiteEndsTheVisitAChosenMatchStarted() = websiteTest {
        val source = setUp()
        val edition = seedImported(source)
        sources.browse(source.id)
        listed()
        sources.open(ListedTitle("/s/1", "Title"), visit())
        until { it.browsing?.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        val chosen = assertNotNull(linked())

        sources.removeSite(source.id, site)

        assertNull(until { it.browsing?.opened?.link == null }.browsing!!.opened!!.link)
        assertNull(until { it.link == null }.link)
        chosen.agreement.awaitInvalidation()
    }

    @Test
    fun linkConfirmedBeforeAnAnswerEndedTheSignInIsNotStoredAfterIt() {
        val dispatcher = CountingDispatcher()
        websiteTest(dispatcher) {
            val source = setUp()
            val edition = seedImported(source)
            signIn = { cookies }
            sources.signIn(source.id)
            source { it.website!!.signedIn }
            val version = withTimeout(20_000) { library.state.first { it.loaded }.listingVersion }
            sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
            until { it.linkSourceSelection == LinkSourceSelection.Choosing }
            sources.chooseLinkSource(source.id)
            sources.open(ListedTitle("/s/1", "Title"), listed().visit)
            linked()
            val writing = CompletableDeferred<Unit>()
            val write = CompletableDeferred<Unit>()
            val written = CompletableDeferred<Result<*>>()
            beforeLink = { writing.complete(Unit); write.await() }
            afterLink = { written.complete(it) }
            sources.confirmLink()
            withTimeout(20_000) { writing.await() }

            // The write goes on while the controller has not heard that the site ended the sign-in.
            dispatcher.hold()
            val outcome = try {
                endSignIn()
                write.complete(Unit)
                withTimeout(20_000) { written.await() }
            } finally {
                dispatcher.release()
            }
            assertIs<SourceLinkSourceChangedException>(outcome.exceptionOrNull())
            assertNull(library.openDatabase().read { it.imports.importedLink(edition) })
        }
    }

    @Test
    fun nothingTheSourceKeptAsTheSignInThatEndedIsListedInTheNextVisit() = websiteTest {
        val source = setUp()
        // As an extension that keeps what it listed until it starts again.
        val kept = ConcurrentHashMap<SourceAccess, ListedTitles>()
        server.titles = { _, _ ->
            kept.getOrPut(access) { ListedTitles(listOf(ListedTitle(if (access.session.header(site) != null) "/s/private" else "/s/public", "Title")), hasMore = false) }
        }
        val before = signedIn(source)
        assertEquals(listOf("/s/private"), before.titles.map(ListedTitle::key))

        endSignIn()
        assertEquals(listOf("/s/public"), listedAfter(before.visit).titles.map(ListedTitle::key))
    }

    @Test
    fun sourceIsShownSignedOutAtOnceAndOnlyOnceItsVisitIsOver() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        sources.open(before.titles.single(), before.visit)
        assertNotNull(until { it.browsing?.opened?.chapters != null }.browsing!!.opened)
        val forgotten = CompletableDeferred<Unit>()
        secrets.deleting = { forgotten.await() }
        // What the next visit lists waits, so nothing listed signed out can stand in for what the visit before showed.
        val listing = CompletableDeferred<Unit>()
        val listed = CompletableDeferred<Unit>()
        server.titles = { _, _ -> listing.complete(Unit); listed.await(); ListedTitles(listOf(ListedTitle("/s/public", "Public")), hasMore = false) }
        // Started before the sign-in ends, and so sees what is shown first once it has.
        val signedOut = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { sources.state.first { !it.sources.single().website!!.signedIn } }

        try {
            endSignIn()
            val shown = withTimeout(20_000) { signedOut.await() }.browsing!!
            assertTrue(shown.visit != before.visit)
            assertNull(shown.opened)
            assertEquals(emptyList(), shown.titles)
            withTimeout(20_000) { listing.await() }
        } finally {
            listed.complete(Unit)
            forgotten.complete(Unit)
        }
    }

    @Test
    fun searchReplacedWhileItsSessionIsReadAsksNothingAndBindsNothingOfTheOneThatReplacedIt() = websiteTest {
        val source = setUp()
        signedIn(source)
        restart(secrets)
        source { it.standing == SourceStanding.Ready && it.website!!.signedIn }
        val reading = CountDownLatch(1)
        val read = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        // Held where cancelling cannot reach it, so the first search goes on once the one that replaces it began.
        secrets.reading = { if (armed.compareAndSet(true, false)) { reading.countDown(); check(read.await(20, TimeUnit.SECONDS)) } }
        val cancelledAsked = AtomicBoolean()
        beforeLibrary = { if (currentCoroutineContext()[Job]?.isCancelled == true) cancelledAsked.set(true) }

        sources.search("secret")
        assertTrue(withContext(Dispatchers.IO) { reading.await(20, TimeUnit.SECONDS) })
        sources.search("secret")
        read.countDown()
        val found = withTimeout(20_000) { sources.found.first { it.sources.singleOrNull()?.status == PageStatus.Complete } }.sources.single()
        assertTrue(found.entries.isNotEmpty())
        assertFalse(cancelledAsked.get())
        // The account the replacement found as is the one the source asks as, so what it found can be opened.
        sources.openFound(found.source, found.entries.first())
        assertNotNull(sources.state.value.browsing)
    }

    @Test
    fun titleAskedForWhenAnAnswerEndsTheSignInIsNotAskedAsIt() = websiteTest {
        val source = setUp()
        val before = signedIn(source)
        // The visit also asks what the source offers and reads the library once that is answered, which may be after its
        // titles are shown. Once it shows the answer it reads nothing more, so the first read after the hook is the opening's.
        until { it.browsing?.let { browsing -> browsing.visit == before.visit && (browsing.offers != null || browsing.offersProblem != null) } == true }
        val asked = CopyOnWriteArrayList<String>()
        server.chapters = { asked += it.key; ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f))) }
        val holding = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val armed = AtomicBoolean(true)
        // The first thing the opening asks of the library, before it holds the source. Whether the visit ending cancels it or the
        // check once it holds the source refuses it depends on which comes first.
        beforeLibrary = { if (armed.compareAndSet(true, false)) { holding.complete(Unit); go.await() } }

        sources.open(before.titles.single(), before.visit)
        val openingEnd = checkNotNull(sources.currentOpeningEnd)
        withTimeout(20_000) { holding.await() }
        endSignIn()
        go.complete(Unit)
        // Whether it was cancelled or refused, it asks nothing once it ended, and the visit after it may list before that.
        withTimeout(20_000) { openingEnd() }
        assertNull(listedAfter(before.visit).opened)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun retryOfAVisitThatIsOverListsNothing() = websiteTest {
        val source = setUp()
        server.titles = { _, _ -> throw SourceFailure(SourceProblem.Failed) }
        sources.browse(source.id)
        val failed = until { it.browsing?.let { browsing -> browsing.problem != null && !browsing.loading } == true }.browsing!!
        sources.browse(source.id)
        val next = until { it.browsing?.let { browsing -> browsing.visit != failed.visit && browsing.problem != null && !browsing.loading } == true }.browsing!!

        // The visit after also failed, and only its own retry asks again.
        sources.retry(failed.visit)
        val after = sources.state.value.browsing!!
        assertEquals(Triple(next.visit, false, next.problem), Triple(after.visit, after.loading, after.problem))
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.titles = { _, _ -> asked.complete(Unit); answer.await(); throw SourceFailure(SourceProblem.Failed) }
        try {
            sources.retry(next.visit)
            withTimeout(20_000) { asked.await() }
            assertTrue(sources.state.value.browsing!!.loading)
        } finally {
            answer.complete(Unit)
        }
    }

    @Test
    fun signInsThatEndBeforeThePersonReadTheNoticeAreToldTogether() = websiteTest {
        val first = setUp()
        val second = library.openDatabase().write {
            val stored = it.remote.source(first.id)!!
            it.remote.addSource(stored.configuration.copy(profile = SourceProfileId("second")), it.activation.record(packageName).active!!.let { active -> SourceOrigin(active.repositoryId!!, active.signer) }, stored.labels.copy(name = "Second"), setOf(site))
        }
        sources.setEnabled(SourceInstanceId("none"), true)
        notice()
        val names = until { it.sources.size == 2 }.sources.associate { it.id to it.name }
        signIn = { cookies }
        for (source in listOf(first.id, second)) {
            sources.signIn(source)
            until { state -> state.sources.single { it.id == source }.website!!.signedIn }
        }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(emptyList(), hasMore = false) }

        gateway.titles(first.id, SourceQuery.Popular, 1)
        until { it.notice == "Your sign-in to ${names.getValue(first.id)} ended." }
        gateway.titles(second, SourceQuery.Popular, 1)
        until { it.notice == "Your sign-ins to ${names.getValue(first.id)} and ${names.getValue(second)} ended." }
    }

    @Test
    fun nothingTheSourceKeptWhileItStartedAsTheSignInThatEndedIsListedInTheNextVisit() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        // As an extension that lists while it opens and keeps what it found, and whose site ends the sign-in in that answer.
        val kept = ConcurrentHashMap<SourceAccess, ListedTitles>()
        val ending = AtomicBoolean(true)
        // The visit that browsing begins, read before its sign-in ends, which replaces it with the next one.
        val begun = CompletableDeferred<Long>()
        runner.starting = { start ->
            val sites = start.access as SourceAccess.Sites
            kept[sites] = ListedTitles(listOf(ListedTitle(if (sites.session.header(site) != null) "/s/private" else "/s/public", "Title")), hasMore = false)
            if (ending.compareAndSet(true, false)) {
                withTimeout(20_000) { begun.await() }
                assertTrue(sites.renew(site, "session", null))
            }
        }
        server.titles = { _, _ -> kept.getValue(access) }
        val before = runner.started.size

        sources.browse(source.id)
        begun.complete(visit())
        assertEquals(listOf("/s/public"), listedAfter(begun.await()).titles.map(ListedTitle::key))
        assertTrue(runner.started.size - before >= 2)
        assertFalse(runner.started[before].alive)
    }

    @Test
    fun signInThatEndedWhileAnotherWasStoredIsNotSaidToHaveEndedOnceThatOneIs() = websiteTest {
        val source = setUp()
        signedIn(source)
        val before = access
        val storing = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); go.await() }
        signIn = { SiteCookies.signedIn(mapOf(site to "session=two")) }
        sources.signIn(source.id)
        withTimeout(20_000) { storing.await() }
        // The new sign-in is current once it is stored, and signing in then still ends the source as it ran before.
        val ending = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        runner.ending = { ending.complete(Unit); ended.await() }

        try {
            // That source answers meanwhile, and that ends the sign-in it ran as.
            assertTrue(before.renew(site, "session", null))
            until { it.notice == "Your sign-in to ${source.name} ended." }
            source { !it.website!!.signedIn }
            val signedInAgain = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { sources.state.first { it.sources.single().website!!.signedIn } }
            go.complete(Unit)
            withTimeout(20_000) { ending.await() }
            // Shown by what the sources published while signing in had not finished.
            assertNull(withTimeout(20_000) { signedInAgain.await() }.notice)
        } finally {
            go.complete(Unit)
            ended.complete(Unit)
        }
        source { it.website!!.signedIn }
        assertNull(sources.state.value.notice)
    }

    @Test
    fun noticeOfEndedSignInsThatWasDismissedIsNotShownAgainWhenOneOfThemSignsInAgain() = websiteTest {
        val first = setUp()
        val second = library.openDatabase().write {
            val stored = it.remote.source(first.id)!!
            it.remote.addSource(stored.configuration.copy(profile = SourceProfileId("second")), it.activation.record(packageName).active!!.let { active -> SourceOrigin(active.repositoryId!!, active.signer) }, stored.labels.copy(name = "Second"), setOf(site))
        }
        sources.setEnabled(SourceInstanceId("none"), true)
        notice()
        val names = until { it.sources.size == 2 }.sources.associate { it.id to it.name }
        signIn = { cookies }
        for (source in listOf(first.id, second)) {
            sources.signIn(source)
            until { state -> state.sources.single { it.id == source }.website!!.signedIn }
        }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(emptyList(), hasMore = false) }
        gateway.titles(first.id, SourceQuery.Popular, 1)
        gateway.titles(second, SourceQuery.Popular, 1)
        until { it.notice == "Your sign-ins to ${names.getValue(first.id)} and ${names.getValue(second)} ended." }
        sources.dismissNotice()

        // What comes of signing in again takes only a notice that is still shown.
        sources.signIn(first.id)
        until { state -> state.sources.single { it.id == first.id }.website!!.signedIn }
        assertNull(sources.state.value.notice)
    }

    @Test
    fun noticeOfEndedSignInsLeavesOutOneSignedInAgainSince() = websiteTest {
        val first = setUp()
        val second = library.openDatabase().write {
            val stored = it.remote.source(first.id)!!
            it.remote.addSource(stored.configuration.copy(profile = SourceProfileId("second")), it.activation.record(packageName).active!!.let { active -> SourceOrigin(active.repositoryId!!, active.signer) }, stored.labels.copy(name = "Second"), setOf(site))
        }
        sources.setEnabled(SourceInstanceId("none"), true)
        notice()
        val names = until { it.sources.size == 2 }.sources.associate { it.id to it.name }
        signIn = { cookies }
        for (source in listOf(first.id, second)) {
            sources.signIn(source)
            until { state -> state.sources.single { it.id == source }.website!!.signedIn }
        }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(emptyList(), hasMore = false) }
        gateway.titles(first.id, SourceQuery.Popular, 1)
        until { it.notice == "Your sign-in to ${names.getValue(first.id)} ended." }

        // Signed in again while the notice still names it, then the other one's sign-in ends.
        gateway.signIn(first.id, first.connection, cookies)
        gateway.titles(second, SourceQuery.Popular, 1)
        assertEquals("Your sign-in to ${names.getValue(second)} ended.", until { it.notice?.contains(names.getValue(second)) == true }.notice)
    }
}
