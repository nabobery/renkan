package app.renkan.source

import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.RuntimePackage
import app.renkan.library.index.ByteArraySink
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.TestImages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.approveExtension
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** What recovering a package means for a source, its requests and the chapters read from it. */
class RuntimeRecoveryTest {
    private val listing = RemoteEditionListing("/series/1", "Seed", listOf(RemoteChapterListing("/b/1", "One", "1")))
    private val now = Instant.fromEpochSeconds(2)
    private val title = ListedTitle("/series/1", "Seed")
    private val images = listOf(TestImages.png(30, 40), TestImages.png(40, 30))

    private fun recoveryTest(body: suspend (LibraryDatabase) -> Unit) = libraryTest { path -> withLibrary(path) { body(it) } }

    private suspend fun LibraryDatabase.approveRuntime(vararg versions: Long) =
        versions.forEach { version -> write { it.approveExtension(RuntimePackage.NAME, versionCode = version) } }

    private suspend fun LibraryDatabase.activeRuntime() = read { it.activation.record(RuntimePackage.NAME).active }

    @Test
    fun goingBackToTheEarlierRuntimeEndsRequestsFromBefore() = recoveryTest { db ->
        db.approveRuntime(11, 12)
        val source = db.addSource()
        val ticket = db.read { it.remote.sourceTicket(source) }

        db.write { it.activation.recover(damaged = setOf(SourceFixture.digest(12))) }

        assertEquals(SourceFixture.digest(11), db.activeRuntime()?.digest)
        val fresh = db.read { it.remote.sourceTicket(source) }
        assertNotEquals(ticket, fresh)
        assertFailsWith<LibraryStaleStateException> { db.write { it.remote.addEdition(ticket, listing, now) } }
        assertEquals(RemoteAddOutcome.Added, db.write { it.remote.addEdition(fresh, listing, now) }.outcome)
    }

    @Test
    fun aRuntimeThatOnlyCouldNotBeReadKeepsRequests() = recoveryTest { db ->
        db.approveRuntime(11, 12)
        val source = db.addSource()
        val ticket = db.read { it.remote.sourceTicket(source) }

        db.write { it.activation.recover(damaged = emptySet(), unreadable = setOf(SourceFixture.digest(12))) }

        assertEquals(SourceFixture.digest(12), db.activeRuntime()?.digest)
        assertEquals(ticket, db.read { it.remote.sourceTicket(source) })
    }

    @Test
    fun repairingTheOnlyRuntimeWithTheSameVersionKeepsRequests() = recoveryTest { db ->
        db.approveRuntime(11)
        val source = db.addSource()
        val ticket = db.read { it.remote.sourceTicket(source) }
        val runtime = db.activeRuntime()!!

        db.write { it.activation.recover(damaged = setOf(runtime.digest)) }
        assertEquals(runtime, db.activeRuntime())
        db.write { writer ->
            writer.activation.startProbe(runtime, writer.catalog.repository(runtime.repositoryId!!)!!.snapshot)
            writer.activation.activate(runtime)
        }

        assertEquals(runtime, db.activeRuntime())
        assertEquals(ticket, db.read { it.remote.sourceTicket(source) })
    }

    private class Reading(private val db: LibraryDatabase, scope: CoroutineScope, server: ScriptedServer) {
        @Volatile var code: ActiveCode? = SourceFixture.code()
        val runner = FakeRunner { server }
        val secrets = FakeSecrets()
        val sessions = SourceSessions(runner, scope)
        val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> code } }, secrets)

        suspend fun revision(chapter: ChapterId): ManifestRevision = db.read { it.manifestRevisions(chapter).last() }

        suspend fun ChapterPages.bytes(chapter: ChapterId, index: Int): ByteArray =
            ByteArraySink().also { read(revision(chapter).pages[index], it) }.bytes()
    }

    private suspend fun reading(db: LibraryDatabase, body: suspend Reading.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = ScriptedServer().apply {
            titles = { _, _ -> ListedTitles(listOf(title), hasMore = false) }
            chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "One", 1f))) }
            pages = { List(images.size) { SourcePage(it, "/p$it", null) } }
            image = { images[it.index] }
        }
        try {
            Reading(db, scope, server).body()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun assertUnavailable(block: suspend () -> Unit) =
        assertEquals(SourceProblem.Unavailable, assertFailsWith<SourceFailure> { block() }.problem)

    @Test
    fun aSourceWithoutTheRuntimeReadsTheSamePagesOnceTheRuntimeWentBack() = recoveryTest { db ->
        db.approveRuntime(11, 12)
        val source = db.addSource()
        reading(db) {
            secrets.kept[source] = "key"
            val chapter = gateway.keepForReading(gateway.chapters(source, title), "/b/1")
            val before = gateway.open(chapter)
            images.forEachIndexed { index, image -> assertContentEquals(image, before.bytes(chapter, index)) }
            val stored = revision(chapter)

            db.write { it.activation.recover(damaged = setOf(SourceFixture.digest(12))) }
            gateway.endWhatIsNotPermitted()

            assertUnavailable { before.bytes(chapter, 0) }
            val after = gateway.open(chapter)
            images.forEachIndexed { index, image -> assertContentEquals(image, after.bytes(chapter, index)) }
            assertEquals(stored, revision(chapter))
            assertEquals(2, runner.started.size)
        }
    }

    @Test
    fun aDamagedFileStopsTheNextStartButNotASourceThatAlreadyRuns() = recoveryTest { db ->
        val source = db.addSource()
        reading(db) {
            secrets.kept[source] = "key"
            suspend fun ask() = gateway.titles(source, SourceQuery.Popular, 1)
            ask()

            code = null
            gateway.endWhatIsNotPermitted()
            assertEquals(listOf(title), ask().titles)
            assertEquals(1, runner.started.size)

            sessions.end { true }
            assertUnavailable { ask() }
            assertEquals(1, runner.started.size)

            code = SourceFixture.code()
            assertEquals(listOf(title), ask().titles)
            assertEquals(2, runner.started.size)
        }
    }
}
