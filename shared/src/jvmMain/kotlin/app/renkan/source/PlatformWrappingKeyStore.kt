package app.renkan.source

import java.nio.file.Path
import java.security.MessageDigest

/**
 * The key store of this system for the source secrets kept in [directory]: the keychain on macOS, DPAPI on Windows, and
 * none elsewhere. Picking it reaches no store.
 */
fun platformWrappingKeyStore(directory: Path, os: String = System.getProperty("os.name").orEmpty()): WrappingKeyStore {
    val folder = directory.toAbsolutePath().normalize()
    return when {
        os.startsWith("Mac") -> MacKeychainKeyStore(installName(folder))
        os.startsWith("Windows") -> WindowsDpapiKeyStore(folder.resolveSibling("${folder.fileName}.key"))
        else -> NoWrappingKeyStore
    }
}

/** A name for the install whose secrets are kept in [folder], which tells nothing of its path. */
private fun installName(folder: Path): String =
    MessageDigest.getInstance("SHA-256").digest(folder.toString().encodeToByteArray()).joinToString("") { "%02x".format(it) }

/** A system without a key store Renkan supports, so source secrets can't be kept. */
object NoWrappingKeyStore : WrappingKeyStore {
    override fun load(): WrappingKeyLookup = WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)

    override fun save(key: ByteArray): WrappingKeyLookup.Present = throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
}
