package app.renkan.backup

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class PickedPathTest {
    private val directory: Path = Files.createTempDirectory("picked")
    private val file = directory.resolve("library.tachibk")

    @AfterTest
    fun tearDown() {
        file.deleteIfExists()
        directory.deleteIfExists()
    }

    @Test
    fun theFileIsReadWithItsSizeAndClosed() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        lateinit var kept: InputStream
        PickedPath(file).read { stream, size ->
            kept = stream
            assertEquals(3, size)
            assertContentEquals(byteArrayOf(1, 2, 3), stream.readBytes())
        }
        assertFailsWith<IOException> { kept.read() }
        assertFailsWith<IllegalStateException> { PickedPath(file).read { stream, _ -> kept = stream; error("stop") } }
        assertFailsWith<IOException> { kept.read() }
    }

    /** Some dialogs go on listing an earlier selection after another name was typed. */
    @Test
    fun theNameTheDialogCommittedIsTheFile() = runBlocking<Unit> {
        file.writeBytes(byteArrayOf(1, 2, 3))
        val inFolder = "$directory${File.separator}"
        assertEquals(3, PickedPath.of(inFolder, "library.tachibk")!!.read { _, size -> size })
        assertEquals(3, PickedPath.of(directory.toString(), "library.tachibk")!!.read { _, size -> size })
        assertEquals(3, PickedPath.of("${File.separator}elsewhere", file.toString())!!.read { _, size -> size })
        assertEquals(3, PickedPath.of(null, file.toString())!!.read { _, size -> size })
        assertFailsWith<IOException> { PickedPath.of(inFolder, "typed.data")!!.read { _, _ -> error("opened") } }
    }

    @Test
    fun noNameOrPlaceMeansNothingWasChosen() {
        for ((folder, name) in listOf(directory.toString() to null, directory.toString() to "", null to null, null to "library.tachibk")) {
            assertNull(PickedPath.of(folder, name), "$folder $name")
        }
    }

    @Test
    fun aFolderOrAMissingFileIsRefusedBeforeAnythingIsRead() = runBlocking<Unit> {
        for (path in listOf(directory, file)) {
            assertFailsWith<IOException> { PickedPath(path).read { _, _ -> error("opened") } }
        }
    }
}
