package app.renkan.library.offline

import app.renkan.library.storage.OfflineCopyState
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/** The store follows no symbolic link. Skipped where the system refuses to make one, as Windows does without privileges. */
class OfflineStoreLinksTest {
    private val directory: Path = Files.createTempDirectory("renkan-offline-links")
    private val root = directory.resolve("offline")
    private val outside = Files.createDirectories(directory.resolve("outside"))
    private val bytes = listOf("first page".encodeToByteArray(), "second page".encodeToByteArray())
    private val rows = FakeOfflineRows(bytes)

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    private suspend fun open() = OfflineStore.open(root, rows, headroomBytes = 0)

    private fun link(at: Path, target: Path) {
        val made = try {
            Files.createSymbolicLink(at, target)
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
        assumeTrue("This system refuses to make symbolic links, so the store's handling of them is not checked here.", made)
    }

    @Test
    fun aCopyFolderThatIsALinkIsRemovedWithoutTouchingItsTarget(): Unit = runBlocking {
        val copy = rows.add(OfflineCopyState.Complete, 0, 1)
        outside.resolve("0").writeBytes(bytes[0])
        outside.resolve("1").writeBytes(bytes[1])
        Files.createDirectories(root)
        link(root.resolve(copy.value), outside)

        open().close()

        assertFalse(Files.exists(root.resolve(copy.value), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertContentEquals(bytes[0], outside.resolve("0").readBytes())
        assertContentEquals(bytes[1], outside.resolve("1").readBytes())
        assertEquals(emptyList(), rows.pagesOf(copy))
    }

    @Test
    fun aPageThatIsALinkIsRemovedAndItsRowDropped(): Unit = runBlocking {
        val copy = rows.add(OfflineCopyState.Complete, 0, 1)
        val folder = Files.createDirectories(root.resolve(copy.value))
        folder.resolve("0").writeBytes(bytes[0])
        outside.resolve("1").writeBytes(bytes[1])
        link(folder.resolve("1"), outside.resolve("1"))

        open().close()

        assertTrue(folder.resolve("0").exists())
        assertFalse(Files.exists(folder.resolve("1"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(outside.resolve("1").exists())
        assertEquals(listOf(0), rows.pagesOf(copy))
    }

    @Test
    fun aKeptPageReplacedByALinkIsNotRead(): Unit = runBlocking {
        val copy = rows.add(OfflineCopyState.Complete, 0, 1)
        val folder = Files.createDirectories(root.resolve(copy.value))
        folder.resolve("0").writeBytes(bytes[0])
        folder.resolve("1").writeBytes(bytes[1])
        open().use { store ->
            store.lease(copy).use { lease ->
                val pages = assertNotNull(store.pages(lease))
                Files.delete(folder.resolve("1"))
                outside.resolve("1").writeBytes(bytes[1])
                link(folder.resolve("1"), outside.resolve("1"))
                assertFailsWith<StoredPageException> { pages.open(rows.page(1)).use { it.readBytes() } }
                assertContentEquals(bytes[0], pages.open(rows.page(0)).use { it.readBytes() })
            }
        }
    }

    @Test
    fun aDownloadIntoACopyFolderThatIsALinkIsRefused(): Unit = runBlocking {
        val copy = rows.add()
        open().use { store ->
            link(root.resolve(copy.value), outside)
            store.lease(copy).use { lease ->
                val failure = assertFailsWith<OfflineStorageException> { store.sink(lease, rows.page(0)) }
                assertEquals(OfflineStorageFailure.Unavailable, failure.failure)
            }
        }
        assertEquals(emptyList(), Files.list(outside).use { it.toList() })
    }

    @Test
    fun aRepairOfACopyFolderThatBecameALinkForgetsNothingAndLaterPagesAreKept(): Unit = runBlocking {
        val copy = rows.add(OfflineCopyState.Partial, 0)
        val folder = Files.createDirectories(root.resolve(copy.value))
        folder.resolve("0").writeBytes(bytes[0])
        open().use { store ->
            Files.move(folder.resolve("0"), outside.resolve("0"))
            Files.delete(folder)
            link(folder, outside)

            val failure = assertFailsWith<OfflineStorageException> { store.dropDamaged(copy) }
            assertEquals(OfflineStorageFailure.Unavailable, failure.failure)
            assertEquals(listOf(0), rows.pagesOf(copy))
            assertContentEquals(bytes[0], outside.resolve("0").readBytes())

            Files.delete(folder)
            Files.createDirectories(folder)
            Files.move(outside.resolve("0"), folder.resolve("0"))
            val state = store.lease(copy).use { lease ->
                store.sink(lease, rows.page(1)).use { sink ->
                    sink.begin(bytes[1].size.toLong())
                    sink.write(bytes[1], 0, bytes[1].size)
                    store.keep(lease, sink, rows.record)
                }
            }
            assertEquals(OfflineCopyState.Complete, state)
        }
        assertEquals(listOf(0, 1), rows.pagesOf(copy))
    }
}
