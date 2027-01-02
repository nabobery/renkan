package app.renkan.activation

import app.renkan.catalog.CatalogAddress
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogResponse
import app.renkan.catalog.CatalogTransport
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.PackageHost
import app.renkan.catalog.RepositoryController
import app.renkan.catalog.RepositoryFetcher
import app.renkan.catalog.SourceId
import app.renkan.catalog.gzip
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RepositoryId
import app.renkan.source.DesktopGuest
import app.renkan.source.HelperLauncher
import app.renkan.source.HelperLimits
import app.renkan.source.HelperProcess
import app.renkan.source.HelperSupervisor
import app.renkan.source.SourceBroker
import app.renkan.source.SourceRelay
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.relativeTo
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Signed JARs of this module's test classes, made at run time with a key made for the run and never kept.
 * They stand in for a repository's packages, and nothing else runs their code but a helper.
 */
internal class FixtureJars(directory: Path) {
    private val key = SignedJarFixtures.key(directory)
    val signer: Sha256 = SignedJarFixtures.digest(key.certificate.encoded)

    /**
     * Version [versionCode] of [packageName]: every class below [classes] in the compiled classes that hold
     * [beside], started from [entryClass], with [resources] beside them.
     */
    fun jar(
        packageName: String,
        versionCode: Long,
        entryClass: String,
        classes: String,
        resources: Map<String, ByteArray> = emptyMap(),
        beside: Class<*> = FixtureJars::class.java,
    ): ByteArray {
        val xml = SignedJarFixtures.xml.replace("app.example.one", packageName).replace("android:versionCode=\"20\"", "android:versionCode=\"$versionCode\"")
            .replace("keiyoushi.source.Generated", entryClass)
        val payload = LinkedHashMap<String, ByteArray>()
        payload[SignedJarFixtures.XML] = xml.encodeToByteArray()
        payload += classFiles(Path.of(beside.protectionDomain.codeSource.location.toURI()), classes)
        payload += resources
        return SignedJarFixtures.zip(SignedJarFixtures.signed(key, payload))
    }

    private fun classFiles(root: Path, prefix: String): Map<String, ByteArray> {
        val below = root.resolve(prefix)
        val files = Files.walk(below).use { paths -> paths.filter { it.isRegularFile() && it.toString().endsWith(".class") }.sorted().toList() }
        check(files.isNotEmpty()) { "No classes below $prefix." }
        return files.associate { it.relativeTo(root).invariantSeparatorsPathString to Files.readAllBytes(it) }
    }
}

/**
 * Drives desktop extensions end to end on a disposable library database and package store: a repository
 * that lists the fixtures a test [publish]es, the real repository and extension controllers, the JAR
 * inspector, [DesktopTrial] and a supervisor whose helpers [launcher] starts. It serves the repository
 * itself, so nothing of it leaves the machine.
 */
internal class DesktopExtensionBench private constructor(
    val db: LibraryDatabase,
    directory: Path,
    launcher: HelperLauncher,
    limits: HelperLimits,
    private val signer: Sha256,
) {
    /** One version a repository lists, with the one source it should create. */
    class Listing(val packageName: String, val versionCode: Long, val sourceId: Long, val jar: ByteArray, val language: String = "en")

    @Volatile
    var listings: List<Listing> = emptyList()

    /**
     * What the library held for each package just before Renkan first wrote to each helper, which is the trial or
     * open frame. It shows what was recorded before the helper could read anything, not that the helper read it.
     */
    val recordsAtFirstFrame = ConcurrentLinkedQueue<Map<String, ActivationRecord>>()

    /** Every helper the bench started, in order. */
    val helpers = CopyOnWriteArrayList<WatchedHelper>()

    /** The source helpers [open] started, which [close] ends. */
    private val opened = CopyOnWriteArrayList<DesktopGuest>()

    /** One helper: everything it sent Renkan, and when the supervisor ended it and when the system confirmed it gone. */
    class WatchedHelper internal constructor(val process: HelperProcess) {
        val sent = HelperIngress()

        @Volatile
        var killed: TimeMark? = null
            private set

        @Volatile
        var confirmed: TimeMark? = null
            private set

        internal fun kill() {
            if (killed == null) killed = TimeSource.Monotonic.markNow()
            process.killTree()
        }

        internal fun awaitExit(timeout: Duration): Boolean = process.awaitExit(timeout).also { if (it && confirmed == null) confirmed = TimeSource.Monotonic.markNow() }

        /** How long the system took to confirm the helper gone once the supervisor ended it, or null until both happened. */
        val endTook: Duration?
            get() {
                val ended = killed ?: return null
                val gone = confirmed ?: return null
                return ended.elapsedNow() - gone.elapsedNow()
            }
    }

    private val transport = object : CatalogTransport {
        override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse {
            val listed = listings
            if (address.text == INDEX) {
                return CatalogResponse.Body(
                    gzip(
                        CatalogFixtures.store(
                            listed.map {
                                CatalogFixtures.extension(
                                    it.packageName, listOf(CatalogFixtures.source(it.sourceId, name = "Fixture", language = it.language)),
                                    apkUrl = "", jarUrl = jarUrl(it), versionCode = it.versionCode,
                                )
                            },
                            signingKey = signer.hex,
                        ),
                    ),
                )
            }
            // Anything else, such as a repository a test planted, finds nothing there.
            return listed.firstOrNull { jarUrl(it) == address.text }?.let { CatalogResponse.Body(it.jar) } ?: CatalogResponse.Redirect(null)
        }
    }

    private fun jarUrl(listing: Listing) = "$ORIGIN/${listing.packageName}-${listing.versionCode}.jar"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val files: PackageFiles = PackageFiles.desktop(directory)
    val supervisor = HelperSupervisor(Watched(launcher), limits)
    private val fetcher = RepositoryFetcher(transport)
    val repositories = RepositoryController({ db }, scope, fetcher, PackageHost.Desktop)
    val extensions = ExtensionController({ db }, repositories.state, scope, files, fetcher, JarPackageInspector, DesktopTrial(files, supervisor))

    /**
     * Notes the library's records just before Renkan first writes to a helper, keeps everything the helper sends
     * Renkan, and notes when the supervisor ends it and when the system confirms it gone.
     */
    private inner class Watched(private val launcher: HelperLauncher) : HelperLauncher {
        override fun start(): HelperProcess {
            val process = launcher.start()
            val watched = WatchedHelper(process).also(helpers::add)
            val noted = AtomicBoolean()
            val output = object : FilterOutputStream(process.output) {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (noted.compareAndSet(false, true)) recordsAtFirstFrame += runBlocking { db.read { it.activation.records() } }
                    out.write(bytes, offset, length)
                }

                override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)
            }
            val input = watched.sent.relay(process.input)
            return object : HelperProcess by process {
                override val input: InputStream = input
                override val output: OutputStream = output
                override fun killTree() = watched.kill()
                override fun awaitExit(timeout: Duration) = watched.awaitExit(timeout)
            }
        }
    }

    suspend fun addRepository(): RepositoryId {
        repositories.add(INDEX)
        return withTimeout(LIMIT) { repositories.state.first { state -> state.repositories.any { it.address == INDEX && it.published != null && !it.refreshing } } }
            .repositories.single { it.address == INDEX }.id
    }

    suspend fun refresh(id: RepositoryId) {
        val before = db.read { it.catalog.repository(id) }!!.snapshot
        repositories.refresh(id)
        withTimeout(LIMIT) { repositories.state.first { state -> state.repositories.none { it.refreshing } && db.read { it.catalog.repository(id) }!!.snapshot > before } }
    }

    suspend fun status(packageName: String, condition: (ExtensionStatus) -> Boolean): ExtensionStatus =
        withTimeout(LIMIT) { extensions.state.first { state -> state.of(packageName)?.let(condition) == true } }.of(packageName)!!

    /** Installs what the repository lists as [packageName], approving it when asked, and returns how that ended. */
    suspend fun install(id: RepositoryId, packageName: String): ExtensionStatus {
        extensions.install(id, packageName)
        val asked = status(packageName) { it.step == null && (it.question != null || it.problem != null || it.active != null) }
        asked.question?.let { extensions.answer(packageName, it, allow = true) }
        return status(packageName) { it.step == null && it.question == null }
    }

    suspend fun record(packageName: String): ActivationRecord = db.read { it.activation.record(packageName) }

    /**
     * Starts the active version's source [sourceId] in a new helper, as a source runner will, with its
     * requests made by [broker], and waits until it opened.
     */
    suspend fun open(packageName: String, sourceId: Long, broker: SourceBroker): Pair<DesktopGuest, SourceRelay> {
        val active = checkNotNull(record(packageName).active) { "$packageName has no active version." }
        val jar = checkNotNull(JarPackageInspector.snapshot(files, active)) { "The active version no longer passes its checks." }
        val guest = supervisor.start().also(opened::add)
        val relay = SourceRelay(guest, broker, 20.seconds, imageDeadline = { delay(it) })
        relay.awaitOpen(guest.open(SourceId(sourceId), emptyMap(), jar, relay), 20.seconds)
        return guest to relay
    }

    /**
     * Ends every source helper [open] started, also one a failed test left running, and waits for its verdict, which
     * comes once its launcher exited, so the next launch can take the launcher's lock. Then it closes the rest, and
     * fails if the system did not confirm a helper gone.
     */
    suspend fun close() {
        var confirmed = true
        withTimeout(LIMIT) {
            opened.forEach { guest ->
                guest.end()
                confirmed = guest.awaitExit() && confirmed
                guest.awaitVerdict()
            }
            extensions.close()
            repositories.close()
        }
        scope.cancel()
        db.close()
        check(confirmed) { "The system did not confirm a source helper gone." }
    }

    companion object {
        const val ORIGIN = "https://fixtures.example"
        const val INDEX = "$ORIGIN/index.pb"
        private val LIMIT = 60.seconds

        suspend fun open(path: String, directory: Path, launcher: HelperLauncher, signer: Sha256, limits: HelperLimits = HelperLimits()): DesktopExtensionBench =
            DesktopExtensionBench(LibraryDatabase.open(path, PackageFormat.Jar), directory, launcher, limits, signer).also { bench ->
                withTimeout(LIMIT) { bench.extensions.state.first { it.loaded } }
            }
    }
}
