package app.renkan.source

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionsState
import app.renkan.activation.PackageApproval
import app.renkan.activation.RuntimeStatus
import app.renkan.activation.Standing
import app.renkan.backup.CountingDispatcher
import app.renkan.backup.RestoreDriver
import app.renkan.backup.privateField
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.RepositoriesState
import app.renkan.discovery.PageStatus
import app.renkan.discovery.SearchState
import app.renkan.library.Agreement
import app.renkan.library.LibraryController
import app.renkan.library.RemoteLinks
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.SourceLink
import app.renkan.library.storage.SourceLinkCounts
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.SourceLinkRefusal
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.rawExecute
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.RealImages
import app.renkan.reader.RealImages.bandColor
import app.renkan.reader.RealImages.close
import app.renkan.reader.RealImages.colorAt
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.library.index.EncodedPngs
import app.renkan.library.index.TestImages
import app.renkan.library.index.TestWebps
import app.renkan.source.SourceFixture.KOMGA
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.listExtension
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** Sets up and browses scripted sources with the real gateway, library and database. */
class SourceControllerTest {
    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    /** Holds a link after it was admitted, until the test lets it go on to the write. */
    private class GatedLinks(val links: RemoteLinks) : RemoteLinks {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        override suspend fun <T> linkFrom(link: SourceLinkRequest, write: (LibraryWriter) -> T): T {
            entered.complete(Unit)
            gate.await()
            return links.linkFrom(link, write)
        }
    }

    /** A link held before its write, once a test asked for one. */
    private var gated: GatedLinks? = null

    private class Fixture(
        val root: Path,
        extensions: ExtensionsState,
        links: ((Fixture) -> RemoteLinks)?,
        driver: SQLiteDriver,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = ScriptedServer().apply {
            titles = { _, page -> ListedTitles(listOf(ListedTitle("/s/$page", "Title $page")), hasMore = page < 2) }
            chapters = { ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f), ListedChapter("/b/2", "Two", 2f))) }
            pages = { listOf(SourcePage(0, "/p", null)) }
            image = { TestImages.png(30, 40) }
        }
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        /** Runs whenever the gateway turns to the library. */
        @Volatile var beforeLibrary: suspend () -> Unit = {}
        @Volatile var code: ActiveCode? = SourceFixture.code()
        @Volatile var readable = true
        @Volatile var libraryFails = false

        /** Runs once the file of the active version was checked. */
        @Volatile var whenChecked: suspend () -> Unit = {}
        /** The sessions of the gateway the sources run through, which a restart ends. */
        private var sessions = SourceSessions(runner, scope)
        val gateway: SourceGateway = SourceGateway({ beforeLibrary(); library.openDatabase() }, sessions, { ActivePackages { _, _ -> code.also { whenChecked(); if (!readable) throw IOException("unreadable") } } }, secrets)
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        private val reading = PageReading(resources, DesktopPageImaging())
        val databasePath: String = root.resolve("library.db").toString()
        val library: LibraryController = LibraryController(
            databasePath, PackageFormat.Apk, PathDocuments(), NoPicker, NoGrants, scope,
            LocalChapterIndexer(), {}, reading, gateway, links = links?.invoke(this) ?: gateway,
            open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) },
        )
        val installed = MutableStateFlow(extensions)
        private val controllerScope = CoroutineScope(scope.coroutineContext + dispatcher)
        var sources = controller(gateway, secrets)
            private set

        private fun controller(gateway: SourceGateway, secrets: SourceSecrets) =
            SourceController({ if (libraryFails) error("closed") else library.openDatabase() }, gateway, secrets, library, reading, MutableStateFlow(RepositoriesState()), installed, controllerScope)

        /**
         * Starts the sources again with [secrets], as Renkan does when it starts, and with nothing read before. [starting]
         * runs the start of the new controller. Returns the new gateway.
         */
        suspend fun restart(secrets: SourceSecrets, starting: (() -> Unit) -> Unit = { it() }): SourceGateway {
            sources.close()
            sessions.end { true }
            sessions = SourceSessions(runner, scope)
            val gateway = SourceGateway({ beforeLibrary(); library.openDatabase() }, sessions, { ActivePackages { _, _ -> code.also { whenChecked(); if (!readable) throw IOException("unreadable") } } }, secrets)
            starting { sources = controller(gateway, secrets) }
            return gateway
        }

        /** Says that the extensions changed, as their controller does. */
        fun extensionsChanged() {
            installed.value = installed.value.let { it.copy(extensions = it.extensions + ExtensionStatus("changed${it.extensions.size}")) }
        }

        suspend fun approve(versionCode: Long = 1, address: String = "https://$KOMGA.example/index.pb") {
            library.openDatabase().write { it.approveExtension(versionCode = versionCode, address = address) }
            extensionsChanged()
        }

        suspend fun until(condition: (SourcesState) -> Boolean): SourcesState = withTimeout(20_000) { sources.state.first(condition) }
        suspend fun browsing(condition: (Browsing) -> Boolean): Browsing = until { it.browsing?.let(condition) == true }.browsing!!

        /** The visit shown now, or 0, which numbers none, when nothing is browsed. */
        fun visit(): Long = sources.state.value.browsing?.visit ?: 0L
        suspend fun found(condition: (SearchState<SearchedSource, ListedTitle>) -> Boolean) = withTimeout(20_000) { sources.found.first(condition) }
        suspend fun library(condition: (LibraryState) -> Boolean): LibraryState = withTimeout(20_000) { library.state.first { it.loaded && condition(it) } }

        /**
         * The link [edition] has now, or null when it has none. Read through the library's own
         * connection, since a second one opened while it writes finds the database locked.
         */
        suspend fun importedLink(edition: EditionId): SourceLink? =
            library.openDatabase().read { it.imports.importedLink(edition) }

        /**
         * A title from a backup that names [index]'s source, with the chapter the scripted source
         * lists. Returns its edition.
         */
        suspend fun seedImported(index: Int = 0, added: Boolean = false, seriesKey: String = "/s/1", chapters: List<String> = listOf("/b/1")): EditionId =
            SourceLinkFixture.restore(
                library.openDatabase(),
                listOf(
                    SourceLinkFixture.title(
                        seriesKey = seriesKey,
                        sourceKey = SourceFixture.sourceIds[index].value.toString(),
                        added = added,
                        chapters = chapters.map { SourceLinkFixture.chapter(it) },
                    ),
                ),
            ).getValue(seriesKey)

        suspend fun openMatch(): EditionId {
            setUp()
            val edition = seedImported()
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.matches?.isNotEmpty() == true }
            return edition
        }

        suspend fun startLibraryLink(): PendingSourceLink {
            val pending = PendingSourceLink(seedImported(), null, library { it.loaded }.listingVersion, Agreement())
            sources.linkToSource(pending)
            until { it.linkSourceSelection == LinkSourceSelection.Choosing }
            return pending
        }

        /** The imported title's edition, as the library stored it. */
        suspend fun importedEdition(seriesKey: String = "/s/1"): EditionId = library.openDatabase().read { reader ->
            reader.series().flatMap { s -> reader.editions(s.id) }.single { reader.imports.title(it.id)?.facts?.seriesKey == seriesKey }.id
        }

        /** Sets up the source number [index] and waits for what it lists. */
        suspend fun setUp(index: Int = 0): ConfiguredSource {
            if (until { it.loaded }.offers.isEmpty()) approve()
            val offers = until { it.offers.size == 2 }.offers
            sources.browse(null)
            sources.setUp(offers[index], " https://library.example/ ", " the-key ")
            val id = browsing { it.titles.isNotEmpty() && !it.loading }.source
            return until { state -> state.sources.any { it.id == id } }.sources.single { it.id == id }
        }
    }

    private fun sourcesTest(
        extensions: ExtensionsState = ExtensionsState(loaded = true),
        links: ((Fixture) -> RemoteLinks)? = null,
        driver: SQLiteDriver = BundledSQLiteDriver(),
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
        test: suspend Fixture.() -> Unit,
    ) {
        val root = Files.createTempDirectory("renkan-sources").toRealPath()
        try {
            runBlocking {
                withTimeout(60_000) {
                    val fixture = Fixture(root, extensions, links, driver, dispatcher)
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
    fun onlyASecureServerAndAUsableKeyAreAcceptedAndTheKeyStaysOutOfTheLibrary() = sourcesTest {
        approve()
        val offer = until { it.offers.isNotEmpty() }.offers[0]
        assertEquals(listOf("Komga", "Komga (2)"), sources.state.value.offers.map { it.name })
        for ((address, key) in listOf("komga" to "k", "http://library.example" to "k", "http://127.0.0.1:1" to "k", "https://user:pass@library.example" to "k", "https://library.example" to "a b")) {
            sources.setUp(offer, address, key)
            assertNotNull(until { it.notice != null }.notice)
            sources.dismissNotice()
        }
        assertEquals(emptyList(), library.openDatabase().read { it.remote.sources() })

        val source = setUp()
        assertEquals("https://library.example", source.server)
        assertEquals(SourceStanding.Ready, source.standing)
        assertEquals("the-key", secrets.key(source.id))
        assertFalse("the-key" in sources.state.value.toString())
        library.close()
        val stored = Files.list(root).use { files -> files.filter { it.fileName.toString().startsWith("library.db") }.toList() }
        assertTrue(stored.isNotEmpty() && stored.none { "the-key" in String(Files.readAllBytes(it), Charsets.ISO_8859_1) })
    }

    @Test
    fun sourceIsSetUpOncePerServerAndOthersOfTheExtensionSeparately() = sourcesTest {
        val first = setUp()
        sources.setUp(sources.state.value.offers[0], "https://LIBRARY.example:443", "other")
        assertTrue("already set up" in until { it.notice != null }.notice!!)
        assertEquals("the-key", secrets.key(first.id))
        val second = setUp(1)
        assertEquals(listOf(first.id, second.id), until { it.sources.size == 2 }.sources.map { it.id })
    }

    @Test
    fun unsupportedStartupIsDistinctFromAnUnsupportedOperation() = sourcesTest {
        val source = setUp()
        browsing { it.offers != null }
        server.titles = { _, _ -> throw SourceFailure(SourceProblem.Unsupported, "private") }
        sources.list(SourceQuery.Latest)
        withTimeout(3_000) {
            assertEquals(SourceProblem.Unsupported, browsing { !it.loading }.problem)
            assertEquals(SourceStanding.Ready, sources.state.value.sources.single().standing)
            runner.started.single().crashed = true
            runner.starting = { throw SourceFailure(SourceProblem.Unsupported, "private startup") }
            sources.browse(source.id)
            val failed = browsing { !it.loading && it.offersProblem != null }
            assertEquals(SourceProblem.HostUnsupported, failed.problem)
            assertEquals(SourceProblem.HostUnsupported, failed.offersProblem)
            assertFalse("private" in failed.toString())
        }
    }

    @Test
    fun aSearchDeadlineIsRetriedOnlyOnRequest() = sourcesTest {
        setUp()
        val original = server.titles
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.titles = { _, _ ->
            entered.complete(Unit)
            release.await()
            throw SourceFailure(SourceProblem.TimedOut, "private")
        }
        sources.search("seed")
        withTimeout(3_000) {
            entered.await()
            server.titles = original
            release.complete(Unit)
            val result = found { it.sources.singleOrNull()?.status == PageStatus.TimedOut }.sources.single()
            sources.resumeSearch()
            assertEquals(PageStatus.TimedOut, sources.found.value.sources.single().status)
            sources.retrySearch(result.source)
            assertEquals(1, found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single().pages)
        }
    }

    @Test
    fun cancelledCallsSettleQuietlyAndDoNotReplaceTheList() = sourcesTest {
        setUp()
        val first = browsing { it.offers != null }
        val entered = CompletableDeferred<Unit>()
        val cancel = CompletableDeferred<Unit>()
        server.titles = { _, _ ->
            entered.complete(Unit)
            cancel.await()
            throw CancellationException("private")
        }
        sources.more()
        withTimeout(3_000) {
            entered.await()
            cancel.complete(Unit)
            val stopped = browsing { !it.loading }
            assertEquals(SourceProblem.Cancelled, stopped.problem)
            assertEquals(first.titles, stopped.titles)
            server.abilities = { throw CancellationException() }
            sources.loadFilters()
            assertEquals(first.offers, browsing { it.offersProblem == SourceProblem.Cancelled }.offers)
            server.chapters = { throw CancellationException() }
            sources.open(first.titles.single(), visit())
            assertEquals(SourceProblem.Cancelled, browsing { it.opened?.loading == false }.opened?.problem)
            assertNull(sources.state.value.notice)
        }
    }

    @Test
    fun aDeadlineInTheSourceSettlesTheCurrentListAndCanBeRetried() = sourcesTest {
        setUp()
        val original = server.titles
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.titles = { _, _ ->
            entered.complete(Unit)
            release.await()
            withTimeout(1L) { awaitCancellation() }
        }
        sources.more()
        withTimeout(3_000) {
            entered.await()
            server.titles = original
            release.complete(Unit)
            val timedOut = browsing { !it.loading }
            assertEquals(SourceProblem.TimedOut, timedOut.problem)
            assertEquals(1, timedOut.titles.size)
            sources.retry(visit())
            assertNull(browsing { it.titles.size == 2 }.problem)
        }
    }

    @Test
    fun listGrowsByPartsAndRetryAsksForTheOneThatFailed() = sourcesTest {
        setUp()
        val answer = server.titles
        server.titles = { _, _ -> throw SourceFailure(SourceProblem.TimedOut) }
        sources.more()
        val failed = browsing { it.problem != null }
        assertEquals(listOf("Title 1"), failed.titles.map { it.title })
        server.titles = answer
        sources.retry(visit())
        val whole = browsing { it.titles.size == 2 }
        assertFalse(whole.hasMore)
        sources.more()
        assertFalse(sources.state.value.browsing!!.loading)

        server.titles = { query, _ -> ListedTitles(listOf(ListedTitle("/f", (query as SourceQuery.Search).text)), false) }
        sources.list(SourceQuery.Search("found"))
        assertEquals(listOf("found"), browsing { !it.loading && it.query is SourceQuery.Search }.titles.map { it.title })
    }

    @Test
    fun answerToAQueryThePersonLeftIsNotShown() = sourcesTest {
        setUp()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        server.titles = { query, _ ->
            if (query == SourceQuery.Latest) {
                asked.complete(Unit)
                withContext(NonCancellable) { answer.await() }
                answered.complete(Unit)
            }
            ListedTitles(listOf(ListedTitle("/q", query.toString())), false)
        }
        sources.list(SourceQuery.Latest)
        withTimeout(20_000) { asked.await() }
        sources.list(SourceQuery.Popular)
        answer.complete(Unit)
        withTimeout(20_000) { answered.await() }
        assertEquals(listOf("Popular"), browsing { !it.loading }.titles.map { it.title })
    }

    @Test
    fun titleIsReadWithoutBeingAddedThenAddedAndAnotherOfTheNameOnlyWhenChosen() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        assertEquals(listOf("One", "Two"), browsing { it.opened?.chapters != null }.opened!!.chapters!!.map { it.name })
        sources.read("/b/2")
        val reader = withTimeout(20_000) { library.reader.filterNotNull().first() }
        assertEquals("Two", reader.title)
        library.closeChapter()
        assertEquals(emptyList(), library.state.value.editions)
        sources.add()
        assertEquals(reader.chapterId, library { it.editions.isNotEmpty() }.editions.single().chapters[1].id)
        assertEquals("Added “Title 1” to your library.", library { it.notice != null }.notice)

        setUp(1)
        sources.open(ListedTitle("/s/1", "title  1"), visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        browsing { it.opened?.asksSameTitle == true }
        assertEquals(1, library.openDatabase().read { it.series() }.size)
        sources.declineSameTitle()
        assertFalse(browsing { it.opened?.asksSameTitle == false }.opened!!.added)
        sources.add(allowSameTitle = true)
        browsing { it.opened?.added == true }
        assertEquals(2, library { it.editions.size == 2 }.editions.size)
    }

    @Test
    fun aTitleKeptSeparatelyIsRefusedInWordsThatNameNothing() = sourcesTest {
        val source = setUp()
        library { true }
        rawExecute(
            databasePath,
            "INSERT INTO import_collection (id, format) VALUES ('c', 'android')",
            "INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7')",
            "INSERT INTO series (id, title) VALUES ('s-kept', 'Title 1')",
            "INSERT INTO edition (id, series_id) VALUES ('e-kept', 's-kept')",
            "INSERT INTO chapter (id, edition_id, number) VALUES ('ch-kept', 'e-kept', '1')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e-kept', 'c', '7', '/s/1', 0)",
            "INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added) VALUES ('e-kept', '${source.id.value}', '/s/1', NULL, 0, 0)",
        )
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.chapters != null }

        sources.add()
        val refused = until { it.notice != null }

        assertEquals("This title is kept separately in your library, so it wasn't added. Use Add to library or Restore where it shows.", refused.notice)
        assertFalse("Title 1" in refused.notice.orEmpty())
        assertTrue(library { it.loaded }.editions.isEmpty())
        assertEquals(emptyList(), library.openDatabase().read { it.remote.editionsTitled("Title 1") })
    }

    @Test
    fun searchAsksEachSourceInTurnAndOneThatFailsHidesNoOther() = sourcesTest {
        val first = setUp()
        val second = setUp(1)
        val asked = sources.state.value.offers[1].sourceId
        var failing = true
        server.titles = { query, page ->
            if (failing && runner.started.last().start.sourceId == asked) throw SourceFailure(SourceProblem.ServerFailed)
            ListedTitles(listOf(ListedTitle("/f/$page", "${(query as SourceQuery.Search).text} $page")), hasMore = page < 2)
        }
        sources.search("  seed ")
        val state = found { state -> state.sources.size == 2 && state.sources.none { it.status is PageStatus.Loading } }
        assertEquals("seed", state.query)
        assertEquals(listOf("seed 1"), state.sources[0].entries.map { it.title })
        assertEquals(PageStatus.More, state.sources[0].status)
        assertEquals(SourceProblem.ServerFailed, assertIs<PageStatus.Failed>(state.sources[1].status).cause.sourceProblem())

        sources.searchMore(state.sources[0].source)
        assertEquals(listOf("seed 1", "seed 2"), found { it.sources.getOrNull(0)?.status == PageStatus.Complete }.sources[0].entries.map { it.title })
        failing = false
        sources.retrySearch(state.sources[1].source)
        assertEquals(second.id, found { it.sources.getOrNull(1)?.status == PageStatus.More }.sources[1].source.id)
        assertEquals(first.id, state.sources[0].source.id)
        assertEquals(emptyList(), library.openDatabase().read { it.series() })
        sources.search(" ")
        assertEquals("", sources.found.value.query)
    }

    @Test
    fun titleFoundIsOpenedInItsOwnSourceAndTheSearchWaitsMeanwhile() = sourcesTest {
        setUp()
        setUp(1)
        sources.browse(null)
        val asked = CompletableDeferred<Unit>()
        // Either source can have the first turn.
        val turns = AtomicInteger()
        server.titles = { _, _ ->
            if (turns.incrementAndGet() == 2) {
                asked.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            ListedTitles(listOf(ListedTitle("/s/1", "Seed")), hasMore = false)
        }
        sources.search("seed")
        withTimeout(20_000) { asked.await() }
        // The other source can be asked before what the first one found is shown.
        val (done, waiting) = found { state -> state.sources.any { it.status == PageStatus.Complete } }.sources.partition { it.status == PageStatus.Complete }
        val found = done.single()

        sources.openFound(found.source, found.entries.single())
        val opened = browsing { it.opened?.chapters != null }
        assertEquals(found.source.id, opened.source)
        assertTrue(opened.titleOnly)
        assertEquals(PageStatus.Stopped, sources.found.value.of(waiting.single().source)?.status)

        server.titles = { _, _ -> ListedTitles(emptyList(), hasMore = false) }
        sources.open(null, visit())
        assertNull(sources.state.value.browsing)
        assertEquals(listOf("Seed"), found { it.of(waiting.single().source)?.status == PageStatus.Complete }.of(found.source)?.entries?.map { it.title })
    }

    @Test
    fun resultsLeaveWithTheirSourceAndAnOldOneIsNotOpened() = sourcesTest {
        val source = setUp()
        sources.browse(null)
        sources.search("seed")
        val found = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        sources.setEnabled(source.id, false)
        assertEquals(emptyList(), found { it.sources.isEmpty() }.sources)
        sources.openFound(found.source, found.entries.single())
        assertNull(sources.state.value.browsing)
        assertNotNull(sources.state.value.notice)

        sources.search("seed")
        assertEquals(emptyList(), sources.found.value.sources)
    }

    @Test
    fun linkIsLookedUpOnlyInTheSourcesOfItsServer() = sourcesTest {
        setUp()
        setUp(1)
        sources.setUp(sources.state.value.offers[0], "https://other.example", "other")
        until { it.sources.size == 3 && it.browsing?.loading == false }
        server.titles = { _, _ -> error("A link is no search.") }
        server.chapters = { title ->
            if (title.key != "https://library.example/api/v1/series/0AB1") throw SourceFailure(SourceProblem.NotFound)
            ListedChapters("Linked", emptyList())
        }
        sources.search("Look: https://library.example/series/0AB1?page=2#top")
        val found = found { state -> state.sources.size == 2 && state.sources.all { it.status == PageStatus.Complete } }
        assertEquals(setOf(ListedTitle("https://library.example/api/v1/series/0AB1", "Linked")), found.sources.flatMap { it.entries }.toSet())

        sources.search("https://library.example/series/0GONE")
        assertEquals(SourceProblem.NotFound, assertIs<PageStatus.Failed>(found { state -> state.sources.size == 2 && state.sources.all { it.status is PageStatus.Failed } }.sources[0].status).cause.sourceProblem())
        for (elsewhere in listOf("https://nowhere.example/series/0AB1", "https://library.example/book/0AB1", "https://library.example.evil.example/series/0AB1")) {
            sources.search(elsewhere)
            assertEquals(SearchState(elsewhere), sources.found.value)
        }
    }

    @Test
    fun filtersAreSentWithTheSearchAndASavedSearchBringsThemBack() = sourcesTest {
        val offered = SourceAbilities(latest = false, listOf(SourceFilter.Toggle("Read", false)))
        server.abilities = { offered }
        val first = setUp()
        assertEquals(offered, browsing { it.offers != null }.offers)
        val asked = java.util.concurrent.LinkedBlockingQueue<SourceQuery>()
        server.titles = { query, _ -> asked += query; ListedTitles(listOf(ListedTitle("/1", "Title 1")), false) }
        val narrowed = SourceQuery.Search("seed", listOf(FilterChoice(listOf(FilterStep("Read")), FilterValue.Toggle(true))))
        sources.choose(narrowed.filters)
        sources.list(SourceQuery.Search("seed", sources.state.value.browsing!!.filters))
        browsing { !it.loading }
        assertEquals(listOf<SourceQuery>(narrowed), asked.toList())
        assertEquals(offered, sources.state.value.browsing!!.offers)
        sources.saveSearch(" Mine ")
        val saved = browsing { it.saved.isNotEmpty() }.saved.single()
        assertEquals("Mine" to narrowed, saved.name to saved.query)

        setUp(1)
        assertEquals(emptyList(), browsing { it.offers != null }.saved)
        assertEquals(emptyList(), sources.state.value.browsing!!.filters)
        sources.browse(first.id)
        assertEquals(listOf(saved), browsing { it.saved.isNotEmpty() && !it.loading }.saved)
        sources.list(saved.query)
        assertEquals(narrowed.filters, browsing { !it.loading && it.query == narrowed }.filters)
        sources.deleteSearch(saved)
        browsing { it.saved.isEmpty() }
        assertEquals(emptyList(), library.openDatabase().read { it.remote.savedSearches(first.id) })
    }

    @Test
    fun filtersThatFailedToLoadCanBeAskedForAgainWhileTitlesAreListed() = sourcesTest {
        server.abilities = { throw SourceFailure(SourceProblem.Unsupported) }
        setUp()
        assertEquals(listOf("Title 1"), browsing { it.offersProblem == SourceProblem.Unsupported }.titles.map { it.title })
        server.abilities = { SourceAbilities(true, emptyList()) }
        sources.loadFilters()
        assertNull(browsing { it.offers != null }.offersProblem)
    }

    @Test
    fun detailsAreShownWithoutALinkOutsideTheServer() = sourcesTest {
        setUp()
        suspend fun shown(page: String): TitleDetails {
            server.chapters = { ListedChapters("T", emptyList(), TitleDetails(author = "Writer", page = page)) }
            sources.open(ListedTitle(page, "T"), visit())
            return browsing { it.opened?.chapters != null && it.opened?.title?.key == page }.opened!!.details
        }
        assertEquals(TitleDetails(author = "Writer", page = "https://library.example/series/1?x=1"), shown("https://library.example/series/1?x=1"))
        for (outside in listOf("https://library.example.evil.example/1", "https://evil.example", "javascript:alert(1)", "http://library.example/1", "https://library.example@evil.example/", "https://library.example\\@evil.example/", " https://library.example/1", "https://library.example/a/../1", "https://library.example/1?a\nb")) {
            assertEquals(TitleDetails(author = "Writer"), shown(outside), outside)
        }
    }

    @Test
    fun openedTitleSaysWhetherThisSourcesEditionIsInTheLibrary() = sourcesTest {
        val first = setUp()
        suspend fun inLibrary(): Boolean {
            sources.open(null, visit())
            sources.open(sources.state.value.browsing!!.titles.single(), visit())
            return browsing { it.opened?.chapters != null }.opened!!.added
        }
        assertFalse(inLibrary())
        sources.read(browsing { it.opened?.chapters != null }.opened!!.chapters!!.first().key)
        withTimeout(20_000) { library.reader.filterNotNull().first() }
        library.closeChapter()
        assertFalse(inLibrary())
        sources.add()
        browsing { it.opened?.added == true }
        assertTrue(inLibrary())
        setUp(1)
        assertFalse(inLibrary())
        val edition = library { it.editions.isNotEmpty() }.editions.single().id
        library.openDatabase().write { it.removeEdition(edition, kotlin.time.Clock.System.now()) }
        sources.browse(first.id)
        browsing { it.titles.isNotEmpty() && !it.loading }
        assertFalse(inLibrary())
    }

    @Test
    fun coverIsCheckedDecodedSmallAndKeptWithoutHoldingTheReadersBudgets() = sourcesTest {
        val source = setUp()
        val asked = java.util.concurrent.atomic.AtomicInteger()
        server.cover = { address -> asked.incrementAndGet();
            when (address) {
                "/broken" -> ByteArray(50) { 1 }
                // Decoding this one holds all of it, which is more than the reader allows itself.
                "/interlaced" -> EncodedPngs.png(6000, 6000, EncodedPngs.zlib(EncodedPngs.interlacedRows(6000, 6000, 8)), depth = 8, colorType = 0, interlace = 1)
                "/webp" -> RealImages.stripedWebp(1000, 1500, band = 1500, first = 3)
                "/short" -> RealImages.shortened(RealImages.stripedWebp(1000, 1500, band = 100), kept = 0.6)
                // All of its pixels, for the platform's decoder and for its lossless data, are more than the reader allows itself.
                "/lossless" -> TestWebps.solid(3000, 6000, -1)
                else -> TestImages.png(1000, 1500)
            }
        }
        val cover = assertNotNull(sources.cover(source.id, "/1", visit = visit()))
        assertEquals(250 to 375, cover.width to cover.height)
        assertTrue(cover === sources.cover(source.id, "/1", visit = visit()))
        assertEquals(1, asked.get())
        assertNull(sources.cover(source.id, "/broken", visit = visit()))
        assertNull(sources.cover(source.id, "/interlaced", visit = visit()))
        val webp = assertNotNull(sources.cover(source.id, "/webp", visit = visit()))
        assertEquals(250 to 375, webp.width to webp.height)
        assertTrue(close(bandColor(3), webp.colorAt(125, 300)))
        assertNull(sources.cover(source.id, "/short", visit = visit()))
        assertNull(sources.cover(source.id, "/lossless", visit = visit()))
        assertEquals(listOf(0L, 0L, 0L), listOf(resources.decoders, resources.inputBytes, resources.tileBytes).map { it.inUse })
        assertEquals(emptyList(), Files.list(root.resolve("pages")).use { it.toList() })

        sources.setEnabled(source.id, false)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }
        assertNull(sources.cover(source.id, "/1", visit = visit()))
    }

    @Test
    fun settingUpASourceLeavesTheOneOpenedMeanwhileOnScreen() = sourcesTest {
        val first = setUp()
        val other = sources.state.value.offers[1]
        sources.setUp(other, "https://library.example", "the-key")
        until { it.sources.size == 2 }
        kotlinx.coroutines.delay(300)
        assertEquals(first.id, sources.state.value.browsing?.source)
    }

    @Test
    fun settingUpASourceLeavesTheSearchOnScreen() = sourcesTest {
        setUp()
        sources.browse(null)
        sources.resumeSearch()
        sources.setUp(sources.state.value.offers[1], "https://library.example", "the-key")
        until { it.sources.size == 2 }
        kotlinx.coroutines.delay(300)
        assertNull(sources.state.value.browsing)
    }

    @Test
    fun anotherKeyLeavesNothingTheOneBeforeFound() = sourcesTest {
        val source = setUp()
        sources.browse(null)
        sources.search("title")
        val before = found { it.sources.singleOrNull()?.entries?.isNotEmpty() == true }.sources.single()
        sources.changeKey(source.id, "another-key")
        found { it.sources.isEmpty() && it.query.isEmpty() }
        assertNull(sources.state.value.browsing)
        // A click on what the screen still shows for a moment.
        sources.openFound(before.source, before.entries.first())
        assertNull(sources.state.value.browsing)
    }

    @Test
    fun coverOfATitleFoundAfterAnotherKeyIsAskedForWithIt() = sourcesTest {
        val source = setUp()
        val asked = CopyOnWriteArrayList<String>()
        server.cover = {
            val key = runner.started.last().start.access.secret
            asked += "$it $key"
            if (key == "the-key") TestImages.png(30, 40) else TestImages.png(40, 30)
        }
        sources.browse(null)
        sources.search("title")
        val before = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        sources.openFound(before.source, before.entries.first())
        browsing { it.opened?.loading == false }
        val first = assertNotNull(sources.cover(source.id, "/cover", visit = visit()))
        assertEquals(30 to 40, first.width to first.height)
        // Back to what was found, then to the list of sources.
        sources.open(null, visit())
        until { it.browsing == null }
        sources.pauseSearch()

        sources.changeKey(source.id, "another-key")
        found { it.sources.isEmpty() && it.query.isEmpty() }
        // The search waits for the new key to be kept before it asks.
        sources.search("title")
        val after = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        sources.openFound(after.source, after.entries.first())
        browsing { it.opened?.loading == false }
        val second = assertNotNull(sources.cover(source.id, "/cover", visit = visit()))
        assertEquals(40 to 30, second.width to second.height)
        assertEquals(listOf("/cover the-key", "/cover another-key"), asked)
    }

    @Test
    fun nothingAnEarlierKeyFoundIsAskedForOnceAnotherIsBeingKept() {
        // Held before the new key is stored, then stored or refused, and held once stored while the source still runs with the one before.
        for ((stored, fails) in listOf(false to false, false to true, true to false)) sourcesTest {
            val source = setUp()
            val asked = CopyOnWriteArrayList<String>()
            server.titles = { query, page ->
                asked += "${(query as SourceQuery.Search).text} $page"
                ListedTitles(listOf(ListedTitle("/${query.text}", query.text)), hasMore = true)
            }
            server.chapters = { asked += it.key; ListedChapters(it.title, emptyList()) }
            server.cover = { asked += it; TestImages.png(30, 40) }
            sources.browse(null)
            sources.search("before")
            val before = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
            asked.clear()
            val changing = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            val barrier: suspend () -> Unit = { changing.complete(Unit); go.await(); if (fails) throw IOException("full") }
            if (stored) secrets.keptOne = barrier else secrets.keeping = barrier

            sources.changeKey(source.id, "another-key")
            withTimeout(20_000) { changing.await() }
            sources.openFound(before.source, before.entries.single())
            sources.searchMore(before.source)
            sources.retrySearch(before.source)
            assertNull(sources.cover(source.id, "/cover", visit = visit()))
            assertNull(sources.state.value.browsing)
            assertEquals("", sources.found.value.query)

            // What the person asks for meanwhile waits for the key.
            sources.search("after")
            kotlinx.coroutines.delay(300)
            assertEquals(emptyList(), asked)
            assertIs<PageStatus.Loading>(sources.found.value.sources.single().status)
            go.complete(Unit)
            val after = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
            assertEquals(listOf("after"), after.entries.map { it.title })
            assertEquals(if (fails) "the-key" else "another-key", runner.started.last().start.access.secret)
            sources.openFound(before.source, before.entries.single())
            assertNull(sources.state.value.browsing)
            sources.openFound(after.source, after.entries.single())
            browsing { it.opened?.loading == false }
            assertEquals(listOf("after 1", "/after"), asked)
            assertEquals(source.connection, sources.state.value.sources.single().connection)
        }
    }

    @Test
    fun workThatWaitsItsTurnIsDroppedWithTheKeyItWasAskedUnder() = sourcesTest {
        val source = setUp()
        val asked = CopyOnWriteArrayList<String>()
        val both = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        server.cover = {
            asked += it
            if (asked.size == 2) both.complete(Unit)
            withContext(NonCancellable) { go.await() }
            TestImages.png(30, 40)
        }
        val first = List(2) { scope.async { sources.cover(source.id, "/$it", visit = visit()) } }
        withTimeout(20_000) { both.await() }
        // Accepted once this returns, with no turn left for it.
        val waiting = scope.async(start = CoroutineStart.UNDISPATCHED) { sources.cover(source.id, "/waiting", visit = visit()) }
        assertFalse(waiting.isCompleted)
        sources.changeKey(source.id, "another-key")
        go.complete(Unit)
        withTimeout(20_000) { (first + waiting).forEach { assertNull(it.await()) } }
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() && !it.loading }
        assertEquals(setOf("/0", "/1"), asked.toSet())
        assertEquals("another-key", runner.started.last().start.access.secret)
    }

    @Test
    fun requestHeldUpBeforeItReachedTheSourceIsNotMadeUnderTheNewKey() {
        // The open's own job, the one new job that opening a title dispatches on the caller's thread.
        val dispatched: MutableSet<Job> = ConcurrentHashMap.newKeySet()
        val opener = AtomicReference<Thread?>()
        val opening = AtomicReference<Job?>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                context[Job]?.let { job -> if (dispatched.add(job) && opener.get() === Thread.currentThread()) opening.set(job) }
                Dispatchers.Default.dispatch(context, block)
            }
        }
        sourcesTest(dispatcher = dispatcher) {
            val source = setUp()
            val asked = CopyOnWriteArrayList<String>()
            server.chapters = { asked += it.key; ListedChapters(it.title, emptyList()) }
            val heldUp = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            // What setting up left running turns to the library too, so only the open is held.
            beforeLibrary = {
                if (currentCoroutineContext()[Job] === opening.get() && heldUp.complete(Unit)) withContext(NonCancellable) { go.await() }
            }
            opener.set(Thread.currentThread())
            sources.open(ListedTitle("/old", "Old"), visit())
            opener.set(null)
            withTimeout(20_000) { heldUp.await() }
            sources.changeKey(source.id, "another-key")
            withTimeout(20_000) { while (secrets.key(source.id) != "another-key") kotlinx.coroutines.yield() }
            go.complete(Unit)
            // Whatever became of it, before browsing again could end it.
            withTimeout(20_000) { checkNotNull(opening.get()).join() }
            sources.browse(source.id)
            browsing { it.titles.isNotEmpty() && !it.loading }
            assertEquals(emptyList(), asked)
        }
    }

    @Test
    fun keyThatCannotBeKeptLeavesTheOneBeforeAndASearchThatWorks() = sourcesTest {
        val source = setUp()
        sources.browse(null)
        secrets.keeping = { throw IOException("full") }
        sources.changeKey(source.id, "another-key")
        sources.search("title")
        assertEquals("Title 1", found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single().entries.single().title)
        assertEquals("The change couldn't be saved. Try again.", until { it.notice != null }.notice)
        assertEquals("the-key", runner.started.last().start.access.secret)
        assertEquals(source, until { !it.loaded || it.sources.isNotEmpty() }.sources.single())
        secrets.keeping = {}
        sources.changeKey(source.id, "another-key")
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() && !it.loading }
        assertEquals("another-key", runner.started.last().start.access.secret)
    }

    @Test
    fun resultIsNeitherOpenedNorContinuedOverAnotherConnection() = sourcesTest {
        val source = setUp()
        server.titles = { _, page -> ListedTitles(listOf(ListedTitle("/$page", "Title $page")), hasMore = true) }
        sources.browse(null)
        sources.search("title")
        val found = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        // Nothing tells the controller, as in the moment before it hears of the change.
        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false); it.remote.setSourceEnabled(source.id, true) }
        sources.searchMore(found.source)
        val failed = found { it.sources.singleOrNull()?.status is PageStatus.Failed }.sources.single()
        assertEquals(SourceProblem.Unavailable, (failed.status as PageStatus.Failed).cause.sourceProblem())
        sources.openFound(found.source, found.entries.single())
        assertEquals(SourceProblem.Unavailable, browsing { it.opened?.loading == false }.opened!!.problem)
        server.cover = { TestImages.png(30, 40) }
        val opened = visit()
        assertNull(sources.cover(source.id, "/1", visit = opened))
        extensionsChanged()
        until { it.sources.singleOrNull()?.let { only -> only.connection != found.source.connection } == true }
        // The visit was over the connection before, and only one over this connection asks for covers.
        assertNull(sources.cover(source.id, "/1", visit = opened))
        sources.browse(source.id)
        val again = browsing { it.visit != opened && it.titles.isNotEmpty() && !it.loading }
        assertEquals(sources.state.value.sources.single().connection, again.connection)
        assertNotNull(sources.cover(source.id, "/1", visit = again.visit))
        assertNull(sources.cover(source.id, "/1", from = found.source.connection, visit = again.visit))
    }

    @Test
    fun listIsNeitherContinuedNorOpenedOverAnotherConnectionUntilItsSourceIsBrowsedAgain() = sourcesTest {
        val source = setUp()
        browsing { it.offers != null }
        val asked = CopyOnWriteArrayList<String>()
        server.titles = { _, page -> asked += "titles $page"; ListedTitles(listOf(ListedTitle("/$page", "Title $page")), hasMore = true) }
        server.chapters = { asked += "chapters"; ListedChapters(it.title, emptyList()) }
        server.abilities = { asked += "abilities"; SourceAbilities(latest = true, filters = emptyList()) }
        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false); it.remote.setSourceEnabled(source.id, true) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.let { only -> only.connection != source.connection } == true }

        sources.more()
        val listed = browsing { it.problem != null }
        assertEquals(SourceProblem.Unavailable, listed.problem)
        sources.open(listed.titles.single(), visit())
        assertEquals(SourceProblem.Unavailable, browsing { it.opened?.loading == false }.opened!!.problem)
        sources.open(null, visit())
        sources.loadFilters()
        assertEquals(SourceProblem.Unavailable, browsing { it.offersProblem != null }.offersProblem)
        assertEquals(emptyList(), asked)

        sources.browse(null)
        sources.browse(source.id)
        assertEquals(listOf("Title 1"), browsing { it.titles.isNotEmpty() }.titles.map { it.title })
    }

    @Test
    fun partThatOnlyRepeatsTitlesEndsTheList() = sourcesTest {
        server.titles = { _, _ -> ListedTitles(listOf(ListedTitle("/1", "Title 1")), hasMore = true) }
        setUp()
        sources.more()
        assertEquals(1, browsing { !it.hasMore && !it.loading }.titles.size)
    }

    @Test
    fun coverThatComesAfterItsSourceWasTurnedOffIsDropped() = sourcesTest {
        val source = setUp()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.cover = { asked.complete(Unit); withContext(NonCancellable) { answer.await() }; TestImages.png(30, 40) }
        val cover = scope.async { sources.cover(source.id, "/1", visit = visit()) }
        withTimeout(20_000) { asked.await() }
        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false) }
        answer.complete(Unit)
        assertNull(withTimeout(20_000) { cover.await() })
    }

    @Test
    fun titleLeftWhileItIsAddedStillAppearsInTheLibrary() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.chapters != null }
        val adding = CompletableDeferred<Unit>()
        val left = CompletableDeferred<Unit>()
        beforeLibrary = {
            adding.complete(Unit)
            left.await()
        }
        sources.add()
        withTimeout(20_000) { adding.await() }
        sources.open(null, visit())
        left.complete(Unit)
        assertEquals("Title 1", library { it.editions.isNotEmpty() }.editions.single().seriesTitle)
        assertNull(sources.state.value.browsing!!.opened)
    }

    @Test
    fun checkForNewChaptersSaysWhatItFoundOrWhyNot() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        val edition = library { it.editions.isNotEmpty() }.editions.single().id
        val before = server.chapters
        server.chapters = { title -> before(title).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "Three", 3f)) } }
        sources.refresh(edition)
        assertEquals(3, library { it.notice == "“Title 1” has 1 new chapter." }.editions.single().chapters.size)
        server.chapters = { throw SourceFailure(SourceProblem.Unreachable) }
        // The check before ends just after it said so.
        withTimeout(20_000) {
            while (library.state.value.notice?.contains("wasn't checked") != true) {
                sources.refresh(edition)
                kotlinx.coroutines.delay(10)
            }
        }
        assertEquals(3, library.state.value.editions.single().chapters.size)
    }

    @Test
    fun aCheckWhoseSourceCallIsCancelledSaysItWasNotChecked() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        val edition = library { it.editions.isNotEmpty() }.editions.single().id
        server.chapters = { throw CancellationException("The source's own call was cancelled.") }
        sources.refresh(edition)
        val checked = withTimeout(5_000) { library.state.first { "wasn't checked" in it.notice.orEmpty() } }
        assertEquals("“Title 1” wasn't checked. ${SourceProblem.Cancelled.explanation()}", checked.notice)
    }

    @Test
    fun sourceOffOrWithoutItsExtensionEndsAndCanUseAnotherOneOnlyWhenChosen() = sourcesTest {
        val source = setUp()
        sources.setEnabled(source.id, false)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }
        assertFalse(runner.started.single().alive)
        sources.setEnabled(source.id, true)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }

        val repository = library.openDatabase().read { it.catalog.repositories().single().id }
        library.openDatabase().write { it.catalog.removeRepository(repository) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionMissing }
        approve(versionCode = 2, address = "https://other.example/index.pb")
        val offered = until { it.sources.singleOrNull()?.standing is SourceStanding.OtherExtension }.sources.single()
        assertEquals("https://other.example/index.pb", assertIs<SourceStanding.OtherExtension>(offered.standing).address)
        sources.reconnect(offered.copy(connection = offered.connection - 1))
        assertTrue("changed meanwhile" in until { it.notice != null }.notice!!)
        sources.reconnect(offered)
        assertEquals(source.id, until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }.sources.single().id)
    }

    @Test
    fun sourceWhoseExtensionCannotBeUsedSaysSoWhileWhatRunsGoesOn() = sourcesTest {
        val source = setUp()
        sources.browse(null)
        sources.search("seed")
        val found = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        suspend fun stands(standing: Standing, version: PackageApproval, expected: SourceStanding) {
            installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = version, standing = standing)))
            assertEquals(source.connection, until { it.sources.singleOrNull()?.standing == expected }.sources.single().connection)
        }

        for ((standing, expected) in listOf(Standing.Damaged to SourceStanding.ExtensionDamaged, Standing.Unreadable to SourceStanding.ExtensionUnreadable)) {
            stands(standing, active, expected)
            assertTrue(runner.started.single().alive)
            assertEquals(listOf(found.source), sources.found.value.sources.map { it.source })
            sources.openFound(found.source, found.entries.first())
            browsing { it.opened?.chapters != null }
            sources.open(null, visit())
            // What is known of another version says nothing about the active one.
            stands(standing, active.copy(versionCode = 9, digest = SourceFixture.digest(9)), SourceStanding.Ready)
        }

        stands(Standing.Damaged, active, SourceStanding.ExtensionDamaged)
        sources.search("again")
        assertEquals(emptyList(), found { it.query == "again" }.sources)
        stands(Standing.Usable, active, SourceStanding.Ready)
    }

    @Test
    fun sourceWhoseActiveVersionNeedsTheRuntimeSaysSoBeforeItIsAsked() = sourcesTest {
        val covers = CopyOnWriteArrayList<String>()
        server.cover = { covers += it; TestImages.png(30, 40) }
        val source = setUp()
        assertNotNull(sources.cover(source.id, "/1", visit = visit()))
        val started = runner.started.size
        val status = ExtensionStatus(KOMGA, active = library.openDatabase().read { it.activation.record(KOMGA).active }!!)
        suspend fun stands(status: ExtensionStatus, expected: SourceStanding) {
            installed.value = ExtensionsState(loaded = true, extensions = listOf(status))
            until { it.sources.singleOrNull()?.standing == expected }
        }

        // What already runs may finish with a damaged file, so it is still asked for covers.
        stands(status.copy(standing = Standing.Damaged), SourceStanding.ExtensionDamaged)
        assertNotNull(sources.cover(source.id, "/2", visit = visit()))
        assertEquals(listOf("/1", "/2"), covers.toList())
        assertEquals(started, runner.started.size)

        stands(status.copy(activeUsesRuntime = true), SourceStanding.RuntimeUnsupported)
        assertNull(sources.cover(source.id, "/1", visit = visit()))
        sources.browse(null)
        sources.search("again")
        assertEquals(emptyList(), found { it.query == "again" }.sources)
        assertEquals(started, runner.started.size)

        // A file that cannot be used comes first, and a key would not help.
        stands(status.copy(activeUsesRuntime = true, standing = Standing.Damaged), SourceStanding.ExtensionDamaged)
        secrets.kept.clear()
        stands(status.copy(activeUsesRuntime = true), SourceStanding.RuntimeUnsupported)
        sources.setEnabled(source.id, false)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }
        sources.setEnabled(source.id, true)
        until { it.sources.singleOrNull()?.standing == SourceStanding.RuntimeUnsupported }
        secrets.kept[source.id] = "the-key"

        // Only a rejected update needs it, or another version than the active one.
        stands(status.copy(runtime = RuntimeStatus.Missing(emptyList())), SourceStanding.Ready)
        stands(status.copy(activeUsesRuntime = true), SourceStanding.RuntimeUnsupported)
        stands(status.copy(active = status.active!!.copy(digest = SourceFixture.digest(9)), activeUsesRuntime = true), SourceStanding.Ready)
    }

    @Test
    fun sourcesAreShownOnlyOnceTheExtensionsWereChecked() = sourcesTest(ExtensionsState()) {
        val source = library.openDatabase().addSource()
        secrets.kept[source] = "key"
        sources.setEnabled(SourceInstanceId("none"), true)
        until { it.notice != null }
        kotlinx.coroutines.delay(300)
        assertEquals(false to emptyList<ConfiguredSource>(), sources.state.value.let { it.loaded to it.sources })
        library { true }

        installed.value = ExtensionsState(loaded = true)
        assertEquals(SourceStanding.Ready, until { it.loaded }.sources.single().standing)
    }

    @Test
    fun sourcesSayThatTheExtensionsCouldNotBeChecked() = sourcesTest(ExtensionsState()) {
        val source = library.openDatabase().addSource()
        secrets.kept[source] = "key"
        code = null
        installed.value = ExtensionsState(loaded = true, available = false)
        val state = until { it.loaded }
        assertEquals(SourceStanding.ExtensionsUnavailable, state.sources.single().standing)
        assertFalse(state.available)

        sources.setUp(state.offers[1], "https://library.example", "the-key")
        val refusal = until { it.notice != null || it.sources.size > 1 }.notice.orEmpty()
        assertTrue("Restart Renkan" in refusal && "damaged" !in refusal, refusal)
        assertEquals(setOf(source), secrets.kept.keys.toSet())
    }

    @Test
    fun sourcesThatCannotBeReadSayWhatToDoInsteadOfLoadingForever() = sourcesTest(ExtensionsState()) {
        libraryFails = true
        installed.value = ExtensionsState(loaded = true, available = false)
        until { it.loaded }
        sources.dismissNotice()
        assertEquals(SourcesState(loaded = true, available = false, unread = true), sources.state.value)
    }

    @Test
    fun sourcesThatCannotBeReadLeaveTheExtensionsThatWereCheckedAvailable() = sourcesTest(ExtensionsState()) {
        libraryFails = true
        installed.value = ExtensionsState(loaded = true)
        until { it.loaded }
        sources.dismissNotice()
        assertEquals(SourcesState(loaded = true, unread = true), sources.state.value)
        libraryFails = false
        approve()
        val state = until { it.offers.isNotEmpty() }
        assertEquals(setOf(KOMGA), state.offers.map { it.packageName }.toSet())
        assertFalse(state.unread)
    }

    @Test
    fun setUpDoesNotBlameTheFileOfAnExtensionThatWasRemovedOrTurnedOffMeanwhile() = sourcesTest {
        approve()
        val offer = until { it.offers.isNotEmpty() }.offers[0]
        code = null
        for (change in listOf<(LibraryWriter) -> Unit>({ it.catalog.setRepositoryEnabled(it.catalog.repositories().single().id, false) }, { it.activation.remove(KOMGA) })) {
            whenChecked = {
                whenChecked = {}
                library.openDatabase().write(change)
            }
            sources.setUp(offer, "https://library.example", "the-key")
            val refusal = until { it.notice != null }.notice!!
            assertTrue("changed meanwhile" in refusal, refusal)
            library.openDatabase().write { it.catalog.setRepositoryEnabled(it.catalog.repositories().single().id, true) }
        }
    }

    @Test
    fun setUpSaysThatTheExtensionChangedWhenItsFileCouldNotBeReadEither() = sourcesTest {
        approve()
        val offer = until { it.offers.isNotEmpty() }.offers[0]
        readable = false
        whenChecked = {
            whenChecked = {}
            library.openDatabase().write { it.activation.remove(KOMGA) }
        }
        sources.setUp(offer, "https://library.example", "the-key")
        val refusal = until { it.notice != null }.notice!!
        assertTrue("changed meanwhile" in refusal, refusal)
    }

    @Test
    fun setUpFromAnOfferOfAnotherRepositoryLooksAtNoFile() = sourcesTest {
        approve()
        val offer = until { it.offers.isNotEmpty() }.offers[0]
        library.openDatabase().write { it.activation.remove(KOMGA) }
        approve(address = "https://other.example/index.pb")
        code = null
        var checked = false
        whenChecked = { checked = true }
        sources.setUp(offer, "https://library.example", "the-key")
        val refusal = until { it.notice != null }.notice!!
        assertTrue("changed meanwhile" in refusal, refusal)
        assertFalse(checked)
    }

    @Test
    fun sourceThatIsOffSaysSoDifferentlyOnceItsExtensionIsGone() = sourcesTest {
        val source = setUp()
        sources.setEnabled(source.id, false)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }

        library.openDatabase().write { it.activation.remove(KOMGA) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.standing == SourceStanding.OffWithoutExtension }
        assertFalse(library.openDatabase().read { it.remote.source(source.id) }!!.enabled)

        sources.setEnabled(source.id, true)
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionMissing }
    }

    @Test
    fun sourceThatIsOffCanBeTurnedOnOnceItsRepositoryIsOnAgain() = sourcesTest {
        val source = setUp()
        val repository = library.openDatabase().read { it.catalog.repositories().single().id }
        sources.setEnabled(source.id, false)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }
        library.openDatabase().write { it.catalog.setRepositoryEnabled(repository, false) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.standing == SourceStanding.OffWithoutExtension }

        library.openDatabase().write { it.catalog.setRepositoryEnabled(repository, true) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }
        sources.setEnabled(source.id, true)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
    }

    @Test
    fun serverIsNotSetUpWithAnotherVersionThanTheOneChecked() = setUpWhileTheExtensionChanges { it.approveExtension(versionCode = 2) }

    @Test
    fun serverIsNotSetUpWithAnotherFileOfTheVersionChecked() = setUpWhileTheExtensionChanges {
        val active = it.activation.record(KOMGA).active!!
        val rebuilt = active.copy(digest = SourceFixture.digest(9))
        it.activation.startProbe(rebuilt, it.catalog.repository(active.repositoryId!!)!!.snapshot)
        it.activation.activate(rebuilt)
    }

    private fun setUpWhileTheExtensionChanges(change: (LibraryWriter) -> Unit) = sourcesTest {
        approve()
        val offer = until { it.offers.isNotEmpty() }.offers[0]
        whenChecked = {
            whenChecked = {}
            library.openDatabase().write(change)
            code = SourceFixture.code(usesRuntime = true)
        }
        sources.setUp(offer, "https://library.example", "the-key")
        val refusal = until { it.notice != null || it.sources.isNotEmpty() }.notice
        assertEquals(emptyList(), library.openDatabase().read { it.remote.sources() })
        assertEquals(emptyMap(), secrets.kept.toMap())
        assertTrue("changed meanwhile" in refusal.orEmpty(), refusal)
    }

    @Test
    fun setUpSaysThatTheFileCouldNotBeReadWhenRenkanStarted() = sourcesTest {
        val source = setUp()
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        code = null
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Unreadable)))
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionUnreadable }

        sources.setUp(sources.state.value.offers[1], "https://library.example", "the-key")
        val refusal = until { it.notice != null || it.sources.size > 1 }.notice.orEmpty()
        assertTrue("Restart Renkan" in refusal && "damaged" !in refusal, refusal)
        assertEquals(listOf(source.id), library.openDatabase().read { reader -> reader.remote.sources().map { it.id } })
        assertEquals(setOf(source.id), secrets.kept.keys.toSet())
    }

    @Test
    fun serverIsSetUpOnlyWithAnExtensionThatCanStart() = sourcesTest {
        approve()
        val offer = until { it.offers.isNotEmpty() }.offers[0]
        suspend fun refusal(): String {
            sources.setUp(offer, "https://library.example", "the-key")
            return until { it.notice != null || it.sources.isNotEmpty() }.notice.also {
                assertEquals(emptyList(), library.openDatabase().read { reader -> reader.remote.sources() })
                assertEquals(emptyMap(), secrets.kept.toMap())
                assertEquals(0, runner.started.size)
            }.orEmpty()
        }

        code = null
        assertTrue("damaged" in refusal(), sources.state.value.notice)
        code = SourceFixture.code(usesRuntime = true)
        assertTrue("Runtime" in refusal(), sources.state.value.notice)
        readable = false
        assertTrue(refusal().let { it.isNotEmpty() && "damaged" !in it && "saved" !in it }, sources.state.value.notice)

        readable = true
        code = SourceFixture.code()
        assertEquals(SourceStanding.Ready, setUp().standing)
    }

    @Test
    fun editionNamesTheInstanceItCameFromAndKeepsItsStateUntilThePersonReconnectsIt() = sourcesTest {
        val instances = listOf(setUp(0), setUp(1))
        for (instance in instances) {
            sources.browse(instance.id)
            browsing { it.source == instance.id && it.titles.isNotEmpty() }
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.source == instance.id && it.opened?.chapters != null }
            sources.add(allowSameTitle = true)
            library { state -> state.editions.any { it.sourceId == instance.id } }
        }
        sources.browse(null)
        val editions = library { it.editions.size == 2 }.editions
        val first = editions.single { it.sourceId == instances[0].id }
        library.setBookmark(first.chapters[0].id, true)
        library { state -> state.editions.any { edition -> edition.chapters.any { it.bookmarked } } }
        suspend fun stored() = library.openDatabase().read { reader ->
            editions.map { edition -> Triple(reader.edition(edition.id), reader.remote.remoteEdition(edition.id), reader.remote.remoteChapters(edition.id).map { it to reader.isBookmarked(it.chapterId) }) }
        }
        val before = stored()

        sources.setEnabled(instances[0].id, false)
        until { state -> state.sources.map { it.standing } == listOf(SourceStanding.Off, SourceStanding.Ready) }
        library.openDatabase().write { it.activation.remove(KOMGA) }
        val repository = library.openDatabase().read { it.catalog.repositories().single().id }
        library.openDatabase().write { it.catalog.removeRepository(repository) }
        extensionsChanged()
        until { state -> state.sources.map { it.standing } == listOf(SourceStanding.OffWithoutExtension, SourceStanding.ExtensionMissing) }

        approve(address = "https://again.example/index.pb")
        val offered = until { state -> state.sources.size == 2 && state.sources.all { it.standing is SourceStanding.OtherExtension } }.sources
        sources.reconnect(offered[0])
        val after = until { it.sources.getOrNull(0)?.standing == SourceStanding.Ready }.sources
        assertEquals(instances.map { it.id }, after.map { it.id })
        assertIs<SourceStanding.OtherExtension>(after[1].standing)
        assertEquals(before, stored())
    }

    @Test
    fun sourceWithoutItsKeyAsksForOne() = sourcesTest {
        val source = setUp()
        secrets.kept.clear()
        extensionsChanged()
        until { it.sources.singleOrNull()?.standing == SourceStanding.KeyMissing }
        sources.changeKey(source.id, "new-key")
        until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
        sources.browse(null)
        assertNull(sources.state.value.browsing)
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        assertEquals("new-key", runner.started.last().start.access.secret)
    }

    @Test
    fun aCheckThatFindsTheStoreStillWaitingShowsItsAnswerWithoutReadingEachSource() = sourcesTest {
        val configured = listOf(setUp(0), setUp(1))
        val store = MemoryWrappingKeyStore()
        val folder = root.resolve("source-secrets")
        val writer = DesktopSourceSecrets(folder, store)
        for (source in configured) writer.write(source.id, secrets.kept.getValue(source.id))
        fun waiting(problem: KeyStoreProblem): (SourcesState) -> Boolean = { state ->
            state.sources.size == configured.size && state.sources.all { it.standing == SourceStanding.KeyStoreUnavailable(problem) }
        }
        store.problem = KeyStoreProblem.Locked
        restart(DesktopSourceSecrets(folder, store))
        until(waiting(KeyStoreProblem.Locked))
        val loads = store.loads.get()

        store.problem = KeyStoreProblem.Denied
        sources.checkKeyStore()
        until { !it.checkingKeyStore && waiting(KeyStoreProblem.Denied)(it) }
        assertEquals(loads + 1, store.loads.get(), "One check asks the store once, however many sources wait for it.")
    }

    /** Holds back each coroutine that [launching] starts, except the first, until [release]. Others run on [Dispatchers.Default]. */
    private class AllButFirstHeld : CoroutineDispatcher() {
        private var launching: Thread? = null
        private val launched = mutableListOf<Job>()
        private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()
        private var holding = true

        /** How many coroutines were held back. */
        val heldBack: Int get() = synchronized(this) { (launched.size - 1).coerceAtLeast(0) }

        fun launching(start: () -> Unit) {
            synchronized(this) { launching = Thread.currentThread() }
            try {
                start()
            } finally {
                synchronized(this) { launching = null }
            }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val job = context[Job]
            synchronized(this) {
                if (job != null && launching === Thread.currentThread() && job !in launched) launched += job
                if (holding && job != null && job in launched && job !== launched.first()) {
                    held += context to block
                    return
                }
            }
            Dispatchers.Default.dispatch(context, block)
        }

        fun release() {
            val waiting = synchronized(this) {
                holding = false
                held.toList().also { held.clear() }
            }
            for ((context, block) in waiting) Dispatchers.Default.dispatch(context, block)
        }
    }

    @Test
    fun aCheckThatEndsBeforeTheSourcesListenForChecksStillShowsWhatItFound() {
        val dispatcher = AllButFirstHeld()
        sourcesTest(dispatcher = dispatcher) {
            try {
                val source = setUp()
                secrets.locked = KeyStoreProblem.Locked
                // Only what publishes the sources runs, so the check below ends before anything listens for it.
                val gateway = restart(secrets, dispatcher::launching)
                until { it.sources.singleOrNull()?.standing == SourceStanding.KeyStoreUnavailable(KeyStoreProblem.Locked) }
                assertTrue(dispatcher.heldBack > 0)

                secrets.locked = null
                assertEquals(KeyStoreCheck.Ready, gateway.checkKeyStore())
                withTimeout(20_000) { gateway.keyStoreChecked.first { it.checks >= 1 } }
                dispatcher.release()
                until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
                sources.browse(source.id)
                browsing { it.titles.isNotEmpty() }
            } finally {
                dispatcher.release()
            }
        }
    }

    @Test
    fun checkAgainShowsASourceOnceTheStoreAnswersWithoutARestart() = sourcesTest {
        val source = setUp()
        val store = MemoryWrappingKeyStore()
        val folder = root.resolve("source-secrets")
        DesktopSourceSecrets(folder, store).write(source.id, secrets.kept.getValue(source.id))
        val file = Files.list(folder).use { files -> files.toList().single() }
        val before = Files.readAllBytes(file)
        store.problem = KeyStoreProblem.Unreadable
        restart(DesktopSourceSecrets(folder, store))
        until { it.sources.singleOrNull()?.standing == SourceStanding.KeyStoreUnavailable(KeyStoreProblem.Unreadable) }
        val loads = store.loads.get()

        store.problem = null
        sources.checkKeyStore()
        until { !it.checkingKeyStore && it.sources.singleOrNull()?.standing == SourceStanding.Ready }
        assertTrue(store.loads.get() > loads)
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        assertEquals("the-key", runner.started.last().start.access.secret)
        assertContentEquals(before, Files.readAllBytes(file))
        assertEquals(1, store.saves.get())
    }

    @Test
    fun keyKeptBehindAStoreThatCannotAnswerSaysWhyAfterAStartAndIsKept() = sourcesTest {
        val source = setUp()
        // What the source kept, in the real store's folder, read by an instance that starts with the store locked.
        val store = MemoryWrappingKeyStore()
        val folder = root.resolve("source-secrets")
        DesktopSourceSecrets(folder, store).write(source.id, secrets.kept.getValue(source.id))
        val file = Files.list(folder).use { files -> files.toList().single() }
        val before = Files.readAllBytes(file)
        val saved = store.saves.get()
        val guidance = mapOf(KeyStoreProblem.Locked to "Unlock it", KeyStoreProblem.Denied to "same user account", KeyStoreProblem.Unavailable to "can't be used")
        for ((problem, says) in guidance) {
            store.problem = problem
            restart(DesktopSourceSecrets(folder, store))
            until { it.sources.singleOrNull()?.standing == SourceStanding.KeyStoreUnavailable(problem) }
            sources.changeKey(source.id, "new-key")
            val notice = until { it.notice != null }.notice!!
            assertTrue("key store" in notice && says in notice, notice)
            if (problem != KeyStoreProblem.Locked) assertFalse("Unlock" in notice, notice)
            assertFalse("settings" in notice, notice)
            sources.dismissNotice()
            assertContentEquals(before, Files.readAllBytes(file))
        }
        assertEquals(saved, store.saves.get())

        store.problem = null
        restart(DesktopSourceSecrets(folder, store))
        until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        assertEquals("the-key", runner.started.last().start.access.secret)
    }

    @Test
    fun serverWhoseFirstKeyCannotBeKeptAsksForItAndSaysToUnlockTheStore() = sourcesTest {
        approve()
        val offer = until { it.offers.size == 2 }.offers[0]
        secrets.locked = KeyStoreProblem.Locked
        sources.setUp(offer, "https://library.example", "the-key")
        val shown = until { it.notice != null && it.sources.singleOrNull()?.standing == SourceStanding.KeyMissing }
        assertTrue("was added" in shown.notice!! && "key store is locked" in shown.notice && "Unlock" in shown.notice, shown.notice)
        assertEquals(emptyMap(), secrets.kept.toMap())
    }

    @Test
    fun checkAnsweredForTheKeyBeforeStoresNothingWhileThatKeyIsChanged() = sourcesTest {
        val source = setUp()
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        val edition = library { it.editions.isNotEmpty() }.editions.single().id
        val before = server.chapters
        val answered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        server.chapters = { title ->
            beforeLibrary = { if (answered.complete(Unit)) released.await() }
            before(title).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "Three", 3f)) }
        }
        sources.refresh(edition)
        withTimeout(20_000) { answered.await() }

        val ending = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        server.ending = {
            ending.complete(Unit)
            ended.await()
        }
        sources.changeKey(source.id, "new-key")
        withTimeout(20_000) { ending.await() }
        released.complete(Unit)
        val early = withTimeoutOrNull(200) { library.state.first { "Checking" !in it.notice.orEmpty() }.notice }
        ended.complete(Unit)

        assertNull(early)
        library { "wasn't checked" in it.notice.orEmpty() }
        assertEquals(2, library.openDatabase().read { it.remote.remoteChapters(edition) }.size)
        assertEquals("new-key", secrets.key(source.id))
    }

    @Test
    fun sourceWhoseKeyCannotBeKeptSaysItWasAddedAndTakesItsKeyLater() = sourcesTest {
        approve()
        val offer = until { it.offers.size == 2 }.offers[0]
        secrets.keeping = { throw IOException("The device's key storage failed.") }
        sources.setUp(offer, "https://library.example", "the-key")
        val shown = until { it.notice != null && it.sources.singleOrNull()?.standing == SourceStanding.KeyMissing }
        assertTrue("was added" in shown.notice!! && "Change key" in shown.notice, shown.notice)
        assertNull(shown.browsing)

        secrets.keeping = {}
        sources.changeKey(shown.sources.single().id, "the-key")
        until { it.notice == null && it.sources.singleOrNull()?.standing == SourceStanding.Ready }
    }

    @Test
    fun extensionWhoseRepositoryListsANewerVersionAsksForItsUpdateAndLeavesItsSourcesReady() = sourcesTest {
        val source = setUp()
        library.openDatabase().write { it.listExtension(versionCode = 2) }
        extensionsChanged()
        val outdated = until { it.offers.isEmpty() }
        assertEquals(1, outdated.needingUpdate.size)
        assertEquals(SourceStanding.Ready, outdated.sources.single { it.id == source.id }.standing)

        approve(versionCode = 2)
        assertEquals(emptyList(), until { it.offers.size == 2 }.needingUpdate)
    }

    @Test
    fun reconnectingToAnOutdatedExtensionSaysToUpdateIt() = sourcesTest {
        val source = setUp()
        val repository = library.openDatabase().read { it.catalog.repositories().single().id }
        library.openDatabase().write { it.catalog.removeRepository(repository) }
        val address = "https://other.example/index.pb"
        approve(versionCode = 2, address = address)
        val offered = until { it.sources.singleOrNull()?.standing is SourceStanding.OtherExtension }.sources.single()
        library.openDatabase().write { it.listExtension(versionCode = 3, address = address) }

        sources.reconnect(offered)
        val refused = until { it.notice != null }
        assertTrue("newer version" in refused.notice!!, refused.notice)
        assertIs<SourceStanding.OtherExtension>(refused.sources.single().standing)

        approve(versionCode = 3, address = address)
        sources.reconnect(offered)
        assertEquals(source.id, until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }.sources.single().id)
    }

    @Test
    fun choosingASourceShowsItsBrowseWithTheChoice() = sourcesTest {
        val source = setUp()
        val pending = startLibraryLink()
        val chosen = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            sources.state.first { it.link === pending && it.linkSourceSelection == null }
        }
        sources.chooseLinkSource(source.id)
        assertEquals(source.id, withTimeout(20_000) { chosen.await() }.browsing?.source)
    }

    @Test
    fun theCollectionChoiceIsPublishedWithTheSourceItFollows() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val other = setUp(1)
            val source = setUp()
            val titles = listOf("/s/1", "/s/2").map {
                SourceLinkFixture.title(seriesKey = it, sourceKey = SourceFixture.sourceIds.first().value.toString(), added = false)
            }
            val editions = SourceLinkFixture.restore(library.openDatabase(), titles)
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.matches?.isNotEmpty() == true }
            sources.linkMatch(editions.getValue("/s/1"))
            browsing { it.opened?.link != null }
            sources.confirmLink()
            until { it.notice != null }
            assertEquals(source.id, importedLink(editions.getValue("/s/1"))?.source)
            sources.browse(null)
            val pending = PendingSourceLink(editions.getValue("/s/2"), null, library { it.loaded }.listingVersion, Agreement())
            val chosen = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                sources.state.first { it.link === pending && it.linkSourceSelection == null }
            }
            val gate = ReadGate()
            driver.beforeReceipt = gate::hold
            try {
                sources.linkToSource(pending)
                gate.awaitRead()
                sources.chooseLinkSource(other.id)
            } finally {
                gate.release()
            }
            assertEquals(source.id, withTimeout(20_000) { chosen.await() }.browsing?.source)
        }
    }

    @Test
    fun aFailedCollectionLookupOffersNoSources() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            val pending = PendingSourceLink(seedImported(), null, library { it.loaded }.listingVersion, Agreement())
            driver.refuseReceipt = true
            sources.linkToSource(pending)
            pending.agreement.awaitInvalidation()
            val state = until { it.notice != null }
            assertNull(state.link)
            assertNull(state.linkSourceSelection)
            assertEquals(SourceLinkRefusal.NotEligible.words, state.notice)
        }
    }

    @Test
    fun aFirstSourceCanOnlyBeChosenAfterTheCollectionLookup() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val source = setUp()
            val pending = PendingSourceLink(seedImported(), null, library { it.loaded }.listingVersion, Agreement())
            sources.browse(null)
            val gate = ReadGate()
            driver.beforeReceipt = gate::hold
            try {
                sources.linkToSource(pending)
                gate.awaitRead()
                assertEquals(LinkSourceSelection.Checking, sources.state.value.linkSourceSelection)
                sources.chooseLinkSource(source.id)
                assertNull(sources.state.value.browsing)
            } finally {
                gate.release()
            }
            until { it.linkSourceSelection == LinkSourceSelection.Choosing }
            sources.chooseLinkSource(source.id)
            browsing { it.titles.isNotEmpty() }
            assertEquals(source.id, sources.state.value.browsing?.source)
            assertNull(sources.state.value.linkSourceSelection)
        }
    }

    private class ReadGate {
        private val entered = CompletableDeferred<Unit>()
        private val proceed = CompletableDeferred<Unit>()

        fun hold() {
            entered.complete(Unit)
            runBlocking { withTimeout(20_000) { proceed.await() } }
        }

        suspend fun awaitRead() = withTimeout(20_000) { entered.await() }
        fun release() { proceed.complete(Unit) }
    }

    private suspend fun Fixture.awaitOpening(): OpenedTitle {
        val opening = checkNotNull(sources.currentOpeningEnd)
        withTimeout(20_000) { opening() }
        return sources.state.value.browsing!!.opened!!
    }

    private suspend fun Fixture.storedEditions() =
        library.openDatabase().read { reader -> reader.series().flatMap { reader.editions(it.id) }.map { it.id } }

    @Test
    fun aLinkedChapterThatCannotOpenAsksForAnotherRead() = afterLinkReadBack(leaving = false)

    @Test
    fun leavingAfterTheLinkCancelsThePendingChapter() = afterLinkReadBack(leaving = true)

    private fun afterLinkReadBack(leaving: Boolean) {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val edition = openMatch()
            sources.read("/b/1")
            sources.linkMatch(edition)
            browsing { it.opened?.link != null }
            val agreement = sources.state.value.link!!.agreement
            val gate = ReadGate()
            // Confirmation ends the agreement once the write and read-back finish.
            driver.beforeBegin = {
                if (!agreement.active) {
                    driver.beforeBegin = {}
                    if (leaving) gate.hold() else throw IOException("private details")
                }
            }
            try {
                sources.confirmLink()
                if (leaving) {
                    gate.awaitRead()
                    sources.open(null, visit())
                }
            } finally {
                gate.release()
            }
            val notice = until { it.notice != null }.notice
            assertNotNull(importedLink(edition))
            assertNull(library.reader.value)
            val linked = "Linked “Imported title” to its source."
            assertEquals(if (leaving) linked else "$linked The chapter couldn't open. Open it again.", notice)
        }
    }

    @Test
    fun readWaitsForTheMatchBeingRebuilt() = duringRecovery { read("/b/1") }

    @Test
    fun addWaitsForTheMatchBeingRebuilt() = duringRecovery { add() }

    @Test
    fun addResumesWhenRecoveryFindsNoMatch() = duringRecovery(matching = false) { add() }

    private fun duringRecovery(matching: Boolean = true, request: Sources.() -> Unit) {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            val edition = seedImported(seriesKey = if (matching) "/s/1" else "/s/2")
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.chapters != null }
            damageExtension()
            val gate = ReadGate()
            driver.beforeReceipt = gate::hold
            try {
                installed.value = ExtensionsState(loaded = true)
                gate.awaitRead()
                assertIs<MatchLookup.Checking>(sources.state.value.browsing!!.opened!!.matchLookup)
                sources.request()
            } finally {
                gate.release()
            }
            until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
            if (matching) {
                val shown = awaitOpening()
                assertEquals(listOf(edition), storedEditions())
                assertEquals(edition, shown.matches.single().editionId)
                assertNull(library.reader.value)
                sources.keepApart()
                val resumed = awaitOpening()
                assertTrue(resumed.added || library.reader.value != null)
            } else {
                browsing { it.opened?.added == true }
                assertEquals(2, storedEditions().size)
            }
        }
    }

    @Test
    fun aNewRequestAtRecoveryReplacesTheWaitingOne() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            seedImported(seriesKey = "/s/2")
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.chapters != null }
            damageExtension()
            val gate = ReadGate()
            driver.beforeReceipt = gate::hold
            val next = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                sources.state.first { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
                sources.add()
            }
            try {
                installed.value = ExtensionsState(loaded = true)
                gate.awaitRead()
                sources.read("/b/1")
            } finally {
                gate.release()
            }
            withTimeout(20_000) { next.await() }
            val shown = awaitOpening()
            assertTrue(shown.added)
            assertNull(library.reader.value)
        }
    }

    @Test
    fun readDuringTheFirstMatchLookupWaitsForTheChoice() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            val edition = seedImported()
            val gate = ReadGate()
            driver.beforeReceipt = gate::hold
            try {
                sources.open(ListedTitle("/s/1", "Title 1"), visit())
                gate.awaitRead()
                sources.read("/b/1")
            } finally {
                gate.release()
            }
            assertEquals(edition, awaitOpening().matches.single().editionId)
            assertNull(library.reader.value)
            assertEquals(listOf(edition), storedEditions())
            sources.keepApart()
            awaitOpening()
            assertNotNull(library.reader.value)
        }
    }

    @Test
    fun anAddedTitleCanBeReadAfterTheLibraryLinkEnds() = sourcesTest {
        val other = setUp(1)
        val source = setUp()
        val imported = seedImported()
        val title = ListedTitle("/s/2", "Title 2")
        sources.open(title, visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        val stored = library { it.editions.isNotEmpty() }.editions.single()
        val pending = PendingSourceLink(imported, null, library.state.value.listingVersion, Agreement())
        sources.linkToSource(pending)
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(title, visit())
        browsing { it.opened?.added == true }
        gateway.changeSecret(other.id, "another")
        pending.agreement.awaitInvalidation()

        sources.read("/b/1")
        assertIs<MatchLookup.Known>(awaitOpening().matchLookup)
        val chapter = withTimeout(20_000) { library.reader.filterNotNull().first() }.chapterId
        assertTrue(stored.chapters.any { it.id == chapter })
    }

    /** Join setup's reads, including the saved searches that also take the publishing mutex. */
    private suspend fun Fixture.setUpAndAwaitReads() {
        val work = sources.privateField("work") as Job
        val existing = work.children.toSet()
        setUp()
        val covering = sources.privateField("covering")
        withTimeout(20_000) { work.children.filter { it !in existing && it !== covering }.forEach { it.join() } }
    }

    @Test
    fun leavingReadySettlesAWaitingReadBeforeRecovery() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUpAndAwaitReads()
            seedImported(seriesKey = "/s/2")
            driver.refuseReceipt = true
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
            driver.refuseReceipt = false

            // Hold publication of the damaged extension so the retry must wait behind it.
            val publishing = sources.privateField("publishing") as Mutex
            val gate = ReadGate()
            driver.beforeBegin = { if (publishing.isLocked) gate.hold() }
            val damage = scope.async { damageExtension() }
            try {
                gate.awaitRead()
                sources.read("/b/1")
                assertIs<MatchLookup.Checking>(sources.state.value.browsing!!.opened!!.matchLookup)
            } finally {
                driver.beforeBegin = {}
                gate.release()
            }
            assertIs<MatchLookup.Known>(damage.await().matchLookup)
            awaitOpening()
            val opened = library.reader.value?.chapterId
            library.closeChapter()

            installed.value = ExtensionsState(loaded = true)
            until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
            assertTrue(awaitOpening().matches.isEmpty())
            assertNull(library.reader.value, "Recovery must not replay Read")
            assertNotNull(opened, "Read should run when the choice is withdrawn")
        }
    }

    @Test
    fun skippingAMatchRetryForALinkDoesNotReportABackupFailure() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            val edition = seedImported()
            driver.refuseReceipt = true
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
            driver.refuseReceipt = false
            val pending = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
            val gate = ReadGate()
            driver.beforeReceipt = gate::hold
            // End the visit as the skipped lookup is published, before its notice is decided.
            val ended = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                sources.state.first { it.link === pending && it.browsing?.opened?.matchLookup is MatchLookup.Failed }
                sources.browse(SourceInstanceId("missing"))
            }
            try {
                (sources.privateField("publishing") as Mutex).withLock {
                    sources.read("/b/1")
                    sources.linkToSource(pending)
                    gate.awaitRead()
                }
                assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
                withTimeout(20_000) { ended.await() }
                assertFalse(pending.agreement.active)
                assertEquals(SourceLinkRefusal.NotEligible.words, sources.state.value.notice)
            } finally {
                gate.release()
            }
            assertNull(library.reader.value)
            assertEquals(listOf(edition), storedEditions())
            sources.read("/b/1")
            assertEquals(edition, awaitOpening().matches.single().editionId)
        }
    }

    @Test
    fun aSkippedRetryDoesNotReplayReadOnRecovery() = skippedLookup(retry = true)

    @Test
    fun aSkippedFirstLookupDoesNotReportABackupFailure() = skippedLookup(retry = false)

    private fun skippedLookup(retry: Boolean) {
        val driver = RestoreDriver()
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { dispatcher ->
            sourcesTest(driver = driver, dispatcher = dispatcher) {
                setUpAndAwaitReads()
                val edition = seedImported(seriesKey = "/s/2")
                val pending = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
                val title = ListedTitle("/s/1", "Title 1")
                if (retry) {
                    driver.refuseReceipt = true
                    sources.open(title, visit())
                    assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
                    driver.refuseReceipt = false
                }
                val gate = ReadGate()
                val worker = withContext(dispatcher) { Thread.currentThread() }
                executor.execute { gate.hold() }
                gate.awaitRead()
                try {
                    if (retry) sources.read("/b/1")
                    sources.linkToSource(pending)
                    if (!retry) sources.open(title, visit())
                    synchronized(checkNotNull(sources.privateField("lock"))) {
                        if (retry) {
                            // The retry runs first, skips the lookup and waits to publish under this lock.
                            gate.release()
                            runBlocking { withTimeout(20_000) { while (worker.state != Thread.State.BLOCKED) yield() } }
                        }
                        sources.browse(SourceInstanceId("missing"))
                        sources.dismissNotice()
                        assertIs<MatchLookup.Checking>(sources.state.value.browsing!!.opened!!.matchLookup)
                        sources.read("/b/1")
                    }
                } finally {
                    gate.release()
                }
                assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
                assertNull(sources.state.value.notice)
                assertNull(library.reader.value)
                assertEquals(listOf(edition), storedEditions())

                damageExtension()
                installed.value = ExtensionsState(loaded = true)
                until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
                assertTrue(assertIs<MatchLookup.Known>(awaitOpening().matchLookup).matches.isEmpty())
                assertNull(library.reader.value, "Recovery must not replay Read")
                assertEquals(listOf(edition), storedEditions())
            }
        }
    }

    @Test
    fun aLinkInterruptingAMatchRetryLeavesItRetryable() = interruptLookup(recovering = false)

    @Test
    fun aLinkInterruptingMatchRecoveryLeavesItRetryable() = interruptLookup(recovering = true)

    private fun interruptLookup(recovering: Boolean) {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val source = setUp()
            val edition = seedImported()
            driver.refuseReceipt = !recovering
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.chapters != null }
            driver.refuseReceipt = false
            if (recovering) damageExtension()
            val pending = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
            val match = ReadGate()
            val link = ReadGate()
            val reads = AtomicInteger()
            var opened = 0L
            var releaseOnceTheVisitEnds: Job? = null
            // Hold the last match read, then the link's collection read until the visit ends.
            driver.beforeReceipt = {
                if (reads.incrementAndGet() == 2) {
                    driver.beforeReceipt = link::hold
                    match.hold()
                }
            }
            try {
                if (recovering) installed.value = ExtensionsState(loaded = true) else sources.add()
                match.awaitRead()
                sources.linkToSource(pending)
                match.release()
                link.awaitRead()
                if (recovering) until { it.sources.singleOrNull()?.standing == SourceStanding.Ready } else awaitOpening()
                opened = visit()
                // The held read lasts until changing the secret ends the link's visit, as a read that outlasts it would.
                releaseOnceTheVisitEnds = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    sources.state.first { it.link !== pending }
                    link.release()
                }
                gateway.changeSecret(source.id, "another")
                pending.agreement.awaitInvalidation()
            } finally {
                releaseOnceTheVisitEnds?.cancel()
                match.release()
                link.release()
            }
            // Another account is not the one that found the title: the link ends, and another visit begins without it.
            val after = browsing { it.visit != opened && !it.loading }
            assertNull(after.opened)
            assertNull(sources.state.value.notice)
            assertNull(library.reader.value)
            // Opened again as that account, the title looks for its match afresh, and Read waits for the person.
            sources.open(ListedTitle("/s/1", "Title 1"), after.visit)
            sources.read("/b/1")
            assertEquals(edition, awaitOpening().matches.single().editionId)
            assertEquals(listOf(edition), storedEditions())
        }
    }

    @Test
    fun keepingApartRequiresAllCollectionsToBeShown() = keepApartAfterPartialLookup(failsAgain = false)

    @Test
    fun keepingApartReportsAnotherFailedLookup() = keepApartAfterPartialLookup(failsAgain = true)

    private fun keepApartAfterPartialLookup(failsAgain: Boolean) {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            seedTwoMatches()
            val before = storedEditions()
            val reads = AtomicInteger()
            driver.beforeReceipt = { if (reads.incrementAndGet() == 3) throw IOException("unreadable collection") }
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            val partial = browsing { it.opened?.chapters != null }.opened!!
            assertEquals(1, assertIs<MatchLookup.Failed>(partial.matchLookup).matches.size)

            driver.refuseReceipt = failsAgain
            sources.keepApart()
            val shown = awaitOpening()
            assertFalse(shown.keepsApart)
            assertEquals(before, storedEditions())
            if (failsAgain) {
                assertIs<MatchLookup.Failed>(shown.matchLookup)
                assertTrue(shown.matches.isEmpty())
                assertEquals("Renkan couldn't check this title against your backups, so nothing was stored. Try again.", sources.state.value.notice)
            } else {
                assertNull(sources.state.value.notice)
                assertEquals(2, assertIs<MatchLookup.Known>(shown.matchLookup).matches.size)
                sources.keepApart()
                assertTrue(sources.state.value.browsing!!.opened!!.keepsApart)
            }
        }
    }

    @Test
    fun aFailedMatchReadRetriesBeforeStoring() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            val edition = seedImported()
            driver.refuseReceipt = true
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.chapters != null }
            driver.refuseReceipt = false
            sources.read("/b/1")
            val shown = awaitOpening()
            assertEquals(listOf(edition), storedEditions())
            assertEquals(edition, shown.matches.single().editionId)
            sources.keepApart()
            withTimeout(20_000) { library.reader.filterNotNull().first() }
        }
    }

    @Test
    fun readAndAddStoreNothingUntilAFailedRecoveryLookupSucceeds() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val edition = openMatch()
            damageExtension()
            val attempts = AtomicInteger()
            driver.beforeReceipt = { if (attempts.incrementAndGet() <= 3) throw IOException("unreadable backups") }
            installed.value = ExtensionsState(loaded = true)
            val ready = until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
            assertIs<MatchLookup.Failed>(ready.browsing!!.opened!!.matchLookup)

            suspend fun assertBlocked() {
                assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
                assertEquals(listOf(edition), storedEditions())
                assertNull(library.reader.value)
                assertEquals("Renkan couldn't check this title against your backups, so nothing was stored. Try again.", sources.state.value.notice)
                sources.dismissNotice()
            }
            sources.read("/b/1")
            assertBlocked()
            sources.add()
            assertBlocked()
            assertEquals(3, attempts.get())

            sources.add()
            val recovered = assertIs<MatchLookup.Known>(awaitOpening().matchLookup)
            assertEquals(edition, recovered.matches.single().editionId)
            assertEquals(listOf(edition), storedEditions())
            sources.keepApart()
            assertTrue(awaitOpening().added)
            assertEquals(2, storedEditions().size)
        }
    }

    @Test
    fun aFailedRestoreRetriesBeforeReading() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val edition = askAboutSameTitleAfterKeepingApart()
            val before = storedEditions()
            driver.refuseReceipt = true
            sources.declineSameTitle()
            assertFalse(awaitOpening().asksSameTitle)
            assertNull(sources.state.value.notice)
            driver.refuseReceipt = false
            sources.read("/b/1")
            val shown = awaitOpening()
            assertEquals(before, storedEditions())
            assertEquals(edition, shown.matches.single().editionId)
        }
    }

    @Test
    fun aFailedRetryStoresNothingAndExplainsHowToTryAgain() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            val edition = seedImported()
            val reads = AtomicInteger()
            driver.beforeReceipt = {
                if (reads.incrementAndGet() % 2 == 0) throw IOException("private details")
            }
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.chapters != null }
            sources.add()
            assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
            assertEquals(listOf(edition), storedEditions())
            assertEquals(4, reads.get())
            assertEquals("Renkan couldn't check this title against your backups, so nothing was stored. Try again.", sources.state.value.notice)
            driver.beforeReceipt = {}
            sources.add()
            assertEquals(edition, awaitOpening().matches.single().editionId)
        }
    }

    @Test
    fun addingAfterABackupCheckRetryClearsItsFailure() = retryAddAfterBackupFailure(otherNotice = false)

    @Test
    fun aSuccessfulBackupRetryPreservesAnUnrelatedNotice() = retryAddAfterBackupFailure(otherNotice = true)

    private fun retryAddAfterBackupFailure(otherNotice: Boolean) {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            driver.refuseReceipt = true
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
            sources.add()
            until { it.notice?.contains("nothing was stored") == true }
            val expected = if (otherNotice) {
                sources.setUp(sources.state.value.offers.first(), "invalid", "key")
                assertNotNull(sources.state.value.notice).also { assertTrue("server" in it) }
            } else null
            driver.refuseReceipt = false
            sources.add()
            assertEquals(expected, until { it.browsing?.opened?.added == true }.notice)
        }
    }

    @Test
    fun anotherSourcesAccountChangePreservesTheRequestedChapter() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            sourcesTest(dispatcher = dispatcher) {
                val other = setUp(1)
                val imported = openMatch()
                sources.read("/b/2")
                gateway.changeSecret(other.id, "another")
                withContext(dispatcher) { Unit }
                sources.keepApart()
                assertTrue(awaitOpening().keepsApart)
                val chapter = assertNotNull(library.reader.value).chapterId
                library.openDatabase().read { reader ->
                    val stored = assertNotNull(reader.remote.remoteEditionOf(chapter))
                    assertTrue(stored != imported)
                    assertEquals("/b/2", reader.remote.remoteChapters(stored).single { it.chapterId == chapter }.key)
                }
            }
        }
    }

    @Test
    fun aTitleWithoutAChapterInCommonDoesNotInterruptAdd() = sourcesTest {
        setUp()
        val imported = seedImported(chapters = listOf("/b/9"))
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        assertTrue(assertIs<MatchLookup.Known>(awaitOpening().matchLookup).matches.isEmpty())
        sources.add()
        browsing { it.opened?.added == true }
        assertNull(importedLink(imported))
        assertEquals(2, storedEditions().size)
    }

    @Test
    fun aTitleWithoutImportedChaptersCanStillBeChosen() = sourcesTest {
        setUp()
        val imported = seedImported(chapters = emptyList())
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        assertEquals(imported, awaitOpening().matches.single().editionId)
    }

    @Test
    fun unreadableChapterEligibilityBlocksAdd() = sourcesTest {
        setUp()
        val imported = seedImported()
        rawExecute(databasePath, "DROP TABLE imported_chapter")
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
        sources.add()
        assertIs<MatchLookup.Failed>(awaitOpening().matchLookup)
        assertEquals(listOf(imported), storedEditions())
        assertTrue("nothing was stored" in sources.state.value.notice.orEmpty())
    }

    @Test
    fun aRetryWithNoMatchesResumesTheRequestedRead() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            setUp()
            seedImported(seriesKey = "/s/2")
            driver.refuseReceipt = true
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.chapters != null }
            val reads = AtomicInteger()
            driver.refuseReceipt = false
            driver.beforeReceipt = { reads.incrementAndGet() }
            sources.read("/b/1")
            withTimeout(20_000) { library.reader.filterNotNull().first() }
            assertTrue(reads.get() > 0)
        }
    }

    @Test
    fun keepingApartResumesTheRequestedChapterOnASeparateEdition() = sourcesTest {
        val imported = openMatch()
        sources.read("/b/2")
        sources.keepApart()

        val chapter = withTimeout(20_000) { library.reader.filterNotNull().first() }.chapterId
        library.openDatabase().read { reader ->
            val stored = assertNotNull(reader.remote.remoteEditionOf(chapter))
            assertTrue(stored != imported)
            assertEquals("/b/2", reader.remote.remoteChapters(stored).single { it.chapterId == chapter }.key)
        }
        assertNull(importedLink(imported))
        assertTrue(library.state.value.editions.isEmpty())
    }

    @Test
    fun keepingApartResumesTheRequestedAddOnASeparateEdition() = sourcesTest {
        val imported = openMatch()
        sources.add()
        sources.keepApart()

        val stored = library { it.editions.isNotEmpty() }.editions.single()
        assertTrue(stored.id != imported)
        assertTrue(stored.fromSource)
        assertNull(importedLink(imported))
    }

    private fun whileWritingMatch(request: Sources.() -> Unit, check: suspend Fixture.(EditionId, String) -> Unit) =
        sourcesTest(links = { GatedLinks(it.gateway).also { held -> gated = held } }) {
            val edition = openMatch()
            sources.linkMatch(edition)
            browsing { it.opened?.link != null }
            val gate = assertNotNull(gated)
            try {
                sources.confirmLink()
                withTimeout(20_000) { gate.entered.await() }
                request(sources)
            } finally {
                gate.gate.complete(Unit)
            }
            val said = assertNotNull(until { it.notice != null }.notice)
            assertNotNull(importedLink(edition))
            assertTrue(library { it.activity == null }.editions.isEmpty())
            check(edition, said)
        }

    @Test
    fun readDuringTheWriteOpensTheRequestedChapterOnceLinked() = whileWritingMatch({ read("/b/2") }) { edition, _ ->
        val chapter = library.openDatabase().read { it.remote.remoteChapters(edition).single { it.key == "/b/2" } }
        assertEquals(chapter.chapterId, library.reader.value?.chapterId)
    }

    @Test
    fun addDuringTheWritePointsToMembershipWithoutAdding() = whileWritingMatch({ add() }) { _, said ->
        assertTrue("Add to library" in said, said)
        assertNull(library.reader.value)
    }

    @Test
    fun aNewLibraryLinkEndsThePreviousWriteBeforeItsSourceLookup() {
        val dispatcher = CountingDispatcher()
        sourcesTest(dispatcher = dispatcher, links = { GatedLinks(it.gateway).also { held -> gated = held } }) {
            val edition = openMatch()
            sources.linkMatch(edition)
            browsing { it.opened?.link != null }
            val previous = assertNotNull(sources.state.value.link)
            val gate = assertNotNull(gated)
            try {
                sources.confirmLink()
                withTimeout(20_000) { gate.entered.await() }
                sources.read("/b/1")
                dispatcher.hold()
                val next = previous.copy(agreement = Agreement())
                sources.linkToSource(next)
                assertFalse(previous.agreement.active)
                assertTrue(sources.state.value.link === next)
            } finally {
                dispatcher.release()
                gate.gate.complete(Unit)
            }
            library { it.activity == null }
            assertNull(importedLink(edition))
            assertNull(library.reader.value)
        }
    }

    @Test
    fun closingDuringMatchDiscoveryDoesNotPublishTheListing() = closeDuringLookup(recovering = false)

    @Test
    fun closingDuringMatchRecoveryDoesNotPublishReady() = closeDuringLookup(recovering = true)

    private fun closeDuringLookup(recovering: Boolean) {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            if (recovering) {
                openMatch()
                damageExtension()
            } else {
                setUp()
                seedImported()
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            // The series lookup reads the first receipt, the collection details read the next.
            val stopAt = if (recovering) 2 else 1
            driver.beforeReceipt = {
                if (reads.incrementAndGet() == stopAt) {
                    entered.complete(Unit)
                    runBlocking { withTimeout(20_000) { release.await() } }
                }
            }
            try {
                if (recovering) installed.value = ExtensionsState(loaded = true)
                else sources.open(ListedTitle("/s/1", "Title 1"), visit())
                withTimeout(20_000) { entered.await() }
                val before = sources.state.value
                val closing = scope.async(start = CoroutineStart.UNDISPATCHED) { sources.close() }
                release.complete(Unit)
                withTimeout(20_000) { closing.await() }
                assertEquals(before, sources.state.value)
            } finally {
                release.complete(Unit)
            }
        }
    }

    private suspend fun Fixture.damageExtension(): OpenedTitle {
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        return until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }.browsing!!.opened!!
    }

    @Test
    fun openingStillShowsTheMatchesWhoseDetailsCouldBeRead() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val first = seedTwoMatches()
            val reads = AtomicInteger()
            driver.beforeReceipt = { if (reads.incrementAndGet() == 3) throw IOException("unreadable collection") }
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            val shown = browsing { it.opened?.chapters != null }.opened!!
            assertEquals(3, reads.get())
            assertEquals(first, shown.matches.single().editionId)
        }
    }

    private suspend fun Fixture.seedTwoMatches(): EditionId {
        setUp()
        val first = seedImported()
        SourceLinkFixture.addSecondCollection(
            databasePath, seriesKey = "/s/1", chapterKeys = listOf("/b/1"), sourceKey = SourceFixture.sourceIds.first().value.toString(),
        )
        return first
    }

    @Test
    fun failingAfterTheSeparateReadWasStoredDoesNotOfferTheMatchAgain() = sourcesTest {
        val edition = openMatch()
        val turns = AtomicInteger()
        beforeLibrary = { if (turns.incrementAndGet() == 2) throw IOException("unreadable chapter") }
        sources.read("/b/1")
        sources.keepApart()
        val shown = until { it.notice != null }.browsing!!.opened!!
        assertTrue(shown.matches.isEmpty())
        val stored = library.openDatabase().read { reader -> reader.series().flatMap { reader.editions(it.id) } }
        assertEquals(2, stored.size)
        assertNull(importedLink(edition))
    }

    @Test
    fun failedMatchRecoveryDoesNotPublishAPartialChoice() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            seedTwoMatches()
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            assertEquals(2, browsing { it.opened?.chapters != null }.opened!!.matches.size)
            damageExtension()
            val reads = AtomicInteger()
            driver.beforeReceipt = { if (reads.incrementAndGet() == 3) throw IOException("unreadable collection") }
            installed.value = ExtensionsState(loaded = true)
            val ready = until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
            assertEquals(3, reads.get())
            val failed = assertIs<MatchLookup.Failed>(ready.browsing!!.opened!!.matchLookup)
            assertTrue(failed.matches.isEmpty())
        }
    }

    @Test
    fun keepingApartCannotResumeReadAfterALibraryLinkStarts() {
        val dispatcher = CountingDispatcher()
        sourcesTest(dispatcher = dispatcher) {
            val edition = openMatch()
            val next = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
            sources.read("/b/1")
            dispatcher.hold()
            try {
                sources.linkToSource(next)
                sources.keepApart()
                assertFalse(sources.state.value.browsing!!.opened!!.keepsApart)
                assertNull(sources.privateField("requested"))
            } finally {
                dispatcher.release()
            }
            until { it.browsing == null }
            assertTrue(sources.state.value.link === next)
            assertNull(library.reader.value)
            val stored = library.openDatabase().read { reader -> reader.series().flatMap { reader.editions(it.id) } }
            assertEquals(listOf(edition), stored.map { it.id })
        }
    }

    @Test
    fun aFinishedWritesSourceChangeCannotEndANewLibraryLink() = sourcesTest {
        val first = openMatch()
        val source = sources.state.value.sources.single()
        sources.linkMatch(first)
        browsing { it.opened?.link != null }
        sources.confirmLink()
        until { it.notice != null }
        assertNotNull(importedLink(first))
        SourceLinkFixture.addSecondCollection(databasePath, seriesKey = "/s/2", sourceKey = SourceFixture.sourceIds.first().value.toString())
        checkNextVisitSurvives(source, importedEdition("/s/2"))
    }

    @Test
    fun openingAnotherTitleDuringAWriteClearsThePreviousVisit() =
        sourcesTest(links = { GatedLinks(it.gateway).also { held -> gated = held } }) {
            val first = openMatch()
            val source = sources.state.value.sources.single()
            sources.linkMatch(first)
            browsing { it.opened?.link != null }
            val gate = assertNotNull(gated)
            try {
                sources.confirmLink()
                withTimeout(20_000) { gate.entered.await() }
                sources.open(ListedTitle("/s/2", "Title 2"), visit())
            } finally {
                gate.gate.complete(Unit)
            }
            until { it.notice != null && it.browsing?.opened?.chapters != null }
            assertNull(importedLink(first))
            checkNextVisitSurvives(source, first)
        }

    private suspend fun Fixture.checkNextVisitSurvives(source: ConfiguredSource, edition: EditionId) {
        val next = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
        // Start the next visit as the new connection is published, before the controller checks the previous visit.
        val started = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            sources.state.first { it.sources.singleOrNull()?.let { only -> only.connection != source.connection } == true }
            sources.linkToSource(next)
        }
        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false); it.remote.setSourceEnabled(source.id, true) }
        extensionsChanged()
        withTimeout(20_000) { started.await() }
        val state = until { it.link == null || it.browsing == null }
        assertTrue(state.link === next)
        assertTrue(next.agreement.active)
    }

    @Test
    fun failedSeparateReadOffersTheMatchAgain() = sourcesTest {
        val edition = openMatch()
        beforeLibrary = { throw IOException("offline") }
        sources.read("/b/1")
        sources.keepApart()
        val shown = until { it.notice != null }.browsing!!.opened!!
        assertFalse(shown.keepsApart)
        assertEquals(edition, shown.matches.single().editionId)
        assertNull(library.reader.value)
        assertNull(importedLink(edition))
    }

    private suspend fun Fixture.askAboutSameTitleAfterKeepingApart(): EditionId {
        setUp()
        val edition = seedImported()
        sources.open(ListedTitle("/s/2", "Title 1"), visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        library { it.editions.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.add()
        sources.keepApart()
        browsing { it.opened?.asksSameTitle == true }
        return edition
    }

    /**
     * Counts the controller's tasks that run now. A read that ends while its caller still runs hands its result back
     * without a dispatch, so a test that holds that dispatch waits on the library's thread until none runs.
     */
    private class RunningTasks {
        private val lock = ReentrantLock()
        private val none = lock.newCondition()
        private var running = 0

        fun counted(block: Runnable) = Runnable {
            lock.withLock { running++ }
            try {
                block.run()
            } finally {
                lock.withLock { if (--running == 0) none.signalAll() }
            }
        }

        fun awaitNone() = lock.withLock {
            var left = 20.seconds.inWholeNanoseconds
            while (running > 0) {
                check(left > 0) { "The controller's tasks kept running." }
                left = none.awaitNanos(left)
            }
        }
    }

    @Test
    fun decliningWhileAddingCannotRestoreMatchesAfterTheAdd() {
        val driver = RestoreDriver()
        val held = CountingDispatcher()
        val tasks = RunningTasks()
        val dispatcher = object : CoroutineDispatcher() {
            @Volatile var restoring: Job? = null

            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val target = if (context[Job] === restoring) held else Dispatchers.Default
                target.dispatch(context, tasks.counted(block))
            }
        }
        sourcesTest(driver = driver, dispatcher = dispatcher) {
            val edition = askAboutSameTitleAfterKeepingApart()
            val adding = CompletableDeferred<Unit>()
            val commit = CompletableDeferred<Unit>()
            beforeLibrary = {
                adding.complete(Unit)
                commit.await()
            }
            val lookup = CompletableDeferred<Job>()
            held.onDispatch = { lookup.complete(checkNotNull(dispatcher.restoring)) }
            val reads = AtomicInteger()
            // Pause only the restore after reading the match and its collection, so Add can commit first.
            driver.beforeReceipt = {
                if (reads.incrementAndGet() == 2) {
                    // The restore suspended for this read, so it comes back to the controller through `held`.
                    tasks.awaitNone()
                    dispatcher.restoring = sources.privateField("opening") as Job
                }
            }
            held.hold()
            val restoring: Job
            try {
                sources.add(allowSameTitle = true)
                withTimeout(20_000) { adding.await() }
                sources.declineSameTitle()
                restoring = withTimeout(20_000) { lookup.await() }
                commit.complete(Unit)
                browsing { it.opened?.added == true }
            } finally {
                commit.complete(Unit)
                held.release()
            }
            withTimeout(20_000) { restoring.join() }
            val shown = sources.state.value.browsing!!.opened!!
            assertTrue(shown.added)
            assertTrue(shown.matches.isEmpty())
            assertTrue(shown.keepsApart)
            assertNull(importedLink(edition))
        }
    }

    @Test
    fun decliningTheSameTitleAfterKeepingApartOffersTheMatchAgain() = sourcesTest {
        val edition = askAboutSameTitleAfterKeepingApart()
        sources.declineSameTitle()
        val shown = browsing { it.opened?.asksSameTitle == false }.opened!!
        assertFalse(shown.keepsApart)
        assertEquals(edition, shown.matches.single().editionId)
        assertNull(importedLink(edition))
    }

    @Test
    fun returningToReadyRestoresTheMatchBeforeReadCanStoreTheTitle() = sourcesTest {
        val edition = openMatch()
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        assertTrue(until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }.browsing!!.opened!!.matches.isEmpty())

        installed.value = ExtensionsState(loaded = true)
        val ready = until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }
        assertEquals(edition, ready.browsing!!.opened!!.matches.singleOrNull()?.editionId)
        sources.read("/b/1")
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        sources.confirmLink()
        until { it.notice != null }
        assertNotNull(importedLink(edition))
        assertEquals(edition, library.state.value.unlisted?.id)
    }

    @Test
    fun leavingReadyDropsAKeptApartChoiceThatStoredNothing() = sourcesTest {
        val edition = askAboutSameTitleAfterKeepingApart()
        val before = storedEditions()
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        val damaged = until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }.browsing!!.opened!!
        assertTrue(damaged.matches.isEmpty())
        assertFalse(damaged.keepsApart)
        assertFalse(damaged.asksSameTitle)

        installed.value = ExtensionsState(loaded = true)
        val ready = until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }.browsing!!.opened!!
        assertEquals(edition, ready.matches.singleOrNull()?.editionId)
        assertFalse(ready.keepsApart)
        assertEquals(before, storedEditions())
        assertNull(importedLink(edition))
    }

    @Test
    fun anAddRefusedForItsNameAfterTheSourceStoppedBeingReadyAsksNothing() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.chapters != null }
        sources.add()
        library { it.editions.isNotEmpty() }
        val source = setUp(1)
        sources.open(ListedTitle("/s/1", "title  1"), visit())
        browsing { it.opened?.chapters != null }
        val armed = AtomicBoolean(true)
        val adding = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        beforeLibrary = {
            if (armed.compareAndSet(true, false)) {
                adding.complete(Unit)
                go.await()
            }
        }
        val started = TimeSource.Monotonic.markNow()
        sources.add()
        withTimeout(20_000) { adding.await() }
        val add = assertNotNull(sources.currentOpeningEnd)
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        until { state -> state.sources.singleOrNull { it.id == source.id }?.standing == SourceStanding.ExtensionDamaged }
        go.complete(Unit)
        // The add's end shares the wait for its start with the half second its end was once watched for.
        withTimeout(20_500.milliseconds - started.elapsedNow()) { add() }
        val opened = sources.state.value.browsing!!.opened!!
        assertFalse(opened.added)
        assertEquals(1, library.openDatabase().read { it.series() }.size)
        assertFalse(opened.asksSameTitle)
    }

    @Test
    fun returningToReadyDoesNotOfferAMatchKeptApartFromAStoredEdition() = sourcesTest {
        val edition = openMatch()
        sources.read("/b/1")
        sources.keepApart()
        withTimeout(20_000) { library.reader.filterNotNull().first() }
        val stored = storedEditions()
        assertEquals(2, stored.size)
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }

        installed.value = ExtensionsState(loaded = true)
        val ready = until { it.sources.singleOrNull()?.standing == SourceStanding.Ready }.browsing!!.opened!!
        assertTrue(ready.matches.isEmpty())
        assertEquals(stored, storedEditions())
        assertNull(importedLink(edition))
    }

    @Test
    fun aReconnectedSourceCannotStoreAnEditionFromThePreviousConnection() = sourcesTest {
        val source = setUp()
        val pending = startLibraryLink()
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.link != null }
        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false); it.remote.setSourceEnabled(source.id, true) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.let { only -> only.connection != source.connection } == true }
        pending.agreement.awaitInvalidation()

        sources.read("/b/1")
        until { it.notice == SourceProblem.Unavailable.explanation() }
        sources.dismissNotice()
        sources.add()
        until { it.notice == SourceProblem.Unavailable.explanation() }
        val stored = library.openDatabase().read { reader -> reader.series().flatMap { reader.editions(it.id) } }
        assertEquals(listOf(pending.editionId), stored.map { it.id })
        assertNull(importedLink(pending.editionId))
    }

    @Test
    fun readWaitsForTheLibraryLinkAndOpensItsChapter() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.linkToSource(PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.link != null }

        sources.read("/b/1")
        sources.confirmLink()

        until { it.notice != null }
        assertNotNull(importedLink(edition))
        val chapter = library { it.unlisted?.id == edition }.unlisted!!.chapters.single { it.title == "Name of /b/1" }
        assertEquals(chapter.id, withTimeout(20_000) { library.reader.first { it != null } }?.chapterId)
    }

    @Test
    fun addWaitsForAChosenMatchWithoutAddingIt() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        val pending = until { it.link != null }
        assertTrue(pending.browsing!!.opened!!.matches.isEmpty())
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }

        sources.add()
        sources.confirmLink()

        val said = until { it.notice != null }.notice
        assertTrue("Add to library" in said.orEmpty(), said)
        assertNotNull(importedLink(edition))
        assertTrue(library { it.activity == null }.editions.isEmpty())
    }

    @Test
    fun aRunningUnreadableExtensionCanBrowseButCannotOfferAMatch() = sourcesTest {
        val source = setUp()
        seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Unreadable)))
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionUnreadable }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        assertTrue(browsing { it.opened?.chapters != null }.opened!!.matches.isEmpty())
    }

    @Test
    fun aDamagedExtensionWithdrawsAnOpenMatch() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        val changed = until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }
        assertTrue(changed.browsing!!.opened!!.matches.isEmpty())
        sources.linkMatch(edition)
        sources.add(allowSameTitle = true)
        browsing { it.opened?.added == true }
        assertNull(sources.state.value.link)
    }

    @Test
    fun aSearchResultEndsTheLibraryLinkWhenItsSourceIsConnectedAgain() = sourcesTest {
        val source = setUp()
        val pending = startLibraryLink()
        sources.search("Title")
        val result = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        sources.openFound(result.source, result.entries.single())
        browsing { it.opened?.link != null }

        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false); it.remote.setSourceEnabled(source.id, true) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.let { only -> only.connection != source.connection } == true }
        pending.agreement.awaitInvalidation()
        assertNull(sources.state.value.link)
        assertNull(sources.state.value.browsing?.opened?.link)
        sources.confirmLink()
        assertNull(importedLink(pending.editionId))
    }

    @Test
    fun aSearchResultCannotStartALibraryLinkWithADamagedExtension() = sourcesTest {
        setUp()
        val pending = startLibraryLink()
        sources.search("Title")
        val result = found { it.sources.singleOrNull()?.status == PageStatus.More }.sources.single()
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }

        sources.openFound(result.source, result.entries.single())
        assertNull(browsing { it.opened?.chapters != null }.opened?.link)
        assertFalse(pending.agreement.active)
        assertEquals(SourceLinkRefusal.NotEligible.words, sources.state.value.notice)
        assertNull(importedLink(pending.editionId))
    }

    @Test
    fun aLibraryLinkCannotStartAVisitWithADamagedExtension() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        val pending = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
        sources.linkToSource(pending)
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Damaged)))
        until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionDamaged }

        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        val shown = browsing { it.opened?.chapters != null }.opened!!
        assertNull(shown.link)
        assertEquals(SourceLinkRefusal.NotEligible.words, sources.state.value.notice)
        assertFalse(pending.agreement.active)
        sources.confirmLink()
        assertNull(importedLink(edition))
    }

    @Test
    fun confirmingAsTheExtensionBecomesUnreadableExplainsWhyTheLinkEnded() = sourcesTest {
        val source = setUp()
        val pending = startLibraryLink()
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.link != null }

        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        // Confirm on the publication itself, before the publisher ends the visit.
        val confirmation = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            val changed = sources.state.first { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionUnreadable }
            assertNotNull(changed.link)
            sources.confirmLink()
            sources.state.value
        }
        installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Unreadable)))
        val refused = withTimeout(20_000) { confirmation.await() }
        assertEquals(SourceLinkRefusal.NotEligible.words, refused.notice)
        assertFalse(pending.agreement.active)
        assertNull(sources.state.value.link)
        assertNull(sources.state.value.browsing?.opened?.link)
        assertNull(importedLink(pending.editionId))
    }

    @Test
    fun aLateListingSkipsTheOfferLookupWhenItsExtensionIsUnreadable() {
        val driver = RestoreDriver()
        sourcesTest(driver = driver) {
            val source = setUp()
            val pending = startLibraryLink()
            sources.chooseLinkSource(source.id)
            browsing { it.titles.isNotEmpty() }
            val listed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val chapters = server.chapters
            server.chapters = { title ->
                val result = chapters(title)
                listed.complete(Unit)
                release.await()
                result
            }
            val lookups = AtomicInteger()
            try {
                sources.open(ListedTitle("/s/1", "Title 1"), visit())
                withTimeout(20_000) { listed.await() }
                val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
                installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Unreadable)))
                pending.agreement.awaitInvalidation()
                driver.beforeReceipt = { lookups.incrementAndGet() }
            } finally {
                release.complete(Unit)
            }
            val shown = browsing { it.opened?.chapters != null }.opened!!
            assertEquals(0, lookups.get())
            assertNull(shown.link)
            assertNull(shown.linkRefusal)
            assertNull(importedLink(pending.editionId))
        }
    }

    @Test
    fun anOfferReadBeforeAnAccountChangeCannotReappearAfterIt() {
        val counted = CompletableDeferred<Unit>()
        // The library's thread once the read committed: what it hands back to the controller next waits here.
        val committedOn = AtomicReference<Thread?>()
        val heldBack = CompletableDeferred<Pair<CoroutineContext, Runnable>>()
        val tasks = RunningTasks()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val holding = committedOn.compareAndSet(Thread.currentThread(), null) && heldBack.complete(context to block)
                if (!holding) Dispatchers.Default.dispatch(context, tasks.counted(block))
            }
        }
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                val db = BundledSQLiteDriver().open(fileName)
                return object : SQLiteConnection by db {
                    private var readingChapters = false

                    override fun prepare(sql: String): SQLiteStatement {
                        if ("FROM imported_chapter i LEFT JOIN reading_progress" in sql) readingChapters = true
                        val statement = db.prepare(sql)
                        if (sql != "COMMIT" || !readingChapters) return statement
                        readingChapters = false
                        return object : SQLiteStatement by statement {
                            override fun step() = statement.step().also {
                                // The caller suspended for this read, so its result comes back through a dispatch.
                                tasks.awaitNone()
                                committedOn.set(Thread.currentThread())
                                counted.complete(Unit)
                            }
                        }
                    }
                }
            }
        }
        sourcesTest(driver = driver, dispatcher = dispatcher) {
            val source = setUp()
            val edition = seedImported()
            val pending = PendingSourceLink(edition, null, library { it.loaded }.listingVersion, Agreement())
            sources.linkToSource(pending)
            until { it.linkSourceSelection == LinkSourceSelection.Choosing }
            sources.chooseLinkSource(source.id)
            browsing { it.titles.isNotEmpty() }
            val opened = visit()
            sources.open(ListedTitle("/s/1", "Title 1"), opened)
            val openingEnd = checkNotNull(sources.currentOpeningEnd)
            withTimeout(20_000) { counted.await() }
            val (context, continuation) = withTimeout(20_000) { heldBack.await() }
            withTimeout(20_000) { gateway.changeSecret(source.id, "another") }
            withTimeout(20_000) { pending.agreement.awaitInvalidation() }
            Dispatchers.Default.dispatch(context, continuation)
            withTimeout(20_000) { openingEnd() }
            // Another account is not the one the title was found as: the visit ends, and nothing it read comes back.
            val after = browsing { it.visit != opened }
            assertNull(after.opened)
            assertNull(sources.state.value.link)
            sources.open(ListedTitle("/s/1", "Title 1"), after.visit)
            val shown = browsing { it.opened?.chapters != null }.opened!!
            assertNull(shown.link)
            assertNull(shown.linkRefusal)
            assertNull(importedLink(edition))
        }
    }

    @Test
    fun addingAMatchAlreadyInTheLibraryDoesNotSuggestAddingItAgain() = sourcesTest {
        val source = setUp()
        val edition = seedImported(added = true)
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.add()
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        sources.confirmLink()
        assertEquals("Linked “Imported title” to its source.", until { it.notice != null }.notice)
        assertNotNull(importedLink(edition))
        assertEquals(edition, library { it.activity == null }.editions.single().id)
    }

    @Test
    fun choosingAMatchDispatchesItsLookupOutsideTheControllerLock() {
        val dispatcher = CountingDispatcher()
        sourcesTest(dispatcher = dispatcher) {
            val source = setUp()
            val edition = seedImported()
            sources.browse(source.id)
            browsing { it.titles.isNotEmpty() }
            sources.open(ListedTitle("/s/1", "Title 1"), visit())
            browsing { it.opened?.matches?.isNotEmpty() == true }

            val lock = checkNotNull(sources.privateField("lock"))
            val caller = Thread.currentThread()
            val held = CompletableDeferred<Boolean>()
            dispatcher.onDispatch = {
                if (Thread.currentThread() === caller) held.complete(Thread.holdsLock(lock))
            }
            sources.linkMatch(edition)
            assertFalse(withTimeout(20_000) { held.await() })
            browsing { it.opened?.link != null }
        }
    }

    @Test
    fun aLinkIsOfferedForTheTitleThePersonFound() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        val version = library { it.loaded }.listingVersion

        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())

        val opened = browsing { it.opened?.link != null }.opened!!
        assertEquals(edition, opened.link!!.editionId)
        assertEquals(SourceLinkCounts(matched = 1, added = 1, missing = 0), opened.link!!.counts)
        assertEquals(1, opened.link!!.collectionNumber)
        // Nothing is stored until the person confirms.
        assertNull(importedLink(edition))
        assertEquals(emptyList(), library { it.loaded }.editions)
    }

    @Test
    fun aRefusedOfferSaysWhyTheTitleCantBeLinked() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        val version = library { it.loaded }.listingVersion
        // The source already has an edition under the series key, so no link could be written.
        rawExecute(
            library.databasePath,
            "INSERT INTO series (id, title) VALUES ('owner-series', 'Owner')",
            "INSERT INTO edition (id, series_id) VALUES ('owner', 'owner-series')",
            "INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added) " +
                "VALUES ('owner', '${source.id.value}', '/s/1', NULL, 1, 1)",
        )

        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())

        val opened = browsing { it.opened?.linkRefusal != null }.opened!!
        assertEquals(SourceLinkRefusal.KeptSeparately, opened.linkRefusal)
        assertNull(opened.link)
    }

    @Test
    fun keepingTheTitlesApartLetsAddStoreTheSourceEdition() = sourcesTest {
        val source = setUp()
        seedImported()
        // No link is being set up, so Read or Add asks about the title the backup has.
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }

        sources.keepApart()
        sources.add(allowSameTitle = true)

        val stored = library { it.editions.isNotEmpty() }
        assertEquals(listOf("Title 1"), stored.editions.map { it.seriesTitle })
        assertTrue(browsing { it.opened?.added == true }.opened!!.added)
    }

    @Test
    fun anAccountSwitchMidDialogEndsTheVisit() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        val version = library { it.loaded }.listingVersion
        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.link != null }

        gateway.changeSecret(source.id, "another")

        // Another account is not the one that found the title: the visit is over, so nothing links.
        until { it.link == null }
        sources.confirmLink()
        library { it.activity == null }
        assertNull(importedLink(edition))
    }

    @Test
    fun aLinkChosenWhileReadingOpensThatChapterInTheLinkedTitle() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }

        sources.read("/b/1")
        // Read stores nothing while the question is open.
        assertEquals(emptyList(), library { it.loaded }.editions)
        sources.linkMatch(edition)

        // Choosing a match asks first: the counts and the notes, then the write on the person's word.
        val choice = browsing { it.opened?.link != null }.opened!!.link!!
        assertEquals(SourceLinkCounts(matched = 1, added = 1, missing = 0), choice.counts)
        assertNull(importedLink(edition))
        sources.confirmLink()

        // The chapter the person asked to read opens where the title was linked.
        val opening = withTimeout(20_000) { library.reader.first { it != null } }
        library { it.activity == null }
        assertNotNull(importedLink(edition))
        // The title outside the library shows the chapter it opened, under the backup's name.
        val shown = withTimeout(20_000) { library.state.first { it.unlisted?.id == edition } }.unlisted!!
        assertEquals(shown.chapters.single { it.title == "Name of /b/1" }.id, opening?.chapterId)
    }

    @Test
    fun aChapterOnlyTheSourceListsOpensOnceItsTitleIsLinked() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }

        // The backup has /b/1 only, and the source lists /b/1 and /b/2.
        sources.read("/b/2")
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        sources.confirmLink()

        val opening = withTimeout(20_000) { library.reader.first { it != null } }
        library { it.activity == null }
        // The chapter the source added has the name the source gave it, and it is what opened.
        val shown = withTimeout(20_000) { library.state.first { it.unlisted?.id == edition } }.unlisted!!
        assertEquals(shown.chapters.single { it.title == "Two" }.id, opening?.chapterId)
    }

    @Test
    fun aRefusedLinkSaysSoAndOpensNothing() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.read("/b/1")
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        // Another edition of this source takes the series before the person confirms.
        rawExecute(
            library.databasePath,
            "INSERT INTO series (id, title) VALUES ('owner-series', 'Owner')",
            "INSERT INTO edition (id, series_id) VALUES ('owner', 'owner-series')",
            "INSERT INTO remote_edition (edition_id, source_instance_id, series_key, edition_key, refreshed_at, added) " +
                "VALUES ('owner', '${source.id.value}', '/s/1', NULL, 1, 1)",
        )

        sources.confirmLink()

        val said = until { it.notice != null }.notice
        assertEquals("The title is kept separately in this library.", said)
        assertFalse("Add to library" in said.orEmpty(), said)
        assertNull(library.reader.value)
        library { it.activity == null }
        assertNull(importedLink(edition))
    }

    @Test
    fun aLinkVisitEndsWhenItsSourceGetsAnotherAccount() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        val version = library { it.loaded }.listingVersion
        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.link != null }

        gateway.changeSecret(source.id, "another")

        // The visit is over: the person has to ask again, and confirming now writes nothing.
        until { it.link == null }
        val closed = browsing { it.opened?.link == null }
        assertNull(closed.opened?.link)
        sources.confirmLink()
        library { it.activity == null }
        assertNull(importedLink(edition))
    }

    @Test
    fun leavingATitleEndsTheLinkThatTitleChose() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        val chosen = assertNotNull(until { it.link != null }.link)
        browsing { it.opened?.link != null }

        // Going back to the list leaves the link that was chosen for the title.
        sources.open(null, visit())
        until { it.browsing?.opened == null }
        assertFalse(chosen.agreement.active)

        // So the next title that matches asks about it again, rather than Add storing it beside the first.
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
    }

    @Test
    fun browsingAMissingSourceCannotDetachAWriteFromItsVisit() = sourcesTest(links = { GatedLinks(it.gateway).also { held -> gated = held } }) {
        val source = setUp()
        val active = library.openDatabase().read { it.activation.record(KOMGA).active }!!
        val pending = startLibraryLink()
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.link != null }
        val gate = assertNotNull(gated)
        try {
            sources.confirmLink()
            withTimeout(20_000) { gate.entered.await() }
            sources.browse(SourceInstanceId("missing"))
            assertTrue(pending.agreement.active)
            installed.value = ExtensionsState(loaded = true, extensions = listOf(ExtensionStatus(KOMGA, active = active, standing = Standing.Unreadable)))
            until { it.sources.singleOrNull()?.standing == SourceStanding.ExtensionUnreadable }
            pending.agreement.awaitInvalidation()
        } finally {
            gate.gate.complete(Unit)
        }
        library { it.activity == null }
        assertNull(importedLink(pending.editionId))
    }

    @Test
    fun leavingTheSourceKeepsAnUnconfirmedLibraryLink() = sourcesTest {
        val source = setUp()
        val pending = startLibraryLink()
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }

        sources.browse(null)

        assertNull(sources.state.value.browsing)
        assertTrue(sources.state.value.link === pending)
        assertTrue(pending.agreement.active)
    }

    @Test
    fun leavingTheSourceEndsAnUnconfirmedMatchLink() = sourcesTest {
        val edition = openMatch()
        sources.linkMatch(edition)
        val pending = assertNotNull(sources.state.value.link)
        assertTrue(pending.agreement.active)

        sources.browse(null)

        assertNull(sources.state.value.browsing)
        assertNull(sources.state.value.link)
        assertFalse(pending.agreement.active)
    }

    @Test
    fun leavingWhileALinkWaitsToBeWrittenRefusesIt() = sourcesTest(links = { GatedLinks(it.gateway).also { held -> gated = held } }) {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        val gate = assertNotNull(gated)

        sources.confirmLink()
        withTimeout(20_000) { gate.entered.await() }
        // The person leaves the source while the link waits for the database to take it.
        sources.browse(null)
        gate.gate.complete(Unit)

        val said = until { it.notice != null }.notice
        assertEquals("The library changed, so the title wasn't linked. Try again.", said)
        library { it.activity == null }
        assertNull(importedLink(edition))
    }

    @Test
    fun openingAnotherTitleWhileALinkWaitsToBeWrittenRefusesIt() = sourcesTest(links = { GatedLinks(it.gateway).also { held -> gated = held } }) {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        val gate = assertNotNull(gated)

        sources.confirmLink()
        withTimeout(20_000) { gate.entered.await() }
        // The person opens another title before the write checks the agreement, which leaves the window.
        sources.open(ListedTitle("/s/2", "Title 2"), visit())
        gate.gate.complete(Unit)

        val said = until { it.notice != null }.notice
        assertEquals("The library changed, so the title wasn't linked. Try again.", said)
        library { it.activity == null }
        assertNull(importedLink(edition))
    }

    @Test
    fun theMatchPathsVisitEndsWhenItsSourceIsConnectedAgain() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        val chosen = assertNotNull(until { it.link != null }.link)
        browsing { it.opened?.link != null }

        // Connected again, under a new connection, which the listing was not asked under.
        library.openDatabase().write { it.remote.setSourceEnabled(source.id, false); it.remote.setSourceEnabled(source.id, true) }
        extensionsChanged()
        until { it.sources.singleOrNull()?.let { only -> only.connection != source.connection } == true }

        // The offer and the dialog go with the visit, and so does the agreement behind them.
        val closed = browsing { it.opened?.link == null }
        assertNull(closed.opened?.link)
        assertNull(until { it.link == null }.link)
        chosen.agreement.awaitInvalidation()
    }

    @Test
    fun theMatchPathsVisitEndsWhenItsSourceIsTurnedOff() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        val chosen = assertNotNull(until { it.link != null }.link)
        browsing { it.opened?.link != null }

        sources.setEnabled(source.id, false)
        until { it.sources.singleOrNull()?.standing == SourceStanding.Off }

        val closed = browsing { it.opened?.link == null }
        assertNull(closed.opened?.link)
        assertNull(until { it.link == null }.link)
        chosen.agreement.awaitInvalidation()
    }

    @Test
    fun aFailedOfferLookupSaysTheTitleCannotBeLinked() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        // Leave collection lookup intact, but break chapter lookup before browsing starts its reads.
        rawExecute(library.databasePath, "DROP TABLE imported_chapter")
        val version = library { it.loaded }.listingVersion
        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())

        // Nothing escapes, and the title says it can't be linked, naming nothing.
        val opened = browsing { it.opened?.linkRefusal != null }.opened!!
        assertEquals(SourceLinkRefusal.NotEligible.words, opened.linkRefusal!!.words)
        assertFalse(opened.loading)
        assertNull(opened.link)
    }

    @Test
    fun leavingATitleForgetsWhatReadAskedFor() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.read("/b/1")

        // Leaving the title ends what Read asked for.
        sources.open(null, visit())
        until { it.browsing?.opened == null }
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        sources.confirmLink()

        // This confirmation's own answer, said only after anything Read asked for was opened.
        assertEquals("Linked “Imported title” to its source.", until { it.notice != null }.notice)
        library { it.activity == null }
        assertNotNull(importedLink(edition))
        // The stale chapter key opened nothing.
        assertNull(library.reader.value)
    }

    @Test
    fun cancellingTheMatchWritesNothing() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }
        sources.read("/b/1")

        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        sources.cancelLink()

        until { it.link == null }
        library { it.activity == null }
        assertNull(importedLink(edition))
        assertNull(library.reader.value)
    }

    @Test
    fun aLinkChosenWhileAddingSaysWhereToAddIt() = sourcesTest {
        val source = setUp()
        val edition = seedImported()
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        browsing { it.opened?.matches?.isNotEmpty() == true }

        sources.add(allowSameTitle = true)
        assertEquals(emptyList(), library { it.loaded }.editions)
        sources.linkMatch(edition)
        browsing { it.opened?.link != null }
        sources.confirmLink()

        // The add stops, and the person is told where to add the title instead.
        val said = until { it.notice != null }.notice
        assertNotNull(said)
        assertTrue("Add to library" in said, said)
        library { it.activity == null }
        assertNotNull(importedLink(edition))
        assertEquals(emptyList(), library { it.loaded }.editions)
    }

    @Test
    fun aHiddenMatchIsNeverMentioned() = unavailableMatch(hidden = true)

    @Test
    fun aRemovedMatchIsNeverMentioned() = unavailableMatch(hidden = false)

    private fun unavailableMatch(hidden: Boolean) = sourcesTest {
        val source = setUp()
        val edition = seedImported(added = false)
        if (hidden) {
            rawExecute(
                databasePath,
                "INSERT INTO category (id, name, hidden) VALUES ('private', 'Private', 1)",
                "INSERT INTO edition_category (edition_id, category_id) VALUES ('${edition.value}', 'private')",
            )
        } else {
            rawExecute(databasePath, "UPDATE edition SET removed_at = 1 WHERE id = '${edition.value}'")
        }
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())
        assertTrue(browsing { it.opened?.chapters != null }.opened!!.matches.isEmpty())
        sources.browse(null)

        val version = library { it.loaded }.listingVersion

        sources.linkToSource(PendingSourceLink(edition, null, version, Agreement()))
        until { it.linkSourceSelection == LinkSourceSelection.Choosing }
        sources.chooseLinkSource(source.id)
        browsing { it.titles.isNotEmpty() }
        sources.open(ListedTitle("/s/1", "Title 1"), visit())

        val opened = browsing { it.opened?.chapters != null }.opened!!
        assertEquals(emptyList(), opened.matches)
        assertNull(opened.link)
        assertEquals(SourceLinkRefusal.NotEligible, opened.linkRefusal)
    }
}

internal suspend fun Agreement.awaitInvalidation() {
    withTimeout(20_000) { while (active) yield() }
}
