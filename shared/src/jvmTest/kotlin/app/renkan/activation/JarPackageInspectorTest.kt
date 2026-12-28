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
import java.util.jar.JarFile
import java.util.jar.JarInputStream
import java.util.zip.ZipException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    private fun write(bytes: ByteArray) = Files.write(directory.resolve("app.example.one-1.6.1.jar"), bytes)

    private suspend fun inspect(bytes: ByteArray) = JarPackageInspector.inspect(write(bytes))

    private suspend fun assertRefused(expected: JarRefusal, bytes: ByteArray, variant: String = expected.name) {
        val file = write(bytes)
        assertEquals(expected, JarPackageInspector.verify(file), variant)
        assertNull(JarPackageInspector.inspect(file), variant)
    }

    private suspend fun assertSnapshotRefused(expected: JarRefusal, request: PackageApproval) {
        assertEquals(expected, JarPackageInspector.verify(files, request))
        assertNull(JarPackageInspector.snapshot(files, request))
    }

    private fun approval(bytes: ByteArray) =
        PackageApproval(RepositoryId("r"), "app.example.one", signer, 20, digest(bytes), PackageFormat.Jar)

    @Test
    fun lateManifestAndSignedAndroidMetadataGiveAnOrderedImmutableSnapshot() = runBlocking<Unit> {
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
        assertFailsWith<UnsupportedOperationException> { (snapshot.entries as MutableList<*>).removeAt(0) }
        assertFailsWith<UnsupportedOperationException> { (snapshot.entryClasses as MutableList<*>).removeAt(0) }
    }

    @Test
    fun headerWrappedInsideAMultibyteCharacterIsJoinedBeforeDecoding() = runBlocking<Unit> {
        val name = "assets/" + "\u00e9".repeat(30) + "x.txt"
        val signed = signed(key, payload() + (name to byteArrayOf(0)), wrapAt72Bytes = true)
        val manifest = signed.getValue(MANIFEST)
        val split = "c30d0a20a9".hexToByteArray()
        assertTrue((0..manifest.size - split.size).any { at -> split.indices.all { manifest[at + it] == split[it] } })
        assertNotNull(inspect(zip(signed)))
    }

    @Test
    fun androidManifestMayStartWithAByteOrderMark() = runBlocking<Unit> {
        assertNotNull(inspect(zip(signed(key, payload("\uFEFF" + xml)))))
    }

    @Test
    fun snapshotRequiresARepositoryAndMatchingJarApproval() = runBlocking {
        val bytes = zip(signed(key))
        files.add { bytes.inputStream() }
        val request = approval(bytes)
        assertNotNull(JarPackageInspector.snapshot(files, request))
        assertSnapshotRefused(JarRefusal.Format, request.copy(format = PackageFormat.Apk))
        assertSnapshotRefused(JarRefusal.Repository, request.copy(repositoryId = null))
        assertSnapshotRefused(JarRefusal.ApprovalMismatch, request.copy(packageName = "other"))
        assertSnapshotRefused(JarRefusal.ApprovalMismatch, request.copy(versionCode = 21))
    }

    @Test
    fun everyPayloadIncludingMetadataMustHaveTheSameSingleApprovedSigner() = runBlocking {
        val control = signed(key)
        assertNotNull(inspect(zip(control)))
        assertRefused(JarRefusal.Unsigned, zip(control + ("META-INF/CERT.RSA" to byteArrayOf(0))))
        assertRefused(JarRefusal.MissingEntry, zip(control - SF))
        for (name in listOf("more.class", "assets/text", "META-INF/NOTICE", "META-INF/SIG-EXTRA")) {
            val entries = payload() + (name to byteArrayOf(4))
            assertRefused(JarRefusal.MissingManifestSection, zip(signed(key, entries, missingManifestSection = name)), name)
            assertRefused(JarRefusal.MissingSignatureSection, zip(signed(key, entries, unsigned = name)), name)
        }
        for (name in payload().keys) {
            val changed = if (name == XML) xml.replace("one", "two").encodeToByteArray() else byteArrayOf(42)
            assertRefused(JarRefusal.SignatureVerification, zip(control + (name to changed)), name)
        }
        val second = SignedJarFixtures.key(directory)
        assertRefused(JarRefusal.MultipleSigners, zip(signed(key, second = second)))
        val other = zip(signed(second))
        val file = Files.write(directory.resolve("other.jar"), other)
        assertEquals(JarRefusal.SignerMismatch, JarPackageInspector.verify(file, signer))
        assertNull(JarPackageInspector.inspect(file, signer.hex))
        files.add { other.inputStream() }
        assertSnapshotRefused(JarRefusal.SignerMismatch, approval(other))
        assertNotNull(JarPackageInspector.snapshot(files, approval(other).copy(signer = digest(second.certificate.encoded))))
        Unit
    }

    @Test
    fun secondSignaturePairIsRefusedEvenWithCompleteSections() = runBlocking {
        val other = signed(SignedJarFixtures.key(directory))
        val pair = mapOf(
            "META-INF/OTHER.SF" to other.getValue(SF),
            "META-INF/OTHER.RSA" to other.getValue("META-INF/CERT.RSA"),
        )
        assertRefused(JarRefusal.MultipleSigners, zip(signed(key, payload() + pair)))
        assertRefused(JarRefusal.MultipleSigners, zip(signed(key, pair + payload())))
    }

    @Test
    fun secondXmlResourceRequiresItsOwnSignatureSection() = runBlocking {
        val name = "res/xml/settings.xml"
        val entries = payload() + (name to "<settings/>".encodeToByteArray())
        assertNotNull(inspect(zip(signed(key, entries))))
        val unsigned = zip(signed(key, entries, unsigned = name))
        JarFile(write(unsigned).toFile(), true).use { jar ->
            for (path in listOf(XML, name)) {
                val entry = jar.getJarEntry(path)
                jar.getInputStream(entry).use { assertContentEquals(entries.getValue(path), it.readBytes()) }
                if (path == XML) assertNotNull(entry.codeSigners) else assertNull(entry.codeSigners)
            }
        }
        assertRefused(JarRefusal.MissingSignatureSection, unsigned)
    }

    @Test
    fun signedEntryNamesMustBeInNfc() = runBlocking {
        val name = "assets/cafe\u0301.txt"
        assertRefused(JarRefusal.InvalidName, zip(signed(key, payload() + (name to byteArrayOf(0)))))
    }

    @Test
    fun signedNamesCannotContainControlCharacters() = runBlocking {
        val name = "assets/a\u0001b.txt"
        assertRefused(JarRefusal.InvalidName, zip(signed(key, payload() + (name to byteArrayOf(0)))))
    }

    @Test
    fun classSuffixIsCaseSensitive() = runBlocking {
        assertRefused(JarRefusal.ForbiddenType, zip(signed(key, payload() + ("Extra.CLASS" to byteArrayOf(0)))))
    }

    @Test
    fun ambiguousNamesDependenciesAndNativeAssetsAreRefusedEvenWhenSigned() = runBlocking {
        val variants = mapOf(
            JarRefusal.VersionedEntry to listOf("META-INF/versions/21/$ENTRY"),
            JarRefusal.ForbiddenType to listOf(
                "lib/other.jar", "assets/file.so", "lib/file.DLL", "lib/file.dylib", "assets/file.jnilib", "classes.dex", "other.apk",
            ),
            JarRefusal.DuplicateName to listOf("META-INF/manifest.mf", "ANDROIDMANIFEST.XML", "androidmanifest.xml"),
            JarRefusal.InvalidName to listOf("a/../b", "./x", "/root", "a//b", "a\\b", "dir/", "C:/root"),
            JarRefusal.PathConflict to listOf("$ENTRY/child", "keiyoushi"),
        )
        for ((reason, names) in variants) for (name in names) {
            assertRefused(reason, zip(signed(key, payload() + (name to byteArrayOf(0)))), name)
        }
    }

    @Test
    fun manifestHeadersMustBeUniqueAndContainOnlyTheVersion() = runBlocking {
        for (attributes in listOf("Class-Path: sibling.jar", "Multi-Release: true")) {
            assertRefused(JarRefusal.MainAttributes, zip(signed(key, attributes = "$attributes\r\n")), attributes)
        }
        assertRefused(JarRefusal.DuplicateHeader, zip(signed(key, attributes = "Manifest-Version: 1.0\r\n")))
        assertRefused(JarRefusal.DuplicateHeader, zip(signed(key, sectionExtra = "Name: $XML\r\n")))
    }

    @Test
    fun signatureMustCoverTheWholeManifestEvenWhenAllSectionsMatch() = runBlocking {
        assertRefused(JarRefusal.ManifestDigest, zip(signed(key, wrongManifestDigest = true)))
    }

    @Test
    fun truncatedDirectoryRecordWithConsistentEndRecordIsRefused() = runBlocking {
        val bytes = zip(signed(key))
        val end = bytes.size - 22
        val start = bytes.buffer().getInt(end + 16)
        val last = end - 46 - MANIFEST.length
        assertEquals(0x02014b50, bytes.buffer().getInt(last))
        val cut = last + 45
        val truncated = bytes.copyOf(cut) + bytes.copyOfRange(end, bytes.size)
        truncated.buffer().putInt(cut + 12, cut - start)
        assertRefused(JarRefusal.TruncatedRecord, truncated)
    }

    @Test
    fun directoryLocalHeadersAndDescriptorsMustDescribeExactlyOneLayout() = runBlocking {
        val bytes = zip(signed(key))
        assertNotNull(inspect(bytes))
        val central = bytes.buffer().getInt(bytes.size - 6)
        fun patch(change: ByteBuffer.() -> Unit) = bytes.copyOf().buffer().apply(change).array()
        assertRefused(JarRefusal.EndRecord, bytes.copyOf(bytes.size - 1))
        assertRefused(JarRefusal.LocalNameLength, patch { putShort(26, (XML.length - 1).toShort()) })
        assertRefused(JarRefusal.LocalName, patch { put(30, 'B'.code.toByte()) })
        assertRefused(JarRefusal.LocalMethod, patch { putShort(8, 0) })
        assertRefused(JarRefusal.LocalFields, patch { putInt(22, 1) })
        val descriptor = 30 + XML.length + bytes.buffer().getInt(central + 20)
        assertEquals(0x08074b50, bytes.buffer().getInt(descriptor))
        assertRefused(JarRefusal.Descriptor, patch { putInt(descriptor + 12, 1) })
        assertRefused(JarRefusal.EntryCount, patch { putShort(bytes.size - 12, 1) })
    }

    @Test
    fun duplicateRecordIsRefusedEvenWhenBothCopiesHaveTheSameContent() = runBlocking {
        val entries = signed(key, payload() + ("one" to byteArrayOf(7)))
        val bytes = zip(entries + ("two" to entries.getValue("one")))
        val record = bytes.size - 22 - 46 - "two".length
        assertEquals("two", bytes.decodeToString(record + 46, record + 49))
        val buffer = bytes.buffer()
        buffer.position(buffer.getInt(record + 42) + 30).put("one".encodeToByteArray())
        buffer.position(record + 46).put("one".encodeToByteArray())
        assertRefused(JarRefusal.DuplicateName, bytes)
    }

    private fun ByteArray.buffer() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun entryShorterThanItsZipDescriptorIsRefused() = runBlocking {
        val bytes = zip(signed(key))
        val buffer = bytes.buffer()
        val central = buffer.getInt(bytes.size - 6)
        val descriptor = 30 + XML.length + buffer.getInt(central + 20)
        assertEquals(0x08074b50, buffer.getInt(descriptor))
        val declared = buffer.getInt(central + 24) + 1
        buffer.putInt(central + 24, declared)
        buffer.putInt(descriptor + 12, declared)
        val entries = JarPreflight.directory(bytes)
        assertFailsWith<ZipException> { JarPreflight.checkExpansion(bytes, entries) }
        assertRefused(JarRefusal.Malformed, bytes)
    }

    @Test
    fun expandedEntryCannotEndBeforeItsDeclaredSize() = runBlocking {
        val bytes = zip(signed(key))
        val entries = JarPreflight.directory(bytes)
        JarPreflight.checkExpansion(bytes, entries)
        val overstated = entries + (ENTRY to (entries.getValue(ENTRY) + 1))
        assertFailsWith<RuntimeException> { JarPreflight.checkExpansion(bytes, overstated) }
        Unit
    }

    @Test
    fun inputDeclaredAndActualExpansionAreBoundedAcrossAllEntries() = runBlocking {
        val limit = 32 * 1024 * 1024
        val large = ByteArray(limit + 1)
        val single = zip(signed(key, linkedMapOf("large" to large) + payload()))
        assertTrue(single.size < 4 * 1024 * 1024)
        assertRefused(JarRefusal.DeclaredSize, single)
        val half = ByteArray(limit / 2)
        val total = zip(signed(key, linkedMapOf("large" to half, "another" to half) + payload()))
        assertRefused(JarRefusal.DeclaredSize, total)
        for (bytes in listOf(single, total)) {
            val buffer = bytes.buffer()
            val directory = buffer.getInt(bytes.size - 6)
            val descriptor = 30 + "large".length + buffer.getInt(directory + 20)
            assertEquals(0x08074b50, buffer.getInt(descriptor))
            buffer.putInt(descriptor + 12, 1)
            buffer.putInt(directory + 24, 1)
            assertRefused(JarRefusal.ExpandedSize, bytes)
        }
        val random = kotlin.random.Random(42).nextBytes(4 * 1024 * 1024)
        val oversized = zip(signed(key, payload() + ("noisy" to random)))
        assertTrue(oversized.size > random.size)
        assertRefused(JarRefusal.InputSize, oversized)
    }

    @Test
    fun signedPackageRequiresAndroidManifest() = runBlocking {
        assertRefused(JarRefusal.MissingEntry, zip(signed(key, payload() - XML)))
    }

    @Test
    fun manifestRejectsNamespacedElementsEvenWhenAllAttributesArePresent() = runBlocking {
        val document = xml.replace("<application>", """<application><o:extra xmlns:o="urn:other"/>""")
        assertRefused(JarRefusal.Metadata, zip(signed(key, payload(document))))
    }

    @Test
    fun metadataMustBeExplicitUnambiguousAndPointToSignedClasses() = runBlocking {
        for (attribute in listOf("package=\"app.example.one\"", "android:versionCode=\"20\"", "android:versionName=\"1.6.1\"")) {
            assertRefused(JarRefusal.Metadata, zip(signed(key, payload(xml.replace(attribute, "")))), attribute)
        }
        for (field in listOf("uses-feature", "tachiyomix.name", "extensionLib", "extension.class", "contentWarning")) {
            val missing = xml.lines().filterNot {
                field in it || (field == "contentWarning" && "extension.nsfw" in it)
            }.joinToString("\n")
            assertRefused(JarRefusal.Metadata, zip(signed(key, payload(missing))), field)
        }
        val warning = xml.lines().single { "contentWarning" in it }
        for (bad in listOf(
            xml.replace(warning, warning + warning),
            xml.replace("android:versionCode=\"20\"", "android:versionCode=\"-1\""),
            xml.replace("contentWarning\" android:value=\"0", "contentWarning\" android:value=\"1"),
            xml.lines().filterNot { "extension.nsfw" in it }.joinToString("\n").replace("android:value=\"0", "android:value=\"3"),
            "<!DOCTYPE manifest>" + xml,
        )) assertRefused(JarRefusal.Metadata, zip(signed(key, payload(bad))), bad)
        assertRefused(JarRefusal.EntryClass, zip(signed(key, payload(xml.replace("Generated", "Missing")))))
        assertRefused(JarRefusal.EntryClass, zip(signed(key, payload() - ENTRY)))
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
        assertEquals(JarRefusal.Substituted, JarPackageInspector.verify(file, request.signer, request.digest))
        assertEquals(digest, snapshot.digest)
        snapshot.entries.forEach { assertContentEquals(payload().getValue(it.name), it.bytes()) }
        assertSnapshotRefused(JarRefusal.Unavailable, request)
    }
}
