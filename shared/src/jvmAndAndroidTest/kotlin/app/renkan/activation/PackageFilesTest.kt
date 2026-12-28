package app.renkan.activation

import app.renkan.library.index.ChapterContainerException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CyclicBarrier
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

class PackageFilesTest {

    private val root: Path = Files.createTempDirectory("renkan-packages")
    private val directory = root.resolve("packages")
    private val files = PackageFiles.android(directory, maxBytes = 8)
    private val first = byteArrayOf(1, 2, 3)
    private val second = byteArrayOf(4, 5, 6, 7)

    @AfterTest
    fun deleteFiles() {
        root.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    private suspend fun add(bytes: ByteArray) = files.add { ByteArrayInputStream(bytes) }

    private fun names(): List<String> = directory.toFile().list().orEmpty().sorted()

    private fun change(file: Path, bytes: ByteArray) {
        file.toFile().setWritable(true)
        Files.write(file, bytes)
    }

    @Test
    fun desktopKeepsOnlyItsOwnJarsAndRechecksTheirBytes() = runBlocking {
        val desktop = PackageFiles.desktop(root)
        val digest = add(first)
        assertNull(desktop.find(digest))
        assertEquals(digest, desktop.add { first.inputStream() })
        val jar = assertNotNull(desktop.find(digest))
        assertEquals(root.resolve("desktop-jars/$digest.jar"), jar)
        assertEquals(directory.resolve("$digest.apk"), files.find(digest))
        change(jar, second)
        assertNull(desktop.find(digest))
        desktop.keepOnly(emptySet())
        assertFalse(Files.exists(jar))
        assertNotNull(files.find(digest))
        Unit
    }

    @Test
    fun addedFileIsFoundByTheDigestOfItsBytesAndIsReadOnly() = runBlocking {
        val digest = add(first)
        val file = assertNotNull(files.find(digest))

        assertEquals(MessageDigest.getInstance("SHA-256").digest(first).joinToString("") { "%02x".format(it) }, digest.hex)
        assertContentEquals(first, Files.readAllBytes(file))
        assertFalse(file.toFile().canWrite())
    }

    @Test
    fun addingAnotherVersionLeavesTheFirstFileInPlace() = runBlocking {
        val before = assertNotNull(files.find(add(first)))
        Files.newInputStream(before).use { reading ->
            assertNotNull(files.find(add(second)))
            assertContentEquals(first, reading.readBytes())
        }
        assertContentEquals(first, Files.readAllBytes(before))
    }

    @Test
    fun addingTheSameBytesAtOnceNeverRemovesTheFile() = runBlocking {
        repeat(400) {
            val ready = CyclicBarrier(8)
            val found = List(8) {
                async(Dispatchers.IO) {
                    ready.await()
                    files.find(add(first))
                }
            }.awaitAll()
            assertEquals(8, found.filterNotNull().size)
            files.keepOnly(emptySet())
        }
    }

    @Test
    fun copyThatFailsOrIsTooLargeLeavesOnlyTheEarlierFile() = runBlocking {
        val digest = add(first)
        val kept = names()

        assertFailsWith<ChapterContainerException> { add(ByteArray(9)) }
        assertFailsWith<IOException> {
            files.add {
                object : InputStream() {
                    private var read = 0
                    override fun read(): Int = if (read++ < 2) 1 else throw IOException("Interrupted")
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        buffer[offset] = read().toByte()
                        return 1
                    }
                }
            }
        }
        assertEquals(kept, names())
        assertNotNull(files.find(digest))
        assertNotNull(files.find(add(ByteArray(8))))
        Unit
    }

    @Test
    fun changedOrMissingFileIsNotFoundAndAddingItAgainRepairsIt() = runBlocking {
        val digest = add(first)
        val file = assertNotNull(files.find(digest))

        change(file, second)
        assertNull(files.find(digest))
        assertEquals(digest, add(first))
        assertContentEquals(first, Files.readAllBytes(assertNotNull(files.find(digest))))

        file.toFile().setWritable(true)
        Files.delete(file)
        assertNull(files.find(digest))
    }

    @Test
    fun aFileThatCannotBeReadIsNeitherFoundNorMissingAndAddingItAgainRepairsIt() = runBlocking {
        val digest = add(first)
        // Windows does not take these rights away.
        if (directory.toFile().setExecutable(false)) {
            assertFailsWith<IOException> { files.find(digest) }
            assertTrue(directory.toFile().setExecutable(true))
        }
        if (assertNotNull(files.find(digest)).toFile().setReadable(false)) {
            assertFailsWith<IOException> { files.find(digest) }
            assertEquals(digest, add(first))
            assertNotNull(files.find(digest))
        }
        Unit
    }

    @Test
    fun startupKeepsOnlyTheRecordedFiles() = runBlocking {
        files.keepOnly(emptySet())
        val kept = add(first)
        assertNotNull(files.find(kept))
        val dropped = add(second)
        assertNotNull(files.find(dropped))
        Files.write(directory.resolve("left-over.part"), second)

        files.keepOnly(setOf(kept))

        assertNotNull(files.find(kept))
        assertNull(files.find(dropped))
        assertEquals(1, names().size)
    }
}
