package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionsState
import app.renkan.catalog.RepositoriesState
import app.renkan.library.LibraryController
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.library.index.TestImages
import app.renkan.source.SourceFixture.KOMGA
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.listExtension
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Sets up and browses scripted sources with the real gateway, library and database. */
class SourceControllerTest {
    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    private class Fixture(val root: Path) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = ScriptedServer().apply {
            titles = { _, page -> ListedTitles(listOf(ListedTitle("/s/$page", "Title $page")), hasMore = page < 2) }
            chapters = { ListedChapters(it.title, listOf(ListedChapter("/b/1", "One", 1f, null), ListedChapter("/b/2", "Two", 2f, null))) }
            pages = { listOf(SourcePage(0, "/p", null)) }
            image = { TestImages.png(30, 40) }
        }
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        /** Runs whenever the gateway turns to the library. */
        @Volatile var beforeLibrary: suspend () -> Unit = {}
        val gateway: SourceGateway = SourceGateway({ beforeLibrary(); library.openDatabase() }, SourceSessions(runner, scope), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)
        val library: LibraryController = LibraryController(
            root.resolve("library.db").toString(), PathDocuments(), NoPicker, NoGrants, scope,
            PageReading(ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE)), DesktopPageImaging()), gateway,
        )
        val installed = MutableStateFlow(ExtensionsState())
        val sources = SourceController(library::openDatabase, gateway, secrets, library, MutableStateFlow(RepositoriesState()), installed, scope)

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
        suspend fun library(condition: (LibraryState) -> Boolean): LibraryState = withTimeout(20_000) { library.state.first { it.loaded && condition(it) } }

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

    private fun sourcesTest(test: suspend Fixture.() -> Unit) {
        val root = Files.createTempDirectory("renkan-sources").toRealPath()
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
        assertEquals("the-key", secrets.kept[source.id])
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
        assertEquals("the-key", secrets.kept[first.id])
        val second = setUp(1)
        assertEquals(listOf(first.id, second.id), until { it.sources.size == 2 }.sources.map { it.id })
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
        sources.retry()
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
        sources.open(ListedTitle("/s/1", "Title 1"))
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
        sources.open(ListedTitle("/s/1", "title  1"))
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
    fun titleLeftWhileItIsAddedStillAppearsInTheLibrary() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"))
        browsing { it.opened?.chapters != null }
        val adding = CompletableDeferred<Unit>()
        val left = CompletableDeferred<Unit>()
        beforeLibrary = {
            adding.complete(Unit)
            left.await()
        }
        sources.add()
        withTimeout(20_000) { adding.await() }
        sources.open(null)
        left.complete(Unit)
        assertEquals("Title 1", library { it.editions.isNotEmpty() }.editions.single().seriesTitle)
        assertNull(sources.state.value.browsing!!.opened)
    }

    @Test
    fun checkForNewChaptersSaysWhatItFoundOrWhyNot() = sourcesTest {
        setUp()
        sources.open(ListedTitle("/s/1", "Title 1"))
        browsing { it.opened?.chapters != null }
        sources.add()
        val edition = library { it.editions.isNotEmpty() }.editions.single().id
        val before = server.chapters
        server.chapters = { title -> before(title).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "Three", 3f, null)) } }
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
    fun sourceOffOrWithoutItsExtensionEndsAndCanUseAnotherOneOnlyWhenChosen() = sourcesTest {
        val source = setUp()
        sources.setEnabled(source.id, false)
        until { it.sources.single().standing == SourceStanding.Off }
        assertFalse(runner.started.single().alive)
        sources.setEnabled(source.id, true)
        until { it.sources.single().standing == SourceStanding.Ready }

        val repository = library.openDatabase().read { it.catalog.repositories().single().id }
        library.openDatabase().write { it.catalog.removeRepository(repository) }
        extensionsChanged()
        until { it.sources.single().standing == SourceStanding.ExtensionMissing }
        approve(versionCode = 2, address = "https://other.example/index.pb")
        val offered = until { it.sources.single().standing is SourceStanding.OtherExtension }.sources.single()
        assertEquals("https://other.example/index.pb", assertIs<SourceStanding.OtherExtension>(offered.standing).address)
        sources.reconnect(offered.copy(connection = offered.connection - 1))
        assertTrue("changed meanwhile" in until { it.notice != null }.notice!!)
        sources.reconnect(offered)
        assertEquals(source.id, until { it.sources.single().standing == SourceStanding.Ready }.sources.single().id)
    }

    @Test
    fun sourceWithoutItsKeyAsksForOne() = sourcesTest {
        val source = setUp()
        secrets.kept.clear()
        extensionsChanged()
        until { it.sources.single().standing == SourceStanding.KeyMissing }
        sources.changeKey(source.id, "new-key")
        until { it.sources.single().standing == SourceStanding.Ready }
        sources.browse(null)
        assertNull(sources.state.value.browsing)
        sources.browse(source.id)
        browsing { it.titles.isNotEmpty() }
        assertEquals("new-key", runner.started.last().start.access.secret)
    }

    @Test
    fun checkAnsweredForTheKeyBeforeStoresNothingWhileThatKeyIsChanged() = sourcesTest {
        val source = setUp()
        sources.open(ListedTitle("/s/1", "Title 1"))
        browsing { it.opened?.chapters != null }
        sources.add()
        val edition = library { it.editions.isNotEmpty() }.editions.single().id
        val before = server.chapters
        val answered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        server.chapters = { title ->
            beforeLibrary = {
                answered.complete(Unit)
                released.await()
            }
            before(title).let { it.copy(chapters = it.chapters + ListedChapter("/b/3", "Three", 3f, null)) }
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
        assertEquals("new-key", secrets.kept[source.id])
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
        until { it.notice == null && it.sources.single().standing == SourceStanding.Ready }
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
        val offered = until { it.sources.single().standing is SourceStanding.OtherExtension }.sources.single()
        library.openDatabase().write { it.listExtension(versionCode = 3, address = address) }

        sources.reconnect(offered)
        val refused = until { it.notice != null }
        assertTrue("newer version" in refused.notice!!, refused.notice)
        assertIs<SourceStanding.OtherExtension>(refused.sources.single().standing)

        approve(versionCode = 3, address = address)
        sources.reconnect(offered)
        assertEquals(source.id, until { it.sources.single().standing == SourceStanding.Ready }.sources.single().id)
    }
}
