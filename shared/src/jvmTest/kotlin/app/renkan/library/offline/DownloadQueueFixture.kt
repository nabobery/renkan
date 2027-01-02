package app.renkan.library.offline

import androidx.sqlite.SQLiteException
import app.renkan.activation.ActivePackages
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.TestImages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import app.renkan.source.DownloadSource
import app.renkan.source.FakeRunner
import app.renkan.source.FakeSecrets
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.ListedTitle
import app.renkan.source.ListedTitles
import app.renkan.source.ScriptedBody
import app.renkan.source.ScriptedServer
import app.renkan.source.SiteCookies
import app.renkan.source.SourceFixture
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceFixture.approveExtension
import app.renkan.source.SourceFixture.sourceIds
import app.renkan.source.SourceGateway
import app.renkan.source.SourcePage
import app.renkan.source.SourceSessions
import app.renkan.source.StreamingFakeSources
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A download queue over the real gateway, session sharing, library database and offline store, with scripted sources
 * whose responses stream as a server's do. Each source lists the chapters `/b/1` to `/b/4` of one title, each of three
 * pages. The queue's clock moves only when it waits, by what it waits for, and waits between the tries of a page are
 * recorded instead of waited.
 */
internal class QueueFixture(val db: LibraryDatabase, val path: String, val root: Path, val secrets: FakeSecrets = FakeSecrets()) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val title = ListedTitle("/series/1", "Seed")
    val site = SiteOrigin.of("https://manga.example")!!

    /** The pages requested, as chapter key and index, in order. */
    val requested = CopyOnWriteArrayList<Pair<String, Int>>()
    val listings = AtomicInteger()
    val server = ScriptedServer().apply {
        titles = { _, _ -> ListedTitles(listOf(title), hasMore = false) }
        chapters = { ListedChapters("Seed", List(4) { ListedChapter("/b/${it + 1}", "${it + 1}", it + 1f) }) }
        pages = { chapter ->
            listings.incrementAndGet()
            listed(chapter)
            List(IMAGES.size) { SourcePage(it, "https://library.example${chapter.key}/p$it", null) }
        }
    }

    /** Runs before a chapter's pages are listed. */
    @Volatile var listed: suspend (ListedChapter) -> Unit = {}

    /** The response to the request of page [index] of the chapter [key]. */
    @Volatile var respond: suspend (key: String, index: Int) -> RemotePageImage = { _, index -> StreamingFakeSources.whole(IMAGES[index]) }

    init {
        server.response = { page ->
            val key = page.url.substringAfter("library.example").substringBeforeLast("/p")
            requested += key to page.index
            respond(key, page.index)
        }
    }

    val runner = FakeRunner { server }
    val sessions = SourceSessions(runner, scope, idle = 500.milliseconds)
    val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)
    val files = FaultyFiles()
    val visible = MutableStateFlow(true)
    val network = MutableStateFlow(NetworkKind.Unmetered)
    var networkForQueue: StateFlow<NetworkKind> = network

    /** What the queue hears of a download waiting for its source's turn. By default what the sessions say. */
    var waitingForQueue: StateFlow<Boolean> = gateway.waitingForTurn

    @Volatile var now: Instant = Instant.fromEpochSeconds(1_000)

    /** What the queue reads as the time. By default [now]. */
    @Volatile var clock: () -> Instant = { now }

    /** Runs once a copy's deletion committed its mark, before its files go. */
    @Volatile var releasingMarked: suspend () -> Unit = {}

    /** Runs once a copy's deletion forgot its rows, before the store says a copy was deleted. */
    @Volatile var forgotten: suspend () -> Unit = {}

    /** What the queue waited for, in order. */
    val queueWaits = CopyOnWriteArrayList<Duration>()

    /** How the queue waits. By default it moves [now] on by the wait at once. */
    @Volatile var queueWait: suspend (Duration) -> Unit = { now += it }

    val pageWaits = CopyOnWriteArrayList<Duration>()

    /** What the downloader opens chapters through. */
    @Volatile var downloads: DownloadSource = gateway
    lateinit var store: OfflineStore
    @Volatile var grouping: suspend (ChapterId) -> Unit = {}
    val queue by lazy {
        val source = object : DownloadSource by gateway {
            override suspend fun group(chapterId: ChapterId): SourceInstanceId? {
                grouping(chapterId)
                return gateway.group(chapterId)
            }

            override suspend fun openForDownload(chapterId: ChapterId) = downloads.openForDownload(chapterId)

            override val waitingForTurn get() = waitingForQueue
        }
        DownloadQueue(
            db, source, ChapterDownloader(source, store, db, wait = { pageWaits += it }, clock = { now }), store, visible,
            network = object : CurrentNetwork { override val kind = networkForQueue },
            now = { clock() },
            wait = { queueWaits += it; queueWait(it) },
        )
    }
    private var running: Job? = null

    fun start(): Job = queue.start(scope).also { running = it }

    suspend fun stop() {
        running?.cancelAndJoin()
    }

    suspend fun source(id: Int = 0): SourceInstanceId = db.addSource(sourceIds[id]).also { secrets.kept[it] = "key-$id" }

    suspend fun website(): SourceInstanceId = db.write {
        it.remote.addSource(SourceConfiguration(SITE_PACKAGE, sourceIds[0]), it.approveExtension(SITE_PACKAGE), SourceLabels("Site", "en"), setOf(site))
    }

    /** Signs [source] in to its site. */
    suspend fun signIn(source: SourceInstanceId) {
        val connection = db.read { it.remote.sourceTicket(source) }.connection
        gateway.signIn(source, connection, SiteCookies.decode("site cookies 1\n${site.address}\tsession\tone\nend")!!)
    }

    /** Adds the title of [source] to the library and returns its edition and chapters. */
    suspend fun edition(source: SourceInstanceId): Pair<EditionId, List<ChapterId>> {
        val edition = gateway.add(gateway.chapters(source, title), allowSameTitle = true).editionId
        return edition to db.read { reader -> reader.remote.remoteChapters(edition).sortedBy { it.key }.map { it.chapterId } }
    }

    suspend fun chapters(source: SourceInstanceId): List<ChapterId> = edition(source).second

    /** Asks for [chapters] as the person and wakes the queue. */
    suspend fun enqueue(first: ChapterId, second: ChapterId? = null): List<DownloadRequest> =
        db.write { it.downloads.enqueue(listOfNotNull(first, second), DownloadOrigin.Person, now) }.also { queue.wake() }

    suspend fun request(chapter: ChapterId): DownloadRequest? = db.read { it.downloads.requestFor(chapter) }

    suspend fun status(chapter: ChapterId): DownloadStatus? = request(chapter)?.status

    /** The ordinals the copy of [chapter]'s current revision has rows for. */
    suspend fun kept(chapter: ChapterId): List<Int> = db.read { reader ->
        val copy = reader.offline.copyOf(chapter, reader.manifestRevisions(chapter).lastOrNull()?.id ?: return@read emptyList()) ?: return@read emptyList()
        reader.offline.copy(copy.id)!!.pages.map { it.ordinal }
    }

    /** The names in every copy's folder. */
    fun names(): List<String> = Files.list(root).use { entries ->
        entries.filter { Files.isDirectory(it) }.toList().flatMap { folder -> folder.listDirectoryEntries().map { it.name } }.sorted()
    }

    fun stalled(index: Int) = ScriptedBody(IMAGES[index].copyOf(IMAGES[index].size / 2), tail = IMAGES[index].copyOfRange(IMAGES[index].size / 2, IMAGES[index].size))

    /** Waits until [condition] holds, for a state that has no signal of its own. */
    suspend fun until(what: String, condition: suspend () -> Boolean) {
        try {
            withTimeout(15.seconds) { while (!condition()) delay(5) }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Timed out waiting until $what.", timeout)
        }
    }

    /** Runs [sql] on a connection of its own once the queue's connection is not writing, since it waits for none. */
    suspend fun whenFree(sql: String) = until("the library is free for $sql") {
        try {
            rawExecute(path, sql)
            true
        } catch (busy: SQLiteException) {
            if (busy.message?.contains("database is locked") != true) throw busy
            false
        }
    }

    /** Waits until the request of [chapter] is gone, which is how a finished download ends. */
    suspend fun untilDownloaded(chapter: ChapterId) = until("$chapter is downloaded") { request(chapter) == null }

    suspend fun untilStatus(chapter: ChapterId, status: DownloadStatus) = until("$chapter is $status") { status(chapter) == status }

    /** Hides the app and shows it again once the queue saw it hidden. */
    suspend fun hideAndShow() {
        val before = queue.hides.value
        visible.value = false
        withTimeout(10.seconds) { queue.hides.first { it > before } }
        visible.value = true
    }

    fun close() = scope.cancel()

    companion object {
        val IMAGES = listOf(TestImages.png(30, 40), TestImages.png(40, 30), TestImages.png(50, 50))
        const val HEADROOM = 100L
        const val SITE_PACKAGE = "app.example.site"

        /** How long a negative assertion watches for something that must not happen. */
        val QUIET = 300.milliseconds
    }
}

/** Runs [body] with a fixture whose store is open, and closes both after it. */
internal fun queueTest(body: suspend QueueFixture.() -> Unit) = libraryTest { path ->
    withLibrary(path) { db -> queueFixture(db, path) { body() } }
}

/** Runs [body] with a fixture for [db] at [path] and the device's [secrets], as after a start of the app. */
internal suspend fun <T> queueFixture(db: LibraryDatabase, path: String, secrets: FakeSecrets = FakeSecrets(), body: suspend QueueFixture.() -> T): T {
    val root = Path.of(path).resolveSibling("offline")
    val fixture = QueueFixture(db, path, root, secrets)
    try {
        val rows = LibraryOfflineRows(db)
        val marking = object : OfflineRows by rows {
            override suspend fun markReleasing(copy: OfflineCopyId): Boolean = rows.markReleasing(copy).also { fixture.releasingMarked() }
            override suspend fun forget(copies: Collection<OfflineCopyId>) = rows.forget(copies).also { fixture.forgotten() }
        }
        fixture.store = OfflineStore.open(root, marking, QueueFixture.HEADROOM, fixture.files)
        return fixture.store.use {
            try {
                withTimeout(30.seconds) { fixture.body() }
            } finally {
                // The queue lets go of the store before it closes.
                withContext(NonCancellable) { fixture.stop() }
            }
        }
    } finally {
        fixture.close()
    }
}
