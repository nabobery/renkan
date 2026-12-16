package app.renkan.activation

import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.catalog.CatalogAddress
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogResponse
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.CatalogTransport
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.RemoteAddOutcome
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.RemoteEditionListing
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.source.FixtureSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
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

/**
 * Recovers the Runtime with the device's own database, files and isolated process.
 *
 * Its packages hold this test's code and no signature, so what an inspection would find of them is
 * scripted. Each version of the Runtime registers another module version, which says whose code ran.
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
    private val code: Map<String, ByteArray> = ZipFile(context.packageCodePath).use { zip ->
        zip.entries().asSequence().filter { Regex("""classes\d*\.dex""").matches(it.name) }.associate { entry -> entry.name to zip.getInputStream(entry).use { it.readBytes() } }
    }
    private val contents = listOf(runtime to 1L, runtime to 2L, extension to 1L).associateWith { (name, version) -> packed("$name $version") }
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
                name == extension -> FixtureSource::class.java
                version == 1L -> FixtureRuntime::class.java
                else -> NewerFixtureRuntime::class.java
            }
            InspectedPackage(name, version, "1.6", setOf(key), digest, ContentWarning.Safe, listOf(entry.name), usesRuntime = name == extension)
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
        val db = LibraryDatabase.open(File(root, "library.db").path)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = object : CatalogTransport {
            override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse =
                CatalogResponse.Body(contents.getValue(runtime to address.text.substringAfterLast('/').toLong()))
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

    private fun files() = PackageFiles(packages.toPath(), contents.values.maxOf { it.size })

    private fun version(repository: RepositoryId, name: String, code: Long) = PackageApproval(repository, name, key, code, digests.getValue(name to code))

    /** Stores the fixture extension and the Runtime in [versions], the last of which is active, and sets up a source of the extension. */
    private fun stored(vararg versions: Long): Pair<RepositoryId, SourceInstanceId> = runBlocking {
        val db = LibraryDatabase.open(File(root, "library.db").path)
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
        name = name, packageName = name, apkUrl = "https://fixture.example/$code", iconUrl = "", jarUrl = "", extensionLibrary = "1.6", versionCode = code,
        versionName = "1.6.$code", contentWarning = ContentWarning.Safe,
        sources = listOf(CatalogSource(SourceId(source), "Fixture", "en", "https://fixture.example", emptyList(), null)),
    )

    private fun fileOf(code: Long) = File(packages, "${digests.getValue(runtime to code).hex}.apk")

    private fun damage(code: Long) = fileOf(code).run {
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

    private fun storedTicket(source: SourceInstanceId) = runBlocking { withDatabase { db -> db.read { it.remote.sourceTicket(source) } } }

    private suspend fun <T> withDatabase(body: suspend (LibraryDatabase) -> T): T {
        val db = LibraryDatabase.open(File(root, "library.db").path)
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
