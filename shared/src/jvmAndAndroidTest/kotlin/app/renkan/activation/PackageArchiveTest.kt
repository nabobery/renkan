package app.renkan.activation

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PackageArchiveTest {

    private val file: Path = Files.createTempFile("renkan-package", ".apk")
    private val v2 = 0x7109871a
    private val v3 = 0xf05368c0.toInt()

    @AfterTest
    fun deleteFile() {
        Files.delete(file)
    }

    private fun zip(vararg entries: Pair<String, ByteArray>, comment: String? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            comment?.let(zip::setComment)
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
            }
        }
        return bytes.toByteArray()
    }

    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    /** A signing block with one empty value for each of [schemes], in the layout Android looks for. */
    private fun signingBlock(vararg schemes: Int, sizeBefore: Long? = null): ByteArray {
        val size = schemes.size * 12L + 24
        val block = buffer(size.toInt() + 8).putLong(sizeBefore ?: size)
        schemes.forEach { block.putLong(4).putInt(it) }
        return block.putLong(size).put("APK Sig Block 42".encodeToByteArray()).array()
    }

    /** [unsigned] with [block] before its central directory. */
    private fun signed(unsigned: ByteArray, block: ByteArray): ByteArray {
        val zip = unsigned.copyOf()
        val bytes = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        val offsetField = (zip.size - 22 downTo 0).first { bytes.getInt(it) == 0x06054b50 } + 16
        val directory = bytes.getInt(offsetField)
        bytes.putInt(offsetField, directory + block.size)
        return zip.copyOf(directory) + block + zip.copyOfRange(directory, zip.size)
    }

    private fun accepts(bytes: ByteArray, maxContentBytes: Int = 1_000): Boolean {
        Files.write(file, bytes)
        return PackageArchive.mayBeParsed(file, maxContentBytes)
    }

    private val plain = zip("AndroidManifest.xml" to ByteArray(100), "classes.dex" to ByteArray(100))

    @Test
    fun onlyASignatureOverTheWholeFileIsEnough() {
        assertTrue(accepts(signed(plain, signingBlock(v2))))
        assertTrue(accepts(signed(plain, signingBlock(v3, v2))))
        // Android 8 ignores the third scheme and falls back to the first, which covers entries rather than the file.
        assertFalse(accepts(signed(plain, signingBlock(v3))))
        assertFalse(accepts(signed(plain, signingBlock())))
        assertFalse(accepts(zip("META-INF/MANIFEST.MF" to ByteArray(10), "classes.dex" to ByteArray(10))))
    }

    @Test
    fun aSigningBlockAndroidWouldNotFindCountsAsNone() {
        val good = signed(plain, signingBlock(v2))
        assertFalse(accepts(signed(plain, signingBlock(v2, sizeBefore = 35))))
        assertFalse(accepts(signed(zip("classes.dex" to ByteArray(10), comment = "x"), signingBlock(v2))))
        assertFalse(accepts(good + 0))
        assertFalse(accepts(good.copyOf(good.size - 1)))
        assertFalse(accepts(signed(plain, signingBlock(v2) + ByteArray(4))))
        assertFalse(accepts(ByteArray(0)))
        assertFalse(accepts("hello".encodeToByteArray()))

        // With a ZIP64 locator before the end record, Android looks for no signing block. The directory
        // is said to include the 20 bytes, so that nothing else is wrong with the file.
        fun withBeforeEnd(inserted: ByteArray): ByteArray {
            val end = good.size - 22
            val bytes = ByteBuffer.wrap(good.copyOf(end) + inserted + good.copyOfRange(end, good.size)).order(ByteOrder.LITTLE_ENDIAN)
            val directorySize = end + inserted.size + 12
            return bytes.putInt(directorySize, bytes.getInt(directorySize) + inserted.size).array()
        }
        assertFalse(accepts(withBeforeEnd(buffer(20).putInt(0x07064b50).array())))
    }

    @Test
    fun contentIsLimitedByWhatItExpandsTo() {
        val expanding = signed(zip("META-INF/MANIFEST.MF" to ByteArray(600), "AndroidManifest.xml" to ByteArray(400)), signingBlock(v2))
        assertTrue(expanding.size < 600)
        assertTrue(accepts(expanding, maxContentBytes = 1_000))
        assertFalse(accepts(expanding, maxContentBytes = 999))

        // A directory that understates the size must not hide it.
        val bytes = ByteBuffer.wrap(expanding).order(ByteOrder.LITTLE_ENDIAN)
        val record = bytes.getInt(expanding.size - 6)
        bytes.putInt(record + 24, 1)
        assertFalse(accepts(expanding, maxContentBytes = 999))
    }

    @Test
    fun aFileThatCannotBeReadIsNotTakenForADamagedOne() {
        assertFailsWith<IOException> { PackageArchive.mayBeParsed(file.resolveSibling("${file.fileName}.missing")) }

        val damaged = signed(zip("classes.dex" to ByteArray(1_000) { (it * 31).toByte() }), signingBlock(v2))
        damaged.fill(-1, fromIndex = 45, toIndex = 60)
        assertFalse(accepts(damaged, maxContentBytes = 2_000))
    }

    @Test
    fun textIsFoundInEveryCodeFileAndNowhereElse() {
        fun contains(vararg entries: Pair<String, String>): Boolean {
            Files.write(file, zip(*entries.map { (name, content) -> name to content.encodeToByteArray() }.toTypedArray()))
            return PackageArchive.codeContains(file, "sought.v1")
        }
        assertTrue(contains("classes.dex" to "sought.v1"))
        assertTrue(contains("classes.dex" to "other", "classes12.dex" to "..sought.sought.v1.."))
        assertFalse(contains("classes.dex" to "sought.v2 sought.v", "assets/classes.dex" to "sought.v1", "classes.txt" to "sought.v1"))
        assertFalse(contains("classes.dex" to ""))
    }
}
