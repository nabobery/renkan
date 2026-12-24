package app.renkan.library.offline

import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.singleChapterEdition
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyState
import app.renkan.library.storage.PageToKeep
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.awaitKill
import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.withLibrary
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking

/** Kills a real child JVM between the steps of keeping and deleting a page, then starts the store again in this JVM. */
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
}

/**
 * Keeps or deletes a page of the only chapter in a separate JVM for [DownloadCrashTest], through the store's own
 * [OfflineStore.keep] and [OfflineStore.release]. The library's rows are reached through a wrapper that stops at the
 * scenario's point: before the kept page is recorded, or once the copy is marked for deletion. There it prints the
 * copy's ID and a marker and waits until the test kills it. Arguments: the scenario and the library path.
 */
object DownloadCrashChild {
    const val AFTER_MOVE = "after-move"
    const val AFTER_RELEASING = "after-releasing"
    val PAGE = "a downloaded page".encodeToByteArray()

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path)
        val chapter = db.read { reader -> reader.series().flatMap { reader.editions(it.id) }.flatMap { reader.chapters(it.id) }.single() }
        val copy = db.write { it.offline.begin(chapter.id, it.manifestRevisions(chapter.id).single().id, Instant.fromEpochSeconds(1)) }
        val page = db.read { it.manifestRevisions(chapter.id).single().pages.single() }
        val rows = Stopping(LibraryOfflineRows(db), scenario) {
            println(copy.id.value)
            println(READY_TO_BE_KILLED)
            System.out.flush()
            awaitKill()
        }
        val store = OfflineStore.open(Path(path).resolveSibling("offline"), rows, headroomBytes = 0)
        store.lease(copy.id).use { lease ->
            store.sink(lease, page.id).use { sink ->
                sink.begin(PAGE.size.toLong())
                sink.write(PAGE, 0, PAGE.size)
                store.keep(lease, sink)
            }
        }
        check(scenario == AFTER_RELEASING) { "Unknown scenario $scenario" }
        store.release(copy.id)
        error("The child was not stopped.")
    }

    private class Stopping(private val rows: OfflineRows, private val scenario: String, private val stop: () -> Nothing) : OfflineRows by rows {
        override suspend fun keepPage(copy: OfflineCopyId, page: PageToKeep, byteCount: Long, at: Instant): OfflineCopyState {
            if (scenario == AFTER_MOVE) stop()
            return rows.keepPage(copy, page, byteCount, at)
        }

        override suspend fun markReleasing(copy: OfflineCopyId): Boolean {
            val marked = rows.markReleasing(copy)
            if (scenario == AFTER_RELEASING) stop()
            return marked
        }
    }
}
