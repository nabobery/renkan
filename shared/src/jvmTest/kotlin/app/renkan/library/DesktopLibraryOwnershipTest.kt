package app.renkan.library

import app.renkan.library.offline.OfflineStore
import app.renkan.library.storage.withLibrary
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

private const val BUSY = "Renkan is already open. Use your app switcher to find it."
private const val UNAVAILABLE = "Renkan couldn’t open the library folder. Check your access to the folder and open Renkan again."

class DesktopLibraryOwnershipTest {
    private val directory = Files.createTempDirectory("renkan-owner")
    private val data = directory.resolve("data")
    private val lock = data.resolve("library.lock")

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun onlyOneProcessReachesTheFirstDatabaseOpen() {
        Launch(data).use { first ->
            Launch(data).use { second ->
                val launches = listOf(first, second)
                launches.forEach { assertEquals("ready", it.read()) }
                launches.forEach { it.proceed() }
                val results = launches.associateWith { it.read() }
                assertEquals(setOf("owner", BUSY), results.values.toSet())
                results.filterValues { it == BUSY }.keys.single().awaitExit()
                assertEquals(listOf(lock), data.listDirectoryEntries())

                val owner = results.filterValues { it == "owner" }.keys.single()
                owner.proceed()
                owner.awaitExit()
                assertTrue(Files.isRegularFile(data.resolve("library.db")))
                assertTrue(Files.isDirectory(data.resolve("pages")))
                assertTrue(Files.isDirectory(data.resolve("offline")))
            }
        }
    }

    @Test
    fun refusingAliasesInThisProcessKeepsTheLockAgainstAnotherProcess() {
        Files.createDirectory(data)
        val link = Files.createSymbolicLink(directory.resolve("alias"), data)
        runDesktopLibrary(link, { fail(it) }) { real ->
            assertEquals(data.toRealPath(), real)
            assertRefused(data, BUSY)
            assertRefused(data.resolve("../data"), BUSY)
            Launch(data).use {
                assertEquals("ready", it.read())
                it.proceed()
                assertEquals(BUSY, it.read())
                it.awaitExit()
            }
        }
        assertCanOpen()
    }

    @Test
    fun killingTheOwnerLetsTheNextLaunchReuseTheSameFile() {
        Files.createDirectory(data)
        Files.writeString(lock, "leave intact")
        Launch(data).use {
            assertEquals("ready", it.read())
            it.proceed()
            assertEquals("owner", it.read())
            assertRefused(data, BUSY)
            it.kill()
        }
        assertCanOpen()
        assertEquals("leave intact", Files.readString(lock))
    }

    @Test
    fun aBlockedDirectoryOrLockFileReportsAnAccessProblemAndCanBeRetried() {
        val file = Files.createFile(directory.resolve("file"))
        assertRefused(file.resolve("data"), UNAVAILABLE)
        Files.createDirectories(lock)
        assertRefused(data, UNAVAILABLE)
        assertEquals(setOf(data, file), directory.listDirectoryEntries().toSet())
        assertEquals(listOf(lock), data.listDirectoryEntries())
        Files.delete(lock)
        assertCanOpen()
    }

    @Test
    fun aReadOnlyFolderIsRefusedEvenWithAnExistingWritableLockFile() {
        Files.createDirectory(data)
        assumeTrue("The folder needs POSIX permissions.", Files.getFileAttributeView(data, PosixFileAttributeView::class.java) != null)
        Files.createFile(lock)
        val permissions = Files.getPosixFilePermissions(data)
        try {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("r-x------"))
            assumeTrue("This account can still write to the folder.", !Files.isWritable(data))
            assertRefused(data, UNAVAILABLE)
            assertEquals(listOf(lock), data.listDirectoryEntries())
        } finally {
            Files.setPosixFilePermissions(data, permissions)
        }
    }

    @Test
    fun anErrorAfterAcquisitionReleasesOwnershipAndIsNotReportedAsAnAccessProblem() {
        assertFailsWith<IOException> {
            runDesktopLibrary(data, { fail(it) }) {
                assertRefused(data, BUSY)
                throw IOException("Library startup failed")
            }
        }
        assertCanOpen()
    }

    private fun assertCanOpen() {
        val opened = mutableListOf<Path>()
        runDesktopLibrary(data, { fail(it) }, opened::add)
        assertEquals(listOf(data.toRealPath()), opened)
    }

    private fun assertRefused(path: Path, expected: String) {
        val messages = mutableListOf<String>()
        runDesktopLibrary(path, messages::add) { fail("Opened $it") }
        assertEquals(listOf(expected), messages)
    }

    private class Launch(data: Path) : Closeable {
        private val java = Path.of(System.getProperty("java.home"), "bin", "java")
        private val process = ProcessBuilder(
            java.toString(), "-cp", System.getProperty("java.class.path"), DesktopLibraryChild::class.java.name, data.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val output = process.inputStream.bufferedReader()

        fun read(): String = CompletableFuture.supplyAsync { output.readLine() }.get(60, SECONDS) ?: fail("Child exited early")

        fun proceed() {
            process.outputStream.write(1)
            process.outputStream.flush()
        }

        fun awaitExit() {
            assertTrue(process.waitFor(60, SECONDS))
            assertEquals(0, process.exitValue())
        }

        fun kill() {
            process.destroyForcibly()
            assertTrue(process.waitFor(60, SECONDS))
            assertNotEquals(0, process.exitValue())
        }

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }
}

object DesktopLibraryChild {
    @JvmStatic
    fun main(args: Array<String>) {
        barrier("ready")
        runDesktopLibrary(Path.of(args.single()), ::println) { data ->
            barrier("owner")
            runBlocking {
                withLibrary(data.resolve("library.db").toString()) { database ->
                    Files.createDirectories(data.resolve("pages"))
                    OfflineStore.open(data.resolve("offline"), database).close()
                }
            }
        }
    }

    private fun barrier(signal: String) {
        println(signal)
        System.out.flush()
        check(System.`in`.read() == 1)
    }
}
