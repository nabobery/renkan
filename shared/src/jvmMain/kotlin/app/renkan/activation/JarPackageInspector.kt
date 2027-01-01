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

internal sealed interface JarVerification

internal enum class JarRefusal : JarVerification {
    EndRecord, EntryCount, TruncatedRecord, LocalNameLength, LocalName, LocalMethod, LocalFields, Descriptor, MissingEntry,
    InvalidName, DuplicateName, PathConflict, VersionedEntry, ForbiddenType,
    InputSize, DeclaredSize, ExpandedSize,
    MainAttributes, DuplicateHeader, ManifestDigest, MissingManifestSection, MissingSignatureSection,
    Unsigned, MultipleSigners, SignerMismatch, SignatureVerification,
    Metadata, EntryClass, Substituted, Malformed,
    Format, Repository, ApprovalMismatch, Unavailable,
}

private class JarRejected(val reason: JarRefusal) : RuntimeException()

internal fun requireJar(condition: Boolean, reason: JarRefusal) {
    if (!condition) throw JarRejected(reason)
}

internal class VerifiedJarEntry(val name: String, private val content: ByteArray) {
    val isClass: Boolean get() = name.endsWith(".class")
    val size: Int get() = content.size
    fun bytes(): ByteArray = content.copyOf()
}

internal class VerifiedJar(val digest: Sha256, val entryClasses: List<String>, val entries: List<VerifiedJarEntry>)

/** Inspects without loading classes. Only [snapshot] releases payload bytes, after checking the approval again. */
internal object JarPackageInspector : PackageInspector {
    override suspend fun inspect(file: Path): InspectedPackage? = (verify(file) as? Checked)?.facts

    override suspend fun inspect(file: Path, signingKey: String): InspectedPackage? {
        if (signingKey.length != 64 || !signingKey.all { it in "0123456789abcdefABCDEF" }) return null
        return (verify(file, Sha256(signingKey.lowercase())) as? Checked)?.facts
    }

    /** Call with the active or trial approval immediately before each start. No package path leaves the host. */
    suspend fun snapshot(files: PackageFiles, approval: PackageApproval): VerifiedJar? {
        val checked = verify(files, approval) as? Checked ?: return null
        val facts = checked.facts
        return VerifiedJar(facts.digest, Collections.unmodifiableList(facts.entryClasses), Collections.unmodifiableList(checked.entries))
    }

    internal suspend fun verify(files: PackageFiles, approval: PackageApproval): JarVerification {
        if (files.format != PackageFormat.Jar || approval.format != PackageFormat.Jar) return JarRefusal.Format
        if (approval.repositoryId == null) return JarRefusal.Repository
        val file = files.find(approval.digest) ?: return JarRefusal.Unavailable
        val result = verify(file, approval.signer, approval.digest)
        if (result is Checked && !result.facts.matches(approval)) return JarRefusal.ApprovalMismatch
        return result
    }

    private class Checked(val facts: InspectedPackage, val entries: List<VerifiedJarEntry>) : JarVerification

    internal suspend fun verify(
        file: Path,
        signer: Sha256? = null,
        expectedDigest: Sha256? = null,
    ): JarVerification = withContext(Dispatchers.IO) {
        val staging = ArchiveStaging(file.toAbsolutePath().parent, PackageFiles.MAX_PACKAGE_BYTES.toLong())
        try {
            staging.withStagedCopy({ Files.newInputStream(file, NOFOLLOW_LINKS) }) { copy ->
                val bytes = Files.newInputStream(copy).use { it.readNBytes(PackageFiles.MAX_PACKAGE_BYTES + 1) }
                if (bytes.size > PackageFiles.MAX_PACKAGE_BYTES) return@withStagedCopy JarRefusal.InputSize
                val digest = sha256(bytes)
                if (expectedDigest != null && digest != expectedDigest) return@withStagedCopy JarRefusal.Substituted
                try {
                    val directory = JarPreflight.directory(bytes)
                    val payload = JarPreflight.checkExpansion(bytes, directory)
                    JarFile(copy.toFile(), true).use { jar -> read(jar, directory, digest, payload, signer) }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: JarRejected) {
                    failure.reason
                } catch (_: IOException) {
                    JarRefusal.Malformed
                } catch (_: XMLStreamException) {
                    JarRefusal.Metadata
                } catch (_: SecurityException) {
                    JarRefusal.SignatureVerification
                } catch (_: RuntimeException) {
                    JarRefusal.Malformed
                }
            }
        } catch (_: ChapterContainerException) {
            JarRefusal.InputSize
        }
    }

    private suspend fun read(
        jar: JarFile,
        directory: Map<String, Int>,
        digest: Sha256,
        payload: Sha256,
        expected: Sha256?,
    ): JarVerification {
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
            val signers = entry.codeSigners
            if (signers.isNullOrEmpty()) return JarRefusal.Unsigned
            val single = signers.singleOrNull() ?: return JarRefusal.MultipleSigners
            val found = sha256(single.signerCertPath.certificates.first().encoded)
            if (signer != null && signer != found) return JarRefusal.SignerMismatch
            signer = found
            verified.update(content)
            if (name == JarPreflight.XML) xml = content
            entries += VerifiedJarEntry(name, content)
        }
        require(verified.result() == payload)
        val facts = try {
            extensionManifest(requireNotNull(xml), requireNotNull(signer), digest, directory.keys)
        } catch (_: IllegalArgumentException) {
            return JarRefusal.Metadata
        }
        return Checked(facts, entries)
    }

    private fun sha256(bytes: ByteArray): Sha256 = Sha256(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
}
