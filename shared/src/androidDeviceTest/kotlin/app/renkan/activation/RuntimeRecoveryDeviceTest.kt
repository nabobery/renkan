package app.renkan.activation

import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.catalog.CatalogAddress
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogResponse
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.CatalogTransport
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.FolderChildren
import app.renkan.library.access.GrantStore
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.LocalDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LibraryWriter
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.reader.AndroidPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.source.FixtureSource
import app.renkan.source.KeyStoreCheck
import app.renkan.source.SourceController
import app.renkan.source.SourceFailure
import app.renkan.source.SourceGateway
import app.renkan.source.SourceProblem
import app.renkan.source.SourceSecrets
import app.renkan.source.SourceSessions
import app.renkan.source.SourceStanding
import app.renkan.source.SourcesState
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Recovers the Runtime with the device's own database, files and isolated process.
 *
 * Its packages hold this test's code and no signature, so what an inspection would find of them is
 * scripted, and so is what downloading them returns. Each version of the Runtime registers another
 * module version, which says whose code ran.
 */
class RuntimeRecoveryDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "runtime-recovery").apply {
        deleteRecursively()
        check(mkdirs())
    }
    private val packages = File(root, "packages")
    private val key = Sha256("ab".repeat(32))
    private val runtime = RuntimePackage.NAME
    private val extension = "app.example.fixture"

    /** An extension whose second version is the first one to use the Runtime. */
    private val updated = "app.example.updated"
    private val code: Map<String, ByteArray> = ZipFile(context.packageCodePath).use { zip ->
        zip.entries().asSequence().filter { Regex("""classes\d*\.dex""").matches(it.name) }.associate { entry -> entry.name to zip.getInputStream(entry).use { it.readBytes() } }
    }
    private val contents = listOf(runtime to 1L, runtime to 2L, extension to 1L, updated to 1L, updated to 2L).associateWith { (name, version) -> packed("$name $version") }
    private val digests = contents.mapValues { (_, bytes) -> MessageDigest.getInstance("SHA-256").apply { update(bytes) }.result() }
    private val listing = RemoteEditionListing("/series/1", "Seed", listOf(RemoteChapterListing("/1", "One", "1")))
    private val now = Instant.fromEpochSeconds(1)

    /** The test's code with [marker] beside it, which alone tells two packages apart. */
    private fun packed(marker: String): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            for ((name, content) in code + ("marker" to marker.encodeToByteArray())) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    @AfterTest
    fun deleteFiles() {
        root.walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    private val inspector = PackageInspector { file ->
        val digest = digestOf(file)
        digests.entries.firstOrNull { it.value == digest }?.key?.let { (name, version) ->
            val entry = when {
                name != runtime -> FixtureSource::class.java
                version == 1L -> FixtureRuntime::class.java
                else -> NewerFixtureRuntime::class.java
            }
            InspectedPackage(name, version, "1.6", setOf(key), digest, ContentWarning.Safe, listOf(entry.name), usesRuntime = name == extension || name == updated && version == 2L, format = PackageFormat.Apk)
        }
    }

    private inner class App(val db: LibraryDatabase, val extensions: ExtensionController) {
        suspend fun status(packageName: String, condition: (ExtensionStatus) -> Boolean): ExtensionStatus = withTimeout(60.seconds) {
            extensions.state.first { state -> state.extensions.any { it.packageName == packageName && condition(it) } }
        }.extensions.single { it.packageName == packageName }

        suspend fun record() = db.read { it.activation.record(runtime) }
        suspend fun ticket(source: SourceInstanceId) = db.read { it.remote.sourceTicket(source) }

        /** The version of the module the fixture extension was started beside. */
        suspend fun moduleBesideTheExtension(): Int {
            extensions.check(extension)
            status(extension) { it.step == null && it.sources != null }
            return report!!.modules.single().api
        }
    }

    /** What the last trial reported. */
    @Volatile
    private var report: TrialReport? = null

    private var ran = 0

    /** Runs [body] as one run of the app would, over the same database and files as the one before. */
    private fun app(body: suspend App.() -> Unit) = runBlocking {
        val db = LibraryDatabase.open(File(root, "library.db").path, PackageFormat.Apk)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = object : CatalogTransport {
            override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse =
                address.text.split('/').takeLast(2).let { (name, version) -> CatalogResponse.Body(contents.getValue(name to version.toLong())) }
        }
        val isolated = IsolatedTrial(context)
        val extensions = ExtensionController(
            { db }, MutableStateFlow(RepositoriesState()), scope, files(), RepositoryFetcher(transport), inspector,
            PackageTrial { tried, beside -> isolated.run(tried, beside).also { report = it; ran++ } },
        )
        try {
            withTimeout(60.seconds) { extensions.state.first { it.loaded } }
            App(db, extensions).body()
        } finally {
            extensions.close()
            scope.cancel()
            db.close()
        }
    }

    private fun files() = PackageFiles.android(packages.toPath(), contents.values.maxOf { it.size })

    private fun version(repository: RepositoryId, name: String, code: Long) = PackageApproval(repository, name, key, code, digests.getValue(name to code), PackageFormat.Apk)

    /** Stores the fixture extension and the Runtime in [versions], the last of which is active, and sets up a source of the extension. */
    private fun stored(vararg versions: Long): Pair<RepositoryId, SourceInstanceId> = runBlocking {
        val db = LibraryDatabase.open(File(root, "library.db").path, PackageFormat.Apk)
        try {
            contents.values.forEach { bytes -> files().add { bytes.inputStream() } }
            db.write { writer ->
                val repository = writer.catalog.addRepository("https://fixture.example/index.pb")
                val listed = listOf(listed(runtime, versions.last(), 7), listed(extension, 1, FixtureSource.ID))
                writer.catalog.activateCatalog(writer.catalog.beginRefresh(repository), SourceCatalog(CatalogRepository("Fixture", "", key.hex, "", null, null), listed, null), now)
                for (approved in versions.map { version(repository, runtime, it) } + version(repository, extension, 1)) {
                    writer.activation.startProbe(approved, snapshot = 1)
                    writer.activation.activate(approved)
                }
                repository to writer.remote.addSource(
                    SourceConfiguration(extension, SourceId(FixtureSource.ID)), SourceOrigin(repository, key), SourceLabels("Fixture", "en"),
                )
            }
        } finally {
            db.close()
        }
    }

    private fun listed(name: String, code: Long, source: Long) = CatalogPackage(
        name = name, packageName = name, apkUrl = "https://fixture.example/$name/$code", iconUrl = "", jarUrl = "", extensionLibrary = "1.6", versionCode = code,
        versionName = "1.6.$code", contentWarning = ContentWarning.Safe,
        sources = listOf(CatalogSource(SourceId(source), "Fixture", "en", "https://fixture.example", emptyList(), null)),
    )

    private fun fileOf(code: Long, name: String = runtime) = File(packages, "${digests.getValue(name to code).hex}.apk")

    private fun damage(code: Long, name: String = runtime) = fileOf(code, name).run {
        assertTrue(setWritable(true))
        writeText("damaged")
    }

    @Test
    fun aDamagedVersionGivesWayToTheOneBeforeItAndEndsEarlierRequests() {
        val (repository, source) = stored(1, 2)
        app { assertEquals(4, moduleBesideTheExtension()) }
        val before = storedTicket(source)
        damage(2)
        app {
            val status = status(runtime) { true }
            assertEquals(version(repository, runtime, 1), status.active)
            assertEquals(ExtensionProblem.Restored(2), status.problem)
            assertEquals(3, moduleBesideTheExtension())

            val fresh = ticket(source)
            assertNotEquals(before, fresh)
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.addEdition(before, listing, now) } }
            assertEquals(RemoteAddOutcome.Added, db.write { it.remote.addEdition(fresh, listing, now) }.outcome)
        }
    }

    @Test
    fun theOnlyVersionIsRepairedByInstallingItAgainAndKeepsRequests() {
        val (repository, source) = stored(1)
        val before = storedTicket(source)
        damage(1)
        app {
            assertEquals(Standing.Damaged, status(runtime) { true }.standing)
            extensions.install(repository, runtime)
            val repaired = status(runtime) { it.step == null && it.standing == Standing.Usable }
            assertEquals(null, repaired.problem)
            assertEquals(1, ran)
            assertEquals(ActivationRecord(active = version(repository, runtime, 1)), record())
            assertEquals(3, moduleBesideTheExtension())
            assertEquals(before, ticket(source))
        }
    }

    @Test
    fun aTrialThatDidNotFinishLeavesTheVersionInUse() {
        val (repository, source) = stored(1)
        val before = runBlocking {
            withDatabase { db ->
                db.write { it.activation.startProbe(version(repository, runtime, 2), snapshot = 1) }
                db.read { it.remote.sourceTicket(source) }
            }
        }
        app {
            val status = status(runtime) { true }
            assertEquals(version(repository, runtime, 1), status.active)
            assertEquals(ExtensionProblem.Interrupted(2), status.problem)
            assertEquals(0, ran)
            assertEquals(before, ticket(source))
            assertEquals(3, moduleBesideTheExtension())
        }
    }

    @Test
    fun aVersionThatCannotBeReadForNowIsKept() {
        val (repository, source) = stored(1, 2)
        val before = storedTicket(source)
        val kept = ActivationRecord(active = version(repository, runtime, 2), lastGood = version(repository, runtime, 1))
        assertTrue(fileOf(2).setReadable(false))
        assertFalse(fileOf(2).canRead())
        app {
            assertEquals(Standing.Unreadable, status(runtime) { true }.standing)
            assertEquals(kept, record())
        }
        assertTrue(fileOf(2).setReadable(true))
        app {
            assertEquals(Standing.Usable, status(runtime) { true }.standing)
            assertEquals(kept, record())
            assertEquals(before, ticket(source))
            assertEquals(4, moduleBesideTheExtension())
        }
    }

    /** The sources as the app shows them, over the database and extensions of one run. [starts] counts how often one was about to start. */
    private inner class Shown(val sources: SourceController, val starts: AtomicInteger) {
        suspend fun until(condition: (SourcesState) -> Boolean): SourcesState = withTimeout(60.seconds) { sources.state.first(condition) }
        suspend fun standing(expected: SourceStanding) = withTimeoutOrNull(60.seconds) { sources.state.first { it.sources.singleOrNull()?.standing == expected } }?.sources?.single()
            ?: fail("Expected $expected, but was ${sources.state.value.sources.map { it.standing }}")

        /** Why browsing [source] lists nothing, since no source gets to run here. Its titles and its filters are both asked for, so this waits for both. */
        suspend fun problem(source: SourceInstanceId): SourceProblem? {
            sources.browse(source)
            return until { it.browsing?.problem != null && it.browsing?.offersProblem != null }.browsing?.problem.also { sources.browse(null) }
        }
    }

    private suspend fun App.shown(body: suspend Shown.() -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starts = AtomicInteger()
        val secrets = object : SourceSecrets {
            override suspend fun read(id: SourceInstanceId): String? = null
            override suspend fun write(id: SourceInstanceId, secret: String) = Unit
            override suspend fun delete(id: SourceInstanceId) = Unit
            override suspend fun checkKeyStore() = KeyStoreCheck.Ready
        }
        val sessions = SourceSessions({ starts.incrementAndGet(); throw SourceFailure(SourceProblem.Unreachable) }, scope)
        val gateway = SourceGateway({ db }, sessions, { extensions }, secrets)
        val reading = PageReading(ReaderResources(ReaderLimits.Android, ArchiveStaging(File(root, "pages").toPath(), 1)), AndroidPageImaging())
        // Opens chapters and refreshes editions, which nothing here does, so it has a database of its own.
        val library = LibraryController(File(root, "unused.db").path, PackageFormat.Apk, NoDocuments, NoDocuments, NoDocuments, scope)
        val sources = SourceController({ db }, gateway, secrets, library, reading, MutableStateFlow(RepositoriesState()), extensions.state, scope)
        try {
            Shown(sources, starts).body()
        } finally {
            sources.close()
            library.close()
            scope.cancel()
        }
    }

    private object NoDocuments : LocalDocuments, ChapterPicker, GrantStore {
        override suspend fun children(folder: LocalDocument, limit: Int): FolderChildren = error("unused")
        override suspend fun index(document: LocalDocument, indexer: LocalChapterIndexer): ChapterIndex = error("unused")
        override suspend fun locate(reference: String, grant: String?, isFolder: Boolean): LocalDocument? = null
        override suspend fun pickArchive(): LocalDocument? = null
        override suspend fun pickFolder(): LocalDocument? = null
        override fun held(): Set<String> = emptySet()
        override fun release(grant: String) = Unit
    }

    private fun LibraryWriter.publish(repository: RepositoryId, code: Long) =
        catalog.activateCatalog(catalog.beginRefresh(repository), SourceCatalog(CatalogRepository("Fixture", "", key.hex, "", null, null), listOf(listed(updated, code, FixtureSource.ID)), null), now)

    @Test
    fun aSourceSaysThatItsUpdatedExtensionNeedsTheRuntimeUntilTheVersionBeforeIsBack() {
        val (repository, source) = runBlocking {
            contents.filterKeys { it.first == updated }.values.forEach { bytes -> files().add { bytes.inputStream() } }
            withDatabase { db ->
                db.write { writer ->
                    val repository = writer.catalog.addRepository("https://fixture.example/index.pb")
                    writer.publish(repository, 1)
                    writer.activation.startProbe(version(repository, updated, 1), snapshot = 1)
                    writer.activation.activate(version(repository, updated, 1))
                    repository to writer.remote.addSource(SourceConfiguration(updated, SourceId(FixtureSource.ID)), SourceOrigin(repository, key), SourceLabels("Fixture", "en"))
                }
            }
        }
        app {
            shown {
                standing(SourceStanding.Ready)
                assertEquals(SourceProblem.Unreachable, problem(source))
                val startedBefore = starts.get()
                assertTrue(startedBefore > 0)

                db.write { it.publish(repository, 2) }
                extensions.install(repository, updated)
                assertEquals(null, status(updated) { it.step == null && (it.active?.versionCode == 2L || it.problem != null) }.problem)
                assertEquals(1, ran)
                assertEquals(source, standing(SourceStanding.RuntimeUnsupported).id)
                assertEquals(SourceProblem.RuntimeUnsupported, problem(source))
                assertEquals(startedBefore, starts.get())
            }
        }
        ran = 0
        app {
            shown {
                assertEquals(listOf(source to SourceStanding.RuntimeUnsupported), until { it.loaded }.sources.map { it.id to it.standing })
                assertEquals(0, starts.get())
                assertEquals(0, ran)
            }
        }
        damage(2, updated)
        app {
            val status = status(updated) { true }
            assertEquals(version(repository, updated, 1), status.active)
            assertEquals(ExtensionProblem.Restored(2), status.problem)
            shown {
                assertEquals(listOf(source to SourceStanding.Ready), until { it.loaded }.sources.map { it.id to it.standing })
                assertEquals(SourceProblem.Unreachable, problem(source))
                assertTrue(starts.get() > 0)
            }
        }
    }

    private fun storedTicket(source: SourceInstanceId) = runBlocking { withDatabase { db -> db.read { it.remote.sourceTicket(source) } } }

    private suspend fun <T> withDatabase(body: suspend (LibraryDatabase) -> T): T {
        val db = LibraryDatabase.open(File(root, "library.db").path, PackageFormat.Apk)
        return try {
            body(db)
        } finally {
            db.close()
        }
    }
}

/** A later version of [FixtureRuntime], with another version of its module. */
class NewerFixtureRuntime : SourceFactory {
    init {
        System.getProperties()[RuntimePackage.REGISTRATION] = mapOf("versionName" to "2", "apis" to mapOf("images" to 4), "minApis" to mapOf("images" to 2), "entries" to mapOf("images" to Any()))
    }

    override fun createSources(): List<Source> = emptyList()
}
