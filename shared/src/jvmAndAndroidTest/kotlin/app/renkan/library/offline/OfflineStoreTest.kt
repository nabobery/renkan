package app.renkan.library.offline

import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.OfflineCopyStaleException
import app.renkan.library.storage.OfflineCopyState
import java.io.IOException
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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    private suspend fun OfflineStore.keepPage(
        copy: OfflineCopyId,
        ordinal: Int,
        declared: Boolean = true,
        chunk: Int = 4,
        page: ByteArray = bytes[ordinal],
    ): OfflineCopyState =
        lease(copy).use { lease ->
            sink(lease, rows.page(ordinal)).use { sink ->
                sink.begin(if (declared) page.size.toLong() else null)
                for (start in page.indices step chunk) sink.write(page, start, minOf(chunk, page.size - start))
                keep(lease, sink, rows.record)
            }
        }

    private fun failure(block: suspend () -> Unit): OfflineStorageFailure =
        assertFailsWith<OfflineStorageException> { runBlocking { block() } }.failure

    @Test
    fun aFailedDeletionStillReleasesOtherMarkedCopiesAndReportsEachFailure(): Unit = runBlocking {
        val first = rows.add()
        val second = rows.add()
        val third = rows.add()
        val copies = listOf(first, second, third)
        open().use { store ->
            for (copy in copies) store.keepPage(copy, 0)
            val denied = IOException("Access denied")
            val unavailable = IOException("Directory unavailable")
            files.inspecting = { path ->
                if (path.name == first.value) throw denied
                if (path.name == third.value) throw unavailable
            }
            val failure = assertFailsWith<IOException> {
                store.releaseSelected {
                    copies.onEach { assertTrue(rows.markReleasing(it)) }
                }
            }
            assertEquals(denied.message, failure.message)
            assertFalse(folder(second).exists())
            assertNull(rows.stateOf(second))
            assertEquals(1L, store.changes.value)
            assertEquals(unavailable.message, failure.suppressedExceptions.single().message)
            for (copy in listOf(first, third)) {
                assertTrue(folder(copy).exists())
                assertEquals(OfflineCopyState.Releasing, rows.stateOf(copy))
            }
        }
    }

    @Test
    fun aFailedDeletionDoesNotHideCancellationOrContinuePastIt(): Unit = runBlocking {
        val copies = List(3) { rows.add() }
        open().use { store ->
            for (copy in copies) store.keepPage(copy, 0)
            files.inspecting = { path ->
                if (path.name == copies[0].value) throw IOException("Access denied")
                if (path.name == copies[1].value) throw CancellationException()
            }
            assertFailsWith<CancellationException> {
                store.releaseSelected { copies.onEach { assertTrue(rows.markReleasing(it)) } }
            }
            assertTrue(folder(copies.last()).exists())
            assertEquals(OfflineCopyState.Releasing, rows.stateOf(copies.last()))
            assertEquals(0L, store.changes.value)
        }
    }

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
    fun aPageReadForTheFirstTimeIsKeptWithTheDigestItsReadEstablished(): Unit = runBlocking {
        val copy = rows.add()
        rows.withoutDigest += 0
        open().use { store ->
            store.lease(copy).use { lease ->
                store.sink(lease, rows.page(0)).use { sink ->
                    sink.begin(bytes[0].size.toLong())
                    sink.write(bytes[0], 0, bytes[0].size)
                    // The read that streamed into the sink establishes the digest once it ends.
                    rows.withoutDigest -= 0
                    store.keep(lease, sink, rows.record)
                }
            }
        }
        assertEquals(listOf("0"), names(copy))
        assertEquals(listOf(0), rows.pagesOf(copy))
    }

    @Test
    fun aPageWhoseDigestNoReadEstablishedIsNotKept(): Unit = runBlocking {
        val copy = rows.add()
        rows.withoutDigest += 0
        open().use { store ->
            store.lease(copy).use { lease ->
                store.sink(lease, rows.page(0)).use { sink ->
                    sink.begin(bytes[0].size.toLong())
                    sink.write(bytes[0], 0, bytes[0].size)
                    assertFailsWith<OfflineCopyStaleException> { store.keep(lease, sink, rows.record) }
                }
            }
        }
        assertEquals(emptyList(), names(copy))
        assertFalse("keep p0" in rows.calls)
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
            assertFailsWith<IllegalStateException> { store.sink(lease, rows.page(0)) }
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

    @Test
    fun aDamagedPageIsForgottenAfterItsFileIsDeletedAndIntactPagesStay(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            store.keepPage(copy, 1)
            folder(copy).resolve("1").writeBytes(bytes[1].copyOf().also { it[0] = 'X'.code.toByte() })
            assertEquals(listOf(rows.page(1)), store.dropDamaged(copy))
        }
        assertEquals(listOf("0"), names(copy))
        assertEquals(listOf(0), rows.pagesOf(copy))
    }

    @Test
    fun aKeptPageTheDeviceFailsToOpenOrReadIsNotDamagedAndTheRepairDropsNothing(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            store.keepPage(copy, 1)
            // A page found damaged before the device failed is not dropped either: the repair stops whole.
            folder(copy).resolve("0").writeBytes(bytes[0].copyOf().also { it[0] = 'X'.code.toByte() })
            for (fault in listOf(files.failingOpens, files.failingReads)) {
                fault.add(folder(copy).toRealPath().resolve("1"))
                store.lease(copy).use { lease ->
                    val pages = assertNotNull(store.pages(lease))
                    assertFailsWith<StoredPageUnreadableException> { pages.open(rows.page(1)).use { it.readBytes() } }
                }
                assertFailsWith<StoredPageUnreadableException> { store.dropDamaged(copy) }
                assertEquals(listOf("0", "1"), names(copy))
                assertEquals(listOf(0, 1), rows.pagesOf(copy))
                fault.clear()
            }
        }
    }

    @Test
    fun aRepairCancelledWhileItReadsPagesBackDeletesAndForgetsNothing(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            store.keepPage(copy, 1)
            folder(copy).resolve("0").writeBytes(bytes[0].copyOf().also { it[0] = 'X'.code.toByte() })
            val second = folder(copy).toRealPath().resolve("1")
            val reading = CompletableDeferred<Unit>()
            val release = java.util.concurrent.CountDownLatch(1)
            files.opening = { path -> if (path == second && reading.complete(Unit)) release.await() }
            val repair = async(Dispatchers.IO) { store.dropDamaged(copy) }
            try {
                reading.await()
                repair.cancel()
            } finally {
                release.countDown()
            }
            assertFailsWith<CancellationException> { repair.await() }
        }
        assertEquals(listOf("0", "1"), names(copy))
        assertEquals(listOf(0, 1), rows.pagesOf(copy))
    }

    @Test
    fun aRepairCancelledOnceItBeganDeletingStillForgetsWhatItDeleted(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            store.keepPage(copy, 1)
            folder(copy).resolve("0").writeBytes(bytes[0].copyOf().also { it[0] = 'X'.code.toByte() })
            val dropping = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            rows.beforeDrop = {
                dropping.complete(Unit)
                cancelled.await()
            }
            val repair = async(Dispatchers.IO) { store.dropDamaged(copy) }
            try {
                dropping.await()
                repair.cancel()
            } finally {
                cancelled.complete(Unit)
            }
            runCatching { repair.await() }
        }
        assertEquals(listOf("1"), names(copy))
        assertEquals(listOf(1), rows.pagesOf(copy), "The file was deleted and its row kept, so nothing downloads the page.")
    }

    @Test
    fun aRepairStartedWhileAnotherRunsComparesThePagesTheFirstLeft(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            store.keepPage(copy, 1)
            folder(copy).resolve("0").writeBytes(bytes[0].copyOf().also { it[0] = 'X'.code.toByte() })
            val second = folder(copy).toRealPath().resolve("1")
            val reading = CompletableDeferred<Unit>()
            val release = java.util.concurrent.CountDownLatch(1)
            val kept = CompletableDeferred<Unit>()
            // The first repair found page 0 damaged and is reading page 1 when the second starts.
            files.opening = { path ->
                if (path == second && reading.complete(Unit)) release.await()
            }
            try {
                val first = async(Dispatchers.IO) { store.dropDamaged(copy) }
                reading.await()
                // Unless it waits for the first, the second judges page 0 damaged too, and deletes it once a download kept it again.
                val next = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { store.dropDamaged(copy, beforeDeleting = { kept.await() }) }
                release.countDown()
                assertEquals(listOf(rows.page(0)), first.await())
                store.keepPage(copy, 0)
                kept.complete(Unit)
                next.await()
            } finally {
                release.countDown()
                kept.complete(Unit)
            }
        }
        assertEquals(listOf("0", "1"), names(copy))
        assertEquals(listOf(0, 1), rows.pagesOf(copy))
        assertContentEquals(bytes[0], folder(copy).resolve("0").readBytes())
    }

    @Test
    fun theBytesOfAnotherPageAreNeitherMovedNorRecorded(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store -> assertEquals(OfflineStorageFailure.Unavailable, failure { store.keepPage(copy, 0, page = bytes[1]) }) }
        assertEquals(emptyList(), names(copy))
        assertFalse("keep p0" in rows.calls)
    }

    @Test
    fun onlyOnePageIsWrittenAtATime(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.lease(copy).use { lease ->
                store.sink(lease, rows.page(0)).use {
                    assertFailsWith<IllegalStateException> { store.sink(lease, rows.page(1)) }
                }
                store.sink(lease, rows.page(1)).close()
            }
        }
    }

    @Test
    fun leasesAndSinksBelongToTheStoreThatMadeThem(): Unit = runBlocking {
        val copy = rows.add()
        val other = OfflineStore.open(directory.resolve("other"), rows, HEADROOM, files)
        open().use { store ->
            other.use {
                val foreign = other.lease(copy)
                assertFailsWith<IllegalArgumentException> { store.sink(foreign, rows.page(0)) }
                assertFailsWith<IllegalArgumentException> { store.pages(foreign) }
                store.lease(copy).use { lease ->
                    other.sink(foreign, rows.page(0)).use { sink ->
                        sink.begin(bytes[0].size.toLong())
                        sink.write(bytes[0], 0, bytes[0].size)
                        assertFailsWith<IllegalArgumentException> { store.keep(lease, sink, rows.record) }
                    }
                }
                foreign.close()
            }
        }
        assertEquals(emptyList(), names(copy))
    }

    @Test
    fun aClosedStoreTakesNoMoreWork(): Unit = runBlocking {
        val copy = rows.add()
        val store = open()
        val lease = store.lease(copy)
        store.close()
        assertFailsWith<IllegalStateException> { store.lease(copy) }
        assertFailsWith<IllegalStateException> { store.sink(lease, rows.page(0)) }
        assertFailsWith<IllegalStateException> { store.pages(lease) }
        assertFailsWith<IllegalStateException> { store.release(copy) }
        lease.close()
        open().close()
    }

    @Test
    fun aKeepCancelledAfterTheMoveDeletesTheFileUnlessItsRecordWasStored(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            lateinit var keeping: Job
            files.afterMove = { keeping.cancel() }
            keeping = launch { store.keepPage(copy, 0) }
            keeping.join()
            assertTrue(keeping.isCancelled)
            assertEquals(emptyList(), names(copy))
            assertFalse("keep p0" in rows.calls)

            files.afterMove = {}
            rows.cancelKeep = FakeOfflineRows.Commit.After
            assertFailsWith<CancellationException> { store.keepPage(copy, 1) }
            rows.cancelKeep = FakeOfflineRows.Commit.Before
            assertFailsWith<CancellationException> { store.keepPage(copy, 0) }
        }
        assertEquals(listOf("1"), names(copy))
        assertEquals(listOf(1), rows.pagesOf(copy))
    }

    @Test
    fun aSinkIsKeptOnceAndIsNotBegunOnceClosed(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.lease(copy).use { lease ->
                store.sink(lease, rows.page(0)).use { sink ->
                    sink.begin(bytes[0].size.toLong())
                    sink.write(bytes[0], 0, bytes[0].size)
                    val recording = CompletableDeferred<Unit>()
                    val recorded = CompletableDeferred<Unit>()
                    rows.beforeKeep = {
                        recording.complete(Unit)
                        recorded.await()
                    }
                    val first = async { store.keep(lease, sink, rows.record) }
                    recording.await()
                    assertFailsWith<IllegalStateException> { store.keep(lease, sink, rows.record) }
                    assertEquals(listOf("0"), names(copy))
                    recorded.complete(Unit)
                    assertEquals(OfflineCopyState.Partial, first.await())
                    assertFailsWith<IllegalStateException> { store.keep(lease, sink, rows.record) }
                }
                rows.beforeKeep = {}
                val closed = store.sink(lease, rows.page(1))
                closed.close()
                assertFailsWith<IllegalStateException> { closed.begin(bytes[1].size.toLong()) }
                store.sink(lease, rows.page(1)).close()
            }
        }
        assertEquals(listOf("0"), names(copy))
        assertEquals(listOf(0), rows.pagesOf(copy))
    }

    @Test
    fun aSinkClosedWhileItsPageIsKeptHoldsTheWriterUntilTheKeepEnds(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.lease(copy).use { lease ->
                val sink = store.sink(lease, rows.page(0))
                sink.begin(bytes[0].size.toLong())
                sink.write(bytes[0], 0, bytes[0].size)
                val recording = CompletableDeferred<Unit>()
                val recorded = CompletableDeferred<Unit>()
                rows.beforeKeep = {
                    recording.complete(Unit)
                    recorded.await()
                }
                rows.refuseKeep = OfflineCopyStaleException("refused")
                val first = async { assertFailsWith<OfflineCopyStaleException> { store.keep(lease, sink, rows.record) } }
                withTimeout(10.seconds) { recording.await() }
                sink.close()
                assertFailsWith<IllegalStateException> { store.sink(lease, rows.page(0)) }
                recorded.complete(Unit)
                withTimeout(10.seconds) { first.await() }
                rows.beforeKeep = {}
                rows.refuseKeep = null
                assertEquals(emptyList(), names(copy))
                store.sink(lease, rows.page(0)).close()
            }
        }
    }

    @Test
    fun aMarkForDeletionThatWasNotStoredLeavesTheCopyInUse(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            store.keepPage(copy, 0)
            rows.failMark = FakeOfflineRows.Commit.Before
            assertFailsWith<IllegalStateException> { store.release(copy) }
            store.lease(copy).close()
            assertEquals(listOf("0"), names(copy))

            rows.failMark = FakeOfflineRows.Commit.After
            assertFailsWith<CancellationException> { store.release(copy) }
            assertFailsWith<OfflineCopyStaleException> { store.lease(copy) }
        }
    }

    @Test
    fun aFileThatCannotBeInspectedStopsTheStartWithoutDroppingItsRow(): Unit = runBlocking {
        val copy = rows.add(OfflineCopyState.Partial, 0)
        Files.createDirectories(folder(copy))
        folder(copy).resolve("0").writeBytes(bytes[0])
        val page = folder(copy).toRealPath().resolve("0")

        files.unreadable.add(page)
        assertFailsWith<IOException> { open() }
        files.unreadable.clear()
        files.unreadableAfter[page] = 1
        assertFailsWith<IOException> { open() }

        assertEquals(listOf("0"), names(copy))
        assertEquals(listOf(0), rows.pagesOf(copy))
        files.unreadableAfter.clear()
        open().close()
        assertEquals(listOf(0), rows.pagesOf(copy))
    }

    private companion object {
        const val HEADROOM = 100L
    }
}
