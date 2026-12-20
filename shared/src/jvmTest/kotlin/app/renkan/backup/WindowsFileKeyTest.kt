package app.renkan.backup

import app.renkan.library.storage.libraryTest
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WindowsFileKeyTest {
    @Test
    fun extendedDriveAndNetworkNamesKeepTheirRoot() {
        val tail = "folder\\".repeat(40) + "copy.rkn"
        assertEquals("\\\\?\\C:\\$tail", windowsNativePath("C:\\$tail"))
        assertEquals("\\\\?\\UNC\\server\\share\\$tail", windowsNativePath("\\\\server\\share\\$tail"))
        assertEquals("\\\\?\\C:\\$tail", windowsNativePath("\\\\?\\C:\\$tail"))
        assertEquals("C:\\copy.rkn", windowsNativePath("C:\\copy.rkn"))
    }

    @Test
    fun identityNeedsAFileIdAndCreationTimeFromARegularFile() {
        fun basic(time: Long, flags: Int = 0x80) =
            ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).putLong(0, time).putInt(32, flags).array()
        val id = ByteArray(24).apply {
            this[0] = 1
            this[23] = 2
        }
        val first = assertNotNull(windowsIdentity(id, basic(123)))
        assertNotEquals(first, windowsIdentity(id, basic(124)))
        assertNotEquals(first, windowsIdentity(id.copyOf().apply { this[0] = 3 }, basic(123)))
        assertNotEquals(first, windowsIdentity(id.copyOf().apply { this[23] = 3 }, basic(123)))
        assertNull(windowsIdentity(id.copyOf().apply { this[23] = 0 }, basic(123)))
        for (flags in listOf(0x10, 0x40, 0x400, 0x420)) {
            assertFailsWith<IOException> { windowsIdentity(id, basic(123, flags)) }
        }
    }

    @Test
    fun deepDestinationCanStillIdentifyAnOwnedFile() = libraryTest { path ->
        val directory = Files.createDirectories(Path.of(path).parent.resolve("folder/".repeat(40)))
        val file = Files.writeString(directory.resolve("copy.rkn"), "test")
        assertNotNull(DesktopDestination(directory).identity(file))
    }
}
