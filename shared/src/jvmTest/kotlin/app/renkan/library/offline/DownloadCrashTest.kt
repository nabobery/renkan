package app.renkan.library.offline

import app.renkan.activation.ActivePackages
import app.renkan.catalog.PackageFormat
import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.index.TestImages
import app.renkan.library.downloads.Retention
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageToKeep
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.singleChapterEdition
import app.renkan.library.storage.withLibrary
import app.renkan.source.DownloadOpening
import app.renkan.source.DownloadSource
import app.renkan.source.FakeRunner
import app.renkan.source.FakeSecrets
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.ListedTitle
import app.renkan.source.ListedTitles
import app.renkan.source.ScriptedServer
import app.renkan.source.SourceFixture
import app.renkan.source.SourceFixture.addSource
import app.renkan.source.SourceGateway
import app.renkan.source.SourcePage
import app.renkan.source.SourceSessions
import app.renkan.source.StreamingFakeSources
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Kills a real child JVM between the steps of keeping and deleting a page, then starts the store again in this JVM and downloads on. */
class DownloadCrashTest {

    private suspend fun prepare(path: String) {
        withLibrary(path) { db -> db.write { it.importEdition(singleChapterEdition("Downloads", "offline-crash")) } }
        rawExecute(path, "UPDATE page SET content_sha256 = '${sha256(DownloadCrashChild.PAGE)}'")
    }

    private fun root(path: String) = Path(path).resolveSibling("offline")

    @Test
    fun aPageMovedIntoPlaceWithoutItsRowIsDeletedAndNotAdopted() = libraryTest { path ->
        prepare(path)

        val copy = OfflineCopyId(killChildWhenReady(DownloadCrashChild::class.java, DownloadCrashChild.AFTER_MOVE, path).single())

        val page = root(path).resolve(copy.value).resolve("0")
        assertContentEquals(DownloadCrashChild.PAGE, page.readBytes())
        withLibrary(path) { db ->
            OfflineStore.open(root(path), db).close()
            val stored = db.read { it.offline.copy(copy) }
            assertEquals(emptyList(), stored?.pages)
            assertEquals(OfflineCopyState.Partial, stored?.copy?.state)
        }
        assertFalse(page.exists())
        assertEquals(emptyList(), root(path).resolve(copy.value).listDirectoryEntries())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aCopyMarkedForDeletionIsDeletedAtTheNextStartAndStaysDeleted() = libraryTest { path ->
        prepare(path)

        val copy = OfflineCopyId(killChildWhenReady(DownloadCrashChild::class.java, DownloadCrashChild.AFTER_RELEASING, path).single())

        val folder = root(path).resolve(copy.value)
        assertEquals(listOf("0"), folder.listDirectoryEntries().map { it.name })
        withLibrary(path) { db ->
            assertEquals(OfflineCopyState.Releasing, db.read { it.offline.copy(copy) }?.copy?.state)
            OfflineStore.open(root(path), db).close()
            assertNull(db.read { it.offline.copy(copy) })
        }
        assertFalse(folder.exists())
        withLibrary(path) { db ->
            OfflineStore.open(root(path), db).close()
            assertNull(db.read { it.offline.copy(copy) })
            assertEquals(emptyList(), db.read { it.offline.all() })
            val revision = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) }.single() }
            val again = db.write { it.offline.begin(revision.id, it.manifestRevisions(revision.id).single().id, Instant.fromEpochSeconds(9)) }
            assertNotEquals(copy, again.id)
        }
        assertFalse(folder.exists())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRetentionMarkSurvivesDeathBeforeTheFirstFileGoes() = libraryTest { path ->
        prepare(path)
        val copy = OfflineCopyId(killChildWhenReady(DownloadCrashChild::class.java, DownloadCrashChild.RETENTION, path).single())
        val folder = root(path).resolve(copy.value)
        assertContentEquals(DownloadCrashChild.PAGE, folder.resolve("0").readBytes())
        withLibrary(path) { db ->
            assertEquals(OfflineCopyState.Releasing, db.read { it.offline.copy(copy)!!.copy.state })
            OfflineStore.open(root(path), db).close()
            assertNull(db.read { it.offline.copy(copy) })
        }
        assertFalse(folder.exists())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aPageMovedIntoPlaceBeforeItsGuardedKeepCommittedIsNotAdoptedAndTheDownloadResumesAtIt() = libraryTest { path ->
        val chapter = withLibrary(path) { db -> ScriptedDownloads(db).use { it.chapter() } }
        Path(path).resolveSibling(GuardedKeepCrashChild.CHAPTER).writeText(chapter.value)

        val copy = OfflineCopyId(killChildWhenReady(GuardedKeepCrashChild::class.java, GuardedKeepCrashChild.BEFORE_GUARDED_KEEP, path).single())

        val folder = root(path).resolve(copy.value)
        assertEquals(listOf("0", "1"), folder.listDirectoryEntries().map { it.name }.sorted())
        assertContentEquals(ScriptedDownloads.IMAGES[1], folder.resolve("1").readBytes())
        withLibrary(path) { db ->
            // The page's digest was established, so its file would match it, and still no row names it.
            val revision = db.read { it.manifestRevisions(chapter).single() }
            assertEquals(sha256(ScriptedDownloads.IMAGES[1]), revision.pages[1].contentSha256)
            assertEquals(listOf(0), db.read { it.offline.copy(copy) }?.pages?.map { it.ordinal })

            ScriptedDownloads(db).use { downloads ->
                downloads.knowKey(chapter)
                OfflineStore.open(root(path), db, headroomBytes = 0).use { store ->
                    assertEquals(listOf("0"), folder.listDirectoryEntries().map { it.name })
                    assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(downloads.gateway, store, db).download(chapter))
                }
                assertEquals(listOf(1, 2), downloads.requested)
            }
            assertEquals(listOf(0, 1, 2), db.read { it.offline.copy(copy) }?.pages?.map { it.ordinal })
            assertEquals(OfflineCopyState.Complete, db.read { it.offline.copy(copy) }?.copy?.state)
        }
        assertEquals(listOf("0", "1", "2"), folder.listDirectoryEntries().map { it.name }.sorted())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aDownloadKilledAfterItsLastPageWasKeptButBeforeItsRequestFinishedIsFinishedAtTheNextStartWithoutAskingAgain() = libraryTest { path ->
        val chapter = withLibrary(path) { db ->
            val chapter = ScriptedDownloads(db).use { it.chapterInLibrary() }
            db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Person, Instant.fromEpochSeconds(1)) }
            chapter
        }
        Path(path).resolveSibling(QueueCrashChild.CHAPTER).writeText(chapter.value)

        val copy = OfflineCopyId(killChildWhenReady(QueueCrashChild::class.java, QueueCrashChild.AFTER_LAST_KEEP, path).single())

        val folder = root(path).resolve(copy.value)
        withLibrary(path) { db ->
            assertEquals(OfflineCopyState.Complete, db.read { it.offline.copy(copy) }?.copy?.state)
            assertEquals(DownloadStatus.Queued(), db.read { it.downloads.requestFor(chapter) }?.status, "the outcome was never stored")

            ScriptedDownloads(db).use { downloads ->
                downloads.knowKey(chapter)
                OfflineStore.open(root(path), db, headroomBytes = 0).use { store ->
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        DownloadQueue(db, downloads.gateway, ChapterDownloader(downloads.gateway, store, db), store, MutableStateFlow(true), DesktopNetworkPolicy()).start(scope)
                        withTimeout(30.seconds) { while (db.read { it.downloads.requestFor(chapter) } != null) delay(5) }
                    } finally {
                        scope.cancel()
                    }
                }
                assertEquals(emptyList(), downloads.requested)
            }
            assertEquals(listOf(0, 1, 2), db.read { it.offline.copy(copy) }?.pages?.map { it.ordinal })
            assertEquals(listOf(copy), db.read { it.offline.all() }.map { it.copy.id })
        }
        assertEquals(listOf("0", "1", "2"), folder.listDirectoryEntries().map { it.name }.sorted())
        assertEquals(emptyList(), integrityProblems(path))
    }
}

/**
 * Keeps or deletes a page of the only chapter in a separate JVM for [DownloadCrashTest], through [OfflineStore.keep]
 * with a commit that checks nothing, and [OfflineStore.release]. It stops at the scenario's point: before the kept page
 * is committed, or once the copy is marked for deletion. There it prints the
 * copy's ID and a marker and waits until the test kills it. Arguments: the scenario and the library path.
 */
object DownloadCrashChild {
    const val RETENTION = "retention"
    const val AFTER_MOVE = "after-move"
    const val AFTER_RELEASING = "after-releasing"
    val PAGE = "a downloaded page".encodeToByteArray()

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        val chapter = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) }.single() }
        val copy = db.write { it.offline.begin(chapter.id, it.manifestRevisions(chapter.id).single().id, Instant.fromEpochSeconds(1)) }
        val page = db.read { it.manifestRevisions(chapter.id).single().pages.single() }
        val stop: () -> Nothing = {
            println(copy.id.value)
            println(READY_TO_BE_KILLED)
            System.out.flush()
            awaitKill()
        }
        val rows = Stopping(LibraryOfflineRows(db), scenario, stop)
        var deleting = false
        val files = object : OfflineFiles by OfflineFiles.System {
            override fun attributes(path: java.nio.file.Path): java.nio.file.attribute.BasicFileAttributes? {
                if (deleting && path.name == copy.id.value) stop()
                return OfflineFiles.System.attributes(path)
            }
        }
        val store = OfflineStore.open(Path(path).resolveSibling("offline"), rows, headroomBytes = 0, files = files)
        store.lease(copy.id).use { lease ->
            store.sink(lease, page.id).use { sink ->
                sink.begin(PAGE.size.toLong())
                sink.write(PAGE, 0, PAGE.size)
                store.keep(lease, sink) { copy, kept, byteCount, at ->
                    if (scenario == AFTER_MOVE) stop()
                    db.write { it.offline.keepPage(copy, kept.pageId, kept.sha256, byteCount, at) }
                }
            }
        }
        if (scenario == RETENTION) {
            db.write {
                it.markRead(chapter.id, copy.revisionId, 0)
                it.settings[DeviceSetting.DownloadRetention] = Retention.AfterDelay(1.days)
            }
            var now = Instant.fromEpochSeconds(50)
            val pass = RetentionPass(db, store) { now }
            pass.run()
            now += 1.days
            deleting = true
            pass.run()
            error("Retention did not release the copy.")
        }
        check(scenario == AFTER_RELEASING) { "Unknown scenario $scenario" }
        store.release(copy.id)
        error("The child was not stopped.")
    }

    private class Stopping(private val rows: OfflineRows, private val scenario: String, private val stop: () -> Nothing) : OfflineRows by rows {
        override suspend fun markReleasing(copy: OfflineCopyId): Boolean {
            val marked = rows.markReleasing(copy)
            if (scenario == AFTER_RELEASING) stop()
            return marked
        }
    }
}

/** One source's scripted server and the gateway to it, with three pages of the same bytes in every process. */
internal class ScriptedDownloads(private val db: LibraryDatabase) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The pages requested, by index, in order. */
    val requested = CopyOnWriteArrayList<Int>()
    private val server = ScriptedServer().apply {
        titles = { _, _ -> ListedTitles(listOf(TITLE), hasMore = false) }
        chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/1", "1", 1f))) }
        pages = { List(IMAGES.size) { SourcePage(it, "https://library.example/p$it", null) } }
        response = { page ->
            requested += page.index
            StreamingFakeSources.whole(IMAGES[page.index])
        }
    }
    private val secrets = FakeSecrets()
    val gateway = SourceGateway({ db }, SourceSessions(FakeRunner { server }, scope), { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)

    /** Adds the source and keeps its one chapter for reading, without its pages. */
    suspend fun chapter(): ChapterId {
        val source = db.addSource()
        secrets.kept[source] = KEY
        return gateway.keepForReading(gateway.chapters(source, TITLE), "/b/1")
    }

    /** Adds the source and its title to the library, and returns the title's one chapter, without its pages. */
    suspend fun chapterInLibrary(): ChapterId {
        val source = db.addSource()
        secrets.kept[source] = KEY
        val edition = gateway.add(gateway.chapters(source, TITLE), allowSameTitle = false).editionId
        return db.read { it.remote.remoteChapters(edition) }.single().chapterId
    }

    /** Lets the source added before start in this process. */
    suspend fun knowKey(chapter: ChapterId) {
        secrets.kept[checkNotNull(gateway.group(chapter))] = KEY
    }

    override fun close() = scope.cancel()

    companion object {
        val IMAGES = listOf(TestImages.png(30, 40), TestImages.png(40, 30), TestImages.png(50, 50))
        private val TITLE = ListedTitle("/series/1", "Seed")
        private const val KEY = "key"
    }
}

/**
 * Downloads the chapter named in the file [CHAPTER] beside the library in a separate JVM for [DownloadCrashTest]. Its
 * second page is moved into place and its digest established, and then, before the opening's guarded keep commits it,
 * the child prints the copy's ID and a marker and waits until the test kills it. Arguments: the scenario and the library
 * path.
 */
object GuardedKeepCrashChild {
    const val BEFORE_GUARDED_KEEP = "before-guarded-keep"
    const val CHAPTER = "chapter-to-download"

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        check(scenario == BEFORE_GUARDED_KEEP) { "Unknown scenario $scenario" }
        val chapter = ChapterId(Path(path).resolveSibling(CHAPTER).readText())
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        ScriptedDownloads(db).use { downloads ->
            downloads.knowKey(chapter)
            val stopping = object : DownloadSource by downloads.gateway {
                override suspend fun openForDownload(chapterId: ChapterId): DownloadOpening {
                    val opening = downloads.gateway.openForDownload(chapterId)
                    return object : DownloadOpening by opening {
                        override suspend fun keep(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState {
                            if (page.ordinal == 1) {
                                println(copy.value)
                                println(READY_TO_BE_KILLED)
                                System.out.flush()
                                awaitKill()
                            }
                            return opening.keep(copy, page, byteCount, at)
                        }
                    }
                }
            }
            OfflineStore.open(Path(path).resolveSibling("offline"), db, headroomBytes = 0).use { store ->
                ChapterDownloader(stopping, store, db).download(chapter)
            }
        }
        error("The child was not stopped.")
    }
}

/**
 * Runs the download queue on the chapter named in the file [CHAPTER] beside the library in a separate JVM for
 * [DownloadCrashTest]. Once the opening's keep of the last page committed, and before the queue stores how the
 * attempt ended, the child prints the copy's ID and a marker and waits until the test kills it. Arguments: the
 * scenario and the library path.
 */
object QueueCrashChild {
    const val AFTER_LAST_KEEP = "after-last-keep"
    const val CHAPTER = "chapter-to-queue"

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        check(scenario == AFTER_LAST_KEEP) { "Unknown scenario $scenario" }
        val chapter = ChapterId(Path(path).resolveSibling(CHAPTER).readText())
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        ScriptedDownloads(db).use { downloads ->
            downloads.knowKey(chapter)
            val stopping = object : DownloadSource by downloads.gateway {
                override suspend fun openForDownload(chapterId: ChapterId): DownloadOpening {
                    val opening = downloads.gateway.openForDownload(chapterId)
                    return object : DownloadOpening by opening {
                        override suspend fun keep(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState {
                            val state = opening.keep(copy, page, byteCount, at)
                            if (state == OfflineCopyState.Complete) {
                                println(copy.value)
                                println(READY_TO_BE_KILLED)
                                System.out.flush()
                                awaitKill()
                            }
                            return state
                        }
                    }
                }
            }
            OfflineStore.open(Path(path).resolveSibling("offline"), db, headroomBytes = 0).use { store ->
                DownloadQueue(db, downloads.gateway, ChapterDownloader(stopping, store, db), store, MutableStateFlow(true), DesktopNetworkPolicy()).start(this).join()
            }
        }
        error("The child was not stopped.")
    }
}
