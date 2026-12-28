package app.renkan.activation

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.KeyStore.PrivateKeyEntry
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object SignedJarFixtures {
    const val XML = "AndroidManifest.xml"
    const val ENTRY = "keiyoushi/source/Generated.class"
    const val MANIFEST = "META-INF/MANIFEST.MF"
    const val SF = "META-INF/CERT.SF"
    val xml = """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="app.example.one" android:versionCode="20" android:versionName="1.6.1">
            <uses-feature android:name="tachiyomi.extension"/>
            <application>
                <meta-data android:name="tachiyomix.name" android:value="One"/>
                <meta-data android:name="tachiyomix.extensionLib" android:value="1.6"/>
                <meta-data android:name="tachiyomi.extension.class" android:value="keiyoushi.source.Generated"/>
                <meta-data android:name="tachiyomix.contentWarning" android:value="0"/>
                <meta-data android:name="tachiyomi.extension.nsfw" android:value="0"/>
            </application>
        </manifest>
    """.trimIndent()

    fun payload(document: String = xml) = linkedMapOf(
        XML to document.encodeToByteArray(),
        ENTRY to emptyClass(),
        "META-INF/LICENSE" to "License".encodeToByteArray(),
        "resources.arsc" to byteArrayOf(1, 2),
    )

    private fun emptyClass(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(0xcafebabe.toInt())
            it.writeInt(52)
            it.writeShort(5)
            for ((index, name) in listOf(ENTRY.removeSuffix(".class"), "java/lang/Object").withIndex()) {
                it.writeByte(1)
                it.writeUTF(name)
                it.writeByte(7)
                it.writeShort(1 + 2 * index)
            }
            it.writeShort(0x21)
            it.writeShort(2)
            it.writeShort(4)
            repeat(4) { _ -> it.writeShort(0) }
        }
        return bytes.toByteArray()
    }

    fun key(directory: Path): PrivateKeyEntry {
        val store = directory.resolve("fixture.p12")
        val password = UUID.randomUUID().toString()
        val bin = Path.of(System.getProperty("java.home"), "bin")
        val tool = bin.resolve(if (Files.exists(bin.resolve("keytool.exe"))) "keytool.exe" else "keytool")
        try {
            val child = ProcessBuilder(
                tool.toString(), "-genkeypair", "-storetype", "PKCS12", "-keystore", store.toString(),
                "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048", "-sigalg", "SHA256withRSA",
                "-dname", "CN=Fixture", "-validity", "2", "-storepass:env", "ONE_USE_PASS",
            ).apply { environment()["ONE_USE_PASS"] = password }.redirectErrorStream(true).start()
            val output = child.inputStream.bufferedReader().use { it.readText() }
            check(child.waitFor() == 0) { output }
            val keys = KeyStore.getInstance("PKCS12")
            Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
            return keys.getEntry("fixture", KeyStore.PasswordProtection(password.toCharArray())) as PrivateKeyEntry
        } finally {
            Files.deleteIfExists(store)
        }
    }

    fun digest(bytes: ByteArray) = Sha256(hash(bytes).toHexString())
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(hash(bytes))

    fun signed(
        key: PrivateKeyEntry,
        payload: Map<String, ByteArray> = payload(),
        attributes: String = "",
        second: PrivateKeyEntry? = null,
        sectionExtra: String = "",
        unsigned: String? = null,
        missingManifestSection: String? = null,
        wrongManifestDigest: Boolean = false,
        wrapAt72Bytes: Boolean = false,
    ): MutableMap<String, ByteArray> {
        fun lines(text: String) = if (wrapAt72Bytes) wrapped(text) else text.encodeToByteArray()
        fun section(name: String, bytes: ByteArray, extra: String = "") =
            "Name: $name\r\nSHA-256-Digest: ${encoded(bytes)}\r\n$extra\r\n"
        val sections = payload.mapValues { (name, bytes) -> section(name, bytes, if (name == XML) sectionExtra else "") }
        val body = sections.filterKeys { it != missingManifestSection }.values.joinToString("")
        val manifest = lines("Manifest-Version: 1.0\r\n$attributes\r\n$body")
        val manifestDigest = encoded(if (wrongManifestDigest) byteArrayOf() else manifest)
        val sf = lines(
            buildString {
                append("Signature-Version: 1.0\r\nCreated-By: 1.0 (Android)\r\n")
                append("SHA-256-Digest-Manifest: $manifestDigest\r\n\r\n")
                for ((name, value) in sections) {
                    if (name != unsigned) append(section(name, lines(value)))
                }
            },
        )
        return payload.toMutableMap().apply {
            put(SF, sf)
            put("META-INF/CERT.RSA", block(listOfNotNull(key, second), sf))
            put(MANIFEST, manifest)
        }
    }

    /** Wraps each header line as java.util.jar.Manifest writes it: by byte count, even inside a UTF-8 character. */
    private fun wrapped(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        for ((index, line) in text.split("\r\n").withIndex()) {
            if (index > 0) out.write("\r\n".encodeToByteArray())
            val bytes = line.encodeToByteArray()
            if (bytes.isEmpty()) continue
            out.write(bytes, 0, 1)
            var position = 1
            while (bytes.size - position > 71) {
                out.write(bytes, position, 71)
                out.write("\r\n ".encodeToByteArray())
                position += 71
            }
            out.write(bytes, position, bytes.size - position)
        }
        return out.toByteArray()
    }

    fun zip(entries: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, value) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun der(tag: Int, vararg fields: ByteArray): ByteArray {
        val size = fields.sumOf { it.size }
        require(size <= 65535)
        return ByteArrayOutputStream().apply {
            write(tag)
            if (size >= 256) {
                write(0x82)
                write(size shr 8)
            } else if (size >= 128) {
                write(0x81)
            }
            write(size)
            fields.forEach { write(it) }
        }.toByteArray()
    }

    private fun block(keys: List<PrivateKeyEntry>, sf: ByteArray): ByteArray {
        val version = "020101".hexToByteArray()
        val sha = "300d06096086480165030402010500".hexToByteArray()
        val rsa = "300d06092a864886f70d0101010500".hexToByteArray()
        val signers = keys.map { key ->
            val cert = key.certificate as X509Certificate
            val signature = Signature.getInstance("SHA256withRSA").apply {
                initSign(key.privateKey)
                update(sf)
            }
            val issuer = der(0x30, cert.issuerX500Principal.encoded, der(2, cert.serialNumber.toByteArray()))
            der(0x30, version, issuer, sha, rsa, der(4, signature.sign()))
        }
        val certificates = der(0xa0, *keys.map { it.certificate.encoded }.toTypedArray())
        val data = der(0x30, version, der(0x31, sha), "300b06092a864886f70d010701".hexToByteArray(), certificates, der(0x31, *signers.toTypedArray()))
        return der(0x30, "06092a864886f70d010702".hexToByteArray(), der(0xa0, data))
    }
}
