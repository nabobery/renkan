package app.renkan.library.offline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.activation.ActiveCode
import app.renkan.activation.ActivePackages
import app.renkan.activation.PackageApproval
import app.renkan.activation.PackageCode
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogRepository
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceOrigin
import app.renkan.library.storage.SourceServer
import app.renkan.source.FixtureSource
import app.renkan.source.KeyStoreCheck
import app.renkan.source.ListedTitle
import app.renkan.source.ServerSignIn
import app.renkan.source.SourceGateway
import app.renkan.source.SourceSecrets
import app.renkan.source.SourceSessions
import app.renkan.source.isolatedSessions
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

abstract class DownloadFixture {
    protected val context = InstrumentationRegistry.getInstrumentation().targetContext
    protected val root = File(context.cacheDir, "download-device").apply {
        deleteRecursively()
        check(mkdirs())
    }
    private val key = Sha256("ab".repeat(32))
    protected val image: ByteArray = ByteArrayOutputStream().also { bytes ->
        Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(20, 120, 220)) }.compress(Bitmap.CompressFormat.PNG, 100, bytes)
    }.toByteArray()
    protected val served = AtomicInteger()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    init {
        thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.onSuccess { thread(isDaemon = true) { runCatching { serve(it) } } } }
    }

    private fun serve(connection: Socket) = connection.use {
        it.getInputStream().bufferedReader().lineSequence().takeWhile(String::isNotEmpty).toList()
        served.incrementAndGet()
        val out = it.getOutputStream()
        out.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${image.size}\r\nConnection: close\r\n\r\n".encodeToByteArray())
        out.write(image)
    }

    @AfterTest
    fun stop() {
        server.close()
        root.deleteRecursively()
    }

    /** The fixture source as a server source, approved from a repository that lists it. */
    private suspend fun LibraryDatabase.addSource(): SourceInstanceId = write { writer ->
        val name = ServerSignIn.Komga.packageName
        val repository = writer.catalog.addRepository("https://fixture.example/index.pb")
        val listed = CatalogPackage(
            name = name, packageName = name, apkUrl = "https://fixture.example/$name/1", iconUrl = "", jarUrl = "", extensionLibrary = "1.6", versionCode = 1,
            versionName = "1.6.1", contentWarning = ContentWarning.Safe,
            sources = listOf(CatalogSource(SourceId(FixtureSource.ID), "Fixture", "en", "https://fixture.example", emptyList(), null)),
        )
        writer.catalog.activateCatalog(writer.catalog.beginRefresh(repository), SourceCatalog(CatalogRepository("Fixture", "", key.hex, "", null, null), listOf(listed), null), NOW)
        val approved = PackageApproval(repository, name, key, 1, Sha256("1".padStart(64, '0')), PackageFormat.Apk)
        writer.activation.startProbe(approved, snapshot = 1)
        writer.activation.activate(approved)
        writer.remote.addSource(
            SourceConfiguration(name, SourceId(FixtureSource.ID), SourceServer.parse("http://127.0.0.1:${server.localPort}")),
            SourceOrigin(repository, key),
            SourceLabels("Fixture", "en"),
        )
    }

    protected suspend fun seed(db: LibraryDatabase, gateway: SourceGateway): app.renkan.library.storage.ChapterId {
        val source = db.addSource()
        val edition = gateway.add(gateway.chapters(source, ListedTitle("/said", "Fixture title")), allowSameTitle = false).editionId
        return db.read { reader -> reader.remote.remoteChapters(edition).single { it.key == "/1" }.chapterId }
    }
}

internal val NOW = Instant.fromEpochSeconds(1)
internal val loopback = object : CurrentNetwork { override val kind = MutableStateFlow(NetworkKind.Unmetered) }

internal fun fixtureGateway(context: Context, db: LibraryDatabase, sessions: SourceSessions): SourceGateway {
    val secrets = object : SourceSecrets {
        override suspend fun read(id: SourceInstanceId): String = "device-test"
        override suspend fun write(id: SourceInstanceId, secret: String) = Unit
        override suspend fun delete(id: SourceInstanceId) = Unit
        override suspend fun checkKeyStore() = KeyStoreCheck.Ready
    }

    val code = ActiveCode(PackageCode(File(context.packageCodePath).toPath(), listOf(FixtureSource::class.java.name)), usesRuntime = false)
    return SourceGateway({ db }, sessions, { ActivePackages { _, _ -> code } }, secrets)
}

/**
 * Downloads one chapter through the real isolated process and request broker, from a server in this test's process,
 * with the device's own database and files, and checks what was kept.
 */
class DownloadDeviceTest : DownloadFixture() {
    @Test
    fun aChapterDownloadsThroughTheBrokerIntoFilesAndRows() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val db = LibraryDatabase.open(File(root, "library.db").path, PackageFormat.Apk)
        val sessions = isolatedSessions(context, scope, allowLoopbackHttp = true)
        try {
            val gateway = fixtureGateway(context, db, sessions)
            val chapter = seed(db, gateway)
            val folder = File(root, "offline").toPath()
            OfflineStore.open(folder, db).use { store ->
                val queue = DownloadQueue(db, gateway, ChapterDownloader(gateway, store, db), store, MutableStateFlow(true), loopback)
                db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, NOW) }
                val running = queue.start(scope)
                try {
                    withTimeout(120.seconds) { while (db.read { it.downloads.requestFor(chapter) } != null) delay(50) }
                } finally {
                    // The queue lets go of the store before it closes.
                    running.cancelAndJoin()
                }

                val revision = db.read { it.manifestRevisions(chapter).single() }
                val copy = assertNotNull(db.read { it.offline.copyOf(chapter, revision.id) })
                assertEquals(OfflineCopyState.Complete, copy.state)
                val pages = assertNotNull(db.read { it.offline.copy(copy.id) }).pages
                assertEquals(listOf(0), pages.map { it.ordinal })
                assertEquals(image.size.toLong(), pages.single().byteCount)
                val digest = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
                assertEquals(digest, revision.pages.single().contentSha256)
                assertContentEquals(image, folder.resolve(copy.id.value).resolve("0").toFile().readBytes())
                assertEquals(listOf("0"), folder.resolve(copy.id.value).toFile().list()!!.toList())
                assertEquals(1, served.get())
                assertEquals(null, queue.state.value.stopped)
            }
        } finally {
            try {
                // Unbinds the isolated process now, rather than leaving it to an idle wait that the scope would cancel.
                withContext(NonCancellable) { sessions.end { true } }
            } finally {
                scope.cancel()
                db.close()
            }
        }
    }
}
