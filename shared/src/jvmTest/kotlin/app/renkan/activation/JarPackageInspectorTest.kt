package app.renkan.activation

import app.renkan.activation.SignedJarFixtures.ENTRY
import app.renkan.activation.SignedJarFixtures.MANIFEST
import app.renkan.activation.SignedJarFixtures.SF
import app.renkan.activation.SignedJarFixtures.XML
import app.renkan.activation.SignedJarFixtures.digest
import app.renkan.activation.SignedJarFixtures.payload
import app.renkan.activation.SignedJarFixtures.signed
import app.renkan.activation.SignedJarFixtures.xml
import app.renkan.activation.SignedJarFixtures.zip
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.RepositoryId
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore.PrivateKeyEntry
import java.util.jar.JarInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

class JarPackageInspectorTest {
    private val directory: Path = Files.createTempDirectory("renkan-signed")
    private val files = PackageFiles.desktop(directory)
    private val key get() = synchronized(Keys) {
        Keys.first ?: SignedJarFixtures.key(directory).also { Keys.first = it }
    }
    private val signer get() = digest(key.certificate.encoded)

    private object Keys {
        var first: PrivateKeyEntry? = null
    }

    @AfterTest
    fun deleteFiles() {
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    private suspend fun inspect(bytes: ByteArray) =
        JarPackageInspector.inspect(Files.write(directory.resolve("app.example.one-1.6.1.jar"), bytes))

    private fun approval(bytes: ByteArray) =
        PackageApproval(RepositoryId("r"), "app.example.one", signer, 20, digest(bytes), PackageFormat.Jar)

    @Test
    fun lateManifestAndSignedAndroidMetadataGiveAnOrderedImmutableSnapshot() = runBlocking {
        val entries = payload().apply { put("assets/cronet-runtime.apk", zip(mapOf("classes.dex" to byteArrayOf(3)))) }
        val signed = signed(key, entries)
        assertEquals(MANIFEST, signed.keys.last())
        assertFalse(signed.getValue(SF).decodeToString().contains("Main-Attributes"))
        val bytes = zip(signed)
        JarInputStream(bytes.inputStream()).use { assertNull(it.manifest) }
        val facts = assertNotNull(inspect(bytes))
        assertEquals(
            InspectedPackage(
                "app.example.one", 20, "1.6", setOf(signer), digest(bytes), ContentWarning.Safe,
                listOf("keiyoushi.source.Generated"), format = PackageFormat.Jar, versionName = "1.6.1", containsAndroidCode = true,
            ),
            facts,
        )
        files.add { bytes.inputStream() }
        val snapshot = assertNotNull(JarPackageInspector.snapshot(files, approval(bytes)))
        assertEquals(facts.digest, snapshot.digest)
        assertEquals(entries.keys.toList(), snapshot.entries.map { it.name })
        assertEquals(listOf(ENTRY), snapshot.entries.filter { it.isClass }.map { it.name })
        for (entry in snapshot.entries) {
            entry.bytes().fill(0)
            assertContentEquals(entries.getValue(entry.name), entry.bytes())
        }
        assertNull(JarPackageInspector.snapshot(files, approval(bytes).copy(format = PackageFormat.Apk)))
        assertNull(JarPackageInspector.snapshot(files, approval(bytes).copy(repositoryId = null)))
        assertNull(JarPackageInspector.snapshot(files, approval(bytes).copy(packageName = "other")))
        assertNull(JarPackageInspector.snapshot(files, approval(bytes).copy(versionCode = 21)))
    }

    @Test
    fun everyPayloadIncludingMetadataMustHaveTheSameSingleApprovedSigner() = runBlocking {
        val control = signed(key)
        assertNotNull(inspect(zip(control)))
        assertNull(inspect(zip(control + ("META-INF/CERT.RSA" to byteArrayOf(0)))))
        assertNull(inspect(zip(control - SF)))
        for (name in listOf("more.class", "assets/text", "META-INF/NOTICE", "androidmanifest.xml", "META-INF/SIG-EXTRA")) {
            assertNull(inspect(zip(control + (name to byteArrayOf(4)))), name)
        }
        for (name in payload().keys) {
            val changed = if (name == XML) xml.replace("one", "two").encodeToByteArray() else byteArrayOf(42)
            assertNull(inspect(zip(control + (name to changed))), name)
        }
        val second = SignedJarFixtures.key(directory)
        assertNull(inspect(zip(signed(key, second = second))))
        val other = zip(signed(second))
        assertNull(JarPackageInspector.inspect(Files.write(directory.resolve("other.jar"), other), signer.hex))
        files.add { other.inputStream() }
        assertNull(JarPackageInspector.snapshot(files, approval(other)))
        assertNotNull(JarPackageInspector.snapshot(files, approval(other).copy(signer = digest(second.certificate.encoded))))
        Unit
    }

    @Test
    fun ambiguousNamesDependenciesAndNativeAssetsAreRefusedEvenWhenSigned() = runBlocking {
        for (name in listOf(
            "META-INF/versions/21/$ENTRY", "lib/other.jar", "assets/file.so", "lib/file.DLL", "lib/file.dylib",
            "assets/file.jnilib", "classes.dex", "other.apk", "META-INF/manifest.mf", "ANDROIDMANIFEST.XML",
            "a/../b", "./x", "/root", "a//b", "a\\b", "dir/", "$ENTRY/child", "keiyoushi", "C:/root",
        )) {
            assertNull(inspect(zip(signed(key, payload() + (name to byteArrayOf(0))))), name)
        }
        assertNull(inspect(zip(signed(key, payload() + ("META-INF/versions/21/$ENTRY" to byteArrayOf(0)), "Multi-Release: true\r\n"))))
        for (attributes in listOf("Class-Path: sibling.jar", "Multi-Release: true", "Manifest-Version: 1.0")) {
            assertNull(inspect(zip(signed(key, attributes = "$attributes\r\n"))))
        }
        assertNull(inspect(zip(signed(key, sectionExtra = "Name: other\r\n"))))
        val amended = signed(key)
        amended[MANIFEST] = amended.getValue(MANIFEST).decodeToString()
            .replace("Manifest-Version: 1.0", "Manifest-Version: 1.0\r\nClass-Path: sibling.jar").encodeToByteArray()
        assertNull(inspect(zip(amended)))
    }

    @Test
    fun directoryLocalHeadersAndDescriptorsMustDescribeExactlyOneLayout() = runBlocking {
        val bytes = zip(signed(key, payload() + mapOf("one" to byteArrayOf(7), "two" to byteArrayOf(7))))
        assertNotNull(inspect(bytes))
        val central = bytes.buffer().getInt(bytes.size - 6)
        fun patch(change: ByteBuffer.() -> Unit) = bytes.copyOf().buffer().apply(change).array()
        assertNull(inspect(bytes.copyOf(bytes.size - 1)))
        assertNull(inspect(patch { putShort(26, 0x7fff) }))
        assertNull(inspect(patch { put(30, 'B'.code.toByte()) }))
        assertNull(inspect(patch { putShort(8, 0) }))
        assertNull(inspect(patch { putInt(22, 1) }))
        assertNull(inspect(patch { putInt(central + 24, 1) }))
        assertNull(inspect(patch { putShort(bytes.size - 12, 1) }))
        val duplicate = patch {
            var record = central
            repeat(payload().size + 1) {
                record += 46 + getShort(record + 28) + getShort(record + 30) + getShort(record + 32)
            }
            assertEquals("two", bytes.decodeToString(record + 46, record + 49))
            position(getInt(record + 42) + 30).put("one".encodeToByteArray())
            position(record + 46).put("one".encodeToByteArray())
        }
        assertNull(inspect(duplicate))
    }

    private fun ByteArray.buffer() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun inputDeclaredAndActualExpansionAreBoundedAcrossAllEntries() = runBlocking {
        val limit = 32 * 1024 * 1024
        val large = ByteArray(limit + 1)
        val single = zip(signed(key, linkedMapOf("large" to large) + payload()))
        assertTrue(single.size < 4 * 1024 * 1024)
        assertNull(inspect(single))
        val half = ByteArray(limit / 2)
        val total = zip(signed(key, linkedMapOf("large" to half, "another" to half) + payload()))
        assertNull(inspect(total))
        for (bytes in listOf(single, total)) {
            val buffer = bytes.buffer()
            val directory = buffer.getInt(bytes.size - 6)
            val descriptor = 30 + "large".length + buffer.getInt(directory + 20)
            assertEquals(0x08074b50, buffer.getInt(descriptor))
            buffer.putInt(descriptor + 12, 1)
            buffer.putInt(directory + 24, 1)
            assertNull(inspect(bytes))
        }
        val random = kotlin.random.Random(42).nextBytes(4 * 1024 * 1024)
        val oversized = zip(signed(key, payload() + ("noisy" to random)))
        assertTrue(oversized.size > random.size)
        assertNull(inspect(oversized))
    }

    @Test
    fun metadataMustBeExplicitUnambiguousAndPointToSignedClasses() = runBlocking {
        for (attribute in listOf("package=\"app.example.one\"", "android:versionCode=\"20\"", "android:versionName=\"1.6.1\"")) {
            assertNull(inspect(zip(signed(key, payload(xml.replace(attribute, ""))))), attribute)
        }
        for (field in listOf("uses-feature", "tachiyomix.name", "extensionLib", "extension.class", "contentWarning")) {
            val missing = xml.lines().filterNot { field in it }.joinToString("\n")
            assertNull(inspect(zip(signed(key, payload(missing)))), field)
        }
        val warning = xml.lines().single { "contentWarning" in it }
        for (bad in listOf(
            xml.replace(warning, warning + warning), xml.replace("Generated", "Missing"),
            xml.replace("android:versionCode=\"20\"", "android:versionCode=\"-1\""),
            xml.replace("contentWarning\" android:value=\"0", "contentWarning\" android:value=\"1"),
            xml.replace("android:value=\"0", "android:value=\"3"),
            xml.replace("http://schemas.android.com/apk/res/android", "urn:other"),
            "<!DOCTYPE manifest [<!ENTITY x 'one'>]>" + xml.replace("app.example.one", "app.example.&x;"),
        )) assertNull(inspect(zip(signed(key, payload(bad)))), bad)
        assertNull(inspect(zip(signed(key, payload() - ENTRY))))
        for ((number, expected) in listOf(ContentWarning.Safe, ContentWarning.Mixed, ContentWarning.Nsfw).withIndex()) {
            val document = xml.replace(warning, warning.replace("value=\"0", "value=\"$number"))
                .replace("nsfw\" android:value=\"0", "nsfw\" android:value=\"${minOf(1, number)}")
            assertEquals(expected, inspect(zip(signed(key, payload(document))))?.contentWarning)
        }
    }

    @Test
    fun replacingAFileAfterInspectionCannotChangeTheSnapshotOrPassTheNextStart() = runBlocking {
        val original = zip(signed(key))
        val replacement = zip(signed(key, payload() + ("resources.arsc" to byteArrayOf(9))))
        assertNotNull(inspect(replacement))
        val digest = files.add { original.inputStream() }
        val file = assertNotNull(files.find(digest))
        val request = approval(original)
        val snapshot = assertNotNull(JarPackageInspector.snapshot(files, request))
        val ready = CompletableDeferred<Unit>()
        val replaced = CompletableDeferred<Unit>()
        val starting = async {
            assertEquals(digest, JarPackageInspector.inspect(file)?.digest)
            ready.complete(Unit)
            replaced.await()
            JarPackageInspector.snapshot(files, request)
        }
        ready.await()
        try {
            assertTrue(file.toFile().setWritable(true))
            Files.write(file, replacement)
        } finally {
            replaced.complete(Unit)
        }
        assertNull(starting.await())
        assertEquals(digest, snapshot.digest)
        snapshot.entries.forEach { assertContentEquals(payload().getValue(it.name), it.bytes()) }
        assertNull(JarPackageInspector.snapshot(files, request))
    }
}
