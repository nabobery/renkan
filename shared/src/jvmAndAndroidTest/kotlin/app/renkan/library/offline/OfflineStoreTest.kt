package app.renkan.library.offline

import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class OfflineStoreTest {
    private val directory: Path = Files.createTempDirectory("renkan-offline")
    private val root = directory.resolve("offline")
    private val bytes = listOf("first page".encodeToByteArray(), "second, longer page".encodeToByteArray())
    private val rows = FakeOfflineRows(bytes)
    private val files = FaultyFiles()

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    private suspend fun open(): OfflineStore = OfflineStore.open(root, rows, HEADROOM, files) { Instant.fromEpochSeconds(5) }

    private fun folder(copy: OfflineCopyId) = root.resolve(copy.value)

    private fun names(copy: OfflineCopyId): List<String> =
        if (folder(copy).exists()) folder(copy).listDirectoryEntries().map { it.name }.sorted() else emptyList()

    /** Reads page [ordinal] into the store, as the downloader does. */
    private suspend fun OfflineStore.keepPage(copy: OfflineCopyId, ordinal: Int, declared: Boolean = true, chunk: Int = 4): OfflineCopyState =
        lease(copy).use { lease ->
            sink(lease, ordinal, sha256(bytes[ordinal])).use { sink ->
                val page = bytes[ordinal]
                sink.begin(if (declared) page.size.toLong() else null)
                for (start in page.indices step chunk) sink.write(page, start, minOf(chunk, page.size - start))
                keep(lease, rows.page(ordinal), ordinal, sink)
            }
        }

    private fun failure(block: suspend () -> Unit): OfflineStorageFailure =
        assertFailsWith<OfflineStorageException> { runBlocking { block() } }.failure

    @Test
    fun keptPagesAreMovedIntoPlaceAndRecordedAfterwards(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            assertEquals(OfflineCopyState.Partial, store.keepPage(copy, 1))
            assertEquals(OfflineCopyState.Complete, store.keepPage(copy, 0, declared = false))
        }
        assertEquals(listOf("0", "1"), names(copy))
        assertContentEquals(bytes[1], folder(copy).resolve("1").readBytes())
        assertEquals(listOf(0, 1), rows.pagesOf(copy))
    }

    @Test
    fun aPageWithoutRoomForItsSizeAndTheMarginIsRefusedBeforeAnyByte(): Unit = runBlocking {
        val copy = rows.add()
        files.free = HEADROOM + bytes[0].size - 1L
        open().use { store ->
            assertEquals(OfflineStorageFailure.Full, failure { store.keepPage(copy, 0) })
            files.free = HEADROOM + bytes[0].size.toLong()
            store.keepPage(copy, 0)
        }
        assertEquals(listOf("0"), names(copy))
    }

    @Test
    fun aPageOfUnknownSizeStopsOnceTheMarginWouldBeReached(): Unit = runBlocking {
        val copy = rows.add()
        files.free = HEADROOM + 3L
        open().use { store -> assertEquals(OfflineStorageFailure.Full, failure { store.keepPage(copy, 0, declared = false, chunk = 4) }) }
        assertEquals(emptyList(), names(copy))
        assertEquals(emptyList(), rows.pagesOf(copy))
    }

    @Test
    fun aDeviceThatFillsUpMidPageIsFullAndKeepsNothing(): Unit = runBlocking {
        val copy = rows.add()
        files.failWriteAfter = 5
        files.freeAfterFailure = 0
        open().use { store -> assertEquals(OfflineStorageFailure.Full, failure { store.keepPage(copy, 0) }) }
        assertEquals(emptyList(), names(copy))
        assertFalse("keep p0" in rows.calls)
    }

    @Test
    fun aWriteThatFailsWithRoomLeftIsUnavailable(): Unit = runBlocking {
        val copy = rows.add()
        files.failWriteAfter = 5
        open().use { store -> assertEquals(OfflineStorageFailure.Unavailable, failure { store.keepPage(copy, 0) }) }
        assertEquals(emptyList(), names(copy))
    }

    @Test
    fun aPageTheDeviceDoesNotForceIsUnavailableAndKeepsNothing(): Unit = runBlocking {
        val copy = rows.add()
        files.failForce = true
        open().use { store -> assertEquals(OfflineStorageFailure.Unavailable, failure { store.keepPage(copy, 0) }) }
        assertEquals(emptyList(), names(copy))
        assertFalse("keep p0" in rows.calls)
    }

    @Test
    fun aPageThatReadsBackDifferentlyIsNeitherMovedNorRecorded(): Unit = runBlocking {
        val copy = rows.add()
        files.corrupt = true
        open().use { store -> assertEquals(OfflineStorageFailure.Unavailable, failure { store.keepPage(copy, 0) }) }
        assertEquals(emptyList(), names(copy))
        assertFalse("keep p0" in rows.calls)
    }

    @Test
    fun aPageThatCannotBeMovedIsUnavailableAndKeepsNothing(): Unit = runBlocking {
        val copy = rows.add()
        files.failMove = true
        open().use { store -> assertEquals(OfflineStorageFailure.Unavailable, failure { store.keepPage(copy, 0) }) }
        assertEquals(emptyList(), names(copy))
        assertFalse("keep p0" in rows.calls)
    }

    @Test
    fun aRefusedRecordDeletesTheMovedFileUnlessARowNamesIt(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            val refusal = OfflineCopyStaleException("The chapter has other pages now.")
            rows.refuseKeep = refusal
            assertSame(refusal, assertFailsWith<OfflineCopyStaleException> { store.keepPage(copy, 1) })
            assertSame(refusal, assertFailsWith<OfflineCopyStaleException> { store.keepPage(copy, 0) })
        }
        assertEquals(listOf("0"), names(copy))
        assertEquals(listOf(0), rows.pagesOf(copy))
    }

    @Test
    fun startingDeletesFilesThatNoRowNamesAndAdoptsNone(): Unit = runBlocking {
        val copy = rows.add(OfflineCopyState.Partial, 0)
        val unknown = OfflineCopyId.random()
        Files.createDirectories(folder(copy))
        folder(copy).resolve("0").writeBytes(bytes[0])
        folder(copy).resolve("1").writeBytes(bytes[1])
        folder(copy).resolve("1.${OfflineCopyId.random().value}.partial").writeBytes(bytes[1])
        folder(copy).resolve("notes").writeBytes(bytes[0])
        Files.createDirectories(folder(unknown).resolve("inner"))
        folder(unknown).resolve("0").writeBytes(bytes[0])
        val foreign = root.resolve("not-a-copy")
        val upper = root.resolve(OfflineCopyId.random().value.uppercase())
        listOf(foreign, upper).forEach { Files.createDirectories(it).resolve("0").writeBytes(bytes[0]) }

        open().close()

        assertEquals(listOf("0"), names(copy))
        assertFalse(folder(unknown).exists())
        assertTrue(foreign.resolve("0").exists())
        assertTrue(upper.resolve("0").exists())
        assertEquals(listOf(0), rows.pagesOf(copy))
        assertEquals(listOf("all"), rows.calls)
    }

    @Test
    fun startingDropsRowsWhoseFilesAreMissingOrHaveAnotherSize(): Unit = runBlocking {
        val shortened = rows.add(OfflineCopyState.Complete, 0, 1)
        val empty = rows.add(OfflineCopyState.Partial, 1)
        Files.createDirectories(folder(shortened))
        folder(shortened).resolve("0").writeBytes(bytes[0])
        folder(shortened).resolve("1").writeBytes(bytes[1].copyOf(3))

        open().close()

        assertEquals(listOf("0"), names(shortened))
        assertEquals(listOf(0), rows.pagesOf(shortened))
        assertEquals(OfflineCopyState.Partial, rows.stateOf(shortened))
        assertEquals(emptyList(), rows.pagesOf(empty))
        assertEquals(OfflineCopyState.Partial, rows.stateOf(empty))
    }

    @Test
    fun startingFinishesDeletionsByDeletingFilesBeforeRows(): Unit = runBlocking {
        val releasing = rows.add(OfflineCopyState.Releasing, 0)
        val withoutFiles = rows.add(OfflineCopyState.Releasing, 1)
        Files.createDirectories(folder(releasing))
        folder(releasing).resolve("0").writeBytes(bytes[0])
        var filesLeft: Boolean? = null
        rows.beforeForget = { filesLeft = folder(releasing).exists() }

        open().close()

        assertEquals(false, filesLeft)
        assertNull(rows.copy(releasing))
        assertNull(rows.copy(withoutFiles))
        assertEquals(listOf("all", "forget ${releasing.value}, ${withoutFiles.value}"), rows.calls)
    }

    @Test
    fun deletingALeasedCopyWaitsForTheLeaseAndRefusesNewOnes(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            val lease = store.lease(copy)
            val pages = assertNotNull(store.pages(lease))
            val release = async { store.release(copy) }

            assertNull(withTimeoutOrNull(300) { release.await() })
            assertEquals(OfflineCopyState.Releasing, rows.stateOf(copy))
            assertContentEquals(bytes[0], pages.open(rows.page(0)).use { it.readBytes() })
            assertFailsWith<OfflineCopyStaleException> { store.lease(copy) }

            lease.close()
            release.await()
            assertFalse(folder(copy).exists())
            assertNull(rows.copy(copy))
            assertFailsWith<IllegalStateException> { store.sink(lease, 0, sha256(bytes[0])) }
        }
    }

    @Test
    fun aStoreOwnedElsewhereIsRefusedWithoutChangingIt(): Unit = runBlocking {
        val owner = open()
        val orphan = OfflineCopyId.random()
        Files.createDirectories(folder(orphan))
        owner.use {
            assertFailsWith<OfflineStoreBusyException> { open() }
            assertTrue(folder(orphan).exists())
        }
        open().close()
        assertFalse(folder(orphan).exists())
    }

    @Test
    fun keptPagesAreCheckedOnEveryRead(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            store.keepPage(copy, 1)
            store.lease(copy).use { lease ->
                val pages = assertNotNull(store.pages(lease))
                assertContentEquals(bytes[1], pages.open(rows.page(1)).use { it.readBytes() })
                assertFailsWith<IllegalArgumentException> { pages.open(rows.page(2)) }

                val changed = bytes[1].copyOf().also { it[it.size - 1] = 'X'.code.toByte() }
                folder(copy).resolve("1").writeBytes(changed)
                assertFailsWith<StoredPageException> { pages.open(rows.page(1)).use { it.readBytes() } }
                folder(copy).resolve("1").writeBytes(bytes[1] + bytes[1])
                assertFailsWith<StoredPageException> { pages.open(rows.page(1)).use { it.readBytes() } }
                folder(copy).resolve("1").writeBytes(bytes[1].copyOf(4))
                assertFailsWith<StoredPageException> { pages.open(rows.page(1)).use { it.readBytes() } }
                Files.delete(folder(copy).resolve("0"))
                assertFailsWith<StoredPageException> { pages.open(rows.page(0)) }
            }
        }
    }

    private companion object {
        const val HEADROOM = 100L
    }
}
