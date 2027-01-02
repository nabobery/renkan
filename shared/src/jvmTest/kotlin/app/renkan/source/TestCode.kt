package app.renkan.source

import app.renkan.activation.Sha256
import app.renkan.activation.VerifiedJar
import app.renkan.activation.VerifiedJarEntry
import java.security.MessageDigest

/** Code that stands in for a verified package in helper tests. No helper there runs it. */
internal object TestCode {
    val digest = Sha256("cd".repeat(32))

    fun jar(vararg resources: Pair<String, ByteArray>): VerifiedJar = VerifiedJar(
        digest,
        listOf("test.Source"),
        listOf(VerifiedJarEntry("test/Source.class", byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))) +
            resources.map { (name, content) -> VerifiedJarEntry(name, content) },
    )

    fun stream(vararg resources: Pair<String, ByteArray>): HelperCodeStream = checkNotNull(jar(*resources).forHelper())

    /** What a helper that received [code] says of it, so a test can see it came whole. */
    fun summary(code: HelperCode): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(code.digest.hex.encodeToByteArray())
        code.entryClasses.forEach { update(it.encodeToByteArray()); update(0) }
        for ((name, content) in code.entries) {
            update(name.encodeToByteArray())
            update(0)
            update(SourceWire.bytes { writeInt(content.size) })
            update(content)
        }
        digest()
    }

    fun summary(jar: VerifiedJar): ByteArray = summary(HelperCode(jar.digest, jar.entryClasses, jar.entries.associate { it.name to it.bytes() }))
}
