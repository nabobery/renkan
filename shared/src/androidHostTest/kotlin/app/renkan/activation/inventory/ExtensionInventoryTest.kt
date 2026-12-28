package app.renkan.activation.inventory

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class LocalTarget(val value: Int)
private class LocalCaller {
    fun make() = LocalTarget(1)
}

class ExtensionInventoryTest {
    private val fixture = "app/renkan/activation/inventory/LaterPage"
    private val entry = "$fixture.class"
    private val bytes = checkNotNull(javaClass.getResourceAsStream("/$entry")).use { it.readBytes() }
    private val source = "eu/kanade/tachiyomi/source"

    @Test
    fun comparesExactDescriptorsIncludingInheritedCallsWithoutRunningTheFixture() {
        val result = inventory(jar(entry to bytes))
        assertNull(System.getProperty(FIXTURE_INITIALIZED))
        fun provider(owner: String, member: String) =
            result.getValue(Reference(owner, member))
        assertEquals("Renkan", provider("$source/SourceFactory", "createSources()Ljava/util/List;"))
        assertEquals("Renkan", provider("$source/CatalogueSource", "getId()J"))
        assertEquals("Android", provider("android/net/Uri", "parse(Ljava/lang/String;)Landroid/net/Uri;"))
        assertEquals("JDK", provider("java/lang/Object", "<init>()V"))
        assertTrue(provider("org/jsoup/Jsoup", "parse(Ljava/lang/String;)Lorg/jsoup/nodes/Document;").matches(Regex("jsoup [0-9].+")))
        assertEquals("Missing class", provider("app/renkan/activation/inventory/Absent", ""))
        assertTrue(result.keys.none { it.owner == fixture })
    }

    @Test
    fun distinguishesVersionedLibrariesFromSettingsAssetsAndImageApis() {
        val result = inventory(jar(entry to bytes))
        fun provider(owner: String, member: String = "") = result.getValue(Reference(owner, member))
        assertEquals("Android", provider("android/content/SharedPreferences", "getBoolean(Ljava/lang/String;Z)Z"))
        assertEquals("Android", provider("android/content/SharedPreferences\$Editor", "apply()V"))
        assertEquals("Android", provider("android/content/res/AssetManager"))
        assertEquals("Android", provider("android/graphics/BitmapFactory"))
        assertEquals("Renkan", provider("androidx/preference/PreferenceScreen"))
        assertEquals("Renkan", provider("uy/kohesive/injekt/InjektKt"))
        assertTrue(provider("kotlinx/coroutines/Job").startsWith("kotlinx-coroutines-core"))
        assertTrue(provider("okhttp3/Request").startsWith("okhttp"))
        val json = provider("kotlinx/serialization/json/Json", "Default:Lkotlinx/serialization/json/Json\$Default;")
        assertTrue(json.startsWith("kotlinx-serialization-json"))
        assertEquals("JDK", provider("java/lang/invoke/LambdaMetafactory"))
    }

    @Test
    fun classifiesAndroidPlatformTypesOutsideTheAndroidPackage() {
        val result = inventory(jar(entry to bytes))
        assertEquals("Android", result[Reference("dalvik/system/DexClassLoader")])
        assertEquals("Android", result[Reference("org/json/JSONObject")])
    }

    @Test
    fun rejectsAmbiguousLibraryFilenamesAndNamesTheTaskForMissingMetadata() {
        val duplicate = assertFailsWith<IllegalStateException> { extensionLibraries("client=one 1;client=two 2") }
        assertContains(duplicate.message.orEmpty(), "client")
        val missing = assertFailsWith<IllegalStateException> { extensionLibraries(null) }
        assertContains(missing.message.orEmpty(), ":shared:testAndroidHostTest")
    }

    @Test
    fun describesJdkResolutionAndAndroidNamespaceMatching() {
        val report = Files.createTempFile("inventory", ".tsv")
        try {
            writeReport(report, emptyMap())
            val header = Files.readString(report)
            assertContains(header, "host test JVM")
            assertContains(header, "JDK 21")
            assertContains(header, "Android API level")
            assertContains(header, "# Android means a package prefix match only.")
            assertContains(header, "The scan does not check whether a class or member exists at any Android API level.")
        } finally {
            Files.deleteIfExists(report)
        }
    }

    @Test
    fun refusesTraversalInAMethodOwner() {
        val changed = replaceSymbol("org/jsoup/Jsoup", "../jsoup/JsoupX")
        assertFailsWith<InventoryRefusal> { inventory(jar(entry to changed)) }
    }

    @Test
    fun refusesAnArrayDescriptorAsASuperclass() {
        val changed = replaceSymbol("java/lang/Object", "[Lexample/Thing;")
        assertFailsWith<InventoryRefusal> { inventory(jar(entry to changed)) }
    }

    @Test
    fun aDifferentReturnTypeOnALaterPageIsAMissingMember() {
        val changed = replaceSymbol("()J", "()D")
        assertEquals("Missing member", inventory(jar(entry to changed))[Reference("$source/CatalogueSource", "getId()D")])
    }

    @Test
    fun aConstructorMissingFromAClassInTheJarIsAMissingMember() {
        fun compiled(name: String) = "app/renkan/activation/inventory/$name.class" to
            checkNotNull(javaClass.getResourceAsStream("/app/renkan/activation/inventory/$name.class")).use { it.readBytes() }
        val caller = compiled("LocalCaller")
        val (targetEntry, target) = compiled("LocalTarget")
        val constructor = Reference("app/renkan/activation/inventory/LocalTarget", "<init>(I)V")
        assertNull(inventory(jar(caller, targetEntry to target))[constructor])
        val changed = targetEntry to replaceSymbol("(I)V", "(F)V", target)
        assertEquals("Missing member", inventory(jar(caller, changed))[constructor])
    }

    @Test
    fun flagsClassLikeConstantsSeparatelyFromStaticReferencesAndRuntimeRegistration() {
        val result = inventory(jar(entry to bytes))
        assertEquals("Possible dynamic lookup", result[Reference("example.optional.Parser")])
        assertEquals("Runtime registration", result[Reference("keiyoushi.runtime.v1")])
    }

    @Test
    fun refusesMalformedAndTruncatedClassFiles() {
        for (bad in listOf(bytes.copyOf(20), bytes.copyOf(bytes.size - 1), bytes.copyOf().apply { this[0] = 0 },
            bytes.copyOf().apply { this[7] = 0 }, bytes.copyOf().apply { this[10] = 2 })) {
            assertFailsWith<InventoryRefusal> { inventory(jar(entry to bad)) }
        }
    }

    @Test
    fun refusesAnAssetThatExpandsBeyondItsDirectorySize() {
        val archive = jar("asset" to byteArrayOf(42), entry to bytes)
        assertEquals(inventory(jar(entry to bytes)), inventory(archive))
        val data = ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN)
        val directory = data.getInt(archive.size - 22 + 16)
        assertEquals(1, data.getInt(directory + 24))
        data.putInt(directory + 24, 0)
        assertEquals("Expansion", assertFailsWith<InventoryRefusal> { inventory(archive) }.message)
    }

    @Test
    fun limitsDeclaredSizesAndEntryCount() {
        val large = jar(entry to bytes.copyOf(1024 * 1024 + 1))
        assertEquals("Entry size", assertFailsWith<InventoryRefusal> { inventory(large) }.message)
        val block = ByteArray(1024 * 1024)
        assertFailsWith<InventoryRefusal> { inventory(jar(entry to bytes, *Array(32) { "asset$it" to block })) }
        assertFailsWith<InventoryRefusal> { inventory(jar(entry to bytes, *Array(10_000) { "empty$it" to byteArrayOf() })) }
    }

    @Test
    fun ignoresAssetsButRefusesNestedArchivesAndTruncatedJars() {
        val archive = jar(entry to bytes)
        assertEquals(inventory(archive), inventory(jar(entry to bytes, "assets/icon.png" to byteArrayOf(0))))
        assertFailsWith<InventoryRefusal> { inventory(jar(entry to bytes, "nested.jar" to archive)) }
        assertFailsWith<InventoryRefusal> { inventory(archive.copyOf(archive.size - 1)) }
    }

    @Test
    fun rejectsUnsafePathsAndMismatchedClassNames() {
        for (name in listOf("../asset", "/absolute", "assets\\nested", "META-INF/versions/11/Extra.class")) {
            assertFailsWith<InventoryRefusal> { inventory(jar(entry to bytes, name to byteArrayOf())) }
        }
        assertFailsWith<InventoryRefusal> { inventory(jar("Different.class" to bytes)) }
    }

    @Test
    fun checksTheEntireDirectoryAndHashesBeforeScanning() {
        val directory = Files.createTempDirectory("inventory")
        val item = directory.resolve("test.jar")
        val extra = directory.resolve("extra.jar")
        val sums = directory.resolve("SHA256SUMS")
        try {
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            Files.writeString(sums, "$hash  test.jar\n")
            assertFailsWith<InventoryRefusal> { verifiedJars(directory) }
            Files.write(item, byteArrayOf(1))
            assertFailsWith<InventoryRefusal> { verifiedJars(directory) }
            Files.write(item, bytes)
            Files.write(extra, bytes)
            assertFailsWith<InventoryRefusal> { verifiedJars(directory) }
            Files.delete(extra)
            assertTrue(bytes.contentEquals(verifiedJars(directory).getValue("test.jar")))
            Files.writeString(sums, "$hash  test.jar\n$hash  test.jar\n")
            assertFailsWith<InventoryRefusal> { verifiedJars(directory) }
        } finally {
            listOf(extra, item, sums, directory).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun replaceSymbol(original: String, replacement: String, from: ByteArray = bytes): ByteArray {
        assertEquals(original.length, replacement.length)
        val prefix = "\u0001\u0000" + original.length.toChar()
        val changed = from.toString(Charsets.ISO_8859_1)
            .replace(prefix + original, prefix + replacement)
            .toByteArray(Charsets.ISO_8859_1)
        assertTrue(!changed.contentEquals(from))
        return changed
    }

    private fun jar(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
