package app.renkan.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.activation.ActivePackages
import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages
import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.RemoteEdition
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLinkFixture
import app.renkan.library.storage.SourceLinkOffer
import app.renkan.library.storage.SourceLinkRefusal
import app.renkan.library.storage.SourceLinkRequest
import app.renkan.library.storage.SourceProfileId
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.sourceLinkCounts
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.source.FakeRunner
import app.renkan.source.FakeSecrets
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.ListedTitle
import app.renkan.source.ListedTitles
import app.renkan.source.ScriptedServer
import app.renkan.source.SourceFixture
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.sourceIds
import app.renkan.source.SourceGateway
import app.renkan.source.SourcePage
import app.renkan.source.SourceSessions
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Linking a title that came from a backup to a source, as an action of the library: when it may run,
 * what it checks again in its write, what it says, and what it leaves when it refuses.
 */
class LinkSourceTest {

    private object NoPicker : ChapterPicker {
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
    }

    /** Runs the write as the source would, then loses the answer, as a response that never arrives. */
    private class LostResponse(val links: RemoteLinks) : RemoteLinks {
        override suspend fun <T> linkFrom(link: SourceLinkRequest, write: (LibraryWriter) -> T): T {
            links.linkFrom(link, write)
            throw IOException("The answer was lost.")
        }
    }

    /** Writes the link, then leaves a library whose link cannot be read back. */
    private class UnreadableLinks(val links: RemoteLinks, val databasePath: String) : RemoteLinks {
        val writes = AtomicInteger()

        override suspend fun <T> linkFrom(link: SourceLinkRequest, write: (LibraryWriter) -> T): T {
            val written = links.linkFrom(link, write)
            writes.incrementAndGet()
            rawExecute(databasePath, "DROP TABLE imported_edition")
            return written
        }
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

    private class Fixture(val root: Path, val links: ((Fixture) -> RemoteLinks)?, driver: SQLiteDriver) {
        val databasePath: String = root.resolve("library.db").toString()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = ScriptedServer().apply {
            titles = { _, _ -> ListedTitles(listOf(ListedTitle(SourceLinkFixture.series, "Seed")), hasMore = false) }
            chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "One", 1f))) }
            pages = { listOf(SourcePage(0, "/p", null)) }
            image = { TestImages.png(10, 10) }
        }
        val secrets = FakeSecrets()
        val gateway = SourceGateway(
            { library.openDatabase() },
            SourceSessions(FakeRunner { server }, scope),
            { ActivePackages { _, _ -> SourceFixture.code() } },
            secrets,
        )

        val library: LibraryController = LibraryController(
            databasePath = databasePath,
            packageFormat = PackageFormat.Apk,
            documents = PathDocuments(),
            picker = NoPicker,
            grants = NoGrants,
            scope = scope,
            indexer = LocalChapterIndexer(),
            afterCommit = {},
            links = links?.invoke(this) ?: gateway,
            open = { LibraryDatabase.open(it, driver, PackageFormat.Apk) },
        )

        /** A configured source whose ID the imported title's source key states, and its edition. */
        suspend fun seed(): EditionId {
            val source = withLibrary(databasePath) { db -> db.addSource(sourceIds[0]) }
            secrets.kept[source] = "key"
            val editions = SourceLinkFixture.restore(
                databasePath,
                listOf(
                    SourceLinkFixture.title(
                        seriesKey = SourceLinkFixture.series,
                        sourceKey = sourceIds[0].value.toString(),
                        chapters = listOf(SourceLinkFixture.chapter("/b/1")),
                    ),
                ),
            )
            return editions.getValue(SourceLinkFixture.series)
        }

        /** Two titles of one collection: an outside one, and a member no link touches. */
        suspend fun seedTwo(): Pair<EditionId, EditionId> {
            val source = withLibrary(databasePath) { db -> db.addSource(sourceIds[0]) }
            secrets.kept[source] = "key"
            val editions = SourceLinkFixture.restore(
                databasePath,
                listOf(
                    SourceLinkFixture.title(
                        seriesKey = SourceLinkFixture.series,
                        sourceKey = sourceIds[0].value.toString(),
                        added = false,
                        chapters = listOf(SourceLinkFixture.chapter("/b/1")),
                    ),
                    SourceLinkFixture.title(
                        seriesKey = "${SourceLinkFixture.series}/second",
                        sourceKey = sourceIds[0].value.toString(),
                        shown = "Second title",
                        chapters = listOf(SourceLinkFixture.chapter("/b/2")),
                    ),
                ),
            )
            return editions.getValue(SourceLinkFixture.series) to editions.getValue("${SourceLinkFixture.series}/second")
        }

        suspend fun source(): SourceInstanceId = withLibrary(databasePath) { db -> db.read { it.remote.sources() } }.single().id

        suspend fun chapters(edition: EditionId): List<ChapterId> =
            withLibrary(databasePath) { db -> db.read { reader -> reader.chapters(edition).map { it.id } } }

        /** The listing the person found, with the permission, account and sites it was asked under. */
        suspend fun found(edition: EditionId, instance: SourceInstanceId? = null, series: String = SourceLinkFixture.series): SourceLinkRequest {
            val source = instance ?: source()
            val listed = gateway.chapters(source, ListedTitle(series, "Seed"))
            val imported = withLibrary(databasePath) { db -> db.read { reader -> reader.imports.chapters(edition).map { it.facts.key } } }
            return SourceLinkRequest(
                edition, source, listed.account, listed.sites, listed.ticket, listed.listing, sourceLinkCounts(imported, listed.listing),
            )
        }

        suspend fun idle(): LibraryState = withTimeout(20_000) { library.state.first { it.loaded && it.activity == null } }

        /** Links [request] and says what this call did, in the words the library gives it. */
        suspend fun link(request: SourceLinkRequest, hiddenCategory: CategoryId? = null, version: Long? = null): String =
            library.linkSource(request, hiddenCategory, version ?: idle().listingVersion, Agreement()).words

        suspend fun stored(edition: EditionId): RemoteEdition? = withLibrary(databasePath) { db -> db.read { it.remote.remoteEdition(edition) } }
    }

    private var gated: GatedLinks? = null
    private var unreadable: UnreadableLinks? = null

    private fun test(
        links: ((Fixture) -> RemoteLinks)? = null,
        driver: SQLiteDriver = BundledSQLiteDriver(),
        body: suspend Fixture.() -> Unit,
    ) {
        val root = Files.createTempDirectory("renkan-link-source").toRealPath()
        try {
            runBlocking {
                withTimeout(120_000) {
                    val fixture = Fixture(root, links, driver)
                    try {
                        // The library opens its file once; a second opener waits until it did.
                        fixture.idle()
                        fixture.body()
                    } finally {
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
    fun aLinkStoresWhatThePersonConfirmedAndSaysSo() = test {
        val edition = seed()

        val notice = link(found(edition))

        assertEquals("Linked “Imported title” to its source.", notice)
        assertEquals(source(), stored(edition)?.sourceId)
        assertEquals(emptyList(), integrityProblems(databasePath))
    }

    @Test
    fun aLinkWhoseCountsAreNotTheOnesThePersonConfirmedIsRefused() = test {
        val edition = seed()
        val request = found(edition)
        val shown = request.counts.copy(added = request.counts.added + 1)

        val notice = link(request.copy(counts = shown))

        assertEquals("The library changed, so the title wasn't linked. Try again.", notice)
        assertEquals(null, stored(edition))
        assertEquals("Linked “Imported title” to its source.", link(request))
    }

    @Test
    fun aLinkAskedForWhileAnotherRunsSaysThatItDidNotStart() = test(links = { GatedLinks(it.gateway).also { gate -> gated = gate } }) {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion
        val gate = assertNotNull(gated)

        val first = scope.async { library.linkSource(request, null, shown, Agreement()) }
        withTimeout(20_000) { gate.entered.await() }

        // The second call is its own answer, not the first one's notice.
        assertEquals(SourceLinkOutcome.NotStarted, library.linkSource(request, null, shown, Agreement()))
        gate.gate.complete(Unit)
        assertIs<SourceLinkOutcome.Linked>(first.await())
    }

    @Test
    fun aLinkSaysItIsLinkedWhenTheAnswerWasLostAfterTheWrite() = test(links = { LostResponse(it.gateway) }) {
        val edition = seed()

        val outcome = library.linkSource(found(edition), null, idle().listingVersion, Agreement())

        // The read-back is what decides, so a lost answer still says the title is linked.
        assertIs<SourceLinkOutcome.Linked>(outcome)
        assertEquals("Linked “Imported title” to its source.", outcome.words)
        assertEquals(source(), stored(edition)?.sourceId)
    }

    @Test
    fun aLinkWhoseReadBackFailsSaysItCouldNotConfirmAndIsNotTriedAgain() =
        test(links = { UnreadableLinks(it.gateway, it.databasePath).also { links -> unreadable = links } }) {
            val edition = seed()

            val outcome = library.linkSource(found(edition), null, idle().listingVersion, Agreement())

            // The write may have happened, and only a later look can tell. It is said, and nothing is tried again.
            assertIs<SourceLinkOutcome.Unknown>(outcome)
            assertEquals(
                "Renkan couldn't confirm whether the title was linked. Check the library before linking again.",
                outcome.words,
            )
            assertEquals(1, assertNotNull(unreadable).writes.get())
        }

    @Test
    fun aLinkStoppedBeforeItsWriteSaysThatItDidNotStart() = test {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion

        // The library stops before the link it admitted reaches its write.
        scope.cancel()
        val outcome = library.linkSource(request, null, shown, Agreement())

        assertEquals(SourceLinkOutcome.NotStarted, outcome)
        // Nothing is written, and the library is left waiting for no action.
        assertNull(library.state.value.activity)
        assertNull(stored(edition))
    }

    @Test
    fun aLinkRefusesWhenTheListingChangedAfterThePersonAgreed() = test {
        val edition = seed()
        val request = found(edition)

        val notice = link(request, version = idle().listingVersion - 1)

        assertEquals("The library changed, so the title wasn't linked. Try again.", notice)
        assertNull(stored(edition))
    }

    @Test
    fun aLinkAskedForAfterClosingBeganIsNotTakenUp() = test {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion
        library.closeInBackground().join()

        // Nothing is admitted once closing began, and the call says so rather than waiting for a notice.
        assertEquals(SourceLinkOutcome.NotStarted, library.linkSource(request, null, shown, Agreement()))
        assertNull(stored(edition))
    }

    @Test
    fun aSecondLinkIsNotTakenUpWhileOneRuns() = test(links = { GatedLinks(it.gateway).also { gate -> gated = gate } }) {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion
        val gate = assertNotNull(gated)

        val running = scope.launch { library.linkSource(request, null, shown, Agreement()) }
        withTimeout(20_000) { gate.entered.await() }

        assertEquals(LibraryActivity.Linking, library.state.value.activity)
        // Asked for while one runs, a link is not taken up behind it.
        assertEquals(SourceLinkOutcome.NotStarted, library.linkSource(request, null, shown, Agreement()))
        gate.gate.complete(Unit)
        running.join()

        assertEquals(source(), stored(edition)?.sourceId)
    }

    @Test
    fun closingWaitsForALinkItAdmittedAndRefusesIt() = test(links = { GatedLinks(it.gateway).also { gate -> gated = gate } }) {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion
        val gate = assertNotNull(gated)
        val running = scope.async { library.linkSource(request, null, shown, Agreement()) }
        withTimeout(20_000) { gate.entered.await() }

        val closing = library.closeInBackground()

        // The action is still running, so closing waits for it.
        assertFalse(closing.isCompleted)
        gate.gate.complete(Unit)
        closing.join()

        // Closing after the person agreed refuses the link, and says what this call did.
        assertEquals("The library changed, so the title wasn't linked. Try again.", running.await().words)
        assertNull(stored(edition))
    }

    @Test
    fun aLinkSaysThatTheTitleIsKeptSeparatelyWhenThatSourceHasIt() = test {
        val edition = seed()
        val request = found(edition)
        SourceLinkFixture.seedOwner(databasePath, request.source, "member")

        val notice = link(request)

        assertEquals("The title is kept separately in this library.", notice)
        assertNull(stored(edition))
    }

    @Test
    fun anAccountSwitchBetweenTheListingAndTheWriteRefusesTheLink() = test {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion
        // Another account ends every session and every listing of this source.
        gateway.changeSecret(request.source, "another")

        val refused = library.linkSource(request, null, shown, Agreement())

        assertEquals("The source changed, so the title wasn't linked. Try again.", refused.words)
        assertNull(stored(edition))
    }

    @Test
    fun aReconnectionBetweenTheListingAndTheWriteRefusesTheLink() = test {
        val edition = seed()
        val request = found(edition)
        val shown = idle().listingVersion
        // The source is connected again, so the listing belongs to the connection before it.
        withLibrary(databasePath) { db -> db.write { it.remote.endPermission(request.source) } }

        val refused = library.linkSource(request, null, shown, Agreement())

        assertEquals("The source changed, so the title wasn't linked. Try again.", refused.words)
        assertNull(stored(edition))
    }

    @Test
    fun eachListingLooksUpTheCollectionOnceEvenBeforeItsFirstLink() {
        val lookups = AtomicInteger()
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                val db = BundledSQLiteDriver().open(fileName)
                return object : SQLiteConnection by db {
                    override fun prepare(sql: String): SQLiteStatement {
                        if ("FROM imported_edition" in sql && "JOIN remote_edition" in sql && "source_instance_id" in sql) {
                            lookups.incrementAndGet()
                        }
                        return db.prepare(sql)
                    }
                }
            }
        }
        test(driver = driver) {
            val source = library.openDatabase().addSource()
            secrets.kept[source] = "key"
            val titles = listOf(SourceLinkFixture.series, "/second", "/third").map {
                SourceLinkFixture.title(seriesKey = it, sourceKey = sourceIds.first().value.toString())
            }
            val editions = SourceLinkFixture.restore(databasePath, titles)
            lookups.set(0)
            library.showStored(null)
            assertEquals(1, lookups.get())
            assertEquals(listOf(null, null, null), idle().editions.map { it.importedSource })

            link(found(editions.getValue(SourceLinkFixture.series)))
            lookups.set(0)
            library.showStored(null)
            assertEquals(1, lookups.get())
            assertEquals(listOf(source, source, source), idle().editions.map { it.importedSource })
        }
    }

    @Test
    fun aTitleThatIsNotLinkedSaysWhichSourceItsCollectionFollows() = test {
        val (linked, member) = seedTwo()

        link(found(linked))

        val state = withTimeout(20_000) { library.state.first { it.loaded && it.categoriesCurrent } }
        assertEquals(source(), state.editions.single { it.id == member }.importedSource)
        // The title the link wrote says the same, and that it is the linked one.
        val outside = library.outsideTitles(null, 0).rows.single { it.editionId == linked }
        assertEquals(source(), outside.follows)
        assertTrue(outside.linked)
    }

    @Test
    fun aSiteTheListingWasAskedUnderThatIsNoLongerApprovedRefusesTheLink() = test {
        val edition = seed()
        val request = found(edition).copy(sites = setOf(SiteOrigin.stored("https://library.example")))

        val notice = link(request)

        assertEquals("The source changed, so the title wasn't linked. Try again.", notice)
        assertNull(stored(edition))
    }

    @Test
    fun aListingRecordsTheSitesItWasAskedUnder() = test {
        val edition = seed()
        val source = source()

        // A source on a server uses no site, and its stored sites say so.
        assertEquals(emptySet(), withLibrary(databasePath) { db -> db.read { it.remote.siteOrigins(source) } })
        assertEquals(emptySet(), found(edition).sites)
    }

    @Test
    fun theFirstLinkDecidesBetweenTwoValidSourcesForOneCollection() = test {
        val (edition, other) = seedTwo()
        val first = found(edition)
        val another = library.openDatabase().write { writer ->
            val stored = assertNotNull(writer.remote.source(first.source))
            writer.remote.addSource(stored.configuration.copy(profile = SourceProfileId("second")), writer.approveExtension(), stored.labels)
        }
        secrets.kept[another] = "other-key"
        server.chapters = { ListedChapters("Second", listOf(ListedChapter("/b/2", "Two", 2f))) }
        val second = found(other, another, "${SourceLinkFixture.series}/second")
        for (request in listOf(first, second)) {
            assertIs<SourceLinkOffer.Offer>(library.sourceLinkOffer(request.editionId, request.source, request.listing, null))
        }

        assertIs<SourceLinkOutcome.Linked>(library.linkSource(first, null, idle().listingVersion, Agreement()))
        assertIs<SourceLinkOutcome.Refused>(library.linkSource(second, null, idle().listingVersion, Agreement()))
        assertEquals(first.source, stored(edition)?.sourceId)
        assertEquals(first.source, library.importedCollectionOf(other)?.follows)
        assertNull(stored(other))
    }

    @Test
    fun everyRefusalKeepsItsOwnWordsAndNamesNothing() {
        val unconfirmed = "Renkan couldn't confirm whether the title was linked. Check the library before linking again."
        // Every answer a person reads about a link: the offers that refuse it, and what the call itself did.
        val words = SourceLinkRefusal.entries.map { it.words } + listOf(
            SourceLinkOutcome.NotStarted.words,
            SourceLinkOutcome.Unknown(unconfirmed).words,
        )

        assertEquals(words.distinct(), words)
        assertEquals(
            listOf(
                "The title is kept separately in this library.",
                "No chapter of the source is a chapter of the title.",
                "The title can't be linked to this source.",
                "The library changed, so the title wasn't linked. Try again.",
                "The library is busy with something else, so the title wasn't linked. Try again.",
                unconfirmed,
            ),
            words,
        )
        for (word in words) {
            for (named in listOf(SourceLinkFixture.series, "/b/1", "library.example", "Imported title")) assertFalse(named in word, word)
        }
    }
}
