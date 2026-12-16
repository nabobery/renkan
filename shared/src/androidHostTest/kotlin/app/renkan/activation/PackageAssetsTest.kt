package app.renkan.activation

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The files of a package that its own code may read as resources. */
class PackageAssetsTest {
    private fun archive(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name).apply { method = ZipEntry.STORED; size = bytes.size.toLong(); crc = CRC32().apply { update(bytes) }.value })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun read(archive: ByteArray, limits: AssetLimits = AssetLimits()) = PackageAssets.read(ByteArrayInputStream(archive), limits)
    private val text = "title=Title".encodeToByteArray()

    @Test
    fun assetsAreFoundByTheirNameInThePackage() {
        val assets = read(archive("assets/i18n/messages_en.properties" to text, "assets/script.js" to byteArrayOf(1), "classes.dex" to byteArrayOf(2), "res/raw/a" to byteArrayOf(3)))
        assertEquals(setOf("assets/i18n/messages_en.properties", "assets/script.js"), assets.names)
        assertContentEquals(text, assets.bytes("assets/i18n/messages_en.properties"))
        assertNull(assets.bytes("classes.dex"))
        assertNull(assets.bytes("i18n/messages_en.properties"))
    }

    @Test
    fun codeIsNeverOffered() {
        val code = listOf("cronet-runtime.apk", "a.APK", "b.jar", "c.Dex", "d.so", "d.so.1", "lib/e.aar")
        assertEquals(setOf("assets/apk.txt"), read(archive(*(code + "apk.txt").map { "assets/$it" to text }.toTypedArray())).names)
    }

    @Test
    fun nameThatLeavesTheAssetsOrIsMalformedIsNotOffered() {
        val names = listOf("assets/../classes.txt", "assets/a/../b", "assets/./a", "assets//a", "/assets/a", "assets\\a", "assets/a\\b", "Assets/a", "assets/", "assets/a\u0000b")
        assertEquals(emptySet(), read(archive(*names.map { it to ByteArray(0) }.toTypedArray())).names)
    }

    @Test
    fun repeatedNameIsRefusedBecauseReadersPickDifferentOnes() {
        // The writer refuses a repeated name, so one of the same length is changed in the finished archive.
        val archive = String(archive("assets/a.js" to byteArrayOf(1), "assets/b.js" to byteArrayOf(2)), Charsets.ISO_8859_1).replace("assets/b.js", "assets/a.js").toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<IOException> { read(archive) }
    }

    @Test
    fun tooManyOrTooLargeAssetsAreRefusedWhileTheyAreRead() {
        val three = archive(*Array(3) { "assets/$it" to ByteArray(10) })
        assertEquals(3, read(three, AssetLimits(maxFiles = 3, maxBytes = 30)).names.size)
        assertFailsWith<IOException> { read(three, AssetLimits(maxFiles = 2, maxBytes = 30)) }
        assertFailsWith<IOException> { read(three, AssetLimits(maxFiles = 3, maxBytes = 29)) }
        val packed = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { it.putNextEntry(ZipEntry("assets/zeros")); it.write(ByteArray(1_000_000)); it.closeEntry() }
        }.toByteArray()
        assertFailsWith<IOException> { read(packed, AssetLimits(maxFiles = 1, maxBytes = 1_000)) }
    }

    @Test
    fun largeFileIsRefusedLongBeforeItsEnd() {
        val limit = 100_000
        val archive = archive("assets/large" to ByteArray(10_000_000))
        val input = object : FilterInputStream(ByteArrayInputStream(archive)) {
            var count = 0

            override fun read() = super.read().also { if (it != -1) count++ }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = super.read(buffer, offset, length).also { if (it > 0) count += it }
        }
        assertFailsWith<IOException> { PackageAssets.read(input, AssetLimits(maxFiles = 1, maxBytes = limit)) }
        assertTrue(input.count < limit * 3, "It read ${input.count} bytes.")
        assertEquals(limit, read(archive("assets/large" to ByteArray(limit)), AssetLimits(maxFiles = 1, maxBytes = limit)).bytes("assets/large")!!.size)
    }

    @Test
    fun archiveStaysOpenWhetherItsAssetsAreReadOrRefused() {
        for (maxFiles in listOf(1, 0)) {
            var closed = false
            val input = object : FilterInputStream(ByteArrayInputStream(archive("assets/a" to text))) {
                override fun close() {
                    closed = true
                }
            }
            assertEquals(maxFiles == 1, runCatching { PackageAssets.read(input, AssetLimits(maxFiles = maxFiles)) }.isSuccess)
            assertFalse(closed)
        }
    }

    @Test
    fun codeFindsItsAssetsAsResourcesAndTheLibrariesItShares() {
        val library = ExtensionLibrary(javaClass.classLoader!!, Any::class.java.classLoader)
        val resources = PackageResources(library, read(archive("assets/i18n/a b%20?#.txt" to text, "assets/cronet-runtime.apk" to text)))
        assertContentEquals(text, resources.getResourceAsStream("assets/i18n/a b%20?#.txt")!!.readBytes())
        assertContentEquals(text, resources.getResource("assets/i18n/a b%20?#.txt")!!.readBytes())
        assertNull(resources.getResource("assets/cronet-runtime.apk"))
        assertNull(resources.getResource("app/renkan/activation/PackageAssetsTest.class"))
        assertSame(library.loadClass("kotlin.Unit"), resources.loadClass("kotlin.Unit"))
    }
}
