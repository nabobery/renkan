package app.renkan.source

import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionsState
import app.renkan.activation.PackageApproval
import app.renkan.activation.Standing
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.RepositoriesState
import app.renkan.discovery.SearchState
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestImages
import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkFixture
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

    private inner class Fixture(val root: Path) {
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

        /** Runs once the file of the active version was checked. */
        @Volatile var whenChecked: suspend () -> Unit = {}
        /** The sessions of the gateway the sources run through, which a restart ends. */
        private var sessions = SourceSessions(runner, scope)
        val gateway: SourceGateway = SourceGateway({ library.openDatabase() }, sessions, { ActivePackages { _, _ -> if (readable) code.also { whenChecked() } else throw IOException("unreadable") } }, secrets)
        private val reading = PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE)), DesktopPageImaging())
        val library: LibraryController = LibraryController(root.resolve("library.db").toString(), PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope, reading, gateway)
        @Volatile var signIn: suspend (List<SiteOrigin>) -> SiteCookies? = { null }
        val installed = MutableStateFlow(ExtensionsState(loaded = true))
        var sources = controller(gateway, secrets)
            private set

        private fun controller(gateway: SourceGateway, secrets: SourceSecrets) = SourceController(
            library::openDatabase, gateway, secrets, library, reading, MutableStateFlow(RepositoriesState()), installed, scope,
            siteSignIn = { _, sites -> signIn(sites) },
        )

        /** Starts the sources again with [secrets], as Renkan does when it starts, and with nothing read before. */
        suspend fun restart(secrets: SourceSecrets) {
            sources.close()
            sessions.end { true }
            sessions = SourceSessions(runner, scope)
            val gateway = SourceGateway({ library.openDatabase() }, sessions, { ActivePackages { _, _ -> if (readable) code.also { whenChecked() } else throw IOException("unreadable") } }, secrets)
            sources = controller(gateway, secrets)
        }

        val access: SourceAccess.Sites get() = runner.started.last().start.access as SourceAccess.Sites

        suspend fun until(condition: (SourcesState) -> Boolean): SourcesState = withTimeout(20_000) { sources.state.first(condition) }
        suspend fun listed(): Browsing = until { it.browsing?.let { browsing -> !browsing.loading && browsing.titles.isNotEmpty() } == true }.browsing!!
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

    private fun websiteTest(test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-websites").toRealPath()
        try {
            runBlocking {
                withTimeout(60_000) {
                    val fixture = Fixture(root)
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
        found { it.copy(standing = Standing.TurnedOff) }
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
        sources.retry()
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
            sources.open(ListedTitle("/s/1", "Title"))
            return until { it.browsing?.opened?.chapters != null }.browsing!!.opened!!.details.page.also { sources.open(null) }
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
        sources.open(ListedTitle("/s/1", "Title"))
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
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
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
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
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
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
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
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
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
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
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
        assertNull(sources.cover(source.id, "https://manga.example/1.png"))
        assertEquals(1, asked)
    }

    @Test
    fun sourceOfAWebsiteIsNamedWithItsLanguage() = websiteTest {
        val source = setUp()
        val language = library.openDatabase().read { it.remote.source(source.id) }!!.labels.language
        assertTrue(language.isNotEmpty())
        assertTrue(source.name.endsWith(" ($language)"), source.name)
        sources.open(ListedTitle("/s/1", "Title"))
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
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun coverShownWhileSignedInIsAskedForAgainOnceAnAnswerEndedTheSignIn() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        val asked = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        server.cover = {
            val signedIn = access.session.header(site) != null
            asked += signedIn
            if (signedIn) TestImages.png(30, 40) else TestImages.png(40, 30)
        }
        val first = assertNotNull(sources.cover(source.id, "https://manga.example/1.png"))
        assertEquals(30 to 40, first.width to first.height)

        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        until { it.browsing?.let { browsing -> !browsing.loading && browsing.titles.map(ListedTitle::key) == listOf("/s/2") } == true }
        val second = assertNotNull(sources.cover(source.id, "https://manga.example/1.png"))
        assertEquals(40 to 30, second.width to second.height)
        assertEquals(listOf(true, false), asked)
    }

    @Test
    fun coverAskedForWhileSignedInIsDroppedOnceAnAnswerEndedTheSignIn() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.cover = {
            asked.complete(Unit)
            answer.await()
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
        withTimeout(20_000) { asked.await() }

        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        answer.complete(Unit)
        assertNull(withTimeout(20_000) { cover.await() })
    }

    @Test
    fun coverAskedForOnceAnAnswerEndedTheSignInIsTheSignedOutOneAlsoBeforeThatIsStored() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        val asked = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        server.cover = {
            val signedIn = access.session.header(site) != null
            asked += signedIn
            if (signedIn) TestImages.png(30, 40) else TestImages.png(40, 30)
        }
        assertEquals(30 to 40, assertNotNull(sources.cover(source.id, "https://manga.example/1.png")).let { it.width to it.height })
        val round = sources.state.value.browsing!!.coverRound
        val forgetting = CompletableDeferred<Unit>()
        val forgotten = CompletableDeferred<Unit>()
        secrets.deleting = { forgetting.complete(Unit); forgotten.await() }

        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        withTimeout(20_000) { forgetting.await() }
        until { it.browsing?.let { browsing -> !browsing.loading && browsing.titles.map(ListedTitle::key) == listOf("/s/2") } == true }
        // The cookies are not forgotten on the device yet, and what is shown asks for its covers again.
        until { it.browsing?.let { browsing -> browsing.coverRound != round } == true }
        assertEquals(40 to 30, assertNotNull(sources.cover(source.id, "https://manga.example/1.png")).let { it.width to it.height })
        assertEquals(listOf(true, false), asked)
        forgotten.complete(Unit)
        source { !it.website!!.signedIn }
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
        listed()
        val round = sources.state.value.browsing!!.coverRound
        server.cover = {
            if (images !in access.origins) {
                access.requests.refused(images)
                throw SourceFailure(SourceProblem.OriginNotApproved, images.address)
            }
            TestImages.png(30, 40)
        }
        val cover = scope.async { sources.cover(second, "https://manga.example/1.png") }
        until { state -> images in state.sources.single { it.id == second }.website!!.asked }

        // The first website answers while the second one is shown, and that ends its sign-in.
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(emptyList(), hasMore = false) }
        gateway.titles(first.id, SourceQuery.Popular, 1)
        until { state -> !state.sources.single { it.id == first.id }.website!!.signedIn }
        sources.approveSite(second, images)
        assertNotNull(withTimeout(20_000) { cover.await() })
        assertEquals(round, sources.state.value.browsing!!.coverRound)
    }

    @Test
    fun coverOfAWebsiteBrowsedWhileItsSignInWasStoredIsAskedForAgainOnceAnAnswerEndsIt() = websiteTest {
        val source = setUp()
        server.titles = { _, page ->
            if (page == 2) access.renew(site, "session", null)
            ListedTitles(listOf(ListedTitle("/s/$page", "Title")), hasMore = page < 2)
        }
        val storing = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        secrets.keeping = { storing.complete(Unit); go.await() }
        signIn = { cookies }
        val before = gateway.coverGeneration(source.id)
        sources.signIn(source.id)
        withTimeout(20_000) { storing.await() }
        val during = gateway.coverGeneration(source.id)
        assertTrue(during > before, "a cover asked for once another account begins is not the one before's")
        sources.browse(source.id)
        go.complete(Unit)
        listed()
        source { it.website!!.signedIn }
        assertTrue(gateway.coverGeneration(source.id) > during, "nor one asked for while it began")
        until { it.browsing?.coverRound == gateway.coverGeneration(source.id) }
        val asked = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        server.cover = {
            val signedIn = access.session.header(site) != null
            asked += signedIn
            if (signedIn) TestImages.png(30, 40) else TestImages.png(40, 30)
        }
        assertEquals(30 to 40, assertNotNull(sources.cover(source.id, "https://manga.example/1.png")).let { it.width to it.height })
        val round = sources.state.value.browsing!!.coverRound

        // The next part's answer ends the sign-in.
        sources.more()
        until { it.browsing?.let { browsing -> !browsing.loading && browsing.titles.size == 2 } == true }
        until { it.browsing?.let { browsing -> browsing.coverRound != round } == true }
        assertEquals(40 to 30, assertNotNull(sources.cover(source.id, "https://manga.example/1.png")).let { it.width to it.height })
        assertEquals(listOf(true, false), asked)
    }

    @Test
    fun coverFoundBeforeAnAnswerEndedTheSignInIsNotShownAfterIt() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        server.cover = { TestImages.png(30, 40) }
        assertNotNull(sources.cover(source.id, "https://manga.example/1.png"))
        val found = CompletableDeferred<Unit>()
        val shown = CompletableDeferred<Unit>()
        sources.beforeCoverShown = { found.complete(Unit); shown.await() }
        // Kept from before, and held on its way back to whoever asked.
        val cover = scope.async { sources.cover(source.id, "https://manga.example/1.png") }
        withTimeout(20_000) { found.await() }
        val round = sources.state.value.browsing!!.coverRound

        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
        until { it.browsing?.let { browsing -> browsing.coverRound != round } == true }
        shown.complete(Unit)
        assertNull(withTimeout(20_000) { cover.await() })
    }

    @Test
    fun signInThatAnAnswerEndedIsNoLongerShownAlsoWhenItCannotBeForgotten() = websiteTest {
        val source = setUp()
        signIn = { cookies }
        sources.signIn(source.id)
        source { it.website!!.signedIn }
        sources.browse(source.id)
        listed()
        secrets.deleting = { throw IOException("broken") }
        server.titles = { _, _ -> access.renew(site, "session", null); ListedTitles(listOf(ListedTitle("/s/2", "Second")), hasMore = false) }
        sources.list(SourceQuery.Latest)
        source { !it.website!!.signedIn }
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
        sources.open(ListedTitle("/s/1", "Title"))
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
        sources.open(ListedTitle("/s/1", "Title"))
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
        sources.open(ListedTitle("/s/1", "Title"))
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
        sources.open(ListedTitle("/s/1", "Title"))
        until { it.browsing?.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        val chosen = assertNotNull(linked())

        sources.removeSite(source.id, site)

        assertNull(until { it.browsing?.opened?.link == null }.browsing!!.opened!!.link)
        assertNull(until { it.link == null }.link)
        chosen.agreement.awaitInvalidation()
    }
}
