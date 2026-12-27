package app.renkan.activation

import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterContainerException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.jar.JarFile
import javax.xml.stream.XMLStreamException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class VerifiedJarEntry(val name: String, private val content: ByteArray) {
    val isClass: Boolean get() = name.endsWith(".class")
    fun bytes(): ByteArray = content.copyOf()
}

internal class VerifiedJar(val digest: Sha256, val entryClasses: List<String>, val entries: List<VerifiedJarEntry>)

/** Inspects without loading classes. Only [snapshot] releases payload bytes, after checking the approval again. */
internal object JarPackageInspector : PackageInspector {
    override suspend fun inspect(file: Path): InspectedPackage? = verify(file)?.facts

    override suspend fun inspect(file: Path, signingKey: String): InspectedPackage? {
        if (signingKey.length != 64 || !signingKey.all { it in "0123456789abcdefABCDEF" }) return null
        return verify(file, Sha256(signingKey.lowercase()))?.facts
    }

    /** Call with the active or trial approval immediately before each start. No package path leaves the host. */
    suspend fun snapshot(files: PackageFiles, approval: PackageApproval): VerifiedJar? {
        if (files.format != PackageFormat.Jar || approval.format != PackageFormat.Jar || approval.repositoryId == null) return null
        val file = files.find(approval.digest) ?: return null
        val checked = verify(file, approval.signer, approval.digest) ?: return null
        val facts = checked.facts
        if (!facts.matches(approval)) return null
        return VerifiedJar(facts.digest, Collections.unmodifiableList(facts.entryClasses), Collections.unmodifiableList(checked.entries))
    }

    private class Checked(val facts: InspectedPackage, val entries: List<VerifiedJarEntry>)

    private suspend fun verify(file: Path, signer: Sha256? = null, expectedDigest: Sha256? = null): Checked? = withContext(Dispatchers.IO) {
        val staging = ArchiveStaging(file.toAbsolutePath().parent, PackageFiles.MAX_PACKAGE_BYTES.toLong())
        try {
            staging.withStagedCopy({ Files.newInputStream(file, NOFOLLOW_LINKS) }) { copy ->
                val bytes = Files.newInputStream(copy).use { it.readNBytes(PackageFiles.MAX_PACKAGE_BYTES + 1) }
                if (bytes.size > PackageFiles.MAX_PACKAGE_BYTES) return@withStagedCopy null
                val digest = sha256(bytes)
                if (expectedDigest != null && digest != expectedDigest) return@withStagedCopy null
                try {
                    val directory = JarPreflight.directory(bytes)
                    val payload = JarPreflight.checkExpansion(bytes, directory)
                    JarFile(copy.toFile(), true).use { jar -> read(jar, directory, digest, payload, signer) }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: IOException) {
                    null
                } catch (_: XMLStreamException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
            }
        } catch (_: ChapterContainerException) {
            null
        }
    }

    private suspend fun read(jar: JarFile, directory: Map<String, Int>, digest: Sha256, payload: Sha256, expected: Sha256?): Checked {
        require(jar.size() == directory.size)
        val verified = MessageDigest.getInstance("SHA-256")
        val entries = ArrayList<VerifiedJarEntry>()
        var xml: ByteArray? = null
        var signer = expected
        val enumeration = jar.entries()
        for ((name, size) in directory) {
            coroutineContext.ensureActive()
            val entry = enumeration.nextElement()
            require(entry.name == name && entry.size == size.toLong())
            if (name in JarPreflight.machinery) continue
            val content = ByteArray(size)
            jar.getInputStream(entry).use { input ->
                var offset = 0
                while (offset < size) {
                    coroutineContext.ensureActive()
                    val count = input.read(content, offset, minOf(32 * 1024, size - offset))
                    require(count > 0)
                    offset += count
                }
                require(input.read() == -1)
            }
            val certificate = requireNotNull(entry.codeSigners?.singleOrNull()).signerCertPath.certificates.first()
            val found = sha256(certificate.encoded)
            require(signer == null || signer == found)
            signer = found
            verified.update(content)
            if (name == JarPreflight.XML) xml = content
            entries += VerifiedJarEntry(name, content)
        }
        require(verified.result() == payload)
        val facts = extensionManifest(requireNotNull(xml), requireNotNull(signer), digest, directory.keys)
        return Checked(facts, entries)
    }

    private fun sha256(bytes: ByteArray): Sha256 = Sha256(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
}
